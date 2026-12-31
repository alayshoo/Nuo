//! Application-layer device authentication (doc 02): even on the tailnet,
//! every API call needs a paired device's token.
//!
//! There is one phone, which can do everything, and any number (up to
//! [`MAX_COMPUTERS`]) of computers, which reach the calendar, the notes, the docs
//! and their own chats only (see `api::router`).
//!
//! The phone gets its token at setup or by pairing with the master key
//! (`/v1/setup`, `/v1/pair`). Pairing again replaces it, which revokes the
//! old one. A computer gets its token for a one-time code the phone asked
//! for (`/v1/computers/code`, `/v1/computers/pair`): it never sees the
//! passphrase or the master key. The phone lists computers and removes them.
//!
//! Tokens are random, returned once, and only their SHA-256 is stored. The
//! files are read on each request, so pairing and removing need no restart.

use std::{
    path::{Path, PathBuf},
    sync::{Arc, Mutex, MutexGuard},
    time::{Duration, Instant},
};

use anyhow::Context;
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use subtle::ConstantTimeEq;
use zeroize::Zeroizing;

const TOKEN_FILE: &str = "device_token.sha256";
const COMPUTERS_FILE: &str = "computers.json";

pub const MAX_COMPUTERS: usize = 10;
pub const MAX_NAME_CHARS: usize = 60;
/// How long a code pairs a computer for.
pub const CODE_LIFETIME: Duration = Duration::from_secs(5 * 60);
/// Wrong tries before a code stops working. With 40 random bits in it,
/// guessing is hopeless; this leaves room for typing it wrong.
const CODE_TRIES: u32 = 5;
const CODE_LEN: usize = 8;
/// How many removed computers are remembered, the latest ones.
const REMOVED_KEPT: usize = 50;
/// 32 of them, so 5 bits each; without 0, 1, I and O, which look alike.
const CODE_ALPHABET: &[u8; 32] = b"23456789ABCDEFGHJKLMNPQRSTUVWXYZ";

/// Who a token belongs to.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Device {
    Phone,
    Computer,
    /// A computer the phone removed: it's told so, and deletes what it keeps.
    RemovedComputer,
}

