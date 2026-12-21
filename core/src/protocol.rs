//! VirtuaMouse wire protocol, version 1.
//!
//! Everything here is transport agnostic: frames are written to / read from any
//! [`std::io::Read`] / [`std::io::Write`]. See `docs/PROTOCOL.md` for the
//! binding byte level description.

use std::fmt;
use std::io::{self, Read, Write};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use aes_gcm::aead::{Aead, KeyInit, Nonce, Payload};
use aes_gcm::Aes256Gcm;
use base64::prelude::{Engine as _, BASE64_URL_SAFE_NO_PAD};
use hkdf::SimpleHkdf;
use hmac::{Mac, SimpleHmac};
use p256::{PublicKey, SecretKey};
use sha2::{Digest, Sha256};
use subtle::ConstantTimeEq;
use uuid::Uuid;

/// RFCOMM service class advertised by the PC.
pub const SERVICE_UUID: &str = "5f1c9a3e-7d42-4b8e-9c6a-2e3f4d5a6b7c";
/// Protocol version carried in HELLO.
pub const VERSION: u8 = 1;
/// Largest legal payload of a frame.
pub const MAX_FRAME: usize = 1024;
/// HKDF info string.
pub const HKDF_INFO: &[u8] = b"VirtuaMouse v1";

// Frame types (payload[0]).
pub const T_HELLO: u8 = 0x01;
pub const T_CHALLENGE: u8 = 0x02;
pub const T_AUTH: u8 = 0x03;
pub const T_ACCEPT: u8 = 0x04;
pub const T_REJECT: u8 = 0x05;
pub const T_PENDING: u8 = 0x06;
pub const T_DATA: u8 = 0x10;

// Plaintext opcodes inside DATA.
pub const OP_MOVE: u8 = 0x20;
pub const OP_BUTTON: u8 = 0x21;
pub const OP_SCROLL: u8 = 0x22;
pub const OP_ZOOM: u8 = 0x23;
pub const OP_RELEASE_ALL: u8 = 0x24;
/// v1.4, phone -> PC: UTF-8 text to type (1..=512 bytes, the rest of the payload).
pub const OP_TEXT: u8 = 0x25;
/// v1.4, phone -> PC: one key press with modifiers.
pub const OP_KEY: u8 = 0x26;
pub const OP_PING: u8 = 0x30;
pub const OP_PONG: u8 = 0x31;
pub const OP_BYE: u8 = 0x32;
// Protocol v1.1.
pub const OP_KEEPALIVE: u8 = 0x34;
pub const OP_QL_CONFIG: u8 = 0x50;
pub const OP_QL_ICON: u8 = 0x51;
pub const OP_QL_LAUNCH: u8 = 0x52;
pub const OP_QL_RESULT: u8 = 0x53;
pub const OP_QL_ICON_REQUEST: u8 = 0x54;
pub const OP_WIFI_OFFER: u8 = 0x40;
pub const OP_WIFI_UNAVAILABLE: u8 = 0x41;
pub const OP_LINK_ACTIVE: u8 = 0x42;
pub const OP_LINK_MODE: u8 = 0x43;
/// v1.3, phone -> PC: window action.
pub const OP_WINDOW_ACTION: u8 = 0x60;

/// WINDOW_ACTION body: minimize the foreground window.
pub const WINDOW_ACTION_MINIMIZE: u8 = 1;

/// `link` value for Bluetooth in LINK_ACTIVE / LINK_MODE.
pub const LINK_BLUETOOTH: u8 = 0;
/// `link` value for Wi-Fi Direct in LINK_ACTIVE / LINK_MODE.
pub const LINK_WIFI_DIRECT: u8 = 1;

const HELLO_FIXED: usize = 182;

// ---------------------------------------------------------------------------
// helpers
// ---------------------------------------------------------------------------

/// Fill a fixed size buffer with cryptographically secure random bytes.
pub fn random_bytes<const N: usize>() -> [u8; N] {
    use rand::RngExt;
    let mut out = [0u8; N];
    rand::rng().fill(&mut out[..]);
    out
}

/// Random P-256 secret key.
pub fn random_secret_key() -> SecretKey {
    loop {
        let bytes: [u8; 32] = random_bytes();
        if let Ok(k) = SecretKey::from_slice(&bytes) {
            return k;
        }
    }
}

/// SEC1 uncompressed (65 byte) encoding of a P-256 public key.
pub fn sec1(public: &PublicKey) -> [u8; 65] {
    let bytes = public.to_sec1_bytes();
    debug_assert_eq!(bytes.len(), 65);
    let mut out = [0u8; 65];
    out.copy_from_slice(&bytes);
    out
}

/// Public key of a secret key in SEC1 uncompressed form.
pub fn public_sec1(key: &SecretKey) -> [u8; 65] {
    sec1(&key.public_key())
}

/// ECDH returning the 32 byte X coordinate.
pub fn ecdh(secret: &SecretKey, public: &PublicKey) -> [u8; 32] {
    let shared = secret.diffie_hellman(public);
    let mut out = [0u8; 32];
    out.copy_from_slice(shared.raw_secret_bytes().as_slice());
    out
}

pub(crate) fn sha256(parts: &[&[u8]]) -> [u8; 32] {
    let mut h = Sha256::new();
    for p in parts {
        h.update(p);
    }
    let out = h.finalize();
    let mut r = [0u8; 32];
    r.copy_from_slice(&out);
    r
}

pub(crate) fn hmac_sha256(key: &[u8], data: &[u8]) -> [u8; 32] {
    let mut mac = <SimpleHmac<Sha256> as KeyInit>::new_from_slice(key)
        .expect("HMAC accepts keys of any length");
    mac.update(data);
    let out = mac.finalize().into_bytes();
    let mut r = [0u8; 32];
    r.copy_from_slice(&out);
    r
}

