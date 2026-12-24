use super::*;
use park_ffi::WebPlayback;

/// This content never shares a login profile, native media headers or a download route.
pub fn play_web(target: &gtk::Box, app: &Rc<crate::app::App>, playback: Arc<WebPlayback>) {
    while let Some(child) = target.first_child() {
        target.remove(&child);
    }
    let info = gtk::Label::new(Some(&app.tr("加载中…")));
    let retry = gtk::Button::with_label(&app.tr("重试"));
    retry.set_visible(false);
    let holder = target.downgrade();
    let (a, next) = (app.clone(), playback.clone());
    retry.connect_clicked(move |_| {
        if let Some(parent) = holder.upgrade().filter(|w| w.is_mapped()) {
            play_web(&parent, &a, next.clone());
        }
    });
    target.append(&info);
    target.append(&retry);
    let host = app.browser.clone();
    let error = app.tr("加载失败");
    let holder = target.downgrade();
    glib::spawn_future_local(async move {
        let address = playback.url();
        let failed = || {
            info.set_label(&error);
            info.set_visible(true);
            retry.set_visible(true);
        };
        if !playback.allows_navigation(address.clone(), false)
            || !playback.allows_resource(address.clone())
        {
            return failed();
        }
        let session = NetworkSession::new_ephemeral();
        session.set_persistent_credential_storage_enabled(false);
        session.set_tls_errors_policy(webkit6::TLSErrorsPolicy::Fail);
        session.connect_download_started(|_, download| download.cancel());
        let view = host.view(&session, None);
        let path = host.0.cache.join("playback-filters");
        let Some(path) = path.to_str() else {
            return failed();
        };
        let store = webkit6::UserContentFilterStore::new(path);
        let mut filters = vec![
            json!({"trigger":{"url-filter":".*"},"action":{"type":"block"}}),
            json!({"trigger":{"url-filter":r"^https://[a-z0-9._-]+\.[a-z][a-z]+/"},"action":{"type":"ignore-previous-rules"}}),
        ];
        for suffix in ["internal", "test", "invalid", "localhost", "local"] {
            filters.push(json!({"trigger":{"url-filter":format!(r"^https://[a-z0-9._-]+\.{suffix}/")},"action":{"type":"block"}}));
        }
        let compiled = store
            .save_future(
                "web-playback",
                &glib::Bytes::from_owned(json!(filters).to_string().into_bytes()),
            )
            .await;
        let (Ok(compiled), Some(manager)) = (compiled, view.user_content_manager()) else {
            return failed();
        };
        let Some(target) = holder
            .upgrade()
            .filter(|w| w.is_mapped() && info.parent().is_some())
        else {
            return;
        };
        manager.add_filter(&compiled);
        // WebKit identifies the main frame on the response decision. Check both stages.
        view.connect_decide_policy(move |_, decision, kind| {
            use webkit6::PolicyDecisionType as Kind;
            let ok = match kind {
                Kind::NavigationAction => decision
                    .downcast_ref::<webkit6::NavigationPolicyDecision>()
                    .and_then(|d| d.navigation_action())
                    .and_then(|nav| nav.request())
                    .and_then(|r| r.uri())
                    .is_some_and(|uri| playback.allows_navigation(uri.to_string(), true)),
                Kind::Response => decision
                    .downcast_ref::<webkit6::ResponsePolicyDecision>()
                    .is_some_and(|d| {
                        d.response().and_then(|r| r.uri()).is_some_and(|uri| {
                            playback.allows_navigation(
                                uri.to_string(),
                                !d.is_main_frame_main_resource(),
                            )
                        })
                    }),
                _ => false,
            };
            if ok {
                decision.use_();
            } else {
                decision.ignore();
            }
            true
        });
        let label = info.clone();
        view.connect_load_changed(move |_, event| {
            if event == webkit6::LoadEvent::Committed {
                label.set_visible(false);
            }
        });
        view.connect_load_failed(move |_, _, _, _| {
            info.set_label(&error);
            info.set_visible(true);
            retry.set_visible(true);
            true
        });
        view.connect_unrealize(|v| v.stop_loading());
        view.set_vexpand(true);
        target.append(&view);
        view.load_uri(&address);
    });
}
