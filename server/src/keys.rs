//! Key schedule: one passphrase unlocks every vault.
//!
//! ```text
//! passphrase ──Argon2id(salt, params from kdf.json)──► master key (32 bytes)
//! master key ──HKDF-SHA256(info "nuo/vault/<domain>/v1")──► vault key per domain
//! ```
//!
//! `kdf.json` in the data directory holds the salt and Argon2 parameters,
//! none of it secret. The phone can fetch it (`GET /v1/kdf`), derive the
//! master key itself, and keep that behind its biometric-bound Keystore key,
//! so it never has to store the passphrase (doc 02).

use std::path::{Path, PathBuf};

use argon2::{Algorithm, Argon2, Params, Version};
use base64::{Engine, engine::general_purpose::STANDARD};
use hkdf::Hkdf;
use serde::{Deserialize, Serialize};
use sha2::Sha256;
use zeroize::Zeroizing;

use crate::vault::{Domain, KEY_LEN};

const FILE: &str = "kdf.json";
const SALT_LEN: usize = 16;

pub type Key = Zeroizing<[u8; KEY_LEN]>;

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct KdfParams {
    /// Always "argon2id".
    pub algorithm: String,
    /// Base64.
    pub salt: String,
    /// Memory in KiB.
    pub m_cost: u32,
    /// Iterations.
    pub t_cost: u32,
    /// Lanes.
    pub p_cost: u32,
}

#[derive(Debug, thiserror::Error)]
pub enum KeyError {
    #[error("kdf.json is invalid: {0}")]
    BadParams(String),
    #[error("io error: {0}")]
    Io(#[from] std::io::Error),
}

/// Floors and ceilings for parameters the phone chooses (`check_chosen`).
const MIN_M_COST: u32 = 64 * 1024;
const MAX_M_COST: u32 = 1024 * 1024;
const MIN_T_COST: u32 = 3;
const MAX_T_COST: u32 = 10;

impl KdfParams {
    /// Fresh parameters with a random salt: 256 MiB, 3 passes, about a
    /// second on a laptop and still fine on a phone.
    pub fn generate() -> Self {
        Self::with_costs(256 * 1024, 3, 1)
    }

    pub fn with_costs(m_cost: u32, t_cost: u32, p_cost: u32) -> Self {
        let mut salt = [0u8; SALT_LEN];
        getrandom::fill(&mut salt).expect("system rng");
        Self {
            algorithm: "argon2id".into(),
            salt: STANDARD.encode(salt),
            m_cost,
            t_cost,
            p_cost,
        }
    }

    /// Parameters the phone chose for a first-time setup: Argon2id, a salt
    /// of at least 16 bytes, and costs no weaker than a floor (and not so
    /// high that deriving on the server, for `import-strata`, would fail).
    pub fn check_chosen(&self) -> Result<(), &'static str> {
        if self.algorithm != "argon2id" {
            return Err("algorithm must be argon2id");
        }
        match STANDARD.decode(&self.salt) {
            Ok(salt) if (16..=64).contains(&salt.len()) => {}
            _ => return Err("salt must be 16 to 64 random bytes, base64"),
        }
        if !(MIN_M_COST..=MAX_M_COST).contains(&self.m_cost) {
            return Err("m_cost must be 65536 to 1048576 KiB (64 MiB to 1 GiB)");
        }
        if !(MIN_T_COST..=MAX_T_COST).contains(&self.t_cost) {
            return Err("t_cost must be 3 to 10");
        }
        if !(1..=4).contains(&self.p_cost) {
            return Err("p_cost must be 1 to 4");
        }
        Params::new(self.m_cost, self.t_cost, self.p_cost, Some(KEY_LEN))
            .map_err(|_| "argon2 rejects these costs")?;
        Ok(())
    }

    pub fn path(data_dir: &Path) -> PathBuf {
        data_dir.join(FILE)
    }

    /// `None` until the server is set up (from the app).
    pub fn load(data_dir: &Path) -> Result<Option<Self>, KeyError> {
        match std::fs::read_to_string(Self::path(data_dir)) {
            Ok(text) => serde_json::from_str(&text)
                .map(Some)
                .map_err(|e| KeyError::BadParams(e.to_string())),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(None),
            Err(e) => Err(e.into()),
        }
    }

