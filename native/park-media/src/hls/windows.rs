use super::{
    remux::{Bootstrap, Window},
    Error, HlsClient, MediaList, Result,
};
use axum::body::Bytes;
use std::{
    collections::{HashMap, VecDeque},
    sync::{Arc, Mutex},
};
use tokio::sync::{watch, OnceCell, Semaphore};
use tokio_util::sync::CancellationToken;
use url::Url;

const CACHE_BYTES: usize = 24 * 1024 * 1024;
const MAX_EPOCHS: usize = 3;
struct Job {
    token: CancellationToken,
    done: watch::Sender<Option<Result<Arc<Window>>>>,
}
#[derive(Default)]
struct EpochState {
    bootstrap: Arc<OnceCell<Bootstrap>>,
    jobs: HashMap<usize, Arc<Job>>,
    init: Option<Bytes>,
}
#[derive(Default)]
struct State {
    epochs: HashMap<usize, EpochState>,
    order: VecDeque<usize>,
    cache: VecDeque<(usize, usize, Bytes)>,
    bytes: usize,
}
pub struct Windows {
    client: Arc<HlsClient>,
    url: Url,
    list: Arc<MediaList>,
    start: Vec<f64>,
    epochs: Vec<usize>,
    stop: CancellationToken,
    slots: Semaphore,
    readers: Semaphore,
    state: Mutex<State>,
}
impl Windows {
    pub fn new(
        client: Arc<HlsClient>,
        url: Url,
        list: Arc<MediaList>,
        stop: CancellationToken,
    ) -> Arc<Self> {
        let mut t = 0.;
        let mut epoch = 0;
        let mut starts = Vec::new();
        let mut flags = Vec::new();
        for (index, segment) in list.segments.iter().enumerate() {
            if segment.discontinuity {
                epoch = index;
            }
            flags.push(epoch);
            starts.push(t);
            t += segment.seconds;
        }
        Arc::new(Self {
            client,
            url,
            list,
            start: starts,
            epochs: flags,
            stop,
            slots: Semaphore::new(2),
            readers: Semaphore::new(MAX_EPOCHS),
            state: Mutex::default(),
        })
    }
    async fn build(
        &self,
        index: usize,
        cell: &OnceCell<Bootstrap>,
        token: &CancellationToken,
    ) -> Result<Arc<Window>> {
        let _slot = tokio::select! {biased;_=token.cancelled()=>return Err(Error::Cancelled),p=self.slots.acquire()=>p.map_err(|_|Error::Cancelled)?};
        let epoch = self.epochs[index];
        let bootstrap = cell
            .get_or_try_init(|| async {
                let bytes = self
                    .client
                    .segment(&self.url, &self.list.segments[epoch], false, token)
                    .await?;
                tokio::task::spawn_blocking(move || Bootstrap::new(bytes))
                    .await
                    .map_err(|_| Error::Unavailable)?
            })
            .await?
            .clone();
        let bytes = if index == epoch {
            None
        } else {
            Some(
                self.client
                    .segment(&self.url, &self.list.segments[index], false, token)
                    .await?,
            )
        };
        let start = self.start[index];
        let epoch_start = self.start[epoch];
        let cancel = token.clone();
        tokio::task::spawn_blocking(move || {
            bootstrap
                .window(
                    index,
                    bytes.as_deref().unwrap_or_else(|| bootstrap.first()),
                    start,
                    epoch_start,
                    &cancel,
                )
                .map(Arc::new)
        })
        .await
        .map_err(|_| Error::Unavailable)?
    }
    fn touch_epoch(s: &mut State, epoch: usize) {
        if let Some(pos) = s.order.iter().position(|&e| e == epoch) {
            s.order.remove(pos);
        }
        s.order.push_back(epoch);
        s.epochs.entry(epoch).or_default();
        while s.order.len() > MAX_EPOCHS {
            // A seek can overlap a request from an earlier discontinuity.
            // The reader semaphore guarantees space for the current epoch.
            let Some(pos) = s.order.iter().position(|e| {
                *e != epoch
                    && s.epochs[e]
                        .jobs
                        .values()
                        .all(|job| job.done.receiver_count() == 0)
            }) else {
                break;
            };
            let Some(evicted) = s.order.remove(pos) else {
                break;
            };
            if let Some(state) = s.epochs.remove(&evicted) {
                for (_, job) in state.jobs {
                    job.token.cancel();
                }
            }
            s.cache.retain(|(e, _, data)| {
                if *e == evicted {
                    s.bytes = s.bytes.saturating_sub(data.len());
                    false
                } else {
                    true
                }
            });
        }
    }
    fn ensure(self: &Arc<Self>, s: &mut State, epoch: usize, index: usize) -> Arc<Job> {
        let state = s.epochs.entry(epoch).or_default();
        if let Some(job) = state.jobs.get(&index) {
            return job.clone();
        }
        let (done, _) = watch::channel(None);
        let job = Arc::new(Job {
            token: self.stop.child_token(),
            done,
        });
        state.jobs.insert(index, job.clone());
        let host = self.clone();
        let cell = state.bootstrap.clone();
        let own = job.clone();
        tokio::spawn(async move {
            let mut result = host.build(index, &cell, &own.token).await;
            if let Ok(mut s) = host.state.lock() {
                let mut valid_media = None;
                let mut matched = false;
                if let Some(state) = s.epochs.get_mut(&epoch) {
                    if state.jobs.get(&index).is_some_and(|j| Arc::ptr_eq(j, &own)) {
                        state.jobs.remove(&index);
                        matched = true;
                        if !own.token.is_cancelled() {
                            if let Ok(w) = &result {
                                if let Some(init) = &state.init {
                                    if init != &w.initialization {
                                        result = Err(Error::Unavailable);
                                    }
                                }
                            }
                            if let Ok(w) = &result {
                                state.init.get_or_insert_with(|| w.initialization.clone());
                                valid_media = Some(w.media.clone());
                            }
                        }
                    }
                }
                if matched && !own.token.is_cancelled() {
                    if let Some(media) = valid_media {
                        if media.len() <= CACHE_BYTES {
                            while s.bytes + media.len() > CACHE_BYTES {
                                let Some((_, _, evicted)) = s.cache.pop_front() else {
                                    break;
                                };
                                s.bytes -= evicted.len();
                            }
                            s.bytes += media.len();
                            s.cache.push_back((epoch, index, media));
                        }
                    }
                }
            }
            if own.token.is_cancelled() {
                result = Err(Error::Cancelled);
            }
            own.done.send_replace(Some(result));
        });
        job
    }
    pub async fn resource(self: &Arc<Self>, current: usize, init: bool) -> Result<Bytes> {
        let _reader = tokio::select! {
            biased;
            _ = self.stop.cancelled() => return Err(Error::Cancelled),
            permit = self.readers.acquire() => permit.map_err(|_| Error::Cancelled)?,
        };
        // Subscribe under the state lock, before another request can prune
        // the job. Dropping the HTTP future also drops its subscription.
        let mut watch = {
            let mut s = self.state.lock().map_err(|_| Error::Storage)?;
            if self.stop.is_cancelled() {
                return Err(Error::Cancelled);
            }
            let epoch = *self.epochs.get(current).ok_or(Error::Unavailable)?;
            if init && current != epoch {
                return Err(Error::Unavailable);
            }
            Self::touch_epoch(&mut s, epoch);
            if init {
                if let Some(bytes) = s.epochs.get(&epoch).and_then(|e| e.init.as_ref()) {
                    return Ok(bytes.clone());
                }
            }
            let mut end = current;
            let mut ahead = 0.;
            while self.epochs.get(end + 1) == Some(&epoch) && end - current < 4 && ahead < 20. {
                end += 1;
                ahead += self.list.segments[end].seconds;
            }
            if let Some(state) = s.epochs.get_mut(&epoch) {
                state.jobs.retain(|i, job| {
                    if (*i < current || *i > end) && job.done.receiver_count() == 0 {
                        job.token.cancel();
                        false
                    } else {
                        true
                    }
                });
            }
            let hit = (!init)
                .then(|| {
                    s.cache
                        .iter()
                        .position(|(e, i, _)| *e == epoch && *i == current)
                        .and_then(|pos| s.cache.remove(pos))
                })
                .flatten();
            let job = if hit.is_none() {
                Some(self.ensure(&mut s, epoch, current))
            } else {
                None
            };
            for next in current + 1..=end {
                if !s.cache.iter().any(|(e, i, _)| *e == epoch && *i == next) {
                    self.ensure(&mut s, epoch, next);
                }
            }
            if let Some(entry) = hit {
                let bytes = entry.2.clone();
                s.cache.push_back(entry);
                return Ok(bytes);
            }
            job.ok_or(Error::Unavailable)?.done.subscribe()
        };
        let window = tokio::select! {biased;_=self.stop.cancelled()=>return Err(Error::Cancelled),v=watch.wait_for(Option::is_some)=>v.map_err(|_|Error::Cancelled)?.clone().ok_or(Error::Unavailable)??};
        Ok(if init {
            window.initialization.clone()
        } else {
            window.media.clone()
        })
    }
}
