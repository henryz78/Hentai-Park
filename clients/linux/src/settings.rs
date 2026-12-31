use crate::app::App;
use gtk::{gio, glib, prelude::*};
use park_ffi::{BackupScope, Request};
use serde_json::{json, Value};
use std::rc::Rc;

fn restore_summary(app: &App, file_name: &str, sections: park_ffi::BackupSections) -> String {
    let mut lines = vec![file_name.to_string()];
    if sections.credentials {
        lines.push(app.tr("可能替换对应站点的登录与确认状态。"));
    }
    if sections.settings || sections.sources {
        lines.push(app.tr("可能覆盖本机设置"));
        if sections.settings { lines.push(format!("• {}", app.tr("应用设置"))); }
        if sections.sources { lines.push(format!("• {}", app.tr("站点列表与站点设置"))); }
    }
    if sections.library || sections.notes || sections.subscriptions || sections.tavern {
        lines.push(app.tr("将与本机数据合并"));
        for (present, key) in [
            (sections.library, "书库"),
            (sections.notes, "书签与标注"),
            (sections.subscriptions, "订阅"),
            (sections.tavern, "酒馆"),
        ] {
            if present { lines.push(format!("• {}", app.tr(key))); }
        }
    }
    lines.join("\n")
}

fn section(body: &gtk::Box, title: &str) -> gtk::Box {
    let card = gtk::Box::new(gtk::Orientation::Vertical, 10);
    card.add_css_class("park-section");
    let heading = gtk::Label::new(Some(title));
    heading.set_xalign(0.0);
    heading.set_wrap(true);
    heading.set_margin_bottom(4);
    heading.add_css_class("park-section-title");
    card.append(&heading);
    body.append(&card);
    card
}

fn field_row(container: &gtk::Box, name: &str, widget: &impl IsA<gtk::Widget>) {
    let line = gtk::Box::new(gtk::Orientation::Horizontal, 12);
    let label = gtk::Label::new(Some(name));
    label.set_xalign(0.0);
    label.set_hexpand(true);
    label.set_wrap(true);
    line.append(&label);
    label.set_mnemonic_widget(Some(widget));
    line.set_height_request(36);
    widget.set_valign(gtk::Align::Center);
    line.append(widget);
    container.append(&line);
}

fn stacked_row(container: &gtk::Box, name: &str, widget: &impl IsA<gtk::Widget>) {
    let label = gtk::Label::new(Some(name));
    label.set_xalign(0.0);
    label.add_css_class("dim-label");
    label.set_wrap(true);
    label.set_mnemonic_widget(Some(widget));
    let field = gtk::Box::new(gtk::Orientation::Vertical, 5);
    field.append(&label);
    field.append(widget);
    container.append(&field);
}

// The outer Option distinguishes cancellation from a passwordless restore.
async fn backup_password(parent: &gtk::Window, app: &App, restore: bool) -> Option<Option<String>> {
    let dialog = gtk::Window::builder().modal(true).transient_for(parent)
        .destroy_with_parent(true).title(app.tr("备份密码")).default_width(360).build();
    let body = gtk::Box::new(gtk::Orientation::Vertical, 10);
    body.set_margin_start(16);
    body.set_margin_end(16);
    body.set_margin_top(16);
    body.set_margin_bottom(16);
    let password = gtk::PasswordEntry::new();
    let confirmation = gtk::PasswordEntry::new();
    stacked_row(&body, &app.tr(if restore { "备份密码（本机或未加密备份留空）" } else { "需要备份密码" }), &password);
    if restore {
        let hint = gtk::Label::new(Some(&app.tr("预览不会更改本机数据。")));
        hint.set_wrap(true);
        hint.set_xalign(0.);
        body.append(&hint);
    } else {
        stacked_row(&body, &app.tr("确认备份密码"), &confirmation);
    }
    let error = gtk::Label::new(None);
    error.set_wrap(true);
    error.add_css_class("error");
    body.append(&error);
    let actions = gtk::Box::new(gtk::Orientation::Horizontal, 8);
    actions.set_halign(gtk::Align::End);
    let cancel = gtk::Button::with_label(&app.tr("取消"));
    let accept = gtk::Button::with_label(&app.tr(if restore { "预览" } else { "创建备份" }));
    actions.append(&cancel);
    actions.append(&accept);
    body.append(&actions);
    dialog.set_child(Some(&body));
    dialog.set_default_widget(Some(&cancel));
    let weak = dialog.downgrade();
    cancel.connect_clicked(move |_| {
        if let Some(dialog) = weak.upgrade() { dialog.close(); }
    });
    let keys = gtk::EventControllerKey::new();
    let weak = dialog.downgrade();
    keys.connect_key_pressed(move |_, key, _, _| {
        if key == gtk::gdk::Key::Escape {
            if let Some(dialog) = weak.upgrade() { dialog.close(); }
            return glib::Propagation::Stop;
        }
        glib::Propagation::Proceed
    });
    dialog.add_controller(keys);
    let (tx, rx) = futures_channel::oneshot::channel();
    let sender = Rc::new(std::cell::RefCell::new(Some(tx)));
    let answer = sender.clone();
    let (first, repeat) = (password.clone(), confirmation.clone());
    let missing = app.tr("需要备份密码");
    let mismatch = app.tr("两次输入的密码不一致");
    accept.connect_clicked(move |_| {
        let text = first.text();
        if !restore && text.is_empty() {
            error.set_label(&missing);
            first.grab_focus();
        } else if !restore && text != repeat.text() {
            error.set_label(&mismatch);
            repeat.grab_focus();
        } else if let Some(tx) = answer.borrow_mut().take() {
            let _ = tx.send((!text.is_empty()).then(|| text.to_string()));
        }
    });
    // Destroying a GtkWindow may unmap it without emitting hide. Resolve the
    // pending future on either close request or teardown with its parent.
    let closing = sender.clone();
    dialog.connect_close_request(move |_| {
        closing.borrow_mut().take();
        glib::Propagation::Proceed
    });
    dialog.connect_unmap(move |_| { sender.borrow_mut().take(); });
    dialog.present();
    password.grab_focus();
    let result = rx.await.ok();
    password.set_text("");
    confirmation.set_text("");
    dialog.close();
    result
}

// Keep validation beside the input. Drop stale errors as soon as the value changes.
fn field_feedback(
    section: &gtk::Box, field: &(impl IsA<gtk::Widget> + IsA<gtk::Editable>),
) -> Rc<dyn Fn(&str)> {
    let message = gtk::Label::builder().wrap(true).xalign(0.).visible(false).build();
    message.add_css_class("error");
    section.append(&message);
    let widget: &gtk::Widget = field.upcast_ref();
    widget.update_relation(&[gtk::accessible::Relation::ErrorMessage(&[message.upcast_ref()])]);
    let weak = widget.downgrade();
    let show = Rc::new(move |text: &str| {
        let Some(widget) = weak.upgrade() else { return };
        let invalid = !text.is_empty();
        message.set_text(text);
        message.set_visible(invalid);
        let state = if invalid {
            widget.add_css_class("error");
            gtk::AccessibleInvalidState::True
        } else {
            widget.remove_css_class("error");
            gtk::AccessibleInvalidState::False
        };
        widget.update_state(&[gtk::accessible::State::Invalid(state)]);
    });
    let reset = show.clone();
    field.connect_changed(move |_| reset(""));
    show
}

// Compare the editable values, including collapsed fields. Navigation, expansion
// state and one-off backup options are deliberately outside this snapshot.
fn form_values(sections: &[gtk::Box], automatic: &gtk::DropDown) -> Vec<Value> {
    fn visit(widget: &gtk::Widget, out: &mut Vec<Value>) {
        if let Some(field) = widget.downcast_ref::<gtk::PasswordEntry>() {
            // PIN fields always start empty. Never retain their contents here.
            out.push(json!(!field.text().is_empty()));
        } else if let Some(field) = widget.downcast_ref::<gtk::Entry>() {
            out.push(json!(field.text().as_str()));
        } else if let Some(field) = widget.downcast_ref::<gtk::SpinButton>() {
            out.push(json!(field.text().as_str()));
        } else if let Some(field) = widget.downcast_ref::<gtk::DropDown>() {
            out.push(json!(field.selected()));
        } else if let Some(field) = widget.downcast_ref::<gtk::CheckButton>() {
            out.push(json!(field.is_active()));
        } else if let Some(field) = widget.downcast_ref::<gtk::TextView>() {
            let buf = field.buffer();
            out.push(json!(buf.text(&buf.start_iter(), &buf.end_iter(), false).as_str()));
        } else if let Some(panel) = widget.downcast_ref::<gtk::Expander>() {
            if let Some(child) = panel.child() { visit(&child, out); }
        } else {
            let mut next = widget.first_child();
            while let Some(child) = next {
                next = child.next_sibling();
                visit(&child, out);
            }
        }
    }
    let mut values = vec![json!(automatic.selected())];
    for section in sections { visit(section.upcast_ref(), &mut values); }
    values
}

