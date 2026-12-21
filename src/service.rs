//! The real backend: Bluetooth Classic (RFCOMM) listener, pairing flow, stored
//! phones and mouse injection, glued to the UI through [`Backend`].
//!
//! Locking: everything mutable lives in one `Mutex<State>` (store included), so
//! there is no lock ordering to get wrong. Input events bypass it (atomics only), and the
//! per-session housekeeping only `try_lock`s it: a UI or tray thread that is slow, throttled
//! or stuck while holding the lock can delay a status update but never the mouse.

use std::cell::{Cell, RefCell};
use std::io::{self, Read, Write};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, AtomicUsize, Ordering};
use std::sync::{mpsc, Arc, Condvar, Mutex, MutexGuard, TryLockError, Weak};
use std::thread;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use uuid::Uuid;
use vm_core::connection::{
    serve_with, Decision, PcHooks, ServeConfig, SessionStats, Transport, CLOSE_SILENT,
};
use vm_core::protocol::{
    now_unix, qr_uri, Msg, PairingToken, RejectReason, LINK_WIFI_DIRECT, SERVICE_UUID,
    WINDOW_ACTION_MINIMIZE,
};
use vm_core::store::{SecretProtector, Store};
use vm_platform::{
    computer_name, disable_thread_power_throttling, dpapi_protect, dpapi_unprotect,
    minimize_foreground_window, open_folder, radio_probe, set_thread_priority_highest, BtStream,
    Injector, RadioInfo, RfcommListener, TimerResolution,
};
use windows::Win32::Foundation::{FILETIME, SYSTEMTIME};
use windows::Win32::System::Time::{FileTimeToSystemTime, SystemTimeToTzSpecificLocalTime};

use crate::backend::{
    Backend, Command, LinkStatus, PairRequest, PhoneRow, QrStatus, QuickAction, UiState,
};
use crate::filelog::{self, LogSink};
use crate::quick::{self, QuickEnv, QuickStore};

const TOKEN_LIFETIME: Duration = Duration::from_secs(300);
const MONITOR_PERIOD: Duration = Duration::from_secs(3);
/// "Bluetooth off" is declared only after this many radio checks failed in a row (~9 s): one
/// failed query (radio busy, driver hiccup, sleep/resume) must not tear anything down.
const RADIO_FAIL_LIMIT: u32 = 3;
/// The accept loop retries on its own after an error and only hands the listener back to the
/// monitor (which recreates it) after this many errors in a row.
const ACCEPT_GIVE_UP: u32 = 10;
/// While more input than this is queued for the injector, consecutive MOVEs are merged so a
/// stuck `SendInput` cannot build up unbounded cursor lag.
const COALESCE_ABOVE: usize = 32;
/// Queued input jobs above which new MOVE/WHEEL/ZOOM are dropped (a stuck injector must not grow
/// the queue forever); BUTTON, keys and RELEASE_ALL always get in.
const MAX_BACKLOG: usize = 2048;
/// Longest a `release_buttons` waits for the injector thread to confirm.
const RELEASE_WAIT: Duration = Duration::from_millis(250);
const MAX_LOG: usize = 200;
/// Longest a Quick launch key combo waits for the injector thread.
const KEYS_WAIT: Duration = Duration::from_secs(3);
const NO_ACTIVITY: u64 = u64::MAX;

/// BYE reasons from the protocol.
const BYE_USER: u8 = 0;
const BYE_REVOKED: u8 = 1;
const BYE_APP_EXIT: u8 = 3;

thread_local! {
    /// Serial of the session slot owned by the current connection thread
    /// (0 = none). Set in `begin_session`; the hooks run on that same thread.
    static SERIAL: Cell<u64> = const { Cell::new(0) };
}

fn my_serial() -> u64 {
    SERIAL.with(|s| s.get())
}

thread_local! {
    /// Remote address of the connection served by this thread (diagnostic log only).
    static PEER: RefCell<String> = const { RefCell::new(String::new()) };
}

fn my_peer() -> String {
    PEER.with(|p| {
        let p = p.borrow();
        if p.is_empty() { "unknown".to_owned() } else { p.clone() }
    })
}

// ---------------------------------------------------------------------------
// DPAPI protector
// ---------------------------------------------------------------------------

struct Dpapi;

impl SecretProtector for Dpapi {
    fn protect(&self, d: &[u8]) -> io::Result<Vec<u8>> {
        dpapi_protect(d)
    }
    fn unprotect(&self, d: &[u8]) -> io::Result<Vec<u8>> {
        dpapi_unprotect(d)
    }
}

// ---------------------------------------------------------------------------
// Transport: RFCOMM. It waits with select, never with SO_RCVTIMEO.
// ---------------------------------------------------------------------------

struct StreamTransport(BtStream);

impl Read for StreamTransport {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        self.0.read(buf)
    }
}

impl Write for StreamTransport {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        self.0.write(buf)
    }
    fn flush(&mut self) -> io::Result<()> {
        self.0.flush()
    }
}

impl Transport for StreamTransport {
    fn wait_readable(&self, timeout: Duration) -> io::Result<bool> {
        self.0.wait_readable(timeout)
    }
}

// ---------------------------------------------------------------------------
// Local time helpers (no extra crates)
// ---------------------------------------------------------------------------

fn local_fields(secs: u64) -> SYSTEMTIME {
    // FILETIME = 100 ns ticks since 1601-01-01.
    let ticks = (secs + 11_644_473_600) * 10_000_000;
    let ft = FILETIME {
        dwLowDateTime: ticks as u32,
        dwHighDateTime: (ticks >> 32) as u32,
    };
    let mut utc = SYSTEMTIME::default();
    let mut local = SYSTEMTIME::default();
    // SAFETY: all pointers refer to valid locals for the duration of the calls;
    // `None` asks for the current time zone.
    unsafe {
        if FileTimeToSystemTime(&ft, &mut utc).is_err() {
            return SYSTEMTIME::default();
        }
        if SystemTimeToTzSpecificLocalTime(None, &utc, &mut local).is_ok() {
            local
        } else {
            utc
        }
    }
}

fn fmt_hms(secs: u64) -> String {
    let t = local_fields(secs);
    format!("{:02}:{:02}:{:02}", t.wHour, t.wMinute, t.wSecond)
}

/// "2026-12-04 14:03:22.123" in local time, for the persistent log.
fn log_stamp() -> String {
    let now = SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default();
    let t = local_fields(now.as_secs());
    format!(
        "{:04}-{:02}-{:02} {:02}:{:02}:{:02}.{:03}",
        t.wYear,
        t.wMonth,
        t.wDay,
        t.wHour,
        t.wMinute,
        t.wSecond,
        now.subsec_millis()
    )
}

/// 7.9 s / 12m03s / 2h05m10s.
fn fmt_duration(d: Duration) -> String {
    let secs = d.as_secs();
    if secs < 60 {
        format!("{:.1}s", d.as_secs_f32())
    } else if secs < 3600 {
        format!("{}m{:02}s", secs / 60, secs % 60)
    } else {
        format!("{}h{:02}m{:02}s", secs / 3600, (secs % 3600) / 60, secs % 60)
    }
}

fn fmt_date_time(secs: u64) -> String {
    let t = local_fields(secs);
    format!(
        "{:04}-{:02}-{:02} {:02}:{:02}",
        t.wYear, t.wMonth, t.wDay, t.wHour, t.wMinute
    )
}

// ---------------------------------------------------------------------------
// State
// ---------------------------------------------------------------------------

/// One connection that was granted a session slot by `begin_session`.
struct Slot {
    serial: u64,
    phone_id: Uuid,
    name: String,
    /// `Some(reason)` = send BYE with this reason and close.
    close: Option<u8>,
    /// `session_started` was called (the handshake succeeded).
    started: bool,
    since: String,
    /// Control messages for the connection thread to send (it is the only writer of its link).
    outbox: Vec<Msg>,
    /// Closed because the same phone connected again (not because anybody pressed Disconnect).
    replaced: bool,
}

struct Pending {
    serial: u64,
    phone_name: String,
    code: String,
    deadline: Instant,
    answer: Option<bool>,
}

struct Listener {
    l: Arc<RfcommListener>,
    alive: Arc<AtomicBool>,
}

/// The pairing code is created at start and by "New code" only; it is never replaced on its own.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum CodeState {
    Active,
    Expired,
    /// A pairing used it up.
    Used,
}

struct State {
    store: Store,
    token: PairingToken,
    code: CodeState,
    radio: Option<RadioInfo>,
    radio_known: bool,
    qr_uri: String,
    base_status: LinkStatus,
    channel: Option<u8>,
    listener: Option<Listener>,
    accept_error: Option<String>,
    last_error: Option<String>,
    skip_bind: bool,
    slots: Vec<Slot>,
    pair: Option<Pending>,
    log: Arc<Vec<(String, String)>>,
    /// Wakes the window when something it shows changed (`None` before the UI exists).
    wake: Option<Arc<dyn Fn() + Send + Sync>>,
    ev_rate: f32,
    ev_since: Instant,
    /// 1 ms system timer while a phone is connected (released when the last one leaves).
    timer: Option<TimerResolution>,
    /// Persistent diagnostic log (`None` in screenshot mode and in most tests).
    file_log: Option<LogSink>,
    /// Failed radio checks in a row.
    radio_failures: u32,
    /// How many RFCOMM listeners (and SDP records) this run has created.
    listeners_created: u32,
}

/// Write a line to the persistent log only.
fn push_file(st: &State, text: impl AsRef<str>) {
    if let Some(sink) = &st.file_log {
        sink.line(format!("{}  {}", log_stamp(), text.as_ref()));
    }
}

/// Activity log (UI) and persistent log.
fn push_log(st: &mut State, text: impl Into<String>) {
    let text = text.into();
    push_file(st, &text);
    let log = Arc::make_mut(&mut st.log);
    log.push((fmt_hms(now_unix()), text));
    if log.len() > MAX_LOG {
        log.remove(0);
    }
    wake(st);
}

/// Ask the window to repaint (no-op until the UI registered itself).
fn wake(st: &State) {
    if let Some(wake) = &st.wake {
        wake();
    }
}

fn save_store(st: &mut State) {
    if let Err(e) = st.store.save() {
        push_log(st, format!("Could not save settings: {e}"));
    }
}

fn refresh_qr(st: &mut State) {
    st.qr_uri = match &st.radio {
        Some(r) => qr_uri(
            st.store.pc_id,
            &st.store.pc_name,
            &r.address,
            &st.store.public_sec1(),
            &st.token,
        ),
        None => String::new(),
    };
}

fn new_token(st: &mut State) {
    st.token = PairingToken::new(TOKEN_LIFETIME);
    st.code = CodeState::Active;
    refresh_qr(st);
}

/// An expired code is NOT replaced: the QR goes away until the person presses "New code".
fn expire_code_if_needed(st: &mut State) {
    if st.code == CodeState::Active && st.token.expired() {
        st.code = CodeState::Expired;
        push_log(st, "Pairing code expired — press New code");
    }
}

/// Queue a control message on the session slot of one connection (it is gone: nothing happens).
fn queue_to_serial(st: &mut State, serial: u64, m: Msg) {
    if let Some(s) = st.slots.iter_mut().find(|s| s.serial == serial && s.started && s.close.is_none()) {
        s.outbox.push(m);
    }
}

/// Queue a control message on every live slot.
fn queue_msg(st: &mut State, m: Msg) {
    for s in st.slots.iter_mut().filter(|s| s.started && s.close.is_none()) {
        s.outbox.push(m.clone());
    }
}

fn config_candidates() -> Vec<PathBuf> {
    let mut v = Vec::new();
    if let Some(appdata) = std::env::var_os("APPDATA") {
        v.push(PathBuf::from(appdata).join("VirtuaMouse").join("config.json"));
    }
    v.push(std::env::temp_dir().join("VirtuaMouse").join("config.json"));
    v
}

/// Load (or create) the store. An unreadable config is kept as `config.json.bad`
/// and replaced by a fresh identity, so the app always starts.
fn open_store(notes: &mut Vec<String>) -> Store {
    let name = computer_name();
    let mut last_err = String::new();
    for path in config_candidates() {
        match Store::load_or_create(path.clone(), &name, Box::new(Dpapi)) {
            Ok(s) => return s,
            Err(e) => {
                last_err = e.to_string();
                if path.exists() {
                    let mut bad = path.clone().into_os_string();
                    bad.push(".bad");
                    if std::fs::rename(&path, PathBuf::from(&bad)).is_ok() {
                        notes.push(format!(
                            "Settings were unreadable ({last_err}) — saved as config.json.bad, new identity created"
                        ));
                        if let Ok(s) = Store::load_or_create(path, &name, Box::new(Dpapi)) {
                            return s;
                        }
                    }
                }
            }
        }
    }
    // Nothing worked: run with a throw-away identity in a unique temp file.
    notes.push(format!("Could not use any settings file ({last_err}) — nothing will be remembered"));
    let path = std::env::temp_dir().join(format!("VirtuaMouse-{}.json", std::process::id()));
    Store::load_or_create(path, &name, Box::new(Dpapi)).expect("temporary settings store")
}

// ---------------------------------------------------------------------------
// Input injection runs on its own thread: the connection thread that reads the socket only
// queues the event. A slow `SendInput` (a sluggish mouse hook, a busy desktop) then delays the
// cursor, never the reading of frames, the PONGs or the liveness check.
// ---------------------------------------------------------------------------

enum InputJob {
    Move { dx: i32, dy: i32 },
    Button { button: u8, down: bool },
    Wheel(i32),
    HWheel(i32),
    Zoom(i32),
    /// Release everything; the optional sender is told when it is done.
    ReleaseAll(Option<mpsc::Sender<()>>),
    /// Quick launch key combo (names of TASK-21); the result goes back through the sender.
    Keys(Vec<String>, mpsc::Sender<Result<(), String>>),
    /// Text typed from the phone, in order with the mouse events.
    Text(String),
    /// One key press from the phone, in order with the mouse events.
    Key { mods: u8, vk: u8 },
}

