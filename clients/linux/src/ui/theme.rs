use gtk::{gdk, gio, prelude::*};
use std::cell::{Cell, RefCell};

thread_local! {
    static PROVIDER: RefCell<Option<gtk::CssProvider>> = const { RefCell::new(None) };
    static THEME_MODE: Cell<i64> = const { Cell::new(0) };
    static APPLYING: Cell<bool> = const { Cell::new(false) };
    static PORTAL_SETTINGS: RefCell<Option<gio::Settings>> = const { RefCell::new(None) };
}

fn detect_system_dark(settings: &gtk::Settings) -> bool {
    let gnome_dark = PORTAL_SETTINGS.with(|slot| {
        slot.borrow().as_ref().and_then(|gs| {
            let scheme = gs.string("color-scheme");
            match scheme.as_str() {
                "prefer-dark" => Some(true),
                "prefer-light" | "default" => Some(false),
                _ => None,
            }
        })
    });
    if let Some(dark) = gnome_dark {
        return dark;
    }
    let name = settings
        .property::<Option<String>>("gtk-theme-name")
        .unwrap_or_default()
        .to_ascii_lowercase();
    name.contains("dark") || settings.property::<bool>("gtk-application-prefer-dark-theme")
}

pub fn install(theme_mode: i64) {
    PROVIDER.with(|slot| {
        let mut guard = slot.borrow_mut();
        if guard.is_none() {
            let provider = gtk::CssProvider::new();
            if let Some(display) = gdk::Display::default() {
                gtk::style_context_add_provider_for_display(
                    &display,
                    &provider,
                    gtk::STYLE_PROVIDER_PRIORITY_APPLICATION,
                );
            }
            *guard = Some(provider);

            // Observe GNOME color-scheme changes dynamically when available.
            if let Some(schema) = gio::SettingsSchemaSource::default()
                .and_then(|src| src.lookup("org.gnome.desktop.interface", true))
            {
                if schema.has_key("color-scheme") {
                    let gs = gio::Settings::new("org.gnome.desktop.interface");
                    gs.connect_changed(Some("color-scheme"), |_, _| {
                        if THEME_MODE.with(|m| m.get()) == 0 {
                            apply(0);
                        }
                    });
                    PORTAL_SETTINGS.with(|p| *p.borrow_mut() = Some(gs));
                }
            }
            if let Some(settings) = gtk::Settings::default() {
                settings.connect_gtk_theme_name_notify(|_| {
                    if !APPLYING.with(|a| a.get()) && THEME_MODE.with(|m| m.get()) == 0 {
                        apply(0);
                    }
                });
            }
        }
    });
    apply(theme_mode);
}

pub fn apply(theme_mode: i64) {
    THEME_MODE.with(|m| m.set(theme_mode));
    let dark = if let Some(settings) = gtk::Settings::default() {
        let is_dark = match theme_mode {
            1 => false,
            2 => true,
            _ => detect_system_dark(&settings),
        };
        APPLYING.with(|a| a.set(true));
        settings.set_gtk_application_prefer_dark_theme(is_dark);
        APPLYING.with(|a| a.set(false));
        is_dark
    } else {
        theme_mode != 1
    };
    let css = build_css(dark);
    PROVIDER.with(|slot| {
        if let Some(provider) = slot.borrow().as_ref() {
            provider.load_from_string(&css);
        }
    });
}

