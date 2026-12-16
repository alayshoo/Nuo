//! Search over past conversations, in the chat vault.
//!
//! A full-text index (SQLite FTS5) holds what the user wrote and what the
//! model answered; tool calls and their results are left out, so a search
//! finds what was said, not the data a tool returned. Triggers keep it in
//! step with `messages`: a deleted conversation leaves the index with it,
//! and `secure-delete` removes its words from the index's pages too, as
//! the vault's `secure_delete` does for its tables.
//!
//! Words match without regard to case or accents ("amanha" finds
//! "amanhã"), and longer ones by prefix ("viag" finds "viagem"). No
//! stemming: the user may write in any language.

use std::collections::HashMap;

use chrono::{Local, NaiveDate, TimeZone};
use rusqlite::{Connection, OptionalExtension, params};
use serde::Serialize;

pub const MIGRATION: &str = "
CREATE VIRTUAL TABLE message_search USING fts5(
    text,
    tokenize = 'unicode61 remove_diacritics 2'
);
INSERT INTO message_search (message_search, rank) VALUES ('secure-delete', 1);
INSERT INTO message_search (rowid, text)
    SELECT id, content FROM messages
    WHERE role IN ('user', 'assistant') AND content IS NOT NULL AND content <> '';
CREATE TRIGGER message_search_insert AFTER INSERT ON messages
WHEN new.role IN ('user', 'assistant') AND new.content IS NOT NULL AND new.content <> ''
BEGIN
    INSERT INTO message_search (rowid, text) VALUES (new.id, new.content);
END;
CREATE TRIGGER message_search_delete AFTER DELETE ON messages
BEGIN
    DELETE FROM message_search WHERE rowid = old.id;
END";

/// Words of a query that count; more are ignored.
pub const MAX_TERMS: usize = 12;
/// Conversations a search returns, at most.
pub const MAX_CONVERSATIONS: usize = 20;
/// Matching messages shown per conversation.
const HITS_PER_CONVERSATION: usize = 3;
/// Matches looked at before grouping them by conversation.
const CANDIDATES: i64 = 300;
/// Words around a match in a snippet.
const SNIPPET_WORDS: i64 = 16;

#[derive(Debug, Clone, Default)]
pub struct Filter {
    /// Leave this conversation out (the one the model is in).
    pub exclude: Option<i64>,
    /// Only messages written on or after this day (server's local time).
    pub since: Option<NaiveDate>,
    /// Only messages written on or before this day.
    pub until: Option<NaiveDate>,
    /// Conversations to return, 1 to `MAX_CONVERSATIONS`.
    pub limit: usize,
}

#[derive(Debug, Serialize, PartialEq)]
pub struct Hit {
    pub message_id: i64,
    pub role: String,
    pub created_at: i64,
    /// The words around the match, the matched ones between the marks given.
    pub snippet: String,
}

#[derive(Debug, Serialize, PartialEq)]
pub struct Found {
    pub conversation_id: i64,
    pub title: String,
    pub created_at: i64,
    pub updated_at: i64,
    /// Its best matches, best first. Empty when listing by date only.
    pub hits: Vec<Hit>,
}

/// The FTS5 query for what someone typed: each word (or "quoted phrase")
/// as a literal, so no character of theirs is read as query syntax. Words
/// of 3 or more characters match by prefix. None if nothing searchable.
fn fts_query(text: &str, joiner: &str) -> Option<String> {
    let mut terms = Vec::new();
    for (i, part) in text.split('"').enumerate() {
        let words: Vec<String> = part
            .split(|c: char| !c.is_alphanumeric())
            .filter(|w| !w.is_empty())
            .map(str::to_lowercase)
            .collect();
        if i % 2 == 1 {
            // Inside quotes: one phrase.
            if !words.is_empty() {
                terms.push(format!("\"{}\"", words.join(" ")));
            }
        } else {
            for w in words {
                let prefix = if w.chars().count() >= 3 { "*" } else { "" };
                terms.push(format!("\"{w}\"{prefix}"));
            }
        }
    }
    terms.truncate(MAX_TERMS);
    (!terms.is_empty()).then(|| terms.join(joiner))
}