/// Work for the Quick launch thread: running a program can take a while, never on the session path.
enum QuickJob {
    Launch { serial: u64, slot: u8, revision: u32 },
    Icon { serial: u64, slot: u8 },
    /// The editor's Test button.
    Test(usize),
    /// WINDOW_ACTION from the phone, run off the session read path.
    WindowAction(u8),
}

struct InputQueue {
    tx: mpsc::Sender<InputJob>,
    backlog: Arc<AtomicUsize>,
}

impl InputQueue {
    /// `false` if the injector thread is gone.
    fn send(&self, job: InputJob) -> bool {
        // Queue full (injector stuck): drop the continuous input, never a button, key combo or release.
        let droppable = matches!(
            job,
            InputJob::Move { .. } | InputJob::Wheel(_) | InputJob::HWheel(_) | InputJob::Zoom(_)
        );
        if droppable && self.backlog.load(Ordering::Relaxed) >= MAX_BACKLOG {
            return true;
        }
        self.backlog.fetch_add(1, Ordering::Relaxed);
        let ok = self.tx.send(job).is_ok();
        if !ok {
            self.backlog.fetch_sub(1, Ordering::Relaxed);
        }
        ok
    }
}

fn spawn_input_worker(inj: Arc<Injector>) -> Option<InputQueue> {
    let (tx, rx) = mpsc::channel();
    let backlog = Arc::new(AtomicUsize::new(0));
    let b = Arc::clone(&backlog);
    thread::Builder::new()
        .name("vm-input".into())
        .spawn(move || input_worker(inj, rx, b))
        .ok()?;
    Some(InputQueue { tx, backlog })
}

fn input_worker(inj: Arc<Injector>, rx: mpsc::Receiver<InputJob>, backlog: Arc<AtomicUsize>) {
    realtime_thread();
    let mut carry: Option<InputJob> = None;
    loop {
        let job = match carry.take() {
            Some(j) => j,
            None => match rx.recv() {
                Ok(j) => {
                    backlog.fetch_sub(1, Ordering::Relaxed);
                    j
                }
                Err(_) => return, // the service is gone
            },
        };
        let job = match job {
            InputJob::Move { mut dx, mut dy } => {
                // Only when the injector is far behind: merge the MOVEs that wait in a row.
                while backlog.load(Ordering::Relaxed) > COALESCE_ABOVE {
                    match rx.try_recv() {
                        Ok(next) => {
                            backlog.fetch_sub(1, Ordering::Relaxed);
                            match next {
                                InputJob::Move { dx: ax, dy: ay } => {
                                    dx = dx.saturating_add(ax);
                                    dy = dy.saturating_add(ay);
                                }
                                other => {
                                    carry = Some(other);
                                    break;
                                }
                            }
                        }
                        Err(_) => break,
                    }
                }
                InputJob::Move { dx, dy }
            }
            other => other,
        };
        // A panic must not end the thread: input would silently stop for good.
        let _ = catch_unwind(AssertUnwindSafe(|| match job {
            InputJob::Move { dx, dy } => inj.move_rel(dx, dy),
            InputJob::Button { button, down } => inj.button(button, down),
            InputJob::Wheel(d) => inj.wheel(d),
            InputJob::HWheel(d) => inj.hwheel(d),
            InputJob::Zoom(d) => inj.zoom(d),
            InputJob::ReleaseAll(ack) => {
                inj.release_all();
                if let Some(ack) = ack {
                    let _ = ack.send(());
                }
            }
            InputJob::Keys(keys, done) => {
                let refs: Vec<&str> = keys.iter().map(String::as_str).collect();
                let _ = done.send(inj.key_combo(&refs));
            }
            InputJob::Text(ref text) => inj.text(text),
            InputJob::Key { mods, vk } => {
                let _ = inj.key(mods, vk);
            }
        }));
    }
}

// ---------------------------------------------------------------------------
// Shared inner object (also the PcHooks implementation)
// ---------------------------------------------------------------------------

struct Inner {
    screenshot: bool,
    start: Instant,
    shutting_down: AtomicBool,
    /// Owned by the injector thread too; tests read the held buttons / recorded events from here.
    #[cfg_attr(not(test), allow(dead_code))]
    injector: Option<Arc<Injector>>,
    /// Feeds the injector thread (`None` without an injector, e.g. screenshot mode).
    input_q: Option<InputQueue>,
    /// (connection serial, LINK_MODE value) from old phone apps. The reader only queues it here;
    /// the next `poll_outbound` of that connection answers (the reader never waits for the state).
    deferred_link: Mutex<Vec<(u64, u8)>>,
    /// Folder of the persistent log.
    log_dir: PathBuf,
    /// The Quick launch buttons. A leaf lock: nothing else is locked while it is held.
    quick: Mutex<QuickStore>,
    quick_env: Mutex<QuickEnv>,
    /// Feeds the Quick launch thread.
    quick_tx: Mutex<Option<mpsc::Sender<QuickJob>>>,
    st: Mutex<State>,
    cv: Condvar,
    events: AtomicU32,
    last_activity_ms: AtomicU64,
    serial_gen: AtomicU64,
}

