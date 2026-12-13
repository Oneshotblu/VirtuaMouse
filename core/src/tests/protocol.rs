//! Low level protocol units: framing, messages, QR, tokens.

use std::io::{self, Read, Write};
use std::time::Duration;

use p256::SecretKey;
use uuid::Uuid;

use crate::protocol::*;

struct OneByteAtATime<'a> {
    data: &'a [u8],
}

impl Read for OneByteAtATime<'_> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if self.data.is_empty() || buf.is_empty() {
            return Ok(0);
        }
        buf[0] = self.data[0];
        self.data = &self.data[1..];
        Ok(1)
    }
}

/// Returns one byte per call, and one timeout in the middle of the frame.
struct Stutter<'a> {
    data: &'a [u8],
    calls: usize,
}

impl Read for Stutter<'_> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        self.calls += 1;
        if self.calls == 2 {
            return Err(io::Error::new(io::ErrorKind::WouldBlock, "stutter"));
        }
        if self.data.is_empty() || buf.is_empty() {
            return Ok(0);
        }
        buf[0] = self.data[0];
        self.data = &self.data[1..];
        Ok(1)
    }
}

/// Records every `write` call so a test can count them.
struct CountingWriter {
    calls: Vec<Vec<u8>>,
}

impl Write for CountingWriter {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        self.calls.push(buf.to_vec());
        Ok(buf.len())
    }
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

#[test]
fn frame_is_written_with_a_single_write() {
    let mut w = CountingWriter { calls: Vec::new() };
    write_frame(&mut w, &[1, 2, 3]).unwrap();
    assert_eq!(w.calls.len(), 1, "length and payload in one write call");
    assert_eq!(w.calls[0], vec![0, 3, 1, 2, 3]);
}

#[test]
fn frame_reader_buffered_and_read_some() {
    let mut data = Vec::new();
    write_frame(&mut data, b"one").unwrap();
    write_frame(&mut data, b"two").unwrap();
    let mut r = FrameReader::new();
    let mut src = &data[..];
    // Nothing buffered yet.
    assert_eq!(r.next_buffered().unwrap(), None);
    assert!(r.read_some(&mut src).unwrap());
    // Both frames arrived in one read: they come out without touching the stream.
    assert_eq!(r.next_buffered().unwrap(), Some(b"one".to_vec()));
    assert_eq!(r.next_buffered().unwrap(), Some(b"two".to_vec()));
    assert_eq!(r.next_buffered().unwrap(), None);
    assert!(r.read_some(&mut src).is_err(), "EOF is an error");
}

#[test]
fn frame_roundtrip_and_limits() {
    let mut out = Vec::new();
    write_frame(&mut out, &[0xaa, 0xbb]).unwrap();
    assert_eq!(out, vec![0x00, 0x02, 0xaa, 0xbb]);

    let mut r = FrameReader::new();
    let mut src = &out[..];
    assert_eq!(r.poll(&mut src).unwrap(), Some(vec![0xaa, 0xbb]));
    assert!(r.poll(&mut src).is_err(), "EOF after the frame");

    // Partial reads: first None, then the frame.
    let mut out2 = Vec::new();
    write_frame(&mut out2, b"hello").unwrap();
    let mut reader = FrameReader::new();
    let mut one = OneByteAtATime { data: &out2 };
    let mut seen = None;
    for _ in 0..out2.len() {
        if let Some(p) = reader.poll(&mut one).unwrap() {
            seen = Some(p);
            break;
        }
    }
    assert_eq!(seen, Some(b"hello".to_vec()));

    // Empty and oversized payloads are refused.
    assert!(write_frame(&mut Vec::new(), &[]).is_err());
    assert!(write_frame(&mut Vec::new(), &vec![0u8; MAX_FRAME + 1]).is_err());
}

#[test]
fn frame_reader_survives_timeouts() {
    let mut out = Vec::new();
    write_frame(&mut out, b"abc").unwrap();
    let mut stutter = Stutter {
        data: &out,
        calls: 0,
    };
    let mut reader = FrameReader::new();
    // Header byte, then a timeout, then the rest of the frame.
    assert_eq!(reader.poll(&mut stutter).unwrap(), None);
    let mut got = None;
    while got.is_none() {
        got = reader.poll(&mut stutter).unwrap();
    }
    assert_eq!(got, Some(b"abc".to_vec()));
}

