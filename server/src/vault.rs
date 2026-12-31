//! Encrypted vaults: one SQLCipher database per domain, each with its own key.
//!
//! Keys are never written to disk. The phone sends a domain's key to unlock
//! it; the server keeps the database connection open (SQLCipher holds the
//! derived key internally) until the vault is locked or the process exits.
//! Locking closes the connection, which wipes SQLCipher's copy of the key.

use std::{
    collections::HashMap,
    path::{Path, PathBuf},
    sync::{
        Mutex, MutexGuard, PoisonError,
        atomic::{AtomicBool, Ordering},
    },
};

use rusqlite::{Connection, ErrorCode, OpenFlags, config::DbConfig};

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
    /// What the phone sets: the OpenRouter API key, the models.
    Settings,
    /// Calendars and their events, Nuo's own and those fetched from links.
    Calendar,
    /// The long notes, and the files in them.
    Documents,
}

impl Domain {
    pub const ALL: [Domain; 6] = [
        Domain::Finance,
        Domain::Health,
        Domain::Chat,
        Domain::Settings,
        Domain::Calendar,
        Domain::Documents,
    ];

    pub fn as_str(self) -> &'static str {
        match self {
            Domain::Finance => "finance",
            Domain::Health => "health",
            Domain::Chat => "chat",
            Domain::Settings => "settings",
            Domain::Calendar => "calendar",
            Domain::Documents => "documents",
        }
    }

    fn migrations(self) -> &'static [&'static str] {
        match self {
            Domain::Finance => crate::finance::schema::MIGRATIONS,
            Domain::Health => HEALTH_MIGRATIONS,
            Domain::Chat => crate::chat::MIGRATIONS,
            Domain::Settings => crate::settings::MIGRATIONS,
            Domain::Calendar => crate::calendar::MIGRATIONS,
            Domain::Documents => crate::documents::MIGRATIONS,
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
    #[error("not set up yet: set it up from the app")]
    NotInitialized,
    #[error("already set up")]
    AlreadyInitialized,
    #[error(
        "vault files exist but kdf.json does not: an earlier setup did not finish. \
         If you have no data yet, delete the vaults directory and set up again"
    )]
    IncompleteSetup,
    #[error(
        "the {domain} vault is at schema version {version}, older than this binary's {known}: \
         restart the server with this version (it migrates at unlock), unlock, then try again"
    )]
    OtherVersion {
        domain: &'static str,
        version: i64,
        known: usize,
    },
    #[error(
        "the {domain} vault is at schema version {version}, newer than this \
         nuo-server knows ({known}): upgrade nuo-server"
    )]
    TooNew {
        domain: &'static str,
        version: i64,
        known: usize,
    },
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
    /// One lock per domain, so long work in one vault never holds up the
    /// others.
    open: HashMap<Domain, Slot>,
    /// Unlocks one at a time, so two can't both create a missing vault.
    unlocking: Mutex<()>,
}

#[derive(Default)]
struct Slot {
    conn: Mutex<Option<Connection>>,
    /// The open vault's key, to hand to a newer version of the server as it
    /// takes over (see `restart`). In memory only, as SQLCipher's own copy.
    key: Mutex<Option<Zeroizing<Vec<u8>>>>,
    /// Mirrors `conn.is_some()`, readable without waiting for the lock.
    unlocked: AtomicBool,
}

impl Slot {
    /// The connection, once no one else is using it. Work that panicked with
    /// it doesn't matter: its transaction rolled back as it unwound, and a
    /// vault must stay usable, and above all lockable, afterwards.
    fn hold(&self) -> MutexGuard<'_, Option<Connection>> {
        self.conn.lock().unwrap_or_else(PoisonError::into_inner)
    }
}