fn day_start(day: NaiveDate) -> i64 {
    let midnight = day.and_hms_opt(0, 0, 0).expect("midnight exists");
    Local
        .from_local_datetime(&midnight)
        .earliest()
        // A day starting in a DST gap: its first hour is near enough.
        .unwrap_or_else(|| Local.from_utc_datetime(&midnight))
        .timestamp_millis()
}

/// The millisecond range `[from, to)` a filter's days cover.
fn range(filter: &Filter) -> (Option<i64>, Option<i64>) {
    (
        filter.since.map(day_start),
        filter.until.and_then(|d| d.succ_opt()).map(day_start),
    )
}

/// Conversations whose messages match `query`, best first, each with its
/// best few matches; `marks` go around the matched words in snippets.
/// With an empty query and a date range, the conversations active in it,
/// most recent first. If no message has every word, ones with any.
pub fn search(
    conn: &Connection,
    query: &str,
    filter: &Filter,
    marks: (&str, &str),
) -> rusqlite::Result<Vec<Found>> {
    let limit = filter.limit.clamp(1, MAX_CONVERSATIONS);
    let Some(all) = fts_query(query, " AND ") else {
        return by_date(conn, filter, limit);
    };
    let found = matching(conn, &all, filter, limit, marks)?;
    if !found.is_empty() {
        return Ok(found);
    }
    match fts_query(query, " OR ") {
        Some(any) if any != all => matching(conn, &any, filter, limit, marks),
        _ => Ok(found),
    }
}

fn matching(
    conn: &Connection,
    fts: &str,
    filter: &Filter,
    limit: usize,
    (open, close): (&str, &str),
) -> rusqlite::Result<Vec<Found>> {
    let (from, to) = range(filter);
    let mut stmt = conn.prepare(
        "SELECT m.conversation_id, c.title, c.created_at, c.updated_at,
                m.id, m.role, m.created_at,
                snippet(message_search, 0, ?2, ?3, '…', ?4)
         FROM message_search
         JOIN messages m ON m.id = message_search.rowid
         JOIN conversations c ON c.id = m.conversation_id
         WHERE message_search MATCH ?1
           AND (?5 IS NULL OR m.conversation_id <> ?5)
           AND (?6 IS NULL OR m.created_at >= ?6)
           AND (?7 IS NULL OR m.created_at < ?7)
         ORDER BY bm25(message_search), m.id DESC
         LIMIT ?8",
    )?;
    let rows = stmt.query_map(
        params![
            fts,
            open,
            close,
            SNIPPET_WORDS,
            filter.exclude,
            from,
            to,
            CANDIDATES
        ],
        |r| {
            Ok((
                Found {
                    conversation_id: r.get(0)?,
                    title: r.get(1)?,
                    created_at: r.get(2)?,
                    updated_at: r.get(3)?,
                    hits: Vec::new(),
                },
                Hit {
                    message_id: r.get(4)?,
                    role: r.get(5)?,
                    created_at: r.get(6)?,
                    snippet: r.get(7)?,
                },
            ))
        },
    )?;
    // Grouped by conversation, in the order of each one's best match.
    let mut found: Vec<Found> = Vec::new();
    let mut at: HashMap<i64, usize> = HashMap::new();
    for row in rows {
        let (conversation, hit) = row?;
        let i = match at.get(&conversation.conversation_id) {
            Some(&i) => i,
            None if found.len() < limit => {
                at.insert(conversation.conversation_id, found.len());
                found.push(conversation);
                found.len() - 1
            }
            None => continue,
        };
        if found[i].hits.len() < HITS_PER_CONVERSATION {
            found[i].hits.push(hit);
        }
    }
    Ok(found)
}