#[test]
fn frame_reader_rejects_bad_length() {
    let mut reader = FrameReader::new();
    let mut bad = &[0u8, 0u8][..]; // length 0
    assert!(reader.poll(&mut bad).is_err());

    let mut reader = FrameReader::new();
    let mut bad = &[0x04, 0x01][..]; // 1025
    assert!(reader.poll(&mut bad).is_err());
}

#[test]
fn all_messages_roundtrip() {
    let msgs = vec![
        Msg::Move { dx: -5, dy: 3 },
        Msg::Button {
            button: MouseButton::Left,
            down: true,
        },
        Msg::Button {
            button: MouseButton::Right,
            down: false,
        },
        Msg::Button {
            button: MouseButton::Middle,
            down: true,
        },
        Msg::Scroll { v: 120, h: -120 },
        Msg::Zoom { delta: -240 },
        Msg::ReleaseAll,
        Msg::Ping(u64::MAX),
        Msg::Pong(1_234_567_890),
        Msg::Bye(3),
        Msg::Keepalive,
        Msg::WifiOffer {
            ssid: "DIRECT-VM-7F3A".to_string(),
            passphrase: "abcd1234efgh5678".to_string(),
            ip: [192, 168, 137, 1],
            port: 47613,
            ticket: [0xab; 16],
        },
        Msg::WifiOffer {
            ssid: String::new(),
            passphrase: String::new(),
            ip: [0, 0, 0, 0],
            port: 0,
            ticket: [0; 16],
        },
        Msg::WifiUnavailable("Not supported by this Wi-Fi adapter".to_string()),
        Msg::WifiUnavailable(String::new()),
        Msg::LinkActive(1),
        Msg::LinkMode(0),
        Msg::Unknown(0x7f),
    ];
    for m in msgs {
        assert_eq!(Msg::decode(&m.encode()).unwrap(), m);
    }

    assert_eq!(Msg::Ping(1).encode(), vec![0x30, 0, 0, 0, 0, 0, 0, 0, 1]);
    assert_eq!(
        Msg::Button {
            button: MouseButton::Left,
            down: true
        }
        .encode(),
        vec![0x21, 0, 1]
    );
    // v1.1 byte layouts.
    assert_eq!(Msg::Keepalive.encode(), vec![0x34]);
    assert_eq!(Msg::LinkActive(1).encode(), vec![0x42, 1]);
    assert_eq!(Msg::LinkMode(0).encode(), vec![0x43, 0]);
    let offer = Msg::WifiOffer {
        ssid: "AB".to_string(),
        passphrase: "xyz".to_string(),
        ip: [10, 0, 0, 1],
        port: 0x1234,
        ticket: [7; 16],
    }
    .encode();
    assert_eq!(&offer[..10], &[0x40, 2, b'A', b'B', 3, b'x', b'y', b'z', 10, 0]);
    assert_eq!(&offer[10..14], &[0, 1, 0x12, 0x34]);
    assert_eq!(&offer[14..], &[7u8; 16]);
    assert_eq!(
        Msg::WifiUnavailable("no".to_string()).encode(),
        vec![0x41, 2, b'n', b'o']
    );
    // Malformed v1.1 messages are errors, not panics.
    assert_eq!(Msg::decode(&[0x34, 0]).unwrap_err(), ProtoError::BadLength);
    assert_eq!(Msg::decode(&[0x42]).unwrap_err(), ProtoError::BadLength);
    assert_eq!(Msg::decode(&[0x40]).unwrap_err(), ProtoError::BadLength);
    assert_eq!(Msg::decode(&[0x40, 200, 1, 2]).unwrap_err(), ProtoError::BadLength);
    let mut short = offer.clone();
    short.pop();
    assert_eq!(Msg::decode(&short).unwrap_err(), ProtoError::BadLength);
    let mut bad_utf8 = offer.clone();
    bad_utf8[2] = 0xff;
    assert_eq!(Msg::decode(&bad_utf8).unwrap_err(), ProtoError::BadValue);
    assert_eq!(Msg::decode(&[0x41, 3, b'a']).unwrap_err(), ProtoError::BadLength);
    assert_eq!(Msg::decode(&[]).unwrap_err(), ProtoError::Empty);
    assert_eq!(
        Msg::decode(&[0x20, 0, 1]).unwrap_err(),
        ProtoError::BadLength
    );
    assert_eq!(
        Msg::decode(&[0x21, 9, 1]).unwrap_err(),
        ProtoError::BadValue
    );
}