fn build_css(dark: bool) -> String {
    let (
        surface,
        workspace,
        card,
        high,
        highest,
        on_surface,
        on_variant,
        outline,
        accent,
        accent_hover,
        accent_fg,
        accent_soft,
        accent_soft_fg,
        danger,
        danger_soft,
        toast_bg,
        toast_fg,
        shadow,
    ) = if dark {
        (
            "#11100F",
            "#181715",
            "#1E1D1A",
            "#272522",
            "#312F2B",
            "#ECE9E3",
            "#A39E94",
            "#34322E",
            "#D97757",
            "#E38768",
            "#18120F",
            "rgba(217, 119, 87, 0.22)",
            "#F3B29B",
            "#E56B6F",
            "rgba(229, 107, 111, 0.18)",
            "#2B2926",
            "#F5F2EC",
            "rgba(0, 0, 0, 0.45)",
        )
    } else {
        (
            "#F5F3EF",
            "#FAF9F6",
            "#FFFFFF",
            "#EAE7E1",
            "#DCD8D0",
            "#1F1E1C",
            "#625E57",
            "#E0DCD4",
            "#B54F31",
            "#A3462B",
            "#FFFFFF",
            "rgba(201, 100, 66, 0.14)",
            "#A34829",
            "#C63D3D",
            "rgba(198, 61, 61, 0.12)",
            "#242220",
            "#FAF8F5",
            "rgba(31, 30, 28, 0.16)",
        )
    };

    format!(
        r#"
window,
.background {{
    background-color: {surface};
    color: {on_surface};
}}

headerbar {{
    background-color: {surface};
    color: {on_surface};
    border-bottom: 1px solid {outline};
    box-shadow: none;
    padding: 4px 8px;
}}

.park-nav-bar {{
    background-color: {surface};
    padding: 6px 12px;
    border-bottom: 1px solid {outline};
}}

.park-sidebar {{
    background-color: {surface};
    padding: 10px 8px;
}}

button.park-sidebar-row {{
    border-radius: 10px;
    padding: 7px 12px;
    min-height: 36px;
    background-color: transparent;
    color: {on_surface};
    border: 1px solid transparent;
    font-weight: 500;
}}

button.park-sidebar-row:hover {{
    background-color: {high};
}}

button.park-sidebar-active {{
    background-color: {accent_soft};
    color: {accent_soft_fg};
    font-weight: 600;
}}

button.park-sidebar-active:hover {{
    background-color: {accent_soft};
}}

.park-directory-grid > flowboxchild {{
    padding: 0;
    margin: 0;
}}

button.park-directory-item {{
    background-color: {card};
    color: {on_surface};
    border: 1px solid {outline};
    border-radius: 10px;
    padding: 10px 14px;
    min-height: 40px;
    font-weight: 500;
}}

button.park-directory-item:hover {{
    background-color: {high};
    border-color: {accent};
}}

checkbutton {{
    padding: 4px 0;
}}

window.park-fullscreen-video,
.park-video-picture {{
    background-color: black;
}}

.park-workspace {{
    background-color: {workspace};
}}

.park-onboarding progressbar text {{
    color: {on_variant};
}}

.park-onboarding progressbar progress,
.park-onboarding button.suggested-action,
.park-onboarding checkbutton check:checked {{
    background-image: none;
    background-color: {accent};
    border-color: {accent};
    color: {accent_fg};
}}

.park-onboarding button.suggested-action:hover {{
    background-color: {accent_hover};
}}

.park-onboarding checkbutton {{
    padding: 4px 0;
}}

button {{
    border-radius: 8px;
    transition: background-color 150ms ease, border-color 150ms ease;
}}

button.suggested-action {{
    background-image: none;
    background-color: {accent};
    color: {accent_fg};
    border: 1px solid {accent};
    font-weight: 600;
}}

button.suggested-action:hover {{
    background-color: {accent_hover};
    border-color: {accent_hover};
}}

button.suggested-action:disabled,
.park-onboarding button.suggested-action:disabled {{
    background-color: {high};
    border-color: {outline};
    color: {on_variant};
    box-shadow: none;
}}

button.park-pill {{
    border-radius: 999px;
    padding: 5px 14px;
    background-color: {high};
    color: {on_surface};
    border: 1px solid transparent;
    font-weight: 500;
}}

button.park-pill:hover {{
    background-color: {highest};
    border-color: {outline};
}}

button.park-tab-active {{
    background-color: {accent_soft};
    color: {accent_soft_fg};
    border: 1px solid {accent};
    font-weight: 600;
}}

button.park-tab-active:hover {{
    background-color: {accent_soft};
}}

flowbox.park-tags > flowboxchild {{
    padding: 0;
    margin: 0;
}}

button.park-action-tag, button.park-service {{
    border: none;
    box-shadow: none;
    background: {high};
    color: {on_surface};
    border-radius: 14px;
    padding: 4px 8px;
    min-height: 20px;
    font-size: 0.92em;
    font-weight: 500;
}}

button.park-action-tag {{
    background: transparent;
    color: {accent};
    border-radius: 5px;
    text-decoration-line: underline;
}}

button.park-service {{
    border-radius: 10px;
    min-height: 24px;
    padding: 5px 12px;
}}

button.park-reverse-picker {{
    border: 1px solid {outline};
    border-radius: 16px;
    background: {high};
    min-height: 150px;
    padding: 0;
}}

button.park-action-tag:hover, button.park-service:hover, button.park-reverse-picker:hover {{
    background: {highest};
}}

button.park-service:checked {{
    background: {accent};
    color: {accent_fg};
}}

button.park-action-tag:focus-visible, button.park-service:focus-visible,
button.park-chip:focus-visible {{
    outline: 2px solid currentColor;
    outline-offset: -3px;
}}

button.park-chip {{
    border-radius: 999px;
    padding: 3px 11px;
    min-height: 26px;
    background-color: {high};
    color: {on_surface};
    border: 1px solid {outline};
    font-size: 0.92em;
}}

button.park-chip:hover {{
    background-color: {accent_soft};
    border-color: {accent};
    color: {accent_soft_fg};
}}

.park-badge {{
    border-radius: 6px;
    padding: 2px 7px;
    background-color: {high};
    color: {on_variant};
    font-size: 11px;
    font-weight: 600;
}}

.park-badge-accent {{
    border-radius: 6px;
    padding: 2px 8px;
    background-color: {accent_soft};
    color: {accent_soft_fg};
    font-size: 11px;
    font-weight: 600;
}}

button.park-card {{
    background-color: {card};
    color: {on_surface};
    border: 1px solid {outline};
    border-radius: 12px;
    padding: 8px;
    box-shadow: none;
}}

button.park-card:hover {{
    background-color: {high};
    border-color: {accent};
}}

.park-card-box {{
    background-color: {card};
    color: {on_surface};
    border: 1px solid {outline};
    border-radius: 12px;
    padding: 12px;
}}

.park-cover-frame {{
    background-color: {high};
    border: 1px solid {outline};
    border-radius: 10px;
}}

.park-placeholder {{
    background-color: {high};
    color: {on_variant};
    border: 1px solid {outline};
    border-radius: 10px;
    font-size: 28px;
}}

.park-card-title {{
    color: {on_surface};
    font-weight: 600;
    font-size: 13px;
}}

.park-card-meta {{
    color: {on_variant};
    font-size: 11px;
}}

.park-jacket {{
    border-radius: 9px;
    background-color: #e1ded7;
}}
.park-jacket .park-card-title {{
    font-family: serif;
    font-size: 17px;
    color: #262528;
}}
.park-jacket .park-card-meta {{
    font-size: 13px;
    color: #403d43;
}}

.park-action-group {{
    background-color: {card};
    border: 1px solid {outline};
    border-radius: 12px;
}}

.park-action-group > button {{
    padding: 10px 16px;
    min-height: 28px;
}}

.park-action-group > separator {{
    margin: 0 14px;
}}

.park-section {{
    background-color: {card};
    border: 1px solid {outline};
    border-radius: 14px;
    padding: 14px 16px;
}}

.park-section-title {{
    color: {on_surface};
    font-size: 15px;
    font-weight: 600;
}}

.park-message-icon {{
    color: {accent};
}}

.park-audio-art {{
    color: {accent_soft_fg};
    background-color: {accent_soft};
    padding: 24px;
    border-radius: 16px;
}}

button.park-audio-play {{
    padding: 0;
    border-radius: 999px;
}}

.park-hero {{
    background-color: {card};
    border: 1px solid {outline};
    border-radius: 14px;
    padding: 16px;
}}

.park-hero-title {{
    color: {on_surface};
    font-size: 20px;
    font-weight: 600;
}}

.park-shelf-header,
.park-site-row {{
    border-bottom: 1px solid {outline};
    padding-bottom: 4px;
}}

.park-shelf-header button.flat,
.park-site-row button.image-button {{
    color: {on_variant};
}}

.park-shelf-header button.park-shelf-title {{
    color: {on_surface};
    font-size: 16px;
    font-weight: 600;
    padding: 4px 8px;
}}

.park-shelf-header button.flat:hover,
.park-site-row button.flat:hover {{
    color: {accent_soft_fg};
    background-color: {accent_soft};
}}

.park-list-row {{
    background-color: {card};
    border: 1px solid {outline};
    border-radius: 10px;
    padding: 8px 12px;
}}

.park-list-row:hover {{
    background-color: {high};
    border-color: {accent};
}}

.park-toast {{
    background-color: {toast_bg};
    color: {toast_fg};
    border: 1px solid {outline};
    border-radius: 12px;
    padding: 8px 14px;
    box-shadow: 0 6px 20px {shadow};
}}

.park-toast label {{
    color: {toast_fg};
}}

.park-toast button {{
    background-image: none;
    background-color: {accent};
    color: {accent_fg};
    border-radius: 8px;
    padding: 3px 10px;
    font-weight: 600;
}}

.park-toast button label {{
    color: {accent_fg};
}}

.park-lock-overlay {{
    background-color: {workspace};
    color: {on_surface};
    padding: 32px;
}}

.park-privacy-overlay {{
    background-color: {workspace};
    color: {on_surface};
    font-size: 22px;
    font-weight: 700;
    letter-spacing: 0.02em;
}}

.park-reader-chrome {{
    background-color: rgba(20, 19, 17, 0.88);
    color: #ECE9E3;
    border: 1px solid rgba(255, 255, 255, 0.14);
    border-radius: 14px;
    padding: 8px 12px;
    box-shadow: 0 6px 22px rgba(0, 0, 0, 0.45);
}}

.park-reader-chrome label {{
    color: #ECE9E3;
}}

.park-reader-chrome button {{
    background-color: rgba(255, 255, 255, 0.12);
    color: #ECE9E3;
    border: 1px solid rgba(255, 255, 255, 0.14);
}}

.park-reader-chrome button:hover {{
    background-color: rgba(217, 119, 87, 0.35);
    border-color: {accent};
}}

.park-canvas-dark {{
    background-color: #0D0C0B;
    color: #ECE9E3;
}}

.park-danmaku {{
    background-color: rgba(15, 14, 13, 0.72);
    color: #F4F1EA;
    border-radius: 10px;
    padding: 6px 10px;
}}

.park-danmaku label {{
    color: #F4F1EA;
    font-size: 13px;
}}

button.park-danger,
.park-danger {{
    color: {danger};
    background-color: {danger_soft};
    border: 1px solid {danger};
}}

.park-bubble-user {{
    background-color: {accent_soft};
    color: {on_surface};
    border: 1px solid {accent};
    border-radius: 14px;
    padding: 10px 14px;
}}

.park-bubble-assistant {{
    background-color: {card};
    color: {on_surface};
    border: 1px solid {outline};
    border-radius: 14px;
    padding: 10px 14px;
}}

.park-footer {{
    padding: 12px 0;
    color: {on_variant};
}}

.park-menu-btn {{
    border-radius: 6px;
    padding: 6px 12px;
    background-color: transparent;
}}

.park-menu-btn:hover {{
    background-color: {high};
}}

entry,
searchentry,
passwordentry {{
    background-color: {card};
    color: {on_surface};
    border: 1px solid {outline};
    border-radius: 10px;
    min-height: 34px;
}}

entry:focus-within,
searchentry:focus-within,
passwordentry:focus-within {{
    border-color: {accent};
}}

progressbar trough {{
    background-color: {highest};
    border-radius: 999px;
    min-height: 6px;
}}

progressbar progress {{
    background-color: {accent};
    border-radius: 999px;
    min-height: 6px;
}}

separator {{
    background-color: {outline};
}}

gridview.park-library {{
    background: transparent;
    color: {on_surface};
}}

.park-ranking-row {{
    padding: 12px 4px;
}}

.park-ranking-rank {{
    color: {on_surface};
    font-size: 16px;
    font-weight: 600;
}}

.park-ranking-title {{
    color: {on_surface};
    font-size: 14px;
    font-weight: 600;
}}

.park-ranking-actions {{
    margin-top: 2px;
}}

label.error {{
    color: {danger};
}}

.dim-label {{
    opacity: 1;
    color: {on_variant};
}}
"#
    )
}