impl Vaults {
    pub fn new(data_dir: &Path) -> Self {
        Self {
            data_dir: data_dir.to_path_buf(),
            dir: data_dir.join("vaults"),
            open: Domain::ALL
                .into_iter()
                .map(|d| (d, Slot::default()))
                .collect(),
            unlocking: Mutex::new(()),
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
        let master = params.master_key(passphrase)?;
        self.init_with_master_key(&master, params)
    }

    /// First-time setup with a master key derived elsewhere (the phone),
    /// from `params`, which are stored for later derivations. Blocking.
    pub fn init_with_master_key(
        &self,
        master: &[u8; KEY_LEN],
        params: KdfParams,
    ) -> Result<(), VaultError> {
        // Two setups at once: one wins, the other sees it initialized.
        let _one_at_a_time = self
            .unlocking
            .lock()
            .unwrap_or_else(PoisonError::into_inner);
        if self.is_initialized() {
            return Err(VaultError::AlreadyInitialized);
        }
        if Domain::ALL.iter().any(|d| self.path(*d).exists()) {
            return Err(VaultError::IncompleteSetup);
        }
        for domain in Domain::ALL {
            self.unlock(domain, vault_key(master, domain).as_ref(), true)?;
        }
        self.lock_all();
        // Written last (atomically): a setup cut short leaves no kdf.json
        // pointing at missing vaults, and `init` then says how to recover.
        params.save(&self.data_dir)?;
        tracing::info!("vaults initialized");
        Ok(())
    }

    /// Unlock every vault with one secret. Vaults already unlocked stay as
    /// they are, but the secret is always checked against an existing vault:
    /// a wrong one is an error even when everything is already open. On a
    /// wrong secret, nothing opened by this call stays open. A domain with no
    /// vault yet (added in a later version) is created only after the secret
    /// has been checked. Blocking.
    pub fn unlock_all(&self, secret: Secret) -> Result<(), VaultError> {
        let _one_at_a_time = self
            .unlocking
            .lock()
            .unwrap_or_else(PoisonError::into_inner);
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
        for &domain in &existing {
            if self.state(domain) == VaultState::Unlocked {
                continue;
            }
            if let Err(e) = self.unlock(domain, vault_key(&master, domain).as_ref(), false) {
                opened.into_iter().for_each(|d| self.lock(d));
                return Err(e);
            }
            opened.push(domain);
        }
        if opened.is_empty() {
            // Everything was already open, so nothing above tested the secret.
            let domain = existing[0];
            open_conn(
                &self.path(domain),
                OpenFlags::SQLITE_OPEN_READ_ONLY,
                vault_key(&master, domain).as_ref(),
            )?;
        }
        for domain in missing {
            self.unlock(domain, vault_key(&master, domain).as_ref(), true)?;
        }
        Ok(())
    }

    /// Open one existing vault beside a running server, for one-off work
    /// (`import-strata`), leaving the others closed. Unlike `unlock` it
    /// changes nothing about the file: no migrations (the vault must
    /// already be at this binary's schema version), no journal mode or
    /// permission changes. Blocking.
    pub fn open_beside_server(&self, domain: Domain, secret: Secret) -> Result<(), VaultError> {
        let params = self.kdf_params()?;
        let master = match secret {
            Secret::Passphrase(p) => params.master_key(p)?,
            Secret::MasterKey(k) => Zeroizing::new(*k),
        };
        let path = self.path(domain);
        if !path.exists() {
            return Err(VaultError::NotFound);
        }
        let conn = open_conn(
            &path,
            OpenFlags::SQLITE_OPEN_READ_WRITE,
            vault_key(&master, domain).as_ref(),
        )?;
        let version: i64 = conn.query_row("PRAGMA user_version", [], |r| r.get(0))?;
        let known = domain.migrations().len();
        if version as usize > known {
            return Err(VaultError::TooNew {
                domain: domain.as_str(),
                version,
                known,
            });
        }
        if (version as usize) < known {
            return Err(VaultError::OtherVersion {
                domain: domain.as_str(),
                version,
                known,
            });
        }
        conn.execute_batch("PRAGMA foreign_keys = ON; PRAGMA secure_delete = ON;")?;
        let slot = &self.open[&domain];
        *slot.hold() = Some(conn);
        slot.unlocked.store(true, Ordering::Release);
        Ok(())
    }

    /// Check a secret against an existing vault without unlocking anything.
    /// Blocking.
    pub fn verify(&self, secret: Secret) -> Result<(), VaultError> {
        let params = self.kdf_params()?;
        let master = match secret {
            Secret::Passphrase(p) => params.master_key(p)?,
            Secret::MasterKey(k) => Zeroizing::new(*k),
        };
        let domain = Domain::ALL
            .into_iter()
            .find(|d| self.path(*d).exists())
            .ok_or(VaultError::NotInitialized)?;
        open_conn(
            &self.path(domain),
            OpenFlags::SQLITE_OPEN_READ_ONLY,
            vault_key(&master, domain).as_ref(),
        )?;
        Ok(())
    }

    /// Run `f` on one existing vault, open here or not, over a connection of
    /// its own opened with the master key; its state here stays as it is,
    /// and the file isn't migrated. None if there is no such vault. Blocking.
    pub fn with_master_key<R>(
        &self,
        domain: Domain,
        master: &[u8; KEY_LEN],
        f: impl FnOnce(&Connection) -> Result<R, rusqlite::Error>,
    ) -> Result<Option<R>, VaultError> {
        let path = self.path(domain);
        if !path.exists() {
            return Ok(None);
        }
        let conn = open_conn(
            &path,
            OpenFlags::SQLITE_OPEN_READ_WRITE,
            vault_key(master, domain).as_ref(),
        )?;
        conn.execute_batch("PRAGMA foreign_keys = ON; PRAGMA secure_delete = ON;")?;
        Ok(Some(f(&conn)?))
    }

    pub fn path(&self, domain: Domain) -> PathBuf {
        self.dir.join(format!("{}.db", domain.as_str()))
    }

    pub fn state(&self, domain: Domain) -> VaultState {
        if self.open[&domain].unlocked.load(Ordering::Acquire) {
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

        let conn = open_conn(&path, flags, key)?;
        // secure_delete: deleted rows are overwritten, not left in free pages.
        conn.execute_batch(
            "PRAGMA journal_mode = WAL; PRAGMA foreign_keys = ON; PRAGMA secure_delete = ON;",
        )?;
        migrate(&conn, domain)?;
        restrict_file(&path)?;

        let slot = &self.open[&domain];
        let mut held = slot.hold();
        if held.is_some() {
            // Another unlock got here first; keep its connection.
            return Ok(());
        }
        *held = Some(conn);
        *slot.key.lock().unwrap_or_else(PoisonError::into_inner) =
            Some(Zeroizing::new(key.to_vec()));
        slot.unlocked.store(true, Ordering::Release);
        tracing::info!(domain = domain.as_str(), created = create, "vault unlocked");
        Ok(())
    }

    pub fn lock(&self, domain: Domain) {
        let slot = &self.open[&domain];
        let mut held = slot.hold();
        slot.unlocked.store(false, Ordering::Release);
        *slot.key.lock().unwrap_or_else(PoisonError::into_inner) = None;
        if held.take().is_some() {
            tracing::info!(domain = domain.as_str(), "vault locked");
        }
    }

    pub fn lock_all(&self) {
        for domain in Domain::ALL {
            self.lock(domain);
        }
    }

    /// Lock every vault and return the keys of those that were open, for the
    /// version taking over from this one. Blocking.
    pub fn lock_keeping_keys(&self) -> crate::restart::Keys {
        let keys = Domain::ALL
            .into_iter()
            .filter_map(|d| {
                let mut key = self.open[&d]
                    .key
                    .lock()
                    .unwrap_or_else(PoisonError::into_inner);
                Some((d, key.take()?))
            })
            .collect();
        self.lock_all();
        keys
    }

    /// Run `f` against an unlocked vault. Blocking: call from `spawn_blocking`.
    pub fn with_conn<R>(
        &self,
        domain: Domain,
        f: impl FnOnce(&Connection) -> Result<R, rusqlite::Error>,
    ) -> Result<R, VaultError> {
        let held = self.open[&domain].hold();
        let conn = held.as_ref().ok_or(VaultError::Locked)?;
        Ok(f(conn)?)
    }

    /// Like [`Vaults::with_conn`], with the connection mutable: for work
    /// that sets hooks (an authorizer, a progress handler) for a moment.
    /// Whatever `f` sets, it must clear before returning.
    pub fn with_conn_mut<R, E: From<VaultError>>(
        &self,
        domain: Domain,
        f: impl FnOnce(&mut Connection) -> Result<R, E>,
    ) -> Result<R, E> {
        let mut held = self.open[&domain].hold();
        let conn = held.as_mut().ok_or(VaultError::Locked)?;
        f(conn)
    }

    /// Like [`Vaults::with_conn`] for work with its own error type.
    pub fn with_conn_try<R, E: From<VaultError>>(
        &self,
        domain: Domain,
        f: impl FnOnce(&Connection) -> Result<R, E>,
    ) -> Result<R, E> {
        let held = self.open[&domain].hold();
        let conn = held.as_ref().ok_or(VaultError::Locked)?;
        f(conn)
    }
}

/// Open a vault file with `key` and check the key with a first read.
fn open_conn(path: &Path, flags: OpenFlags, key: &[u8]) -> Result<Connection, VaultError> {
    let conn = Connection::open_with_flags(path, flags | OpenFlags::SQLITE_OPEN_NO_MUTEX)?;
    // A wrong key is reported as VaultError::WrongKey; SQLCipher's own
    // "hmac check failed" log lines would only be noise.
    conn.execute_batch("PRAGMA cipher_log_level = NONE;")?;
    conn.execute_batch(&key_pragma(key))?;
    // Ask SQLCipher to wipe the memory it frees, key material included.
    conn.execute_batch("PRAGMA cipher_memory_security = ON;")?;
    // Without this, SQLite throws a statement's program away and parses it
    // again whenever other values are bound to it, so a prepared statement
    // saves nothing. It does so to plan for the values, from statistics
    // (ANALYZE) no vault has.
    conn.set_db_config(DbConfig::SQLITE_DBCONFIG_ENABLE_QPSG, true)?;
    // Another process (`import-strata` beside the server) may hold the
    // write lock for a moment: wait for it rather than fail.
    conn.busy_timeout(std::time::Duration::from_secs(10))?;

    // The first read is where a wrong key shows up.
    match conn.query_row("SELECT count(*) FROM sqlite_master", [], |r| {
        r.get::<_, i64>(0)
    }) {
        Ok(_) => Ok(conn),
        Err(rusqlite::Error::SqliteFailure(e, _)) if e.code == ErrorCode::NotADatabase => {
            Err(VaultError::WrongKey)
        }
        Err(e) => Err(e.into()),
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

fn migrate(conn: &Connection, domain: Domain) -> Result<(), VaultError> {
    let current: i64 = conn.query_row("PRAGMA user_version", [], |r| r.get(0))?;
    let known = domain.migrations().len();
    if current as usize > known {
        // Written by a newer nuo-server: opening it could misread or damage it.
        return Err(VaultError::TooNew {
            domain: domain.as_str(),
            version: current,
            known,
        });
    }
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
    crate::health::MIGRATION,
];

#[cfg(test)]
mod tests {
    use super::*;

    fn key(b: u8) -> [u8; KEY_LEN] {
        [b; KEY_LEN]
    }

    #[test]
    fn prepared_statements_are_kept_when_other_values_are_bound() {
        let dir = tempfile::tempdir().unwrap();
        let v = Vaults::new(dir.path());
        v.unlock(Domain::Finance, &[7; KEY_LEN], true).unwrap();
        v.with_conn(Domain::Finance, |c| {
            // A view of five joined tables.
            let mut s = c.prepare("SELECT * FROM v_transactions WHERE id = ?1")?;
            for id in 1..=5 {
                assert!(!s.exists([id])?);
            }
            assert_eq!(s.get_status(rusqlite::StatementStatus::RePrepare), 0);
            Ok(())
        })
        .unwrap();
    }

    #[test]
    fn a_panic_leaves_the_vault_usable_and_lockable() {
        let dir = tempfile::tempdir().unwrap();
        let v = Vaults::new(dir.path());
        v.unlock(Domain::Finance, &key(1), true).unwrap();
        let panicked = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            v.with_conn(Domain::Finance, |c| {
                let tx = c.unchecked_transaction()?;
                tx.execute("INSERT INTO meta (key, value) VALUES ('half', 'done')", [])?;
                panic!("a bug");
                #[allow(unreachable_code)]
                Ok(())
            })
        }));
        assert!(panicked.is_err());
        let rows: i64 = v
            .with_conn(Domain::Finance, |c| {
                c.query_row("SELECT count(*) FROM meta", [], |r| r.get(0))
            })
            .unwrap();
        assert_eq!(rows, 0);
        v.lock_all();
        assert_eq!(v.state(Domain::Finance), VaultState::Locked);
    }

    /// `import-strata` opens the finance vault beside a running server: it
    /// must not migrate it, so a schema version other than this binary's
    /// is refused, and a wrong passphrase is the usual error.
    #[test]
    fn opening_beside_the_server_changes_nothing() {
        let dir = tempfile::tempdir().unwrap();
        let v = Vaults::new(dir.path());
        v.init(b"pass phrase", KdfParams::with_costs(64, 1, 1))
            .unwrap();
        assert!(matches!(
            v.open_beside_server(Domain::Finance, Secret::Passphrase(b"wrong")),
            Err(VaultError::WrongKey)
        ));
        v.open_beside_server(Domain::Finance, Secret::Passphrase(b"pass phrase"))
            .unwrap();
        assert_eq!(v.state(Domain::Finance), VaultState::Unlocked);
        assert_eq!(v.state(Domain::Chat), VaultState::Locked);
        // As if an older server had left the vault one migration behind.
        v.with_conn(Domain::Finance, |c| {
            let n = Domain::Finance.migrations().len() - 1;
            c.execute_batch(&format!("PRAGMA user_version = {n}"))
        })
        .unwrap();
        v.lock_all();
        assert!(matches!(
            v.open_beside_server(Domain::Finance, Secret::Passphrase(b"pass phrase")),
            Err(VaultError::OtherVersion { .. })
        ));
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
        // A wrong secret is refused even when everything is open, and
        // doesn't lock what is.
        assert!(matches!(
            v.unlock_all(Secret::Passphrase(b"nope")),
            Err(VaultError::WrongKey)
        ));
        for d in Domain::ALL {
            assert_eq!(v.state(d), VaultState::Unlocked);
        }
        v.unlock_all(Secret::Passphrase(b"four random words here"))
            .unwrap();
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
    fn a_wrong_secret_never_creates_a_missing_vault_even_when_others_are_open() {
        let dir = tempfile::tempdir().unwrap();
        let v = Vaults::new(dir.path());
        v.init(b"pw pw pw pw", cheap()).unwrap();
        v.unlock_all(Secret::Passphrase(b"pw pw pw pw")).unwrap();
        v.lock(Domain::Chat);
        std::fs::remove_file(v.path(Domain::Chat)).unwrap();
        assert!(matches!(
            v.unlock_all(Secret::Passphrase(b"wrong")),
            Err(VaultError::WrongKey)
        ));
        assert!(!v.path(Domain::Chat).exists());
        v.unlock_all(Secret::Passphrase(b"pw pw pw pw")).unwrap();
        v.lock_all();
        v.unlock_all(Secret::Passphrase(b"pw pw pw pw")).unwrap();
        assert_eq!(v.state(Domain::Chat), VaultState::Unlocked);
    }

    #[test]
    fn an_unfinished_init_says_so() {
        let dir = tempfile::tempdir().unwrap();
        let v = Vaults::new(dir.path());
        v.init(b"pw pw pw pw", cheap()).unwrap();
        std::fs::remove_file(KdfParams::path(dir.path())).unwrap();
        assert!(matches!(
            v.init(b"pw pw pw pw", cheap()),
            Err(VaultError::IncompleteSetup)
        ));
        std::fs::remove_dir_all(dir.path().join("vaults")).unwrap();
        v.init(b"pw pw pw pw", cheap()).unwrap();
        assert!(!dir.path().join("kdf.json.tmp").exists());
    }

    #[test]
    fn a_busy_vault_does_not_block_the_others() {
        let dir = tempfile::tempdir().unwrap();
        let v = std::sync::Arc::new(Vaults::new(dir.path()));
        v.init(b"pw pw pw pw", cheap()).unwrap();
        v.unlock_all(Secret::Passphrase(b"pw pw pw pw")).unwrap();
        let (started_tx, started_rx) = std::sync::mpsc::channel();
        let (release_tx, release_rx) = std::sync::mpsc::channel::<()>();
        let busy = {
            let v = v.clone();
            std::thread::spawn(move || {
                v.with_conn(Domain::Finance, |_| {
                    started_tx.send(()).unwrap();
                    release_rx.recv().unwrap();
                    Ok(())
                })
                .unwrap()
            })
        };
        started_rx.recv().unwrap();
        // Finance is held; the rest still answer.
        assert_eq!(v.state(Domain::Finance), VaultState::Unlocked);
        v.with_conn(Domain::Chat, |c| c.execute_batch("SELECT 1"))
            .unwrap();
        v.lock(Domain::Health);
        release_tx.send(()).unwrap();
        busy.join().unwrap();
    }

    #[test]
    fn refuses_a_vault_from_a_newer_server() {
        let dir = tempfile::tempdir().unwrap();
        let v = Vaults::new(dir.path());
        v.unlock(Domain::Health, &key(1), true).unwrap();
        v.with_conn(Domain::Health, |c| {
            c.execute_batch("PRAGMA user_version = 999")
        })
        .unwrap();
        v.lock(Domain::Health);
        assert!(matches!(
            v.unlock(Domain::Health, &key(1), false),
            Err(VaultError::TooNew { version: 999, .. })
        ));
        assert_eq!(v.state(Domain::Health), VaultState::Locked);
    }

    #[test]
    fn concurrent_unlocks_create_a_missing_vault_once() {
        let dir = tempfile::tempdir().unwrap();
        let v = std::sync::Arc::new(Vaults::new(dir.path()));
        v.init(b"pw pw pw pw", cheap()).unwrap();
        std::fs::remove_file(v.path(Domain::Chat)).unwrap();
        let threads: Vec<_> = (0..4)
            .map(|_| {
                let v = v.clone();
                std::thread::spawn(move || v.unlock_all(Secret::Passphrase(b"pw pw pw pw")))
            })
            .collect();
        for t in threads {
            t.join().unwrap().unwrap();
        }
        assert_eq!(v.state(Domain::Chat), VaultState::Unlocked);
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
