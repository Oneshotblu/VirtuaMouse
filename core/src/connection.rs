//! The PC side connection flow: handshake plus encrypted session, independent
//! of the transport (RFCOMM on Windows, in-memory pipes in tests).
//!
//! Latency rules (protocol v1.1):
//! * No receive timeouts on the socket. The loop waits with
//!   [`Transport::wait_readable`] (`select` on Windows) and only reads when
//!   data is there, so a read never blocks and never leaves the socket in an
//!   undefined state.
//! * One writer per connection: this loop is the only thread that writes to
//!   its transport. Other threads queue control messages through
//!   [`PcHooks::poll_outbound`].
//! * Input is handed to the hooks the moment its frame is decrypted, no
//!   batching.

use std::io::{self, Read, Write};
use std::time::{Duration, Instant};

use p256::SecretKey;
use uuid::Uuid;

use crate::protocol::*;

/// [`PcHooks::close_request`] value meaning "close without sending BYE"
/// (a replaced connection: BYE would read as "user disconnected" on the
/// phone and stop its automatic reconnect).
pub const CLOSE_SILENT: u8 = 0xFF;

/// Bidirectional byte stream that can wait for incoming data.
pub trait Transport: Read + Write + Send {
    /// Wait until a `read` would return at once (bytes, EOF or an error are
    /// pending). `Ok(true)` = ready, `Ok(false)` = `timeout` elapsed.
    ///
    /// Must NOT be implemented with `SO_RCVTIMEO` (after a receive timeout the
    /// state of a Bluetooth socket is indeterminate): use `select` / `WSAPoll`.
    fn wait_readable(&self, timeout: Duration) -> io::Result<bool>;
}

/// Result of the PC deciding whether a phone may start a session.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Decision {
    Allow,
    Reject(RejectReason),
}

/// What the connection saw during one session, for the diagnostic log.
#[derive(Clone, Copy, Debug, Default)]
pub struct SessionStats {
    /// From ACCEPT sent to the end (zero if the session never started).
    pub duration: Duration,
    /// How long ago the last frame arrived when the session ended (since the
    /// session start if none arrived at all).
    pub last_frame_age: Duration,
    /// Bytes read from / written to the transport, handshake included.
    pub bytes_rx: u64,
    pub bytes_tx: u64,
    /// Complete frames received during the encrypted session.
    pub frames_rx: u64,
}

/// Everything the connection flow needs from the application.
pub trait PcHooks: Sync {
    fn pc_id(&self) -> Uuid;
    fn pc_static(&self) -> SecretKey;
    fn pc_name(&self) -> String;

    /// Current one time pairing token, `None` if no valid/unused token exists.
    fn pairing_token(&self) -> Option<[u8; 16]>;

    /// Is this phone id known with exactly this static key?
    fn check_reconnect(&self, phone_id: Uuid, phone_static: &[u8; 65]) -> bool;

    /// Busy rule lives in the implementor. Runs BEFORE the phone proved who it is (HELLO only
    /// names a phone id and a public key), so it must not touch a session that already exists:
    /// that is [`PcHooks::authenticated`]'s job.
    fn begin_session(&self, phone_id: Uuid) -> Decision;

    /// The phone proved it holds its key (AUTH verified, before any pairing approval). The place
    /// to close an older connection of the same phone: an unauthenticated HELLO that merely names
    /// an authorized phone must never end that phone's active session.
    fn authenticated(&self, _phone_id: Uuid) {}

    /// Blocking user approval; `true` = allow the pairing.
    fn ask_user(&self, phone_name: &str, sas: &str, timeout: Duration) -> bool;

    /// Pairing authorized: store the phone and burn the token.
    fn paired(&self, phone_id: Uuid, phone_name: &str, phone_static: [u8; 65]);

    fn session_started(&self, phone_id: Uuid, phone_name: &str);

    /// Move / Button / Scroll / Zoom / ReleaseAll / Text / Key are delivered.
    fn input(&self, m: &Msg);

    /// An old phone app sent LINK_MODE (its connection type). The PC has no Wi-Fi Direct: the
    /// implementor answers WIFI_UNAVAILABLE through [`PcHooks::poll_outbound`].
    fn link_mode(&self, _phone_id: Uuid, _link: u8) {}

    /// Quick launch request from the phone (`QlLaunch` or `QlIconRequest`). Must return fast: the
    /// work belongs on another thread, the answer goes out through [`PcHooks::poll_outbound`].
    fn quick_launch(&self, _phone_id: Uuid, _m: &Msg) {}

    /// Fixed window action request from the phone (`WINDOW_ACTION`). Must return fast: the work
    /// belongs on another thread.
    fn window_action(&self, _phone_id: Uuid, _m: &Msg) {}

