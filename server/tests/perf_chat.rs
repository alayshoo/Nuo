//! Timings of the chat vault's queries on a synthetic, encrypted vault: how
//! they hold up once there are hundreds of conversations. Ignored, as it
//! checks nothing; run it in release mode:
//!
//! `cargo test --release --locked --test perf_chat -- --ignored --nocapture`

use std::time::Instant;

use nuo_server::{
    chat, compaction,
    keys::KdfParams,
    search,
    vault::{Domain, Secret, Vaults},
};
use rusqlite::{Connection, params};

const CHATS: usize = 400;
const TURNS: usize = 10;
const MAIN_TURNS: usize = 1000;
/// Files the person sent in the main chat, of `FILE_BYTES` each.
const FILES: usize = 30;
const FILE_BYTES: usize = 1_500_000;
const RUNS: usize = 15;

/// Made-up words, the same on every run; a few are far more common, as in
/// real text.
struct Words(u64);

impl Words {
    fn next(&mut self) -> u64 {
        self.0 ^= self.0 << 13;
        self.0 ^= self.0 >> 7;
        self.0 ^= self.0 << 17;
        self.0
    }

    fn text(&mut self, words: usize) -> String {
        let mut out = String::new();
        for _ in 0..words {
            let u = (self.next() % 1_000_000) as f64 / 1_000_000.0;
            let mut n = (4000f64.powf(u)) as usize;
            for _ in 0..3 {
                out.push(b"bdfglmnprstv"[n % 12] as char);
                out.push(b"aeiou"[n % 5] as char);
                n = n / 12 + 7 * (n % 5);
            }
            out.push(' ');
        }
        out
    }
}

fn fill(c: &Connection) -> rusqlite::Result<()> {
    let mut w = Words(0x9E37_79B9_7F4A_7C15);
    let tx = c.unchecked_transaction()?;
    let main = chat::open_main(&tx)?;
    let trace = format!(r#"[{{"text":"{}"}}]"#, w.text(300));
    let mut at = 1_700_000_000_000i64;
    for chat in 0..=CHATS {
        let (id, turns) = if chat == 0 {
            (main, MAIN_TURNS)
        } else {
            tx.execute(
                "INSERT INTO conversations (title, created_at, updated_at) VALUES (?1, ?2, ?2)",
                params![w.text(4), at],
            )?;
            (tx.last_insert_rowid(), TURNS)
        };
        tx.execute(
            "UPDATE conversations SET system_prompt = ?2, known = '{}' WHERE id = ?1",
            params![id, w.text(2000)],
        )?;
        for t in 0..turns {
            at += 60_000;
            tx.execute(
                "INSERT INTO turns (conversation_id, model, stop, started_at, finished_at,
                    model_calls, prompt_tokens, completion_tokens, cost_usd, trace)
                 VALUES (?1, 'm', 'done', ?2, ?2, 2, 9000, 400, 0.01, ?3)",
                params![id, at, trace],
            )?;
            let turn = tx.last_insert_rowid();
            let call =
                r#"[{"id":"c1","type":"function","function":{"name":"query","arguments":"{}"}}]"#;
            for (role, words, calls, call_id) in [
                ("user", 25, None, None),
                ("assistant", 10, Some(call), None),
                ("tool", 500, None, Some("c1")),
                ("assistant", 200, None, None),
            ] {
                tx.execute(
                    "INSERT INTO messages (conversation_id, turn_id, role, content, tool_calls,
                        tool_call_id, created_at) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)",
                    params![id, turn, role, w.text(words), calls, call_id, at],
                )?;
            }
            if chat == 0 && t % (MAIN_TURNS / FILES) == 0 {
                tx.execute(
                    "INSERT INTO files (conversation_id, turn_id, name, media_type, bytes,
                        created_at, uploaded) VALUES (?1, ?2, ?3, 'image/jpeg', ?4, ?5, 1)",
                    params![
                        id,
                        turn,
                        format!("photo-{t}.jpg"),
                        vec![7u8; FILE_BYTES],
                        at
                    ],
                )?;
            }
        }
    }
    // The main chat is compacted as it goes: only its end is sent.
    let through: i64 = tx.query_row(
        "SELECT max(id) FROM messages WHERE turn_id =
           (SELECT id FROM turns WHERE conversation_id = ?1 ORDER BY id LIMIT 1 OFFSET ?2)",
        params![main, MAIN_TURNS as i64 - 30],
        |r| r.get(0),
    )?;
    tx.execute(
        "INSERT INTO compactions (conversation_id, through_message_id, summary, checkpoint, model,
            prompt_tokens, completion_tokens, cost_usd, created_at)
         VALUES (?1, ?2, ?3, ?3, 'm', 0, 0, 0, ?4)",
        params![main, through, w.text(800), at],
    )?;
    tx.commit()
}

