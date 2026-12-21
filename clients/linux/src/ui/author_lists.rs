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
    let _lock = UPDATE.lock().map_err(|_| "保存失败，请重试")?;
    let mut data = read(path)?;
    let pos = data
        .iter()
        .position(|v| v["source"] == list["source"] && v["url"] == list["url"]);
    if list["items"].is_array() {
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
        } else {
            data.remove(index);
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
        page.body.append(&button(&s.tr("保存"),move ||{
            if s.app.incognito(){return}
            let (path,list,s)=(path.clone(),list.clone(),s.clone());
            scope.run(move |_|write(&path,list),move|result|match result{Ok(())=>saved(s),Err(e)=>s.toast(&s.tr(e))});
        }));
    });
}

pub(super) fn saved(s: Rc<Shell>) {
    let page = s.page(&s.tr("播放列表"), false);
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
            let mut count = 0;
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
                count += 1;
                let line = row(6);
                let (shell, src, link) = (s.clone(), site.clone(), url.clone());
                line.append(&button(
                    &format!("{} · {} ({})", author, site, items.len()),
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
                ));
                let (shell, path, weak) = (
                    s.clone(),
                    s.app.data.join("park/author_playlists.json"),
                    line.downgrade(),
                );
                let src = string(&list, "source");
                line.append(&button(&s.tr("移除"), move || {
                    if shell.app.incognito() {
                        return;
                    }
                    if write(&path, json!({"source":src,"url":url})).is_ok() {
                        if let Some(line) = weak.upgrade() {
                            line.set_visible(false)
                        }
                    } else {
                        shell.toast(&shell.tr("保存失败，请重试"))
                    }
                }));
                page.body.append(&line);
            }
            if count == 0 {
                page.body.append(&label(&s.tr("没有播放列表")))
            }
        },
    );
}