impl Inner {
    fn lock(&self) -> MutexGuard<'_, State> {
        self.st.lock().unwrap_or_else(|p| p.into_inner())
    }

    /// Non-blocking variant for the session threads: `None` while someone else holds the lock.
    fn try_lock(&self) -> Option<MutexGuard<'_, State>> {
        match self.st.try_lock() {
            Ok(g) => Some(g),
            Err(TryLockError::Poisoned(p)) => Some(p.into_inner()),
            Err(TryLockError::WouldBlock) => None,
        }
    }

    fn now_ms(&self) -> u64 {
        self.start.elapsed().as_millis() as u64
    }

    fn quick(&self) -> MutexGuard<'_, QuickStore> {
        self.quick.lock().unwrap_or_else(|p| p.into_inner())
    }

    fn quick_env(&self) -> QuickEnv {
        self.quick_env.lock().unwrap_or_else(|p| p.into_inner()).clone()
    }

    /// Wake the window after a change that does not go through `push_log` (e.g. a new icon).
    fn wake_ui(&self) {
        wake(&self.lock());
    }

    fn queue_quick_job(&self, job: QuickJob) {
        if let Some(tx) = self.quick_tx.lock().unwrap_or_else(|p| p.into_inner()).as_ref() {
            let _ = tx.send(job);
        }
    }

    /// Load the Quick launch buttons from `path` and start extracting their icons.
    fn load_quick(self: &Arc<Self>, path: PathBuf) {
        let (store, note) = QuickStore::open(path);
        *self.quick() = store;
        if let Some(note) = note {
            push_log(&mut self.lock(), note);
        }
        self.refresh_quick_icons();
    }

    /// Send the current buttons to the connected phone.
    fn push_quick_config(&self) {
        let mut st = self.lock();
        let m = self.quick().config_msg();
        queue_msg(&mut st, m);
    }

    /// Extract the missing program icons on their own thread (a slow or dead path must not block
    /// the UI or a launch), then send the buttons again. `false` = nothing to do.
    fn refresh_quick_icons(self: &Arc<Self>) -> bool {
        let todo = self.quick().take_pending_icons();
        if todo.is_empty() {
            return false;
        }
        let inner = Arc::clone(self);
        let spawned = thread::Builder::new().name("vm-quick-icons".into()).spawn(move || {
            let icon = inner.quick_env().icon;
            for (i, path) in todo {
                let png = catch_unwind(AssertUnwindSafe(|| icon(&path))).ok().flatten();
                inner.quick().set_icon(i, &path, png);
            }
            inner.push_quick_config();
            inner.wake_ui();
        });
        if spawned.is_err() {
            self.push_quick_config();
        }
        true
    }

    /// Run button `slot` on this PC. Returns its label and what happened.
    fn run_quick(&self, slot: usize) -> (String, Result<(), String>) {
        let Some(s) = self.quick().slot(slot).cloned() else {
            return (String::new(), Err("Empty button".into()));
        };
        let result = match s.action {
            QuickAction::Empty => Err("Empty button".to_owned()),
            QuickAction::Program { path, args } => {
                let open = self.quick_env().open;
                open(&path, &args).map_err(|e| format!("Could not start: {e}"))
            }
            QuickAction::Keys { keys } => match &self.input_q {
                // Same ordered thread as the mouse events: the injector keeps its priority.
                Some(q) => {
                    let (tx, rx) = mpsc::channel();
                    if q.send(InputJob::Keys(keys, tx)) {
                        rx.recv_timeout(KEYS_WAIT)
                            .unwrap_or_else(|_| Err("The keys did not go through in time".into()))
                    } else {
                        Err("Keyboard input is not available".into())
                    }
                }
                None => Err("Keyboard input is not available".into()),
            },
        };
        (s.label, result)
    }

    fn quick_job(&self, job: QuickJob) {
        match job {
            QuickJob::Test(i) => {
                let (label, r) = self.run_quick(i);
                let text = match r {
                    Ok(()) => format!("Quick launch test: button {} \"{label}\" ran", i + 1),
                    Err(e) => format!("Quick launch test: button {} failed — {e}", i + 1),
                };
                push_log(&mut self.lock(), text);
            }
            QuickJob::Launch { serial, slot, revision } => {
                let current = self.quick().revision();
                let stale = revision != current;
                let (label, r) =
                    if stale { (String::new(), Err("Buttons changed on the PC".to_owned())) } else { self.run_quick(usize::from(slot)) };
                let mut st = self.lock();
                let n = u32::from(slot) + 1;
                push_log(
                    &mut st,
                    match &r {
                        Ok(()) => format!("Quick launch from the phone: button {n} \"{label}\" ran"),
                        Err(e) => format!("Quick launch from the phone: button {n} refused — {e}"),
                    },
                );
                let (ok, msg) = match r {
                    Ok(()) => (true, label),
                    Err(e) => (false, e),
                };
                queue_to_serial(&mut st, serial, Msg::QlResult { slot, ok, msg });
                if stale {
                    let m = self.quick().config_msg();
                    queue_to_serial(&mut st, serial, m);
                }
            }
            QuickJob::Icon { serial, slot } => {
                let msgs = self.quick().icon_msgs(slot);
                let mut st = self.lock();
                for m in msgs {
                    queue_to_serial(&mut st, serial, m);
                }
            }
            QuickJob::WindowAction(action) => {
                let text = match action {
                    WINDOW_ACTION_MINIMIZE if minimize_foreground_window() => {
                        "Window minimized from phone".to_owned()
                    }
                    WINDOW_ACTION_MINIMIZE => {
                        "Window action from the phone: no foreground window to minimize".to_owned()
                    }
                    other => format!("Window action {other} from the phone: unknown, ignored"),
                };
                push_log(&mut self.lock(), text);
            }
        }
    }

    /// SetQuickSlot / SwapQuickSlots / TestQuickSlot from the UI.
    fn quick_command(self: &Arc<Self>, cmd: Command) {
        match cmd {
            Command::SetQuickSlot(i, slot) => {
                let saved = self.quick().set(i, slot);
                match saved {
                    Err(e) => push_log(&mut self.lock(), format!("Quick launch: {e}")),
                    Ok(warning) => {
                        {
                            let mut st = self.lock();
                            push_log(&mut st, format!("Quick launch: button {} saved", i + 1));
                            if let Some(w) = warning {
                                push_log(&mut st, w);
                            }
                        }
                        // With a new program the icon follows in a moment and the buttons go out then.
                        if !self.refresh_quick_icons() {
                            self.push_quick_config();
                        }
                    }
                }
            }
            Command::SwapQuickSlots(a, b) => {
                let saved = self.quick().swap(a, b);
                match saved {
                    Err(e) => push_log(&mut self.lock(), format!("Quick launch: {e}")),
                    Ok(warning) => {
                        {
                            let mut st = self.lock();
                            push_log(&mut st, format!("Quick launch: buttons {} and {} swapped", a + 1, b + 1));
                            if let Some(w) = warning {
                                push_log(&mut st, w);
                            }
                        }
                        // Icons moved with the buttons: only the new order goes to the phone.
                        self.push_quick_config();
                    }
                }
            }
            Command::TestQuickSlot(i) => self.queue_quick_job(QuickJob::Test(i)),
            _ => {}
        }
    }

    /// Release every held button, in order with the input already queued. Waits (briefly) until
    /// the injector thread has done it, so callers see the result at once.
    fn release_buttons(&self) {
        let Some(q) = &self.input_q else { return };
        let (ack_tx, ack_rx) = mpsc::channel();
        if q.send(InputJob::ReleaseAll(Some(ack_tx))) {
            let _ = ack_rx.recv_timeout(RELEASE_WAIT);
        }
    }

    /// Radio presence, QR and status. Also detects a dead accept thread.
    ///
    /// One failed radio query is not "Bluetooth off": the listener, the SDP record and the
    /// running sessions are left alone until `RADIO_FAIL_LIMIT` checks failed in a row.
    fn apply_radio(&self, st: &mut State, probe: Result<RadioInfo, String>) {
        let first = !st.radio_known;
        st.radio_known = true;
        let radio = match probe {
            Ok(r) => {
                if st.radio_failures > 0 {
                    let n = st.radio_failures;
                    push_file(st, format!("Bluetooth radio check OK again after {n} failed check(s)"));
                    st.radio_failures = 0;
                }
                Some(r)
            }
            Err(why) => {
                st.radio_failures = st.radio_failures.saturating_add(1);
                let n = st.radio_failures;
                if n <= RADIO_FAIL_LIMIT || n.is_multiple_of(20) {
                    push_file(
                        st,
                        format!("Bluetooth radio check FAILED ({n} in a row, limit {RADIO_FAIL_LIMIT}): {why}"),
                    );
                }
                if st.radio.is_some() && n < RADIO_FAIL_LIMIT {
                    return; // keep everything as it is
                }
                None
            }
        };
        let changed_addr = st.radio.as_ref().map(|r| &r.address) != radio.as_ref().map(|r| &r.address);
        match radio {
            Some(r) => {
                if first || changed_addr || st.radio.is_none() {
                    push_log(st, format!("Bluetooth adapter: {} ({})", r.name, r.address));
                }
                st.radio = Some(r);
                if changed_addr || first {
                    refresh_qr(st);
                }
            }
            None => {
                if first || st.radio.is_some() {
                    push_log(st, "Bluetooth is off or missing");
                }
                st.radio = None;
                st.qr_uri = String::new();
                if connected_phone_present(st) {
                    // Running sessions end on their own (socket error / timeout); the listener
                    // is not touched while a phone is connected.
                    push_file(st, "Bluetooth declared off while a phone is connected: sessions and listener left alone");
                } else if let Some(l) = st.listener.take() {
                    l.l.close();
                    st.channel = None;
                    push_log(st, "Bluetooth listener closed");
                }
                st.base_status = LinkStatus::BluetoothOff;
                wake(st);
                return;
            }
        }

        // Accept thread died on its own?
        let dead = st.listener.as_ref().is_some_and(|l| !l.alive.load(Ordering::SeqCst));
        if dead {
            if let Some(l) = st.listener.take() {
                l.l.close();
            }
            st.channel = None;
            let msg = st
                .accept_error
                .take()
                .unwrap_or_else(|| "Bluetooth listener stopped".to_owned());
            let text = format!("Bluetooth error: {msg}");
            push_file(st, format!("Accept loop ended ({msg}): the listener will be created again"));
            st.base_status = LinkStatus::Error(text.clone());
            if st.last_error.as_deref() != Some(&text) {
                push_log(st, text.clone());
                st.last_error = Some(text);
            }
            st.skip_bind = true; // retry on the next monitor tick
            return;
        }

        if st.listener.is_some() || self.screenshot {
            if st.base_status != LinkStatus::Waiting {
                st.base_status = LinkStatus::Waiting;
                wake(st);
            }
        }
    }

    fn tick(self: &Arc<Self>) {
        let radio = radio_probe();
        let need_bind = {
            let mut st = self.lock();
            st.skip_bind = false;
            expire_code_if_needed(&mut st);
            self.apply_radio(&mut st, radio);
            !self.screenshot && st.radio.is_some() && st.listener.is_none() && !st.skip_bind
        };
        if !need_bind {
            return;
        }
        match RfcommListener::bind_and_register(SERVICE_UUID, "VirtuaMouse") {
            Ok(l) => {
                let l = Arc::new(l);
                let alive = Arc::new(AtomicBool::new(true));
                {
                    let mut st = self.lock();
                    if self.shutting_down.load(Ordering::SeqCst) {
                        l.close();
                        return;
                    }
                    st.channel = Some(l.channel());
                    st.listener = Some(Listener { l: l.clone(), alive: alive.clone() });
                    st.base_status = LinkStatus::Waiting;
                    st.last_error = None;
                    st.listeners_created += 1;
                    push_log(&mut st, format!("Listening on Bluetooth RFCOMM channel {}", l.channel()));
                    let n = st.listeners_created;
                    push_file(&st, format!("Listener #{n} created (SDP record registered, channel {})", l.channel()));
                }
                let inner = Arc::clone(self);
                let spawned = thread::Builder::new()
                    .name("vm-accept".into())
                    .spawn(move || accept_loop(inner, l, alive));
                if let Err(e) = spawned {
                    let mut st = self.lock();
                    if let Some(l) = st.listener.take() {
                        l.l.close();
                    }
                    st.channel = None;
                    push_file(&st, format!("Could not start the accept thread: {e}"));
                    st.base_status = LinkStatus::Error(format!("Could not start listener: {e}"));
                }
            }
            Err(e) => {
                let text = format!("Bluetooth error: {e}");
                let mut st = self.lock();
                st.base_status = LinkStatus::Error(text.clone());
                if st.last_error.as_deref() != Some(&text) {
                    push_log(&mut st, text.clone());
                    st.last_error = Some(text);
                }
            }
        }
    }

    fn open_log_folder(&self) {
        let _ = std::fs::create_dir_all(&self.log_dir);
        if !open_folder(&self.log_dir) {
            let text = format!("Could not open the log folder {}", self.log_dir.display());
            push_log(&mut self.lock(), text);
        }
    }

    fn command(self: &Arc<Self>, cmd: Command) {
        if matches!(cmd, Command::OpenLogFolder) {
            // The shell call must not run under the state lock.
            self.open_log_folder();
            return;
        }
        if matches!(cmd, Command::SetQuickSlot(..) | Command::SwapQuickSlots(..) | Command::TestQuickSlot(_)) {
            self.quick_command(cmd);
            return;
        }
        let mut st = self.lock();
        match cmd {
            Command::NewCode => {
                new_token(&mut st);
                push_log(&mut st, "New pairing code generated");
            }
            Command::SetPcName(name) => {
                let name: String = name.trim().chars().take(64).collect();
                if !name.is_empty() && name != st.store.pc_name {
                    st.store.set_name(&name);
                    save_store(&mut st);
                    // The name is part of the QR; an expired or used code stays that way.
                    if st.code == CodeState::Active {
                        new_token(&mut st);
                    } else {
                        refresh_qr(&mut st);
                    }
                    push_log(&mut st, format!("PC name changed to \"{name}\""));
                }
            }
            Command::Disconnect => {
                let mut any = false;
                for s in st.slots.iter_mut().filter(|s| s.started && s.close.is_none()) {
                    s.close = Some(BYE_USER);
                    any = true;
                }
                if any {
                    push_log(&mut st, "Disconnecting phone");
                }
            }
            Command::Revoke(id) => {
                let found = st
                    .store
                    .phones
                    .iter()
                    .find(|p| p.id.to_string() == id)
                    .map(|p| (p.id, p.name.clone()));
                if let Some((uuid, name)) = found {
                    st.store.revoke(uuid);
                    save_store(&mut st);
                    for s in st.slots.iter_mut().filter(|s| s.phone_id == uuid) {
                        s.close = Some(BYE_REVOKED);
                    }
                    push_log(&mut st, format!("Revoked {name}"));
                    self.cv.notify_all();
                }
            }
            Command::AnswerPairing(accept) => {
                if let Some(p) = st.pair.as_mut() {
                    if p.answer.is_none() {
                        p.answer = Some(accept);
                        self.cv.notify_all();
                    }
                }
            }
            Command::SetTrayOnConnect(on) => {
                if st.store.tray_on_connect != on {
                    st.store.tray_on_connect = on;
                    save_store(&mut st);
                }
            }
            Command::Log(text) => push_log(&mut st, text),
            Command::OpenLogFolder => {} // handled above, before the lock
            Command::SetQuickSlot(..) | Command::SwapQuickSlots(..) | Command::TestQuickSlot(_) => {} // handled above, before the lock
        }
    }

    fn snapshot(&self) -> UiState {
        let mut st = self.lock();
        expire_code_if_needed(&mut st);

        let now = Instant::now();
        let elapsed = now.duration_since(st.ev_since);
        if elapsed >= Duration::from_millis(500) {
            let n = self.events.swap(0, Ordering::Relaxed);
            st.ev_rate = n as f32 / elapsed.as_secs_f32();
            st.ev_since = now;
        }

        let current = st
            .slots
            .iter()
            .filter(|s| s.started && s.close.is_none())
            .max_by_key(|s| s.serial);
        let connected_phone = current.map(|s| s.name.clone());
        let connected_since = current.map(|s| s.since.clone());

        let status = if st.pair.is_some() {
            LinkStatus::PairingRequest
        } else if let Some(name) = &connected_phone {
            LinkStatus::Connected { phone: name.clone() }
        } else {
            st.base_status.clone()
        };

        let last_activity_ms = if connected_phone.is_some() {
            let at = self.last_activity_ms.load(Ordering::Relaxed);
            (at != NO_ACTIVITY).then(|| self.now_ms().saturating_sub(at))
        } else {
            None
        };

        let phones = st
            .store
            .phones
            .iter()
            .map(|p| {
                let id = p.id.to_string();
                let active = st
                    .slots
                    .iter()
                    .any(|s| s.started && s.close.is_none() && s.phone_id == p.id);
                PhoneRow {
                    short_id: id.chars().take(8).collect(),
                    id,
                    name: p.name.clone(),
                    paired_at: fmt_date_time(p.paired_at),
                    last_seen: if active {
                        "now".to_owned()
                    } else {
                        p.last_seen.map(fmt_date_time).unwrap_or_else(|| "never".to_owned())
                    },
                    active,
                }
            })
            .collect();

        let pair_request = st.pair.as_ref().map(|p| {
            let left = p.deadline.saturating_duration_since(now);
            let secs = left.as_secs() + u64::from(left.subsec_nanos() > 0);
            PairRequest {
                phone_name: p.phone_name.clone(),
                code: p.code.clone(),
                seconds_left: secs.min(u32::MAX as u64) as u32,
            }
        });

        let (bt_address, adapter_name) = match &st.radio {
            Some(r) => (r.address.clone(), r.name.clone()),
            None => ("-".to_owned(), "No Bluetooth adapter".to_owned()),
        };
        let active = st.code == CodeState::Active;
        let qr_seconds_left = if st.qr_uri.is_empty() || !active {
            0
        } else {
            st.token.seconds_left().min(u32::MAX as u64) as u32
        };
        let qr_status = match st.code {
            CodeState::Active => QrStatus::Active,
            CodeState::Expired => QrStatus::Expired,
            CodeState::Used => QrStatus::Used,
        };

        UiState {
            status,
            pc_name: st.store.pc_name.clone(),
            device_id: st.store.pc_id.to_string(),
            bt_address,
            adapter_name,
            channel: st.channel,
            qr_uri: if active { st.qr_uri.clone() } else { String::new() },
            qr_seconds_left,
            qr_lifetime: TOKEN_LIFETIME.as_secs() as u32,
            qr_status,
            connected_phone,
            connected_since,
            last_activity_ms,
            events_per_sec: if connected_phone_present(&st) { st.ev_rate } else { 0.0 },
            phones,
            pair_request,
            log: Arc::clone(&st.log),
            tray_on_connect: st.store.tray_on_connect,
            log_dir: self.log_dir.display().to_string(),
            quick_slots: self.quick().ui_slots(),
        }
    }

    fn drop_slot(&self, serial: u64) {
        if serial == 0 {
            return;
        }
        let mut st = self.lock();
        st.slots.retain(|s| s.serial != serial);
        if !connected_phone_present(&st) {
            st.timer = None;
        }
    }

    fn shutdown(&self) {
        if self.shutting_down.swap(true, Ordering::SeqCst) {
            return;
        }
        {
            let mut st = self.lock();
            push_file(&st, "VirtuaMouse is closing: sessions get BYE 3, listener and SDP record are removed");
            for s in st.slots.iter_mut().filter(|s| s.close.is_none()) {
                s.close = Some(BYE_APP_EXIT);
            }
            self.cv.notify_all();
        }
        // Give active sessions a moment to send their BYE (they poll every 250 ms).
        let deadline = Instant::now() + Duration::from_millis(1200);
        while Instant::now() < deadline {
            let busy = self.lock().slots.iter().any(|s| s.started);
            if !busy {
                break;
            }
            thread::sleep(Duration::from_millis(20));
        }
        let listener = {
            let mut st = self.lock();
            st.channel = None;
            st.timer = None;
            st.listener.take()
        };
        if let Some(l) = listener {
            l.l.close(); // unregisters the SDP record
        }
        self.release_buttons();
        // The last lines (session ends, "closing") must be on disk before the process exits.
        let sink = self.lock().file_log.clone();
        if let Some(sink) = sink {
            sink.flush(Duration::from_millis(500));
        }
    }
}

fn connected_phone_present(st: &State) -> bool {
    st.slots.iter().any(|s| s.started && s.close.is_none())
}

/// Threads that carry input (accept loops and sessions): top priority and never power-throttled,
/// so a hidden window cannot slow the mouse down (Windows 11 EcoQoS).
fn realtime_thread() {
    set_thread_priority_highest();
    disable_thread_power_throttling();
}

/// Accepts RFCOMM connections. It only ends when the listener was closed on purpose or after
/// `ACCEPT_GIVE_UP` errors in a row (then the monitor creates a new listener and logs it): any
/// single accept / spawn error or panic is logged and the loop carries on.
fn accept_loop(inner: Arc<Inner>, l: Arc<RfcommListener>, alive: Arc<AtomicBool>) {
    realtime_thread();
    let mut errors: u32 = 0;
    loop {
        if l.is_closed() || inner.shutting_down.load(Ordering::SeqCst) {
            break;
        }
        let failure = match catch_unwind(AssertUnwindSafe(|| l.accept())) {
            Ok(Ok(stream)) => {
                errors = 0;
                let peer = stream.peer_address();
                push_file(&inner.lock(), format!("Bluetooth connection accepted from {peer}"));
                spawn_connection(
                    Arc::clone(&inner),
                    StreamTransport(stream),
                    ServeConfig::default(),
                    peer,
                );
                continue;
            }
            Ok(Err(e)) => {
                if l.is_closed() || inner.shutting_down.load(Ordering::SeqCst) {
                    break; // closed on purpose
                }
                e.to_string()
            }
            Err(_) => "the accept call panicked".to_owned(),
        };
        errors += 1;
        let giving_up = errors >= ACCEPT_GIVE_UP;
        {
            let mut st = inner.lock();
            push_log(
                &mut st,
                format!(
                    "Bluetooth accept error ({errors}/{ACCEPT_GIVE_UP}): {failure} — {}",
                    if giving_up { "giving up, the listener will be created again" } else { "retrying" }
                ),
            );
            if giving_up {
                st.accept_error = Some(failure);
            }
        }
        if giving_up {
            break;
        }
        thread::sleep(Duration::from_millis(200u64 << (errors - 1).min(3)).min(Duration::from_secs(2)));
    }
    alive.store(false, Ordering::SeqCst);
}

/// One thread per connection, at the highest priority: it reads, decrypts and queues input.
fn spawn_connection<T: Transport + 'static>(
    inner: Arc<Inner>,
    transport: T,
    cfg: ServeConfig,
    peer: String,
) {
    let for_log = Arc::clone(&inner);
    let spawned = thread::Builder::new().name("vm-conn-bt".into()).spawn(move || {
        realtime_thread();
        SERIAL.with(|s| s.set(0));
        PEER.with(|p| *p.borrow_mut() = peer);
        let result = catch_unwind(AssertUnwindSafe(|| {
            serve_with(transport, &*inner, cfg);
        }));
        let serial = my_serial();
        if result.is_err() {
            inner.release_buttons();
            push_log(&mut inner.lock(), "A connection handler crashed — connection closed");
        }
        // No-op if `session_ended` already freed the slot.
        inner.drop_slot(serial);
    });
    if let Err(e) = spawned {
        // The transport was dropped with the closure: the socket is closed, the phone retries.
        push_log(&mut for_log.lock(), format!("Could not start a connection thread: {e}"));
    }
}

