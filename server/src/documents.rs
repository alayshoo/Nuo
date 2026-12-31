//! The user's docs: Markdown documents in folders, with the files
//! (pictures, mostly) they show. In the app they are "docs"; here,
//! documents, to tell them from the notes on the wall (`notepad`).
//!
//! They have a vault of their own, so their files never hold up the calendar.
//!
//! **Sync.** Every change to a document gives it the next revision, `rev`,
//! and a document deleted for good leaves its id with one ([`since`]). A
//! device keeps the last revision it saw and asks for what came after. The
//! vault's `epoch` tells one vault from another: a device that knows another
//! epoch, or a revision this vault never reached, is sent everything again.
//! Revisions and ids follow the clock, so a vault restored from a backup never
//! gives out one that a device knows as something else, and a device tells what
//! the vault lost and makes it again, under a `key` every device would use.
//!
//! **Changes on two devices.** A change to the text comes with the digest of
//! the text it was made from ([`DocumentPatch::was`]). If the document says
//! something else by now, the change takes it, and what it said becomes a
//! document of its own beside it, so neither is lost. A name or folder just
//! takes the last one given.
//!
//! **Files** are kept once each by their SHA-256, which a device sends
//! before the document that shows them. A document names each by the relative
//! path its Markdown has (`attachments/cat.png`). One no document has any
//! more goes a day later.

use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

