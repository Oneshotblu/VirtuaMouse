//! Produces `app/android/app/src/test/resources/protocol_vectors.json`, the shared test vectors
//! that the Android JVM test replays byte for byte.

use std::path::Path;

use p256::SecretKey;
use serde_json::json;
use uuid::Uuid;

use crate::protocol::*;
use crate::testphone::PhoneIdentity;

const PHONE_STATIC: &str = "0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20";
const PHONE_EPH: &str = "2122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f40";
const PC_STATIC: &str = "4142434445464748494a4b4c4d4e4f505152535455565758595a5b5c5d5e5f60";
const PC_EPH: &str = "6162636465666768696a6b6c6d6e6f707172737475767778797a7b7c7d7e7f80";

const PHONE_ID: &str = "11111111-2222-4333-8444-555555555555";
const PC_ID: &str = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee";

const NONCE_PH: &str = "00112233445566778899aabbccddeeff";
const NONCE_PC: &str = "ffeeddccbbaa99887766554433221100";
const TOKEN: &str = "a0a1a2a3a4a5a6a7a8a9aaabacadaeaf";
/// Wi-Fi Direct ticket (protocol v1.1, handshake mode 2).
const TICKET: &str = "b0b1b2b3b4b5b6b7b8b9babbbcbdbebf";

fn sk(h: &str) -> SecretKey {
    SecretKey::from_slice(&hex::decode(h).unwrap()).unwrap()
}

fn arr<const N: usize>(h: &str) -> [u8; N] {
    let v = hex::decode(h).unwrap();
    assert_eq!(v.len(), N);
    let mut out = [0u8; N];
    out.copy_from_slice(&v);
    out
}

#[test]
fn hello_carries_ephemeral_then_static_key() {
    // Independent reference values (Python `cryptography`).
    const PHONE_STATIC_PUB: &str = "04515c3d6eb9e396b904d3feca7f54fdcd0cc1e997bf375dca515ad0a6c3b4035f4536be3a50f318fbf9a5475902a221502bef0d57e08c53b2cc0a56f17d9f9354";
    const PHONE_EPH_PUB: &str = "041f140146bfb1b251f84f4ddbe0d4cdcfd77afd984a9520e35794021f8312bb9eec995a08b1fa7704df3dcc0b50a9665263fb7711f95f9f8a449c5096e47c892b";
    const PC_STATIC_PUB: &str = "04261efbd3550cf068ef013ed7366ba32f5d6fe557b4b2abce8ade58cba168a55e1788a0b29a56a6abec4084c0c96bd3dcbca6b507f35dbea9e985708479d8bdc9";
    const PC_EPH_PUB: &str = "04bd5714b9c20400411f1e51dbff63647f05d1d70b55fc200c6cad10c2f4614dc1e5048562f731f54573c04224d973a916a59f526a8268076fc1cfa92a5f143f19";

    let phone_static_pub = public_sec1(&sk(PHONE_STATIC));
    let phone_eph_pub = public_sec1(&sk(PHONE_EPH));
    let pc_static_pub = public_sec1(&sk(PC_STATIC));
    let pc_eph_pub = public_sec1(&sk(PC_EPH));
    assert_eq!(phone_static_pub, arr::<65>(PHONE_STATIC_PUB));
    assert_eq!(phone_eph_pub, arr::<65>(PHONE_EPH_PUB));
    assert_eq!(pc_static_pub, arr::<65>(PC_STATIC_PUB));
    assert_eq!(pc_eph_pub, arr::<65>(PC_EPH_PUB));

    let identity = PhoneIdentity::new(
        Uuid::parse_str(PHONE_ID).unwrap(),
        "Test Phone",
        sk(PHONE_STATIC),
    );
    let (_, hello_pair) = crate::testphone::PhoneHandshake::start_with(
        &identity,
        Mode::Pair,
        Uuid::parse_str(PC_ID).unwrap(),
        &pc_static_pub,
        Some(arr::<16>(TOKEN)),
        sk(PHONE_EPH),
        arr::<16>(NONCE_PH),
    )
    .unwrap();

    // Spec: [type][ver][mode][pc 16][phone 16][E_ph 65][S_ph 65][nonce 16]...
    assert_eq!(&hello_pair[35..100], &phone_eph_pub[..]);
    assert_eq!(&hello_pair[100..165], &phone_static_pub[..]);

    let hello = parse_hello(&hello_pair).unwrap();
    assert_eq!(hello.phone_ephemeral(), &phone_eph_pub);
    assert_eq!(hello.phone_static, phone_static_pub);
}

