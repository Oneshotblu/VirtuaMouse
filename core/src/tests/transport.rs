//! In-memory duplex transport and the PC / phone connection scenarios.

use std::collections::VecDeque;
use std::io::{self, Read, Write};
use std::sync::{Arc, Mutex};
use std::thread::JoinHandle;
use std::time::{Duration, Instant};

use p256::SecretKey;
use uuid::Uuid;

use crate::connection::{serve_with, Decision, PcHooks, ServeConfig, Transport, CLOSE_SILENT};
use crate::protocol::*;
use crate::testphone::{PhoneHandshake, PhoneIdentity};

// ---------------------------------------------------------------------------
// transport
// ---------------------------------------------------------------------------

#[derive(Default)]
struct PipeState {
    data: VecDeque<u8>,
    closed: bool,
}

/// One direction of an in-memory pipe; a pair gives a duplex link.
pub struct TestPipe {
    rx: Arc<Mutex<PipeState>>,
    tx: Arc<Mutex<PipeState>>,
}

impl TestPipe {
    pub fn pair() -> (TestPipe, TestPipe) {
        let a = Arc::new(Mutex::new(PipeState::default()));
        let b = Arc::new(Mutex::new(PipeState::default()));
        (
            TestPipe {
                rx: a.clone(),
                tx: b.clone(),
            },
            TestPipe { rx: b, tx: a },
        )
    }

    /// Half close: the peer sees EOF once buffered bytes are consumed.
    pub fn close(&self) {
        self.tx.lock().unwrap().closed = true;
    }
}

impl Read for TestPipe {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let mut st = self.rx.lock().unwrap();
        if st.data.is_empty() {
            if st.closed {
                return Ok(0);
            }
            drop(st);
            std::thread::sleep(Duration::from_millis(2));
            return Err(io::Error::new(io::ErrorKind::WouldBlock, "no data"));
        }
        let n = buf.len().min(st.data.len());
        for slot in buf.iter_mut().take(n) {
            *slot = st.data.pop_front().unwrap();
        }
        Ok(n)
    }
}

impl Write for TestPipe {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        let mut st = self.tx.lock().unwrap();
        if st.closed {
            return Err(io::Error::new(io::ErrorKind::BrokenPipe, "closed"));
        }
        st.data.extend(buf.iter().copied());
        Ok(buf.len())
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

impl Transport for TestPipe {
    fn wait_readable(&self, timeout: Duration) -> io::Result<bool> {
        let deadline = Instant::now() + timeout;
        loop {
            {
                let st = self.rx.lock().unwrap();
                if !st.data.is_empty() || st.closed {
                    return Ok(true);
                }
            }
            if Instant::now() >= deadline {
                return Ok(false);
            }
            std::thread::sleep(Duration::from_millis(1));
        }
    }
}

// ---------------------------------------------------------------------------
// fake hooks
// ---------------------------------------------------------------------------

pub struct FakeHooks {
    pub pc_id: Uuid,
    pub pc_static: SecretKey,
    pub pc_name: String,
    pub token: Mutex<Option<[u8; 16]>>,
    pub known: Mutex<Vec<(Uuid, [u8; 65])>>,
    pub decision: Mutex<Decision>,
    pub user_ok: Mutex<bool>,
    pub asks: Mutex<Vec<(String, String)>>,
    pub paired: Mutex<Vec<(Uuid, String)>>,
    pub started: Mutex<Vec<(Uuid, String)>>,
    pub authenticated: Mutex<Vec<Uuid>>,
    pub ended: Mutex<Vec<(Uuid, String)>>,
    pub inputs: Mutex<Vec<Msg>>,
    pub close: Mutex<Option<u8>>,
    pub link_modes: Mutex<Vec<(Uuid, u8)>>,
    pub outbound: Mutex<Vec<Msg>>,
    pub failed: Mutex<Vec<String>>,
}

impl FakeHooks {
    pub fn new(pc_id: Uuid, pc_static: SecretKey) -> Self {
        FakeHooks {
            pc_id,
            pc_static,
            pc_name: "Test PC".to_string(),
            token: Mutex::new(None),
            known: Mutex::new(Vec::new()),
            decision: Mutex::new(Decision::Allow),
            user_ok: Mutex::new(true),
            asks: Mutex::new(Vec::new()),
            paired: Mutex::new(Vec::new()),
            started: Mutex::new(Vec::new()),
            authenticated: Mutex::new(Vec::new()),
            ended: Mutex::new(Vec::new()),
            inputs: Mutex::new(Vec::new()),
            close: Mutex::new(None),
            link_modes: Mutex::new(Vec::new()),
            outbound: Mutex::new(Vec::new()),
            failed: Mutex::new(Vec::new()),
        }
    }

    pub fn sas_seen(&self) -> Option<String> {
        self.asks.lock().unwrap().first().map(|(_, s)| s.clone())
    }