/// Constant time comparison of two byte slices.
pub(crate) fn ct_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    a.ct_eq(b).into()
}

fn truncate_utf8(s: &str, max: usize) -> &str {
    if s.len() <= max {
        return s;
    }
    let mut end = max;
    while end > 0 && !s.is_char_boundary(end) {
        end -= 1;
    }
    &s[..end]
}

/// CRC-32/IEEE (the one of zip / PNG), used as the identity of a Quick launch icon.
pub fn crc32(data: &[u8]) -> u32 {
    let mut crc = !0u32;
    for &b in data {
        crc ^= u32::from(b);
        for _ in 0..8 {
            crc = (crc >> 1) ^ (0xEDB8_8320 & 0u32.wrapping_sub(crc & 1));
        }
    }
    !crc
}

/// Number of Quick launch slots.
pub const QL_SLOTS: usize = 20;
/// Longest Quick launch label, in UTF-8 bytes.
pub const QL_LABEL_MAX: usize = 24;
/// Longest QL_RESULT message, in UTF-8 bytes.
pub const QL_MSG_MAX: usize = 80;
/// Most icon bytes in one QL_ICON frame.
pub const QL_ICON_CHUNK: usize = 900;

/// Longest TEXT message, in UTF-8 bytes.
pub const TEXT_MAX: usize = 512;

/// KEY modifier bits.
pub const KEY_MOD_CTRL: u8 = 1;
pub const KEY_MOD_SHIFT: u8 = 2;
pub const KEY_MOD_ALT: u8 = 4;
pub const KEY_MOD_WIN: u8 = 8;

/// Quick launch slot kinds in QL_CONFIG.
pub const QL_KIND_EMPTY: u8 = 0;
pub const QL_KIND_PROGRAM: u8 = 1;
pub const QL_KIND_KEYS: u8 = 2;

/// One slot of a QL_CONFIG.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct QlSlot {
    /// `QL_KIND_*`.
    pub kind: u8,
    pub label: String,
    /// CRC-32 of the icon PNG, 0 = no icon.
    pub icon_crc: u32,
}

/// Seconds since the Unix epoch, saturating at 0 for times before it.
pub fn unix_seconds(t: SystemTime) -> u64 {
    t.duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

/// Current Unix time in seconds.
pub fn now_unix() -> u64 {
    unix_seconds(SystemTime::now())
}

// ---------------------------------------------------------------------------
// framing
// ---------------------------------------------------------------------------

/// Write one frame: `u16` big endian length followed by the payload.
pub fn write_frame<W: Write>(w: &mut W, payload: &[u8]) -> io::Result<()> {
    if payload.is_empty() || payload.len() > MAX_FRAME {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "frame payload must be 1..=1024 bytes",
        ));
    }
    // ONE buffer, ONE write_all: length and payload must never be written
    // separately (a second syscall would be a second radio packet).
    let mut buf = Vec::with_capacity(2 + payload.len());
    buf.extend_from_slice(&(payload.len() as u16).to_be_bytes());
    buf.extend_from_slice(payload);
    w.write_all(&buf)?;
    w.flush()
}

/// Reassembles frames across reads; tolerates partial frames and read timeouts.
#[derive(Debug, Default)]
pub struct FrameReader {
    buf: Vec<u8>,
}

impl FrameReader {
    pub fn new() -> Self {
        Self {
            buf: Vec::with_capacity(2 * MAX_FRAME),
        }
    }

    /// Next complete payload already sitting in the buffer, without touching
    /// the stream. `Err` on an invalid length prefix.
    pub fn next_buffered(&mut self) -> io::Result<Option<Vec<u8>>> {
        if self.buf.len() < 2 {
            return Ok(None);
        }
        let len = u16::from_be_bytes([self.buf[0], self.buf[1]]) as usize;
        if len == 0 || len > MAX_FRAME {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "invalid frame length",
            ));
        }
        if self.buf.len() >= 2 + len {
            let payload = self.buf[2..2 + len].to_vec();
            self.buf.drain(..2 + len);
            return Ok(Some(payload));
        }
        Ok(None)
    }

    /// Read once from the stream into the buffer. Use it after the transport
    /// said "readable" (it then cannot block). Returns `Ok(false)` when the read
    /// would block / timed out, `Err(UnexpectedEof)` when the peer closed.
    pub fn read_some<R: Read>(&mut self, r: &mut R) -> io::Result<bool> {
        let mut tmp = [0u8; 512];
        loop {
            return match r.read(&mut tmp) {
                Ok(0) => Err(io::Error::new(
                    io::ErrorKind::UnexpectedEof,
                    "connection closed",
                )),
                Ok(n) => {
                    self.buf.extend_from_slice(&tmp[..n]);
                    Ok(true)
                }
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(e)
                    if e.kind() == io::ErrorKind::WouldBlock
                        || e.kind() == io::ErrorKind::TimedOut =>
                {
                    Ok(false)
                }
                Err(e) => Err(e),
            };
        }
    }

    /// Returns the next complete payload, `None` if more bytes are needed
    /// (`WouldBlock` / `TimedOut` from the reader), or an error on a closed or
    /// corrupt stream.
    pub fn poll<R: Read>(&mut self, r: &mut R) -> io::Result<Option<Vec<u8>>> {
        loop {
            if let Some(p) = self.next_buffered()? {
                return Ok(Some(p));
            }
            if !self.read_some(r)? {
                return Ok(None);
            }
        }
    }
}

// ---------------------------------------------------------------------------
// handshake types
// ---------------------------------------------------------------------------

#[repr(u8)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum RejectReason {
    UserRejected = 1,
    UnknownDevice = 2,
    PairingClosed = 3,
    Busy = 4,
    AuthFailed = 5,
    Version = 6,
    WrongPc = 7,
    /// Wi-Fi attach refused (bad ticket / not the active phone).
    WifiRefused = 8,
}