    /// The session is over; the implementor releases held buttons. `why` is
    /// the exact reason (decrypt failure, counter mismatch, timeout, BYE n,
    /// socket error ...).
    fn session_ended(&self, phone_id: Uuid, why: &str);

    /// Called instead of `session_ended` by [`serve_with`], with the numbers of
    /// the session. The default just forwards to `session_ended`.
    fn session_closed(&self, phone_id: Uuid, why: &str, _stats: &SessionStats) {
        self.session_ended(phone_id, why);
    }

    /// A connection ended before it got a session slot (bad HELLO, rejected,
    /// handshake timeout ...). `why` says exactly why.
    fn handshake_failed(&self, _why: &str) {}

    /// `Some(bye reason)` = send BYE and close now ([`CLOSE_SILENT`] = close
    /// without BYE).
    fn close_request(&self, phone_id: Uuid) -> Option<u8>;

    /// Control messages (Quick launch, WIFI_UNAVAILABLE ...) other threads queued for
    /// this connection. They are sent by the connection's own thread, which
    /// keeps the "one writer per connection" rule.
    fn poll_outbound(&self, _phone_id: Uuid) -> Vec<Msg> {
        Vec::new()
    }
}

/// Timing knobs (tests shrink these).
#[derive(Clone, Copy, Debug)]
pub struct ServeConfig {
    /// How long one wait for data lasts before the loop checks close requests
    /// and queued control messages. Incoming data wakes the wait at once.
    pub poll_interval: Duration,
    /// No frame at all for this long = lost link. The phone sends PING every
    /// second, so 8 s means several lost PINGs in a row.
    pub idle_timeout: Duration,
    pub handshake_timeout: Duration,
    pub user_timeout: Duration,
}

impl Default for ServeConfig {
    fn default() -> Self {
        ServeConfig {
            poll_interval: Duration::from_millis(20),
            idle_timeout: Duration::from_secs(8),
            handshake_timeout: Duration::from_secs(60),
            user_timeout: Duration::from_secs(60),
        }
    }
}

enum End {
    /// No session slot was ever granted; the text is the exact reason.
    NotStarted(String),
    /// The phone had been granted a session slot: id and reason.
    Ended(Uuid, String),
}

fn send_reject<T: Transport>(t: &mut T, r: RejectReason) {
    let _ = write_frame(t, &reject_payload(r));
}

/// Human text for a BYE reason byte.
pub fn bye_text(reason: u8) -> &'static str {
    match reason {
        0 => "user disconnected",
        1 => "revoked by PC",
        2 => "removed on phone",
        3 => "PC app closing",
        _ => "unknown reason",
    }
}

/// Next frame or `None` after `timeout`. Never blocks on a read.
fn read_frame_until<T: Transport>(
    t: &mut T,
    reader: &mut FrameReader,
    timeout: Duration,
) -> io::Result<Option<Vec<u8>>> {
    let deadline = Instant::now() + timeout;
    loop {
        if let Some(p) = reader.next_buffered()? {
            return Ok(Some(p));
        }
        let left = deadline.saturating_duration_since(Instant::now());
        if left.is_zero() {
            return Ok(None);
        }
        if t.wait_readable(left)? {
            reader.read_some(t)?;
        }
    }
}

/// Counts the bytes that go through a transport.
struct Counted<'a, T> {
    inner: &'a mut T,
    rx: u64,
    tx: u64,
}

impl<T: Read> Read for Counted<'_, T> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let n = self.inner.read(buf)?;
        self.rx += n as u64;
        Ok(n)
    }
}

impl<T: Write> Write for Counted<'_, T> {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        let n = self.inner.write(buf)?;
        self.tx += n as u64;
        Ok(n)
    }
    fn flush(&mut self) -> io::Result<()> {
        self.inner.flush()
    }
}

impl<T: Transport> Transport for Counted<'_, T> {
    fn wait_readable(&self, timeout: Duration) -> io::Result<bool> {
        self.inner.wait_readable(timeout)
    }
}

/// Timing of the encrypted session, filled in by `run`.
#[derive(Default)]
struct Progress {
    started: Option<Instant>,
    last_rx: Option<Instant>,
    frames_rx: u64,
}

/// Run handshake and session until the connection ends.
pub fn serve<T: Transport>(t: T, hooks: &dyn PcHooks) {
    serve_with(t, hooks, ServeConfig::default());
}

