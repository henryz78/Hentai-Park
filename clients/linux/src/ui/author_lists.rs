use super::*;
use std::path::Path;
use std::sync::Mutex;

static UPDATE: Mutex<()> = Mutex::new(());
fn read(path: &Path) -> UiResult<Vec<Value>> {
    match std::fs::read(path) {
        Ok(bytes) => serde_json::from_slice(&bytes).map_err(|_| "加载失败"),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(vec![]),
        _ => Err("加载失败"),
    }
}
fn write(path: &Path, list: Value) -> UiResult<()> {
    update_list(path, list, Change::Save)
}

#[derive(PartialEq)]
enum Change { Save, Remove, Restore }

fn update_list(path: &Path, list: Value, change: Change) -> UiResult<()> {
    let _lock = UPDATE.lock().map_err(|_| "保存失败，请重试")?;
    let mut data = read(path)?;
    let pos = data
        .iter()
        .position(|v| v["source"] == list["source"] && v["url"] == list["url"]);
    if change == Change::Restore && pos.is_some() {
        return Err("内容已更改，无法撤销");
    }
    if change == Change::Remove {
        // A stale row must not delete a replacement or overwrite newer playback progress on undo.
        let index = pos.filter(|&i| data[i] == list).ok_or("选择已变化，请重新确认。")?;
        data.remove(index);
    } else if list["items"].is_array() {
        let mut list = list;
        if let Some(index) = pos {
            if rows(&list["items"])
                .iter()
                .any(|v| v["id"] == data[index]["current"])
            {
                list["current"] = data[index]["current"].clone()
            }
            data[index] = list;
        } else {
            data.push(list)
        }
    } else if let Some(index) = pos {
        if list["current"].is_string() {
            if rows(&data[index]["items"])
                .iter()
                .any(|v| v["id"] == list["current"])
            {
                data[index]["current"] = list["current"].clone()
            }
        }
    }
    let file = tempfile::NamedTempFile::new_in(path.parent().ok_or("保存失败，请重试")?)
        .map_err(|_| "保存失败，请重试")?;
    serde_json::to_writer(file.as_file(), &data).map_err(|_| "保存失败，请重试")?;
    file.as_file().sync_all().map_err(|_| "保存失败，请重试")?;
    file.persist(path).map_err(|_| "保存失败，请重试")?;
    Ok(())
}

pub(super) fn collect(s: Rc<Shell>, source: String, url: String, name: String) {
    let page = s.page(&name, false);
    loading(&page.body, &s.app);
    let service = s.app.service.clone();
    let path = s.app.data.join("park/author_playlists.json");
    page.scope.clone().run(move |r|{
        let (mut items,mut ids,mut cursors,mut cursor)=(vec![],HashSet::new(),HashSet::new(),Value::Null);
        for n in 1..=2048{
            let args=json!([url,{"page":n,"cursor":cursor}]);
            let res=service.browse(source.clone(),park_ffi::BrowseMethod::SearchLink,args.to_string(),r.clone()).map_err(source_error)?;
            let data=parse(&res.content.ok_or("加载失败")?)?;
            let before=items.len();
            for v in rows(&data["items"]){
                let id=string(v,"id");
                if id.is_empty()||string(v,"title").is_empty()||!ids.insert(id){continue}
                if ids.len()>65536{return Err("加载失败")}
                items.push(json!({"id":v["id"],"title":v["title"],"authors":v["authors"],"tags":v["tags"],"singleChapterId":v["singleChapterId"]}));
            }
            if data["hasNext"]!=true {
                if items.is_empty(){return Err("没有播放列表")}
                return Ok(json!({"source":source,"url":url,"author":name,"items":items,"current":items[0]["id"]}));
            }
            cursor=data["cursor"].clone();
            if cursor.as_str().is_some_and(|v|!v.is_empty()){
                if !cursors.insert(cursor.clone()){return Err("加载失败")}
            }else if before==items.len(){return Err("加载失败")}
        }
        Err("加载失败")
    },move |result|{
        clear(&page.body);
        let list=match result{Ok(data)=>data,Err(e)=>{page.body.append(&label(&s.tr(e)));return}};
        page.body.append(&label(&format!("{} · {}",string(&list,"author"),rows(&list["items"]).len())));
        let scope=page.scope.clone();
        let private = s.app.incognito();
        if private { page.body.append(&label(&s.tr("无痕模式下无法修改播放列表"))); }
        let save = button(&s.tr("保存"),move ||{
            if s.app.incognito(){s.toast(&s.tr("无痕模式下无法修改播放列表"));return}
            let (path,list,s)=(path.clone(),list.clone(),s.clone());
            scope.run(move |_|write(&path,list),move|result|match result{Ok(())=>saved(s),Err(e)=>s.toast(&s.tr(e))});
        });
        save.set_sensitive(!private);
        page.body.append(&save);
    });
}

pub(super) fn saved(s: Rc<Shell>) {
    let page = s.page(&s.tr("播放列表"), false);
    load_saved(s, page);
}

fn refresh_saved(s: &Rc<Shell>, body: &glib::WeakRef<gtk::Box>) {
    let Some(body) = body.upgrade() else { return };
    if let Some(page) = s.current_page().filter(|p| p.body == body) {
        page.scope.cancel();
        clear(&body);
        load_saved(s.clone(), page);
    }
}

