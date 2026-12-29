use super::*;
use crate::media::mpris;
use std::rc::Weak;

// The session bus has a single player object path. Give it to the most
// recently started player without keeping its window or pipeline alive.
thread_local! {
    static CURRENT: RefCell<Option<(Weak<Player>, Rc<mpris::Mpris>)>> = const { RefCell::new(None) };
}

pub(super) fn remove(player: &Player) {
    CURRENT.with_borrow_mut(|current| {
        if current
            .as_ref()
            .is_some_and(|(p, _)| std::ptr::eq(p.as_ptr(), player))
        {
            current.take();
        }
    });
}

fn can_seek(p: &Player) -> bool {
    !p.stopped.get() && !p.live.get() && p.seek.is_sensitive()
}

pub(super) fn seeked(player: &Player, micros: i64) {
    CURRENT.with_borrow(|current| {
        if let Some((p, bus)) = current {
            if std::ptr::eq(p.as_ptr(), player) {
                bus.seeked(micros);
            }
        }
    });
}

pub(super) fn notify_status(player: &Player) {
    CURRENT.with_borrow(|current| {
        if let Some((p, bus)) = current {
            if std::ptr::eq(p.as_ptr(), player) {
                bus.changed(status(player), player.current_rate(), volume(player), can_seek(player));
            }
        }
    });
}

fn position(p: &Player) -> i64 {
    if p.stopped.get() {
        return 0;
    }
    p.pipeline
        .query_position::<gst::ClockTime>()
        .map_or(0, |pos| pos.useconds() as i64)
}

fn seek(p: &Player, target: i64) {
    if let Some(length) = p.pipeline.query_duration::<gst::ClockTime>() {
        let micros = (target.max(0) as u64).min(length.useconds());
        p.seek_at(gst::ClockTime::from_useconds(micros));
    }
}

fn step(p: &Player, delta: isize) -> Option<(&Rc<Album>, usize)> {
    let album = p.album.as_ref()?;
    let index = album.index.get().checked_add_signed(delta)?;
    (index < album.tracks.len()).then_some((album, index))
}

fn volume(p: &Player) -> f64 {
    p.pipeline.property::<f64>("volume")
}

fn status(p: &Player) -> &'static str {
    if p.stopped.get() {
        "Stopped"
    } else if p.playing.get() {
        "Playing"
    } else {
        "Paused"
    }
}

pub(super) fn publish(player: &Rc<Player>) {
    CURRENT.with_borrow_mut(|current| {
        if let Some((p, bus)) = current {
            if std::ptr::eq(p.as_ptr(), player.as_ref()) {
                bus.changed(status(player), player.current_rate(), volume(player), can_seek(player));
                return;
            }
            if !player.playing.get() {
                return;
            }
        }
        current.take();
        let weak = Rc::downgrade(player);
        let active = {
            let weak = weak.clone();
            move || {
                weak.upgrade()
                    .filter(|p| !p.closed.get() && p.route.borrow().is_some())
            }
        };
        let action = |run: fn(&Rc<Player>)| -> Rc<dyn Fn()> {
            let active = active.clone();
            Rc::new(move || {
                if let Some(p) = active() {
                    run(&p);
                }
            })
        };
        let check = |test: fn(&Player) -> bool| -> Rc<dyn Fn() -> bool> {
            let active = active.clone();
            Rc::new(move || active().as_deref().is_some_and(test))
        };
        let move_to = |relative| -> Rc<dyn Fn(i64)> {
            let active = active.clone();
            Rc::new(move |offset| {
                if let Some(p) = active() {
                    seek(
                        &p,
                        if relative {
                            position(&p).saturating_add(offset)
                        } else {
                            offset
                        },
                    );
                }
            })
        };
        let track = glib::variant::ObjectPath::try_from(format!(
            "/org/mpris/MediaPlayer2/track/t{}",
            glib::monotonic_time()
        ))
        .unwrap();
        let metadata = glib::VariantDict::new(None);
        metadata.insert("mpris:trackid", &track);
        // Do not export source, work, file path, artwork or subtitle data.
        metadata.insert("xesam:title", "HentaiPark");
        let metadata = metadata.end();
        let read_position = active.clone();
        let read_rate = active.clone();
        let read_volume = active.clone();
        let read_metadata = active.clone();
        let read_status = active.clone();
        let hooks = mpris::Hooks {
            track,
            play: action(|p| {
                if !p.playing.get() {
                    p.toggle()
                }
            }),
            pause: action(|p| {
                if p.playing.get() {
                    p.toggle()
                }
            }),
            play_pause: action(Player::toggle),
            stop: {
                let active = active.clone();
                Rc::new(move || {
                    if let Some(p) = active() {
                        p.stop();
                    }
                })
            },
            next: action(|p| {
                if let Some((a, i)) = step(p, 1) {
                    a.select(i, None)
                }
            }),
            previous: action(|p| {
                if let Some((a, i)) = step(p, -1) {
                    a.select(i, None)
                }
            }),
            seek_relative: move_to(true),
            seek_absolute: move_to(false),
            playback_status: Rc::new(move || {
                read_status().as_deref().map_or("Stopped", status).into()
            }),
            position: Rc::new(move || read_position().as_deref().map_or(0, position)),
            rate: Rc::new(move || read_rate().as_deref().map_or(1., Player::current_rate)),
            volume: Rc::new(move || read_volume().as_deref().map_or(1., volume)),
            metadata: Rc::new(move || {
                let info = glib::VariantDict::new(Some(&metadata));
                if let Some(length) = read_metadata()
                    .filter(|p| !p.live.get())
                    .and_then(|p| p.pipeline.query_duration::<gst::ClockTime>())
                {
                    info.insert("mpris:length", length.useconds() as i64);
                }
                info.end()
            }),
            can_seek: check(can_seek),
            can_go_next: check(|p| step(p, 1).is_some()),
            can_go_previous: check(|p| step(p, -1).is_some()),
        };
        *current = mpris::start(hooks).map(|bus| (weak, bus));
    });
}