pub const MIGRATIONS: &[&str] = &["
    CREATE TABLE sync (
        one INTEGER PRIMARY KEY CHECK (one = 1),
        epoch TEXT NOT NULL,
        rev INTEGER NOT NULL
    );
    INSERT INTO sync VALUES (1, lower(hex(randomblob(16))), 0);
    CREATE TABLE documents (
        id INTEGER PRIMARY KEY,     -- never one a document deleted had: see insert
        key TEXT UNIQUE,            -- the device's own name for one it made, so one sent twice is made once
        name TEXT NOT NULL,
        folder TEXT NOT NULL,       -- 'Work/Ideas'; '' for none
        body TEXT NOT NULL,
        trashed_at INTEGER,         -- ms; null unless it's in the bin
        rev INTEGER NOT NULL UNIQUE,
        created_at INTEGER NOT NULL,
        updated_at INTEGER NOT NULL
    );
    CREATE TABLE gone (id INTEGER PRIMARY KEY, rev INTEGER NOT NULL);
    CREATE INDEX gone_rev ON gone(rev);
    CREATE TABLE files (
        hash TEXT PRIMARY KEY,      -- SHA-256, hex
        bytes BLOB NOT NULL,
        added_at INTEGER NOT NULL
    );
    CREATE TABLE document_files (
        document_id INTEGER NOT NULL REFERENCES documents(id) ON DELETE CASCADE,
        name TEXT NOT NULL,
        hash TEXT NOT NULL REFERENCES files(hash),
        PRIMARY KEY (document_id, name)
    );
    CREATE INDEX document_files_hash ON document_files(hash);
    CREATE VIRTUAL TABLE document_search USING fts5(
        name, body,
        tokenize = 'unicode61 remove_diacritics 2'
    );
    INSERT INTO document_search (document_search, rank) VALUES ('secure-delete', 1);
    CREATE TRIGGER document_search_insert AFTER INSERT ON documents BEGIN
        INSERT INTO document_search (rowid, name, body) VALUES (new.id, new.name, new.body);
    END;
    CREATE TRIGGER document_search_update AFTER UPDATE OF name, body ON documents BEGIN
        UPDATE document_search SET name = new.name, body = new.body WHERE rowid = new.id;
    END;
    CREATE TRIGGER document_search_delete AFTER DELETE ON documents BEGIN
        DELETE FROM document_search WHERE rowid = old.id;
    END"];

/// How long a document stays in the bin.
pub const BIN_DAYS: i64 = 30;
pub const MAX_NAME_CHARS: usize = 200;
pub const MAX_FOLDER_CHARS: usize = 500;
pub const MAX_BODY_CHARS: usize = 1_000_000;
pub const MAX_FILES: usize = 500;
pub const MAX_FILE_NAME_CHARS: usize = 300;
pub const MAX_FILE_BYTES: usize = 20 * 1024 * 1024;
/// A page of [`since`] stops after the document that takes it past this.
const PAGE_BYTES: usize = 4 * 1024 * 1024;
const DAY_MS: i64 = 24 * 60 * 60 * 1000;

#[derive(Debug, thiserror::Error)]
pub enum DocumentError {
    #[error("{0}")]
    Invalid(String),
    #[error("not found")]
    NotFound,
    /// It shows a file the server doesn't have: the device sends it, then the document again.
    #[error("{0}")]
    FileMissing(String),
    #[error(transparent)]
    Db(#[from] rusqlite::Error),
}

fn invalid(s: impl Into<String>) -> DocumentError {
    DocumentError::Invalid(s.into())
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct DocumentFile {
    /// As the Markdown links to it, from the document: `attachments/cat.png`.
    pub name: String,
    pub hash: String,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct Document {
    pub id: i64,
    /// What the device that made it called it.
    pub key: Option<String>,
    pub name: String,
    pub folder: String,
    pub body: String,
    pub files: Vec<DocumentFile>,
    pub trashed: bool,
    pub rev: i64,
    pub created_at: i64,
    pub updated_at: i64,
}

#[derive(Debug, Default, Clone, PartialEq, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct DocumentInput {
    pub name: String,
    #[serde(default)]
    pub folder: String,
    #[serde(default)]
    pub body: String,
    #[serde(default)]
    pub files: Vec<DocumentFile>,
    #[serde(default)]
    pub trashed: bool,
}

/// What changes: a field left out stays as it is.
#[derive(Debug, Default, Clone, PartialEq, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct DocumentPatch {
    pub name: Option<String>,
    pub folder: Option<String>,
    pub body: Option<String>,
    pub files: Option<Vec<DocumentFile>>,
    pub trashed: Option<bool>,
    /// SHA-256 (hex) of the text `body` was made from; without it, `body` just replaces what's there.
    pub was: Option<String>,
}

/// What changed after a revision a device has.
#[derive(Debug, Serialize)]
pub struct Changes {
    pub epoch: String,
    /// What to ask from next time.
    pub rev: i64,
    /// Everything there is comes, starting with this page: what the device has that isn't in it is gone.
    pub fresh: bool,
    /// There's more to ask for now.
    pub more: bool,
    pub documents: Vec<Document>,
    pub gone: Vec<i64>,
}

pub fn digest(bytes: &[u8]) -> String {
    hex::encode(Sha256::digest(bytes))
}

fn check_name(s: &str) -> Result<String, DocumentError> {
    let s: String = s
        .chars()
        .map(|c| {
            if c.is_control() || matches!(c, '\u{2028}' | '\u{2029}') {
                ' '
            } else {
                c
            }
        })
        .collect();
    let s = s.trim();
    if s.chars().count() > MAX_NAME_CHARS {
        return Err(invalid(format!("name: up to {MAX_NAME_CHARS} characters")));
    }
    Ok(s.into())
}

/// The parts of a relative path; None if it could lead anywhere but below where it starts.
fn below(path: &str) -> Option<Vec<&str>> {
    let parts: Vec<&str> = path.split('/').collect();
    parts
        .iter()
        .all(|p| {
            !p.trim().is_empty()
                && *p != "."
                && *p != ".."
                && !p.contains(['\\', ':'])
                && !p.chars().any(char::is_control)
        })
        .then_some(parts)
}

fn check_folder(s: &str) -> Result<String, DocumentError> {
    if s.is_empty() {
        return Ok(String::new());
    }
    if s.chars().count() > MAX_FOLDER_CHARS {
        return Err(invalid(format!(
            "folder: up to {MAX_FOLDER_CHARS} characters"
        )));
    }
    let parts = below(s).ok_or_else(|| invalid("folder: names with / between them"))?;
    Ok(parts.iter().map(|p| p.trim()).collect::<Vec<_>>().join("/"))
}

fn check_body(s: &str) -> Result<(), DocumentError> {
    if s.chars().count() > MAX_BODY_CHARS {
        return Err(invalid(format!("body: up to {MAX_BODY_CHARS} characters")));
    }
    Ok(())
}

pub fn is_hash(s: &str) -> bool {
    s.len() == 64
        && s.bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

fn check_files(files: &[DocumentFile]) -> Result<(), DocumentError> {
    if files.len() > MAX_FILES {
        return Err(invalid(format!("files: up to {MAX_FILES}")));
    }
    let mut seen = std::collections::HashSet::new();
    for f in files {
        if !is_hash(&f.hash) {
            return Err(invalid("a file's hash: 64 hex digits"));
        }
        if f.name.chars().count() > MAX_FILE_NAME_CHARS || below(&f.name).is_none() {
            return Err(invalid("a file's name: a path below the document"));
        }
        if !seen.insert(&f.name) {
            return Err(invalid("files: each name once"));
        }
    }
    Ok(())
}

fn next_rev(c: &Connection, now: i64) -> rusqlite::Result<i64> {
    c.query_row(
        "UPDATE sync SET rev = MAX(rev + 1, ?1) RETURNING rev",
        [now],
        |r| r.get(0),
    )
}

const SELECT: &str = "SELECT id, name, folder, body, trashed_at IS NOT NULL, rev, created_at, updated_at, key FROM documents";

fn row(r: &rusqlite::Row<'_>) -> rusqlite::Result<Document> {
    Ok(Document {
        id: r.get(0)?,
        name: r.get(1)?,
        folder: r.get(2)?,
        body: r.get(3)?,
        files: Vec::new(),
        trashed: r.get(4)?,
        rev: r.get(5)?,
        created_at: r.get(6)?,
        updated_at: r.get(7)?,
        key: r.get(8)?,
    })
}

fn files_of(c: &Connection, id: i64) -> rusqlite::Result<Vec<DocumentFile>> {
    let mut s = c.prepare_cached(
        "SELECT name, hash FROM document_files WHERE document_id = ?1 ORDER BY rowid",
    )?;
    s.query_map([id], |r| {
        Ok(DocumentFile {
            name: r.get(0)?,
            hash: r.get(1)?,
        })
    })?
    .collect()
}

fn set_files(c: &Connection, id: i64, files: &[DocumentFile]) -> Result<(), DocumentError> {
    c.execute("DELETE FROM document_files WHERE document_id = ?1", [id])?;
    for f in files {
        let n = c.execute(
            "INSERT INTO document_files (document_id, name, hash) SELECT ?1, ?2, hash FROM files WHERE hash = ?3",
            params![id, f.name, f.hash],
        )?;
        if n == 0 {
            return Err(DocumentError::FileMissing(f.hash.clone()));
        }
    }
    Ok(())
}

pub fn document(c: &Connection, id: i64) -> Result<Document, DocumentError> {
    let mut d = c
        .query_row(&format!("{SELECT} WHERE id = ?1"), [id], row)
        .optional()?
        .ok_or(DocumentError::NotFound)?;
    d.files = files_of(c, id)?;
    Ok(d)
}

fn begin(c: &Connection) -> rusqlite::Result<rusqlite::Transaction<'_>> {
    // Immediate: nothing can come between reading a document and writing it.
    rusqlite::Transaction::new_unchecked(c, rusqlite::TransactionBehavior::Immediate)
}

fn insert(
    c: &Connection,
    i: &DocumentInput,
    key: Option<&str>,
    now: i64,
) -> Result<i64, DocumentError> {
    let (name, folder) = (check_name(&i.name)?, check_folder(&i.folder)?);
    check_body(&i.body)?;
    check_files(&i.files)?;
    let rev = next_rev(c, now)?;
    c.execute(
        "INSERT INTO documents (id, key, name, folder, body, trashed_at, rev, created_at, updated_at)
         VALUES (MAX(?7 / 1000, 1 + (SELECT COALESCE(MAX(id), 0) FROM (SELECT id FROM documents UNION ALL SELECT id FROM gone))),
                 ?1, ?2, ?3, ?4, ?5, ?6, ?7, ?7)",
        params![
            key,
            name,
            folder,
            i.body,
            i.trashed.then_some(now),
            rev,
            now
        ],
    )?;
    let id = c.last_insert_rowid();
    set_files(c, id, &i.files)?;
    Ok(id)
}

/// Makes a document, only once for each `key`: asked again, as when the first
/// answer got lost on its way, it's the one made then, as it is now.
pub fn create_once(
    c: &Connection,
    i: &DocumentInput,
    key: Option<&str>,
    now: i64,
) -> Result<Document, DocumentError> {
    let tx = begin(c)?;
    if let Some(key) = key {
        let sound = (8..=64).contains(&key.len())
            && key.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-');
        if !sound {
            return Err(invalid("key: 8 to 64 letters, digits and dashes"));
        }
        let made = tx
            .query_row("SELECT id FROM documents WHERE key = ?1", [key], |r| {
                r.get(0)
            })
            .optional()?;
        if let Some(id) = made {
            return document(&tx, id);
        }
    }
    let id = insert(&tx, i, key, now)?;
    tx.commit()?;
    document(c, id)
}

const OTHER: &str = " (other version)";

/// Changes a document. Its text changed meanwhile by another device isn't
/// lost: it's kept in a document of its own (see the top of this file).
pub fn change(
    c: &Connection,
    id: i64,
    p: &DocumentPatch,
    now: i64,
) -> Result<Document, DocumentError> {
    let tx = begin(c)?;
    let was = document(&tx, id)?;
    let name = p.name.as_deref().map(check_name).transpose()?;
    let folder = p.folder.as_deref().map(check_folder).transpose()?;
    if let Some(b) = &p.body {
        check_body(b)?;
        let changed_there = p
            .was
            .as_ref()
            .is_some_and(|w| *w != digest(was.body.as_bytes()));
        if changed_there && *b != was.body {
            let kept: String = was
                .name
                .chars()
                .take(MAX_NAME_CHARS - OTHER.len())
                .collect();
            let beside = DocumentInput {
                name: format!("{kept}{OTHER}"),
                folder: was.folder.clone(),
                body: was.body.clone(),
                files: was.files.clone(),
                trashed: was.trashed,
            };
            insert(&tx, &beside, None, now)?;
        }
    }
    if let Some(f) = &p.files {
        check_files(f)?;
    }
    let next = Document {
        name: name.unwrap_or_else(|| was.name.clone()),
        folder: folder.unwrap_or_else(|| was.folder.clone()),
        body: p.body.clone().unwrap_or_else(|| was.body.clone()),
        files: p.files.clone().unwrap_or_else(|| was.files.clone()),
        trashed: p.trashed.unwrap_or(was.trashed),
        ..was.clone()
    };
    // Sent again after its answer got lost, it's no change.
    if next == was {
        return Ok(was);
    }
    // Moved or binned, it wasn't edited.
    let edited = next.body != was.body || next.name != was.name;
    let rev = next_rev(&tx, now)?;
    tx.execute(
        "UPDATE documents SET name = ?2, folder = ?3, body = ?4, rev = ?6, updated_at = ?7,
            trashed_at = CASE WHEN ?5 THEN COALESCE(trashed_at, ?8) END WHERE id = ?1",
        params![
            id,
            next.name,
            next.folder,
            next.body,
            next.trashed,
            rev,
            if edited { now } else { was.updated_at },
            now
        ],
    )?;
    if next.files != was.files {
        set_files(&tx, id, &next.files)?;
    }
    tx.commit()?;
    document(c, id)
}

fn remove(c: &Connection, id: i64, now: i64) -> rusqlite::Result<bool> {
    if c.execute("DELETE FROM documents WHERE id = ?1", [id])? == 0 {
        return Ok(false);
    }
    let rev = next_rev(c, now)?;
    c.execute("INSERT INTO gone (id, rev) VALUES (?1, ?2)", [id, rev])?;
    Ok(true)
}

/// Deletes a document for good.
pub fn delete(c: &Connection, id: i64, now: i64) -> Result<(), DocumentError> {
    let tx = begin(c)?;
    if !remove(&tx, id, now)? {
        return Err(DocumentError::NotFound);
    }
    tx.commit()?;
    Ok(())
}

/// Empties the bin of what has been there [`BIN_DAYS`] days, and drops the
/// files no document has had for a day (one just sent is about to be named).
pub fn tidy(c: &Connection, now: i64) -> rusqlite::Result<()> {
    let tx = begin(c)?;
    let old: Vec<i64> = tx
        .prepare_cached("SELECT id FROM documents WHERE trashed_at <= ?1")?
        .query_map([now - BIN_DAYS * DAY_MS], |r| r.get(0))?
        .collect::<Result<_, _>>()?;
    for id in old {
        remove(&tx, id, now)?;
    }
    tx.execute(
        "DELETE FROM files WHERE added_at <= ?1
            AND NOT EXISTS (SELECT 1 FROM document_files f WHERE f.hash = files.hash)",
        [now - DAY_MS],
    )?;
    tx.commit()
}

/// What changed after `rev` of the vault `epoch`, a page at a time.
pub fn since(c: &Connection, epoch: Option<&str>, rev: i64) -> rusqlite::Result<Changes> {
    // One reading: a change halfway through would be told of and then skipped.
    let tx = c.unchecked_transaction()?;
    let (own, last): (String, i64) = tx.query_row("SELECT epoch, rev FROM sync", [], |r| {
        Ok((r.get(0)?, r.get(1)?))
    })?;
    let fresh = epoch != Some(own.as_str()) || rev > last || rev <= 0;
    let from = if fresh { 0 } else { rev };
    let mut documents = Vec::new();
    let mut size = 0;
    let mut more = false;
    {
        let mut s = tx.prepare_cached(&format!("{SELECT} WHERE rev > ?1 ORDER BY rev"))?;
        let mut rows = s.query([from])?;
        while let Some(r) = rows.next()? {
            if size > PAGE_BYTES {
                more = true;
                break;
            }
            let mut d = row(r)?;
            d.files = files_of(&tx, d.id)?;
            size += d.body.len() + 200 * (1 + d.files.len());
            documents.push(d);
        }
    }
    let to = match documents.last() {
        Some(d) if more => d.rev,
        _ => last,
    };
    let gone = tx
        .prepare_cached("SELECT id FROM gone WHERE rev > ?1 AND rev <= ?2")?
        .query_map([from, to], |r| r.get(0))?
        .collect::<Result<_, _>>()?;
    Ok(Changes {
        epoch: own,
        rev: to,
        fresh,
        more,
        documents,
        gone,
    })
}

/// Keeps a file under its digest, `hash`.
pub fn put_file(c: &Connection, hash: &str, bytes: &[u8], now: i64) -> Result<(), DocumentError> {
    if bytes.is_empty() || bytes.len() > MAX_FILE_BYTES {
        return Err(invalid(format!(
            "a file: 1 byte to {} MB",
            MAX_FILE_BYTES / (1024 * 1024)
        )));
    }
    if digest(bytes) != hash {
        return Err(invalid("the file isn't the one its hash says"));
    }
    c.execute(
        "INSERT INTO files (hash, bytes, added_at) VALUES (?1, ?2, ?3)
         ON CONFLICT(hash) DO UPDATE SET added_at = excluded.added_at",
        params![hash, bytes, now],
    )?;
    Ok(())
}

pub fn file(c: &Connection, hash: &str) -> Result<Vec<u8>, DocumentError> {
    c.query_row("SELECT bytes FROM files WHERE hash = ?1", [hash], |r| {
        r.get(0)
    })
    .optional()?
    .ok_or(DocumentError::NotFound)
}

/// A document in a list: no text but what matched.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct Found {
    pub id: i64,
    pub name: String,
    pub folder: String,
    pub updated_at: i64,
    pub chars: i64,
    pub snippet: Option<String>,
}

/// The documents not in the bin: those with the words of `search`, best
/// first, or all of them, latest changed first; only those in `folder` or
/// below it, if given. How many there are, and the first `limit`.
pub fn find(
    c: &Connection,
    search: Option<&str>,
    folder: Option<&str>,
    limit: usize,
) -> rusqlite::Result<(usize, Vec<Found>)> {
    let folder = folder
        .map(|f| f.trim_matches('/'))
        .filter(|f| !f.is_empty());
    let one = |r: &rusqlite::Row<'_>| {
        Ok(Found {
            id: r.get(0)?,
            name: r.get(1)?,
            folder: r.get(2)?,
            updated_at: r.get(3)?,
            chars: r.get(4)?,
            snippet: r.get(5)?,
        })
    };
    let inside = |f: &Found| {
        folder.is_none_or(|w| {
            f.folder == w
                || f.folder
                    .strip_prefix(w)
                    .is_some_and(|rest| rest.starts_with('/'))
        })
    };
    let words = match search {
        Some(s) => match crate::search::fts_query(s, " ") {
            Some(q) => Some(q),
            None => return Ok((0, Vec::new())),
        },
        None => None,
    };
    let all: Vec<Found> = match words {
        Some(q) => c
            .prepare_cached(
                "SELECT d.id, d.name, d.folder, d.updated_at, length(d.body),
                    snippet(document_search, 1, '', '', '…', 24)
                 FROM document_search JOIN documents d ON d.id = document_search.rowid
                 WHERE document_search MATCH ?1 AND d.trashed_at IS NULL
                 ORDER BY bm25(document_search, 5.0, 1.0)",
            )?
            .query_map([q], one)?
            .collect::<Result<_, _>>()?,
        None => c
            .prepare_cached(
                "SELECT id, name, folder, updated_at, length(body), NULL FROM documents
                 WHERE trashed_at IS NULL ORDER BY updated_at DESC, id DESC",
            )?
            .query_map([], one)?
            .collect::<Result<_, _>>()?,
    };
    let found: Vec<Found> = all.into_iter().filter(inside).collect();
    let total = found.len();
    Ok((total, found.into_iter().take(limit).collect()))
}