impl RejectReason {
    pub fn from_u8(v: u8) -> Option<Self> {
        Some(match v {
            1 => RejectReason::UserRejected,
            2 => RejectReason::UnknownDevice,
            3 => RejectReason::PairingClosed,
            4 => RejectReason::Busy,
            5 => RejectReason::AuthFailed,
            6 => RejectReason::Version,
            7 => RejectReason::WrongPc,
            8 => RejectReason::WifiRefused,
            _ => return None,
        })
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Mode {
    Pair,
    Reconnect,
    /// Protocol v1.1: attach the Wi-Fi Direct (TCP) link of an active phone;
    /// the psk is the ticket from WIFI_OFFER.
    WifiAttach,
}

impl Mode {
    pub fn as_u8(self) -> u8 {
        match self {
            Mode::Pair => 0,
            Mode::Reconnect => 1,
            Mode::WifiAttach => 2,
        }
    }

    /// Modes whose key schedule includes a 16 byte psk (token / ticket).
    pub fn has_psk(self) -> bool {
        matches!(self, Mode::Pair | Mode::WifiAttach)
    }
}

/// A parsed HELLO, keeping the raw bytes for the transcript hash.
#[derive(Clone, Debug)]
pub struct Hello {
    pub mode: Mode,
    pub target_pc_id: Uuid,
    pub phone_id: Uuid,
    pub phone_static: [u8; 65],
    pub phone_name: String,
    payload: Vec<u8>,
    ephemeral: [u8; 65],
    nonce: [u8; 16],
}

impl Hello {
    /// The HELLO payload exactly as received.
    pub fn payload(&self) -> &[u8] {
        &self.payload
    }

    /// Phone ephemeral public key, SEC1 uncompressed.
    pub fn phone_ephemeral(&self) -> &[u8; 65] {
        &self.ephemeral
    }

    /// Phone nonce.
    pub fn nonce(&self) -> &[u8; 16] {
        &self.nonce
    }
}

/// Build a HELLO payload.
#[allow(clippy::too_many_arguments)]
pub fn hello_payload(
    mode: Mode,
    target_pc_id: Uuid,
    phone_id: Uuid,
    phone_static: &[u8; 65],
    phone_ephemeral: &[u8; 65],
    nonce_ph: &[u8; 16],
    phone_name: &str,
) -> Vec<u8> {
    let name = truncate_utf8(phone_name, 64);
    let mut out = Vec::with_capacity(HELLO_FIXED + name.len());
    out.push(T_HELLO);
    out.push(VERSION);
    out.push(mode.as_u8());
    out.extend_from_slice(target_pc_id.as_bytes());
    out.extend_from_slice(phone_id.as_bytes());
    out.extend_from_slice(phone_ephemeral);
    out.extend_from_slice(phone_static);
    out.extend_from_slice(nonce_ph);
    out.push(name.len() as u8);
    out.extend_from_slice(name.as_bytes());
    out
}

/// Parse a HELLO payload. Bad version maps to [`RejectReason::Version`],
/// every other malformed input to [`RejectReason::AuthFailed`].
pub fn parse_hello(payload: &[u8]) -> Result<Hello, RejectReason> {
    if payload.len() < 2 || payload[0] != T_HELLO {
        return Err(RejectReason::AuthFailed);
    }
    if payload[1] != VERSION {
        return Err(RejectReason::Version);
    }
    if payload.len() < HELLO_FIXED {
        return Err(RejectReason::AuthFailed);
    }
    let mode = match payload[2] {
        0 => Mode::Pair,
        1 => Mode::Reconnect,
        2 => Mode::WifiAttach,
        _ => return Err(RejectReason::AuthFailed),
    };
    let mut target_pc_id = [0u8; 16];
    target_pc_id.copy_from_slice(&payload[3..19]);
    let mut phone_id = [0u8; 16];
    phone_id.copy_from_slice(&payload[19..35]);
    let mut ephemeral = [0u8; 65];
    ephemeral.copy_from_slice(&payload[35..100]);
    let mut phone_static = [0u8; 65];
    phone_static.copy_from_slice(&payload[100..165]);
    let mut nonce = [0u8; 16];
    nonce.copy_from_slice(&payload[165..181]);
    let name_len = payload[181] as usize;
    if payload.len() != HELLO_FIXED + name_len {
        return Err(RejectReason::AuthFailed);
    }
    let phone_name = std::str::from_utf8(&payload[HELLO_FIXED..])
        .map_err(|_| RejectReason::AuthFailed)?
        .to_string();
    PublicKey::from_sec1_bytes(&ephemeral).map_err(|_| RejectReason::AuthFailed)?;
    PublicKey::from_sec1_bytes(&phone_static).map_err(|_| RejectReason::AuthFailed)?;
    Ok(Hello {
        mode,
        target_pc_id: Uuid::from_bytes(target_pc_id),
        phone_id: Uuid::from_bytes(phone_id),
        phone_static,
        phone_name,
        payload: payload.to_vec(),
        ephemeral,
        nonce,
    })
}

/// REJECT payload for the given reason.
pub fn reject_payload(r: RejectReason) -> Vec<u8> {
    vec![T_REJECT, r as u8]
}

/// PENDING payload (pairing approval requested on the PC).
pub fn pending_payload() -> Vec<u8> {
    vec![T_PENDING]
}

// ---------------------------------------------------------------------------
// key schedule
// ---------------------------------------------------------------------------

/// Session keys derived from the handshake.
#[derive(Clone, Debug)]
pub struct Keys {
    pub k_p2c: [u8; 32],
    pub k_c2p: [u8; 32],
    pub ck_phone: [u8; 32],
    pub ck_pc: [u8; 32],
}

pub(crate) fn derive_keys(
    th: &[u8; 32],
    dh_ee: &[u8; 32],
    dh_es: &[u8; 32],
    dh_se: &[u8; 32],
    psk: &[u8],
) -> Keys {
    let mut ikm = Vec::with_capacity(96 + psk.len());
    ikm.extend_from_slice(dh_ee);
    ikm.extend_from_slice(dh_es);
    ikm.extend_from_slice(dh_se);
    ikm.extend_from_slice(psk);

    let hk = SimpleHkdf::<Sha256>::new(Some(th), &ikm);
    let mut okm = [0u8; 128];
    hk.expand(HKDF_INFO, &mut okm)
        .expect("128 bytes is a valid HKDF output length");

    let mut keys = Keys {
        k_p2c: [0u8; 32],
        k_c2p: [0u8; 32],
        ck_phone: [0u8; 32],
        ck_pc: [0u8; 32],
    };
    keys.k_p2c.copy_from_slice(&okm[0..32]);
    keys.k_c2p.copy_from_slice(&okm[32..64]);
    keys.ck_phone.copy_from_slice(&okm[64..96]);
    keys.ck_pc.copy_from_slice(&okm[96..128]);
    keys
}

// ---------------------------------------------------------------------------
// PC handshake state
// ---------------------------------------------------------------------------

/// PC side of the handshake: owns the ephemeral key, the transcript hash and
/// the derived keys until a session starts.
pub struct PcHandshake {
    pc_id: Uuid,
    keys: Keys,
    th: [u8; 32],
    nonce_pc: [u8; 16],
    ephemeral_pub: [u8; 65],
}

impl PcHandshake {
    /// Generate an ephemeral key and nonce; returns the CHALLENGE to send.
    pub fn respond(
        pc_id: Uuid,
        pc_static: &SecretKey,
        hello: &Hello,
        token: Option<[u8; 16]>,
    ) -> (PcHandshake, Vec<u8>) {
        let eph = random_secret_key();
        let nonce_pc: [u8; 16] = random_bytes();
        Self::respond_with(pc_id, pc_static, hello, token, &eph, nonce_pc)
    }

    /// Deterministic variant used by the protocol vectors.
    pub fn respond_with(
        pc_id: Uuid,
        pc_static: &SecretKey,
        hello: &Hello,
        token: Option<[u8; 16]>,
        ephemeral: &SecretKey,
        nonce_pc: [u8; 16],
    ) -> (PcHandshake, Vec<u8>) {
        let ephemeral_pub = public_sec1(ephemeral);
        let mut challenge = Vec::with_capacity(2 + 16 + 65 + 16);
        challenge.push(T_CHALLENGE);
        challenge.extend_from_slice(pc_id.as_bytes());
        challenge.extend_from_slice(&ephemeral_pub);
        challenge.extend_from_slice(&nonce_pc);

        let th = sha256(&[hello.payload(), &challenge]);

        let phone_eph =
            PublicKey::from_sec1_bytes(&hello.ephemeral).expect("validated in parse_hello");
        let phone_static =
            PublicKey::from_sec1_bytes(&hello.phone_static).expect("validated in parse_hello");

        let dh_ee = ecdh(ephemeral, &phone_eph);
        let dh_es = ecdh(pc_static, &phone_eph);
        let dh_se = ecdh(ephemeral, &phone_static);

        let psk: Vec<u8> = match (hello.mode.has_psk(), token) {
            (true, Some(t)) => t.to_vec(),
            _ => Vec::new(),
        };

        let keys = derive_keys(&th, &dh_ee, &dh_es, &dh_se, &psk);
        (
            PcHandshake {
                pc_id,
                keys,
                th,
                nonce_pc,
                ephemeral_pub,
            },
            challenge,
        )
    }

    pub fn pc_id(&self) -> Uuid {
        self.pc_id
    }

    pub fn nonce_pc(&self) -> &[u8; 16] {
        &self.nonce_pc
    }

    pub fn ephemeral_public(&self) -> &[u8; 65] {
        &self.ephemeral_pub
    }

    /// Transcript hash `th`.
    pub fn transcript_hash(&self) -> &[u8; 32] {
        &self.th
    }

    /// Session keys (diagnostics / tests).
    pub fn keys(&self) -> &Keys {
        &self.keys
    }

    /// Verify the phone's AUTH tag in constant time.
    pub fn verify_auth(&self, auth_payload: &[u8]) -> bool {
        if auth_payload.len() != 33 || auth_payload[0] != T_AUTH {
            return false;
        }
        let expected = hmac_sha256(&self.keys.ck_phone, &[b"phone".as_slice(), &self.th].concat());
        ct_eq(&expected, &auth_payload[1..])
    }

    /// Six digit short authentication string.
    pub fn sas(&self) -> String {
        let mac = hmac_sha256(&self.keys.ck_pc, &[b"sas".as_slice(), &self.th].concat());
        let v = u32::from_be_bytes([mac[0], mac[1], mac[2], mac[3]]) % 1_000_000;
        format!("{v:06}")
    }

    /// ACCEPT payload proving the PC owns its static key.
    pub fn accept_payload(&self, pc_name: &str) -> Vec<u8> {
        let tag = hmac_sha256(&self.keys.ck_pc, &[b"pc".as_slice(), &self.th].concat());
        let name = truncate_utf8(pc_name, 64);
        let mut out = Vec::with_capacity(34 + name.len());
        out.push(T_ACCEPT);
        out.extend_from_slice(&tag);
        out.push(name.len() as u8);
        out.extend_from_slice(name.as_bytes());
        out
    }

    /// PC side session: seals with `k_c2p`, opens with `k_p2c`.
    pub fn into_session(self) -> Session {
        Session::new(self.keys.k_c2p, self.keys.k_p2c)
    }
}

// ---------------------------------------------------------------------------
// messages
// ---------------------------------------------------------------------------

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum MouseButton {
    Left,
    Right,
    Middle,
}

impl MouseButton {
    pub fn as_u8(self) -> u8 {
        match self {
            MouseButton::Left => 0,
            MouseButton::Right => 1,
            MouseButton::Middle => 2,
        }
    }

    pub fn from_u8(v: u8) -> Option<Self> {
        Some(match v {
            0 => MouseButton::Left,
            1 => MouseButton::Right,
            2 => MouseButton::Middle,
            _ => return None,
        })
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Msg {
    Move { dx: i16, dy: i16 },
    Button { button: MouseButton, down: bool },
    Scroll { v: i16, h: i16 },
    Zoom { delta: i16 },
    ReleaseAll,
    /// v1.4, phone -> PC: text to type (`TEXT_MAX` UTF-8 bytes at most).
    Text(String),
    /// v1.4, phone -> PC: one key press; `mods` is a mask of `KEY_MOD_*`.
    Key { mods: u8, vk: u8 },
    Ping(u64),
    Pong(u64),
    Bye(u8),
    /// v1.1, phone -> PC: keeps the Bluetooth link out of sniff mode.
    Keepalive,
    /// v1.1, PC -> phone: Wi-Fi Direct group is up, join it and attach.
    WifiOffer {
        ssid: String,
        passphrase: String,
        ip: [u8; 4],
        port: u16,
        ticket: [u8; 16],
    },
    /// v1.1, PC -> phone: Wi-Fi Direct is not possible, stay on Bluetooth.
    WifiUnavailable(String),
    /// v1.1, PC -> phone: link that carries input now (0 Bluetooth, 1 Wi-Fi Direct).
    LinkActive(u8),
    /// v1.1, both ways: the connection type changed on the sender's side.
    LinkMode(u8),
    /// v1.2, PC -> phone: the 20 Quick launch slots (`slots` is padded / cut to 20 when encoded).
    QlConfig { revision: u32, slots: Vec<QlSlot> },
    /// v1.2, PC -> phone: chunk `chunk` of `chunks` of the icon PNG of `slot`.
    QlIcon { slot: u8, icon_crc: u32, chunk: u8, chunks: u8, data: Vec<u8> },
    /// v1.2, phone -> PC: run slot `slot` of configuration `revision`.
    QlLaunch { slot: u8, revision: u32 },
    /// v1.2, PC -> phone: result of a launch.
    QlResult { slot: u8, ok: bool, msg: String },
    /// v1.2, phone -> PC: send the icon of `slot`.
    QlIconRequest { slot: u8 },
    /// v1.3, phone -> PC: run one fixed window action (`WINDOW_ACTION_*`).
    WindowAction { action: u8 },
    Unknown(u8),
}

impl Msg {
    pub fn encode(&self) -> Vec<u8> {
        match *self {
            Msg::Move { dx, dy } => {
                let mut v = Vec::with_capacity(5);
                v.push(OP_MOVE);
                v.extend_from_slice(&dx.to_be_bytes());
                v.extend_from_slice(&dy.to_be_bytes());
                v
            }
            Msg::Button { button, down } => {
                vec![OP_BUTTON, button.as_u8(), u8::from(down)]
            }
            Msg::Scroll { v, h } => {
                let mut out = Vec::with_capacity(5);
                out.push(OP_SCROLL);
                out.extend_from_slice(&v.to_be_bytes());
                out.extend_from_slice(&h.to_be_bytes());
                out
            }
            Msg::Zoom { delta } => {
                let mut out = Vec::with_capacity(3);
                out.push(OP_ZOOM);
                out.extend_from_slice(&delta.to_be_bytes());
                out
            }
            Msg::ReleaseAll => vec![OP_RELEASE_ALL],
            Msg::Text(ref text) => {
                let text = truncate_utf8(text, TEXT_MAX);
                let mut out = Vec::with_capacity(1 + text.len());
                out.push(OP_TEXT);
                out.extend_from_slice(text.as_bytes());
                out
            }
            Msg::Key { mods, vk } => vec![OP_KEY, mods, vk],
            Msg::Ping(t) => {
                let mut out = Vec::with_capacity(9);
                out.push(OP_PING);
                out.extend_from_slice(&t.to_be_bytes());
                out
            }
            Msg::Pong(t) => {
                let mut out = Vec::with_capacity(9);
                out.push(OP_PONG);
                out.extend_from_slice(&t.to_be_bytes());
                out
            }
            Msg::Bye(r) => vec![OP_BYE, r],
            Msg::Keepalive => vec![OP_KEEPALIVE],
            Msg::WifiOffer {
                ref ssid,
                ref passphrase,
                ip,
                port,
                ticket,
            } => {
                let ssid = truncate_utf8(ssid, 255);
                let pass = truncate_utf8(passphrase, 255);
                let mut out = Vec::with_capacity(1 + 1 + ssid.len() + 1 + pass.len() + 4 + 2 + 16);
                out.push(OP_WIFI_OFFER);
                out.push(ssid.len() as u8);
                out.extend_from_slice(ssid.as_bytes());
                out.push(pass.len() as u8);
                out.extend_from_slice(pass.as_bytes());
                out.extend_from_slice(&ip);
                out.extend_from_slice(&port.to_be_bytes());
                out.extend_from_slice(&ticket);
                out
            }
            Msg::WifiUnavailable(ref reason) => {
                let reason = truncate_utf8(reason, 255);
                let mut out = Vec::with_capacity(2 + reason.len());
                out.push(OP_WIFI_UNAVAILABLE);
                out.push(reason.len() as u8);
                out.extend_from_slice(reason.as_bytes());
                out
            }
            Msg::LinkActive(l) => vec![OP_LINK_ACTIVE, l],
            Msg::LinkMode(l) => vec![OP_LINK_MODE, l],
            Msg::QlConfig { revision, ref slots } => {
                let mut out = vec![OP_QL_CONFIG];
                out.extend_from_slice(&revision.to_be_bytes());
                let empty = QlSlot { kind: QL_KIND_EMPTY, label: String::new(), icon_crc: 0 };
                for i in 0..QL_SLOTS {
                    let s = slots.get(i).unwrap_or(&empty);
                    let label = truncate_utf8(&s.label, QL_LABEL_MAX);
                    out.push(s.kind);
                    out.push(label.len() as u8);
                    out.extend_from_slice(label.as_bytes());
                    out.extend_from_slice(&s.icon_crc.to_be_bytes());
                }
                out
            }
            Msg::QlIcon { slot, icon_crc, chunk, chunks, ref data } => {
                let data = &data[..data.len().min(QL_ICON_CHUNK)];
                let mut out = vec![OP_QL_ICON, slot];
                out.extend_from_slice(&icon_crc.to_be_bytes());
                out.extend_from_slice(&[chunk, chunks]);
                out.extend_from_slice(data);
                out
            }
            Msg::QlLaunch { slot, revision } => {
                let mut out = vec![OP_QL_LAUNCH, slot];
                out.extend_from_slice(&revision.to_be_bytes());
                out
            }
            Msg::QlResult { slot, ok, ref msg } => {
                let msg = truncate_utf8(msg, QL_MSG_MAX);
                let mut out = vec![OP_QL_RESULT, slot, u8::from(ok), msg.len() as u8];
                out.extend_from_slice(msg.as_bytes());
                out
            }
            Msg::QlIconRequest { slot } => vec![OP_QL_ICON_REQUEST, slot],
            Msg::WindowAction { action } => vec![OP_WINDOW_ACTION, action],
            Msg::Unknown(op) => vec![op],
        }
    }

    pub fn decode(b: &[u8]) -> Result<Msg, ProtoError> {
        let op = *b.first().ok_or(ProtoError::Empty)?;
        let exact = |n: usize| -> Result<(), ProtoError> {
            if b.len() == n {
                Ok(())
            } else {
                Err(ProtoError::BadLength)
            }
        };
        let i16_at = |pos: usize| -> i16 {
            i16::from_be_bytes([b[pos], b[pos + 1]])
        };
        Ok(match op {
            OP_MOVE => {
                exact(5)?;
                Msg::Move {
                    dx: i16_at(1),
                    dy: i16_at(3),
                }
            }
            OP_BUTTON => {
                exact(3)?;
                let button = MouseButton::from_u8(b[1]).ok_or(ProtoError::BadValue)?;
                let down = match b[2] {
                    0 => false,
                    1 => true,
                    _ => return Err(ProtoError::BadValue),
                };
                Msg::Button { button, down }
            }
            OP_SCROLL => {
                exact(5)?;
                Msg::Scroll {
                    v: i16_at(1),
                    h: i16_at(3),
                }
            }
            OP_ZOOM => {
                exact(3)?;
                Msg::Zoom { delta: i16_at(1) }
            }
            OP_RELEASE_ALL => {
                exact(1)?;
                Msg::ReleaseAll
            }
            OP_TEXT => {
                if b.len() < 2 || b.len() > 1 + TEXT_MAX {
                    return Err(ProtoError::BadLength);
                }
                Msg::Text(
                    std::str::from_utf8(&b[1..])
                        .map_err(|_| ProtoError::BadValue)?
                        .to_string(),
                )
            }
            OP_KEY => {
                exact(3)?;
                if b[1] & !(KEY_MOD_CTRL | KEY_MOD_SHIFT | KEY_MOD_ALT | KEY_MOD_WIN) != 0 || b[2] == 0
                {
                    return Err(ProtoError::BadValue);
                }
                Msg::Key { mods: b[1], vk: b[2] }
            }
            OP_PING => {
                exact(9)?;
                let mut t = [0u8; 8];
                t.copy_from_slice(&b[1..9]);
                Msg::Ping(u64::from_be_bytes(t))
            }
            OP_PONG => {
                exact(9)?;
                let mut t = [0u8; 8];
                t.copy_from_slice(&b[1..9]);
                Msg::Pong(u64::from_be_bytes(t))
            }
            OP_BYE => {
                exact(2)?;
                Msg::Bye(b[1])
            }
            OP_KEEPALIVE => {
                exact(1)?;
                Msg::Keepalive
            }
            OP_WIFI_OFFER => {
                // [op][ssid_len][ssid][pass_len][pass][ip 4][port 2][ticket 16]
                let ssid_len = *b.get(1).ok_or(ProtoError::BadLength)? as usize;
                let pass_at = 2 + ssid_len;
                let pass_len = *b.get(pass_at).ok_or(ProtoError::BadLength)? as usize;
                let ip_at = pass_at + 1 + pass_len;
                if b.len() != ip_at + 4 + 2 + 16 {
                    return Err(ProtoError::BadLength);
                }
                let ssid = std::str::from_utf8(&b[2..pass_at])
                    .map_err(|_| ProtoError::BadValue)?
                    .to_string();
                let passphrase = std::str::from_utf8(&b[pass_at + 1..ip_at])
                    .map_err(|_| ProtoError::BadValue)?
                    .to_string();
                let mut ip = [0u8; 4];
                ip.copy_from_slice(&b[ip_at..ip_at + 4]);
                let port = u16::from_be_bytes([b[ip_at + 4], b[ip_at + 5]]);
                let mut ticket = [0u8; 16];
                ticket.copy_from_slice(&b[ip_at + 6..ip_at + 22]);
                Msg::WifiOffer {
                    ssid,
                    passphrase,
                    ip,
                    port,
                    ticket,
                }
            }
            OP_WIFI_UNAVAILABLE => {
                let len = *b.get(1).ok_or(ProtoError::BadLength)? as usize;
                if b.len() != 2 + len {
                    return Err(ProtoError::BadLength);
                }
                Msg::WifiUnavailable(
                    std::str::from_utf8(&b[2..])
                        .map_err(|_| ProtoError::BadValue)?
                        .to_string(),
                )
            }
            OP_LINK_ACTIVE => {
                exact(2)?;
                Msg::LinkActive(b[1])
            }
            OP_LINK_MODE => {
                exact(2)?;
                Msg::LinkMode(b[1])
            }
            OP_QL_CONFIG => {
                // [op][revision 4] then 20 x [kind][label_len][label][icon_crc 4]
                if b.len() < 5 {
                    return Err(ProtoError::BadLength);
                }
                let revision = u32::from_be_bytes([b[1], b[2], b[3], b[4]]);
                let mut at = 5;
                let mut slots = Vec::with_capacity(QL_SLOTS);
                for _ in 0..QL_SLOTS {
                    let kind = *b.get(at).ok_or(ProtoError::BadLength)?;
                    let len = *b.get(at + 1).ok_or(ProtoError::BadLength)? as usize;
                    let end = at + 2 + len + 4;
                    if end > b.len() {
                        return Err(ProtoError::BadLength);
                    }
                    if kind > QL_KIND_KEYS || len > QL_LABEL_MAX {
                        return Err(ProtoError::BadValue);
                    }
                    let label = std::str::from_utf8(&b[at + 2..at + 2 + len])
                        .map_err(|_| ProtoError::BadValue)?
                        .to_string();
                    let c = &b[end - 4..end];
                    let icon_crc = u32::from_be_bytes([c[0], c[1], c[2], c[3]]);
                    slots.push(QlSlot { kind, label, icon_crc });
                    at = end;
                }
                if at != b.len() {
                    return Err(ProtoError::BadLength);
                }
                Msg::QlConfig { revision, slots }
            }
            OP_QL_ICON => {
                // [op][slot][crc 4][chunk][chunks][data <= 900]
                if b.len() < 8 || b.len() > 8 + QL_ICON_CHUNK {
                    return Err(ProtoError::BadLength);
                }
                let (chunk, chunks) = (b[6], b[7]);
                if chunks == 0 || chunk >= chunks {
                    return Err(ProtoError::BadValue);
                }
                Msg::QlIcon {
                    slot: b[1],
                    icon_crc: u32::from_be_bytes([b[2], b[3], b[4], b[5]]),
                    chunk,
                    chunks,
                    data: b[8..].to_vec(),
                }
            }
            OP_QL_LAUNCH => {
                exact(6)?;
                Msg::QlLaunch {
                    slot: b[1],
                    revision: u32::from_be_bytes([b[2], b[3], b[4], b[5]]),
                }
            }
            OP_QL_RESULT => {
                let len = *b.get(3).ok_or(ProtoError::BadLength)? as usize;
                if b.len() != 4 + len {
                    return Err(ProtoError::BadLength);
                }
                if len > QL_MSG_MAX || b[2] > 1 {
                    return Err(ProtoError::BadValue);
                }
                Msg::QlResult {
                    slot: b[1],
                    ok: b[2] == 1,
                    msg: std::str::from_utf8(&b[4..])
                        .map_err(|_| ProtoError::BadValue)?
                        .to_string(),
                }
            }
            OP_QL_ICON_REQUEST => {
                exact(2)?;
                Msg::QlIconRequest { slot: b[1] }
            }
            OP_WINDOW_ACTION => {
                exact(2)?;
                Msg::WindowAction { action: b[1] }
            }
            other => Msg::Unknown(other),
        })
    }
}

/// Protocol / session error.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum ProtoError {
    /// Empty plaintext.
    Empty,
    /// Message shorter or longer than its opcode allows.
    BadLength,
    /// A field held an illegal value.
    BadValue,
    /// Unexpected opcode where a specific one was required.
    BadOpcode(u8),
    /// AEAD authentication failure.
    Decrypt,
    /// Replay / reordering: unexpected counter.
    Counter,
    /// Truncated or malformed handshake message.
    Handshake,
}

impl fmt::Display for ProtoError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            ProtoError::Empty => write!(f, "empty message"),
            ProtoError::BadLength => write!(f, "bad message length"),
            ProtoError::BadValue => write!(f, "bad field value"),
            ProtoError::BadOpcode(op) => write!(f, "unexpected opcode 0x{op:02x}"),
            ProtoError::Decrypt => write!(f, "decryption failed"),
            ProtoError::Counter => write!(f, "unexpected counter"),
            ProtoError::Handshake => write!(f, "malformed handshake message"),
        }
    }
}