/// Log text for the control messages worth a line in the Activity log.
fn describe_sent(m: &Msg) -> Option<String> {
    match m {
        Msg::WifiUnavailable(reason) => Some(format!("WIFI_UNAVAILABLE ({reason})")),
        _ => None,
    }
}

fn format_sas(sas: &str) -> String {
    if sas.len() == 6 && sas.is_ascii() {
        format!("{} {}", &sas[..3], &sas[3..])
    } else {
        sas.to_owned()
    }
}

impl PcHooks for Inner {
    fn pc_id(&self) -> Uuid {
        self.lock().store.pc_id
    }

    fn pc_static(&self) -> p256::SecretKey {
        self.lock().store.static_key()
    }

    fn pc_name(&self) -> String {
        self.lock().store.pc_name.clone()
    }

    fn pairing_token(&self) -> Option<[u8; 16]> {
        let st = self.lock();
        (st.code == CodeState::Active && !st.token.expired()).then_some(st.token.token)
    }

    fn check_reconnect(&self, phone_id: Uuid, phone_static: &[u8; 65]) -> bool {
        self.lock().store.is_authorized(phone_id, phone_static)
    }

    fn begin_session(&self, phone_id: Uuid) -> Decision {
        let mut st = self.lock();
        if self.shutting_down.load(Ordering::SeqCst) {
            return Decision::Reject(RejectReason::Busy);
        }
        if st.slots.iter().any(|s| s.phone_id != phone_id) {
            return Decision::Reject(RejectReason::Busy);
        }
        // The same phone's older connections are NOT touched here: nobody has proved yet that
        // this HELLO comes from that phone (see `authenticated`).
        let name = st
            .store
            .find(phone_id)
            .map(|p| p.name.clone())
            .unwrap_or_else(|| "phone".to_owned());
        let serial = self.serial_gen.fetch_add(1, Ordering::SeqCst) + 1;
        st.slots.push(Slot {
            serial,
            phone_id,
            name,
            close: None,
            started: false,
            since: String::new(),
            outbox: Vec::new(),
            replaced: false,
        });
        SERIAL.with(|s| s.set(serial));
        Decision::Allow
    }

    /// Same phone coming back, now with a valid AUTH (its old connection may be half dead and still
    /// waiting for its timeout): the old connections are closed at once. They are closed WITHOUT a
    /// BYE: a BYE would read as "the PC disconnected me" on the phone and stop its automatic
    /// reconnect. Their own threads release the held buttons when they end.
    fn authenticated(&self, phone_id: Uuid) {
        let serial = my_serial();
        let mut st = self.lock();
        let mut replaced = 0;
        for s in st.slots.iter_mut().filter(|s| s.serial != serial && s.close.is_none()) {
            s.close = Some(CLOSE_SILENT);
            s.replaced = true;
            replaced += 1;
        }
        if replaced > 0 {
            let name = st
                .store
                .find(phone_id)
                .map(|p| p.name.clone())
                .unwrap_or_else(|| "phone".to_owned());
            push_log(
                &mut st,
                format!("{name} connected again — its previous connection is replaced"),
            );
            self.cv.notify_all();
        }
    }

    fn ask_user(&self, phone_name: &str, sas: &str, timeout: Duration) -> bool {
        let serial = my_serial();
        let deadline = Instant::now() + timeout;
        let mut st = self.lock();
        st.pair = Some(Pending {
            serial,
            phone_name: phone_name.to_owned(),
            code: format_sas(sas),
            deadline,
            answer: None,
        });
        push_log(&mut st, format!("Pairing request from {phone_name}"));

        let (accepted, why) = loop {
            match st.pair.as_ref() {
                Some(p) if p.serial == serial => {
                    if let Some(a) = p.answer {
                        break (a, if a { "" } else { "rejected" });
                    }
                }
                // Replaced by a newer request (same phone reconnecting).
                _ => break (false, "cancelled"),
            }
            let closing = st
                .slots
                .iter()
                .find(|s| s.serial == serial)
                .is_none_or(|s| s.close.is_some());
            if closing || self.shutting_down.load(Ordering::SeqCst) {
                break (false, "cancelled");
            }
            let now = Instant::now();
            if now >= deadline {
                break (false, "timed out");
            }
            let wait = (deadline - now).min(Duration::from_millis(200));
            st = self
                .cv
                .wait_timeout(st, wait)
                .unwrap_or_else(|p| p.into_inner())
                .0;
        };

        if st.pair.as_ref().is_some_and(|p| p.serial == serial) {
            st.pair = None;
        }
        if !accepted {
            push_log(&mut st, format!("Pairing request from {phone_name} {why}"));
        }
        accepted
    }

    fn paired(&self, phone_id: Uuid, phone_name: &str, phone_static: [u8; 65]) {
        let mut st = self.lock();
        st.store.authorize(phone_id, phone_name, phone_static);
        save_store(&mut st);
        st.code = CodeState::Used; // the single-use code is burnt, not replaced
        let serial = my_serial();
        if let Some(s) = st.slots.iter_mut().find(|s| s.serial == serial) {
            s.name = phone_name.to_owned();
        }
        push_log(&mut st, format!("Paired with {phone_name} — pairing code used, press New code for another phone"));
    }

    fn session_started(&self, phone_id: Uuid, phone_name: &str) {
        let serial = my_serial();
        // A fresh session starts with nothing held.
        self.release_buttons();
        let mut st = self.lock();
        let since = fmt_date_time(now_unix());
        if let Some(s) = st.slots.iter_mut().find(|s| s.serial == serial) {
            s.started = true;
            s.name = phone_name.to_owned();
            s.since = since;
        }
        // The phone shows the Quick launch drawer from the first moment of every session, so the
        // buttons are the first thing it gets.
        let config = self.quick().config_msg();
        queue_to_serial(&mut st, serial, config);
        st.store.touch(phone_id);
        save_store(&mut st);
        if st.timer.is_none() {
            st.timer = TimerResolution::begin(1);
        }
        push_file(
            &st,
            format!(
                "SESSION START phone=\"{phone_name}\" id={} peer={}",
                phone_id.to_string().chars().take(8).collect::<String>(),
                my_peer()
            ),
        );
        self.events.store(0, Ordering::Relaxed);
        st.ev_rate = 0.0;
        st.ev_since = Instant::now();
        self.last_activity_ms.store(self.now_ms(), Ordering::Relaxed);
        push_log(&mut st, format!("Connected: {phone_name}"));
    }

    fn input(&self, m: &Msg) {
        // Only queued here: the injector thread calls SendInput, the reader never waits for it.
        if let Some(q) = &self.input_q {
            match *m {
                Msg::Move { dx, dy } => {
                    q.send(InputJob::Move { dx: i32::from(dx), dy: i32::from(dy) });
                }
                Msg::Button { button, down } => {
                    q.send(InputJob::Button { button: button.as_u8(), down });
                }
                Msg::Scroll { v, h } => {
                    if v != 0 {
                        q.send(InputJob::Wheel(i32::from(v)));
                    }
                    if h != 0 {
                        q.send(InputJob::HWheel(i32::from(h)));
                    }
                }
                Msg::Zoom { delta } => {
                    q.send(InputJob::Zoom(i32::from(delta)));
                }
                Msg::ReleaseAll => {
                    q.send(InputJob::ReleaseAll(None));
                }
                Msg::Text(ref text) => {
                    q.send(InputJob::Text(text.clone()));
                }
                Msg::Key { mods, vk } => {
                    q.send(InputJob::Key { mods, vk });
                }
                _ => {}
            }
        }
        self.events.fetch_add(1, Ordering::Relaxed);
        self.last_activity_ms.store(self.now_ms(), Ordering::Relaxed);
    }

    fn session_ended(&self, phone_id: Uuid, why: &str) {
        self.end_session(phone_id, why, None);
    }

    fn session_closed(&self, phone_id: Uuid, why: &str, stats: &SessionStats) {
        self.end_session(phone_id, why, Some(stats));
    }

    fn handshake_failed(&self, why: &str) {
        // Every connection that never got a session slot leaves its reason in the Activity log.
        push_log(&mut self.lock(), format!("Bluetooth connection refused: {why}"));
    }

    fn poll_outbound(&self, _phone_id: Uuid) -> Vec<Msg> {
        let serial = my_serial();
        // Never wait on the shared state from the input path: if the UI holds it right now the
        // queue is looked at again at the next housekeeping (10-20 ms later).
        let Some(mut st) = self.try_lock() else {
            return Vec::new();
        };
        let mine: Vec<u8> = {
            let mut all = self.deferred_link.lock().unwrap_or_else(|p| p.into_inner());
            let mine = all.iter().filter(|(s, _)| *s == serial).map(|(_, l)| *l).collect();
            all.retain(|(s, _)| *s != serial);
            mine
        };
        for link in mine {
            apply_link_mode(&mut st, serial, link);
        }
        let Some(slot) = st.slots.iter_mut().find(|s| s.serial == serial) else {
            return Vec::new();
        };
        let msgs = std::mem::take(&mut slot.outbox);
        for m in &msgs {
            if let Some(text) = describe_sent(m) {
                push_log(&mut st, format!("{text} sent"));
            }
        }
        msgs
    }

    fn quick_launch(&self, _phone_id: Uuid, m: &Msg) {
        // Only queued: the Quick launch thread runs it and the answer goes out through the outbox.
        let serial = my_serial();
        match *m {
            Msg::QlLaunch { slot, revision } => {
                self.queue_quick_job(QuickJob::Launch { serial, slot, revision })
            }
            Msg::QlIconRequest { slot } => self.queue_quick_job(QuickJob::Icon { serial, slot }),
            _ => {}
        }
    }

    fn window_action(&self, _phone_id: Uuid, m: &Msg) {
        // Only queued: the read thread never runs a window call.
        if let Msg::WindowAction { action } = *m {
            self.queue_quick_job(QuickJob::WindowAction(action));
        }
    }

    fn link_mode(&self, _phone_id: Uuid, link: u8) {
        // Called on the reading thread: only queued, answered by the next `poll_outbound`.
        self.deferred_link.lock().unwrap_or_else(|p| p.into_inner()).push((my_serial(), link));
    }

    fn close_request(&self, _phone_id: Uuid) -> Option<u8> {
        let serial = my_serial();
        // Same rule as `poll_outbound`: a busy lock only delays the close by one housekeeping.
        let st = self.try_lock()?;
        st.slots.iter().find(|s| s.serial == serial).and_then(|s| s.close)
    }
}

impl Inner {
    fn end_session(&self, phone_id: Uuid, why: &str, stats: Option<&SessionStats>) {
        let serial = my_serial();
        let mut st = self.lock();
        let pos = st.slots.iter().position(|s| s.serial == serial);
        let slot = pos.map(|i| st.slots.remove(i));

        // Held buttons stay held only if another live session might own them.
        if !connected_phone_present(&st) {
            self.release_buttons();
        }
        let (name, started) = match &slot {
            Some(s) => (s.name.clone(), s.started),
            None => ("phone".to_owned(), false),
        };
        if let Some(stats) = stats {
            push_file(
                &st,
                format!(
                    "{} phone=\"{name}\" id={} peer={} reason=\"{why}\" duration={} last_frame_age={} ms rx={} B ({} frames) tx={} B",
                    if started { "SESSION END" } else { "CONNECTION END (no session)" },
                    phone_id.to_string().chars().take(8).collect::<String>(),
                    my_peer(),
                    fmt_duration(stats.duration),
                    stats.last_frame_age.as_millis(),
                    stats.bytes_rx,
                    stats.frames_rx,
                    stats.bytes_tx,
                ),
            );
        }
        if started {
            st.store.touch(phone_id);
            save_store(&mut st);
            let text = match why {
                _ if slot.as_ref().is_some_and(|s| s.replaced) => {
                    format!("Bluetooth session with {name} closed: replaced by a newer connection of the same phone")
                }
                "closed by PC" => format!("Disconnected from {name} — held buttons released"),
                _ => format!("Bluetooth session with {name} ended: {why} — held buttons released"),
            };
            push_log(&mut st, text);
        } else if why != "rejected by user" {
            push_log(&mut st, format!("Bluetooth connection from {name} did not complete: {why}"));
        }
        if !connected_phone_present(&st) {
            self.events.store(0, Ordering::Relaxed);
            st.ev_rate = 0.0;
            self.last_activity_ms.store(NO_ACTIVITY, Ordering::Relaxed);
            st.timer = None;
        }
    }
}

/// An old phone app (before the APK dropped Wi-Fi Direct) sent LINK_MODE. When it asks for Wi-Fi
/// Direct the PC says it is not available, so the phone stays on Bluetooth at once instead of
/// waiting for an offer that never comes. `st` is the locked state.
fn apply_link_mode(st: &mut State, serial: u64, link: u8) {
    let wifi = link == LINK_WIFI_DIRECT;
    push_log(
        st,
        format!(
            "LINK_MODE({link}) received from the phone ({})",
            if wifi { "Wi-Fi Direct" } else { "Bluetooth" }
        ),
    );
    if wifi {
        queue_to_serial(st, serial, Msg::WifiUnavailable("Wi-Fi Direct is not available: VirtuaMouse uses Bluetooth only".to_owned()));
    }
}

// ---------------------------------------------------------------------------
// Public backend
// ---------------------------------------------------------------------------

pub struct BluetoothBackend {
    inner: Arc<Inner>,
}

fn build_inner(
    store: Store,
    notes: Vec<String>,
    screenshot: bool,
    injector: Option<Injector>,
    file_log: Option<LogSink>,
) -> Arc<Inner> {
    build_inner_with(store, notes, screenshot, injector, file_log)
}