fn load_saved(s: Rc<Shell>, page: Page) {
    let path = s.app.data.join("park/author_playlists.json");
    page.scope.clone().run(
        move |_| read(&path),
        move |result| {
            let data = match result {
                Ok(rows) => rows,
                Err(e) => {
                    page.body.append(&label(&s.tr(e)));
                    return;
                }
            };
            let private = s.app.incognito();
            if private { page.body.append(&label(&s.tr("无痕模式下无法修改播放列表"))); }
            let count = Rc::new(Cell::new(0usize));
            let empty = label(&s.tr("没有播放列表"));
            for list in data {
                let (site, url, author) = (
                    string(&list, "source"),
                    string(&list, "url"),
                    string(&list, "author"),
                );
                let items = rows(&list["items"])
                    .iter()
                    .filter(|v| !browse::blocked(&s, &site, v))
                    .cloned()
                    .collect::<Vec<_>>();
                if items.is_empty() || browse::blocked(&s, &site, &json!({"authors":[author]})) {
                    continue;
                }
                count.set(count.get() + 1);
                let line = row(6);
                let (shell, src, link) = (s.clone(), site.clone(), url.clone());
                let caption = format!("{} · {} ({})", author, site, items.len());
                let play = button(
                    &caption,
                    move || {
                        let (a, src, link) = (shell.app.clone(), src.clone(), link.clone());
                        let path = a.data.join("park/author_playlists.json");
                        let current = read(&path)
                            .unwrap_or_default()
                            .into_iter()
                            .find(|v| v["source"] == src && v["url"] == link)
                            .map(|v| string(&v, "current"))
                            .unwrap_or_default();
                        crate::media::author_list(
                            &shell.window,
                            a.clone(),
                            &site,
                            &items,
                            &current,
                            move |id| {
                                if !a.incognito() {
                                    let _ =
                                        write(&path, json!({"source":src,"url":link,"current":id}));
                                }
                            },
                        );
                    },
                );
                play.set_hexpand(true);
                play.set_tooltip_text(Some(&caption));
                if let Some(label) = play.child().and_then(|child| child.downcast::<gtk::Label>().ok()) {
                    label.set_ellipsize(gtk::pango::EllipsizeMode::Middle);
                    label.set_xalign(0.0);
                }
                line.append(&play);
                let (shell, path, weak) = (
                    s.clone(),
                    s.app.data.join("park/author_playlists.json"),
                    line.downgrade(),
                );
                let (remaining, placeholder) = (count.clone(), empty.downgrade());
                let removed = format!("{} · {}", s.tr("已移除 {value0} 项").replace("{value0}", "1"), author);
                let current_page = page.body.downgrade();
                let remove = button(&s.tr("移除"), move || {
                    if shell.app.incognito() {
                        shell.toast(&shell.tr("无痕模式下无法修改播放列表"));
                        return;
                    }
                    let Some(line) = weak.upgrade().filter(|row| row.is_visible()) else { return };
                    match update_list(&path, list.clone(), Change::Remove) {
                        Ok(()) => {
                            let transfer_focus = line.focus_child().is_some();
                            line.set_visible(false);
                            remaining.set(remaining.get().saturating_sub(1));
                            if let Some(empty) = placeholder.upgrade() {
                                empty.set_visible(remaining.get() == 0);
                            }
                            let (saved, path, owner) = (list.clone(), path.clone(), shell.clone());
                            let (count, empty, line) = (remaining.clone(), placeholder.clone(), weak.clone());
                            let body = current_page.clone();
                            shell.toast_undo(&removed,
                                &shell.tr("撤销"), move || {
                                    if owner.app.incognito() {
                                        owner.toast(&owner.tr("无痕模式下无法修改播放列表"));
                                    } else {
                                        match update_list(&path, saved.clone(), Change::Restore) {
                                            Ok(()) => {
                                                count.set(count.get() + 1);
                                                if let Some(row) = line.upgrade().filter(|row| row.parent().is_some()) {
                                                    row.set_visible(true);
                                                    if let Some(play) = row.first_child() { play.grab_focus(); }
                                                    if let Some(label) = empty.upgrade() { label.set_visible(false); }
                                                } else {
                                                    refresh_saved(&owner, &body);
                                                }
                                            }
                                            Err(e) => {
                                                if e == "内容已更改，无法撤销" { refresh_saved(&owner, &body); }
                                                owner.toast(&owner.tr(e));
                                            }
                                        }
                                    }
                                });
                            if transfer_focus {
                                if let Some(undo) = shell.toast_box.last_child().and_then(|row| row.last_child()) {
                                    undo.grab_focus();
                                }
                            }
                        }
                        Err(e) => {
                            if e == "选择已变化，请重新确认。" { refresh_saved(&shell, &current_page); }
                            shell.toast(&shell.tr(e));
                        }
                    }
                });
                remove.update_property(&[gtk::accessible::Property::Label(&format!("{} · {caption}", s.tr("移除")))]);
                remove.set_sensitive(!private);
                line.append(&remove);
                page.body.append(&line);
            }
            empty.set_visible(count.get() == 0);
            page.body.append(&empty);
        },
    );
}