    pub fn trust(&self, id: Uuid, pubkey: [u8; 65]) {
        self.known.lock().unwrap().push((id, pubkey));
    }

    pub fn revoke(&self, id: Uuid) {
        self.known.lock().unwrap().retain(|(i, _)| *i != id);
    }
}

impl PcHooks for FakeHooks {
    fn pc_id(&self) -> Uuid {
        self.pc_id
    }

    fn pc_static(&self) -> SecretKey {
        self.pc_static.clone()
    }

    fn pc_name(&self) -> String {
        self.pc_name.clone()
    }

    fn pairing_token(&self) -> Option<[u8; 16]> {
        *self.token.lock().unwrap()
    }

    fn check_reconnect(&self, phone_id: Uuid, phone_static: &[u8; 65]) -> bool {
        self.known
            .lock()
            .unwrap()
            .iter()
            .any(|(id, key)| *id == phone_id && key == phone_static)
    }

    fn begin_session(&self, _phone_id: Uuid) -> Decision {
        *self.decision.lock().unwrap()
    }

    fn authenticated(&self, phone_id: Uuid) {
        self.authenticated.lock().unwrap().push(phone_id);
    }

    fn ask_user(&self, phone_name: &str, sas: &str, _timeout: Duration) -> bool {
        self.asks
            .lock()
            .unwrap()
            .push((phone_name.to_string(), sas.to_string()));
        *self.user_ok.lock().unwrap()
    }

    fn paired(&self, phone_id: Uuid, phone_name: &str, phone_static: [u8; 65]) {
        self.paired
            .lock()
            .unwrap()
            .push((phone_id, phone_name.to_string()));
        self.known.lock().unwrap().push((phone_id, phone_static));
        *self.token.lock().unwrap() = None;
    }

    fn session_started(&self, phone_id: Uuid, phone_name: &str) {
        self.started
            .lock()
            .unwrap()
            .push((phone_id, phone_name.to_string()));
    }

    fn input(&self, m: &Msg) {
        self.inputs.lock().unwrap().push(m.clone());
    }

    fn session_ended(&self, phone_id: Uuid, why: &str) {
        self.ended
            .lock()
            .unwrap()
            .push((phone_id, why.to_string()));
    }

    fn close_request(&self, _phone_id: Uuid) -> Option<u8> {
        self.close.lock().unwrap().take()
    }

    fn link_mode(&self, phone_id: Uuid, link: u8) {
        self.link_modes.lock().unwrap().push((phone_id, link));
    }

    fn poll_outbound(&self, _phone_id: Uuid) -> Vec<Msg> {
        std::mem::take(&mut *self.outbound.lock().unwrap())
    }

    fn handshake_failed(&self, why: &str) {
        self.failed.lock().unwrap().push(why.to_string());
    }
}

// ---------------------------------------------------------------------------
// harness
// ---------------------------------------------------------------------------

pub fn fast_cfg() -> ServeConfig {
    ServeConfig {
        poll_interval: Duration::from_millis(5),
        idle_timeout: Duration::from_secs(2),
        handshake_timeout: Duration::from_secs(2),
        user_timeout: Duration::from_secs(1),
    }
}

pub struct PhoneSide {
    pub pipe: TestPipe,
    reader: FrameReader,
}

impl PhoneSide {
    pub fn new(pipe: TestPipe) -> Self {
        PhoneSide {
            pipe,
            reader: FrameReader::new(),
        }
    }

    pub fn send(&mut self, payload: &[u8]) {
        write_frame(&mut self.pipe, payload).expect("write frame");
    }

    pub fn recv(&mut self) -> Option<Vec<u8>> {
        let deadline = Instant::now() + Duration::from_secs(3);
        loop {
            match self.reader.poll(&mut self.pipe) {
                Ok(Some(p)) => return Some(p),
                Ok(None) => {
                    if Instant::now() >= deadline {
                        return None;
                    }
                }
                Err(_) => return None,
            }
        }
    }

    pub fn expect(&mut self) -> Vec<u8> {
        self.recv().expect("expected a frame from the PC")
    }

