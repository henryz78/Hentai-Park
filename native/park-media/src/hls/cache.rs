use super::{Error, Result};
use axum::body::Bytes;
use std::{
    collections::{HashMap, VecDeque},
    future::Future,
    sync::{Arc, Mutex, Weak},
    time::{Duration, Instant},
};
use tokio::sync::OnceCell;

const MAX_BYTES: usize = 24 * 1024 * 1024;
const MAX_ENTRIES: usize = 16;
const TTL: Duration = Duration::from_secs(15);

// Keys only have meaning within the immutable track lists on one VOD route.
// Audio, video and the initialization segments have distinct identities.
#[derive(Clone, Copy, Eq, PartialEq, Hash)]
pub(super) struct Key {
    pub audio: bool,
    pub index: Option<usize>,
}

#[derive(Default)]
pub(super) struct SegmentCache(Mutex<State>);

#[derive(Default)]
struct State {
    pending: HashMap<Key, Weak<OnceCell<Result<Bytes>>>>,
    ready: VecDeque<(Key, Instant, Bytes)>,
    bytes: usize,
}

impl State {
    fn pop(&mut self) {
        if let Some((_, _, bytes)) = self.ready.pop_front() {
            self.bytes -= bytes.len();
        }
    }

    fn publish(&mut self, key: Key, data: &Bytes) {
        if data.len() > MAX_BYTES {
            return;
        }
        while self.ready.len() >= MAX_ENTRIES || self.bytes + data.len() > MAX_BYTES {
            self.pop();
        }
        self.bytes += data.len();
        self.ready.push_back((key, Instant::now(), data.clone()));
    }
}

impl SegmentCache {
    pub async fn read(
        &self,
        key: Key,
        fetch: impl Future<Output = Result<Vec<u8>>>,
    ) -> Result<Bytes> {
        let flight = {
            let mut state = self.0.lock().map_err(|_| Error::Storage)?;
            while state
                .ready
                .front()
                .is_some_and(|(_, at, _)| at.elapsed() >= TTL)
            {
                state.pop();
            }
            if let Some((_, _, data)) = state.ready.iter().find(|(id, _, _)| *id == key) {
                return Ok(data.clone());
            }
            // The cache doesn't keep abandoned requests or their responses alive.
            state.pending.retain(|_, value| value.strong_count() > 0);
            if let Some(active) = state.pending.get(&key).and_then(Weak::upgrade) {
                active
            } else {
                let active = Arc::new(OnceCell::new());
                state.pending.insert(key, Arc::downgrade(&active));
                active
            }
        };
        let result = flight
            .get_or_init(|| async { fetch.await.map(Bytes::from) })
            .await;
        let mut state = self.0.lock().map_err(|_| Error::Storage)?;
        if state
            .pending
            .get(&key)
            .is_some_and(|w| w.ptr_eq(&Arc::downgrade(&flight)))
        {
            state.pending.remove(&key);
            if let Ok(data) = result {
                state.publish(key, data);
            }
        }
        result.clone()
    }
}
