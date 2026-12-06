//! Application-layer device authentication (doc 02): even on the tailnet,
//! every API call needs the token of the one paired phone.
//!
//! Setup and pairing (`/v1/setup`, `/v1/pair`) create a random token,
//! return it once, and store only its SHA-256 hash. Pairing again replaces
//! the hash, which revokes the old token. The hash is read on each request
//! so pairing needs no restart.

use std::path::{Path, PathBuf};

use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use sha2::{Digest, Sha256};
use subtle::ConstantTimeEq;
use zeroize::Zeroizing;

const TOKEN_FILE: &str = "device_token.sha256";

#[derive(Debug, Clone)]
pub struct DeviceAuth {
    hash_file: PathBuf,
}

impl DeviceAuth {
    pub fn new(data_dir: &Path) -> Self {
        Self {
            hash_file: data_dir.join(TOKEN_FILE),
        }
    }

    /// Create a new device token, store its hash and return the token.
    pub fn pair(&self) -> anyhow::Result<Zeroizing<String>> {
        let mut raw = Zeroizing::new([0u8; 32]);
        getrandom::fill(raw.as_mut()).map_err(|e| anyhow::anyhow!("rng: {e}"))?;
        let token = Zeroizing::new(URL_SAFE_NO_PAD.encode(raw.as_ref()));
        // Atomic: a request during pairing, or a crash, sees the old hash or
        // the new one, never an empty file that would refuse everyone.
        crate::fsutil::write_atomic(
            &self.hash_file,
            hex::encode(Sha256::digest(token.as_bytes())).as_bytes(),
            0o600,
        )?;
        Ok(token)
    }

    /// True if `token` matches the paired device. With no device paired,
    /// nothing is accepted.
    pub fn verify(&self, token: &str) -> bool {
        let Ok(stored) = std::fs::read_to_string(&self.hash_file) else {
            return false;
        };
        let Ok(stored) = hex::decode(stored.trim()) else {
            return false;
        };
        let given = Sha256::digest(token.as_bytes());
        stored.len() == given.len() && bool::from(stored.as_slice().ct_eq(given.as_slice()))
    }
}