/// [`serve`] with explicit timings.
pub fn serve_with<T: Transport>(mut t: T, hooks: &dyn PcHooks, cfg: ServeConfig) {
    let mut counted = Counted { inner: &mut t, rx: 0, tx: 0 };
    let mut progress = Progress::default();
    let end = run(&mut counted, hooks, cfg, &mut progress);
    match end {
        End::NotStarted(why) => hooks.handshake_failed(&why),
        End::Ended(id, why) => {
            let now = Instant::now();
            let stats = SessionStats {
                duration: progress.started.map_or(Duration::ZERO, |at| now.duration_since(at)),
                last_frame_age: progress
                    .last_rx
                    .or(progress.started)
                    .map_or(Duration::ZERO, |at| now.duration_since(at)),
                bytes_rx: counted.rx,
                bytes_tx: counted.tx,
                frames_rx: progress.frames_rx,
            };
            hooks.session_closed(id, &why, &stats);
        }
    }
}

fn io_reason(e: &io::Error) -> String {
    match e.kind() {
        io::ErrorKind::UnexpectedEof => "peer closed the connection".to_string(),
        io::ErrorKind::InvalidData => format!("bad frame: {e}"),
        _ => format!("socket error: {e}"),
    }
}

fn proto_reason(e: &ProtoError, payload: &[u8], expected: u64) -> String {
    match e {
        ProtoError::Decrypt => "decryption failed (bad tag or key)".to_string(),
        ProtoError::Counter => {
            let got = if payload.len() >= 9 {
                let mut c = [0u8; 8];
                c.copy_from_slice(&payload[1..9]);
                u64::from_be_bytes(c).to_string()
            } else {
                "?".to_string()
            };
            format!("counter mismatch (got {got}, expected {expected})")
        }
        other => format!("protocol error: {other}"),
    }
}

