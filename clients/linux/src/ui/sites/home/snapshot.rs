use super::{json, rows, App, State, Value};
use std::{
    collections::{hash_map::Entry, HashMap},
    fs,
    io::Write,
    path::{Path, PathBuf},
    sync::{LazyLock, Mutex},
    time::{SystemTime, UNIX_EPOCH},
};

const MAX_BYTES: usize = 1024 * 1024;
const MAX_ITEMS: usize = 40;

struct Preview {
    identity: String,
    items: Vec<Value>,
    cursors: Vec<Value>,
    finished: bool,
}

fn snapshot_path(app: &App, source: &str) -> std::path::PathBuf {
    let safe = source
        .chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || matches!(c, '-' | '_' | '.') {
                c
            } else {
                '_'
            }
        })
        .collect::<String>();
    app.cache
        .join("home-snapshots")
        .join(format!("{safe}.json"))
}

fn snapshot_identity(app: &App, source: &str) -> String {
    format!(
        "{source}|{}|{}|{}|{}|{}",
        app.pref("homePreferLatest"),
        app.filter_revision(),
        app.pref_str("homeDimension"),
        app.pref_str("homeMedia"),
        app.pref("domainOrder")
    )
}

pub(super) fn reader(app: &App, source: &str) -> impl FnOnce(&str) -> Option<Value> + Send + 'static {
    let path = snapshot_path(app, source);
    let identity = snapshot_identity(app, source);
    move |partition| {
        if writes().lock().ok()?.contains_key(&path)
            || !fs::symlink_metadata(&path).ok()?.is_file()
            || fs::metadata(&path).ok()?.len() > MAX_BYTES as u64
        {
            return None;
        }
        let data: Value = serde_json::from_slice(&fs::read(path).ok()?).ok()?;
        let saved = data["savedAt"].as_i64()?;
        let now = SystemTime::now().duration_since(UNIX_EPOCH).ok()?.as_secs() as i64;
        if !(0..=900).contains(&(now.saturating_sub(saved)))
            || data["identity"].as_str() != Some(format!("{partition}|{identity}").as_str())
            || rows(&data["items"]).len() > MAX_ITEMS
        {
            return None;
        }
        Some(data)
    }
}

pub(super) fn publish(app: &App, source: &str, state: &State) {
    let Some(partition) = &state.partition else { return };
    if app.incognito() || state.items.len() > MAX_ITEMS {
        return;
    }
    schedule(
        snapshot_path(app, source),
        WriteJob::Save(Preview {
            identity: format!("{partition}|{}", snapshot_identity(app, source)),
            items: state.items.clone(),
            cursors: state.cursors.clone(),
            finished: state.finished,
        }),
    );
}

pub(super) fn discard(app: &App, source: &str) {
    schedule(snapshot_path(app, source), WriteJob::Discard);
}

enum WriteJob {
    Save(Preview),
    Discard,
}

fn writes() -> &'static Mutex<HashMap<PathBuf, Option<WriteJob>>> {
    static WRITES: LazyLock<Mutex<HashMap<PathBuf, Option<WriteJob>>>> =
        LazyLock::new(Default::default);
    &WRITES
}

// At most one writer and one replacement per site. Invalidation is ordered
// with the writes, so an in-flight save cannot resurrect a discarded preview.
fn schedule(path: PathBuf, mut job: WriteJob) {
    {
        let Ok(mut map) = writes().lock() else { return };
        match map.entry(path.clone()) {
            Entry::Occupied(mut slot) => {
                slot.insert(Some(job));
                return;
            }
            Entry::Vacant(slot) => {
                slot.insert(None);
            }
        }
    }
    gtk::gio::spawn_blocking(move || loop {
        match job {
            WriteJob::Save(data) => {
                let _ = save(&path, data);
            }
            WriteJob::Discard => {
                let _ = fs::remove_file(&path);
            }
        }
        let Ok(mut map) = writes().lock() else { return };
        if let Some(next) = map.get_mut(&path).and_then(Option::take) {
            job = next;
        } else {
            map.remove(&path);
            break;
        }
    });
}

fn save(path: &Path, data: Preview) -> std::io::Result<()> {
    let Some(parent) = path.parent() else {
        return Ok(());
    };
    let raw = serde_json::to_vec(&json!({
        "savedAt": SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_secs(),
        "identity": data.identity,
        "items": data.items,
        "cursors": data.cursors,
        "finished": data.finished,
    }))?;
    if raw.len() <= MAX_BYTES {
        fs::create_dir_all(parent)?;
        let mut file = tempfile::NamedTempFile::new_in(parent)?;
        file.write_all(&raw)?;
        file.persist(path)?;
    }
    Ok(())
}