fn build_inner_with(
    store: Store,
    notes: Vec<String>,
    screenshot: bool,
    injector: Option<Injector>,
    file_log: Option<LogSink>,
) -> Arc<Inner> {
    let log_dir = file_log.as_ref().map_or_else(filelog::default_dir, |s| s.dir().to_path_buf());
    let mut st = State {
        store,
        token: PairingToken::new(TOKEN_LIFETIME),
        code: CodeState::Active,
        radio: None,
        radio_known: false,
        qr_uri: String::new(),
        base_status: LinkStatus::BluetoothOff,
        channel: None,
        listener: None,
        accept_error: None,
        last_error: None,
        skip_bind: false,
        slots: Vec::new(),
        pair: None,
        log: Arc::new(Vec::new()),
        wake: None,
        ev_rate: 0.0,
        ev_since: Instant::now(),
        timer: None,
        file_log,
        radio_failures: 0,
        listeners_created: 0,
    };
    push_file(
        &st,
        format!(
            "===== VirtuaMouse {} started (process {}) =====",
            env!("CARGO_PKG_VERSION"),
            std::process::id()
        ),
    );
    push_log(&mut st, "VirtuaMouse started");
    for n in notes {
        push_log(&mut st, n);
    }

    let injector = injector.map(Arc::new);
    let input_q = injector.as_ref().and_then(|i| spawn_input_worker(Arc::clone(i)));
    let inner = Arc::new(Inner {
        screenshot,
        start: Instant::now(),
        shutting_down: AtomicBool::new(false),
        injector,
        input_q,
        deferred_link: Mutex::new(Vec::new()),
        log_dir,
        quick: Mutex::new(QuickStore::in_memory()),
        quick_env: Mutex::new(QuickEnv::system()),
        quick_tx: Mutex::new(None),
        st: Mutex::new(st),
        cv: Condvar::new(),
        events: AtomicU32::new(0),
        last_activity_ms: AtomicU64::new(NO_ACTIVITY),
        serial_gen: AtomicU64::new(0),
    });
    // The Quick launch thread only holds a Weak: it ends when the last Arc<Inner> is gone.
    let (tx, rx) = mpsc::channel();
    let weak = Arc::downgrade(&inner);
    if thread::Builder::new().name("vm-quick".into()).spawn(move || quick_worker(weak, rx)).is_ok() {
        *inner.quick_tx.lock().unwrap_or_else(|p| p.into_inner()) = Some(tx);
    }
    inner
}

fn quick_worker(weak: Weak<Inner>, rx: mpsc::Receiver<QuickJob>) {
    while let Ok(job) = rx.recv() {
        let Some(inner) = weak.upgrade() else { return };
        // A panic must not end the thread: the buttons would silently stop for good.
        let _ = catch_unwind(AssertUnwindSafe(|| inner.quick_job(job)));
    }
}

impl BluetoothBackend {
    /// `screenshot` = real data, but no listener / SDP record and no input injection.
    pub fn new(screenshot: bool) -> Self {
        let mut notes = Vec::new();
        let store = open_store(&mut notes);
        // The persistent log is for the real app: a screenshot run next to it must not touch it.
        let file_log = if screenshot { None } else { LogSink::start(filelog::default_dir()) };
        let inner = build_inner(
            store,
            notes,
            screenshot,
            (!screenshot).then(Injector::new),
            file_log,
        );

        inner.load_quick(quick::default_path());

        // Radio info is cheap: have it ready before the first frame.
        {
            let radio = radio_probe();
            let mut st = inner.lock();
            inner.apply_radio(&mut st, radio);
        }

        let monitor = Arc::clone(&inner);
        let _ = thread::Builder::new().name("vm-monitor".into()).spawn(move || {
            while !monitor.shutting_down.load(Ordering::SeqCst) {
                if catch_unwind(AssertUnwindSafe(|| monitor.tick())).is_err() {
                    push_log(&mut monitor.lock(), "The Bluetooth monitor hit an internal error and carries on");
                }
                let until = Instant::now() + MONITOR_PERIOD;
                while Instant::now() < until && !monitor.shutting_down.load(Ordering::SeqCst) {
                    thread::sleep(Duration::from_millis(100));
                }
            }
        });

        Self { inner }
    }
}

impl Backend for BluetoothBackend {
    fn snapshot(&self) -> UiState {
        self.inner.snapshot()
    }

    fn send(&self, cmd: Command) {
        self.inner.command(cmd);
    }

    fn shutdown(&self) {
        self.inner.shutdown();
    }

    fn watch(&self, wake: Arc<dyn Fn() + Send + Sync>) {
        self.inner.lock().wake = Some(wake);
    }
}

impl Drop for BluetoothBackend {
    fn drop(&mut self) {
        self.inner.shutdown();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::VecDeque;
    use std::sync::atomic::AtomicUsize;
    use std::thread::JoinHandle;

    use vm_core::connection::{serve_with, ServeConfig};
    use vm_core::protocol::{
        random_bytes, random_secret_key, reject_payload, write_frame, FrameReader, Mode,
        MouseButton, Session, LINK_BLUETOOTH, T_PENDING, T_REJECT,
    };
    use vm_core::testphone::{PhoneHandshake, PhoneIdentity};

    // --- in-memory duplex pipe ------------------------------------------------

    #[derive(Default)]
    struct Half {
        data: VecDeque<u8>,
        closed: bool,
    }

    struct Pipe {
        rx: Arc<Mutex<Half>>,
        tx: Arc<Mutex<Half>>,
    }

    fn pipe_pair() -> (Pipe, Pipe) {
        let a = Arc::new(Mutex::new(Half::default()));
        let b = Arc::new(Mutex::new(Half::default()));
        (Pipe { rx: a.clone(), tx: b.clone() }, Pipe { rx: b, tx: a })
    }

    impl Drop for Pipe {
        fn drop(&mut self) {
            self.tx.lock().unwrap().closed = true;
        }
    }

    impl Read for Pipe {
        fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
            let mut h = self.rx.lock().unwrap();
            if h.data.is_empty() {
                if h.closed {
                    return Ok(0);
                }
                drop(h);
                thread::sleep(Duration::from_millis(2));
                return Err(io::Error::new(io::ErrorKind::WouldBlock, "no data"));
            }
            let n = buf.len().min(h.data.len());
            for slot in buf.iter_mut().take(n) {
                *slot = h.data.pop_front().unwrap();
            }
            Ok(n)
        }
    }