fn guard_edits(
    win: &gtk::Window, app: &App, changed: impl Fn() -> bool + 'static,
) -> Rc<std::cell::Cell<bool>> {
    let confirmed = Rc::new(std::cell::Cell::new(false));
    let saved = confirmed.clone();
    let asking = Rc::new(std::cell::Cell::new(false));
    let dialog = gtk::AlertDialog::builder()
        .modal(true)
        .message(app.tr("放弃未保存的更改？"))
        .buttons([app.tr("继续编辑"), app.tr("放弃更改")])
        .cancel_button(0)
        .default_button(0)
        .build();
    win.connect_close_request(move |win| {
        if !win.is_sensitive() || asking.get() {
            return glib::Propagation::Stop;
        }
        if confirmed.get() || !changed() {
            return glib::Propagation::Proceed;
        }
        asking.set(true);
        let (win, dialog) = (win.clone(), dialog.clone());
        let (confirmed, asking) = (confirmed.clone(), asking.clone());
        glib::spawn_future_local(async move {
            let discard = dialog.choose_future(Some(&win)).await == Ok(1);
            asking.set(false);
            if discard {
                confirmed.set(true);
                win.close();
            }
        });
        glib::Propagation::Stop
    });
    saved
}

// Only inspect the static captions of settings rows. In particular, don't
// descend into expandable site lists, history, diagnostics or editable fields.
fn setting_caption(widget: &gtk::Widget) -> String {
    if let Some(field) = widget.downcast_ref::<gtk::CheckButton>() {
        return format!("{} {}", field.label().unwrap_or_default(), field.tooltip_text().unwrap_or_default());
    }
    if let Some(button) = widget.downcast_ref::<gtk::Button>() {
        return button.label().unwrap_or_default().into();
    }
    if let Some(panel) = widget.downcast_ref::<gtk::Expander>() {
        return format!("{} {}", panel.label().unwrap_or_default(), panel.tooltip_text().unwrap_or_default());
    }
    if let Some(label) = widget.downcast_ref::<gtk::Label>() {
        return label.text().into();
    }
    if widget.is::<gtk::Box>() {
        return std::iter::successors(widget.first_child(), |child| child.next_sibling())
            .map(|child| setting_caption(&child)).collect::<Vec<_>>().join("\n");
    }
    String::new()
}

struct SearchRow {
    caption: String,
    widgets: Vec<gtk::Widget>,
}

fn settings_rows(card: &gtk::Box) -> Vec<SearchRow> {
    let mut rows: Vec<SearchRow> = Vec::new();
    for widget in std::iter::successors(card.first_child(), |child| child.next_sibling()).skip(1) {
        let caption = setting_caption(&widget).to_lowercase();
        // Standalone notes and validation feedback belong to the preceding editor.
        if widget.is::<gtk::Label>() {
            if let Some(row) = rows.last_mut() {
                row.caption.push('\n');
                row.caption.push_str(&caption);
                row.widgets.push(widget);
                continue;
            }
        }
        rows.push(SearchRow { caption, widgets: vec![widget] });
    }
    rows
}