fn by_date(conn: &Connection, filter: &Filter, limit: usize) -> rusqlite::Result<Vec<Found>> {
    let (from, to) = range(filter);
    if from.is_none() && to.is_none() {
        return Ok(Vec::new());
    }
    let mut stmt = conn.prepare(
        "SELECT c.id, c.title, c.created_at, c.updated_at
         FROM conversations c
         WHERE (?1 IS NULL OR c.id <> ?1)
           AND EXISTS (
               SELECT 1 FROM messages m
               WHERE m.conversation_id = c.id
                 AND (?2 IS NULL OR m.created_at >= ?2)
                 AND (?3 IS NULL OR m.created_at < ?3))
         ORDER BY c.updated_at DESC, c.id DESC
         LIMIT ?4",
    )?;
    stmt.query_map(params![filter.exclude, from, to, limit as i64], |r| {
        Ok(Found {
            conversation_id: r.get(0)?,
            title: r.get(1)?,
            created_at: r.get(2)?,
            updated_at: r.get(3)?,
            hits: Vec::new(),
        })
    })?
    .collect()
}

/// Messages shown before the one asked for, when reading around it.
const BEFORE: usize = 4;
/// Messages a read returns, at most.
pub const READ_MESSAGES: usize = 20;
/// Characters a read returns, at most; a longer message is cut.
pub const READ_CHARS: usize = 12_000;
const MESSAGE_CHARS: usize = 2_000;

#[derive(Debug, Serialize, PartialEq)]
pub struct Said {
    pub message_id: i64,
    pub role: String,
    pub created_at: i64,
    pub text: String,
    /// The text was cut to fit.
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub cut: bool,
}

#[derive(Debug, Serialize, PartialEq)]
pub struct Excerpt {
    pub conversation_id: i64,
    pub title: String,
    pub created_at: i64,
    pub updated_at: i64,
    pub messages: Vec<Said>,
    /// Messages before and after these, to read next around their ids.
    pub more_before: bool,
    pub more_after: bool,
}

