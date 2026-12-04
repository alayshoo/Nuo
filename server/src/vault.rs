//! Encrypted vaults: one SQLCipher database per domain, each with its own key.
//!
//! Keys are never written to disk. The phone sends a domain's key to unlock
//! it; the server keeps the database connection open (SQLCipher holds the
//! derived key internally) until the vault is locked or the process exits.
//! Locking closes the connection, which wipes SQLCipher's copy of the key.

use std::{
    collections::HashMap,
    path::{Path, PathBuf},
    sync::Mutex,
};

use rusqlite::{Connection, ErrorCode, OpenFlags};

use crate::keys::{KdfParams, KeyError, vault_key};
use serde::{Deserialize, Serialize};
use zeroize::Zeroizing;

pub const KEY_LEN: usize = 32;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Domain {
    Finance,
    Health,
    /// Conversations with the agent.
    Chat,
}

impl Domain {
    pub const ALL: [Domain; 3] = [Domain::Finance, Domain::Health, Domain::Chat];

    pub fn as_str(self) -> &'static str {
        match self {
            Domain::Finance => "finance",
            Domain::Health => "health",
            Domain::Chat => "chat",
        }
    }

    fn migrations(self) -> &'static [&'static str] {
        match self {
            Domain::Finance => crate::finance::schema::MIGRATIONS,
            Domain::Health => HEALTH_MIGRATIONS,
            Domain::Chat => crate::chat::MIGRATIONS,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "lowercase")]
pub enum VaultState {
    /// No vault file for this domain yet.
    Absent,
    Locked,
    Unlocked,
}