/// What [`marked`] puts before each match.
pub const MARK: char = '\u{1}';

/// The text of a document with a [`MARK`] before every word of it that
/// `search` matches; none if it doesn't.
pub fn marked(c: &Connection, id: i64, search: &str) -> rusqlite::Result<Option<String>> {
    let Some(q) = crate::search::fts_query(search, " ") else {
        return Ok(None);
    };
    c.prepare_cached(
        "SELECT highlight(document_search, 1, char(1), '') FROM document_search
         WHERE document_search MATCH ?1 AND rowid = ?2",
    )?
    .query_row(params![q, id], |r| r.get(0))
    .optional()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn db() -> Connection {
        let c = Connection::open_in_memory().unwrap();
        c.execute_batch("PRAGMA foreign_keys = ON").unwrap();
        for m in MIGRATIONS {
            c.execute_batch(m).unwrap();
        }
        c
    }

    fn doc(name: &str, folder: &str, body: &str) -> DocumentInput {
        DocumentInput {
            name: name.into(),
            folder: folder.into(),
            body: body.into(),
            ..Default::default()
        }
    }

    fn body(text: &str, was: Option<&str>) -> DocumentPatch {
        DocumentPatch {
            body: Some(text.into()),
            was: was.map(|w| digest(w.as_bytes())),
            ..Default::default()
        }
    }

    #[test]
    fn a_device_is_told_only_what_it_has_not_seen() {
        let c = db();
        let a = create_once(&c, &doc("A", "", "one"), Some("key-aaaa"), 1).unwrap();
        assert_eq!(
            create_once(&c, &doc("A", "", "one"), Some("key-aaaa"), 2).unwrap(),
            a
        );
        let b = create_once(&c, &doc("B", "Work", "two"), None, 2).unwrap();
        let all = since(&c, None, 0).unwrap();
        assert!(all.fresh && !all.more);
        assert_eq!(all.documents.len(), 2);
        let none = since(&c, Some(&all.epoch), all.rev).unwrap();
        assert!(!none.fresh && none.documents.is_empty() && none.gone.is_empty());
        change(&c, a.id, &body("three", Some("one")), 3).unwrap();
        delete(&c, b.id, 4).unwrap();
        let new = since(&c, Some(&all.epoch), all.rev).unwrap();
        assert_eq!(new.documents.len(), 1);
        assert_eq!(new.documents[0].body, "three");
        assert_eq!(new.gone, [b.id]);
        // Another vault's device, or one ahead of a vault restored from a backup, starts over.
        assert!(since(&c, Some("other"), new.rev).unwrap().fresh);
        assert!(since(&c, Some(&all.epoch), new.rev + 1).unwrap().fresh);
    }

    #[test]
    fn a_restored_vault_gives_no_id_or_revision_out_again() {
        let c = db();
        let now = 1_800_000_000_000;
        let a = create_once(&c, &doc("A", "", ""), None, now).unwrap();
        let b = create_once(&c, &doc("B", "", ""), None, now).unwrap();
        assert!(b.id > a.id && b.rev > a.rev);
        delete(&c, b.id, now).unwrap();
        let d = create_once(&c, &doc("D", "", ""), None, now).unwrap();
        assert!(d.id > b.id);
        // As if from a backup taken before any of it, a while later.
        let c = db();
        let e = create_once(&c, &doc("E", "", ""), None, now + 60_000).unwrap();
        assert!(e.id > d.id && e.rev > d.rev);
    }

    #[test]
    fn pages_of_changes_leave_nothing_out() {
        let c = db();
        let big = "x".repeat(900_000);
        for i in 0..12 {
            create_once(&c, &doc(&format!("{i}"), "", &big), None, i).unwrap();
        }
        delete(&c, 3, 20).unwrap();
        let (mut epoch, mut rev, mut seen, mut gone) = (None, 0, Vec::new(), Vec::new());
        loop {
            let p = since(&c, epoch.as_deref(), rev).unwrap();
            assert_eq!(p.fresh, epoch.is_none());
            seen.extend(p.documents.iter().map(|d| d.id));
            gone.extend(p.gone);
            (epoch, rev) = (Some(p.epoch), p.rev);
            if !p.more {
                break;
            }
        }
        assert_eq!(seen, [1, 2, 4, 5, 6, 7, 8, 9, 10, 11, 12]);
        assert_eq!(gone, [3]);
    }

    #[test]
    fn text_changed_on_two_devices_is_kept_twice() {
        let c = db();
        let d = create_once(&c, &doc("Plan", "Work", "start"), None, 1).unwrap();
        change(&c, d.id, &body("from the laptop", Some("start")), 2).unwrap();
        let now = change(&c, d.id, &body("from the desk", Some("start")), 3).unwrap();
        assert_eq!(now.body, "from the desk");
        let all = since(&c, None, 0).unwrap().documents;
        assert_eq!(all.len(), 2);
        let other = all.iter().find(|x| x.id != d.id).unwrap();
        assert_eq!(other.name, "Plan (other version)");
        assert_eq!(other.folder, "Work");
        assert_eq!(other.body, "from the laptop");
        // The same change sent again, its answer lost, makes no third.
        let again = change(&c, d.id, &body("from the desk", Some("start")), 4).unwrap();
        assert_eq!(again, now);
        assert_eq!(since(&c, None, 0).unwrap().documents.len(), 2);
        // A move beside it doesn't touch the text.
        let moved = DocumentPatch {
            folder: Some("Home".into()),
            ..Default::default()
        };
        let m = change(&c, d.id, &moved, 5).unwrap();
        assert_eq!((m.folder.as_str(), m.updated_at), ("Home", now.updated_at));
    }

    #[test]
    fn files_are_kept_while_a_document_has_them() {
        let c = db();
        let hash = digest(b"cat");
        let mut i = doc("Cats", "", "![](attachments/cat.png)");
        i.files = vec![DocumentFile {
            name: "attachments/cat.png".into(),
            hash: hash.clone(),
        }];
        assert!(matches!(
            create_once(&c, &i, None, 1),
            Err(DocumentError::FileMissing(h)) if h == hash
        ));
        assert_eq!(since(&c, None, 0).unwrap().documents.len(), 0);
        assert!(put_file(&c, &hash, b"dog", 1).is_err());
        put_file(&c, &hash, b"cat", 1).unwrap();
        tidy(&c, 2).unwrap();
        let d = create_once(&c, &i, None, 3).unwrap();
        assert_eq!(d.files, i.files);
        tidy(&c, 5 * DAY_MS).unwrap();
        assert_eq!(file(&c, &hash).unwrap(), b"cat");
        let bin = DocumentPatch {
            trashed: Some(true),
            ..Default::default()
        };
        change(&c, d.id, &bin, 5 * DAY_MS).unwrap();
        tidy(&c, 34 * DAY_MS).unwrap();
        assert!(document(&c, d.id).unwrap().trashed);
        tidy(&c, 35 * DAY_MS).unwrap();
        assert!(matches!(document(&c, d.id), Err(DocumentError::NotFound)));
        assert!(matches!(file(&c, &hash), Err(DocumentError::NotFound)));
        assert_eq!(since(&c, None, 0).unwrap().gone, [d.id]);
    }

    #[test]
    fn paths_stay_below_where_they_start() {
        let c = db();
        for folder in ["..", "a/../b", "/a", "a//b", "a/", "C:/a", "a\\b", "."] {
            assert!(
                matches!(
                    create_once(&c, &doc("x", folder, ""), None, 1),
                    Err(DocumentError::Invalid(_))
                ),
                "{folder}"
            );
        }
        let hash = digest(b"cat");
        put_file(&c, &hash, b"cat", 1).unwrap();
        for name in ["../cat.png", "/etc/cat.png", "a/../../cat.png", ""] {
            let mut i = doc("x", "", "");
            i.files = vec![DocumentFile {
                name: name.into(),
                hash: hash.clone(),
            }];
            assert!(create_once(&c, &i, None, 1).is_err(), "{name}");
        }
    }

    #[test]
    fn words_are_found_without_their_accents_and_not_in_the_bin() {
        let c = db();
        create_once(&c, &doc("Férias", "Home/Trips", "Amanhã no Porto"), None, 1).unwrap();
        let b = create_once(&c, &doc("Porto", "Work", "wine"), None, 2).unwrap();
        create_once(&c, &doc("Other", "Homely", "nothing"), None, 3).unwrap();
        let names = |s: Option<&str>, f: Option<&str>| -> Vec<String> {
            find(&c, s, f, 10)
                .unwrap()
                .1
                .into_iter()
                .map(|f| f.name)
                .collect()
        };
        assert_eq!(names(Some("porto"), None), ["Porto", "Férias"]);
        assert_eq!(names(Some("amanha"), None), ["Férias"]);
        assert_eq!(names(None, Some("Home")), ["Férias"]);
        assert!(names(Some("\"*"), None).is_empty());
        let bin = DocumentPatch {
            trashed: Some(true),
            ..Default::default()
        };
        change(&c, b.id, &bin, 4).unwrap();
        assert_eq!(names(Some("porto"), None), ["Férias"]);
        change(&c, 1, &body("Lisboa", None), 5).unwrap();
        assert!(names(Some("porto"), None).is_empty());
    }
}