pub fn open(parent: &gtk::ApplicationWindow, app: Rc<App>) {
    let win = gtk::Window::builder()
        .transient_for(parent)
        .modal(true)
        .destroy_with_parent(true)
        .title(app.tr("设置"))
        .default_width(820)
        .default_height(620)
        .build();

    let header = gtk::HeaderBar::new();
    header.set_show_title_buttons(true);
    let cancel_btn = gtk::Button::with_label(&app.tr("取消"));
    {
        let w = win.downgrade();
        cancel_btn.connect_clicked(move |_| {
            if let Some(w) = w.upgrade() {
                w.close();
            }
        });
    }
    let save = gtk::Button::with_label(&app.tr("保存"));
    save.add_css_class("suggested-action");
    header.pack_start(&cancel_btn);
    header.pack_end(&save);
    win.set_titlebar(Some(&header));

    let outer = gtk::Box::new(gtk::Orientation::Vertical, 0);
    let lookup = gtk::SearchEntry::new();
    lookup.set_placeholder_text(Some(&app.tr("搜索设置")));
    lookup.update_property(&[gtk::accessible::Property::Label(&app.tr("搜索设置"))]);
    lookup.set_margin_top(12);
    lookup.set_margin_start(16);
    lookup.set_margin_end(16);
    outer.append(&lookup);
    let split = gtk::Box::new(gtk::Orientation::Horizontal, 0);
    split.set_vexpand(true);

    let nav_items = gtk::Box::new(gtk::Orientation::Vertical, 4);
    nav_items.add_css_class("park-sidebar");
    let nav_scroll = gtk::ScrolledWindow::builder()
        .hscrollbar_policy(gtk::PolicyType::Never)
        .vexpand(true)
        .child(&nav_items)
        .build();
    nav_scroll.set_width_request(200);
    split.append(&nav_scroll);
    let divider = gtk::Separator::new(gtk::Orientation::Vertical);
    split.append(&divider);

    // Keep the whole width for the current pane in a narrow window.
    let menu_titles = gtk::StringList::new(&[]);
    let picker = gtk::DropDown::builder().model(&menu_titles).build();
    picker.set_margin_start(16);
    picker.set_margin_end(16);
    picker.set_margin_top(12);
    picker.update_property(&[gtk::accessible::Property::Label(&app.tr("设置"))]);
    outer.append(&picker);
    let switcher = picker.downgrade();
    let refresh = move |win: &gtk::Window| {
        let compact = win.default_width() < 680;
        nav_scroll.set_visible(!compact);
        divider.set_visible(!compact);
        if let Some(menu) = switcher.upgrade() {
            menu.set_visible(compact);
        }
    };
    refresh(&win);
    win.connect_default_width_notify(refresh);

    let stack = gtk::Stack::new();
    stack.set_hexpand(true);
    stack.set_vexpand(true);
    stack.set_transition_type(gtk::StackTransitionType::Crossfade);
    stack.set_transition_duration(0);
    let pane = gtk::Box::new(gtk::Orientation::Vertical, 0);
    pane.append(&stack);
    split.append(&pane);
    outer.append(&split);

    // Reserve feedback space in the current section only. Displaying an
    // error must not push the selected sidebar row out of view.
    let status = gtk::Label::builder().accessible_role(gtk::AccessibleRole::Status).build();
    status.set_xalign(0.0);
    status.set_wrap(true);
    status.set_margin_start(16);
    status.set_margin_end(16);
    status.set_margin_top(6);
    status.set_margin_bottom(8);
    status.set_visible(false);
    status.connect_label_notify(|lbl| {
        lbl.set_visible(!lbl.text().is_empty());
    });
    pane.append(&status);
    win.set_child(Some(&outer));

    let nav_buttons: Rc<std::cell::RefCell<Vec<gtk::Button>>> = Rc::default();
    let mut cards = Vec::new();
    let menu_indices = Rc::new(std::cell::RefCell::new(Vec::new()));
    let mut group = |key: &str| {
        let title = app.tr(key);
        let page_body = gtk::Box::new(gtk::Orientation::Vertical, 14);
        page_body.set_margin_start(22);
        page_body.set_margin_end(22);
        page_body.set_margin_top(18);
        page_body.set_margin_bottom(22);
        let card = section(&page_body, &title);
        let page_scroll = gtk::ScrolledWindow::builder()
            .hscrollbar_policy(gtk::PolicyType::Never)
            .vexpand(true)
            .child(&page_body)
            .build();
        page_scroll.add_css_class("park-workspace");
        stack.add_child(&page_scroll);

        let nav_lbl = gtk::Label::new(Some(&title));
        nav_lbl.set_xalign(0.0);
        nav_lbl.set_ellipsize(gtk::pango::EllipsizeMode::End);
        let jump = gtk::Button::builder().child(&nav_lbl).build();
        jump.add_css_class("flat");
        jump.add_css_class("park-sidebar-row");
        let index = nav_buttons.borrow().len() as u32;
        menu_titles.append(&title);
        cards.push((title, card.clone()));
        menu_indices.borrow_mut().push(index);
        let indices = menu_indices.clone();
        let menu = picker.downgrade();
        let is_first = index == 0;
        if is_first {
            jump.add_css_class("park-sidebar-active");
            stack.set_visible_child(&page_scroll);
        }
        nav_buttons.borrow_mut().push(jump.clone());
        let (target_page, target_stack, all_btns) = (
            page_scroll.downgrade(),
            stack.downgrade(),
            nav_buttons.clone(),
        );
        jump.connect_clicked(move |clicked| {
            for btn in all_btns.borrow().iter() {
                btn.remove_css_class("park-sidebar-active");
            }
            clicked.add_css_class("park-sidebar-active");
            if let Some(menu) = menu.upgrade() {
                let pos = indices.borrow().iter().position(|&i| i == index);
                if let Some(pos) = pos {
                    if menu.selected() != pos as u32 { menu.set_selected(pos as u32); }
                }
            }
            if let (Some(page), Some(stack)) = (target_page.upgrade(), target_stack.upgrade()) {
                stack.set_visible_child(&page);
            }
        });
        nav_items.append(&jump);
        card
    };

    // Close on Escape
    let keys = gtk::EventControllerKey::new();
    let weak_esc = win.downgrade();
    let search_esc = lookup.downgrade();
    keys.connect_key_pressed(move |_, key, _, flags| {
        if flags == gtk::gdk::ModifierType::CONTROL_MASK
            && matches!(key.to_unicode(), Some('f' | 'F' | 'k' | 'K'))
        {
            if let Some(input) = search_esc.upgrade() {
                input.grab_focus();
                input.select_region(0, -1);
                return glib::Propagation::Stop;
            }
        }
        if key == gtk::gdk::Key::Escape {
            if let Some(input) = search_esc.upgrade().filter(|entry| !entry.text().is_empty()) {
                input.set_text("");
                return glib::Propagation::Stop;
            }
            if let Some(w) = weak_esc.upgrade() {
                w.close();
                return glib::Propagation::Stop;
            }
        }
        glib::Propagation::Proceed
    });
    win.add_controller(keys);

    // --- Section 1: 外观与浏览 ---
    let appearance = group("外观与浏览");

    let locales: Value =
        serde_json::from_str(&park_ffi::public_contract()).expect("packaged contract");
    let locales = locales["languages"].as_array().expect("packaged locales");
    let mut ids = vec![String::new()];
    let mut names = vec![app.tr("跟随系统")];
    for locale in locales {
        ids.push(locale["id"].as_str().unwrap().into());
        names.push(locale["name"].as_str().unwrap().into());
    }
    let language =
        gtk::DropDown::from_strings(&names.iter().map(String::as_str).collect::<Vec<_>>());
    let current_lang = app.pref_str("language");
    language.set_selected(ids.iter().position(|id| id == &current_lang).unwrap_or(0) as u32);
    field_row(&appearance, &app.tr("界面语言"), &language);

    let themes = ["跟随系统", "浅色", "深色"].map(|key| app.tr(key));
    let theme = gtk::DropDown::from_strings(&themes.each_ref().map(String::as_str));
    theme.set_selected(app.pref_u64("themeMode").unwrap_or(0).min(2) as u32);
    // Live theme preview as user changes the dropdown
    theme.connect_selected_notify(|dd| {
        crate::ui::theme::apply(dd.selected() as i64);
    });
    field_row(&appearance, &app.tr("主题"), &theme);

    let col_choices: [i64; 4] = [0, 2, 3, 4];
    let col_labels = [
        app.tr("自动"),
        "2".to_owned(),
        "3".to_owned(),
        "4".to_owned(),
    ];
    let grid_cols =
        gtk::DropDown::from_strings(&col_labels.iter().map(String::as_str).collect::<Vec<_>>());
    let cur_cols = app.pref_i64("gridColumns").unwrap_or(0);
    grid_cols.set_selected(col_choices.iter().position(|&c| c == cur_cols).unwrap_or(0) as u32);
    field_row(&appearance, &app.tr("每行列数"), &grid_cols);

    let preview = gtk::SpinButton::with_range(2., 8., 1.);
    let current_preview = app
        .pref_i64("previewColumns")
        .filter(|n| (2..=8).contains(n))
        .unwrap_or(6);
    preview.set_value(current_preview as f64);
    field_row(&appearance, &app.tr("每行预览数"), &preview);

    let prefer_latest = gtk::CheckButton::with_label(&app.tr("优先最新"));
    prefer_latest.set_active(app.pref("homePreferLatest") == true);
    appearance.append(&prefer_latest);

    let interests = gtk::Expander::new(Some(&app.tr("首页兴趣")));
    let flow = gtk::FlowBox::builder()
        .selection_mode(gtk::SelectionMode::None)
        .min_children_per_line(1)
        .max_children_per_line(3)
        .build();
    let order = serde_json::from_value(app.pref("domainOrder")).unwrap_or_default();
    let saved = app.pref("homeCategories");
    let categories: Vec<_> = park_ffi::discovery_domains(order, "all".into(), "all".into())
        .into_iter()
        .map(|id| {
            let choice = gtk::CheckButton::with_label(&app.tr(crate::app::category_name(&id)));
            let active = saved
                .as_array()
                .is_none_or(|ids| ids.is_empty() || ids.contains(&json!(id)));
            choice.set_active(active);
            flow.insert(&choice, -1);
            (id, choice, active)
        })
        .collect();
    interests.set_child(Some(&flow));
    appearance.append(&interests);

    let playback = group("播放设置");
    let seek = gtk::DropDown::from_strings(&["5", "10", "15", "30"]);
    let seconds = [5_i64, 10, 15, 30];
    seek.set_selected(
        seconds
            .iter()
            .position(|&v| Some(v) == app.pref_i64("videoDoubleTapSeekSeconds"))
            .unwrap_or(0) as u32,
    );
    field_row(&playback, &app.tr("双击快进/快退秒数"), &seek);
    let hold = gtk::DropDown::from_strings(&["2×", "3×", "4×"]);
    hold.set_selected(
        app.pref_i64("videoLongPressSpeed")
            .filter(|v| (2..=4).contains(v))
            .unwrap_or(2) as u32
            - 2,
    );
    field_row(&playback, &app.tr("长按倍速"), &hold);

    let reading = group("漫画");
    let comic_awake = gtk::CheckButton::with_label(&app.tr("阅读时保持屏幕常亮"));
    comic_awake.set_active(app.pref_bool("keepScreenOn"));
    reading.append(&comic_awake);

    let crop = gtk::CheckButton::with_label(&app.tr("裁剪白边"));
    crop.set_active(app.pref_bool("readerCrop"));
    reading.append(&crop);
    let split = gtk::CheckButton::with_label(&app.tr("拆分宽页"));
    split.set_active(app.pref_bool("readerSplitWide"));
    reading.append(&split);
    let tap = gtk::CheckButton::with_label(&app.tr("点击翻页"));
    tap.set_active(app.pref_bool("tapToPage"));
    reading.append(&tap);
    let layouts = [
        "自动（随阅读模式）",
        "左右分区",
        "L 形",
        "Kindle 式",
        "边缘",
        "已关闭",
    ]
    .map(|s| app.tr(s));
    let tap_layout =
        gtk::DropDown::from_strings(&layouts.iter().map(String::as_str).collect::<Vec<_>>());
    tap_layout.set_selected(app.pref_i64("readerTapLayout").unwrap_or(0).clamp(0, 5) as u32);
    field_row(&reading, &app.tr("点击区域"), &tap_layout);
    let invert_h = gtk::CheckButton::with_label(&app.tr("左右反转点击区域"));
    let invert_v = gtk::CheckButton::with_label(&app.tr("上下反转点击区域"));
    invert_h.set_active(app.pref_bool("readerTapInvertH"));
    invert_v.set_active(app.pref_bool("readerTapInvertV"));
    for control in [&invert_h, &invert_v] {
        reading.append(control);
        tap.bind_property("active", control, "sensitive")
            .sync_create()
            .build();
    }
    tap.bind_property("active", &tap_layout, "sensitive")
        .sync_create()
        .build();
    let grayscale = gtk::CheckButton::with_label(&app.tr("灰度"));
    grayscale.set_active(app.pref_bool("readerGrayscale"));
    reading.append(&grayscale);
    let invert = gtk::CheckButton::with_label(&app.tr("反色"));
    invert.set_active(app.pref_bool("readerInvert"));
    reading.append(&invert);
    let dim = gtk::SpinButton::with_range(0., 80., 5.);
    dim.set_value(app.pref_f64("readerDim").unwrap_or_default() * 100.);
    field_row(&reading, &format!("{} (%)", app.tr("调暗")), &dim);
    let warm = gtk::SpinButton::with_range(0., 50., 5.);
    warm.set_value(app.pref_f64("readerWarm").unwrap_or_default() * 100.);
    field_row(&reading, &format!("{} (%)", app.tr("护眼（暖色）")), &warm);
    let reset = gtk::Button::with_label(&app.tr("重置滤镜"));
    {
        let (gray, inverse, d, w) = (grayscale.clone(), invert.clone(), dim.clone(), warm.clone());
        reset.connect_clicked(move |_| {
            gray.set_active(false);
            inverse.set_active(false);
            d.set_value(0.);
            w.set_value(0.);
        });
    }
    reading.append(&reset);
    let reader_modes = [
        app.tr("上下滚动（条漫）"),
        app.tr("左右翻页（从左到右）"),
        app.tr("左右翻页（日漫，从右到左）"),
    ];
    let reader_mode =
        gtk::DropDown::from_strings(&reader_modes.iter().map(String::as_str).collect::<Vec<_>>());
    reader_mode.set_selected(app.pref_u64("readerMode").unwrap_or(1).min(2) as u32);
    field_row(&reading, &app.tr("默认阅读模式"), &reader_mode);

    let preload = gtk::SpinButton::with_range(0.0, 10.0, 1.0);
    preload.set_value(app.pref_u64("preloadPages").unwrap_or(2).min(10) as f64);
    field_row(&reading, &app.tr("预加载页数"), &preload);

    let comic = reading;
    let reading = group("小说");
    let novel_awake = gtk::CheckButton::with_label(&app.tr("阅读时保持屏幕常亮"));
    novel_awake.set_active(app.pref_bool("novelKeepScreenOn"));
    reading.append(&novel_awake);
    let speed = gtk::SpinButton::with_range(0.4, 1.6, 0.1);
    speed.set_value(app.pref_f64("novelSpeechRate").unwrap_or(0.5) * 2.);
    field_row(&reading, &app.tr("朗读速度"), &speed);
    let pixels = gtk::SpinButton::with_range(10., 100., 5.);
    pixels.set_value(app.pref_f64("novelAutoScroll").unwrap_or(30.));
    field_row(&reading, &app.tr("自动滚动速度"), &pixels);
    let novel_size = gtk::SpinButton::with_range(12.0, 42.0, 1.0);
    novel_size.set_value(
        app.pref_f64("novelFontSize")
            .unwrap_or(18.0)
            .clamp(12.0, 42.0),
    );
    field_row(&reading, &app.tr("小说字号"), &novel_size);

    let novel_theme_ids = ["system", "paper", "white", "green", "dark"];
    let novel_theme_labels = ["跟随系统", "纸张", "白色", "护眼绿", "夜间"].map(|k| app.tr(k));
    let novel_theme =
        gtk::DropDown::from_strings(&novel_theme_labels.each_ref().map(String::as_str));
    let cur_novel_theme = app.pref_str("novelTheme");
    novel_theme.set_selected(
        novel_theme_ids
            .iter()
            .position(|&id| id == cur_novel_theme)
            .unwrap_or(0) as u32,
    );
    field_row(&reading, &app.tr("小说主题"), &novel_theme);

    let downloads = group("书架与下载");
    let limits = gtk::Button::with_label(&app.tr("下载并发设置"));
    {
        let app = app.clone();
        let parent = parent.downgrade();
        limits.connect_clicked(move |_| {
            if let Some(parent) = parent.upgrade() {
                crate::media::download_limits(&parent, app.clone());
            }
        });
    }
    downloads.append(&limits);
    let pdf = gtk::SpinButton::with_range(0., 5000., 1.);
    pdf.set_value(app.pref_i64("pdfPagesPerFile").unwrap_or(0) as f64);
    field_row(
        &downloads,
        &format!(
            "PDF · {} (0 = {})",
            app.tr("每个文件最多页数"),
            app.tr("不限")
        ),
        &pdf,
    );

    let dest_line = gtk::Box::new(gtk::Orientation::Horizontal, 8);
    let destination = gtk::Entry::new();
    destination.set_editable(false);
    destination.set_hexpand(true);
    destination.set_placeholder_text(Some(&app.download_dir().to_string_lossy()));
    destination.set_text(&app.pref_str("downloadDirectory"));
    let folder = gtk::Button::with_label(&app.tr("下载位置"));
    {
        let (win, entry) = (win.downgrade(), destination.clone());
        folder.connect_clicked(move |_| {
            let Some(win) = win.upgrade() else { return };
            let entry = entry.clone();
            gtk::FileDialog::new().select_folder(
                Some(&win),
                gio::Cancellable::NONE,
                move |reply| {
                    if let Some(path) = reply.ok().and_then(|f| f.path()) {
                        if let Some(path) = path.to_str() {
                            entry.set_text(path);
                        }
                    }
                },
            );
        });
    }
    dest_line.append(&destination);
    dest_line.append(&folder);
    stacked_row(&downloads, &app.tr("下载位置"), &dest_line);
    let directory_error = field_feedback(&downloads, &destination);

    let search = group("搜索");
    let search_sites = search_choices(&search, &app);
    let network = group("网络");
    let data_modes = ["off", "standard", "super"];
    let data_labels = [app.tr("关"), app.tr("普通省流"), app.tr("超级省流")];
    let data_saving =
        gtk::DropDown::from_strings(&data_labels.iter().map(String::as_str).collect::<Vec<_>>());
    let cur_data = app.pref_str("dataSavingMode");
    data_saving.set_selected(data_modes.iter().position(|&m| m == cur_data).unwrap_or(0) as u32);
    field_row(&network, &app.tr("省流量模式"), &data_saving);

    let privacy = group("隐私与安全");

    let private = gtk::CheckButton::with_label(&app.tr("无痕模式"));
    private.set_active(app.incognito());
    privacy.append(&private);
    let suggestions = gtk::CheckButton::with_label(&app.tr("在线搜索联想"));
    suggestions.set_active(app.pref_bool("onlineSearchSuggestions"));
    privacy.append(&suggestions);
    let hint=gtk::Label::new(Some(&app.tr("开启后，输入中的关键词可能发送给多个站点。无痕模式下暂停。")));
    hint.set_xalign(0.);
    hint.set_wrap(true);
    hint.add_css_class("dim-label");
    privacy.append(&hint);

    let blur = gtk::CheckButton::with_label(&app.tr("在列表与预览中模糊所有封面"));
    blur.set_active(app.pref_bool("blurCovers"));
    privacy.append(&blur);

    let secure_screen = gtk::CheckButton::with_label(&app.tr("失去焦点时隐藏内容"));
    secure_screen.set_active(app.pref_bool("secureScreen"));
    privacy.append(&secure_screen);

    let app_lock = gtk::CheckButton::with_label(&app.tr("应用锁"));
    app_lock.set_active(app.pref_bool("appLock"));
    privacy.append(&app_lock);

    let lock_after_values = [0_i64, 60, 300, 900];
    let lock_after_labels = [
        app.tr("立即"),
        format!("{} 60", app.tr("后台自动锁定（秒）")),
        format!("{} 300", app.tr("后台自动锁定（秒）")),
        format!("{} 900", app.tr("后台自动锁定（秒）")),
    ];
    let lock_after = gtk::DropDown::from_strings(
        &lock_after_labels
            .iter()
            .map(String::as_str)
            .collect::<Vec<_>>(),
    );
    let current_lock_after = app.pref_i64("appLockAfter").unwrap_or(0);
    lock_after.set_selected(
        lock_after_values
            .iter()
            .position(|value| *value == current_lock_after)
            .unwrap_or(0) as u32,
    );
    field_row(&privacy, &app.tr("后台自动锁定（秒）"), &lock_after);

    let lock_pin = gtk::PasswordEntry::new();
    lock_pin.set_show_peek_icon(true);
    lock_pin.set_placeholder_text(Some(&app.tr("应用锁 PIN")));
    stacked_row(&privacy, &app.tr("应用锁 PIN"), &lock_pin);
    let pin_error = field_feedback(&privacy, &lock_pin);
    let lock_pin_confirmation = gtk::PasswordEntry::new();
    lock_pin_confirmation.set_show_peek_icon(true);
    lock_pin_confirmation.set_placeholder_text(Some(&app.tr("确认应用锁 PIN")));
    stacked_row(&privacy, &app.tr("确认应用锁 PIN"), &lock_pin_confirmation);
    let confirmation_error = field_feedback(&privacy, &lock_pin_confirmation);
    let reset = confirmation_error.clone();
    lock_pin.connect_changed(move |_| reset(""));
    let reset = pin_error.clone();
    app_lock.connect_toggled(move |_| reset(""));

    let filter = group("内容过滤");
    let blocked_works = blocked_items(&app, &filter, "blockedWorks", "已屏蔽作品");
    let blocked_authors = blocked_items(&app, &filter, "blockedAuthors", "已屏蔽作者");
    let presets = edit_presets(&app, &filter);
    let blocked = gtk::TextView::new();
    blocked.set_wrap_mode(gtk::WrapMode::WordChar);
    blocked.set_accepts_tab(false);
    let blocked_scroll = gtk::ScrolledWindow::builder()
        .child(&blocked)
        .min_content_height(88)
        .build();
    let words = app
        .pref("blockedTags")
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(Value::as_str)
        .collect::<Vec<_>>()
        .join("\n");
    blocked.buffer().set_text(&words);
    stacked_row(&filter, &app.tr("屏蔽标签"), &blocked_scroll);

    let auto_app = gtk::CheckButton::with_label(&app.tr("启动时检查软件更新"));
    let auto_sources = gtk::CheckButton::with_label(&app.tr("启动时检查插件更新"));
    auto_app.set_active(app.pref("autoAppUpdates") != false);
    auto_sources.set_active(app.pref("autoSourceUpdates") != false);
    let auto_controls = [auto_app.clone(), auto_sources.clone()];
    let auto_new = gtk::CheckButton::with_label(&app.tr("自动下载新章节"));
    auto_new.set_active(app.pref_bool("autoDownloadNew"));
    downloads.append(&auto_new);
    let subscriptions = group("订阅与通知");
    let checks = gtk::CheckButton::with_label(&app.tr("自动检查订阅更新"));
    checks.set_active(app.pref_i64("subscriptionUpdateHours") != Some(0));
    subscriptions.append(&checks);
    let notify = gtk::CheckButton::with_label(&app.tr("订阅通知"));
    notify.set_active(app.pref_bool("subscriptionNotifications"));
    subscriptions.append(&notify);
    let proxy = gtk::Entry::new();
    let saved_proxy = crate::app::saved_proxy();
    proxy.set_text(&saved_proxy);
    proxy.set_placeholder_text(Some("192.168.1.1:8080"));
    stacked_row(&network, &app.tr("HTTP 代理"), &proxy);
    let proxy_error = field_feedback(&network, &proxy);
    let proxy_note = gtk::Label::new(Some(&app.tr("填写主机:端口，留空跟随系统。重启应用后生效。")));
    proxy_note.set_wrap(true);
    network.append(&proxy_note);
    let doh = gtk::Entry::new();
    let saved_doh = crate::app::saved_doh();
    doh.set_text(&saved_doh);
    doh.set_placeholder_text(Some("https://dns.google/dns-query"));
    stacked_row(&network, &app.tr("自定义 DoH"), &doh);
    let doh_error = field_feedback(&network, &doh);
    let hint = gtk::Label::new(Some(
        &app.tr("优先通过此服务解析站点和媒体域名，失败时不回退。留空恢复默认。"),
    ));
    hint.set_wrap(true);
    network.append(&hint);
    let dns = gtk::CheckButton::with_label(&app.tr("备用 DNS"));
    dns.set_active(app.pref_bool("siteDnsFallback"));
    dns.set_sensitive(saved_doh.is_empty());
    let fallback = dns.clone();
    doh.connect_changed(move |field| fallback.set_sensitive(field.text().trim().is_empty()));
    network.append(&dns);
    let note = gtk::Label::new(Some(
        &app.tr("原生请求解析失败时，通过 HTTPS 将站点或媒体域名发送给 Google。"),
    ));
    note.set_wrap(true);
    network.append(&note);
    let translate_search = gtk::CheckButton::with_label(&app.tr("自动翻译搜索关键词"));
    translate_search.set_active(app.pref_bool("autoTranslateSearch"));
    translate_search.set_tooltip_text(Some(&app.tr("按站点语言补充译词，无痕模式下暂停")));
    network.append(&translate_search);
    let auto_translate = gtk::CheckButton::with_label(&app.tr("自动翻译可见内容"));
    auto_translate.set_active(app.pref_bool("autoTranslateContent"));
    network.append(&auto_translate);
    let translation_note = gtk::Label::new(Some(&app.tr("内置翻译会将所选标题、简介、标签、评论、正文、字幕、弹幕及搜索词发送至 Google 翻译。若遇限流或连接故障，相关文字会发送至微软翻译。命中当前语言词包的内容、账号凭据、Cookie 和阅读记录不会发送。")));
    translation_note.set_wrap(true);
    network.append(&translation_note);
    let intervals = [0_i64, 12, 24, 72, 168];
    let choices = ["关", "每 12 小时", "每天", "每 3 天", "每周"].map(|key| app.tr(key));
    let automatic = gtk::DropDown::from_strings(&choices.each_ref().map(String::as_str));
    let original_hours = app.pref_i64("autoBackupHours").unwrap_or(24);
    automatic.set_selected(
        intervals
            .iter()
            .position(|&h| h == original_hours)
            .unwrap_or(2) as u32,
    );
    let sections = [
        appearance,
        playback,
        comic,
        reading,
        downloads,
        network,
        privacy,
        filter,
        subscriptions,
    ];
    let initial = form_values(&sections, &automatic);
    let sites = search_sites.clone();
    let interval = automatic.clone();
    let saved = guard_edits(&win, &app, move || {
        form_values(&sections, &interval) != initial
            || sites.borrow().iter().any(|(_, field, active)| field.is_active() != *active)
    });
    // Save button handler (live in-place save, NO app force-quit!)
    {
        let (app, win, status, parent_weak) = (
            app.clone(),
            win.downgrade(),
            status.clone(),
            parent.downgrade(),
        );
        let old_lang = current_lang;
        let automatic = automatic.clone();
        let pages = nav_buttons.clone();
        let lookup = lookup.downgrade();
        let reveal = Rc::new(move |field: &gtk::Widget| {
            if let Some(input) = lookup.upgrade() { input.set_text(""); }
            if let Some(page) = field.ancestor(gtk::ScrolledWindow::static_type()) {
                let mut widget = page;
                while let Some(parent) = widget.parent() {
                    if let Ok(stack) = parent.clone().downcast::<gtk::Stack>() {
                        if let Some(index) = (0..stack.pages().n_items()).find(|&i| {
                            stack.pages().item(i).and_downcast::<gtk::StackPage>()
                                .is_some_and(|p| p.child() == widget)
                        }) {
                            let jump = pages.borrow().get(index as usize).cloned();
                            if let Some(jump) = jump { jump.emit_clicked(); }
                        }
                        break;
                    }
                    widget = parent;
                }
            }
            field.grab_focus();
        });
        save.connect_clicked(move |_| {
            let Some(win) = win.upgrade() else { return };
            status.set_label("");
            let buf = blocked.buffer();
            let text = buf.text(&buf.start_iter(), &buf.end_iter(), false);
            let tags = text
                .lines()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_owned)
                .collect::<Vec<_>>();
            if tags
                .iter()
                .any(|tag| park_ffi::block_rule_error(tag.clone()).is_some())
            {
                status.set_label(&app.tr("屏蔽规则无效"));
                reveal(blocked.upcast_ref());
                return;
            }
            let rules = match presets() {
                Ok(rules) => rules,
                Err(field) => {
                    status.set_label(&app.tr("屏蔽规则无效"));
                    reveal(&field);
                    return;
                }
            };
            let new_lang = ids[language.selected() as usize].clone();
            let mode = data_modes[data_saving.selected() as usize];
            let chosen_cols = col_choices[grid_cols.selected() as usize];
            let chosen_reader = reader_mode.selected() as i64;
            let chosen_preload = preload.value_as_int();
            let chosen_novel_size = novel_size.value();
            let chosen_novel_theme = novel_theme_ids[novel_theme.selected() as usize];
            let dest_dir = destination.text().as_str().to_owned();
            let app_lock_enabled = app_lock.is_active();
            let app_lock_after = lock_after_values[lock_after.selected() as usize];
            let pin = lock_pin.text().as_str().trim().to_owned();
            let pin_confirmation = lock_pin_confirmation.text().as_str().trim().to_owned();
            if app_lock_enabled && pin.is_empty() && !crate::app::has_lock_pin() {
                pin_error(&app.tr("应用锁需要设置 PIN"));
                reveal(lock_pin.upcast_ref());
                return;
            }
            if !pin.is_empty() && pin != pin_confirmation {
                confirmation_error(&app.tr("两次输入的密码不一致"));
                reveal(lock_pin_confirmation.upcast_ref());
                return;
            }
            let endpoint = doh.text().trim().to_owned();
            if !park_ffi::valid_site_doh(endpoint.clone()) {
                doh_error(&app.tr("请输入有效的公网 HTTPS DoH 地址"));
                reveal(doh.upcast_ref());
                return;
            }
            let address = proxy.text().trim().to_owned();
            if crate::app::parse_proxy(&address).is_err() {
                proxy_error(&app.tr("代理地址格式无效，请填写主机:端口"));
                reveal(proxy.upcast_ref());
                return;
            }
            let proxy_changed = address != saved_proxy;
            let needs_restart_note = new_lang != old_lang || proxy_changed;

            let mut prefs: Vec<(String, Value)> = vec![
                ("keepScreenOn".into(), json!(comic_awake.is_active())),
                ("novelKeepScreenOn".into(), json!(novel_awake.is_active())),
                ("novelSpeechRate".into(), json!(speed.value() / 2.)),
                ("novelAutoScroll".into(), json!(pixels.value())),
                ("pdfPagesPerFile".into(), json!(pdf.value_as_int())),
                ("language".into(), json!(new_lang)),
                ("themeMode".into(), json!(theme.selected() as i64)),
                ("gridColumns".into(), json!(chosen_cols)),
                ("dataSavingMode".into(), json!(mode)),
                ("readerCrop".into(), json!(crop.is_active())),
                (
                    "videoDoubleTapSeekSeconds".into(),
                    json!(seconds[seek.selected() as usize]),
                ),
                ("videoLongPressSpeed".into(), json!(hold.selected() + 2)),
                ("readerSplitWide".into(), json!(split.is_active())),
                ("tapToPage".into(), json!(tap.is_active())),
                ("readerTapLayout".into(), json!(tap_layout.selected())),
                ("readerTapInvertH".into(), json!(invert_h.is_active())),
                ("readerTapInvertV".into(), json!(invert_v.is_active())),
                ("readerGrayscale".into(), json!(grayscale.is_active())),
                ("readerInvert".into(), json!(invert.is_active())),
                ("readerDim".into(), json!(dim.value() / 100.)),
                ("readerWarm".into(), json!(warm.value() / 100.)),
                ("readerMode".into(), json!(chosen_reader)),
                ("preloadPages".into(), json!(chosen_preload)),
                ("novelFontSize".into(), json!(chosen_novel_size)),
                ("novelTheme".into(), json!(chosen_novel_theme)),
                ("incognito".into(), json!(private.is_active())),
            ("onlineSearchSuggestions".into(),json!(suggestions.is_active())),
                ("blurCovers".into(), json!(blur.is_active())),
                ("secureScreen".into(), json!(secure_screen.is_active())),
                ("appLock".into(), json!(app_lock_enabled)),
                ("appLockAfter".into(), json!(app_lock_after)),
                ("blockedTags".into(), json!(tags)),
                ("blockPresets".into(), rules),
                ("downloadDirectory".into(), json!(dest_dir)),
                (
                    "subscriptionNotifications".into(),
                    json!(notify.is_active()),
                ),
                ("autoAppUpdates".into(), json!(auto_app.is_active())),
                ("autoSourceUpdates".into(), json!(auto_sources.is_active())),
                ("autoDownloadNew".into(), json!(auto_new.is_active())),
                ("siteDnsFallback".into(), json!(dns.is_active())),
                (
                    "autoTranslateSearch".into(),
                    json!(translate_search.is_active()),
                ),
                ("autoTranslateContent".into(), json!(auto_translate.is_active())),
            ];
            if let Some(&hours) = intervals.get(automatic.selected() as usize) {
                if hours != original_hours {
                    prefs.push(("autoBackupHours".into(), json!(hours)));
                }
            }
            if categories
                .iter()
                .any(|(_, choice, active)| choice.is_active() != *active)
            {
                let selected: Vec<_> = categories
                    .iter()
                    .filter(|(_, choice, _)| choice.is_active())
                    .map(|(id, _, _)| id)
                    .collect();
                if selected.is_empty() {
                    status.set_label(&app.tr("选择分类"));
                    interests.set_expanded(true);
                    reveal(interests.upcast_ref());
                    return;
                }
                prefs.push(("homeCategories".into(), json!(selected)));
            }
            if checks.is_active() != (app.pref_i64("subscriptionUpdateHours") != Some(0)) {
                prefs.push((
                    "subscriptionUpdateHours".into(),
                    json!(if checks.is_active() { 6 } else { 0 }),
                ));
            }
            if i64::from(preview.value_as_int()) != current_preview {
                prefs.push(("previewColumns".into(), json!(preview.value_as_int())));
            }
            if prefer_latest.is_active() != (app.pref("homePreferLatest") == true) {
                prefs.push(("homePreferLatest".into(), json!(prefer_latest.is_active())));
            }
            let mut excluded = app.exclusions.borrow().clone();
            let mut sites_changed = false;
            for (key, check, initial) in search_sites.borrow().iter() {
                if check.is_active() == *initial {
                    continue;
                }
                excluded.retain(|v| v != key);
                if !check.is_active() {
                    excluded.push(key.clone());
                }
                sites_changed = true;
            }
            if sites_changed {
                prefs.push(("aggregateExcluded".into(), json!(excluded)));
            }
            if let Some(update) = blocked_works() {
                prefs.push(update);
            }
            if let Some(update) = blocked_authors() {
                prefs.push(update);
            }
            let prefs_for_disk = prefs.clone();
            let pin_for_disk = pin.clone();
            let directory_error = directory_error.clone();
            let (saved, reveal, destination) = (saved.clone(), reveal.clone(), destination.clone());
            let root = app.data.join("park");
            let (app_ref, status, parent_weak) = (app.clone(), status.clone(), parent_weak.clone());
            win.set_sensitive(false);
            glib::spawn_future_local(async move {
                let result = gio::spawn_blocking(move || -> Result<(), &'static str> {
                    if let Some(dir) = prefs_for_disk
                        .iter()
                        .find(|(k, _)| k == "downloadDirectory")
                        .and_then(|(_, v)| v.as_str())
                        .filter(|dir| !dir.is_empty())
                    {
                        tempfile::NamedTempFile::new_in(dir).map_err(|_| "下载目录无效")?;
                    }
                    if !prefs_for_disk
                        .iter()
                        .all(|(key, v)| park_domain::settings::valid(key, v))
                    {
                        return Err("操作失败，请重试");
                    }
                    let _gate = park_storage::recovery::gate(&root, true)
                        .map_err(|_| "操作失败，请重试")?;
                    crate::app::save_settings_bundle(
                        &root, prefs_for_disk, app_lock_enabled, &pin_for_disk, &endpoint,
                        proxy_changed.then_some(address.as_str()),
                    )?;
                    park_ffi::configure_site_doh(endpoint);
                    Ok(())
                })
                .await;
                win.set_sensitive(true);
                match result {
                    Ok(Ok(())) => {
                        if sites_changed {
                            *app_ref.exclusions.borrow_mut() = excluded;
                        }
                        app_ref.apply_preferences(prefs);
                        let msg = if needs_restart_note {
                            app_ref.tr("已保存。重启应用后生效。")
                        } else {
                            app_ref.tr("已保存")
                        };
                        status.set_label(&msg);
                        if let Some(p) = parent_weak.upgrade() {
                            crate::ui::show_toast(&p, &msg);
                        }
                        saved.set(true);
                        win.close();
                    }
                    Ok(Err(err_key)) => {
                        if err_key == "下载目录无效" {
                            directory_error(&app_ref.tr(err_key));
                            reveal(destination.upcast_ref());
                        } else {
                            status.set_label(&app_ref.tr(err_key));
                        }
                    }
                    Err(_) => {
                        status.set_label(&app_ref.tr("操作失败，请重试"));
                    }
                }
            });
        });
    }

    // --- Section 5: 备份与恢复 ---
    let backup_sec = group("备份与恢复");
    field_row(&backup_sec, &app.tr("自动备份"), &automatic);
    let schedule = gtk::Label::builder().xalign(0.).wrap(true).build();
    schedule.add_css_class("dim-label");
    backup_sec.append(&schedule);
    let describe = {
        let state = app.clone();
        move |field: &gtk::DropDown| {
            let hours = intervals.get(field.selected() as usize).copied().unwrap_or(0);
            schedule.set_visible(hours > 0);
            if hours == 0 { return; }
            let now = glib::real_time() / 1000;
            let last = state.pref_i64("lastAutoBackup").unwrap_or(0);
            let due = last.saturating_add(hours * 3_600_000);
            let date = (last > 0 && last <= now && due > now)
                .then(|| glib::DateTime::from_unix_local(due / 1000)
                    .and_then(|d| d.format("%Y-%m-%d %H:%M")).ok()).flatten();
            let timing = match date {
                Some(value) => state.tr("下次备份最早时间为 {time}").replace("{time}", value.as_str()),
                None => state.tr("下次检查时尝试备份"),
            };
            schedule.set_label(&[
                timing,
                state.tr("打开应用或回到前台时检查备份间隔；应用关闭时不会执行后台定时备份"),
                state.tr("新自动备份使用本机密钥加密，仅可在本机恢复。"),
            ].join("\n"));
        }
    };
    describe(&automatic);
    automatic.connect_selected_notify(describe);
    let credentials = gtk::CheckButton::with_label(&app.tr("站点登录与确认状态"));
    backup_sec.append(&credentials);
    let encrypt = gtk::CheckButton::with_label(&app.tr("密码加密"));
    encrypt.set_active(true);
    backup_sec.append(&encrypt);
    let required = encrypt.clone();
    credentials.connect_toggled(move |check| {
        if check.is_active() {
            required.set_active(true);
        }
        required.set_sensitive(!check.is_active());
    });
    let backup_actions = gtk::Box::new(gtk::Orientation::Horizontal, 8);
    for restore in [false, true] {
        let encrypt = encrypt.clone();
        let key = if restore {
            "从此备份恢复"
        } else {
            "创建备份"
        };
        let button = gtk::Button::with_label(&app.tr(key));
        backup_actions.append(&button);
        let (app, win, status, credentials, parent_weak) = (
            app.clone(),
            win.downgrade(),
            status.clone(),
            credentials.clone(),
            parent.downgrade(),
        );
        button.connect_clicked(move |_| {
            let Some(win) = win.upgrade() else { return };
            let protected = restore || credentials.is_active() || encrypt.is_active();
            let chooser = gtk::FileDialog::builder()
                .modal(true)
                .title(app.tr(key))
                .build();
            let (state, status, include, parent_weak) = (
                app.clone(),
                status.clone(),
                credentials.is_active(),
                parent_weak.clone(),
            );
            glib::spawn_future_local(async move {
                let file = if restore {
                    chooser.open_future(Some(&win)).await
                } else {
                    chooser.select_folder_future(Some(&win)).await
                };
                let Some(path) = file
                    .ok()
                    .and_then(|file| file.path())
                    .and_then(|p| p.into_os_string().into_string().ok())
                else {
                    return;
                };
                let mut secret = if protected {
                    let Some(secret) = backup_password(&win, &state, restore).await else { return; };
                    secret
                } else {
                    None
                };
                let guard = win
                    .transient_for()
                    .and_then(|w| w.application())
                    .map(|a| a.hold());
                let preview = if restore {
                    let store = state.store.clone();
                    let file = path.clone();
                    let password = secret.take();
                    status.set_label(&state.tr("加载中"));
                    win.set_sensitive(false);
                    let result = gio::spawn_blocking(move || {
                        store.preview_backup(file, password, Request::new())
                    }).await;
                    win.set_sensitive(true);
                    if !win.is_mapped() { return; }
                    let decoded = match result {
                        Ok(Ok(archive)) => archive,
                        Ok(Err(park_ffi::StorageError::InvalidBackup)) => {
                            status.set_label(&state.tr("密码或本机密钥不匹配，或备份文件无效。"));
                            return;
                        }
                        _ => {
                            status.set_label(&state.tr("无法预览备份，请重试"));
                            return;
                        }
                    };
                    status.set_label("");
                    let file_name = std::path::Path::new(&path).file_name()
                        .and_then(|name| name.to_str()).unwrap_or_default();
                    let confirm = gtk::AlertDialog::builder()
                        .modal(true)
                        .message(state.tr("恢复备份？"))
                        .detail(restore_summary(&state, file_name, decoded.sections()))
                        .buttons([state.tr("取消"), state.tr("从此备份恢复")])
                        .cancel_button(0)
                        .default_button(0)
                        .build();
                    if confirm.choose_future(Some(&win)).await != Ok(1) || !win.is_mapped() {
                        return;
                    }
                    Some(decoded)
                } else {
                    None
                };
                win.set_deletable(false);
                win.set_sensitive(false);
                let (store, browser, polyfills) = (
                    state.store.clone(),
                    state.browser.clone(),
                    state.polyfills.clone(),
                );
                let result = gio::spawn_blocking(move || {
                    let request = Request::new();
                    if let Some(preview) = preview {
                        return store
                            .restore_preview(preview, polyfills, Box::new(browser), request)
                            .map_err(|_| ());
                    } else {
                        let stamp = glib::DateTime::now_local()
                            .and_then(|dt| dt.format("%Y%m%d_%H%M%S"))
                            .map_err(|_| ())?;
                        let scope = if include {
                            BackupScope::WithCredentials
                        } else {
                            BackupScope::Manual
                        };
                        store
                            .create_backup(
                                path,
                                stamp.into(),
                                scope,
                                true,
                                true,
                                true,
                                secret,
                                request,
                            )
                            .map_err(|_| ())?;
                    }
                    Ok(Vec::new())
                })
                .await;
                if let Ok(Ok(sources)) = &result {
                    if restore {
                        // The old form contains the entire preferences snapshot. Never re-enable it.
                        let application = win.transient_for().and_then(|parent| parent.application());
                        let mut detail = state.tr("恢复已完成。请退出并重新打开应用，使恢复的设置生效。");
                        if !sources.is_empty() {
                            detail.push_str(&format!("\n\n{}\n",state.tr("以下站点需要重新安装")));
                            for source in sources {
                                detail.push_str(&format!("{}  {}\n", source.key, source.url));
                            }
                        }
                        let dialog = gtk::AlertDialog::builder()
                            .message(state.tr("恢复完成")).detail(detail).modal(true)
                            .buttons([state.tr("退出")]).default_button(0).build();
                        let _ = dialog.choose_future(Some(&win)).await;
                        win.destroy();
                        if let Some(application) = application { application.quit(); }
                        drop(guard);
                        return;
                    }
                    let msg = state.tr("备份已保存");
                    status.set_label(&msg);
                    if let Some(p) = parent_weak.upgrade() {
                        crate::ui::show_toast(&p, &msg);
                    }
                } else {
                    status.set_label(&state.tr("操作失败，请重试"));
                }
                win.set_deletable(true);
                win.set_sensitive(true);
                drop(guard);
            });
        });
    }
    backup_sec.append(&backup_actions);

    // --- Section 6: 存储与诊断 ---
    let maintenance_sec = group("存储空间");
    storage(&maintenance_sec, &win, &app);
    let about = group("关于");
    for control in auto_controls { about.append(&control); }
    crate::ui::updates::controls(&about, &win, &app);
    crate::diagnostics::controls(&about, &win, &app, &status);

    // Restore theme if user closes settings without saving
    {
        let app_close = app.clone();
        win.connect_close_request(move |_| {
            crate::ui::theme::apply(app_close.pref_i64("themeMode").unwrap_or(0));
            glib::Propagation::Proceed
        });
    }

    let empty = gtk::Label::new(Some(&app.tr("没有结果")));
    empty.set_visible(false);
    empty.set_margin_top(16);
    pane.prepend(&empty);
    let indexed: Vec<_> = cards.into_iter()
        .map(|(title, card)| (title, settings_rows(&card))).collect();
    picker.set_selected(0);
    let indices = menu_indices.clone();
    let buttons = nav_buttons.clone();
    let changed = picker.connect_selected_notify(move |menu| {
        let index = indices.borrow().get(menu.selected() as usize).copied();
        if let Some(index) = index {
            let jump = &buttons.borrow()[index as usize];
            if !jump.has_css_class("park-sidebar-active") { jump.emit_clicked(); }
        }
    });
    lookup.connect_changed(move |entry| {
        let term = entry.text().trim().to_lowercase();
        let buttons = nav_buttons.borrow();
        let mut titles = Vec::new();
        let mut indices = Vec::new();
        for (index, (title, rows)) in indexed.iter().enumerate() {
            let all = title.to_lowercase().contains(&term);
            let mut any = all;
            for row in rows {
                let show = all || row.caption.contains(&term);
                any |= show;
                for widget in &row.widgets {
                    // Notes may have their own visibility condition (e.g. a validation error).
                    if widget.is::<gtk::Label>() { widget.set_child_visible(show); }
                    else { widget.set_visible(show); }
                }
            }
            buttons[index].set_visible(any);
            if any {
                titles.push(title.as_str());
                indices.push(index as u32);
            }
        }
        let selected = indices.iter().position(|&i| buttons[i as usize].has_css_class("park-sidebar-active"))
            .unwrap_or(0);
        let target = indices.get(selected).copied();
        empty.set_visible(target.is_none());
        stack.set_visible(target.is_some());
        picker.set_sensitive(target.is_some());
        picker.block_signal(&changed);
        menu_titles.splice(0, menu_titles.n_items(), &titles);
        *menu_indices.borrow_mut() = indices;
        picker.set_selected(selected as u32);
        picker.unblock_signal(&changed);
        if let Some(index) = target { buttons[index as usize].emit_clicked(); }
    });
    // Give GTK a non-editable initial target before it chooses the first entry.
    win.present();
    cancel_btn.grab_focus();
}

