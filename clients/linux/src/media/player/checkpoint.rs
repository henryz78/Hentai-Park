use super::*;
use park_ffi::MediaPosition;
use std::time::{SystemTime, UNIX_EPOCH};

fn can_write(current: &Arc<Request>, opened: &Arc<Request>, private: bool, stopped: bool) -> bool {
    !private && !stopped && Arc::ptr_eq(current, opened)
}

impl Player {
    pub(super) fn save(&self) {
        if self.live.get() {
            return;
        }
        let writes = self.writes.borrow().clone();
        if !can_write(
            &self.app.playback_writes.borrow(),
            &writes,
            self.private.get() || self.app.incognito(),
            self.stopped.get(),
        ) || self.route.borrow().is_none()
            || self.resume.get() != 0
        {
            return;
        }
        let Some(position) = self.pipeline.query_position::<gst::ClockTime>() else {
            return;
        };
        let seconds = position.seconds();
        if let Origin::Recording(_, _, resume) = &self.origin {
            let end = self.pipeline.query_duration::<gst::ClockTime>();
            let completed =
                end.is_some_and(|time| time.seconds() > 0 && seconds + 1 >= time.seconds());
            resume.store(
                if completed { 0 } else { seconds },
                std::sync::atomic::Ordering::Relaxed,
            );
            return;
        }
        if self
            .pending_save
            .get()
            .or(self.last_saved.get())
            .is_some_and(|(_, s)| s == seconds)
        {
            return;
        }
        let Ok(now) = SystemTime::now().duration_since(UNIX_EPOCH) else {
            return;
        };
        let payload = MediaPosition {
            key: self.key.clone(),
            chapter_title: self.title.clone(),
            seconds: seconds as i64,
            duration_seconds: self
                .pipeline
                .query_duration::<gst::ClockTime>()
                .map(|v| v.seconds() as i64),
            updated_ms: now.as_millis() as i64,
        };
        let store = self.app.store.clone();
        let origin = self.origin.clone();
        let hold = gio::Application::default().map(|application| application.hold());
        let stamp = (payload.updated_ms, seconds);
        let pending = self.pending_save.clone();
        let saved = self.last_saved.clone();
        pending.set(Some(stamp));
        let app = self.app.clone();
        let status = self.status.downgrade();
        glib::spawn_future_local(async move {
            let _hold = hold;
            for attempt in 0..2 {
                if !Arc::ptr_eq(&writes, &app.playback_writes.borrow()) || app.incognito() {
                    break;
                }
                let (store, payload, origin, request) = (
                    store.clone(),
                    payload.clone(),
                    origin.clone(),
                    writes.clone(),
                );
                let result = gio::spawn_blocking(move || match origin {
                    Origin::Bundle(parent) => store.save_bundle_position(parent, payload, request),
                    _ => store.save_position(payload, request),
                })
                .await;
                if matches!(result, Ok(Ok(_))) {
                    if saved.get().is_none_or(|(time, _)| stamp.0 >= time) {
                        saved.set(Some(stamp));
                    }
                    break;
                }
                if pending.get() != Some(stamp) {
                    break;
                }
                if attempt == 0 {
                    glib::timeout_future(Duration::from_millis(500)).await;
                    if pending.get() != Some(stamp) {
                        break;
                    }
                } else if let Some(label) = status.upgrade() {
                    label.set_text(&app.tr("保存失败，请重试"));
                }
            }
            if pending.get() == Some(stamp) {
                pending.set(None);
            }
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn stopped_and_invalidated_players_do_not_record_progress() {
        let opened = Request::new();
        assert!(can_write(&opened, &opened, false, false));
        assert!(!can_write(&opened, &opened, false, true));
        assert!(!can_write(&opened, &opened, true, false));
        let next = Request::new();
        assert!(!can_write(&next, &opened, false, false));
        assert!(can_write(&next, &next, false, false));
    }
}