#[derive(Debug, thiserror::Error)]
pub enum VaultError {
    #[error("vault does not exist")]
    NotFound,
    #[error("vault already exists")]
    AlreadyExists,
    #[error("wrong key")]
    WrongKey,
    #[error("key must be {KEY_LEN} bytes")]
    BadKey,
    #[error("vault is locked")]
    Locked,
    #[error("not set up yet: run `nuo-server init`")]
    NotInitialized,
    #[error("already set up")]
    AlreadyInitialized,
    #[error("key derivation: {0}")]
    Kdf(String),
    #[error("database error: {0}")]
    Db(#[from] rusqlite::Error),
    #[error("io error: {0}")]
    Io(#[from] std::io::Error),
}

impl From<KeyError> for VaultError {
    fn from(e: KeyError) -> Self {
        match e {
            KeyError::Io(e) => VaultError::Io(e),
            other => VaultError::Kdf(other.to_string()),
        }
    }
}

/// What the user unlocks with: the passphrase, or the master key derived
/// from it (which the phone may keep behind its biometric-bound key).
pub enum Secret<'a> {
    Passphrase(&'a [u8]),
    MasterKey(&'a [u8; KEY_LEN]),
}

pub struct Vaults {
    data_dir: PathBuf,
    dir: PathBuf,
    open: Mutex<HashMap<Domain, Connection>>,
}

impl Vaults {
    pub fn new(data_dir: &Path) -> Self {
        Self {
            data_dir: data_dir.to_path_buf(),
            dir: data_dir.join("vaults"),
            open: Mutex::new(HashMap::new()),
        }
    }

    pub fn is_initialized(&self) -> bool {
        KdfParams::path(&self.data_dir).exists()
    }

    pub fn kdf_params(&self) -> Result<KdfParams, VaultError> {
        KdfParams::load(&self.data_dir)?.ok_or(VaultError::NotInitialized)
    }

    /// First-time setup: create every vault under keys derived from
    /// `passphrase`, then leave them locked. Blocking.
    pub fn init(&self, passphrase: &[u8], params: KdfParams) -> Result<(), VaultError> {
        if self.is_initialized() || Domain::ALL.iter().any(|d| self.path(*d).exists()) {
            return Err(VaultError::AlreadyInitialized);
        }
        let master = params.master_key(passphrase)?;
        for domain in Domain::ALL {
            self.unlock(domain, vault_key(&master, domain).as_ref(), true)?;
        }
        self.lock_all();
        // Written last: a setup cut short leaves no kdf.json pointing at missing vaults.
        params.save(&self.data_dir)?;
        tracing::info!("vaults initialized");
        Ok(())
    }

    /// Unlock every vault with one secret. Vaults already unlocked stay as
    /// they are. On a wrong secret, nothing opened by this call stays open.
    /// A domain with no vault yet (added in a later version) is created once
    /// the secret has opened an existing one. Blocking.
    pub fn unlock_all(&self, secret: Secret) -> Result<(), VaultError> {
        let params = self.kdf_params()?;
        let master = match secret {
            Secret::Passphrase(p) => params.master_key(p)?,
            Secret::MasterKey(k) => Zeroizing::new(*k),
        };
        let (existing, missing): (Vec<Domain>, Vec<Domain>) = Domain::ALL
            .into_iter()
            .partition(|d| self.path(*d).exists());
        if existing.is_empty() {
            return Err(VaultError::NotInitialized);
        }
        let mut opened = Vec::new();
        for domain in existing {
            if self.state(domain) == VaultState::Unlocked {
                continue;
            }
            if let Err(e) = self.unlock(domain, vault_key(&master, domain).as_ref(), false) {
                opened.into_iter().for_each(|d| self.lock(d));
                return Err(e);
            }
            opened.push(domain);
        }
        for domain in missing {
            self.unlock(domain, vault_key(&master, domain).as_ref(), true)?;
        }
        Ok(())
    }

    pub fn path(&self, domain: Domain) -> PathBuf {
        self.dir.join(format!("{}.db", domain.as_str()))
    }

    pub fn state(&self, domain: Domain) -> VaultState {
        if self.open.lock().unwrap().contains_key(&domain) {
            VaultState::Unlocked
        } else if self.path(domain).exists() {
            VaultState::Locked
        } else {
            VaultState::Absent
        }
    }

    /// Open (or, with `create`, create) a domain's vault with `key`.
    /// Blocking: call from `spawn_blocking`.
    pub fn unlock(&self, domain: Domain, key: &[u8], create: bool) -> Result<(), VaultError> {
        if key.len() != KEY_LEN {
            return Err(VaultError::BadKey);
        }
        let path = self.path(domain);
        let mut flags = OpenFlags::SQLITE_OPEN_READ_WRITE | OpenFlags::SQLITE_OPEN_NO_MUTEX;
        match (path.exists(), create) {
            (false, false) => return Err(VaultError::NotFound),
            (true, true) => return Err(VaultError::AlreadyExists),
            (false, true) => {
                create_private_dir(&self.dir)?;
                flags |= OpenFlags::SQLITE_OPEN_CREATE;
            }
            (true, false) => {}
        }

        let conn = Connection::open_with_flags(&path, flags)?;
        // A wrong key is reported as VaultError::WrongKey; SQLCipher's own
        // "hmac check failed" log lines would only be noise.
        conn.execute_batch("PRAGMA cipher_log_level = NONE;")?;
        conn.execute_batch(&key_pragma(key))?;
        // Ask SQLCipher to wipe the memory it frees, key material included.
        conn.execute_batch("PRAGMA cipher_memory_security = ON;")?;

        // The first read is where a wrong key shows up.
        match conn.query_row("SELECT count(*) FROM sqlite_master", [], |r| {
            r.get::<_, i64>(0)
        }) {
            Ok(_) => {}
            Err(rusqlite::Error::SqliteFailure(e, _)) if e.code == ErrorCode::NotADatabase => {
                return Err(VaultError::WrongKey);
            }
            Err(e) => return Err(e.into()),
        }

        // secure_delete: deleted rows are overwritten, not left in free pages.
        conn.execute_batch(
            "PRAGMA journal_mode = WAL; PRAGMA foreign_keys = ON; PRAGMA secure_delete = ON;",
        )?;
        migrate(&conn, domain)?;
        restrict_file(&path)?;

        tracing::info!(domain = domain.as_str(), created = create, "vault unlocked");
        self.open.lock().unwrap().insert(domain, conn);
        Ok(())
    }

    pub fn lock(&self, domain: Domain) {
        if self.open.lock().unwrap().remove(&domain).is_some() {
            tracing::info!(domain = domain.as_str(), "vault locked");
        }
    }

    pub fn lock_all(&self) {
        for domain in Domain::ALL {
            self.lock(domain);
        }
    }

    /// Run `f` against an unlocked vault. Blocking: call from `spawn_blocking`.
    pub fn with_conn<R>(
        &self,
        domain: Domain,
        f: impl FnOnce(&Connection) -> Result<R, rusqlite::Error>,
    ) -> Result<R, VaultError> {
        let open = self.open.lock().unwrap();
        let conn = open.get(&domain).ok_or(VaultError::Locked)?;
        Ok(f(conn)?)
    }

    /// Like [`Vaults::with_conn`] for work with its own error type.
    pub fn with_conn_try<R, E: From<VaultError>>(
        &self,
        domain: Domain,
        f: impl FnOnce(&Connection) -> Result<R, E>,
    ) -> Result<R, E> {
        let open = self.open.lock().unwrap();
        let conn = open.get(&domain).ok_or(VaultError::Locked)?;
        f(conn)
    }
}

/// `PRAGMA key = "x'<hex>'";` built in a buffer that is wiped on drop. A raw
/// key skips SQLCipher's passphrase KDF: the phone already derives a full
/// 256-bit key per domain from the master secret (doc 02).
fn key_pragma(key: &[u8]) -> Zeroizing<String> {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut s = Zeroizing::new(String::with_capacity(20 + key.len() * 2));
    s.push_str("PRAGMA key = \"x'");
    for b in key {
        s.push(HEX[(b >> 4) as usize] as char);
        s.push(HEX[(b & 0xf) as usize] as char);
    }
    s.push_str("'\";");
    s
}

fn migrate(conn: &Connection, domain: Domain) -> rusqlite::Result<()> {
    let current: i64 = conn.query_row("PRAGMA user_version", [], |r| r.get(0))?;
    for (i, sql) in domain
        .migrations()
        .iter()
        .enumerate()
        .skip(current as usize)
    {
        let version = i + 1;
        conn.execute_batch(&format!(
            "BEGIN; {sql}; PRAGMA user_version = {version}; COMMIT;"
        ))?;
        tracing::info!(domain = domain.as_str(), version, "vault migrated");
    }
    Ok(())
}

fn create_private_dir(dir: &Path) -> std::io::Result<()> {
    std::fs::create_dir_all(dir)?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(dir, std::fs::Permissions::from_mode(0o700))?;
    }
    Ok(())
}

fn restrict_file(path: &Path) -> std::io::Result<()> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o600))?;
    }
    Ok(())
}