fn time<T>(
    vaults: &Vaults,
    name: &str,
    mut f: impl FnMut(&Connection, usize) -> rusqlite::Result<T>,
) {
    let mut ms: Vec<f64> = (0..RUNS)
        .map(|i| {
            let start = Instant::now();
            vaults.with_conn(Domain::Chat, |c| f(c, i)).unwrap();
            start.elapsed().as_secs_f64() * 1000.0
        })
        .collect();
    ms.sort_by(f64::total_cmp);
    println!(
        "{name:<32} median {:>8.2} ms   min {:>8.2}   max {:>8.2}",
        ms[RUNS / 2],
        ms[0],
        ms[RUNS - 1]
    );
}

#[test]
#[ignore = "a benchmark"]
fn chat_vault_timings() {
    let dir = tempfile::tempdir().unwrap();
    let vaults = Vaults::new(dir.path());
    let secret = b"four random words here";
    vaults
        .init(secret, KdfParams::with_costs(64, 1, 1))
        .unwrap();
    vaults.unlock_all(Secret::Passphrase(secret)).unwrap();
    vaults.with_conn(Domain::Chat, fill).unwrap();
    let main = vaults
        .with_conn(Domain::Chat, chat::main_id)
        .unwrap()
        .unwrap();
    let marks = ("[", "]");
    let filter = search::Filter {
        limit: search::MAX_CONVERSATIONS,
        ..Default::default()
    };

    time(&vaults, "list conversations", |c, _| chat::list(c));
    time(&vaults, "open side chat", |c, i| {
        chat::get(c, main + 1 + i as i64)
    });
    time(&vaults, "open main chat", |c, _| chat::get(c, main));
    time(&vaults, "history, side chat", |c, i| {
        chat::history(c, main + 1 + i as i64)
    });
    time(&vaults, "history, main chat", |c, _| chat::history(c, main));
    time(&vaults, "earlier files read, main chat", |c, _| {
        chat::earlier_files(c, main, nuo_server::agent::tools::WORKSPACE_MAX_BYTES)
    });
    time(&vaults, "earlier files noted, main chat", |c, _| {
        chat::earlier_file_ids(c, main, nuo_server::agent::tools::WORKSPACE_MAX_BYTES)
    });
    time(&vaults, "compaction plan, main chat", |c, _| {
        compaction::plan(c, main, 150_000, Default::default())
    });
    // A common word (most messages have it), and a prefix fewer do.
    let mut w = Words(42);
    let text = w.text(400);
    let mut words: Vec<&str> = text.split(' ').filter(|w| !w.is_empty()).collect();
    words.sort_unstable();
    let count = |x: &str| words.iter().filter(|y| **y == x).count();
    let common = *words.iter().max_by_key(|x| count(x)).unwrap();
    let rarer = *words.iter().find(|x| count(x) == 1).unwrap();
    time(&vaults, "search, common word", |c, _| {
        search::search(c, common, &filter, marks)
    });
    time(&vaults, "search, rarer word", |c, _| {
        search::search(c, rarer, &filter, marks)
    });
    time(&vaults, "read_conversation, main chat", |c, _| {
        search::read(c, main, search::Page::Start)
    });
    time(&vaults, "delete side chat", |c, i| {
        chat::delete(c, main + 100 + i as i64)
    });
}

/// A long answer as OpenRouter streams it, a few characters a chunk.
#[test]
#[ignore = "a benchmark"]
fn stream_parsing_timings() {
    use nuo_server::gateway::StreamAssembler;
    let mut w = Words(7);
    let lines: Vec<String> = (0..20_000)
        .map(|_| {
            format!(
                r#"data: {{"id":"g","provider":"p","model":"m","choices":[{{"index":0,"delta":{{"role":"assistant","content":"{}"}},"finish_reason":null}}]}}"#,
                w.text(1)
            )
        })
        .collect();
    let mut us: Vec<f64> = (0..RUNS)
        .map(|_| {
            let mut a = StreamAssembler::default();
            let start = Instant::now();
            for l in &lines {
                std::hint::black_box(a.line(l).unwrap());
            }
            start.elapsed().as_secs_f64() * 1e6 / lines.len() as f64
        })
        .collect();
    us.sort_by(f64::total_cmp);
    println!(
        "stream, per chunk                median {:.2} us",
        us[RUNS / 2]
    );
}
