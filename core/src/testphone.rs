//! Phone side reference implementation (PAIR, RECONNECT; WIFI_ATTACH only to check that it is refused).
//!
//! Enabled for the crate's own tests and for integration tests that build with
//! `--features testphone`. It mirrors what the Android app has to do.

use p256::{PublicKey, SecretKey};
use uuid::Uuid;

use crate::protocol::*;

/// Phone identity: stable across sessions.
#[derive(Clone)]
pub struct PhoneIdentity {
    pub id: Uuid,
    pub name: String,
    pub static_key: SecretKey,
}

impl PhoneIdentity {
    pub fn new(id: Uuid, name: &str, static_key: SecretKey) -> Self {
        PhoneIdentity {
            id,
            name: name.to_string(),
            static_key,
        }
    }

    pub fn public(&self) -> [u8; 65] {
        public_sec1(&self.static_key)
    }
}

/// Phone side handshake state machine.
pub struct PhoneHandshake {
    identity: PhoneIdentity,
    ephemeral: SecretKey,
    mode: Mode,
    pc_id: Uuid,
    pc_static: PublicKey,
    token: Option<[u8; 16]>,
    hello: Vec<u8>,
    keys: Option<Keys>,
    th: Option<[u8; 32]>,
}

impl PhoneHandshake {
    /// Fresh ephemeral key + nonce, HELLO payload returned to send.
    pub fn start(
        identity: &PhoneIdentity,
        mode: Mode,
        pc_id: Uuid,
        pc_static_pub: &[u8; 65],
        token: Option<[u8; 16]>,
    ) -> Result<(PhoneHandshake, Vec<u8>), ProtoError> {
        let ephemeral = random_secret_key();
        let nonce: [u8; 16] = random_bytes();
        Self::start_with(identity, mode, pc_id, pc_static_pub, token, ephemeral, nonce)
    }

    /// Deterministic variant (protocol vectors inject key + nonce).
    pub fn start_with(
        identity: &PhoneIdentity,
        mode: Mode,
        pc_id: Uuid,
        pc_static_pub: &[u8; 65],
        token: Option<[u8; 16]>,
        ephemeral: SecretKey,
        nonce_ph: [u8; 16],
    ) -> Result<(PhoneHandshake, Vec<u8>), ProtoError> {
        let pc_static = PublicKey::from_sec1_bytes(pc_static_pub)
            .map_err(|_| ProtoError::Handshake)?;
        let hello = hello_payload(
            mode,
            pc_id,
            identity.id,
            &identity.public(),
            &public_sec1(&ephemeral),
            &nonce_ph,
            &identity.name,
        );
        let hs = PhoneHandshake {
            identity: identity.clone(),
            ephemeral,
            mode,
            pc_id,
            pc_static,
            token,
            hello: hello.clone(),
            keys: None,
            th: None,
        };
        Ok((hs, hello))
    }

    /// Process CHALLENGE, derive the keys and return the AUTH payload.
    pub fn on_challenge(&mut self, challenge: &[u8]) -> Result<Vec<u8>, ProtoError> {
        if challenge.len() != 1 + 16 + 65 + 16 || challenge[0] != T_CHALLENGE {
            return Err(ProtoError::Handshake);
        }
        let mut pc_id = [0u8; 16];
        pc_id.copy_from_slice(&challenge[1..17]);
        if Uuid::from_bytes(pc_id) != self.pc_id {
            return Err(ProtoError::Handshake);
        }
        let mut eph = [0u8; 65];
        eph.copy_from_slice(&challenge[17..82]);
        let pc_eph = PublicKey::from_sec1_bytes(&eph).map_err(|_| ProtoError::Handshake)?;

        let th = sha256(&[&self.hello, challenge]);
        let dh_ee = ecdh(&self.ephemeral, &pc_eph);
        let dh_es = ecdh(&self.ephemeral, &self.pc_static);
        let dh_se = ecdh(&self.identity.static_key, &pc_eph);
        let psk: Vec<u8> = match (self.mode.has_psk(), self.token) {
            (true, Some(t)) => t.to_vec(),
            _ => Vec::new(),
        };
        let keys = derive_keys(&th, &dh_ee, &dh_es, &dh_se, &psk);
        let auth = hmac_sha256(&keys.ck_phone, &[b"phone".as_slice(), &th].concat());
        let mut payload = Vec::with_capacity(33);
        payload.push(T_AUTH);
        payload.extend_from_slice(&auth);
        self.keys = Some(keys);
        self.th = Some(th);
        Ok(payload)
    }

    /// Verify the ACCEPT tag and return the PC name.
    pub fn verify_accept(&self, payload: &[u8]) -> Result<String, ProtoError> {
        let keys = self.keys.as_ref().ok_or(ProtoError::Handshake)?;
        let th = self.th.as_ref().ok_or(ProtoError::Handshake)?;
        if payload.len() < 34 || payload[0] != T_ACCEPT {
            return Err(ProtoError::Handshake);
        }
        let expected = hmac_sha256(&keys.ck_pc, &[b"pc".as_slice(), th].concat());
        if !ct_eq(&expected, &payload[1..33]) {
            return Err(ProtoError::Handshake);
        }
        let name_len = payload[33] as usize;
        if payload.len() != 34 + name_len {
            return Err(ProtoError::Handshake);
        }
        std::str::from_utf8(&payload[34..])
            .map(|s| s.to_string())
            .map_err(|_| ProtoError::Handshake)
    }

    /// The 6 digit code both screens show.
    pub fn sas(&self) -> Result<String, ProtoError> {
        let keys = self.keys.as_ref().ok_or(ProtoError::Handshake)?;
        let th = self.th.as_ref().ok_or(ProtoError::Handshake)?;
        let mac = hmac_sha256(&keys.ck_pc, &[b"sas".as_slice(), th].concat());
        let v = u32::from_be_bytes([mac[0], mac[1], mac[2], mac[3]]) % 1_000_000;
        Ok(format!("{v:06}"))
    }

    pub fn transcript_hash(&self) -> Option<[u8; 32]> {
        self.th
    }

    /// Session keys (diagnostics / tests).
    pub fn keys(&self) -> Option<&Keys> {
        self.keys.as_ref()
    }

    /// Phone side session: seals with `k_p2c`, opens with `k_c2p`.
    pub fn into_session(self) -> Result<Session, ProtoError> {
        let keys = self.keys.ok_or(ProtoError::Handshake)?;
        Ok(Session::new(keys.k_p2c, keys.k_c2p))
    }
}