const META: &str = "CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)";

// Storage model sketched in doc 03.
const HEALTH_MIGRATIONS: &[&str] = &[
    META,
    "CREATE TABLE raw_record (
        id TEXT PRIMARY KEY,            -- Health Connect record id
        type TEXT NOT NULL,
        source_app TEXT,
        start_time TEXT NOT NULL,
        end_time TEXT,
        zone_offset TEXT,
        payload_json TEXT NOT NULL,
        received_at TEXT NOT NULL
    );
    CREATE INDEX raw_record_type_start ON raw_record (type, start_time);
    CREATE TABLE daily_metric (
        date TEXT NOT NULL,
        metric TEXT NOT NULL,
        value REAL NOT NULL,
        unit TEXT NOT NULL,
        n_samples INTEGER NOT NULL,
        source_hint TEXT,
        PRIMARY KEY (date, metric)
    );
    CREATE TABLE baseline (
        metric TEXT NOT NULL,
        window TEXT NOT NULL,
        mean REAL NOT NULL,
        sd REAL NOT NULL,
        updated_at TEXT NOT NULL,
        PRIMARY KEY (metric, window)
    );
    CREATE TABLE alert (
        id INTEGER PRIMARY KEY,
        routine TEXT NOT NULL,
        metric TEXT,
        date TEXT NOT NULL,
        severity TEXT NOT NULL CHECK (severity IN ('info', 'notice', 'concern')),
        detail TEXT NOT NULL,
        status TEXT NOT NULL
    );
    CREATE TABLE note (
        id INTEGER PRIMARY KEY,
        text TEXT NOT NULL,
        created_at TEXT NOT NULL
    )",
];

#[cfg(test)]
mod tests {
    use super::*;

    fn key(b: u8) -> [u8; KEY_LEN] {
        [b; KEY_LEN]
    }

    #[test]
    fn create_lock_unlock_round_trip() {
        let dir = tempfile::tempdir().unwrap();
        let v = Vaults::new(dir.path());
        assert_eq!(v.state(Domain::Health), VaultState::Absent);
        assert!(matches!(
            v.unlock(Domain::Health, &key(1), false),
            Err(VaultError::NotFound)
        ));

        v.unlock(Domain::Health, &key(1), true).unwrap();
        v.with_conn(Domain::Health, |c| {
            c.execute("INSERT INTO meta VALUES ('k', 'v')", [])
                .map(|_| ())
        })
        .unwrap();
        v.lock(Domain::Health);
        assert_eq!(v.state(Domain::Health), VaultState::Locked);
        assert!(matches!(
            v.with_conn(Domain::Health, |_| Ok(())),
            Err(VaultError::Locked)
        ));

        assert!(matches!(
            v.unlock(Domain::Health, &key(2), false),
            Err(VaultError::WrongKey)
        ));
        assert!(matches!(
            v.unlock(Domain::Health, &key(1), true),
            Err(VaultError::AlreadyExists)
        ));

        v.unlock(Domain::Health, &key(1), false).unwrap();
        let value: String = v
            .with_conn(Domain::Health, |c| {
                c.query_row("SELECT value FROM meta", [], |r| r.get(0))
            })
            .unwrap();
        assert_eq!(value, "v");
        // The other domain is untouched.
        assert_eq!(v.state(Domain::Finance), VaultState::Absent);
    }

