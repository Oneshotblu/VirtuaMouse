//! Persistent PC identity and authorized phone list.
//!
//! The P-256 static key is stored protected: the raw 32 bytes go through a
//! [`SecretProtector`] (DPAPI on Windows, XOR in tests) and only the protected
//! blob is written to disk.

use std::fs;
use std::io;
use std::path::PathBuf;

use base64::prelude::{Engine as _, BASE64_URL_SAFE_NO_PAD};
use p256::SecretKey;
use serde::{Deserialize, Serialize};
use uuid::Uuid;

use crate::protocol::{now_unix, public_sec1, random_bytes};

/// Protects / unprotects the static key bytes at rest.
pub trait SecretProtector: Send + Sync {
    fn protect(&self, d: &[u8]) -> io::Result<Vec<u8>>;
    fn unprotect(&self, d: &[u8]) -> io::Result<Vec<u8>>;
}

/// A phone the user paired with this PC.
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct AuthorizedPhone {
    pub id: Uuid,
    pub name: String,
    pub pubkey_b64: String,
    /// Unix seconds.
    pub paired_at: u64,
    /// Unix seconds of the last successful connection.
    pub last_seen: Option<u64>,
}

/// On-disk representation.
#[derive(Serialize, Deserialize)]
struct StoreFile {
    pc_id: Uuid,
    pc_name: String,
    /// base64url(no padding) of the protected static key bytes.
    key: String,
    phones: Vec<AuthorizedPhone>,
    /// Hide the window to the tray after a successful connection (default on).
    #[serde(default = "default_true")]
    tray_on_connect: bool,
}

fn default_true() -> bool {
    true
}

/// PC identity plus the authorized phones.
pub struct Store {
    pub pc_id: Uuid,
    pub pc_name: String,
    pub phones: Vec<AuthorizedPhone>,
    /// Hide the window to the tray after a successful connection.
    pub tray_on_connect: bool,
    path: PathBuf,
    key_bytes: [u8; 32],
    protector: Box<dyn SecretProtector>,
}

impl Store {
    /// Load the store, or create a fresh identity (pc_id + static key) once.
    pub fn load_or_create(
        path: PathBuf,
        default_name: &str,
        p: Box<dyn SecretProtector>,
    ) -> io::Result<Store> {
        match fs::read(&path) {
            Ok(data) => {
                let file: StoreFile = serde_json::from_slice(&data)
                    .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
                let protected = BASE64_URL_SAFE_NO_PAD
                    .decode(file.key.as_bytes())
                    .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
                let raw = p.unprotect(&protected)?;
                if raw.len() != 32 {
                    return Err(io::Error::new(
                        io::ErrorKind::InvalidData,
                        "static key is not 32 bytes",
                    ));
                }
                let mut key_bytes = [0u8; 32];
                key_bytes.copy_from_slice(&raw);
                SecretKey::from_slice(&key_bytes).map_err(|_| {
                    io::Error::new(io::ErrorKind::InvalidData, "invalid P-256 static key")
                })?;
                Ok(Store {
                    pc_id: file.pc_id,
                    pc_name: file.pc_name,
                    phones: file.phones,
                    tray_on_connect: file.tray_on_connect,
                    path,
                    key_bytes,
                    protector: p,
                })
            }
            Err(e) if e.kind() == io::ErrorKind::NotFound => {
                let store = Store {
                    pc_id: Uuid::new_v4(),
                    pc_name: default_name.to_string(),
                    phones: Vec::new(),
                    tray_on_connect: true,
                    path,
                    key_bytes: random_bytes(),
                    protector: p,
                };
                // Reject the (astronomically unlikely) invalid scalar early.
                SecretKey::from_slice(&store.key_bytes).map_err(|_| {
                    io::Error::new(io::ErrorKind::InvalidData, "invalid P-256 static key")
                })?;
                store.save()?;
                Ok(store)
            }
            Err(e) => Err(e),
        }
    }

    /// Atomic save: protected key + JSON to a temp file, then rename.
    pub fn save(&self) -> io::Result<()> {
        let protected = self.protector.protect(&self.key_bytes)?;
        let file = StoreFile {
            pc_id: self.pc_id,
            pc_name: self.pc_name.clone(),
            key: BASE64_URL_SAFE_NO_PAD.encode(protected),
            phones: self.phones.clone(),
            tray_on_connect: self.tray_on_connect,
        };
        let json = serde_json::to_vec_pretty(&file)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
        if let Some(dir) = self.path.parent() {
            if !dir.as_os_str().is_empty() {
                fs::create_dir_all(dir)?;
            }
        }
        let mut tmp_name = self
            .path
            .file_name()
            .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "store path has no file name"))?
            .to_os_string();
        tmp_name.push(".tmp");
        let tmp = self.path.with_file_name(tmp_name);
        fs::write(&tmp, &json)?;
        fs::rename(&tmp, &self.path)?;
        Ok(())
    }

    pub fn static_key(&self) -> SecretKey {
        SecretKey::from_slice(&self.key_bytes).expect("validated at load")
    }

    pub fn public_sec1(&self) -> [u8; 65] {
        public_sec1(&self.static_key())
    }

    pub fn set_name(&mut self, n: &str) {
        self.pc_name = n.to_string();
    }

    /// Add or replace the entry for this phone id.
    pub fn authorize(&mut self, id: Uuid, name: &str, pubkey: [u8; 65]) {
        let entry = AuthorizedPhone {
            id,
            name: name.to_string(),
            pubkey_b64: BASE64_URL_SAFE_NO_PAD.encode(pubkey),
            paired_at: now_unix(),
            last_seen: None,
        };
        if let Some(existing) = self.phones.iter_mut().find(|p| p.id == id) {
            *existing = entry;
        } else {
            self.phones.push(entry);
        }
    }

    /// Remove the phone; `true` if it was present.
    pub fn revoke(&mut self, id: Uuid) -> bool {
        let before = self.phones.len();
        self.phones.retain(|p| p.id != id);
        self.phones.len() != before
    }

    pub fn is_authorized(&self, id: Uuid, pubkey: &[u8; 65]) -> bool {
        match self.phones.iter().find(|p| p.id == id) {
            Some(p) => match BASE64_URL_SAFE_NO_PAD.decode(p.pubkey_b64.as_bytes()) {
                Ok(bytes) => bytes.as_slice() == pubkey,
                Err(_) => false,
            },
            None => false,
        }
    }

    pub fn touch(&mut self, id: Uuid) {
        if let Some(p) = self.phones.iter_mut().find(|p| p.id == id) {
            p.last_seen = Some(now_unix());
        }
    }

    pub fn find(&self, id: Uuid) -> Option<&AuthorizedPhone> {
        self.phones.iter().find(|p| p.id == id)
    }
}

impl std::fmt::Debug for Store {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Store")
            .field("pc_id", &self.pc_id)
            .field("pc_name", &self.pc_name)
            .field("phones", &self.phones)
            .field("path", &self.path)
            .finish_non_exhaustive()
    }
}