/// A paired computer, as kept in [`COMPUTERS_FILE`].
#[derive(Debug, Clone, Serialize, Deserialize)]
struct StoredComputer {
    #[serde(flatten)]
    computer: Computer,
    token_sha256: String,
    /// Kept a while after it's removed, so the computer can be told.
    #[serde(default)]
    removed: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct Computer {
    /// Random, so one removed never shares its id with a later one.
    pub id: String,
    pub name: String,
    /// When it was paired (ms).
    pub added_at: i64,
}

#[derive(Debug, thiserror::Error)]
pub enum PairError {
    /// Wrong, used, run out, or none asked for: the caller isn't told which.
    #[error("that code doesn't work")]
    WrongCode,
    #[error("{0}")]
    Invalid(&'static str),
    #[error(transparent)]
    Other(#[from] anyhow::Error),
}

struct Code {
    code: Zeroizing<String>,
    until: Instant,
    tries_left: u32,
}

#[derive(Clone)]
pub struct DeviceAuth {
    hash_file: PathBuf,
    computers_file: PathBuf,
    /// The code a computer can pair with now. In memory only: a restart
    /// drops it. Held across every change to the computers too, so those
    /// happen one at a time.
    code: Arc<Mutex<Option<Code>>>,
}

impl DeviceAuth {
    pub fn new(data_dir: &Path) -> Self {
        Self {
            hash_file: data_dir.join(TOKEN_FILE),
            computers_file: data_dir.join(COMPUTERS_FILE),
            code: Arc::default(),
        }
    }

    /// Create a new token for the phone, store its hash and return the token.
    pub fn pair(&self) -> anyhow::Result<Zeroizing<String>> {
        let token = new_token()?;
        // Atomic: a request during pairing, or a crash, sees the old hash or
        // the new one, never an empty file that would refuse everyone.
        crate::fsutil::write_atomic(&self.hash_file, digest(&token).as_bytes(), 0o600)?;
        Ok(token)
    }

    /// True if `token` is the paired phone's. With no phone paired,
    /// nothing is accepted.
    pub fn verify(&self, token: &str) -> bool {
        std::fs::read_to_string(&self.hash_file).is_ok_and(|stored| matches(stored.trim(), token))
    }

    /// Whose token this is; None if no paired device has it. An error if that
    /// can't be told, as when a file can't be read.
    pub fn device(&self, token: &str) -> anyhow::Result<Option<Device>> {
        match std::fs::read_to_string(&self.hash_file) {
            Ok(stored) if matches(stored.trim(), token) => return Ok(Some(Device::Phone)),
            Err(e) if e.kind() != std::io::ErrorKind::NotFound => {
                return Err(e).context(TOKEN_FILE);
            }
            _ => {}
        }
        Ok(self
            .stored()?
            .iter()
            .find(|c| matches(&c.token_sha256, token))
            .map(|c| match c.removed {
                true => Device::RemovedComputer,
                false => Device::Computer,
            }))
    }

    /// The paired computers, in the order they were added.
    pub fn computers(&self) -> anyhow::Result<Vec<Computer>> {
        Ok(self
            .stored()?
            .into_iter()
            .filter(|c| !c.removed)
            .map(|c| c.computer)
            .collect())
    }

    /// A new code to pair one computer with, in place of any before it.
    pub fn new_code(&self) -> anyhow::Result<Zeroizing<String>> {
        let raw = random::<CODE_LEN>()?;
        let code: Zeroizing<String> = Zeroizing::new(
            raw.iter()
                .map(|b| CODE_ALPHABET[usize::from(b & 31)] as char)
                .collect(),
        );
        *self.lock() = Some(Code {
            code: code.clone(),
            until: Instant::now() + CODE_LIFETIME,
            tries_left: CODE_TRIES,
        });
        Ok(code)
    }

    /// Pair a computer that has the current code, which then stops working.
    /// Case, spaces and dashes in `code` don't matter.
    pub fn pair_computer(
        &self,
        code: &str,
        name: &str,
        now_ms: i64,
    ) -> Result<(Computer, Zeroizing<String>), PairError> {
        let name = name.trim();
        if name.is_empty() {
            return Err(PairError::Invalid("the computer needs a name"));
        }
        if name.chars().count() > MAX_NAME_CHARS || name.chars().any(char::is_control) {
            return Err(PairError::Invalid(
                "the name is at most 60 characters, on one line",
            ));
        }
        let given: Zeroizing<String> = Zeroizing::new(
            code.chars()
                .filter(|c| !c.is_whitespace() && *c != '-')
                .map(|c| c.to_ascii_uppercase())
                .collect(),
        );

        let mut current = self.lock();
        let live = current
            .as_mut()
            .filter(|c| c.tries_left > 0 && Instant::now() < c.until)
            .ok_or(PairError::WrongCode)?;
        if !bool::from(live.code.as_bytes().ct_eq(given.as_bytes())) {
            live.tries_left -= 1;
            return Err(PairError::WrongCode);
        }
        let mut all = self.stored()?;
        if all.iter().filter(|c| !c.removed).count() >= MAX_COMPUTERS {
            return Err(PairError::Invalid(
                "there are 10 computers already: remove one on the phone first",
            ));
        }
        let token = new_token()?;
        let computer = Computer {
            id: hex::encode(random::<8>()?.as_ref()),
            name: name.into(),
            added_at: now_ms,
        };
        all.push(StoredComputer {
            computer: computer.clone(),
            token_sha256: digest(&token),
            removed: false,
        });
        self.store(&all)?;
        *current = None;
        Ok((computer, token))
    }

    /// Remove a computer: its token stops working, but for telling it that
    /// it was removed. False if there is none with this id.
    pub fn remove_computer(&self, id: &str) -> anyhow::Result<bool> {
        let _one = self.lock();
        let mut all = self.stored()?;
        let Some(at) = all.iter().position(|c| !c.removed && c.computer.id == id) else {
            return Ok(false);
        };
        let mut gone = all.remove(at);
        gone.removed = true;
        gone.computer.name.clear();
        all.push(gone);
        let mut extra = (all.iter().filter(|c| c.removed).count()).saturating_sub(REMOVED_KEPT);
        all.retain(|c| {
            let drop = c.removed && extra > 0;
            extra -= usize::from(drop);
            !drop
        });
        self.store(&all)?;
        Ok(true)
    }

    /// Remove every computer, and the code: the server is being set up anew.
    pub fn forget_computers(&self) -> anyhow::Result<()> {
        let mut code = self.lock();
        *code = None;
        match std::fs::remove_file(&self.computers_file) {
            Err(e) if e.kind() != std::io::ErrorKind::NotFound => Err(e.into()),
            _ => Ok(()),
        }
    }

    fn lock(&self) -> MutexGuard<'_, Option<Code>> {
        self.code.lock().unwrap_or_else(|e| e.into_inner())
    }

    fn stored(&self) -> anyhow::Result<Vec<StoredComputer>> {
        match std::fs::read(&self.computers_file) {
            Ok(json) => serde_json::from_slice(&json).context(COMPUTERS_FILE),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(Vec::new()),
            Err(e) => Err(e).context(COMPUTERS_FILE),
        }
    }

    fn store(&self, all: &[StoredComputer]) -> anyhow::Result<()> {
        crate::fsutil::write_atomic(&self.computers_file, &serde_json::to_vec(all)?, 0o600)?;
        Ok(())
    }
}

fn random<const N: usize>() -> anyhow::Result<Zeroizing<[u8; N]>> {
    let mut raw = Zeroizing::new([0u8; N]);
    getrandom::fill(raw.as_mut()).map_err(|e| anyhow::anyhow!("rng: {e}"))?;
    Ok(raw)
}

fn new_token() -> anyhow::Result<Zeroizing<String>> {
    Ok(Zeroizing::new(
        URL_SAFE_NO_PAD.encode(random::<32>()?.as_ref()),
    ))
}

fn digest(token: &str) -> String {
    hex::encode(Sha256::digest(token.as_bytes()))
}

/// Whether `token` is the one with this SHA-256, in hex.
fn matches(stored: &str, token: &str) -> bool {
    let Ok(stored) = hex::decode(stored) else {
        return false;
    };
    let given = Sha256::digest(token.as_bytes());
    stored.len() == given.len() && bool::from(stored.as_slice().ct_eq(given.as_slice()))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn auth() -> (tempfile::TempDir, DeviceAuth) {
        let dir = tempfile::tempdir().unwrap();
        let auth = DeviceAuth::new(dir.path());
        (dir, auth)
    }

    #[test]
    fn a_code_runs_out() {
        let (_dir, auth) = auth();
        let code = auth.new_code().unwrap();
        auth.lock().as_mut().unwrap().until = Instant::now();
        assert!(matches!(
            auth.pair_computer(&code, "Laptop", 0),
            Err(PairError::WrongCode)
        ));
        assert!(auth.computers().unwrap().is_empty());
    }

    #[test]
    fn a_new_code_replaces_the_one_before() {
        let (_dir, auth) = auth();
        let old = auth.new_code().unwrap();
        let new = auth.new_code().unwrap();
        assert!(auth.pair_computer(&old, "Laptop", 0).is_err());
        assert!(auth.pair_computer(&new, "Laptop", 0).is_ok());
    }

    #[test]
    fn there_is_a_most_of_computers() {
        let (_dir, auth) = auth();
        for i in 0..MAX_COMPUTERS {
            let code = auth.new_code().unwrap();
            auth.pair_computer(&code, &format!("Laptop {i}"), 0)
                .unwrap();
        }
        let code = auth.new_code().unwrap();
        assert!(matches!(
            auth.pair_computer(&code, "One more", 0),
            Err(PairError::Invalid(_))
        ));
        // Making room is enough: the code still works.
        assert_eq!(auth.computers().unwrap().len(), MAX_COMPUTERS);
        let first = auth.computers().unwrap().remove(0);
        assert!(auth.remove_computer(&first.id).unwrap());
        assert!(auth.pair_computer(&code, "One more", 0).is_ok());
    }

    #[test]
    fn a_removed_computer_is_told_apart_from_one_never_known() {
        let (_dir, auth) = auth();
        let mut tokens = Vec::new();
        for _ in 0..=REMOVED_KEPT {
            let code = auth.new_code().unwrap();
            let (computer, token) = auth.pair_computer(&code, "Laptop", 0).unwrap();
            assert_eq!(auth.device(&token).unwrap(), Some(Device::Computer));
            assert!(auth.remove_computer(&computer.id).unwrap());
            assert!(!auth.remove_computer(&computer.id).unwrap());
            assert_eq!(auth.device(&token).unwrap(), Some(Device::RemovedComputer));
            tokens.push(token);
        }
        assert!(auth.computers().unwrap().is_empty());
        // Only so many are remembered.
        assert_eq!(auth.device(&tokens[0]).unwrap(), None);
        assert_eq!(
            auth.device(&tokens[1]).unwrap(),
            Some(Device::RemovedComputer)
        );
        assert_eq!(auth.device("never paired").unwrap(), None);
    }

    #[test]
    fn a_damaged_list_lets_no_computer_in_and_is_not_overwritten() {
        let (dir, auth) = auth();
        let phone = auth.pair().unwrap();
        let code = auth.new_code().unwrap();
        let (_, token) = auth.pair_computer(&code, "Laptop", 0).unwrap();
        let file = dir.path().join(COMPUTERS_FILE);
        std::fs::write(&file, "[{").unwrap();
        assert!(auth.device(&token).is_err());
        assert_eq!(auth.device(&phone).unwrap(), Some(Device::Phone));
        let code = auth.new_code().unwrap();
        assert!(auth.pair_computer(&code, "Laptop", 0).is_err());
        assert_eq!(std::fs::read(&file).unwrap(), b"[{");
    }
}