    /// Write atomically (temporary file, fsync, rename), so a crash never
    /// leaves a half-written `kdf.json`.
    pub fn save(&self, data_dir: &Path) -> Result<(), KeyError> {
        let json = serde_json::to_string_pretty(self).expect("serializable");
        crate::fsutil::write_atomic(&Self::path(data_dir), json.as_bytes(), 0o600)?;
        Ok(())
    }

    /// Derive the master key. Blocking and deliberately slow.
    pub fn master_key(&self, passphrase: &[u8]) -> Result<Key, KeyError> {
        if self.algorithm != "argon2id" {
            return Err(KeyError::BadParams(format!(
                "unknown algorithm {}",
                self.algorithm
            )));
        }
        let salt = STANDARD
            .decode(&self.salt)
            .map_err(|_| KeyError::BadParams("salt is not base64".into()))?;
        let params = Params::new(self.m_cost, self.t_cost, self.p_cost, Some(KEY_LEN))
            .map_err(|e| KeyError::BadParams(e.to_string()))?;
        let mut key: Key = Zeroizing::new([0; KEY_LEN]);
        Argon2::new(Algorithm::Argon2id, Version::V0x13, params)
            .hash_password_into(passphrase, &salt, key.as_mut())
            .map_err(|e| KeyError::BadParams(e.to_string()))?;
        Ok(key)
    }
}

/// The key of one domain's vault, derived from the master key.
pub fn vault_key(master: &[u8; KEY_LEN], domain: Domain) -> Key {
    let mut key: Key = Zeroizing::new([0; KEY_LEN]);
    Hkdf::<Sha256>::new(None, master)
        .expand(
            format!("nuo/vault/{}/v1", domain.as_str()).as_bytes(),
            key.as_mut(),
        )
        .expect("32 bytes is a valid HKDF length");
    key
}

#[cfg(test)]
mod tests {
    use super::*;

    fn cheap() -> KdfParams {
        KdfParams::with_costs(64, 1, 1)
    }

    #[test]
    fn same_passphrase_same_key_and_domains_differ() {
        let p = cheap();
        let a = p.master_key(b"four random words here").unwrap();
        let b = p.master_key(b"four random words here").unwrap();
        let c = p.master_key(b"four random words hers").unwrap();
        assert_eq!(*a, *b);
        assert_ne!(*a, *c);
        assert_ne!(
            *vault_key(&a, Domain::Finance),
            *vault_key(&a, Domain::Health)
        );
        assert_ne!(*vault_key(&a, Domain::Finance), *a);
        // A different salt gives a different key.
        assert_ne!(*cheap().master_key(b"four random words here").unwrap(), *a);
    }

    #[test]
    fn known_answer() {
        // Pins the scheme, so a phone implementation can test against it.
        let p = KdfParams {
            algorithm: "argon2id".into(),
            salt: STANDARD.encode([7u8; 16]),
            m_cost: 64,
            t_cost: 1,
            p_cost: 1,
        };
        let master = p.master_key(b"correct horse battery staple").unwrap();
        let finance = vault_key(&master, Domain::Finance);
        assert_eq!(hex::encode(*master), KNOWN_MASTER);
        assert_eq!(hex::encode(*finance), KNOWN_FINANCE);
    }

    // Computed independently with Python's argon2-cffi and cryptography's HKDF.
    const KNOWN_MASTER: &str = "96a88be15c9689b19b1453a1b6a93f5c630c5adf3fde1bd9ad08ceb8e81ada54";
    const KNOWN_FINANCE: &str = "863c461545c9906baa6ec666748b4403ffd0af7dd189b3bca30d3c9a5783aa00";

    #[test]
    fn round_trips_through_the_file() {
        let dir = tempfile::tempdir().unwrap();
        assert_eq!(KdfParams::load(dir.path()).unwrap(), None);
        let p = cheap();
        p.save(dir.path()).unwrap();
        assert_eq!(KdfParams::load(dir.path()).unwrap(), Some(p));
    }
}
