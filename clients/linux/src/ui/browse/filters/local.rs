use super::*;

pub(super) fn fields(c: &Catalog, body: &gtk::Box) -> impl Fn() -> LocalFilters {
    let title = row(6);
    let caption = section_heading(&c.shell.tr("当前结果"));
    caption.set_hexpand(true);
    let clear = gtk::Button::with_label(&c.shell.tr("清除本组"));
    title.append(&caption);
    title.append(&clear);
    body.append(&title);

    let local = c.filters.borrow();
    let show = gtk::CheckButton::with_label(&c.shell.tr("显示已屏蔽内容"));
    let hide = gtk::CheckButton::with_label(&c.shell.tr("隐藏预览内容"));
    show.set_active(local.show_blocked);
    hide.set_active(local.hide_previews);
    body.append(&show);
    if c.manifest["capabilities"]["previewContent"] == true {
        body.append(&hide);
    }
    let picker = |title: &str, options: &[(&str, &str)], current: &str| {
        let names = options
            .iter()
            .map(|(_, key)| c.shell.tr(key))
            .collect::<Vec<_>>();
        let select =
            gtk::DropDown::from_strings(&names.iter().map(String::as_str).collect::<Vec<_>>());
        select.update_property(&[gtk::accessible::Property::Label(&c.shell.tr(title))]);
        select.set_selected(
            options
                .iter()
                .position(|(key, _)| *key == current)
                .unwrap_or(0) as u32,
        );
        if c.manifest["type"] == "voice" {
            body.append(&select);
        }
        select
    };
    let forms = [
        ("", "全部类型"),
        ("audioOnly", "纯音频"),
        ("videoOnly", "带视频"),
        ("mixed", "音画混合"),
        ("unknown", "未标注"),
    ];
    let languages = [
        ("", "语言"),
        ("chineseSpoken", "中文配音"),
        ("chineseSubtitled", "中文字幕"),
        ("foreignOriginal", "外语原版"),
        ("unknown", "未标注"),
    ];
    let form = picker("媒体类型", &forms, &local.form);
    let language = picker("语言", &languages, &local.language);
    {
        let (a, b, x, y) = (show.clone(), hide.clone(), form.clone(), language.clone());
        clear.connect_clicked(move |_| {
            a.set_active(false);
            b.set_active(false);
            x.set_selected(0);
            y.set_selected(0);
        });
    }
    move || LocalFilters {
        show_blocked: show.is_active(),
        hide_previews: hide.is_active(),
        form: forms[form.selected() as usize].0.to_owned(),
        language: languages[language.selected() as usize].0.to_owned(),
    }
}
