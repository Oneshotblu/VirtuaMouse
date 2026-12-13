//! Store round-trip with a fake (XOR) protector.

use std::io;
use std::path::PathBuf;

use uuid::Uuid;

use crate::protocol::{public_sec1, random_secret_key};
use crate::store::{SecretProtector, Store};

const XOR: u8 = 0x5a;

struct XorProtector;

impl SecretProtector for XorProtector {
    fn protect(&self, d: &[u8]) -> io::Result<Vec<u8>> {
        Ok(d.iter().map(|b| b ^ XOR).collect())
    }
    fn unprotect(&self, d: &[u8]) -> io::Result<Vec<u8>> {
        Ok(d.iter().map(|b| b ^ XOR).collect())
    }
}

fn temp_path() -> PathBuf {
    std::env::temp_dir().join(format!("vm-core-store-{}.json", Uuid::new_v4()))
}

#[test]
fn store_roundtrip() {
    let path = temp_path();
    let mut store = Store::load_or_create(path.clone(), "Test PC", Box::new(XorProtector)).unwrap();
    assert_eq!(store.pc_name, "Test PC");
    assert!(store.phones.is_empty());
    let pc_id = store.pc_id;
    let key = store.static_key();
    let pubkey = store.public_sec1();
    assert_eq!(pubkey, public_sec1(&key));

    store.set_name("Casa");
    let phone_id = Uuid::new_v4();
    let phone_key = random_secret_key();
    let phone_pub = public_sec1(&phone_key);
    store.authorize(phone_id, "Test Phone", phone_pub);
    assert!(store.is_authorized(phone_id, &phone_pub));
    assert!(!store.is_authorized(phone_id, &public_sec1(&random_secret_key())));
    assert!(!store.is_authorized(Uuid::new_v4(), &phone_pub));
    store.touch(phone_id);
    assert!(store.find(phone_id).unwrap().last_seen.is_some());
    store.save().unwrap();

    // The key on disk is protected, never raw.
    let raw = std::fs::read_to_string(&path).unwrap();
    assert!(!raw.contains(&hex::encode(key.to_bytes().as_slice())));

    let reloaded = Store::load_or_create(path.clone(), "ignored", Box::new(XorProtector)).unwrap();
    assert_eq!(reloaded.pc_id, pc_id, "pc_id is stable");
    assert_eq!(reloaded.pc_name, "Casa");
    assert_eq!(reloaded.public_sec1(), pubkey, "static key is stable");
    assert_eq!(reloaded.phones.len(), 1);
    let entry = &reloaded.phones[0];
    assert_eq!(entry.id, phone_id);
    assert_eq!(entry.name, "Test Phone");
    assert!(entry.last_seen.is_some());
    assert!(reloaded.is_authorized(phone_id, &phone_pub));

    // Re-pairing replaces the entry.
    let mut reloaded = reloaded;
    let new_phone_key = random_secret_key();
    let new_pub = public_sec1(&new_phone_key);
    reloaded.authorize(phone_id, "Test Phone 2", new_pub);
    assert_eq!(reloaded.phones.len(), 1);
    assert_eq!(reloaded.phones[0].name, "Test Phone 2");
    assert!(reloaded.is_authorized(phone_id, &new_pub));
    assert!(!reloaded.is_authorized(phone_id, &phone_pub));

    assert!(reloaded.revoke(phone_id));
    assert!(!reloaded.revoke(phone_id));
    assert!(reloaded.phones.is_empty());
    reloaded.save().unwrap();

    let after = Store::load_or_create(path.clone(), "x", Box::new(XorProtector)).unwrap();
    assert!(after.phones.is_empty());

    let _ = std::fs::remove_file(&path);
}

#[test]
fn store_creates_missing_directories_and_rejects_garbage() {
    let dir = std::env::temp_dir().join(format!("vm-core-store-dir-{}", Uuid::new_v4()));
    let path = dir.join("nested").join("store.json");
    let mut store = Store::load_or_create(path.clone(), "PC", Box::new(XorProtector)).unwrap();
    store.authorize(Uuid::new_v4(), "P", public_sec1(&random_secret_key()));
    store.save().unwrap();
    assert!(path.exists());

    std::fs::write(&path, b"not json").unwrap();
    let err = Store::load_or_create(path.clone(), "PC", Box::new(XorProtector));
    assert!(err.is_err());

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn store_persists_tray_setting_and_ignores_the_old_wifi_direct_one() {
    let path = temp_path();
    let mut store = Store::load_or_create(path.clone(), "PC", Box::new(XorProtector)).unwrap();
    // Default: hide to tray after connecting.
    assert!(store.tray_on_connect);
    store.tray_on_connect = false;
    store.save().unwrap();

    let back = Store::load_or_create(path.clone(), "x", Box::new(XorProtector)).unwrap();
    assert!(!back.tray_on_connect);
    let id = back.pc_id;

    // A config written before the tray setting existed still loads with the default.
    let text = std::fs::read_to_string(&path).unwrap();
    let mut v: serde_json::Value = serde_json::from_str(&text).unwrap();
    assert!(v.get("wifi_direct").is_none(), "the Wi-Fi Direct setting is no longer written");
    v.as_object_mut().unwrap().remove("tray_on_connect");
    // A config from a version that still had the Wi-Fi Direct setting loads too, identity intact.
    v.as_object_mut().unwrap().insert("wifi_direct".into(), serde_json::Value::Bool(true));
    std::fs::write(&path, serde_json::to_vec(&v).unwrap()).unwrap();
    let old = Store::load_or_create(path.clone(), "x", Box::new(XorProtector)).unwrap();
    assert!(old.tray_on_connect);
    assert_eq!(old.pc_id, id);

    let _ = std::fs::remove_file(&path);
}