    pub fn close(&self) {
        self.pipe.close();
    }
}

pub fn spawn_server(hooks: Arc<FakeHooks>, cfg: ServeConfig) -> (PhoneSide, JoinHandle<()>) {
    let (server, phone) = TestPipe::pair();
    let handle = std::thread::spawn(move || serve_with(server, &*hooks, cfg));
    (PhoneSide::new(phone), handle)
}

fn expect_reject(ph: &mut PhoneSide) -> u8 {
    let p = ph.expect();
    assert_eq!(p[0], T_REJECT, "expected REJECT, got {:02x?}", p);
    assert_eq!(p.len(), 2);
    p[1]
}

/// Full PAIR handshake up to a live phone session.
fn pair_phone(
    ph: &mut PhoneSide,
    phone: &PhoneIdentity,
    pc_id: Uuid,
    pc_pub: &[u8; 65],
    token: [u8; 16],
) -> (String, Session) {
    let (mut hs, hello) =
        PhoneHandshake::start(phone, Mode::Pair, pc_id, pc_pub, Some(token)).unwrap();
    ph.send(&hello);
    let challenge = ph.expect();
    assert_eq!(challenge[0], T_CHALLENGE);
    let auth = hs.on_challenge(&challenge).unwrap();
    ph.send(&auth);
    assert_eq!(ph.expect(), pending_payload());
    let accept = ph.expect();
    assert_eq!(accept[0], T_ACCEPT, "expected ACCEPT, got {:02x?}", accept);
    assert_eq!(hs.verify_accept(&accept).unwrap(), "Test PC");
    let sas = hs.sas().unwrap();
    let session = hs.into_session().unwrap();
    (sas, session)
}

// ---------------------------------------------------------------------------
// tests
// ---------------------------------------------------------------------------

#[test]
fn pair_session_then_reconnect() {
    let pc_id = Uuid::new_v4();
    let pc_static = random_secret_key();
    let pc_pub = public_sec1(&pc_static);
    let token = [0x42u8; 16];
    let hooks = Arc::new(FakeHooks::new(pc_id, pc_static.clone()));
    *hooks.token.lock().unwrap() = Some(token);
    let phone = PhoneIdentity::new(Uuid::new_v4(), "Test Phone", random_secret_key());

    // --- PAIR -------------------------------------------------------------
    let (mut ph, handle) = spawn_server(hooks.clone(), fast_cfg());
    let (phone_sas, mut session) = pair_phone(&mut ph, &phone, pc_id, &pc_pub, token);

    let sas = hooks.sas_seen().expect("user was asked");
    assert_eq!(sas.len(), 6);
    assert_eq!(sas, phone_sas);
    assert_eq!(hooks.asks.lock().unwrap()[0].0, "Test Phone");
    assert!(hooks.token.lock().unwrap().is_none(), "token burned");
    assert_eq!(hooks.paired.lock().unwrap().len(), 1);
    assert_eq!(hooks.started.lock().unwrap().len(), 1);

    let msgs = vec![
        Msg::Move { dx: 5, dy: -3 },
        Msg::Button {
            button: MouseButton::Left,
            down: true,
        },
        Msg::Scroll { v: 120, h: -120 },
        Msg::Zoom { delta: 120 },
        Msg::ReleaseAll,
    ];
    for m in &msgs {
        ph.send(&session.seal(m));
    }
    ph.send(&session.seal(&Msg::Ping(1_234)));
    let pong = ph.expect();
    assert_eq!(session.open(&pong).unwrap(), Msg::Pong(1_234));

    // PC asks to close: it sends BYE and ends the session.
    *hooks.close.lock().unwrap() = Some(3);
    let bye = ph.expect();
    assert_eq!(session.open(&bye).unwrap(), Msg::Bye(3));

    ph.close();
    handle.join().unwrap();

    assert_eq!(*hooks.inputs.lock().unwrap(), msgs);
    let ended = hooks.ended.lock().unwrap();
    assert_eq!(ended.len(), 1);
    assert_eq!(ended[0].0, phone.id);
    drop(ended);

    // --- RECONNECT --------------------------------------------------------
    assert!(hooks.check_reconnect(phone.id, &phone.public()));
    let (mut ph2, handle2) = spawn_server(hooks.clone(), fast_cfg());
    let (mut hs2, hello2) =
        PhoneHandshake::start(&phone, Mode::Reconnect, pc_id, &pc_pub, None).unwrap();
    ph2.send(&hello2);
    let challenge = ph2.expect();
    assert_eq!(challenge[0], T_CHALLENGE);
    let auth = hs2.on_challenge(&challenge).unwrap();
    ph2.send(&auth);
    let accept = ph2.expect();
    assert_eq!(accept[0], T_ACCEPT, "reconnect must not ask for approval");
    assert_eq!(hs2.verify_accept(&accept).unwrap(), "Test PC");

    let mut s2 = hs2.into_session().unwrap();
    ph2.send(&s2.seal(&Msg::Ping(9)));
    assert_eq!(s2.open(&ph2.expect()).unwrap(), Msg::Pong(9));
    ph2.send(&s2.seal(&Msg::Bye(0)));
    ph2.close();
    handle2.join().unwrap();

    assert_eq!(hooks.paired.lock().unwrap().len(), 1, "no new pairing");
    assert_eq!(hooks.ended.lock().unwrap().len(), 2);
}

#[test]
fn rejects_bad_version() {
    let pc_id = Uuid::new_v4();
    let pc_static = random_secret_key();
    let pc_pub = public_sec1(&pc_static);
    let hooks = Arc::new(FakeHooks::new(pc_id, pc_static));
    *hooks.token.lock().unwrap() = Some([1u8; 16]);
    let phone = PhoneIdentity::new(Uuid::new_v4(), "P", random_secret_key());

    let (mut ph, handle) = spawn_server(hooks.clone(), fast_cfg());
    let (_, mut hello) =
        PhoneHandshake::start(&phone, Mode::Pair, pc_id, &pc_pub, Some([1u8; 16])).unwrap();
    hello[1] = 2;
    ph.send(&hello);
    assert_eq!(expect_reject(&mut ph), RejectReason::Version as u8);
    ph.close();
    handle.join().unwrap();
    assert!(hooks.ended.lock().unwrap().is_empty());
}

#[test]
fn rejects_wrong_pc() {
    let pc_id = Uuid::new_v4();
    let pc_static = random_secret_key();
    let pc_pub = public_sec1(&pc_static);
    let hooks = Arc::new(FakeHooks::new(pc_id, pc_static));
    *hooks.token.lock().unwrap() = Some([1u8; 16]);
    let phone = PhoneIdentity::new(Uuid::new_v4(), "P", random_secret_key());

    let (mut ph, handle) = spawn_server(hooks.clone(), fast_cfg());
    let (_, hello) = PhoneHandshake::start(
        &phone,
        Mode::Pair,
        Uuid::new_v4(),
        &pc_pub,
        Some([1u8; 16]),
    )
    .unwrap();
    ph.send(&hello);
    assert_eq!(expect_reject(&mut ph), RejectReason::WrongPc as u8);
    ph.close();
    handle.join().unwrap();
}

#[test]
fn rejects_unknown_and_revoked_phone() {
    for revoke in [false, true] {
        let pc_id = Uuid::new_v4();
        let pc_static = random_secret_key();
        let pc_pub = public_sec1(&pc_static);
        let hooks = Arc::new(FakeHooks::new(pc_id, pc_static));
        let phone = PhoneIdentity::new(Uuid::new_v4(), "P", random_secret_key());
        if revoke {
            hooks.trust(phone.id, phone.public());
            hooks.revoke(phone.id);
        }

        let (mut ph, handle) = spawn_server(hooks.clone(), fast_cfg());
        let (_, hello) =
            PhoneHandshake::start(&phone, Mode::Reconnect, pc_id, &pc_pub, None).unwrap();
        ph.send(&hello);
        assert_eq!(expect_reject(&mut ph), RejectReason::UnknownDevice as u8);
        ph.close();
        handle.join().unwrap();
        assert!(hooks.ended.lock().unwrap().is_empty());
    }
}

#[test]
fn rejects_pairing_closed_and_bad_token() {
    // No valid token at all -> 3.
    let pc_id = Uuid::new_v4();
    let pc_static = random_secret_key();
    let pc_pub = public_sec1(&pc_static);
    let hooks = Arc::new(FakeHooks::new(pc_id, pc_static.clone()));
    let phone = PhoneIdentity::new(Uuid::new_v4(), "P", random_secret_key());
    let (mut ph, handle) = spawn_server(hooks.clone(), fast_cfg());
    let (_, hello) =
        PhoneHandshake::start(&phone, Mode::Pair, pc_id, &pc_pub, Some([9u8; 16])).unwrap();
    ph.send(&hello);
    assert_eq!(expect_reject(&mut ph), RejectReason::PairingClosed as u8);
    ph.close();
    handle.join().unwrap();

    // Token mismatch -> AUTH fails -> 5.
    let hooks = Arc::new(FakeHooks::new(pc_id, pc_static.clone()));
    *hooks.token.lock().unwrap() = Some([1u8; 16]);
    let (mut ph, handle) = spawn_server(hooks.clone(), fast_cfg());
    let (mut hs, hello) =
        PhoneHandshake::start(&phone, Mode::Pair, pc_id, &pc_pub, Some([2u8; 16])).unwrap();
    ph.send(&hello);
    let challenge = ph.expect();
    let auth = hs.on_challenge(&challenge).unwrap();
    ph.send(&auth);
    assert_eq!(expect_reject(&mut ph), RejectReason::AuthFailed as u8);
    ph.close();
    handle.join().unwrap();
    assert!(hooks.paired.lock().unwrap().is_empty());
}

#[test]
fn rejects_bad_auth_tag() {
    let pc_id = Uuid::new_v4();
    let pc_static = random_secret_key();
    let pc_pub = public_sec1(&pc_static);
    let token = [3u8; 16];
    let hooks = Arc::new(FakeHooks::new(pc_id, pc_static));
    *hooks.token.lock().unwrap() = Some(token);
    let phone = PhoneIdentity::new(Uuid::new_v4(), "P", random_secret_key());

    let (mut ph, handle) = spawn_server(hooks.clone(), fast_cfg());
    let (mut hs, hello) =
        PhoneHandshake::start(&phone, Mode::Pair, pc_id, &pc_pub, Some(token)).unwrap();
    ph.send(&hello);
    let challenge = ph.expect();
    let mut auth = hs.on_challenge(&challenge).unwrap();
    let last = auth.len() - 1;
    auth[last] ^= 0x80;
    ph.send(&auth);
    assert_eq!(expect_reject(&mut ph), RejectReason::AuthFailed as u8);
    ph.close();
    handle.join().unwrap();
}

/// A HELLO that names a known phone (id and public key are not secret) but fails AUTH must not
/// reach the step that closes that phone's older session; a valid AUTH does.
#[test]
fn older_session_is_closed_only_after_a_valid_auth() {
    let pc_id = Uuid::new_v4();
    let pc_static = random_secret_key();
    let pc_pub = public_sec1(&pc_static);
    let hooks = Arc::new(FakeHooks::new(pc_id, pc_static));
    let phone = PhoneIdentity::new(Uuid::new_v4(), "P", random_secret_key());
    hooks.trust(phone.id, phone.public());

    // Forged AUTH: begin_session has run (CHALLENGE came back), `authenticated` has not.
    let (mut ph, handle) = spawn_server(hooks.clone(), fast_cfg());
    let (mut hs, hello) = PhoneHandshake::start(&phone, Mode::Reconnect, pc_id, &pc_pub, None).unwrap();
    ph.send(&hello);
    let challenge = ph.expect();
    assert_eq!(challenge[0], T_CHALLENGE);
    assert!(hooks.authenticated.lock().unwrap().is_empty(), "nothing is replaced on a bare HELLO");
    let mut auth = hs.on_challenge(&challenge).unwrap();
    let last = auth.len() - 1;
    auth[last] ^= 0x80;
    ph.send(&auth);
    assert_eq!(expect_reject(&mut ph), RejectReason::AuthFailed as u8);
    ph.close();
    handle.join().unwrap();
    assert!(hooks.authenticated.lock().unwrap().is_empty(), "a failed AUTH replaces nothing");

    // The real phone: authenticated before its session starts.
    let (mut ph, handle) = spawn_server(hooks.clone(), fast_cfg());
    let (mut hs, hello) = PhoneHandshake::start(&phone, Mode::Reconnect, pc_id, &pc_pub, None).unwrap();
    ph.send(&hello);
    let auth = hs.on_challenge(&ph.expect()).unwrap();
    ph.send(&auth);
    assert_eq!(ph.expect()[0], T_ACCEPT);
    assert_eq!(*hooks.authenticated.lock().unwrap(), vec![phone.id]);
    ph.close();
    handle.join().unwrap();
}

#[test]
fn rejects_when_user_declines() {
    let pc_id = Uuid::new_v4();
    let pc_static = random_secret_key();
    let pc_pub = public_sec1(&pc_static);
    let token = [4u8; 16];
    let hooks = Arc::new(FakeHooks::new(pc_id, pc_static));
    *hooks.token.lock().unwrap() = Some(token);
    *hooks.user_ok.lock().unwrap() = false;
    let phone = PhoneIdentity::new(Uuid::new_v4(), "P", random_secret_key());

    let (mut ph, handle) = spawn_server(hooks.clone(), fast_cfg());
    let (mut hs, hello) =
        PhoneHandshake::start(&phone, Mode::Pair, pc_id, &pc_pub, Some(token)).unwrap();
    ph.send(&hello);
    let challenge = ph.expect();
    let auth = hs.on_challenge(&challenge).unwrap();
    ph.send(&auth);
    assert_eq!(ph.expect(), pending_payload());
    assert_eq!(expect_reject(&mut ph), RejectReason::UserRejected as u8);
    ph.close();
    handle.join().unwrap();
    assert!(hooks.paired.lock().unwrap().is_empty());
    // The token is not burned by a rejected pairing.
    assert_eq!(*hooks.token.lock().unwrap(), Some(token));
}

#[test]
fn rejects_when_busy() {
    let pc_id = Uuid::new_v4();
    let pc_static = random_secret_key();
    let pc_pub = public_sec1(&pc_static);
    let token = [5u8; 16];
    let hooks = Arc::new(FakeHooks::new(pc_id, pc_static));
    *hooks.token.lock().unwrap() = Some(token);
    *hooks.decision.lock().unwrap() = Decision::Reject(RejectReason::Busy);
    let phone = PhoneIdentity::new(Uuid::new_v4(), "P", random_secret_key());

    let (mut ph, handle) = spawn_server(hooks.clone(), fast_cfg());
    let (_, hello) =
        PhoneHandshake::start(&phone, Mode::Pair, pc_id, &pc_pub, Some(token)).unwrap();
    ph.send(&hello);
    assert_eq!(expect_reject(&mut ph), RejectReason::Busy as u8);
    ph.close();
    handle.join().unwrap();
    assert!(hooks.ended.lock().unwrap().is_empty());
}

#[test]
fn tampered_data_closes_session() {
    let pc_id = Uuid::new_v4();
    let pc_static = random_secret_key();
    let pc_pub = public_sec1(&pc_static);
    let token = [6u8; 16];
    let hooks = Arc::new(FakeHooks::new(pc_id, pc_static));
    *hooks.token.lock().unwrap() = Some(token);
    let phone = PhoneIdentity::new(Uuid::new_v4(), "P", random_secret_key());

    let (mut ph, handle) = spawn_server(hooks.clone(), fast_cfg());
    let (_, mut session) = pair_phone(&mut ph, &phone, pc_id, &pc_pub, token);

    let mut frame = session.seal(&Msg::Move { dx: 1, dy: 1 });
    let idx = frame.len() - 1;
    frame[idx] ^= 0x01;
    ph.send(&frame);
    ph.close();
    handle.join().unwrap();

    let ended = hooks.ended.lock().unwrap();
    assert_eq!(ended.len(), 1);
    assert!(ended[0].1.contains("decryption failed"), "reason: {}", ended[0].1);
}

#[test]
fn wrong_counter_closes_session() {
    let pc_id = Uuid::new_v4();
    let pc_static = random_secret_key();
    let pc_pub = public_sec1(&pc_static);
    let token = [7u8; 16];
    let hooks = Arc::new(FakeHooks::new(pc_id, pc_static));
    *hooks.token.lock().unwrap() = Some(token);
    let phone = PhoneIdentity::new(Uuid::new_v4(), "P", random_secret_key());

    let (mut ph, handle) = spawn_server(hooks.clone(), fast_cfg());
    let (_, mut session) = pair_phone(&mut ph, &phone, pc_id, &pc_pub, token);

    let _skipped = session.seal(&Msg::Move { dx: 1, dy: 0 });
    let second = session.seal(&Msg::Move { dx: 2, dy: 0 });
    ph.send(&second); // counter 1 while the PC expects 0
    ph.close();
    handle.join().unwrap();

    let ended = hooks.ended.lock().unwrap();
    assert_eq!(ended.len(), 1);
    assert!(
        ended[0].1.contains("counter mismatch (got 1, expected 0)"),
        "reason: {}",
        ended[0].1
    );
}

#[test]
fn idle_link_times_out() {
    let pc_id = Uuid::new_v4();
    let pc_static = random_secret_key();
    let pc_pub = public_sec1(&pc_static);
    let token = [8u8; 16];
    let hooks = Arc::new(FakeHooks::new(pc_id, pc_static));
    *hooks.token.lock().unwrap() = Some(token);
    let phone = PhoneIdentity::new(Uuid::new_v4(), "P", random_secret_key());

    let cfg = ServeConfig {
        idle_timeout: Duration::from_millis(120),
        ..fast_cfg()
    };
    let (mut ph, handle) = spawn_server(hooks.clone(), cfg);
    let (_hs, _session) = pair_phone(&mut ph, &phone, pc_id, &pc_pub, token);

    let started = Instant::now();
    handle.join().unwrap();
    assert!(started.elapsed() < Duration::from_secs(2));
    ph.close();

    let ended = hooks.ended.lock().unwrap();
    assert_eq!(ended.len(), 1);
    assert!(ended[0].1.contains("timeout"), "reason: {}", ended[0].1);
    assert_eq!(hooks.inputs.lock().unwrap().len(), 0);
}

// ---------------------------------------------------------------------------
// protocol v1.1: latency, control messages, refused Wi-Fi attach
// ---------------------------------------------------------------------------

struct Fixture {
    pc_id: Uuid,
    pc_pub: [u8; 65],
    hooks: Arc<FakeHooks>,
    phone: PhoneIdentity,
}

/// PC with one paired phone (trusted, token burned).
fn fixture(token: [u8; 16]) -> Fixture {
    let pc_id = Uuid::new_v4();
    let pc_static = random_secret_key();
    let pc_pub = public_sec1(&pc_static);
    let hooks = Arc::new(FakeHooks::new(pc_id, pc_static));
    *hooks.token.lock().unwrap() = Some(token);
    let phone = PhoneIdentity::new(Uuid::new_v4(), "Test Phone", random_secret_key());
    Fixture {
        pc_id,
        pc_pub,
        hooks,
        phone,
    }
}

/// Phone side of a mode 2 handshake (old phone apps): `Ok(session)` or `Err(reject reason)`.
fn attach(
    ph: &mut PhoneSide,
    f: &Fixture,
    ticket: [u8; 16],
) -> Result<Session, u8> {
    let (mut hs, hello) = PhoneHandshake::start(
        &f.phone,
        Mode::WifiAttach,
        f.pc_id,
        &f.pc_pub,
        Some(ticket),
    )
    .unwrap();
    ph.send(&hello);
    let challenge = ph.expect();
    if challenge[0] == T_REJECT {
        return Err(challenge[1]);
    }
    assert_eq!(challenge[0], T_CHALLENGE);
    let auth = hs.on_challenge(&challenge).unwrap();
    ph.send(&auth);
    let accept = ph.expect();
    if accept[0] == T_REJECT {
        return Err(accept[1]);
    }
    assert_eq!(accept[0], T_ACCEPT, "attach goes straight to ACCEPT (no PENDING)");
    assert_eq!(hs.verify_accept(&accept).unwrap(), "Test PC");
    Ok(hs.into_session().unwrap())
}

#[test]
fn input_is_applied_without_waiting_for_the_poll_interval() {
    let token = [0x11u8; 16];
    let f = fixture(token);
    // A huge poll interval: a design that polls at that rate would be late.
    let cfg = ServeConfig {
        poll_interval: Duration::from_secs(1),
        ..fast_cfg()
    };
    let (mut ph, handle) = spawn_server(f.hooks.clone(), cfg);
    let (_, mut session) = pair_phone(&mut ph, &f.phone, f.pc_id, &f.pc_pub, token);

    let sent = Instant::now();
    ph.send(&session.seal(&Msg::Move { dx: 9, dy: 9 }));
    loop {
        if !f.hooks.inputs.lock().unwrap().is_empty() {
            break;
        }
        assert!(sent.elapsed() < Duration::from_millis(300), "input was delayed");
        std::thread::sleep(Duration::from_millis(1));
    }
    ph.send(&session.seal(&Msg::Bye(0)));
    ph.close();
    handle.join().unwrap();
}

#[test]
fn keepalive_and_link_mode_are_handled() {
    let token = [0x12u8; 16];
    let f = fixture(token);
    let (mut ph, handle) = spawn_server(f.hooks.clone(), fast_cfg());
    let (_, mut session) = pair_phone(&mut ph, &f.phone, f.pc_id, &f.pc_pub, token);

    ph.send(&session.seal(&Msg::Keepalive));
    ph.send(&session.seal(&Msg::LinkMode(LINK_WIFI_DIRECT)));
    ph.send(&session.seal(&Msg::Keepalive));
    ph.send(&session.seal(&Msg::Ping(5)));
    // The PONG proves the three frames before it were consumed in order.
    assert_eq!(session.open(&ph.expect()).unwrap(), Msg::Pong(5));
    assert_eq!(
        *f.hooks.link_modes.lock().unwrap(),
        vec![(f.phone.id, LINK_WIFI_DIRECT)]
    );
    assert!(f.hooks.inputs.lock().unwrap().is_empty(), "control frames are not input");

    ph.send(&session.seal(&Msg::Bye(0)));
    ph.close();
    handle.join().unwrap();
}

#[test]
fn queued_control_messages_are_sent_by_the_connection_thread() {
    let token = [0x13u8; 16];
    let f = fixture(token);
    let (mut ph, handle) = spawn_server(f.hooks.clone(), fast_cfg());
    let (_, mut session) = pair_phone(&mut ph, &f.phone, f.pc_id, &f.pc_pub, token);

    {
        let mut q = f.hooks.outbound.lock().unwrap();
        q.push(Msg::Keepalive);
        q.push(Msg::WifiUnavailable("Wi-Fi Direct is not available".into()));
    }
    assert_eq!(session.open(&ph.expect()).unwrap(), Msg::Keepalive);
    assert_eq!(
        session.open(&ph.expect()).unwrap(),
        Msg::WifiUnavailable("Wi-Fi Direct is not available".into())
    );

    ph.send(&session.seal(&Msg::Bye(0)));
    ph.close();
    handle.join().unwrap();
}

#[test]
fn silent_close_sends_no_bye() {
    let token = [0x14u8; 16];
    let f = fixture(token);
    let (mut ph, handle) = spawn_server(f.hooks.clone(), fast_cfg());
    let (_, _session) = pair_phone(&mut ph, &f.phone, f.pc_id, &f.pc_pub, token);

    *f.hooks.close.lock().unwrap() = Some(CLOSE_SILENT);
    handle.join().unwrap();
    // The PC wrote nothing after ACCEPT.
    let ended = f.hooks.ended.lock().unwrap();
    assert_eq!(ended.len(), 1);
    assert_eq!(ended[0].1, "closed by PC");
}

#[test]
fn session_end_reasons_are_exact() {
    // BYE from the phone.
    let token = [0x15u8; 16];
    let f = fixture(token);
    let (mut ph, handle) = spawn_server(f.hooks.clone(), fast_cfg());
    let (_, mut session) = pair_phone(&mut ph, &f.phone, f.pc_id, &f.pc_pub, token);
    ph.send(&session.seal(&Msg::Bye(2)));
    handle.join().unwrap();
    assert_eq!(
        f.hooks.ended.lock().unwrap()[0].1,
        "BYE 2 from phone (removed on phone)"
    );

    // Socket closed without BYE.
    let f = fixture(token);
    let (mut ph, handle) = spawn_server(f.hooks.clone(), fast_cfg());
    let (_, _session) = pair_phone(&mut ph, &f.phone, f.pc_id, &f.pc_pub, token);
    ph.close();
    handle.join().unwrap();
    assert_eq!(
        f.hooks.ended.lock().unwrap()[0].1,
        "peer closed the connection"
    );

    // PC closes with a BYE reason.
    let f = fixture(token);
    let (mut ph, handle) = spawn_server(f.hooks.clone(), fast_cfg());
    let (_, mut session) = pair_phone(&mut ph, &f.phone, f.pc_id, &f.pc_pub, token);
    *f.hooks.close.lock().unwrap() = Some(1);
    assert_eq!(session.open(&ph.expect()).unwrap(), Msg::Bye(1));
    handle.join().unwrap();
    assert!(f.hooks.ended.lock().unwrap()[0].1.contains("BYE 1"));

    // Idle timeout names the time.
    let f = fixture(token);
    let cfg = ServeConfig {
        idle_timeout: Duration::from_millis(80),
        ..fast_cfg()
    };
    let (mut ph, handle) = spawn_server(f.hooks.clone(), cfg);
    let (_, _session) = pair_phone(&mut ph, &f.phone, f.pc_id, &f.pc_pub, token);
    handle.join().unwrap();
    let why = f.hooks.ended.lock().unwrap()[0].1.clone();
    assert!(why.starts_with("timeout (no frame for"), "reason: {why}");

    // A frame that is not a DATA frame.
    let f = fixture(token);
    let (mut ph, handle) = spawn_server(f.hooks.clone(), fast_cfg());
    let (_, _session) = pair_phone(&mut ph, &f.phone, f.pc_id, &f.pc_pub, token);
    ph.send(&[0x77, 1, 2, 3]);
    handle.join().unwrap();
    let why = f.hooks.ended.lock().unwrap()[0].1.clone();
    assert!(why.starts_with("protocol error"), "reason: {why}");
}

#[test]
fn failed_handshakes_report_their_reason() {
    let f = fixture([1u8; 16]);
    // No HELLO at all.
    let cfg = ServeConfig {
        handshake_timeout: Duration::from_millis(60),
        ..fast_cfg()
    };
    let (ph, handle) = spawn_server(f.hooks.clone(), cfg);
    handle.join().unwrap();
    drop(ph);
    // Unknown phone on RECONNECT.
    let (mut ph, handle) = spawn_server(f.hooks.clone(), fast_cfg());
    let (_, hello) =
        PhoneHandshake::start(&f.phone, Mode::Reconnect, f.pc_id, &f.pc_pub, None).unwrap();
    ph.send(&hello);
    assert_eq!(expect_reject(&mut ph), 2);
    handle.join().unwrap();
    let failed = f.hooks.failed.lock().unwrap();
    assert_eq!(failed.len(), 2);
    assert!(failed[0].contains("no HELLO"), "{}", failed[0]);
    assert!(failed[1].contains("REJECT 2"), "{}", failed[1]);
}

/// Old phone apps may still try the Wi-Fi attach (mode 2): it is always refused with REJECT 8, for
/// a paired phone as well as for a stranger, and nothing of the PC state is touched.
#[test]
fn wifi_attach_is_always_refused_with_reject_8() {
    let token = [0x25u8; 16];
    let f = fixture(token);
    f.hooks.trust(f.phone.id, f.phone.public());
    let stranger = Fixture {
        phone: PhoneIdentity::new(Uuid::new_v4(), "Stranger", random_secret_key()),
        pc_id: f.pc_id,
        pc_pub: f.pc_pub,
        hooks: f.hooks.clone(),
    };
    for who in [&f, &stranger] {
        let (mut bt, h) = spawn_server(f.hooks.clone(), fast_cfg());
        assert_eq!(attach(&mut bt, who, [4u8; 16]).err(), Some(8));
        h.join().unwrap();
    }
    assert!(f.hooks.started.lock().unwrap().is_empty(), "no session started");
    assert!(f.hooks.ended.lock().unwrap().is_empty());
    let failed = f.hooks.failed.lock().unwrap();
    assert_eq!(failed.len(), 2);
    assert!(failed.iter().all(|w| w.contains("REJECT 8")), "{failed:?}");
}

/// The phone sends PING every second; the PC only gives up after 8 s without any frame.
#[test]
fn default_liveness_timeout_is_eight_seconds() {
    let cfg = ServeConfig::default();
    assert_eq!(cfg.idle_timeout, Duration::from_secs(8));
}