/// What the user and the model said in a conversation (tool calls and
/// results left out): from its start, or around `around` (a message id),
/// within `READ_MESSAGES` and `READ_CHARS`. None if there is no such
/// conversation.
pub fn read(
    conn: &Connection,
    conversation_id: i64,
    around: Option<i64>,
) -> rusqlite::Result<Option<Excerpt>> {
    let Some((title, created_at, updated_at)) = conn
        .query_row(
            "SELECT title, created_at, updated_at FROM conversations WHERE id = ?1",
            [conversation_id],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .optional()?
    else {
        return Ok(None);
    };
    let all: Vec<(i64, String, i64, String)> = conn
        .prepare(
            "SELECT id, role, created_at, content FROM messages
             WHERE conversation_id = ?1 AND role IN ('user', 'assistant')
               AND content IS NOT NULL AND content <> ''
             ORDER BY id",
        )?
        .query_map([conversation_id], |r| {
            Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?))
        })?
        .collect::<rusqlite::Result<_>>()?;
    // The first message at or after the one asked for: a tool message's id
    // still lands where it was.
    let start = match around {
        None => 0,
        Some(id) => all
            .iter()
            .position(|m| m.0 >= id)
            .unwrap_or(all.len())
            .saturating_sub(BEFORE),
    };
    let mut messages = Vec::new();
    let mut chars = 0;
    for (id, role, at, text) in &all[start..] {
        if messages.len() == READ_MESSAGES || chars >= READ_CHARS {
            break;
        }
        let room = MESSAGE_CHARS.min(READ_CHARS - chars);
        let cut = text.chars().count() > room;
        let text: String = if cut {
            text.chars().take(room).collect::<String>() + "…"
        } else {
            text.clone()
        };
        chars += text.chars().count();
        messages.push(Said {
            message_id: *id,
            role: role.clone(),
            created_at: *at,
            text,
            cut,
        });
    }
    Ok(Some(Excerpt {
        conversation_id,
        title,
        created_at,
        updated_at,
        more_before: start > 0,
        more_after: start + messages.len() < all.len(),
        messages,
    }))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn db() -> Connection {
        let c = Connection::open_in_memory().unwrap();
        c.execute_batch("PRAGMA foreign_keys = ON").unwrap();
        for m in crate::chat::MIGRATIONS {
            c.execute_batch(m).unwrap();
        }
        c
    }

    /// A conversation with these `(role, content)` messages, all at `at`.
    fn conversation(c: &Connection, title: &str, at: i64, messages: &[(&str, &str)]) -> i64 {
        c.execute(
            "INSERT INTO conversations (title, created_at, updated_at) VALUES (?1, ?2, ?2)",
            params![title, at],
        )
        .unwrap();
        let id = c.last_insert_rowid();
        c.execute(
            "INSERT INTO turns (conversation_id, model, stop, started_at, finished_at,
                model_calls, prompt_tokens, completion_tokens, cost_usd, trace)
             VALUES (?1, 'm', 'done', ?2, ?2, 1, 0, 0, 0, '[]')",
            params![id, at],
        )
        .unwrap();
        let turn = c.last_insert_rowid();
        for (role, content) in messages {
            c.execute(
                "INSERT INTO messages (conversation_id, turn_id, role, content, created_at)
                 VALUES (?1, ?2, ?3, ?4, ?5)",
                params![id, turn, role, content, at],
            )
            .unwrap();
        }
        id
    }

    fn filter() -> Filter {
        Filter {
            limit: 10,
            ..Filter::default()
        }
    }

    fn ids(found: &[Found]) -> Vec<i64> {
        found.iter().map(|f| f.conversation_id).collect()
    }

    fn find(c: &Connection, q: &str) -> Vec<Found> {
        search(c, q, &filter(), ("[", "]")).unwrap()
    }

    #[test]
    fn finds_words_regardless_of_case_accents_and_endings() {
        let c = db();
        let trip = conversation(
            &c,
            "Trip",
            1,
            &[
                ("user", "Quero planear a viagem a Lisboa amanhã"),
                ("assistant", "Claro, vamos ver comboios."),
            ],
        );
        conversation(&c, "Sleep", 2, &[("user", "How did I sleep?")]);
        assert_eq!(ids(&find(&c, "LISBOA")), [trip]);
        assert_eq!(ids(&find(&c, "amanha")), [trip]);
        assert_eq!(ids(&find(&c, "viag")), [trip]);
        let hit = &find(&c, "lisboa")[0].hits[0];
        assert_eq!(hit.role, "user");
        assert!(hit.snippet.contains("[Lisboa]"), "{}", hit.snippet);
    }

    #[test]
    fn query_syntax_is_taken_literally() {
        let c = db();
        let id = conversation(&c, "x", 1, &[("user", "budget AND savings: NEAR the end")]);
        for q in [
            "AND",
            "savings:",
            "NEAR(",
            "\"the end",
            "*",
            "budget -savings",
            "^x",
        ] {
            assert!(search(&c, q, &filter(), ("", "")).is_ok(), "{q}");
        }
        assert_eq!(ids(&find(&c, "\"the end\"")), [id]);
        assert!(find(&c, "\"end the\"").is_empty());
        assert!(find(&c, "  ...  ").is_empty());
    }

    #[test]
    fn every_word_first_then_any() {
        let c = db();
        let both = conversation(&c, "a", 1, &[("user", "dentist appointment Friday")]);
        let one = conversation(&c, "b", 2, &[("user", "the dentist called")]);
        assert_eq!(ids(&find(&c, "dentist friday")), [both]);
        let mut any = ids(&find(&c, "dentist tuesday"));
        any.sort();
        assert_eq!(any, [both, one]);
    }

    #[test]
    fn tool_messages_are_not_searched() {
        let c = db();
        conversation(
            &c,
            "x",
            1,
            &[("user", "hi"), ("tool", "{\"balance\": \"secretword\"}")],
        );
        assert!(find(&c, "secretword").is_empty());
    }

    #[test]
    fn groups_by_conversation_and_respects_limits_and_exclusion() {
        let c = db();
        let many: Vec<(&str, &str)> = (0..6).map(|_| ("user", "insurance renewal")).collect();
        let a = conversation(&c, "a", 1, &many);
        let b = conversation(&c, "b", 2, &[("assistant", "Your insurance renews in May")]);
        let found = find(&c, "insurance");
        assert_eq!(found.len(), 2);
        assert_eq!(
            found
                .iter()
                .find(|f| f.conversation_id == a)
                .unwrap()
                .hits
                .len(),
            3
        );
        let only = search(
            &c,
            "insurance",
            &Filter {
                exclude: Some(a),
                ..filter()
            },
            ("", ""),
        )
        .unwrap();
        assert_eq!(ids(&only), [b]);
        let one = search(
            &c,
            "insurance",
            &Filter {
                limit: 1,
                ..filter()
            },
            ("", ""),
        )
        .unwrap();
        assert_eq!(one.len(), 1);
    }

    #[test]
    fn filters_by_day_and_lists_by_day_without_words() {
        let c = db();
        let day = |d: u32| NaiveDate::from_ymd_opt(2026, 12, d).unwrap();
        let old = conversation(
            &c,
            "old",
            day_start(day(1)) + 1000,
            &[("user", "gift ideas")],
        );
        let new = conversation(
            &c,
            "new",
            day_start(day(10)) + 1000,
            &[("user", "gift list")],
        );
        let since = |d| Filter {
            since: Some(day(d)),
            ..filter()
        };
        assert_eq!(
            ids(&search(&c, "gift", &since(5), ("", "")).unwrap()),
            [new]
        );
        let until = Filter {
            until: Some(day(1)),
            ..filter()
        };
        assert_eq!(ids(&search(&c, "gift", &until, ("", "")).unwrap()), [old]);
        assert_eq!(
            ids(&search(&c, "", &since(1), ("", "")).unwrap()),
            [new, old]
        );
        assert!(search(&c, "", &filter(), ("", "")).unwrap().is_empty());
    }

    #[test]
    fn deleting_a_conversation_removes_it_from_the_index() {
        let c = db();
        let id = conversation(&c, "x", 1, &[("user", "confidential plans")]);
        assert_eq!(ids(&find(&c, "confidential")), [id]);
        assert!(crate::chat::delete(&c, id).unwrap());
        assert!(find(&c, "confidential").is_empty());
        let left: i64 = c
            .query_row("SELECT count(*) FROM message_search", [], |r| r.get(0))
            .unwrap();
        assert_eq!(left, 0);
    }

    #[test]
    fn the_migration_indexes_messages_already_stored() {
        let c = Connection::open_in_memory().unwrap();
        let (before, _) = crate::chat::MIGRATIONS.split_at(
            crate::chat::MIGRATIONS
                .iter()
                .position(|m| *m == MIGRATION)
                .unwrap(),
        );
        for m in before {
            c.execute_batch(m).unwrap();
        }
        let id = conversation(&c, "x", 1, &[("user", "older words"), ("tool", "older")]);
        c.execute_batch(MIGRATION).unwrap();
        assert_eq!(ids(&find(&c, "older")), [id]);
        assert_eq!(find(&c, "older")[0].hits.len(), 1);
    }

    #[test]
    fn reads_what_was_said_from_the_start_or_around_a_message() {
        let c = db();
        let messages: Vec<(&str, String)> = (0..30)
            .map(|i| {
                (
                    if i % 2 == 0 { "user" } else { "assistant" },
                    format!("m{i}"),
                )
            })
            .collect();
        let refs: Vec<(&str, &str)> = messages.iter().map(|(r, t)| (*r, t.as_str())).collect();
        let id = conversation(&c, "Long", 1, &refs);
        let from_start = read(&c, id, None).unwrap().unwrap();
        assert_eq!(from_start.messages.len(), READ_MESSAGES);
        assert_eq!(from_start.messages[0].text, "m0");
        assert!(!from_start.more_before && from_start.more_after);
        let target = from_start.messages[15].message_id;
        let around = read(&c, id, Some(target)).unwrap().unwrap();
        assert_eq!(around.messages[0].text, "m11");
        assert!(around.more_before && !around.more_after);
        assert!(read(&c, id + 1, None).unwrap().is_none());
    }

    #[test]
    fn reads_within_the_character_budget() {
        let c = db();
        let long = "x".repeat(5_000);
        let refs: Vec<(&str, &str)> = (0..10).map(|_| ("user", long.as_str())).collect();
        let id = conversation(&c, "Long", 1, &refs);
        let r = read(&c, id, None).unwrap().unwrap();
        assert!(r.messages.iter().all(|m| m.cut));
        let total: usize = r.messages.iter().map(|m| m.text.chars().count()).sum();
        assert!(total <= READ_CHARS + r.messages.len(), "{total}");
        assert!(r.more_after);
    }
}