// Keep changes in the settings draft until Save. Only remove matching records,
// so an edit made in a work detail window is not replaced by an older snapshot.
fn blocked_items(
    app: &Rc<App>,
    body: &gtk::Box,
    key: &'static str,
    title: &str,
) -> impl Fn() -> Option<(String, Value)> {
    let initial = app.pref(key);
    let panel = gtk::Expander::new(Some(&app.tr(title)));
    let options = gtk::Box::new(gtk::Orientation::Vertical, 4);
    let mut rows = Vec::new();
    for (id, entry) in initial.as_object().into_iter().flatten() {
        let name = entry
            .as_str()
            .or_else(|| entry["name"].as_str())
            .unwrap_or(id);
        let check = gtk::CheckButton::with_label(&format!("{} · {}", name, id));
        check.set_active(true);
        if let Some(label) = check.child().and_downcast::<gtk::Label>() {
            label.set_wrap(true);
            label.set_wrap_mode(gtk::pango::WrapMode::WordChar);
        }
        options.append(&check);
        rows.push((id.clone(), check));
    }
    if !rows.is_empty() {
        panel.set_child(Some(&options));
        body.append(&panel);
    }
    let app = app.clone();
    move || {
        let mut current = app.pref(key);
        let mut changed = false;
        let entries = current.as_object_mut()?;
        for (id, check) in &rows {
            if !check.is_active() && entries.get(id) == initial.get(id) {
                changed |= entries.remove(id).is_some();
            }
        }
        changed.then(|| (key.to_owned(), current))
    }
}