#[test]
fn session_both_directions_and_strict_counters() {
    let k1 = [1u8; 32];
    let k2 = [2u8; 32];
    let mut a = Session::new(k1, k2);
    let mut b = Session::new(k2, k1);

    let f0 = a.seal(&Msg::Move { dx: 1, dy: 2 });
    assert_eq!(f0[0], T_DATA);
    assert_eq!(&f0[1..9], &[0, 0, 0, 0, 0, 0, 0, 0]);
    assert_eq!(b.open(&f0).unwrap(), Msg::Move { dx: 1, dy: 2 });
    assert_eq!(b.recv_counter(), 1);

    let f1 = a.seal(&Msg::Ping(7));
    assert_eq!(&f1[1..9], &[0, 0, 0, 0, 0, 0, 0, 1]);
    assert_eq!(b.open(&f1).unwrap(), Msg::Ping(7));

    // Replay and reordering are refused.
    assert_eq!(b.open(&f0).unwrap_err(), ProtoError::Counter);
    // Wrong key fails to decrypt (same counter, bad key).
    let mut e = Session::new(k1, k2);
    let c = e.seal(&Msg::Pong(1));
    let mut d = Session::new([9u8; 32], [9u8; 32]);
    assert!(matches!(d.open(&c), Err(ProtoError::Decrypt)));
    // A non DATA payload is refused outright.
    assert_eq!(a.open(&[0x01]).unwrap_err(), ProtoError::BadOpcode(0x01));
}

#[test]
fn hello_parse_roundtrip() {
    let pc_id = Uuid::new_v4();
    let phone_id = Uuid::new_v4();
    let phone_key = random_secret_key();
    let eph = random_secret_key();
    let nonce: [u8; 16] = [7u8; 16];
    let payload = hello_payload(
        Mode::Reconnect,
        pc_id,
        phone_id,
        &public_sec1(&phone_key),
        &public_sec1(&eph),
        &nonce,
        "Test Phone",
    );
    let hello = parse_hello(&payload).unwrap();
    assert_eq!(hello.mode, Mode::Reconnect);
    assert_eq!(hello.target_pc_id, pc_id);
    assert_eq!(hello.phone_id, phone_id);
    assert_eq!(hello.phone_static, public_sec1(&phone_key));
    assert_eq!(hello.phone_ephemeral(), &public_sec1(&eph));
    assert_eq!(hello.nonce(), &nonce);
    assert_eq!(hello.phone_name, "Test Phone");
    assert_eq!(hello.payload(), &payload[..]);

    let mut bad_version = payload.clone();
    bad_version[1] = 2;
    assert_eq!(parse_hello(&bad_version).unwrap_err(), RejectReason::Version);

    let mut bad_mode = payload.clone();
    bad_mode[2] = 9;
    assert_eq!(
        parse_hello(&bad_mode).unwrap_err(),
        RejectReason::AuthFailed
    );

    let mut truncated = payload.clone();
    truncated.pop();
    assert_eq!(
        parse_hello(&truncated).unwrap_err(),
        RejectReason::AuthFailed
    );

    assert_eq!(
        parse_hello(&[0x05, 1]).unwrap_err(),
        RejectReason::AuthFailed
    );
    assert_eq!(reject_payload(RejectReason::Busy), vec![0x05, 4]);
    assert_eq!(reject_payload(RejectReason::WifiRefused), vec![0x05, 8]);
    assert_eq!(RejectReason::from_u8(8), Some(RejectReason::WifiRefused));

    // Mode 2 (WIFI_ATTACH) is a valid mode.
    let attach = hello_payload(
        Mode::WifiAttach,
        pc_id,
        phone_id,
        &public_sec1(&phone_key),
        &public_sec1(&eph),
        &nonce,
        "Test Phone",
    );
    assert_eq!(attach[2], 2);
    assert_eq!(parse_hello(&attach).unwrap().mode, Mode::WifiAttach);
    assert_eq!(pending_payload(), vec![0x06]);
}