#[test]
fn write_vectors() {
    let phone_static = sk(PHONE_STATIC);
    let phone_eph = sk(PHONE_EPH);
    let pc_static = sk(PC_STATIC);
    let pc_eph = sk(PC_EPH);
    let phone_id = Uuid::parse_str(PHONE_ID).unwrap();
    let pc_id = Uuid::parse_str(PC_ID).unwrap();
    let nonce_ph: [u8; 16] = arr(NONCE_PH);
    let nonce_pc: [u8; 16] = arr(NONCE_PC);
    let token: [u8; 16] = arr(TOKEN);
    let pc_pub = public_sec1(&pc_static);

    let identity = PhoneIdentity::new(phone_id, "Test Phone", phone_static.clone());

    // ---- PAIR ------------------------------------------------------------
    let (mut phone_hs, hello_pair) = crate::testphone::PhoneHandshake::start_with(
        &identity,
        Mode::Pair,
        pc_id,
        &pc_pub,
        Some(token),
        phone_eph.clone(),
        nonce_ph,
    )
    .unwrap();
    let hello = parse_hello(&hello_pair).unwrap();
    let (pc_hs, challenge) = PcHandshake::respond_with(
        pc_id,
        &pc_static,
        &hello,
        Some(token),
        &pc_eph,
        nonce_pc,
    );

    let auth = phone_hs.on_challenge(&challenge).unwrap();
    assert!(pc_hs.verify_auth(&auth), "phone and PC agree on AUTH");
    let accept = pc_hs.accept_payload("Test PC");
    assert_eq!(phone_hs.verify_accept(&accept).unwrap(), "Test PC");
    let sas = pc_hs.sas();
    assert_eq!(sas, phone_hs.sas().unwrap());
    assert_eq!(sas.len(), 6);
    assert!(sas.chars().all(|c| c.is_ascii_digit()));

    let th = *pc_hs.transcript_hash();
    let keys = pc_hs.keys().clone();
    let phone_keys = phone_hs.keys().expect("phone derived keys");
    assert_eq!(phone_keys.k_p2c, keys.k_p2c);
    assert_eq!(phone_keys.k_c2p, keys.k_c2p);
    assert_eq!(phone_keys.ck_phone, keys.ck_phone);
    assert_eq!(phone_keys.ck_pc, keys.ck_pc);

    let mut phone_session = phone_hs.into_session().unwrap();
    let move_msg = Msg::Move { dx: 5, dy: -3 };
    let button_msg = Msg::Button {
        button: MouseButton::Left,
        down: true,
    };
    let p2c_0 = phone_session.seal(&move_msg);
    let p2c_1 = phone_session.seal(&button_msg);
    // Protocol v1.1: KEEPALIVE and LINK_MODE(1) follow at counters 2 and 3.
    let keepalive_msg = Msg::Keepalive;
    let link_mode_msg = Msg::LinkMode(LINK_WIFI_DIRECT);
    let p2c_2 = phone_session.seal(&keepalive_msg);
    let p2c_3 = phone_session.seal(&link_mode_msg);

    let mut pc_session = pc_hs.into_session();
    assert_eq!(pc_session.open(&p2c_0).unwrap(), move_msg);
    assert_eq!(pc_session.open(&p2c_1).unwrap(), button_msg);
    assert_eq!(pc_session.open(&p2c_2).unwrap(), keepalive_msg);
    assert_eq!(pc_session.open(&p2c_3).unwrap(), link_mode_msg);

    let pong_msg = Msg::Pong(1_234_567_890);
    let c2p_0 = pc_session.seal(&pong_msg);
    assert_eq!(phone_session.open(&c2p_0).unwrap(), pong_msg);

    // ---- RECONNECT -------------------------------------------------------
    let (mut phone_hs2, hello_reconnect) = crate::testphone::PhoneHandshake::start_with(
        &identity,
        Mode::Reconnect,
        pc_id,
        &pc_pub,
        None,
        phone_eph.clone(),
        nonce_ph,
    )
    .unwrap();
    let hello2 = parse_hello(&hello_reconnect).unwrap();
    let (pc_hs2, challenge2) = PcHandshake::respond_with(
        pc_id,
        &pc_static,
        &hello2,
        None,
        &pc_eph,
        nonce_pc,
    );
    assert_eq!(
        challenge2, challenge,
        "CHALLENGE is the same for both modes"
    );
    let auth_reconnect = phone_hs2.on_challenge(&challenge2).unwrap();
    assert!(pc_hs2.verify_auth(&auth_reconnect));
    let th_reconnect = *pc_hs2.transcript_hash();

    assert_ne!(auth, auth_reconnect);
    assert_ne!(th, th_reconnect);

    // ---- WIFI_ATTACH (mode 2, psk = ticket) --------------------------------
    let ticket: [u8; 16] = arr(TICKET);
    let (mut phone_hs3, hello_wifi) = crate::testphone::PhoneHandshake::start_with(
        &identity,
        Mode::WifiAttach,
        pc_id,
        &pc_pub,
        Some(ticket),
        phone_eph.clone(),
        nonce_ph,
    )
    .unwrap();
    assert_eq!(hello_wifi[2], 2, "mode byte of WIFI_ATTACH");
    let hello3 = parse_hello(&hello_wifi).unwrap();
    assert_eq!(hello3.mode, Mode::WifiAttach);
    let (pc_hs3, challenge3) = PcHandshake::respond_with(
        pc_id,
        &pc_static,
        &hello3,
        Some(ticket),
        &pc_eph,
        nonce_pc,
    );
    assert_eq!(challenge3, challenge, "CHALLENGE is the same for every mode");
    let auth_wifi = phone_hs3.on_challenge(&challenge3).unwrap();
    assert!(pc_hs3.verify_auth(&auth_wifi));
    let th_wifi = *pc_hs3.transcript_hash();
    assert_ne!(auth_wifi, auth);
    assert_ne!(auth_wifi, auth_reconnect);
    assert_ne!(th_wifi, th);
    assert_ne!(th_wifi, th_reconnect);
    // The ticket is part of the keys: a different ticket gives a different AUTH.
    let (mut phone_hs4, _) = crate::testphone::PhoneHandshake::start_with(
        &identity,
        Mode::WifiAttach,
        pc_id,
        &pc_pub,
        Some([0u8; 16]),
        phone_eph.clone(),
        nonce_ph,
    )
    .unwrap();
    let bad_auth = phone_hs4.on_challenge(&challenge3).unwrap();
    assert!(!pc_hs3.verify_auth(&bad_auth), "wrong ticket must fail AUTH");

    // ---- QUICK LAUNCH (protocol v1.2) ----------------------------------------
    // Continues the PAIR session: PC -> phone counters 1.. (0 was the PONG), phone -> PC 4.. .
    let mut slots = vec![QlSlot { kind: QL_KIND_EMPTY, label: String::new(), icon_crc: 0 }; QL_SLOTS];
    slots[0] = QlSlot { kind: QL_KIND_PROGRAM, label: "Notepad".into(), icon_crc: crc32(b"notepad-icon") };
    slots[1] = QlSlot { kind: QL_KIND_KEYS, label: "Copy".into(), icon_crc: 0 };
    slots[5] = QlSlot { kind: QL_KIND_KEYS, label: "Play/Pause".into(), icon_crc: 0 };
    let ql_config = Msg::QlConfig { revision: 7, slots };
    let ql_icon = Msg::QlIcon {
        slot: 0,
        icon_crc: crc32(b"notepad-icon"),
        chunk: 0,
        chunks: 1,
        data: b"notepad-icon".to_vec(),
    };
    let ql_result = Msg::QlResult { slot: 5, ok: true, msg: "Notepad".into() };
    let ql_launch = Msg::QlLaunch { slot: 5, revision: 7 };
    let ql_request = Msg::QlIconRequest { slot: 5 };
    let ql_c2p: Vec<(&Msg, Vec<u8>)> = [&ql_config, &ql_icon, &ql_result]
        .into_iter()
        .map(|m| (m, pc_session.seal(m)))
        .collect();
    let ql_p2c: Vec<(&Msg, Vec<u8>)> = [&ql_launch, &ql_request]
        .into_iter()
        .map(|m| (m, phone_session.seal(m)))
        .collect();
    for (m, f) in &ql_c2p {
        assert_eq!(&phone_session.open(f).unwrap(), *m);
    }
    for (m, f) in &ql_p2c {
        assert_eq!(&pc_session.open(f).unwrap(), *m);
    }
    let ql_json = |list: &[(&Msg, Vec<u8>)], first: u64| -> Vec<serde_json::Value> {
        list.iter()
            .enumerate()
            .map(|(i, (m, f))| {
                json!({
                    "counter": first + i as u64,
                    "plain": hex::encode(m.encode()),
                    "frame": hex::encode(f),
                })
            })
            .collect()
    };
    let quick_launch = json!({
        "icon_crc": crc32(b"notepad-icon"),
        "data_c2p": ql_json(&ql_c2p, 1),
        "data_p2c": ql_json(&ql_p2c, 4),
    });

    // ---- json ------------------------------------------------------------
    let doc = json!({
        "phone_static_priv": PHONE_STATIC,
        "phone_eph_priv": PHONE_EPH,
        "pc_static_priv": PC_STATIC,
        "pc_eph_priv": PC_EPH,
        "phone_id": PHONE_ID,
        "pc_id": PC_ID,
        "nonce_ph": NONCE_PH,
        "nonce_pc": NONCE_PC,
        "token": TOKEN,
        "phone_name": "Test Phone",
        "pc_name": "Test PC",
        "hello_pair": hex::encode(&hello_pair),
        "challenge": hex::encode(&challenge),
        "th": hex::encode(th),
        "k_p2c": hex::encode(keys.k_p2c),
        "k_c2p": hex::encode(keys.k_c2p),
        "ck_phone": hex::encode(keys.ck_phone),
        "ck_pc": hex::encode(keys.ck_pc),
        "auth": hex::encode(&auth),
        "accept": hex::encode(&accept),
        "sas": sas,
        "data_p2c": [
            {
                "counter": 0,
                "plain": hex::encode(move_msg.encode()),
                "frame": hex::encode(&p2c_0),
            },
            {
                "counter": 1,
                "plain": hex::encode(button_msg.encode()),
                "frame": hex::encode(&p2c_1),
            }
        ],
        "data_p2c_v11": [
            {
                "counter": 2,
                "plain": hex::encode(keepalive_msg.encode()),
                "frame": hex::encode(&p2c_2),
            },
            {
                "counter": 3,
                "plain": hex::encode(link_mode_msg.encode()),
                "frame": hex::encode(&p2c_3),
            }
        ],
        "data_c2p": [
            {
                "counter": 0,
                "plain": hex::encode(pong_msg.encode()),
                "frame": hex::encode(&c2p_0),
            }
        ],
        "hello_reconnect": hex::encode(&hello_reconnect),
        "th_reconnect": hex::encode(th_reconnect),
        "auth_reconnect": hex::encode(&auth_reconnect),
        "ticket": TICKET,
        "hello_wifi": hex::encode(&hello_wifi),
        "th_wifi": hex::encode(th_wifi),
        "auth_wifi": hex::encode(&auth_wifi),
        "quick_launch": quick_launch,
    });

    let path = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../android/app/src/test/resources/protocol_vectors.json");
    if let Some(dir) = path.parent() {
        std::fs::create_dir_all(dir).expect("create android test resources");
    }
    let text = format!(
        "{}\n",
        serde_json::to_string_pretty(&doc).expect("serialize vectors")
    );
    std::fs::write(&path, text).expect("write protocol_vectors.json");

    // Reload and check the shape is what the Android test expects.
    let back: serde_json::Value =
        serde_json::from_str(&std::fs::read_to_string(&path).unwrap()).unwrap();
    for key in [
        "phone_static_priv",
        "phone_eph_priv",
        "pc_static_priv",
        "pc_eph_priv",
        "phone_id",
        "pc_id",
        "nonce_ph",
        "nonce_pc",
        "token",
        "phone_name",
        "pc_name",
        "hello_pair",
        "challenge",
        "th",
        "k_p2c",
        "k_c2p",
        "ck_phone",
        "ck_pc",
        "auth",
        "accept",
        "sas",
        "data_p2c",
        "data_c2p",
        "hello_reconnect",
        "th_reconnect",
        "auth_reconnect",
        "data_p2c_v11",
        "ticket",
        "hello_wifi",
        "th_wifi",
        "auth_wifi",
        "quick_launch",
    ] {
        assert!(back.get(key).is_some(), "missing {key}");
    }
    assert_eq!(back["data_p2c"].as_array().unwrap().len(), 2);
    assert_eq!(back["data_c2p"].as_array().unwrap().len(), 1);
    assert_eq!(back["data_p2c_v11"].as_array().unwrap().len(), 2);
    assert_eq!(back["data_p2c_v11"][0]["counter"], 2);
    assert_eq!(back["data_p2c_v11"][0]["plain"], "34");
    assert_eq!(back["data_p2c_v11"][1]["counter"], 3);
    assert_eq!(back["data_p2c_v11"][1]["plain"], "4301");
    assert_eq!(back["data_p2c"][0]["counter"], 0);
    assert_eq!(back["data_p2c"][1]["counter"], 1);
    assert_eq!(back["data_c2p"][0]["counter"], 0);
    assert_eq!(back["sas"].as_str().unwrap(), sas);
    assert_eq!(back["quick_launch"]["data_c2p"].as_array().unwrap().len(), 3);
    assert_eq!(back["quick_launch"]["data_c2p"][0]["counter"], 1);
    assert_eq!(back["quick_launch"]["data_p2c"][0]["counter"], 4);
    assert_eq!(back["quick_launch"]["data_p2c"][0]["plain"], "520500000007");
    assert_eq!(back["quick_launch"]["data_p2c"][1]["plain"], "5405");
}
