use std::{
    path::Path,
    pin::Pin,
    sync::{
        Mutex, RwLock,
        atomic::{AtomicU32, Ordering},
    },
    time::Duration,
};

use crate::{CACHE_DIR, FILES_DIR, TOKIO_RUNTIME};
use librespot_core::{Session, SessionConfig, cache::Cache, config::KEYMASTER_CLIENT_ID};
use once_cell::sync::OnceCell;

pub static SESSION: OnceCell<RwLock<Option<Session>>> = OnceCell::new();

/// How many attempts the last [`rebuild_all`] consumed, for the debug screen.
static LAST_ATTEMPTS_USED: AtomicU32 = AtomicU32::new(0);

/// Canonical username of the authenticated account.
static USERNAME: OnceCell<Mutex<Option<String>>> = OnceCell::new();

/// How often a rebuild is attempted before giving up.
const MAX_REBUILD_ATTEMPTS: u32 = 3;

/// File in the app's files dir that keeps this install's Spotify Connect device ID.
const DEVICE_ID_FILE: &str = "connect_device_id";

/// The Connect device ID every session of this process registers with.
static DEVICE_ID: OnceCell<String> = OnceCell::new();

pub fn init_session_container() {
    SESSION.get_or_init(|| RwLock::new(None));
    USERNAME.get_or_init(|| Mutex::new(None));
}

// Initializes the session work further usage
pub async fn initialize_session() -> Result<(), librespot_core::Error> {
    let container = SESSION.get().ok_or_else(|| {
        error!("session container not initialized, call libInit first");
        librespot_core::Error::internal("session container not initialized")
    })?;

    {
        let guard = container.read().unwrap();
        if guard.is_some() {
            warn!("session container already has a session");
        }
    }

    let rt = match TOKIO_RUNTIME.get() {
        Some(r) => r,
        None => {
            warn!("tokio runtime not available for session init");
            return Err(librespot_core::Error::internal(
                "tokio runtime not available",
            ));
        }
    };

    // Geting session cache dir
    let os_cache_dir = match CACHE_DIR.get() {
        Some(dir) => dir.to_path_buf(),
        None => {
            error!("cache dir not set, call libInit first");
            return Err(librespot_core::Error::internal("cache dir not set"));
        }
    };
    let os_files_dir = match FILES_DIR.get() {
        Some(dir) => dir.to_path_buf(),
        None => {
            error!("files dir not set, call libInit first");
            return Err(librespot_core::Error::internal("files dir not set"));
        }
    };
    let cache = match Cache::new(Some(&os_files_dir), None, Some(&os_cache_dir), None) {
        Ok(c) => c,
        Err(e) => {
            error!("cache init failed: {e}");
            return Err(librespot_core::Error::internal(format!(
                "cache init failed: {e}"
            )));
        }
    };
    trace!("cache initialized");

    let handle = rt.handle().clone();
    let mut session_config = SessionConfig {
        client_id: KEYMASTER_CLIENT_ID.to_owned(),
        ..Default::default()
    };
    // librespot's default is a new random ID per session. Every rebuild would then
    // register another "Outify" device and leave the previous one in Spotify's
    // device list, where it can stay the active device and swallow transfers.
    session_config.device_id = DEVICE_ID
        .get_or_init(|| load_or_create_device_id(&os_files_dir, session_config.device_id.clone()))
        .clone();
    let session = Session::with_handle(session_config, Some(cache), handle);

    crate::collection::start(&session).await;
    let mut guard = container.write().unwrap();
    *guard = Some(session.clone());

    start_shutdown_listener(&session);
    debug!("session initialized");
    Ok(())
}

/// Reads the saved Connect device ID, or saves `fresh` as it when none is usable.
/// A failed save still returns `fresh`, which then holds for this process.
fn load_or_create_device_id(dir: &Path, fresh: String) -> String {
    let path = dir.join(DEVICE_ID_FILE);
    if let Ok(saved) = std::fs::read_to_string(&path) {
        let saved = saved.trim();
        if is_valid_device_id(saved) {
            return saved.to_owned();
        }
        warn!("ignoring unusable saved Connect device id");
    }
    let tmp = dir.join(format!("{DEVICE_ID_FILE}.tmp"));
    match std::fs::write(&tmp, &fresh).and_then(|_| std::fs::rename(&tmp, &path)) {
        Ok(()) => info!("created Connect device id"),
        Err(e) => warn!("cannot save Connect device id, it holds for this process only: {e}"),
    }
    fresh
}

fn is_valid_device_id(id: &str) -> bool {
    !id.is_empty() && id.len() <= 64 && id.chars().all(|c| c.is_ascii_hexdigit() || c == '-')
}