#[test]
fn long_phone_name_is_truncated_to_64_bytes() {
    let name = "è".repeat(40); // 80 bytes, 40 chars
    let payload = hello_payload(
        Mode::Pair,
        Uuid::new_v4(),
        Uuid::new_v4(),
        &public_sec1(&random_secret_key()),
        &public_sec1(&random_secret_key()),
        &[0u8; 16],
        &name,
    );
    let hello = parse_hello(&payload).unwrap();
    assert!(hello.phone_name.len() <= 64);
    assert_eq!(hello.phone_name, "è".repeat(32));
}

#[test]
fn qr_uri_contains_everything() {
    let pc_id = Uuid::new_v4();
    let key = random_secret_key();
    let token = PairingToken::new(Duration::from_secs(300));
    let uri = qr_uri(pc_id, "Casa di F&F", "AA:BB:CC:DD:EE:FF", &public_sec1(&key), &token);
    assert!(uri.starts_with("vmouse://pair?v=1&id="));
    assert!(uri.contains("name=Casa%20di%20F%26F"));
    assert!(uri.contains("bt=AA:BB:CC:DD:EE:FF"));
    let pk = uri.split("pk=").nth(1).unwrap().split('&').next().unwrap();
    assert_eq!(
        base64_decode(pk),
        public_sec1(&key).to_vec(),
        "pk is the SEC1 public key"
    );
    let tk = uri.split("tk=").nth(1).unwrap().split('&').next().unwrap();
    assert_eq!(base64_decode(tk), token.token.to_vec());
    let exp: u64 = uri
        .split("exp=")
        .nth(1)
        .unwrap()
        .parse()
        .expect("numeric exp");
    assert!(exp > now_unix());
    assert!(uri.contains(&format!("&exp={exp}")));
}

fn base64_decode(s: &str) -> Vec<u8> {
    use base64::prelude::{Engine as _, BASE64_URL_SAFE_NO_PAD};
    BASE64_URL_SAFE_NO_PAD.decode(s.as_bytes()).unwrap()
}

#[test]
fn pairing_token_expiry() {
    let live = PairingToken::new(Duration::from_secs(60));
    assert!(!live.expired());
    assert!(live.seconds_left() <= 60);

    let dead = PairingToken::new(Duration::ZERO);
    assert!(dead.expired());
    assert_eq!(dead.seconds_left(), 0);

    let mut old = PairingToken::new(Duration::from_secs(300));
    old.created -= Duration::from_secs(301);
    assert!(old.expired());
}

#[test]
fn ecdh_is_symmetric() {
    let a = random_secret_key();
    let b = random_secret_key();
    let pub_a = a.public_key();
    let pub_b = b.public_key();
    assert_eq!(ecdh(&a, &pub_b), ecdh(&b, &pub_a));
}

#[test]
fn secret_key_helpers() {
    let k: SecretKey = random_secret_key();
    let encoded = public_sec1(&k);
    assert_eq!(encoded[0], 0x04);
    assert_eq!(encoded.len(), 65);
    let back = p256::PublicKey::from_sec1_bytes(&encoded).unwrap();
    assert_eq!(sec1(&back), encoded);
}

/// A reader that always returns WouldBlock.
struct Silent;

impl Read for Silent {
    fn read(&mut self, _buf: &mut [u8]) -> io::Result<usize> {
        Err(io::Error::new(io::ErrorKind::TimedOut, "timeout"))
    }
}

impl Write for Silent {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        Ok(buf.len())
    }
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

#[test]
fn silent_transport_reports_timeout() {
    let mut r = FrameReader::new();
    let mut s = Silent;
    assert_eq!(r.poll(&mut s).unwrap(), None);
}

fn ql_slot(kind: u8, label: &str, icon_crc: u32) -> QlSlot {
    QlSlot { kind, label: label.to_string(), icon_crc }
}

#[test]
fn crc32_is_ieee() {
    assert_eq!(crc32(b"123456789"), 0xCBF4_3926);
    assert_eq!(crc32(b""), 0);
}