impl std::error::Error for ProtoError {}

// ---------------------------------------------------------------------------
// encrypted session
// ---------------------------------------------------------------------------

/// One direction of the encrypted session with strict counters.
pub struct Session {
    seal: Aes256Gcm,
    open: Aes256Gcm,
    send_counter: u64,
    recv_counter: u64,
}

impl Session {
    pub fn new(seal_key: [u8; 32], open_key: [u8; 32]) -> Self {
        Session {
            seal: Aes256Gcm::new_from_slice(&seal_key).expect("32 byte AES-256 key"),
            open: Aes256Gcm::new_from_slice(&open_key).expect("32 byte AES-256 key"),
            send_counter: 0,
            recv_counter: 0,
        }
    }

    pub fn send_counter(&self) -> u64 {
        self.send_counter
    }

    pub fn recv_counter(&self) -> u64 {
        self.recv_counter
    }

    fn nonce(counter: u64) -> Nonce<Aes256Gcm> {
        let mut n = [0u8; 12];
        n[4..].copy_from_slice(&counter.to_be_bytes());
        Nonce::<Aes256Gcm>::from(n)
    }

    /// Encrypt one message into a DATA payload.
    pub fn seal(&mut self, m: &Msg) -> Vec<u8> {
        let plain = m.encode();
        let counter = self.send_counter;
        let ciphertext = self
            .seal
            .encrypt(
                &Self::nonce(counter),
                Payload {
                    msg: &plain,
                    aad: &[T_DATA],
                },
            )
            .expect("AES-GCM encryption cannot fail for valid sizes");
        let mut out = Vec::with_capacity(9 + ciphertext.len());
        out.push(T_DATA);
        out.extend_from_slice(&counter.to_be_bytes());
        out.extend_from_slice(&ciphertext);
        self.send_counter = counter.wrapping_add(1);
        out
    }