    #[test]
    fn file_on_disk_is_encrypted() {
        let dir = tempfile::tempdir().unwrap();
        let v = Vaults::new(dir.path());
        v.unlock(Domain::Health, &key(7), true).unwrap();
        v.with_conn(Domain::Health, |c| {
            c.execute("INSERT INTO meta VALUES ('secret', 'resting-hr-52')", [])
                .map(|_| ())
        })
        .unwrap();
        v.lock_all();
        let bytes = std::fs::read(v.path(Domain::Health)).unwrap();
        assert!(!bytes.starts_with(b"SQLite format 3"));
        assert!(!bytes.windows(13).any(|w| w == b"resting-hr-52"));
    }

    fn cheap() -> KdfParams {
        KdfParams::with_costs(64, 1, 1)
    }

    #[test]
    fn one_passphrase_opens_every_vault() {
        let dir = tempfile::tempdir().unwrap();
        let v = Vaults::new(dir.path());
        assert!(matches!(
            v.unlock_all(Secret::Passphrase(b"pw")),
            Err(VaultError::NotInitialized)
        ));

        v.init(b"four random words here", cheap()).unwrap();
        assert!(v.is_initialized());
        assert!(matches!(
            v.init(b"again", cheap()),
            Err(VaultError::AlreadyInitialized)
        ));
        for d in Domain::ALL {
            assert_eq!(v.state(d), VaultState::Locked);
        }

        assert!(matches!(
            v.unlock_all(Secret::Passphrase(b"four random words hers")),
            Err(VaultError::WrongKey)
        ));
        for d in Domain::ALL {
            assert_eq!(v.state(d), VaultState::Locked);
        }

        v.unlock_all(Secret::Passphrase(b"four random words here"))
            .unwrap();
        for d in Domain::ALL {
            assert_eq!(v.state(d), VaultState::Unlocked);
        }
        // A wrong attempt doesn't lock what is already open.
        assert!(v.unlock_all(Secret::Passphrase(b"nope")).is_ok());
        v.lock(Domain::Health);
        assert!(matches!(
            v.unlock_all(Secret::Passphrase(b"nope")),
            Err(VaultError::WrongKey)
        ));
        assert_eq!(v.state(Domain::Finance), VaultState::Unlocked);
        assert_eq!(v.state(Domain::Health), VaultState::Locked);

        // The master key works in place of the passphrase.
        v.lock_all();
        let master = v
            .kdf_params()
            .unwrap()
            .master_key(b"four random words here")
            .unwrap();
        v.unlock_all(Secret::MasterKey(&master)).unwrap();
        assert_eq!(v.state(Domain::Health), VaultState::Unlocked);
    }

    #[test]
    fn a_new_domain_is_created_after_a_good_unlock() {
        let dir = tempfile::tempdir().unwrap();
        let v = Vaults::new(dir.path());
        v.init(b"pw pw pw pw", cheap()).unwrap();
        std::fs::remove_file(v.path(Domain::Health)).unwrap();
        assert!(v.unlock_all(Secret::Passphrase(b"wrong")).is_err());
        assert!(!v.path(Domain::Health).exists());
        v.unlock_all(Secret::Passphrase(b"pw pw pw pw")).unwrap();
        assert_eq!(v.state(Domain::Health), VaultState::Unlocked);
    }

    #[test]
    fn rejects_short_key() {
        let dir = tempfile::tempdir().unwrap();
        let v = Vaults::new(dir.path());
        assert!(matches!(
            v.unlock(Domain::Finance, &[0; 16], true),
            Err(VaultError::BadKey)
        ));
    }

    #[test]
    fn pragma_is_hex() {
        assert_eq!(&*key_pragma(&[0xab, 0x01]), "PRAGMA key = \"x'ab01'\";");
    }
}