fn run<T: Transport>(
    t: &mut T,
    hooks: &dyn PcHooks,
    cfg: ServeConfig,
    progress: &mut Progress,
) -> End {
    let mut reader = FrameReader::new();

    // --- HELLO ------------------------------------------------------------
    let hello_frame = match read_frame_until(t, &mut reader, cfg.handshake_timeout) {
        Ok(Some(p)) => p,
        Ok(None) => return End::NotStarted("no HELLO before the handshake timeout".into()),
        Err(e) => return End::NotStarted(format!("before HELLO: {}", io_reason(&e))),
    };
    let hello = match parse_hello(&hello_frame) {
        Ok(h) => h,
        Err(r) => {
            send_reject(t, r);
            return End::NotStarted(format!("bad HELLO, REJECT {} sent", r as u8));
        }
    };

    // Checks in the order fixed by the protocol.
    if hello.target_pc_id != hooks.pc_id() {
        send_reject(t, RejectReason::WrongPc);
        return End::NotStarted("HELLO for another PC, REJECT 7 sent".into());
    }

    let reconnect = hello.mode == Mode::Reconnect;
    let token = match hello.mode {
        Mode::Reconnect => {
            if !hooks.check_reconnect(hello.phone_id, &hello.phone_static) {
                send_reject(t, RejectReason::UnknownDevice);
                return End::NotStarted("unknown or revoked phone, REJECT 2 sent".into());
            }
            None
        }
        Mode::Pair => match hooks.pairing_token() {
            Some(tok) => Some(tok),
            None => {
                send_reject(t, RejectReason::PairingClosed);
                return End::NotStarted("pairing code expired or not open, REJECT 3 sent".into());
            }
        },
        // Only PAIR and RECONNECT exist: the Wi-Fi attach of old phone apps is refused with
        // REJECT 8, so they stay on Bluetooth.
        Mode::WifiAttach => {
            send_reject(t, RejectReason::WifiRefused);
            return End::NotStarted("Wi-Fi attach is not supported, REJECT 8 sent".into());
        }
    };

    match hooks.begin_session(hello.phone_id) {
        Decision::Allow => {}
        Decision::Reject(r) => {
            send_reject(t, r);
            return End::NotStarted(format!("session refused, REJECT {} sent", r as u8));
        }
    }

    // From here on the phone has a session slot: it must be released.
    let id = hello.phone_id;

    // --- CHALLENGE --------------------------------------------------------
    let (hs, challenge) = PcHandshake::respond(hooks.pc_id(), &hooks.pc_static(), &hello, token);
    if let Err(e) = write_frame(t, &challenge) {
        return End::Ended(id, format!("sending CHALLENGE: {}", io_reason(&e)));
    }

    // --- AUTH -------------------------------------------------------------
    let auth = match read_frame_until(t, &mut reader, cfg.handshake_timeout) {
        Ok(Some(p)) => p,
        Ok(None) => {
            send_reject(t, RejectReason::AuthFailed);
            return End::Ended(id, "handshake timeout waiting for AUTH".into());
        }
        Err(e) => return End::Ended(id, format!("waiting for AUTH: {}", io_reason(&e))),
    };
    if !hs.verify_auth(&auth) {
        send_reject(t, RejectReason::AuthFailed);
        return End::Ended(id, "AUTH failed, REJECT 5 sent".into());
    }
    hooks.authenticated(id);

    // --- pairing approval -------------------------------------------------
    if !reconnect {
        if let Err(e) = write_frame(t, &pending_payload()) {
            return End::Ended(id, format!("sending PENDING: {}", io_reason(&e)));
        }
        let sas = hs.sas();
        if !hooks.ask_user(&hello.phone_name, &sas, cfg.user_timeout) {
            send_reject(t, RejectReason::UserRejected);
            return End::Ended(id, "rejected by user".into());
        }
        hooks.paired(id, &hello.phone_name, hello.phone_static);
    }

    // --- ACCEPT -----------------------------------------------------------
    let accept = hs.accept_payload(&hooks.pc_name());
    if let Err(e) = write_frame(t, &accept) {
        return End::Ended(id, format!("sending ACCEPT: {}", io_reason(&e)));
    }
    let mut session = hs.into_session();
    hooks.session_started(id, &hello.phone_name);

    // --- encrypted session ------------------------------------------------
    let mut last_rx = Instant::now();
    progress.started = Some(last_rx);
    progress.last_rx = Some(last_rx);
    // Close requests and queued control messages are looked at on every wait
    // timeout, and at most every HOUSEKEEPING while frames keep arriving, so a
    // fast MOVE stream does not take the application lock per frame.
    const HOUSEKEEPING: Duration = Duration::from_millis(10);
    let mut last_housekeeping: Option<Instant> = None;
    loop {
        if last_housekeeping.is_none_or(|at| at.elapsed() >= HOUSEKEEPING) {
            last_housekeeping = Some(Instant::now());
            if let Some(reason) = hooks.close_request(id) {
                if reason == CLOSE_SILENT {
                    return End::Ended(id, "closed by PC".into());
                }
                let bye = session.seal(&Msg::Bye(reason));
                let _ = write_frame(t, &bye);
                return End::Ended(id, format!("closed by PC (BYE {reason}, {})", bye_text(reason)));
            }
            for m in hooks.poll_outbound(id) {
                let frame = session.seal(&m);
                if let Err(e) = write_frame(t, &frame) {
                    return End::Ended(id, format!("socket error while sending: {e}"));
                }
            }
        }

        // Everything already buffered goes out first, immediately.
        let mut got_frame = false;
        loop {
            let payload = match reader.next_buffered() {
                Ok(Some(p)) => p,
                Ok(None) => break,
                Err(e) => return End::Ended(id, io_reason(&e)),
            };
            got_frame = true;
            last_rx = Instant::now();
            progress.last_rx = Some(last_rx);
            progress.frames_rx += 1;
            let expected = session.recv_counter();
            match session.open(&payload) {
                Ok(Msg::Ping(t_ms)) => {
                    let pong = session.seal(&Msg::Pong(t_ms));
                    if let Err(e) = write_frame(t, &pong) {
                        return End::Ended(id, format!("socket error while sending PONG: {e}"));
                    }
                }
                Ok(Msg::Pong(_)) | Ok(Msg::Keepalive) => {}
                Ok(Msg::Bye(r)) => {
                    return End::Ended(id, format!("BYE {r} from phone ({})", bye_text(r)))
                }
                Ok(Msg::LinkMode(l)) => hooks.link_mode(id, l),
                Ok(m @ (Msg::Move { .. }
                | Msg::Button { .. }
                | Msg::Scroll { .. }
                | Msg::Zoom { .. }
                | Msg::ReleaseAll
                | Msg::Text(_)
                | Msg::Key { .. })) => hooks.input(&m),
                Ok(m @ (Msg::QlLaunch { .. } | Msg::QlIconRequest { .. })) => {
                    hooks.quick_launch(id, &m)
                }
                Ok(m @ Msg::WindowAction { .. }) => hooks.window_action(id, &m),
                // PC -> phone messages from a phone, and unknown opcodes: ignored.
                Ok(_) => {}
                Err(e) => return End::Ended(id, proto_reason(&e, &payload, expected)),
            }
        }
        if got_frame {
            continue;
        }

        match t.wait_readable(cfg.poll_interval) {
            Ok(true) => match reader.read_some(t) {
                Ok(_) => {}
                Err(e) => return End::Ended(id, io_reason(&e)),
            },
            Ok(false) => {
                let idle = last_rx.elapsed();
                if idle >= cfg.idle_timeout {
                    return End::Ended(id, format!("timeout (no frame for {} ms)", idle.as_millis()));
                }
                // Make the next iteration run housekeeping at once.
                last_housekeeping = None;
            }
            Err(e) => return End::Ended(id, io_reason(&e)),
        }
    }
}