    /// Decrypt one DATA payload, enforcing the exact expected counter.
    pub fn open(&mut self, payload: &[u8]) -> Result<Msg, ProtoError> {
        let op = *payload.first().ok_or(ProtoError::Empty)?;
        if op != T_DATA {
            return Err(ProtoError::BadOpcode(op));
        }
        if payload.len() < 1 + 8 + 16 {
            return Err(ProtoError::BadLength);
        }
        let mut ctr = [0u8; 8];
        ctr.copy_from_slice(&payload[1..9]);
        let counter = u64::from_be_bytes(ctr);
        if counter != self.recv_counter {
            return Err(ProtoError::Counter);
        }
        let plain = self
            .open
            .decrypt(
                &Self::nonce(counter),
                Payload {
                    msg: &payload[9..],
                    aad: &[T_DATA],
                },
            )
            .map_err(|_| ProtoError::Decrypt)?;
        self.recv_counter = counter.checked_add(1).ok_or(ProtoError::Counter)?;
        Msg::decode(&plain)
    }
}

// ---------------------------------------------------------------------------
// pairing token + QR
// ---------------------------------------------------------------------------

/// Single use, short lived pairing token.
#[derive(Clone, Debug)]
pub struct PairingToken {
    pub token: [u8; 16],
    pub created: SystemTime,
    pub lifetime: Duration,
}