type SiteToggles = Rc<std::cell::RefCell<Vec<(Value, gtk::CheckButton, bool)>>>;

fn search_choices(body: &gtk::Box, app: &Rc<App>) -> SiteToggles {
    let choices = SiteToggles::default();
    let panel = gtk::Expander::new(Some(&app.tr("参与搜索的站点")));
    body.append(&panel);
    let (app, fields) = (app.clone(), choices.clone());
    panel.connect_expanded_notify(move |panel| {
        if !panel.is_expanded() || panel.child().is_some() {
            return;
        }
        let status = gtk::Label::new(Some(&app.tr("加载中…")));
        panel.set_child(Some(&status));
        let service = app.service.clone();
        let (app, panel, fields) = (app.clone(), panel.downgrade(), fields.clone());
        glib::spawn_future_local(async move {
            let result = gio::spawn_blocking(move || {
                let raw = service.discovery_sources(Request::new()).ok()?;
                serde_json::from_str::<Vec<Value>>(&raw).ok()
            })
            .await;
            let Some(panel) = panel.upgrade() else { return };
            let Ok(Some(sites)) = result else {
                status.set_label(&app.tr("加载失败"));
                return;
            };
            let options = gtk::Box::new(gtk::Orientation::Vertical, 4);
            for site in sites.iter().filter(|site| crate::ui::searchable(site)) {
                let Some(key) = site["key"].as_str() else {
                    continue;
                };
                let check = gtk::CheckButton::with_label(site["name"].as_str().unwrap_or(key));
                let active = !app.exclusions.borrow().contains(&site["key"]);
                check.set_active(active);
                options.append(&check);
                fields
                    .borrow_mut()
                    .push((site["key"].clone(), check, active));
            }
            if fields.borrow().is_empty() {
                status.set_label(&app.tr("这个范围没有可搜索的站点"));
            } else {
                panel.set_child(Some(&options));
            }
        });
    });
    choices
}