// Connects the already initialized session
pub async fn connect() -> Result<Session, librespot_core::Error> {
    let session = match with_session(|s| s.clone()) {
        Ok(s) => s,
        Err(e) => {
            error!("failed to clone session for connect: {e}");
            return Err(librespot_core::Error::internal(
                "failed to clone session for connect",
            ));
        }
    };

    let credentials = session
        .cache()
        .and_then(|cache| cache.credentials())
        .ok_or_else(|| {
            warn!("no cached credentials for connect");
            librespot_core::Error::unauthenticated("No cached credentials available".to_string())
        })?;

    session.connect(credentials, false).await.map_err(|e| {
        error!("session connect failed: {e}");
        e
    })?;

    debug!("session connected");
    Ok(session.clone())
}

// Listens for session shutdowns
fn start_shutdown_listener(session: &Session) {
    let rt = match TOKIO_RUNTIME.get() {
        Some(r) => r,
        None => {
            warn!("tokio runtime not available for shutdown listener");
            return;
        }
    };

    let instance_id = session.instance_id().to_owned();
    let mut shutdown_rx = session.subscribe_shutdown();

    rt.handle().spawn(async move {
        // `changed` fails once the sender is gone, which also means this session
        // is finished. Either way it has to be rebuilt.
        if shutdown_rx.changed().await.is_err() {
            debug!("session shutdown channel closed");
        }

        // Listeners of sessions that a previous rebuild already replaced must not
        // tear down the current session.
        if !is_current_session_instance(&instance_id) {
            debug!("ignoring shutdown of a stale session");
            return;
        }

        crate::spirc::play_through_dropout(&instance_id).await;
        if !is_current_session_instance(&instance_id) {
            return;
        }
        if let Err(e) = crate::spirc::request_restart("session lost").await {
            error!("rebuild after session loss gave up: {e}");
        }
    });
}

/// Tears down and recreates the session and the Connect runtime.
pub async fn rebuild_all(reason: &str) -> Result<(), String> {
    info!("rebuilding session and spirc ({reason})");

    // Teardown emits Stopped; preserve whether this was an interruption, while
    // the independent pause intent can still veto restoration during the rebuild.
    let was_playing = crate::spirc::is_playing();
    let mut retained = if reason == "session lost" {
        let player = crate::spirc::retain_player();
        notify_callback("onShutdown");
        player
    } else {
        None
    };

    crate::spirc::set_state(crate::spirc::SpircState::Rebuilding);
    notify_callback("onRestarting");

    cleanup().await;

    let mut delay = Duration::from_millis(500);
    let mut last_error = "rebuild never ran".to_string();
    LAST_ATTEMPTS_USED.store(0, Ordering::Relaxed);

    for attempt in 1..=MAX_REBUILD_ATTEMPTS {
        LAST_ATTEMPTS_USED.store(attempt, Ordering::Relaxed);
        if let Err(e) = initialize_session().await {
            warn!("session init attempt {attempt} failed: {e}");
            last_error = e.to_string();
        } else if let Err(e) = crate::spirc::start_with_player(retained.as_ref()).await {
            warn!("spirc init attempt {attempt} failed: {e}");
            last_error = e.to_string();
            // A half-built session is of no use to the next attempt, and its
            // dealer is already spoken for.
            cleanup().await;
        } else {
            // Restore the Connect session before announcing readiness, so that
            // Kotlin accepts commands only once they can actually take effect.
            let restored = crate::spirc::reestablish_after_restart(was_playing).await;
            if !restored && let Some(old) = retained.take() {
                old.stop();
            }
            crate::spirc::set_state(crate::spirc::SpircState::Ready);
            notify_callback("onRestarted");

            info!("rebuild finished after {attempt} attempt(s)");
            return Ok(());
        }

        if attempt < MAX_REBUILD_ATTEMPTS {
            tokio::time::sleep(delay).await;
            delay = std::cmp::min(delay * 2, Duration::from_secs(8));
        }
    }

    if let Some(old) = retained.take() {
        old.stop();
    }
    crate::spirc::set_state(crate::spirc::SpircState::Failed);
    error!("rebuild failed after {MAX_REBUILD_ATTEMPTS} attempts: {last_error}");
    notify_callback_with_arg("onFailed", &last_error);
    Err(last_error)
}

/// Attempts consumed by the last [`rebuild_all`]. `0` before the first one.
pub fn last_rebuild_attempts() -> u32 {
    LAST_ATTEMPTS_USED.load(Ordering::Relaxed)
}

/// Whether a session is currently published, without cloning it.
pub fn session_present() -> bool {
    SESSION
        .get()
        .and_then(|container| container.read().ok())
        .map(|guard| guard.is_some())
        .unwrap_or(false)
}