impl PairingToken {
    pub fn new(lifetime: Duration) -> Self {
        PairingToken {
            token: random_bytes(),
            created: SystemTime::now(),
            lifetime,
        }
    }

    pub fn expired(&self) -> bool {
        match self.created.elapsed() {
            Ok(age) => age >= self.lifetime,
            Err(_) => false,
        }
    }

    pub fn seconds_left(&self) -> u64 {
        self.lifetime
            .saturating_sub(self.created.elapsed().unwrap_or_default())
            .as_secs()
    }

    pub fn expires_at(&self) -> u64 {
        unix_seconds(self.created + self.lifetime)
    }
}

fn percent_encode(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for b in s.as_bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'.' | b'_' | b'~' => {
                out.push(*b as char)
            }
            _ => out.push_str(&format!("%{b:02X}")),
        }
    }
    out
}

/// The pairing QR text shown by the PC.
pub fn qr_uri(
    pc_id: Uuid,
    pc_name: &str,
    bt_address: &str,
    pc_public_sec1: &[u8; 65],
    t: &PairingToken,
) -> String {
    format!(
        "vmouse://pair?v={}&id={}&name={}&bt={}&pk={}&tk={}&exp={}",
        VERSION,
        pc_id,
        percent_encode(pc_name),
        bt_address,
        BASE64_URL_SAFE_NO_PAD.encode(pc_public_sec1),
        BASE64_URL_SAFE_NO_PAD.encode(t.token),
        t.expires_at()
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn text_and_key_roundtrip() {
        for m in [
            Msg::Text("Ciao, mondo! è\n".to_string()),
            Msg::Text("a".repeat(TEXT_MAX)),
            Msg::Key { mods: 0, vk: 0x41 },
            Msg::Key { mods: KEY_MOD_CTRL | KEY_MOD_SHIFT | KEY_MOD_ALT | KEY_MOD_WIN, vk: 0x7B },
        ] {
            assert_eq!(Msg::decode(&m.encode()).unwrap(), m);
        }
        assert_eq!(Msg::Text("hi".into()).encode(), vec![OP_TEXT, b'h', b'i']);
        assert_eq!(Msg::Key { mods: 1, vk: 0x43 }.encode(), vec![OP_KEY, 1, 0x43]);
    }

    #[test]
    fn text_and_key_reject_bad_payloads() {
        // TEXT: empty, too long, invalid UTF-8.
        assert_eq!(Msg::decode(&[OP_TEXT]), Err(ProtoError::BadLength));
        let mut long = vec![OP_TEXT];
        long.extend(std::iter::repeat_n(b'a', TEXT_MAX + 1));
        assert_eq!(Msg::decode(&long), Err(ProtoError::BadLength));
        assert_eq!(Msg::decode(&[OP_TEXT, 0xFF, 0xFE]), Err(ProtoError::BadValue));

        // KEY: wrong length, unknown modifier bits, vk 0.
        assert_eq!(Msg::decode(&[OP_KEY, 0]), Err(ProtoError::BadLength));
        assert_eq!(Msg::decode(&[OP_KEY, 0, 0x41, 0]), Err(ProtoError::BadLength));
        assert_eq!(Msg::decode(&[OP_KEY, 0x10, 0x41]), Err(ProtoError::BadValue));
        assert_eq!(Msg::decode(&[OP_KEY, 0x01, 0x00]), Err(ProtoError::BadValue));
        assert_eq!(Msg::decode(&[OP_KEY, 0x0F, 0x41]), Ok(Msg::Key { mods: 0x0F, vk: 0x41 }));
    }
}