fn storage(body: &gtk::Box, win: &gtk::Window, app: &Rc<App>) {
    let panel = gtk::Expander::new(Some(&app.tr("存储空间")));
    let categories = ["书库数据库", "自动备份", "主页数据缓存", "媒体缓存", "下载"]
        .map(|key| app.tr(key));
    panel.set_tooltip_text(Some(&categories.join(" · ")));
    let content = gtk::Box::new(gtk::Orientation::Vertical, 8);
    panel.set_child(Some(&content));
    body.append(&panel);
    let info = gtk::Label::new(None);
    info.set_xalign(0.);
    info.set_wrap(true);
    content.append(&info);
    let status = gtk::Label::new(None);
    status.set_xalign(0.);
    let refresh = gtk::Button::with_label(&app.tr("刷新"));
    refresh.set_halign(gtk::Align::Start);
    let weak = refresh.downgrade();
    panel.connect_expanded_notify(move |p| {
        if p.is_expanded() {
            if let Some(b) = weak.upgrade() {
                b.emit_clicked();
            }
        }
    });
    let state = app.clone();
    let group = content.downgrade();
    let refreshing = Rc::new(std::cell::Cell::new(false));
    let pending = refreshing.clone();
    refresh.connect_clicked(move |_| {
        let Some(group) = group.upgrade() else {
            return;
        };
        if !group.is_sensitive() || refreshing.replace(true) {
            return;
        }
        let (app, info, refreshing) = (state.clone(), info.clone(), refreshing.clone());
        let initial = info.text().is_empty();
        if initial {
            group.set_sensitive(false);
            info.set_label(&app.tr("加载中…"));
        }
        glib::spawn_future_local(async move {
            let (store, cache, backups) = (
                app.store.clone(),
                app.cache.clone(),
                app.data.join("backups"),
            );
            let usage = gio::spawn_blocking(move || {
                store.storage_usage(
                    cache.to_string_lossy().into(),
                    backups.to_string_lossy().into(),
                )
            })
            .await;
            refreshing.set(false);
            if initial {
                group.set_sensitive(true);
            }
            let Ok(Ok(record)) = usage else {
                info.set_label(&app.tr("加载失败"));
                return;
            };
            let mut lines = vec![];
            for (key, size) in [
                ("书库数据库", record.database),
                ("自动备份", record.backups),
                ("主页数据缓存", record.home_cache),
                ("媒体缓存", record.media_cache),
                ("下载", record.downloads.values().sum()),
            ] {
                lines.push(format!("{}   {}", app.tr(key), glib::format_size(size)));
            }
            if record.unavailable > 0 {
                lines.push(app.tr("离线文件不可用，请检查存储位置后重试"));
            }
            info.set_label(&lines.join("\n"));
        });
    });
    content.append(&refresh);
    let clear_bar = gtk::Box::new(gtk::Orientation::Horizontal, 8);
    for (name, home) in [("主页数据缓存", true), ("媒体缓存", false)] {
        let caption = format!("{} · {}", app.tr("清除"), app.tr(name));
        let btn = gtk::Button::with_label(&caption);
        let pending = pending.clone();
        let (parent, app, msg, group, reload) = (
            win.downgrade(),
            app.clone(),
            status.clone(),
            content.downgrade(),
            refresh.downgrade(),
        );
        btn.connect_clicked(move |_| {
            let (Some(parent), Some(group), Some(reload)) =
                (parent.upgrade(), group.upgrade(), reload.upgrade())
            else {
                return;
            };
            if pending.get() {
                return;
            }
            let (app, msg, caption) = (app.clone(), msg.clone(), caption.clone());
            glib::spawn_future_local(async move {
                let confirm = gtk::AlertDialog::builder()
                    .message(caption)
                    .buttons([app.tr("取消"), app.tr("清除")])
                    .cancel_button(0)
                    .default_button(0)
                    .build();
                if confirm.choose_future(Some(&parent)).await != Ok(1) {
                    return;
                }
                group.set_sensitive(false);
                let (store, path) = (app.store.clone(), app.cache.clone());
                let done = gio::spawn_blocking(move || {
                    store.clear_storage_cache(path.to_string_lossy().into(), home)
                })
                .await;
                group.set_sensitive(true);
                msg.set_label(&app.tr(if matches!(done, Ok(Ok(()))) {
                    "缓存已清除"
                } else {
                    "操作失败，请重试"
                }));
                reload.emit_clicked();
            });
        });
        clear_bar.append(&btn);
    }
    content.append(&clear_bar);
    content.append(&status);
}