#[test]
fn quick_launch_messages_roundtrip_and_limits() {
    let mut slots = vec![ql_slot(0, "", 0); QL_SLOTS];
    slots[0] = ql_slot(1, "Notepad", 0xDEAD_BEEF);
    slots[3] = ql_slot(2, "Copy", 0);
    slots[19] = ql_slot(2, "ÄÖ".repeat(6).as_str(), 7); // exactly 24 bytes
    let msgs = vec![
        Msg::QlConfig { revision: 7, slots: slots.clone() },
        Msg::QlIcon { slot: 5, icon_crc: 9, chunk: 1, chunks: 3, data: vec![1; QL_ICON_CHUNK] },
        Msg::QlLaunch { slot: 5, revision: 7 },
        Msg::QlResult { slot: 5, ok: true, msg: "Notepad".into() },
        Msg::QlResult { slot: 5, ok: false, msg: String::new() },
        Msg::QlIconRequest { slot: 5 },
    ];
    for m in &msgs {
        let plain = m.encode();
        assert!(plain.len() <= 990, "fits one frame");
        assert_eq!(&Msg::decode(&plain).unwrap(), m);
    }
    // Exact byte layouts.
    assert_eq!(Msg::QlLaunch { slot: 5, revision: 7 }.encode(), vec![0x52, 5, 0, 0, 0, 7]);
    assert_eq!(Msg::QlIconRequest { slot: 5 }.encode(), vec![0x54, 5]);
    assert_eq!(
        Msg::QlResult { slot: 5, ok: true, msg: "ok".into() }.encode(),
        vec![0x53, 5, 1, 2, b'o', b'k']
    );

    // A short config is padded to 20 slots; long labels are cut on a char boundary.
    let cfg = Msg::QlConfig { revision: 1, slots: vec![ql_slot(1, &"é".repeat(20), 0)] }.encode();
    match Msg::decode(&cfg).unwrap() {
        Msg::QlConfig { slots, .. } => {
            assert_eq!(slots.len(), QL_SLOTS);
            assert_eq!(slots[0].label, "é".repeat(12));
            assert_eq!(slots[1], ql_slot(0, "", 0));
        }
        other => panic!("{other:?}"),
    }
    let long = Msg::QlResult { slot: 0, ok: false, msg: "x".repeat(200) }.encode();
    assert_eq!(long.len(), 4 + QL_MSG_MAX);

    // Malformed input is an error, never a panic.
    let good = msgs[0].encode();
    assert_eq!(Msg::decode(&good[..good.len() - 1]).unwrap_err(), ProtoError::BadLength);
    let mut extra = good.clone();
    extra.push(0);
    assert_eq!(Msg::decode(&extra).unwrap_err(), ProtoError::BadLength);
    let mut bad_kind = good.clone();
    bad_kind[5] = 3;
    assert_eq!(Msg::decode(&bad_kind).unwrap_err(), ProtoError::BadValue);
    assert_eq!(Msg::decode(&[0x50]).unwrap_err(), ProtoError::BadLength);
    assert_eq!(Msg::decode(&[0x52, 1, 2]).unwrap_err(), ProtoError::BadLength);
    assert_eq!(Msg::decode(&[0x51, 0, 0, 0, 0, 0, 0, 0]).unwrap_err(), ProtoError::BadValue);
    assert_eq!(Msg::decode(&[0x51, 0, 0, 0, 0, 0, 2, 2]).unwrap_err(), ProtoError::BadValue);
    assert_eq!(Msg::decode(&[0x53, 0, 2, 0]).unwrap_err(), ProtoError::BadValue);
    assert_eq!(Msg::decode(&[0x53, 0, 1, 5, b'a']).unwrap_err(), ProtoError::BadLength);
    assert_eq!(Msg::decode(&[0x54]).unwrap_err(), ProtoError::BadLength);
}

#[test]
fn window_action_codec() {
    assert_eq!(
        Msg::WindowAction { action: WINDOW_ACTION_MINIMIZE }.encode(),
        vec![0x60, 1]
    );
    assert_eq!(
        Msg::decode(&[0x60, 1]).unwrap(),
        Msg::WindowAction { action: WINDOW_ACTION_MINIMIZE }
    );
    // Any u8 is a legal action: new ones are ignored by an old PC, not a decode error.
    assert_eq!(
        Msg::decode(&[0x60, 0xfe]).unwrap(),
        Msg::WindowAction { action: 0xfe }
    );
    assert_eq!(Msg::decode(&[0x60]).unwrap_err(), ProtoError::BadLength);
    assert_eq!(Msg::decode(&[0x60, 1, 0]).unwrap_err(), ProtoError::BadLength);
}
