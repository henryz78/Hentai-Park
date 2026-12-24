use super::{Error, HlsClient, Kind, Result, Segment};
use crate::download::atomic;
use std::{
    fmt::Write,
    fs,
    path::Path,
    time::{Duration, Instant},
};
use tokio_util::sync::CancellationToken;

// Bound atomic playlist rewrites even on streams with very short segments.
// Every published volume remains an ordinary, complete local VOD playlist.
const SEGMENTS_PER_VOLUME: usize = 1024;

#[derive(Default)]
struct Manifest {
    count: usize,
    target: u64,
    lines: String,
}

impl Manifest {
    fn commit(
        &mut self,
        dir: &Path,
        name: &str,
        init: bool,
        seconds: f64,
        ext: &str,
    ) -> Result<()> {
        let target = self.target.max(seconds.ceil() as u64).max(1);
        let version = if init { 6 } else { 3 };
        let folder = format!("{name}.part.hls");
        let mut text = format!("#EXTM3U\n#EXT-X-VERSION:{version}\n#EXT-X-TARGETDURATION:{target}\n#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-PLAYLIST-TYPE:VOD\n");
        if init {
            writeln!(text, "#EXT-X-MAP:URI=\"{folder}/init.mp4\"").unwrap();
        }
        let previous = self.lines.len();
        writeln!(
            self.lines,
            "#EXTINF:{seconds},\n{folder}/{}.{ext}",
            self.count
        )
        .unwrap();
        text.reserve(self.lines.len() + 16);
        text.push_str(&self.lines);
        text.push_str("#EXT-X-ENDLIST\n");
        if let Err(error) = atomic(dir, name, text.as_bytes()) {
            self.lines.truncate(previous);
            return Err(error);
        }
        self.count += 1;
        self.target = target;
        Ok(())
    }
}

#[derive(Default)]
pub struct Capture {
    last: Option<u64>,
    volume: usize,
    manifest: Manifest,
    initialization: Option<Segment>,
    seconds: f64,
    bytes: u64,
    boundary: bool,
}
impl Capture {
    /// 每次提交都生成以 ENDLIST 收尾的本地卷，网络凭据及源地址不进入清单。
    pub async fn follow(
        &mut self,
        client: &HlsClient,
        dir: &Path,
        token: &CancellationToken,
        mut committed: impl FnMut(f64, u64) -> Result<()>,
    ) -> Result<()> {
        if client.audio_url().is_some() {
            return Err(Error::Unavailable);
        }
        let url = client.video_url();
        let mut resumed = self.last.is_some();
        self.boundary = resumed;
        let mut last_advance = Instant::now();
        loop {
            let list = client.media(url, true, token).await?;
            let tail = list.segments.last().ok_or(Error::Unavailable)?.sequence;
            if self.last.is_none() || resumed && self.last.is_some_and(|last| tail < last) {
                self.last = Some(tail);
            } else {
                for seg in list.segments {
                    if self.last.is_some_and(|n| seg.sequence <= n) {
                        continue;
                    }
                    let data = client.segment(url, &seg, true, token).await?;
                    if token.is_cancelled() {
                        return Err(Error::Cancelled);
                    }
                    let changed = self
                        .initialization
                        .as_ref()
                        .map(|i| (&i.url, &i.encryption))
                        != list
                            .initialization
                            .as_ref()
                            .map(|i| (&i.url, &i.encryption));
                    if self.manifest.count > 0
                        && (self.manifest.count >= SEGMENTS_PER_VOLUME
                            || self.boundary
                            || changed
                            || seg.discontinuity
                            || self.last.and_then(|i| i.checked_add(1)) != Some(seg.sequence))
                    {
                        self.volume += 1;
                        self.manifest = Manifest::default();
                    }
                    let name = format!("{}.m3u8", self.volume);
                    let folder_name = format!("{name}.part.hls");
                    let folder = dir.join(&folder_name);
                    if self.manifest.count == 0 {
                        match fs::create_dir(&folder) {
                            Ok(()) => (),
                            Err(e)
                                if e.kind() == std::io::ErrorKind::AlreadyExists
                                    && fs::symlink_metadata(&folder).is_ok_and(|m| m.is_dir()) =>
                            {
                                ()
                            }
                            _ => return Err(Error::Storage),
                        }
                        if let Some(init) = &list.initialization {
                            let header = client.segment(url, init, true, token).await?;
                            if token.is_cancelled() {
                                return Err(Error::Cancelled);
                            }
                            atomic(&folder, "init.mp4", &header)?;
                            self.bytes += header.len() as u64;
                        }
                        self.initialization = list.initialization.clone();
                    }
                    let ext = if seg.kind == Kind::TransportStream {
                        "ts"
                    } else {
                        "m4s"
                    };
                    atomic(&folder, &format!("{}.{ext}", self.manifest.count), &data)?;
                    self.manifest.commit(
                        dir,
                        &name,
                        self.initialization.is_some(),
                        seg.seconds,
                        ext,
                    )?;
                    self.last = Some(seg.sequence);
                    self.bytes += data.len() as u64;
                    self.seconds += seg.seconds;
                    self.boundary = false;
                    last_advance = Instant::now();
                    committed(self.seconds, self.bytes)?;
                }
            }
            resumed = false;
            if list.ended {
                return Ok(());
            }
            if last_advance.elapsed() > Duration::from_secs(60) {
                return Err(Error::Unavailable);
            }
            let ms = u64::from(list.target_seconds.unwrap_or(1))
                .saturating_mul(500)
                .clamp(500, 10000);
            tokio::select! {biased;_=token.cancelled()=>return Err(Error::Cancelled),_=tokio::time::sleep(Duration::from_millis(ms))=>()}
        }
    }
}
