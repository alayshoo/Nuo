//! Search over past conversations, in the chat vault.
//!
//! A full-text index (SQLite FTS5) holds what the user wrote and what the
//! model answered; tool calls and their results are left out, so a search
//! finds what was said, not the data a tool returned. Triggers keep it in
//! step with `messages`: a deleted conversation leaves the index with it,
//! and `secure-delete` removes its words from the index's pages too, as
//! the vault's `secure_delete` does for its tables.
//!
//! Words match without regard to case or (Latin-script) accents ("amanha" finds
//! "amanhã"), and words of 3 or more letters find longer ones they start
//! ("viag" finds "viagem"). No stemming: the user may write in any of
//! several languages. Languages written without spaces (Chinese, Japanese)
//! aren't split into words, so they are searched poorly.

use std::collections::HashMap;

use chrono::NaiveDate;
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
const CANDIDATES: usize = 300;
/// Words around a match in a snippet.
const SNIPPET_WORDS: i64 = 16;

#[derive(Debug, Clone, Default)]
pub struct Filter {
    /// Leave this conversation out (the one the model is in).
    pub exclude: Option<i64>,
    /// Leave out the threads Nuo works in on its own, which aren't the
    /// user's chats.
    pub no_threads: bool,
    /// Only messages written on or after this day, in `zone`.
    pub since: Option<NaiveDate>,
    /// Only messages written on or before this day.
    pub until: Option<NaiveDate>,
    /// Conversations to return, 1 to `MAX_CONVERSATIONS`.
    pub limit: usize,
    /// The user's time zone, which the days are in.
    pub zone: crate::clock::Zone,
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
pub(crate) fn fts_query(text: &str, joiner: &str) -> Option<String> {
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

/// The millisecond range `[from, to)` a filter's days cover.
fn range(filter: &Filter) -> (Option<i64>, Option<i64>) {
    (
        filter.since.map(|d| filter.zone.day_start(d)),
        filter
            .until
            .and_then(|d| d.succ_opt())
            .map(|d| filter.zone.day_start(d)),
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
    // Ranking needs only the index. Each match's message is then looked up
    // best first, no further than needed: joined and sorted in one query,
    // every match's message would be read and its snippet made.
    let mut ranked = conn.prepare(
        "SELECT rowid FROM message_search WHERE message_search MATCH ?1
         ORDER BY bm25(message_search), rowid DESC",
    )?;
    let mut ranked = ranked.query([fts])?;
    let mut message = conn.prepare(
        "SELECT m.conversation_id, m.role, m.created_at, c.task_id IS NOT NULL
             FROM messages m JOIN conversations c ON c.id = m.conversation_id WHERE m.id = ?1",
    )?;
    // Grouped by conversation, in the order of each one's best match.
    let mut found: Vec<Found> = Vec::new();
    let mut at: HashMap<i64, usize> = HashMap::new();
    let mut candidates = 0;
    while candidates < CANDIDATES
        && let Some(row) = ranked.next()?
    {
        let message_id: i64 = row.get(0)?;
        let Some((conversation_id, role, created_at, thread)) = message
            .query_row([message_id], |r| {
                Ok((
                    r.get::<_, i64>(0)?,
                    r.get(1)?,
                    r.get::<_, i64>(2)?,
                    r.get::<_, bool>(3)?,
                ))
            })
            .optional()?
        else {
            continue;
        };
        if filter.exclude == Some(conversation_id)
            || (filter.no_threads && thread)
            || from.is_some_and(|t| created_at < t)
            || to.is_some_and(|t| created_at >= t)
        {
            continue;
        }
        candidates += 1;
        let i = match at.get(&conversation_id) {
            Some(&i) => i,
            None if found.len() < limit => {
                let Some((title, created_at, updated_at)) = header(conn, conversation_id)? else {
                    continue;
                };
                at.insert(conversation_id, found.len());
                found.push(Found {
                    conversation_id,
                    title,
                    created_at,
                    updated_at,
                    hits: Vec::new(),
                });
                found.len() - 1
            }
            None => continue,
        };
        if found[i].hits.len() < HITS_PER_CONVERSATION {
            found[i].hits.push(Hit {
                message_id,
                role,
                created_at,
                snippet: String::new(),
            });
        }
    }
    // Snippets for those shown, in one pass over the matches ("+": looking
    // each up by id would expand the query's prefixes every time).
    let shown: Vec<i64> = found
        .iter()
        .flat_map(|f| f.hits.iter().map(|h| h.message_id))
        .collect();
    let mut snippets: HashMap<i64, String> = conn
        .prepare(
            "SELECT rowid, snippet(message_search, 0, ?2, ?3, '…', ?4) FROM message_search
             WHERE message_search MATCH ?1 AND +rowid IN (SELECT value FROM json_each(?5))",
        )?
        .query_map(
            params![
                fts,
                open,
                close,
                SNIPPET_WORDS,
                serde_json::json!(shown).to_string()
            ],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )?
        .collect::<rusqlite::Result<_>>()?;
    for hit in found.iter_mut().flat_map(|f| &mut f.hits) {
        hit.snippet = snippets.remove(&hit.message_id).unwrap_or_default();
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
           AND (NOT ?5 OR c.task_id IS NULL)
           AND EXISTS (
               SELECT 1 FROM messages m
               WHERE m.conversation_id = c.id
                 AND (?2 IS NULL OR m.created_at >= ?2)
                 AND (?3 IS NULL OR m.created_at < ?3))
         ORDER BY c.updated_at DESC, c.id DESC
         LIMIT ?4",
    )?;
    stmt.query_map(
        params![filter.exclude, from, to, limit as i64, filter.no_threads],
        |r| {
            Ok(Found {
                conversation_id: r.get(0)?,
                title: r.get(1)?,
                created_at: r.get(2)?,
                updated_at: r.get(3)?,
                hits: Vec::new(),
            })
        },
    )?
    .collect()
}

/// Messages shown before the one asked for, when reading around it.
const BEFORE: usize = 4;
/// Messages a read returns, at most.
pub const READ_MESSAGES: usize = 20;
/// Messages loaded each way from where a page starts or ends: a whole page
/// and those before it, and one more to tell whether there are others.
const REACH: usize = READ_MESSAGES + BEFORE + 1;
/// Characters a read returns, at most.
pub const READ_CHARS: usize = 12_000;
/// Characters of each message a page shows; the rest is read with
/// [`read_message`].
pub const MESSAGE_CHARS: usize = 2_000;

#[derive(Debug, Serialize, PartialEq)]
pub struct Said {
    pub message_id: i64,
    pub role: String,
    pub created_at: i64,
    pub text: String,
    /// The text was cut to fit: read the rest with [`read_message`].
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
    /// There are messages before the first of these (read them with
    /// `Page::Before` its id) and after the last (`Page::After`).
    pub more_before: bool,
    pub more_after: bool,
}

/// Which messages of a conversation to read.
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Page {
    /// From its start.
    Start,
    /// From a few messages before this one (a search match) on.
    Around(i64),
    /// Those right after this one.
    After(i64),
    /// Those right before this one.
    Before(i64),
}

#[derive(Debug, PartialEq)]
pub enum Read<T> {
    Found(T),
    NoConversation,
    /// The message given isn't one of the conversation's.
    NoMessage,
}

type Row = (i64, String, i64, String);

fn header(conn: &Connection, conversation_id: i64) -> rusqlite::Result<Option<(String, i64, i64)>> {
    conn.query_row(
        "SELECT title, created_at, updated_at FROM conversations WHERE id = ?1",
        [conversation_id],
        |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
    )
    .optional()
}

fn is_message_of(conn: &Connection, conversation_id: i64, id: i64) -> rusqlite::Result<bool> {
    conn.query_row(
        "SELECT EXISTS (SELECT 1 FROM messages WHERE id = ?1 AND conversation_id = ?2)",
        params![id, conversation_id],
        |r| r.get(0),
    )
}

/// What the user and the model said in a conversation (tool calls and
/// results left out), a page at a time: at most `READ_MESSAGES` messages
/// and `READ_CHARS` characters, each message cut at `MESSAGE_CHARS`, and
/// always at least one message if there is one. Pages read with `After` the
/// last id, or `Before` the first, follow on without overlapping.
pub fn read(
    conn: &Connection,
    conversation_id: i64,
    page: Page,
) -> rusqlite::Result<Read<Excerpt>> {
    read_within(conn, conversation_id, page, REACH)
}

/// [`read`], looking at `reach` messages each way from the page's.
fn read_within(
    conn: &Connection,
    conversation_id: i64,
    page: Page,
    reach: usize,
) -> rusqlite::Result<Read<Excerpt>> {
    let Some((title, created_at, updated_at)) = header(conn, conversation_id)? else {
        return Ok(Read::NoConversation);
    };
    if let Page::Around(id) | Page::After(id) | Page::Before(id) = page
        && !is_message_of(conn, conversation_id, id)?
    {
        return Ok(Read::NoMessage);
    }
    // Only the messages near the page, so a long conversation isn't loaded
    // for each: enough to fill it either way and see there are more.
    let from = match page {
        Page::Start => 0,
        Page::Around(id) | Page::Before(id) => id,
        Page::After(id) => id.saturating_add(1),
    };
    let near = |side: &str| -> rusqlite::Result<Vec<Row>> {
        conn.prepare(&format!(
            "SELECT id, role, created_at, content FROM messages
             WHERE conversation_id = ?1 AND role IN ('user', 'assistant')
               AND content IS NOT NULL AND content <> '' AND id {side} LIMIT ?3"
        ))?
        .query_map(params![conversation_id, from, reach as i64], |r| {
            Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?))
        })?
        .collect()
    };
    let mut all = near("< ?2 ORDER BY id DESC")?;
    all.reverse();
    all.extend(near(">= ?2 ORDER BY id")?);
    // Ids are positions in `all`: a tool message's id still lands where it was.
    let first_from = |id: i64| all.iter().position(|m| m.0 >= id).unwrap_or(all.len());
    let first_after = |id: i64| all.iter().position(|m| m.0 > id).unwrap_or(all.len());
    let (mut start, mut end) = match page {
        Page::Start => fill(&all, 0, true),
        Page::Around(id) => fill(&all, first_from(id).saturating_sub(BEFORE), true),
        Page::After(id) => fill(&all, first_after(id), true),
        Page::Before(id) => fill(&all, first_from(id), false),
    };
    // Past either end: the page at that end, so there is an id to go on from.
    if start == end && !all.is_empty() {
        (start, end) = match page {
            Page::Before(_) => fill(&all, 0, true),
            _ => fill(&all, all.len(), false),
        };
    }
    Ok(Read::Found(Excerpt {
        conversation_id,
        title,
        created_at,
        updated_at,
        messages: all[start..end].iter().map(shown).collect(),
        more_before: start > 0,
        more_after: end < all.len(),
    }))
}

/// A message as a page shows it: cut at `MESSAGE_CHARS`.
fn shown((id, role, at, text): &Row) -> Said {
    let cut = text.chars().count() > MESSAGE_CHARS;
    Said {
        message_id: *id,
        role: role.clone(),
        created_at: *at,
        text: if cut {
            text.chars().take(MESSAGE_CHARS).collect::<String>() + "…"
        } else {
            text.clone()
        },
        cut,
    }
}

/// The range `[start, end)` of a page starting at `from` (forward) or
/// ending at `from` (backward), within the page's budgets.
fn fill(all: &[Row], from: usize, forward: bool) -> (usize, usize) {
    let (mut start, mut end) = (from, from);
    let mut chars = 0;
    loop {
        let next = if forward {
            all.get(end)
        } else {
            start.checked_sub(1).and_then(|i| all.get(i))
        };
        let Some(m) = next else { break };
        let size = m.3.chars().count().min(MESSAGE_CHARS);
        if end > start && (end - start == READ_MESSAGES || chars + size > READ_CHARS) {
            break;
        }
        chars += size;
        if forward {
            end += 1;
        } else {
            start -= 1;
        }
    }
    (start, end)
}

#[derive(Debug, Serialize, PartialEq)]
pub struct Piece {
    pub message_id: i64,
    pub role: String,
    pub created_at: i64,
    /// Characters from `offset` on, up to `READ_CHARS`.
    pub text: String,
    pub offset: usize,
    /// Where the rest starts, if there is more.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub next_offset: Option<usize>,
}

/// One message read in full, `READ_CHARS` characters at a time from
/// `offset`: for one a page cut. Only what the user or the model said.
pub fn read_message(
    conn: &Connection,
    conversation_id: i64,
    message_id: i64,
    offset: usize,
) -> rusqlite::Result<Read<Piece>> {
    if header(conn, conversation_id)?.is_none() {
        return Ok(Read::NoConversation);
    }
    let Some((role, created_at, text)) = conn
        .query_row(
            "SELECT role, created_at, content FROM messages
             WHERE id = ?1 AND conversation_id = ?2 AND role IN ('user', 'assistant')
               AND content IS NOT NULL AND content <> ''",
            params![message_id, conversation_id],
            |r| Ok((r.get::<_, String>(0)?, r.get(1)?, r.get::<_, String>(2)?)),
        )
        .optional()?
    else {
        return Ok(Read::NoMessage);
    };
    let total = text.chars().count();
    let text: String = text.chars().skip(offset).take(READ_CHARS).collect();
    let end = offset.saturating_add(READ_CHARS);
    Ok(Read::Found(Piece {
        message_id,
        role,
        created_at,
        text,
        offset,
        next_offset: (end < total).then_some(end),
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

    /// What [`matching`] does, as one plain query over every match.
    fn matching_plainly(c: &Connection, fts: &str, f: &Filter, limit: usize) -> Vec<Found> {
        let (from, to) = range(f);
        let rows: Vec<(i64, String, i64, i64, Hit)> = c
            .prepare(
                "SELECT c.id, c.title, c.created_at, c.updated_at, m.id, m.role, m.created_at,
                        snippet(message_search, 0, '[', ']', '…', ?2)
                 FROM message_search
                 JOIN messages m ON m.id = message_search.rowid
                 JOIN conversations c ON c.id = m.conversation_id
                 WHERE message_search MATCH ?1
                   AND (?3 IS NULL OR m.conversation_id <> ?3)
                   AND (?4 IS NULL OR m.created_at >= ?4)
                   AND (?5 IS NULL OR m.created_at < ?5)
                 ORDER BY bm25(message_search), m.id DESC LIMIT ?6",
            )
            .unwrap()
            .query_map(
                params![fts, SNIPPET_WORDS, f.exclude, from, to, CANDIDATES as i64],
                |r| {
                    let hit = Hit {
                        message_id: r.get(4)?,
                        role: r.get(5)?,
                        created_at: r.get(6)?,
                        snippet: r.get(7)?,
                    };
                    Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, hit))
                },
            )
            .unwrap()
            .collect::<Result<_, _>>()
            .unwrap();
        let mut found: Vec<Found> = Vec::new();
        for (conversation_id, title, created_at, updated_at, hit) in rows {
            let i = match found
                .iter()
                .position(|f| f.conversation_id == conversation_id)
            {
                Some(i) => i,
                None if found.len() == limit => continue,
                None => {
                    found.push(Found {
                        conversation_id,
                        title,
                        created_at,
                        updated_at,
                        hits: Vec::new(),
                    });
                    found.len() - 1
                }
            };
            if found[i].hits.len() < HITS_PER_CONVERSATION {
                found[i].hits.push(hit);
            }
        }
        found
    }

    #[test]
    fn a_page_is_the_same_however_far_it_looks() {
        let c = db();
        let long = "x".repeat(MESSAGE_CHARS);
        let messages: Vec<(&str, &str)> = (0..150)
            .map(|i| match i % 5 {
                0 => ("user", "a question"),
                1 | 2 => ("tool", "a result"),
                3 => ("assistant", ""),
                // Short ones first (pages of 20), then long (pages by size).
                _ if i < 100 => ("assistant", "an answer"),
                _ => ("assistant", long.as_str()),
            })
            .collect();
        conversation(&c, "another", 0, &messages);
        let id = conversation(&c, "long", 0, &messages);
        conversation(&c, "a third", 0, &messages);
        let pages = (151..=300).flat_map(|m| [Page::Around(m), Page::After(m), Page::Before(m)]);
        for page in pages.chain([Page::Start]) {
            assert_eq!(
                read(&c, id, page).unwrap(),
                read_within(&c, id, page, 1000).unwrap(),
                "{page:?}"
            );
        }
        let Read::Found(first) = read(&c, id, Page::Start).unwrap() else {
            panic!()
        };
        assert_eq!(first.messages.len(), READ_MESSAGES);
        assert!(first.more_after && !first.more_before);
    }

    #[test]
    fn matches_are_those_of_one_plain_query() {
        let c = db();
        const DAY: i64 = 86_400_000;
        let words = [
            "train", "Tráin", "trainer", "ticket", "to", "Porto", "delay",
        ];
        let mut n = 7usize;
        // One long conversation (more matches than are looked at), then short ones.
        for chat in 0..40 {
            let messages: Vec<String> = (0..if chat == 0 { 400 } else { 5 })
                .map(|_| {
                    let mut text = String::new();
                    for _ in 0..(3 + n % 40) {
                        n = (n * 1_103_515_245 + 12_345) % (1 << 31);
                        text.push_str(words[(n >> 16) % words.len()]);
                        text.push(' ');
                    }
                    text
                })
                .collect();
            let messages: Vec<(&str, &str)> = messages
                .iter()
                .enumerate()
                .map(|(i, m)| (["user", "tool", "assistant"][i % 3], m.as_str()))
                .collect();
            conversation(&c, &format!("chat {chat}"), chat * DAY, &messages);
        }
        let day =
            |n: i64| NaiveDate::from_ymd_opt(1970, 1, 1).unwrap() + chrono::Days::new(n as u64);
        for filter in [
            filter(),
            Filter {
                exclude: Some(1),
                ..filter()
            },
            Filter {
                since: Some(day(10)),
                until: Some(day(30)),
                exclude: Some(20),
                ..filter()
            },
        ] {
            for q in [
                "train",
                "to",
                "\"ticket to\" port",
                "delay trainer",
                "absent",
            ] {
                for joiner in [" AND ", " OR "] {
                    for limit in [1, 3, 20] {
                        let fts = fts_query(q, joiner).unwrap();
                        assert_eq!(
                            matching(&c, &fts, &filter, limit, ("[", "]")).unwrap(),
                            matching_plainly(&c, &fts, &filter, limit),
                            "{fts} {filter:?} {limit}"
                        );
                    }
                }
            }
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

    /// Threads don't take the places of the user's own chats.
    #[test]
    fn threads_can_be_left_out() {
        let c = db();
        let mine = conversation(&c, "mine", 1, &[("user", "a long talk about insurance")]);
        c.execute(
            "INSERT INTO tasks (title, status, created_at, updated_at) VALUES ('t', 'open', 1, 1)",
            [],
        )
        .unwrap();
        for _ in 0..3 {
            let thread = conversation(&c, "thread", 2, &[("assistant", "insurance")]);
            c.execute(
                "UPDATE conversations SET task_id = 1 WHERE id = ?1",
                [thread],
            )
            .unwrap();
        }
        let f = Filter {
            no_threads: true,
            limit: 2,
            ..filter()
        };
        assert_eq!(ids(&search(&c, "insurance", &f, ("", "")).unwrap()), [mine]);
        let by_day = Filter {
            since: NaiveDate::from_ymd_opt(1969, 12, 1),
            ..f
        };
        assert_eq!(ids(&search(&c, "", &by_day, ("", "")).unwrap()), [mine]);
        assert_eq!(find(&c, "insurance").len(), 4);
    }

    #[test]
    fn filters_by_day_and_lists_by_day_without_words() {
        let c = db();
        let day = |d: u32| NaiveDate::from_ymd_opt(2026, 12, d).unwrap();
        let old = conversation(
            &c,
            "old",
            crate::clock::Zone::default().day_start(day(1)) + 1000,
            &[("user", "gift ideas")],
        );
        let new = conversation(
            &c,
            "new",
            crate::clock::Zone::default().day_start(day(10)) + 1000,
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
        let (before, onwards) = crate::chat::MIGRATIONS.split_at(
            crate::chat::MIGRATIONS
                .iter()
                .position(|m| *m == MIGRATION)
                .unwrap(),
        );
        for m in before {
            c.execute_batch(m).unwrap();
        }
        let id = conversation(&c, "x", 1, &[("user", "older words"), ("tool", "older")]);
        // This one, then those after it, as an upgrade runs them.
        for m in onwards {
            c.execute_batch(m).unwrap();
        }
        assert_eq!(ids(&find(&c, "older")), [id]);
        assert_eq!(find(&c, "older")[0].hits.len(), 1);
    }

    fn found<T>(r: Read<T>) -> T {
        match r {
            Read::Found(t) => t,
            _ => panic!("not found"),
        }
    }

    fn texts(e: &Excerpt) -> Vec<&str> {
        e.messages.iter().map(|m| m.text.as_str()).collect()
    }

    /// A conversation of `n` messages, user and assistant in turn, with a
    /// tool message after each assistant one (left out of reads).
    fn long_conversation(c: &Connection, n: usize, text: impl Fn(usize) -> String) -> i64 {
        let messages: Vec<(&str, String)> = (0..n)
            .flat_map(|i| {
                let said = (if i % 2 == 0 { "user" } else { "assistant" }, text(i));
                let tool = ("tool", "{}".to_string());
                if i % 2 == 1 {
                    vec![said, tool]
                } else {
                    vec![said]
                }
            })
            .collect();
        let refs: Vec<(&str, &str)> = messages.iter().map(|(r, t)| (*r, t.as_str())).collect();
        conversation(c, "Long", 1, &refs)
    }

    #[test]
    fn reads_from_the_start_or_around_a_message() {
        let c = db();
        let id = long_conversation(&c, 30, |i| format!("m{i}"));
        let start = found(read(&c, id, Page::Start).unwrap());
        assert_eq!(start.messages.len(), READ_MESSAGES);
        assert_eq!(start.messages[0].text, "m0");
        assert!(!start.more_before && start.more_after);
        let around = found(read(&c, id, Page::Around(start.messages[15].message_id)).unwrap());
        assert_eq!(around.messages[0].text, "m11");
        assert!(around.more_before && !around.more_after);
    }

    fn names(e: &Excerpt) -> Vec<String> {
        texts(e)
            .iter()
            .map(|t| t.split(' ').next().unwrap().to_owned())
            .collect()
    }

    #[test]
    fn pages_follow_on_without_overlap_both_ways() {
        let c = db();
        let all: Vec<String> = (0..45).map(|i| format!("m{i}")).collect();
        for size in [3, 1_500, 5_000] {
            let id = long_conversation(&c, 45, |i| format!("m{i} {}", "x".repeat(size)));
            let mut page = found(read(&c, id, Page::Start).unwrap());
            let mut forward = names(&page);
            while page.more_after {
                let last = page.messages.last().unwrap().message_id;
                page = found(read(&c, id, Page::After(last)).unwrap());
                forward.extend(names(&page));
            }
            assert_eq!(forward, all, "forward, size {size}");

            // Back from the last page.
            let mut backward = names(&page);
            while page.more_before {
                page = found(read(&c, id, Page::Before(page.messages[0].message_id)).unwrap());
                backward.splice(0..0, names(&page));
            }
            assert_eq!(backward, all, "backward, size {size}");
        }
    }

    #[test]
    fn a_page_keeps_to_its_budget_and_a_cut_message_reads_in_full() {
        let c = db();
        let long = "é".repeat(30_000);
        let id = conversation(
            &c,
            "x",
            1,
            &[("user", "hi"), ("assistant", &long), ("user", "ok")],
        );
        let page = found(read(&c, id, Page::Start).unwrap());
        assert_eq!(page.messages.len(), 3);
        let cut = &page.messages[1];
        assert!(cut.cut && !page.messages[0].cut);
        assert_eq!(cut.text.chars().count(), MESSAGE_CHARS + 1);
        let mut whole = String::new();
        let mut offset = 0;
        loop {
            let piece = found(read_message(&c, id, cut.message_id, offset).unwrap());
            assert!(piece.text.chars().count() <= READ_CHARS);
            whole += &piece.text;
            match piece.next_offset {
                Some(n) => offset = n,
                None => break,
            }
        }
        assert_eq!(whole, long);
        let many = "y".repeat(MESSAGE_CHARS);
        let refs: Vec<(&str, &str)> = (0..10).map(|_| ("user", many.as_str())).collect();
        let id = conversation(&c, "y", 1, &refs);
        let page = found(read(&c, id, Page::Start).unwrap());
        assert_eq!(page.messages.len(), READ_CHARS / MESSAGE_CHARS);
    }

    #[test]
    fn ids_from_elsewhere_are_refused() {
        let c = db();
        let a = conversation(&c, "a", 1, &[("user", "one"), ("tool", "{}")]);
        let b = conversation(&c, "b", 1, &[("user", "two")]);
        let in_b = found(read(&c, b, Page::Start).unwrap()).messages[0].message_id;
        for page in [
            Page::Around(in_b),
            Page::After(in_b),
            Page::Before(in_b),
            Page::After(i64::MAX),
        ] {
            assert_eq!(read(&c, a, page).unwrap(), Read::NoMessage, "{page:?}");
        }
        assert_eq!(read(&c, b + 1, Page::Start).unwrap(), Read::NoConversation);
        assert_eq!(read_message(&c, a, in_b, 0).unwrap(), Read::NoMessage);
        // A tool message isn't read out.
        let tool: i64 = c
            .query_row("SELECT id FROM messages WHERE role = 'tool'", [], |r| {
                r.get(0)
            })
            .unwrap();
        assert_eq!(read_message(&c, a, tool, 0).unwrap(), Read::NoMessage);
        // Past either end: the page at that end.
        assert_eq!(
            texts(&found(read(&c, a, Page::After(tool)).unwrap())),
            ["one"]
        );
        assert_eq!(
            texts(&found(read(&c, b, Page::Before(in_b)).unwrap())),
            ["two"]
        );
    }

    #[test]
    fn a_day_starting_in_a_dst_gap_starts_when_it_exists() {
        // Whatever the server's zone: never later than the next day's start
        // and never more than a day before it.
        for d in 1..=365 {
            let day = NaiveDate::from_yo_opt(2026, d).unwrap();
            let (a, b) = (
                crate::clock::Zone::default().day_start(day),
                crate::clock::Zone::default().day_start(day.succ_opt().unwrap()),
            );
            assert!(b > a && b - a <= 25 * 3_600_000, "{day}");
        }
    }
}
