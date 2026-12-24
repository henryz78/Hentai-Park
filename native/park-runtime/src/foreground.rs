//! Process visibility is supplied by mobile hosts. Workers keep a wall-clock budget.
use std::sync::Mutex;
use std::time::{Duration, Instant};

struct Visibility {
    hidden_since: Option<Instant>,
    hidden: Duration,
}

static CLOCK: Mutex<Visibility> = Mutex::new(Visibility {
    hidden_since: None,
    hidden: Duration::ZERO,
});

pub fn set_app_foreground(visible: bool) {
    let mut clock = CLOCK.lock().unwrap_or_else(|e| e.into_inner());
    if visible {
        if let Some(start) = clock.hidden_since.take() {
            clock.hidden += start.elapsed();
        }
    } else {
        clock.hidden_since.get_or_insert_with(Instant::now);
    }
}

pub fn hidden_time() -> Duration {
    let clock = CLOCK.lock().unwrap_or_else(|e| e.into_inner());
    clock.hidden
        + clock
            .hidden_since
            .map_or(Duration::ZERO, |start| start.elapsed())
}

/// Stop retaining a suspended invocation after five accumulated minutes off screen.
pub(crate) const MAX_PAUSE: Duration = Duration::from_secs(300);