    impl Write for Pipe {
        fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
            let mut h = self.tx.lock().unwrap();
            if h.closed {
                return Err(io::Error::new(io::ErrorKind::BrokenPipe, "closed"));
            }
            h.data.extend(buf.iter().copied());
            Ok(buf.len())
        }
        fn flush(&mut self) -> io::Result<()> {
            Ok(())
        }
    }

    impl Transport for Pipe {
        fn wait_readable(&self, timeout: Duration) -> io::Result<bool> {
            let end = Instant::now() + timeout;
            loop {
                {
                    let h = self.rx.lock().unwrap();
                    if !h.data.is_empty() || h.closed {
                        return Ok(true);
                    }
                }
                if Instant::now() >= end {
                    return Ok(false);
                }
                thread::sleep(Duration::from_millis(1));
            }
        }
    }

    // --- fixtures ---------------------------------------------------------------

    struct Plain;
    impl SecretProtector for Plain {
        fn protect(&self, d: &[u8]) -> io::Result<Vec<u8>> {
            Ok(d.to_vec())
        }
        fn unprotect(&self, d: &[u8]) -> io::Result<Vec<u8>> {
            Ok(d.to_vec())
        }
    }

    fn test_path() -> PathBuf {
        static N: AtomicUsize = AtomicUsize::new(0);
        let path = std::env::temp_dir().join(format!(
            "vm-service-test-{}-{}.json",
            std::process::id(),
            N.fetch_add(1, Ordering::SeqCst)
        ));
        let _ = std::fs::remove_file(&path);
        path
    }

    fn make_inner() -> Arc<Inner> {
        make_inner_with(test_path(), false)
    }

    fn make_inner_with(path: PathBuf, screenshot: bool) -> Arc<Inner> {
        let store = Store::load_or_create(path, "TestPC", Box::new(Plain)).unwrap();
        let inner = build_inner_with(
            store,
            Vec::new(),
            screenshot,
            Some(Injector::new_dry_run()),
            None,
        );
        inner.lock().base_status = LinkStatus::Waiting;
        inner
    }

    /// Like `make_inner`, but the injector records every event it executes.
    fn make_inner_recording() -> Arc<Inner> {
        let store = Store::load_or_create(test_path(), "TestPC", Box::new(Plain)).unwrap();
        let inner = build_inner_with(
            store,
            Vec::new(),
            false,
            Some(Injector::new_recording()),
            None,
        );
        inner.lock().base_status = LinkStatus::Waiting;
        inner
    }

    fn phone(name: &str) -> PhoneIdentity {
        PhoneIdentity::new(Uuid::from_bytes(random_bytes()), name, random_secret_key())
    }

    fn wait_for<T>(mut f: impl FnMut() -> Option<T>) -> T {
        let end = Instant::now() + Duration::from_secs(5);
        loop {
            if let Some(v) = f() {
                return v;
            }
            assert!(Instant::now() < end, "timed out waiting for a condition");
            thread::sleep(Duration::from_millis(10));
        }
    }

    fn recv(pipe: &mut Pipe, rd: &mut FrameReader) -> Vec<u8> {
        let end = Instant::now() + Duration::from_secs(5);
        loop {
            match rd.poll(pipe).expect("pipe error") {
                Some(p) => return p,
                None => assert!(Instant::now() < end, "timed out waiting for a frame"),
            }
        }
    }

    fn cfg() -> ServeConfig {
        ServeConfig {
            poll_interval: Duration::from_millis(20),
            idle_timeout: Duration::from_secs(10),
            handshake_timeout: Duration::from_secs(10),
            user_timeout: Duration::from_secs(10),
        }
    }

    struct Conn {
        pipe: Pipe,
        rd: FrameReader,
        thread: JoinHandle<()>,
    }

    fn connect(inner: &Arc<Inner>) -> Conn {
        let (pc_end, phone_end) = pipe_pair();
        let i = Arc::clone(inner);
        let thread = thread::spawn(move || serve_with(pc_end, &*i, cfg()));
        Conn { pipe: phone_end, rd: FrameReader::new(), thread }
    }

    /// HELLO then (CHALLENGE -> AUTH). `Err(frame)` if the PC answered with something else.
    fn hello_auth(
        inner: &Arc<Inner>,
        c: &mut Conn,
        id: &PhoneIdentity,
        mode: Mode,
        token: Option<[u8; 16]>,
    ) -> Result<PhoneHandshake, Vec<u8>> {
        let (pc_id, pc_pub) = {
            let st = inner.lock();
            (st.store.pc_id, st.store.public_sec1())
        };
        let (mut hs, hello) = PhoneHandshake::start(id, mode, pc_id, &pc_pub, token).unwrap();
        write_frame(&mut c.pipe, &hello).unwrap();
        let challenge = recv(&mut c.pipe, &mut c.rd);
        if challenge[0] == T_REJECT {
            return Err(challenge);
        }
        let auth = hs.on_challenge(&challenge).unwrap();
        write_frame(&mut c.pipe, &auth).unwrap();
        Ok(hs)
    }

    fn pair(inner: &Arc<Inner>, id: &PhoneIdentity) -> (Conn, Session) {
        let (mut c, mut s) = pair_raw(inner, id);
        take_config(&mut c, &mut s);
        (c, s)
    }

    fn reconnect(inner: &Arc<Inner>, id: &PhoneIdentity) -> Result<(Conn, Session), Vec<u8>> {
        reconnect_raw(inner, id).map(|(mut c, mut s)| {
            take_config(&mut c, &mut s);
            (c, s)
        })
    }

    /// Full pairing; returns the connection and the phone side session (QL_CONFIG still unread).
    fn pair_raw(inner: &Arc<Inner>, id: &PhoneIdentity) -> (Conn, Session) {
        let token = inner.lock().token.token;
        let mut c = connect(inner);
        let hs = hello_auth(inner, &mut c, id, Mode::Pair, Some(token)).expect("challenge");
        assert_eq!(recv(&mut c.pipe, &mut c.rd)[0], T_PENDING);
        let req = wait_for(|| inner.snapshot().pair_request);
        assert_eq!(req.phone_name, id.name);
        assert_eq!(req.code.replace(' ', ""), hs.sas().unwrap());
        assert_eq!(req.code.len(), 7, "code is shown as 482 913");
        assert_eq!(inner.snapshot().status, LinkStatus::PairingRequest);
        inner.command(Command::AnswerPairing(true));
        let accept = recv(&mut c.pipe, &mut c.rd);
        assert_eq!(hs.verify_accept(&accept).unwrap(), "TestPC");
        let session = hs.into_session().unwrap();
        wait_for(|| matches!(inner.snapshot().status, LinkStatus::Connected { .. }).then_some(()));
        (c, session)
    }

    fn reconnect_raw(inner: &Arc<Inner>, id: &PhoneIdentity) -> Result<(Conn, Session), Vec<u8>> {
        let mut c = connect(inner);
        let hs = hello_auth(inner, &mut c, id, Mode::Reconnect, None);
        match hs {
            Err(frame) => {
                c.thread.join().unwrap();
                Err(frame)
            }
            Ok(hs) => {
                let accept = recv(&mut c.pipe, &mut c.rd);
                hs.verify_accept(&accept).unwrap();
                Ok((c, hs.into_session().unwrap()))
            }
        }
    }

    fn expect_bye(c: &mut Conn, s: &mut Session, reason: u8) {
        assert_eq!(next_msg(c, s), Msg::Bye(reason));
        // The PC thread must have returned (slot freed).
    }

    /// The PC closed this connection without sending anything more (no BYE).
    fn expect_closed(c: &mut Conn) {
        let end = Instant::now() + Duration::from_secs(5);
        loop {
            match c.rd.poll(&mut c.pipe) {
                Err(e) => {
                    assert_eq!(e.kind(), io::ErrorKind::UnexpectedEof);
                    return;
                }
                Ok(Some(f)) => panic!("unexpected frame {f:?} (a BYE?)"),
                Ok(None) => assert!(Instant::now() < end, "connection was not closed"),
            }
        }
    }

    fn log_has(inner: &Arc<Inner>, needle: &str) -> bool {
        inner.snapshot().log.iter().any(|(_, t)| t.contains(needle))
    }

    // --- scenarios --------------------------------------------------------------

    #[test]
    fn pairing_input_and_bye() {
        let inner = make_inner();
        let alice = phone("Alice's phone");
        let (mut c, mut s) = pair(&inner, &alice);

        // Code used up (and NOT replaced: only "New code" makes another), phone stored and active.
        assert!(inner.pairing_token().is_none());
        let snap = inner.snapshot();
        assert_eq!(snap.qr_status, QrStatus::Used);
        assert!(snap.qr_uri.is_empty());
        assert_eq!(snap.qr_seconds_left, 0);
        assert_eq!(snap.phones.len(), 1);
        assert!(snap.phones[0].active);
        assert_eq!(snap.phones[0].short_id.len(), 8);
        assert_eq!(snap.connected_phone.as_deref(), Some("Alice's phone"));

        // Ping/pong and input.
        write_frame(&mut c.pipe, &s.seal(&Msg::Ping(42))).unwrap();
        let pong = recv(&mut c.pipe, &mut c.rd);
        assert_eq!(s.open(&pong).unwrap(), Msg::Pong(42));
        write_frame(&mut c.pipe, &s.seal(&Msg::Move { dx: 5, dy: -3 })).unwrap();
        write_frame(
            &mut c.pipe,
            &s.seal(&Msg::Button { button: MouseButton::Left, down: true }),
        )
        .unwrap();
        let inj = inner.injector.as_ref().unwrap();
        wait_for(|| (inj.held_buttons() == [true, false, false]).then_some(()));
        assert!(inner.events.load(Ordering::Relaxed) >= 2);

        // Phone says goodbye: buttons released, status back to waiting.
        write_frame(&mut c.pipe, &s.seal(&Msg::Bye(0))).unwrap();
        c.thread.join().unwrap();
        assert_eq!(inj.held_buttons(), [false; 3]);
        let snap = inner.snapshot();
        assert_eq!(snap.status, LinkStatus::Waiting);
        assert!(!snap.phones[0].active);
        assert!(log_has(&inner, "held buttons released"));
        assert!(snap.log.len() <= MAX_LOG);
    }

    /// TEXT and KEY go through the same ordered injector queue as the mouse.
    #[test]
    fn text_and_key_follow_button_order() {
        use vm_platform::InjectedEvent as Ev;
        let inner = make_inner_recording();
        let alice = phone("Alice's phone");
        let (mut c, mut s) = pair(&inner, &alice);
        let inj = inner.injector.as_ref().unwrap();

        write_frame(&mut c.pipe, &s.seal(&Msg::Button { button: MouseButton::Left, down: true })).unwrap();
        write_frame(&mut c.pipe, &s.seal(&Msg::Text("Ciao".into()))).unwrap();
        write_frame(&mut c.pipe, &s.seal(&Msg::Button { button: MouseButton::Left, down: false })).unwrap();
        write_frame(&mut c.pipe, &s.seal(&Msg::Key { mods: 0, vk: 0x41 })).unwrap();
        wait_for(|| (inj.recorded().len() >= 4).then_some(()));
        let events: Vec<_> = inj.recorded().into_iter().map(|(_, e)| e).collect();
        assert_eq!(
            &events[events.len() - 4..],
            &[
                Ev::Button { button: MouseButton::Left.as_u8(), down: true },
                Ev::Text,
                Ev::Button { button: MouseButton::Left.as_u8(), down: false },
                Ev::Key { mods: 0, vk: 0x41 },
            ]
        );
    }

    /// Phone side: send input number `i` and remember what the PC must inject and when it was sent.
    fn send_input(
        c: &mut Conn,
        s: &mut Session,
        sent: &mut Vec<(Instant, vm_platform::InjectedEvent)>,
        i: usize,
    ) {
        use vm_platform::InjectedEvent as Ev;
        let (msg, ev) = if i % 10 == 9 {
            let down = (i / 10) % 2 == 0;
            (
                Msg::Button { button: MouseButton::Left, down },
                Ev::Button { button: MouseButton::Left.as_u8(), down },
            )
        } else {
            let dx = (i % 90) as i16 + 1;
            let dy = -((i % 40) as i16) - 1;
            (Msg::Move { dx, dy }, Ev::Move { dx: i32::from(dx), dy: i32::from(dy) })
        };
        sent.push((Instant::now(), ev));
        write_frame(&mut c.pipe, &s.seal(&msg)).unwrap();
    }

    /// Bug: with the window hidden to the tray the mouse stopped. The session and input path
    /// must not need the UI at all: nobody calls `snapshot()`/`command()` for seconds, and even a
    /// UI/tray thread stuck while holding the state lock must not delay a single event.
    #[test]
    fn input_flows_while_the_ui_never_polls() {
        use vm_platform::InjectedEvent as Ev;
        let inner = make_inner_recording();
        let alice = phone("Alice's phone");
        let (mut c, mut s) = pair(&inner, &alice);
        let inj = inner.injector.as_ref().unwrap();

        const PER_PHASE: usize = 400; // paced at 5 ms: about 2 s of traffic per phase
        let pace = Duration::from_millis(5);
        let mut sent = Vec::new();

        // Phase 1: the UI is simply not running (no snapshot() at all).
        for i in 0..PER_PHASE {
            send_input(&mut c, &mut s, &mut sent, i);
            thread::sleep(pace);
        }

        // Phase 2: a UI/tray thread is stuck holding the shared state for the whole phase.
        let (locked_tx, locked_rx) = std::sync::mpsc::channel();
        let stuck = {
            let i = Arc::clone(&inner);
            thread::spawn(move || {
                let _guard = i.lock();
                locked_tx.send(()).unwrap();
                thread::sleep(Duration::from_millis(2500));
            })
        };
        locked_rx.recv().unwrap();
        for i in PER_PHASE..2 * PER_PHASE {
            send_input(&mut c, &mut s, &mut sent, i);
            thread::sleep(pace);
        }

        // Every input arrives, in order, and nothing is left to the UI to deliver later.
        let total = sent.len();
        wait_for(|| (inj.recorded().len() >= total).then_some(()));
        let got = inj.recorded();
        assert_eq!(got.len(), total, "no input lost or duplicated");
        assert_eq!(
            got.iter().map(|(_, e)| *e).collect::<Vec<Ev>>(),
            sent.iter().map(|(_, e)| *e).collect::<Vec<Ev>>(),
            "same events in the same order"
        );

        // Delay = injected - sent. It must stay small and must not grow over time.
        let delays: Vec<Duration> = got
            .iter()
            .zip(&sent)
            .map(|((at, _), (sent_at, _))| at.saturating_duration_since(*sent_at))
            .collect();
        let max = delays.iter().max().copied().unwrap();
        assert!(max < Duration::from_millis(500), "slowest input took {max:?}");
        let mean = |part: &[Duration]| part.iter().sum::<Duration>() / part.len() as u32;
        let quarter = total / 4;
        let (first, last) = (mean(&delays[..quarter]), mean(&delays[total - quarter..]));
        assert!(
            last <= first + Duration::from_millis(100),
            "delay grows: first quarter {first:?}, last quarter {last:?}"
        );
        // The activity counter (atomics only) saw everything too.
        assert!(inner.events.load(Ordering::Relaxed) as usize >= total);

        stuck.join().unwrap();
        write_frame(&mut c.pipe, &s.seal(&Msg::Bye(0))).unwrap();
        c.thread.join().unwrap();
        assert_eq!(inner.snapshot().status, LinkStatus::Waiting);
        assert!(inner.lock().timer.is_none(), "1 ms timer released with the last phone");
    }

    #[test]
    fn rejected_pairing_stores_nothing() {
        let inner = make_inner();
        let bob = phone("Bob");
        let token = inner.lock().token.token;
        let mut c = connect(&inner);
        hello_auth(&inner, &mut c, &bob, Mode::Pair, Some(token)).expect("challenge");
        assert_eq!(recv(&mut c.pipe, &mut c.rd)[0], T_PENDING);
        wait_for(|| inner.snapshot().pair_request);
        inner.command(Command::AnswerPairing(false));
        let r = recv(&mut c.pipe, &mut c.rd);
        assert_eq!(r, reject_payload(RejectReason::UserRejected));
        c.thread.join().unwrap();
        let snap = inner.snapshot();
        assert!(snap.phones.is_empty());
        assert!(snap.pair_request.is_none());
        assert_eq!(snap.status, LinkStatus::Waiting);
        assert_eq!(inner.lock().token.token, token, "token survives a rejected pairing");
    }

    #[test]
    fn busy_replace_disconnect_revoke_shutdown() {
        let inner = make_inner();
        let alice = phone("Alice");
        let (mut c1, _s1) = pair(&inner, &alice);

        // Alice's pairing used the code up: a second phone gets "pairing closed" ...
        let carol = phone("Carol");
        let used = inner.lock().token.token;
        let mut cu = connect(&inner);
        let r = hello_auth(&inner, &mut cu, &carol, Mode::Pair, Some(used)).err().unwrap();
        assert_eq!(r, reject_payload(RejectReason::PairingClosed));
        cu.thread.join().unwrap();

        // ... and after "New code", while Alice is connected: Busy.
        inner.command(Command::NewCode);
        let token = inner.lock().token.token;
        let mut cc = connect(&inner);
        let r = hello_auth(&inner, &mut cc, &carol, Mode::Pair, Some(token)).err().unwrap();
        assert_eq!(r, reject_payload(RejectReason::Busy));
        cc.thread.join().unwrap();

        // Same phone again: the old connection is closed (without a BYE, which would stop the
        // phone's auto-reconnect) and the new one is allowed.
        let (mut c2, mut s2) = reconnect(&inner, &alice).expect("reconnect allowed");
        expect_closed(&mut c1);
        c1.thread.join().unwrap();
        wait_for(|| (inner.lock().slots.len() == 1).then_some(()));
        let snap = inner.snapshot();
        assert!(matches!(snap.status, LinkStatus::Connected { .. }));
        assert!(snap.phones[0].active);

        // Disconnect button.
        inner.command(Command::Disconnect);
        expect_bye(&mut c2, &mut s2, 0);
        c2.thread.join().unwrap();
        assert_eq!(inner.snapshot().status, LinkStatus::Waiting);

        // Automatic reconnect works again, then Revoke kicks the phone out.
        let (mut c3, mut s3) = reconnect(&inner, &alice).expect("reconnect");
        let id = inner.snapshot().phones[0].id.clone();
        inner.command(Command::Revoke(id));
        expect_bye(&mut c3, &mut s3, 1);
        c3.thread.join().unwrap();
        assert!(inner.snapshot().phones.is_empty());
        let r = reconnect(&inner, &alice).err().unwrap();
        assert_eq!(r, reject_payload(RejectReason::UnknownDevice));

        // App exit sends BYE 3. Pair again first.
        let (mut c4, mut s4) = pair(&inner, &alice);
        inner.shutdown();
        expect_bye(&mut c4, &mut s4, 3);
        c4.thread.join().unwrap();
    }

    #[test]
    fn expired_code_is_not_replaced_until_new_code() {
        let inner = make_inner();
        {
            let mut st = inner.lock();
            st.token = PairingToken::new(Duration::from_millis(1));
        }
        thread::sleep(Duration::from_millis(20));
        assert!(inner.pairing_token().is_none());
        let old = inner.lock().token.token;
        let snap = inner.snapshot();
        assert_eq!(snap.qr_status, QrStatus::Expired);
        assert!(snap.qr_uri.is_empty());
        assert_eq!(inner.lock().token.token, old, "no automatic new code");
        assert!(inner.pairing_token().is_none());
        assert_eq!(snap.qr_lifetime, 300);
        assert!(log_has(&inner, "press New code"));

        // A rename does not bring an expired code back, "New code" does.
        inner.command(Command::SetPcName("Studio PC".into()));
        assert_eq!(inner.snapshot().qr_status, QrStatus::Expired);
        inner.command(Command::NewCode);
        let snap = inner.snapshot();
        assert_eq!(snap.qr_status, QrStatus::Active);
        assert!(inner.pairing_token().is_some());
    }

    #[test]
    fn rename_and_new_code() {
        let inner = make_inner();
        let old = inner.lock().token.token;
        inner.command(Command::NewCode);
        assert_ne!(inner.lock().token.token, old);
        inner.command(Command::SetPcName("  Studio PC ".into()));
        assert_eq!(inner.snapshot().pc_name, "Studio PC");
        inner.command(Command::SetPcName("   ".into()));
        assert_eq!(inner.snapshot().pc_name, "Studio PC");
    }

    /// Needs a real Bluetooth radio: `cargo test real_listener -- --ignored`.
    #[test]
    #[ignore]
    fn real_listener_binds_and_closes() {
        let inner = make_inner();
        inner.tick();
        let snap = inner.snapshot();
        println!("status={:?} channel={:?} adapter={}", snap.status, snap.channel, snap.adapter_name);
        if snap.status == LinkStatus::BluetoothOff {
            return; // no radio on this machine
        }
        assert!(snap.channel.is_some(), "listener should be running: {:?}", snap.status);
        assert!(!snap.qr_uri.is_empty());
        assert!(snap.qr_uri.starts_with("vmouse://pair?"));
        inner.shutdown();
        assert!(inner.snapshot().channel.is_none());
    }

    // --- old phone apps: Wi-Fi attach and LINK_MODE -----------------------------------

    /// Next message of the session, QL_CONFIG included.
    fn next_msg_raw(c: &mut Conn, s: &mut Session) -> Msg {
        let f = recv(&mut c.pipe, &mut c.rd);
        s.open(&f).unwrap()
    }

    fn next_msg(c: &mut Conn, s: &mut Session) -> Msg {
        next_msg_raw(c, s)
    }

    /// Every session starts with QL_CONFIG; the helpers read it so the older tests see the
    /// messages they always saw. The Quick launch tests use the `_raw` helpers.
    fn take_config(c: &mut Conn, s: &mut Session) -> Msg {
        let m = next_msg_raw(c, s);
        assert!(matches!(m, Msg::QlConfig { .. }), "first message of a session: {m:?}");
        m
    }

    fn ping_pong(c: &mut Conn, s: &mut Session, n: u64) {
        write_frame(&mut c.pipe, &s.seal(&Msg::Ping(n))).unwrap();
        assert_eq!(next_msg(c, s), Msg::Pong(n));
    }

    fn refused() -> Vec<u8> {
        reject_payload(RejectReason::WifiRefused)
    }

    /// An old phone app tries the Wi-Fi attach (mode 2): refused with REJECT 8 whoever it is, and
    /// the Bluetooth session of a paired phone is not disturbed.
    #[test]
    fn wifi_attach_is_refused_with_reject_8() {
        let inner = make_inner();
        let alice = phone("Alice");
        let (mut bt, mut s_bt) = pair(&inner, &alice);

        let mut c = connect(&inner);
        let frame = hello_auth(&inner, &mut c, &alice, Mode::WifiAttach, Some([7; 16])).err().unwrap();
        assert_eq!(frame, refused());
        c.thread.join().unwrap();
        assert!(log_has(&inner, "Bluetooth connection refused: Wi-Fi attach is not supported"));
        assert_eq!(inner.lock().slots.len(), 1, "only the Bluetooth slot is left");
        ping_pong(&mut bt, &mut s_bt, 3);

        // A phone nobody authorized gets the same answer.
        let carol = phone("Carol");
        let mut c = connect(&inner);
        let frame = hello_auth(&inner, &mut c, &carol, Mode::WifiAttach, Some([7; 16])).err().unwrap();
        assert_eq!(frame, refused());
        c.thread.join().unwrap();
        assert_eq!(inner.lock().slots.len(), 1);

        write_frame(&mut bt.pipe, &s_bt.seal(&Msg::Bye(0))).unwrap();
        bt.thread.join().unwrap();
    }

    /// An old phone app set to Wi-Fi Direct sends LINK_MODE(1): the PC answers WIFI_UNAVAILABLE at
    /// once so the phone stays on Bluetooth. LINK_MODE(0) needs no answer.
    #[test]
    fn link_mode_wifi_is_answered_with_wifi_unavailable() {
        let inner = make_inner();
        let alice = phone("Alice");
        let (mut bt, mut s_bt) = pair(&inner, &alice);

        write_frame(&mut bt.pipe, &s_bt.seal(&Msg::LinkMode(LINK_WIFI_DIRECT))).unwrap();
        let Msg::WifiUnavailable(why) = next_msg(&mut bt, &mut s_bt) else {
            panic!("WIFI_UNAVAILABLE expected");
        };
        assert!(why.contains("Bluetooth only"), "{why}");
        assert!(log_has(&inner, "LINK_MODE(1) received from the phone (Wi-Fi Direct)"));
        assert!(log_has(&inner, "WIFI_UNAVAILABLE ("));

        // Bluetooth asked for: nothing comes back (the PONG is the next message).
        write_frame(&mut bt.pipe, &s_bt.seal(&Msg::LinkMode(LINK_BLUETOOTH))).unwrap();
        ping_pong(&mut bt, &mut s_bt, 8);
        wait_for(|| log_has(&inner, "LINK_MODE(0) received from the phone (Bluetooth)").then_some(()));
        assert!(matches!(inner.snapshot().status, LinkStatus::Connected { .. }));

        write_frame(&mut bt.pipe, &s_bt.seal(&Msg::Bye(0))).unwrap();
        bt.thread.join().unwrap();
    }

    #[test]
    fn tray_setting_is_persisted() {
        let path = test_path();
        let inner = make_inner_with(path.clone(), false);
        assert!(inner.snapshot().tray_on_connect, "tray default is on");
        inner.command(Command::SetTrayOnConnect(false));
        assert!(!inner.snapshot().tray_on_connect);
        let saved = Store::load_or_create(path.clone(), "x", Box::new(Plain)).unwrap();
        assert!(!saved.tray_on_connect, "tray setting is persisted");
        // A restart keeps it.
        let again = make_inner_with(path, false);
        assert!(!again.snapshot().tray_on_connect);
    }

    #[test]
    fn screenshot_mode_creates_no_listener() {
        let inner = make_inner_with(test_path(), true);
        inner.tick();
        assert!(inner.lock().listener.is_none(), "no RFCOMM listener");
    }

    #[test]
    fn session_end_reasons_reach_the_activity_log() {
        let inner = make_inner();
        let alice = phone("Alice");
        let (mut c, mut s) = pair(&inner, &alice);

        // Decryption failure.
        let mut frame = s.seal(&Msg::Move { dx: 1, dy: 1 });
        let last = frame.len() - 1;
        frame[last] ^= 1;
        write_frame(&mut c.pipe, &frame).unwrap();
        c.thread.join().unwrap();
        assert!(log_has(&inner, "Bluetooth session with Alice ended: decryption failed"));

        // Counter mismatch.
        let (mut c, mut s) = reconnect(&inner, &alice).expect("reconnect");
        let _skipped = s.seal(&Msg::Move { dx: 1, dy: 0 });
        write_frame(&mut c.pipe, &s.seal(&Msg::Move { dx: 2, dy: 0 })).unwrap();
        c.thread.join().unwrap();
        assert!(log_has(&inner, "counter mismatch (got 1, expected 0)"));

        // BYE n from the phone.
        let (mut c, mut s) = reconnect(&inner, &alice).expect("reconnect");
        write_frame(&mut c.pipe, &s.seal(&Msg::Bye(2))).unwrap();
        c.thread.join().unwrap();
        assert!(log_has(&inner, "BYE 2 from phone (removed on phone)"));

        // Socket closed.
        let (c, _s) = reconnect(&inner, &alice).expect("reconnect");
        let Conn { pipe, thread, .. } = c;
        drop(pipe);
        thread.join().unwrap();
        assert!(log_has(&inner, "peer closed the connection"));

        // A connection that never gets a session: the refusal is logged too.
        let bob = phone("Bob");
        let r = reconnect(&inner, &bob).err().unwrap();
        assert_eq!(r, reject_payload(RejectReason::UnknownDevice));
        assert!(log_has(&inner, "Bluetooth connection refused: unknown or revoked phone, REJECT 2 sent"));
    }

    // --- PC-side stability (TASK 17) -------------------------------------------------

    /// A RECONNECT that arrives while the old session is half dead (silent, still waiting for
    /// its idle timeout) is accepted at once and the old one is closed without waiting.
    #[test]
    fn reconnect_replaces_a_half_dead_session_at_once() {
        let inner = make_inner(); // idle timeout of these test connections: 10 s
        let alice = phone("Alice");
        let (mut old, mut s_old) = pair(&inner, &alice);
        // The old link now says nothing at all (half dead), but is not closed.
        let start = Instant::now();
        let (mut fresh, mut s_new) = reconnect(&inner, &alice).expect("accepted at once");
        assert!(start.elapsed() < Duration::from_secs(2), "took {:?}", start.elapsed());

        expect_closed(&mut old);
        old.thread.join().unwrap();
        assert!(start.elapsed() < Duration::from_secs(4), "old session did not wait for its timeout");
        assert!(log_has(&inner, "replaced by a newer connection of the same phone"));
        assert!(log_has(&inner, "connected again"));

        // Exactly one session, the new one, and it works.
        wait_for(|| (inner.lock().slots.len() == 1).then_some(()));
        assert!(matches!(inner.snapshot().status, LinkStatus::Connected { .. }));
        ping_pong(&mut fresh, &mut s_new, 11);
        // The stale connection cannot talk any more.
        let _ = s_old.seal(&Msg::Ping(1));
        write_frame(&mut fresh.pipe, &s_new.seal(&Msg::Bye(0))).unwrap();
        fresh.thread.join().unwrap();
    }

    /// A HELLO that only names a paired phone (its id and public key are not secret) but cannot
    /// prove it must leave that phone's live session alone.
    #[test]
    fn unauthenticated_hello_does_not_close_the_active_session() {
        let inner = make_inner();
        let alice = phone("Alice");
        let (mut live, mut s_live) = pair(&inner, &alice);

        let mut forged = connect(&inner);
        let (pc_id, pc_pub) = {
            let st = inner.lock();
            (st.store.pc_id, st.store.public_sec1())
        };
        let (mut hs, hello) =
            PhoneHandshake::start(&alice, Mode::Reconnect, pc_id, &pc_pub, None).unwrap();
        write_frame(&mut forged.pipe, &hello).unwrap();
        let challenge = recv(&mut forged.pipe, &mut forged.rd);
        assert_ne!(challenge[0], T_REJECT, "the PC answers a forged HELLO with a CHALLENGE");
        // The forged connection already holds a slot; the real session must still be running.
        thread::sleep(Duration::from_millis(100));
        ping_pong(&mut live, &mut s_live, 21);

        let mut auth = hs.on_challenge(&challenge).unwrap();
        let last = auth.len() - 1;
        auth[last] ^= 1;
        write_frame(&mut forged.pipe, &auth).unwrap();
        assert_eq!(recv(&mut forged.pipe, &mut forged.rd), reject_payload(RejectReason::AuthFailed));
        forged.thread.join().unwrap();

        ping_pong(&mut live, &mut s_live, 22);
        assert!(!log_has(&inner, "connected again"));
        assert!(!log_has(&inner, "replaced by a newer connection"));
        assert!(matches!(inner.snapshot().status, LinkStatus::Connected { .. }));
        assert_eq!(inner.lock().slots.len(), 1);
        write_frame(&mut live.pipe, &s_live.seal(&Msg::Bye(0))).unwrap();
        live.thread.join().unwrap();
    }

    fn radio(address: &str) -> RadioInfo {
        RadioInfo { address: address.to_owned(), name: "Test radio".to_owned() }
    }

    /// One failed radio query must not touch anything; "Bluetooth off" needs three in a row and
    /// even then a running session is left alone.
    #[test]
    fn bluetooth_off_needs_three_failed_radio_checks_in_a_row() {
        let inner = make_inner();
        {
            let mut st = inner.lock();
            inner.apply_radio(&mut st, Ok(radio("AA:BB:CC:DD:EE:FF")));
            assert!(!st.qr_uri.is_empty());
        }
        assert_eq!(inner.snapshot().status, LinkStatus::Waiting);
        let alice = phone("Alice");
        let (mut c, mut s) = pair(&inner, &alice);

        // Two failures: nothing changes.
        for n in 1..=2 {
            let mut st = inner.lock();
            inner.apply_radio(&mut st, Err("radio busy".into()));
            assert_eq!(st.radio_failures, n);
            assert!(st.radio.is_some(), "still known after {n} failure(s)");
            assert!(!st.qr_uri.is_empty());
            assert_ne!(st.base_status, LinkStatus::BluetoothOff);
        }
        // A good check in between resets the count.
        {
            let mut st = inner.lock();
            inner.apply_radio(&mut st, Ok(radio("AA:BB:CC:DD:EE:FF")));
            assert_eq!(st.radio_failures, 0);
            inner.apply_radio(&mut st, Err("radio busy".into()));
            inner.apply_radio(&mut st, Err("radio busy".into()));
            assert!(st.radio.is_some(), "the count started again from zero");
        }
        // Third failure in a row: declared off, but the running session survives.
        {
            let mut st = inner.lock();
            inner.apply_radio(&mut st, Err("radio busy".into()));
            assert!(st.radio.is_none());
            assert!(st.qr_uri.is_empty());
            assert_eq!(st.base_status, LinkStatus::BluetoothOff);
        }
        assert!(matches!(inner.snapshot().status, LinkStatus::Connected { .. }));
        assert!(log_has(&inner, "Bluetooth is off or missing"));
        ping_pong(&mut c, &mut s, 21);

        // The radio comes back: known again, QR again.
        {
            let mut st = inner.lock();
            inner.apply_radio(&mut st, Ok(radio("AA:BB:CC:DD:EE:FF")));
            assert!(st.radio.is_some());
            assert!(!st.qr_uri.is_empty());
        }
        write_frame(&mut c.pipe, &s.seal(&Msg::Bye(0))).unwrap();
        c.thread.join().unwrap();
    }

    #[test]
    fn session_and_radio_diagnostics_reach_the_persistent_log() {
        let dir = std::env::temp_dir().join(format!("vm-service-log-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let sink = LogSink::start(dir.clone()).unwrap();
        let store = Store::load_or_create(test_path(), "TestPC", Box::new(Plain)).unwrap();
        let inner = build_inner_with(
            store,
            Vec::new(),
            false,
            Some(Injector::new_dry_run()),
            Some(sink.clone()),
        );
        assert_eq!(inner.snapshot().log_dir, dir.display().to_string());
        {
            let mut st = inner.lock();
            inner.apply_radio(&mut st, Ok(radio("AA:BB:CC:DD:EE:FF")));
            inner.apply_radio(&mut st, Err("BluetoothFindFirstRadio failed: test".into()));
            inner.apply_radio(&mut st, Ok(radio("AA:BB:CC:DD:EE:FF")));
        }
        let alice = phone("Alice");
        let (mut c, mut s) = pair(&inner, &alice);
        write_frame(&mut c.pipe, &s.seal(&Msg::Move { dx: 1, dy: 1 })).unwrap();
        write_frame(&mut c.pipe, &s.seal(&Msg::Bye(2))).unwrap();
        c.thread.join().unwrap();
        sink.flush(Duration::from_secs(5));

        let text = std::fs::read_to_string(dir.join("virtuamouse.log")).unwrap();
        for needle in [
            "===== VirtuaMouse",
            "VirtuaMouse started",
            "Bluetooth radio check FAILED (1 in a row, limit 3): BluetoothFindFirstRadio failed: test",
            "Bluetooth radio check OK again after 1 failed check(s)",
            "Pairing request from Alice",
            "SESSION START phone=\"Alice\"",
            "SESSION END phone=\"Alice\"",
            "reason=\"BYE 2 from phone (removed on phone)\"",
            "duration=",
            "last_frame_age=",
            "rx=",
            "tx=",
            "Bluetooth session with Alice ended: BYE 2 from phone",
        ] {
            assert!(text.contains(needle), "log lacks {needle:?}:\n{text}");
        }
        // Every line starts with a date and time.
        assert!(text.lines().all(|l| l.len() > 24 && &l[4..5] == "-" && &l[13..14] == ":"), "{text}");
        let _ = std::fs::remove_dir_all(&dir);
    }

    /// A full queue drops MOVE/WHEEL/ZOOM, but a button, a key combo and RELEASE_ALL always get in.
    #[test]
    fn full_input_queue_drops_only_continuous_input() {
        let (tx, rx) = mpsc::channel();
        let backlog = Arc::new(AtomicUsize::new(MAX_BACKLOG));
        let q = InputQueue { tx, backlog: Arc::clone(&backlog) };
        assert!(q.send(InputJob::Move { dx: 1, dy: 1 }));
        assert!(q.send(InputJob::Wheel(1)));
        assert!(q.send(InputJob::HWheel(1)));
        assert!(q.send(InputJob::Zoom(1)));
        assert!(rx.try_recv().is_err(), "nothing queued while full");
        assert!(q.send(InputJob::Button { button: 0, down: false }));
        assert!(q.send(InputJob::ReleaseAll(None)));
        let (done, _) = mpsc::channel();
        assert!(q.send(InputJob::Keys(vec!["a".into()], done)));
        assert!(q.send(InputJob::Text("ciao".into())));
        assert!(q.send(InputJob::Key { mods: 0, vk: 0x41 }));
        assert_eq!(rx.try_iter().count(), 5);
        backlog.store(0, Ordering::Relaxed);
        assert!(q.send(InputJob::Move { dx: 1, dy: 1 }));
        assert!(rx.try_recv().is_ok(), "accepted again once there is room");
    }

    /// When the injector is far behind, waiting MOVEs are merged; nothing else is reordered.
    #[test]
    fn injector_thread_merges_moves_only_when_far_behind() {
        let inj = Arc::new(Injector::new_recording());
        let (tx, rx) = mpsc::channel();
        let backlog = Arc::new(AtomicUsize::new(0));
        let q = InputQueue { tx, backlog: Arc::clone(&backlog) };
        for _ in 0..100 {
            assert!(q.send(InputJob::Move { dx: 1, dy: -2 }));
        }
        assert!(q.send(InputJob::Button { button: 0, down: true }));
        assert!(q.send(InputJob::Move { dx: 7, dy: 0 }));
        let (ack_tx, ack_rx) = mpsc::channel();
        assert!(q.send(InputJob::ReleaseAll(Some(ack_tx))));
        let worker = {
            let (inj, backlog) = (Arc::clone(&inj), Arc::clone(&backlog));
            thread::spawn(move || input_worker(inj, rx, backlog))
        };
        ack_rx.recv_timeout(Duration::from_secs(5)).expect("release acknowledged");
        let events: Vec<_> = inj.recorded().into_iter().map(|(_, e)| e).collect();
        use vm_platform::InjectedEvent as Ev;
        let (mut dx, mut dy, mut moves) = (0, 0, 0);
        for e in &events {
            if let Ev::Move { dx: x, dy: y } = e {
                if dx == 100 {
                    break; // the lone Move after the button is checked below
                }
                dx += x;
                dy += y;
                moves += 1;
            }
        }
        assert_eq!((dx, dy), (100, -200), "no movement lost: {events:?}");
        assert!(moves < 100, "backlog was merged ({moves} events instead of 100)");
        let button_at = events.iter().position(|e| matches!(e, Ev::Button { .. })).unwrap();
        assert!(matches!(events[button_at + 1], Ev::Move { dx: 7, dy: 0 }), "order kept: {events:?}");
        assert_eq!(events.last(), Some(&Ev::ReleaseAll));
        drop(q);
        worker.join().unwrap();
    }

    // --- Quick launch ------------------------------------------------------------

    use crate::backend::QuickSlot;
    use vm_core::protocol::crc32;

    fn q_program(path: &str, label: &str) -> QuickSlot {
        QuickSlot {
            label: label.into(),
            action: QuickAction::Program { path: path.into(), args: "-n".into() },
            icon_png: None,
        }
    }

    fn q_keys(keys: &[&str], label: &str) -> QuickSlot {
        QuickSlot {
            label: label.into(),
            action: QuickAction::Keys { keys: keys.iter().map(|k| k.to_string()).collect() },
            icon_png: None,
        }
    }

    /// Fake system: records what would be started, "extracts" `icon` for every program.
    fn fake_env(icon: Vec<u8>) -> (QuickEnv, Arc<Mutex<Vec<(String, String)>>>) {
        let opened = Arc::new(Mutex::new(Vec::new()));
        let log = Arc::clone(&opened);
        let env = QuickEnv {
            open: Arc::new(move |path: &str, args: &str| {
                if path.contains("missing") {
                    return Err("The system cannot find the file specified.".to_owned());
                }
                log.lock().unwrap().push((path.to_owned(), args.to_owned()));
                Ok(())
            }),
            icon: Arc::new(move |_: &str| Some(icon.clone())),
        };
        (env, opened)
    }

    fn quick_inner(icon: &[u8]) -> (Arc<Inner>, Arc<Mutex<Vec<(String, String)>>>) {
        let inner = make_inner_recording();
        let (env, opened) = fake_env(icon.to_vec());
        *inner.quick_env.lock().unwrap() = env;
        (inner, opened)
    }

    fn launch(c: &mut Conn, s: &mut Session, slot: u8, revision: u32) -> Msg {
        write_frame(&mut c.pipe, &s.seal(&Msg::QlLaunch { slot, revision })).unwrap();
        next_msg_raw(c, s)
    }

    fn result(slot: u8, ok: bool, msg: &str) -> Msg {
        Msg::QlResult { slot, ok, msg: msg.into() }
    }

    #[test]
    fn quick_launch_runs_only_what_the_pc_configured() {
        use vm_platform::InjectedEvent as Ev;
        let png: Vec<u8> = (0..2000u32).map(|i| (i % 253) as u8).collect();
        let (inner, opened) = quick_inner(&png);
        inner.command(Command::SetQuickSlot(0, q_program(r"C:\Tools\notepad.exe", "Notepad")));
        inner.command(Command::SetQuickSlot(1, q_keys(&["Ctrl", "C"], "Copy")));
        inner.command(Command::SetQuickSlot(2, q_program(r"C:\missing\gone.exe", "Gone")));
        wait_for(|| (inner.quick().slot(2)?.icon_png.is_some() && inner.quick().slot(0)?.icon_png.is_some()).then_some(()));

        // The first thing a session gets is the buttons, with the icon identity of each.
        let alice = phone("Alice's phone");
        let (mut c, mut s) = pair_raw(&inner, &alice);
        let Msg::QlConfig { revision, slots } = next_msg_raw(&mut c, &mut s) else { panic!("QL_CONFIG first") };
        assert_eq!(revision, inner.quick().revision());
        assert_eq!(slots.len(), 20);
        assert_eq!((slots[0].kind, slots[0].label.as_str(), slots[0].icon_crc), (1, "Notepad", crc32(&png)));
        assert_eq!((slots[1].kind, slots[1].label.as_str(), slots[1].icon_crc), (2, "Copy", 0));
        assert_eq!(slots[5].kind, 0);

        // A program, a key combo (through the injector thread) and a program that fails.
        assert_eq!(launch(&mut c, &mut s, 0, revision), result(0, true, "Notepad"));
        assert_eq!(opened.lock().unwrap().as_slice(), [(r"C:\Tools\notepad.exe".to_owned(), "-n".to_owned())]);
        assert_eq!(launch(&mut c, &mut s, 1, revision), result(1, true, "Copy"));
        let inj = inner.injector.as_ref().unwrap();
        assert_eq!(inj.recorded().last().map(|(_, e)| *e), Some(Ev::Keys));
        match launch(&mut c, &mut s, 2, revision) {
            Msg::QlResult { slot: 2, ok: false, msg } => assert!(msg.starts_with("Could not start:"), "{msg}"),
            m => panic!("{m:?}"),
        }
        // Empty and out of range slots run nothing.
        assert_eq!(launch(&mut c, &mut s, 5, revision), result(5, false, "Empty button"));
        assert_eq!(launch(&mut c, &mut s, 25, revision), result(25, false, "Empty button"));
        assert_eq!(opened.lock().unwrap().len(), 1);

        // A button number from an older configuration is refused and the buttons are sent again.
        assert_eq!(launch(&mut c, &mut s, 0, revision.wrapping_sub(1)), result(0, false, "Buttons changed on the PC"));
        let Msg::QlConfig { revision: again, .. } = next_msg_raw(&mut c, &mut s) else { panic!("QL_CONFIG again") };
        assert_eq!(again, revision);
        assert_eq!(opened.lock().unwrap().len(), 1, "nothing ran");

        // Icon request: PNG chunks in order; a slot without icon gets nothing.
        write_frame(&mut c.pipe, &s.seal(&Msg::QlIconRequest { slot: 0 })).unwrap();
        let mut got = Vec::new();
        loop {
            let Msg::QlIcon { slot: 0, icon_crc, chunk, chunks, data } = next_msg_raw(&mut c, &mut s) else { panic!() };
            assert_eq!((icon_crc, usize::from(chunk)), (crc32(&png), got.len() / 900));
            got.extend_from_slice(&data);
            if chunk + 1 == chunks {
                break;
            }
        }
        assert_eq!(got, png);
        write_frame(&mut c.pipe, &s.seal(&Msg::QlIconRequest { slot: 1 })).unwrap();
        ping_pong(&mut c, &mut s, 7);

        // Every launch is in the activity log.
        assert!(log_has(&inner, "Quick launch from the phone: button 1 \"Notepad\" ran"));
        assert!(log_has(&inner, "button 3 refused"));
        write_frame(&mut c.pipe, &s.seal(&Msg::Bye(0))).unwrap();
        c.thread.join().unwrap();
    }

    #[test]
    fn quick_buttons_follow_the_pc_while_a_phone_is_connected() {
        let png = vec![9u8; 100];
        let (inner, _opened) = quick_inner(&png);
        let alice = phone("Alice's phone");
        let (mut c, mut s) = pair(&inner, &alice);
        let r0 = inner.quick().revision();

        // A key slot goes out at once, with the next revision.
        inner.command(Command::SetQuickSlot(4, q_keys(&["Win", "D"], "")));
        let Msg::QlConfig { revision, slots } = next_msg(&mut c, &mut s) else { panic!() };
        assert_eq!((revision, slots[4].kind, slots[4].label.as_str()), (r0 + 1, 2, "Win+D"));

        // A program goes out once, when its icon is ready.
        inner.command(Command::SetQuickSlot(3, q_program(r"C:\a\app.exe", "App")));
        let Msg::QlConfig { revision, slots } = next_msg(&mut c, &mut s) else { panic!() };
        assert_eq!((revision, slots[3].icon_crc), (r0 + 2, crc32(&png)));

        // A refused change (bad key name) changes nothing and sends nothing.
        inner.command(Command::SetQuickSlot(6, q_keys(&["Ctrl", "Nope"], "x")));
        ping_pong(&mut c, &mut s, 1);
        thread::sleep(Duration::from_millis(120));
        ping_pong(&mut c, &mut s, 2);
        assert_eq!(inner.quick().revision(), r0 + 2);
        assert!(log_has(&inner, "Quick launch: Unknown key \"Nope\""));

        // The UI sees the same slots, icon included.
        let ui = inner.snapshot().quick_slots;
        assert_eq!(ui.len(), 20);
        assert_eq!((ui[3].label.as_str(), ui[3].icon_png.as_deref()), ("App", Some(&png[..])));

        // Edit mode on the PC: a move and a removal each go out at once with their own revision.
        inner.command(Command::SwapQuickSlots(3, 8));
        let Msg::QlConfig { revision, slots } = next_msg(&mut c, &mut s) else { panic!() };
        assert_eq!((revision, slots[3].kind, slots[8].icon_crc), (r0 + 3, 0, crc32(&png)));
        inner.command(Command::SetQuickSlot(8, QuickSlot::default()));
        let Msg::QlConfig { revision, slots } = next_msg(&mut c, &mut s) else { panic!() };
        assert_eq!((revision, slots[8].kind, slots[8].icon_crc), (r0 + 4, 0, 0));
        inner.command(Command::SwapQuickSlots(2, 99));
        assert!(log_has(&inner, "Quick launch: No such button: 100"));
        assert_eq!(inner.quick().revision(), r0 + 4);
        write_frame(&mut c.pipe, &s.seal(&Msg::Bye(0))).unwrap();
        c.thread.join().unwrap();
    }

    #[test]
    fn quick_test_button_runs_locally_and_logs() {
        let (inner, opened) = quick_inner(&[1, 2, 3]);
        inner.command(Command::SetQuickSlot(0, q_program(r"C:\Tools\notepad.exe", "Notepad")));
        inner.command(Command::TestQuickSlot(0));
        wait_for(|| log_has(&inner, "Quick launch test: button 1 \"Notepad\" ran").then_some(()));
        assert_eq!(opened.lock().unwrap().len(), 1);
        inner.command(Command::TestQuickSlot(9));
        wait_for(|| log_has(&inner, "Quick launch test: button 10 failed — Empty button").then_some(()));
        assert_eq!(opened.lock().unwrap().len(), 1);
    }

    #[test]
    fn window_action_from_the_phone_runs_off_the_read_path() {
        let inner = make_inner();
        let alice = phone("Alice's phone");
        let (mut c, mut s) = pair(&inner, &alice);
        // An action this PC does not know is ignored and touches no window.
        write_frame(&mut c.pipe, &s.seal(&Msg::WindowAction { action: 0x7e })).unwrap();
        wait_for(|| log_has(&inner, "Window action 126 from the phone: unknown, ignored").then_some(()));
        // The session loop kept reading.
        ping_pong(&mut c, &mut s, 1);
        write_frame(&mut c.pipe, &s.seal(&Msg::Bye(0))).unwrap();
        c.thread.join().unwrap();
    }

    #[test]
    fn local_time_format() {
        let hms = fmt_hms(now_unix());
        assert_eq!(hms.len(), 8);
        assert_eq!(&hms[2..3], ":");
        let dt = fmt_date_time(now_unix());
        assert_eq!(dt.len(), 16);
        assert_eq!(&dt[4..5], "-");
    }
}