fn edit_presets(app: &App, parent: &gtk::Box) -> impl Fn() -> Result<Value, gtk::Widget> {
    let current = app.pref("blockPresets");
    let panel = gtk::Expander::new(Some(&app.tr("预设屏蔽")));
    let list = gtk::Box::new(gtk::Orientation::Vertical, 6);
    parent.append(&panel);
    panel.set_child(Some(&list));
    let defaults: Value = serde_json::from_str(&park_ffi::block_vocabulary()).unwrap_or_default();
    let mut groups = vec![];
    for group in defaults["presets"].as_array().into_iter().flatten() {
        let id = group["id"].as_str().unwrap_or_default().to_owned();
        let cfg = &current[&id];
        let card = gtk::Expander::new(Some(&app.tr(group["name"].as_str().unwrap_or_default())));
        list.append(&card);
        let box_ = gtk::Box::new(gtk::Orientation::Vertical, 6);
        card.set_child(Some(&box_));
        let flags = [
            ("on", "已启用"),
            ("title", "同时匹配标题"),
            ("strong", "强力模式"),
        ]
        .map(|(key, name)| {
            let b = gtk::CheckButton::with_label(&app.tr(name));
            b.set_active(cfg[key] == true);
            box_.append(&b);
            (key, b)
        });
        let mut sections = vec![];
        for (key, title) in [("entries", "普通规则"), ("strongEntries", "扩大范围规则")] {
            let block = section(&box_, &app.tr(title));
            let insert = gtk::Button::with_label(&app.tr("添加"));
            let fields = gtk::Box::new(gtk::Orientation::Vertical, 4);
            block.append(&fields);
            let (hint, remove) = (app.tr("多语言别名（每行一个）"), app.tr("删除"));
            let add = move |name: &str, words: &str| {
                let row = gtk::Box::new(gtk::Orientation::Horizontal, 4);
                let term = gtk::Entry::builder().text(name).hexpand(true).build();
                let aliases = gtk::TextView::builder()
                    .hexpand(true)
                    .accepts_tab(false)
                    .tooltip_text(&hint)
                    .build();
                aliases.buffer().set_text(words);
                let del = gtk::Button::with_label(&remove);
                let weak = row.downgrade();
                del.connect_clicked(move |_| {
                    if let Some(r) = weak.upgrade() {
                        if let Some(parent) = r.parent().and_downcast::<gtk::Box>() {
                            parent.remove(&r)
                        }
                    }
                });
                row.append(&term);
                row.append(&aliases);
                row.append(&del);
                row
            };
            for rule in cfg[key]
                .as_array()
                .or_else(|| group[key].as_array())
                .into_iter()
                .flatten()
                .filter_map(Value::as_str)
            {
                let words = cfg["aliases"][rule]
                    .as_array()
                    .into_iter()
                    .flatten()
                    .filter_map(Value::as_str)
                    .collect::<Vec<_>>()
                    .join("\n");
                fields.append(&add(rule, &words));
            }
            let dest = fields.clone();
            insert.connect_clicked(move |_| dest.append(&add("", "")));
            block.append(&insert);
            sections.push((key, fields));
        }
        groups.push((id, card, flags, sections));
    }
    move || {
        let mut out = if current.is_object() {
            current.clone()
        } else {
            json!({})
        };
        for (id, card, flags, sections) in &groups {
            let mut config = json!({"aliases":{}});
            for (key, b) in flags {
                config[*key] = json!(b.is_active())
            }
            for (key, block) in sections {
                let mut entries = vec![];
                let mut node = block.first_child();
                while let Some(row) = node {
                    node = row.next_sibling();
                    let term = row.first_child().and_downcast::<gtk::Entry>().ok_or_else(|| panel.clone().upcast::<gtk::Widget>())?;
                    let buf = term
                        .next_sibling()
                        .and_downcast::<gtk::TextView>()
                        .ok_or_else(|| panel.clone().upcast::<gtk::Widget>())?
                        .buffer();
                    let words = buf.text(&buf.start_iter(), &buf.end_iter(), false);
                    let aliases = words
                        .lines()
                        .map(str::trim)
                        .filter(|s| !s.is_empty())
                        .collect::<Vec<_>>();
                    let raw = term.text().trim().to_owned();
                    if raw.is_empty() && aliases.is_empty() {
                        continue;
                    }
                    if raw.is_empty()
                        || !config["aliases"][&raw].is_null()
                        || park_ffi::block_rule_error(raw.clone()).is_some()
                    {
                        panel.set_expanded(true);
                        card.set_expanded(true);
                        return Err(term.upcast());
                    }
                    config["aliases"][&raw] = json!(aliases);
                    entries.push(raw);
                }
                config[*key] = json!(entries);
            }
            out[id] = config;
        }
        park_domain::settings::valid("blockPresets", &out)
            .then_some(out)
            .ok_or_else(|| panel.clone().upcast())
    }
}