/// Whether this immutable instance is still published, independent of playback/Jam IDs.
fn is_current_session_instance(instance_id: &str) -> bool {
    SESSION
        .get()
        .and_then(|container| container.read().ok())
        .and_then(|guard| {
            guard
                .as_ref()
                .map(|session| session.instance_id() == instance_id)
        })
        .unwrap_or(false)
}

fn notify_callback(method: &str) {
    notify_callback_with_arg(method, "");
}

fn notify_callback_with_arg(method: &str, arg: &str) {
    let callback = match crate::jni_impl::session::session_cb() {
        Some(c) => c,
        None => {
            error!("session callback not set");
            return;
        }
    };

    let (idx, args) = match method {
        "onInitialized" => (crate::jni_impl::session::METHOD_INITIALIZED, vec![]),
        "onShutdown" => (crate::jni_impl::session::METHOD_SHUTDOWN, vec![]),
        "onRestarting" => (crate::jni_impl::session::METHOD_RESTARTING, vec![]),
        "onRestarted" => (crate::jni_impl::session::METHOD_RESTARTED, vec![]),
        "onFailed" => (
            crate::jni_impl::session::METHOD_FAILED,
            vec![crate::jni_utils::jni_bridge::BridgeArg::Str(
                arg.to_string(),
            )],
        ),
        _ => return,
    };

    crate::jni_utils::jni_bridge::dispatch(callback, idx, args);
}

async fn cleanup() {
    crate::collection::stop();
    if let Some(lock) = SESSION.get() {
        let mut guard = lock.write().unwrap();
        guard.take();
    }

    crate::spirc::teardown_runtime("session cleanup");
}

/// Resolves the canonical username of the authenticated account.
pub fn get_username() -> Result<String, librespot_core::Error> {
    if let Some(container) = SESSION.get() {
        if let Ok(guard) = container.read() {
            if let Some(session) = guard.as_ref() {
                let username = session.username();
                if !username.is_empty() && username != "UNKNOWN" {
                    if let Some(cache) = USERNAME.get() {
                        if let Ok(mut cached) = cache.lock() {
                            *cached = Some(username.clone());
                        }
                    }
                    return Ok(username);
                }
            }
        }
    }

    cached_username().ok_or_else(|| {
        warn!("no username available, session is not authenticated");
        librespot_core::Error::internal("username unavailable")
    })
}

fn cached_username() -> Option<String> {
    USERNAME.get()?.lock().ok()?.clone()
}

// Helper function to retrieve &Session
pub fn with_session<F, R>(f: F) -> Result<R, librespot_core::Error>
where
    F: FnOnce(&Session) -> R,
{
    let container = SESSION
        .get()
        .ok_or_else(|| librespot_core::Error::internal("Session container not initialized"))?;

    let guard = container.read().unwrap();

    let session = guard
        .as_ref()
        .ok_or_else(|| librespot_core::Error::internal("Session not created"))?;

    Ok(f(session))
}

pub async fn with_session_async<F, R>(f: F) -> Result<R, librespot_core::Error>
where
    for<'s> F: FnOnce(&'s librespot_core::Session) -> Pin<Box<dyn Future<Output = R> + 's>>,
{
    let container = SESSION
        .get()
        .ok_or_else(|| librespot_core::Error::internal("Session container not initialized"))?;

    let guard = container.read().unwrap();

    let session = guard
        .as_ref()
        .ok_or_else(|| librespot_core::Error::internal("Session not created"))?;

    Ok(f(session).await)
}

#[cfg(test)]
mod device_id_tests {
    use super::*;

    fn temp_dir(name: &str) -> std::path::PathBuf {
        let dir = std::env::temp_dir().join(format!("outify-device-id-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn first_id_is_saved_and_reused() {
        let dir = temp_dir("reuse");
        let first = load_or_create_device_id(&dir, "0123-abcd".into());
        let second = load_or_create_device_id(&dir, "ffff-0000".into());
        assert_eq!(first, "0123-abcd");
        assert_eq!(second, "0123-abcd");
        assert!(!dir.join(format!("{DEVICE_ID_FILE}.tmp")).exists());
    }

    #[test]
    fn unusable_saved_id_is_replaced() {
        let dir = temp_dir("replace");
        std::fs::write(dir.join(DEVICE_ID_FILE), "not a device id!").unwrap();
        assert_eq!(load_or_create_device_id(&dir, "abc-123".into()), "abc-123");
        assert_eq!(std::fs::read_to_string(dir.join(DEVICE_ID_FILE)).unwrap(), "abc-123");
    }

    #[test]
    fn id_survives_when_saving_fails() {
        let missing = std::env::temp_dir().join("outify-device-id-missing").join("nested");
        let _ = std::fs::remove_dir_all(&missing);
        assert_eq!(load_or_create_device_id(&missing, "abc".into()), "abc");
    }
}
