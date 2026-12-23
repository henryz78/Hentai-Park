use super::*;

pub(in crate::ui) fn text(value: &str, lines: i32) -> gtk::Label {
    let widget = label(value);
    widget.set_lines(lines);
    widget.set_wrap_mode(gtk::pango::WrapMode::WordChar);
    widget.set_ellipsize(gtk::pango::EllipsizeMode::End);
    widget
}

pub(in crate::ui) fn author(item: &Value) -> String {
    let names = rows(&item["authors"])
        .iter()
        .filter_map(|a| a.as_str().or_else(|| a["name"].as_str()))
        .filter(|a| !a.trim().is_empty())
        .collect::<Vec<_>>()
        .join(" · ");
    if names.is_empty() {
        string(item, "author")
    } else {
        names
    }
}

macro_rules! paper {
    ($id:literal) => {
        include_bytes!(concat!("../../../../../assets/book-art/drawable-nodpi/park_book_", $id, ".png")).as_slice()
    };
}

thread_local! {
    static PAPERS: [Option<gtk::gdk::Texture>; 6] = [
        paper!("0"), paper!("1"), paper!("2"), paper!("3"), paper!("4"), paper!("5"),
    ].map(|bytes| gtk::gdk::Texture::from_bytes(&glib::Bytes::from_static(bytes)).ok());
}

pub(in crate::ui) fn jacket(
    source: &str,
    id: &str,
    width: i32,
    height: i32,
    title: &gtk::Label,
    author: &gtk::Label,
) -> gtk::Overlay {
    // Same UTF-8 FNV-1a selection on every client.
    let hash = format!("{source}/{id}").bytes().fold(2166136261u32, |h, b| {
        (h ^ u32::from(b)).wrapping_mul(16777619)
    });
    let frame = gtk::Overlay::new();
    frame.add_css_class("park-jacket");
    frame.set_size_request(width, height);
    frame.set_overflow(gtk::Overflow::Hidden);
    PAPERS.with(|papers| {
        if let Some(texture) = &papers[hash as usize % papers.len()] {
            let paper = gtk::Picture::for_paintable(texture);
            paper.set_content_fit(gtk::ContentFit::Cover);
            frame.add_overlay(&paper);
        }
    });
    // The model and translator keep the original string; line breaks are presentation only.
    fn format_title(label: &gtk::Label) {
        let text = label.text();
        let formatted = text.replace("】（", "】\n（").replace("】(", "】\n(");
        if formatted != text.as_str() {
            label.set_text(&formatted);
        }
    }
    title.connect_label_notify(format_title);
    format_title(title);
    let copy = column(9);
    copy.set_valign(gtk::Align::Start);
    copy.set_margin_start(16);
    copy.set_margin_end(10);
    copy.set_margin_top(16);
    copy.append(title);
    if !author.text().is_empty() {
        copy.append(author);
    }
    frame.add_overlay(&copy);
    frame
}

pub(in crate::ui) fn library_jacket(
    work: &park_ffi::LibraryWork,
    stored: &Value,
    width: i32,
    height: i32,
) -> gtk::Overlay {
    let name = text(&work.title, 4);
    name.add_css_class("park-card-title");
    let by = text(&author(stored), 2);
    by.add_css_class("park-card-meta");
    jacket(&work.source, &work.work_id, width, height, &name, &by)
}
