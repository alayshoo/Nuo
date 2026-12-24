//! Timings of the data layer (finance, calendar, health) on real encrypted
//! vaults filled with made-up data: about six years of it.
//!
//! ```sh
//! cargo run --release --example data_bench            # everything, 15 runs each
//! cargo run --release --example data_bench ledger 40  # names holding "ledger", 40 runs
//! ```
//!
//! `GET` and `POST` rows are whole requests through the router; the rest call
//! one function. Each prints the median, fastest and slowest run, and a hash
//! of the answer, which should be the same before and after an optimization.

use std::{sync::Arc, time::Instant};

use axum::{
    Router,
    body::Body,
    http::{Request, header},
};
use chrono::{Duration, NaiveDate, Utc};
use http_body_util::BodyExt;
use nuo_server::{
    api::{AppState, router},
    auth::DeviceAuth,
    calendar::{self, ics, links},
    finance::changes::{self, ChangeInput},
    health,
    keys::KdfParams,
    readonly, reminders,
    vault::{Domain, Secret, Vaults},
};
use rusqlite::{Connection, params};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use tower::ServiceExt;

const PASSPHRASE: &[u8] = b"synthetic data only";
const YEARS: i64 = 6;
const HOME: chrono_tz::Tz = chrono_tz::Europe::Lisbon;

/// Made-up numbers, the same ones every run.
struct Rng(u64);

impl Rng {
    fn below(&mut self, n: u64) -> u64 {
        self.0 ^= self.0 << 13;
        self.0 ^= self.0 >> 7;
        self.0 ^= self.0 << 17;
        self.0 % n
    }
}

fn finance(c: &Connection, today: NaiveDate) -> rusqlite::Result<()> {
    let r = &mut Rng(1);
    let start = today - Duration::days(365 * YEARS);
    let tx = c.unchecked_transaction()?;
    tx.execute_batch(
        "INSERT INTO institutions (id, name, type, created_at) VALUES (1,'Bank A','bank',0),(2,'Broker B','broker',0);
         INSERT INTO asset_classes (id, name, series, is_liability) VALUES (1,'Cash','teal',0),(2,'Stocks','jade',0),(3,'Card','coral',1);",
    )?;
    for i in 1..=30i64 {
        let (kind, series) = if i <= 24 {
            ("expense", "teal")
        } else {
            ("income", "jade")
        };
        tx.execute(
            "INSERT INTO categories (id, name, kind, series) VALUES (?1, ?2, ?3, ?4)",
            params![i, format!("Category {i}"), kind, series],
        )?;
    }
    // 6 accounts, 5 holdings, a card.
    for p in 1..=12i64 {
        let (inst, class) = if p <= 6 {
            (1, 1)
        } else if p < 12 {
            (2, 2)
        } else {
            (1, 3)
        };
        let currency = ["EUR", "USD", "GBP"][if p % 4 == 0 {
            1 + (p / 4 % 2) as usize
        } else {
            0
        }];
        tx.execute(
            "INSERT INTO products (id, institution_id, asset_class_id, name, currency, created_at) VALUES (?1,?2,?3,?4,?5,0)",
            params![p, inst, class, format!("Product {p}"), currency],
        )?;
    }
    // Records of about 40 rows, a statement each: the first half of the time
    // imported account by account, the rest month by month.
    let mut record = 0i64;
    let mut statement = |p: i64, from: i64, to: i64, r: &mut Rng| -> rusqlite::Result<()> {
        record += 1;
        let mut rows = Vec::new();
        tx.execute(
            "INSERT INTO records (id, at, summary, source) VALUES (?1, ?1, ?2, 'chat')",
            params![record, format!("Statement {record}")],
        )?;
        let holding = (7..12).contains(&p);
        for day in from..to {
            let n = if holding {
                u64::from(day % 15 == p)
            } else {
                r.below(3)
            };
            for _ in 0..n {
                let date = (start + Duration::days(day)).to_string();
                let cents = r.below(20_000) + 100;
                let amount = format!("-{}.{:02}", cents / 100, cents % 100);
                let quantity = holding.then(|| format!("{}.{:03}", r.below(5) + 1, r.below(1000)));
                let kind = if holding { "trade" } else { "expense" };
                let category = (!holding).then(|| r.below(24) as i64 + 1);
                let text = format!("Card purchase {:06} at a shop", r.below(1_000_000));
                tx.prepare_cached(
                    "INSERT INTO transactions (product_id, date, amount, description, counterparty, kind, category_id,
                                               quantity, record_id, created_at) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,0)",
                )?
                .execute(params![p, date, amount, text, format!("Shop {}", r.below(400)), kind, category, quantity, record])?;
                let id = tx.last_insert_rowid();
                rows.push(json!({"table": "transactions", "id": id, "before": null, "after": {
                    "id": id, "product_id": p, "date": date, "amount": amount, "description": text, "kind": kind,
                    "category_id": category, "quantity": quantity, "record_id": record}}));
            }
        }
        let quantity = holding.then(|| format!("{}", 10 + from / 30));
        tx.execute(
            "INSERT INTO snapshots (product_id, date, value, quantity, record_id) VALUES (?1,?2,?3,?4,?5)",
            params![p, (start + Duration::days(to - 1)).to_string(), format!("{}.50", 1000 + r.below(90_000)), quantity, record],
        )?;
        tx.execute(
            "UPDATE records SET revert_json = ?2 WHERE id = ?1",
            params![record, json!({ "changes": rows }).to_string()],
        )?;
        Ok(())
    };
    let months = 365 * YEARS / 30;
    for p in 1..=12 {
        for m in 0..months / 2 {
            statement(p, m * 30, m * 30 + 30, r)?;
        }
    }
    for m in months / 2..months {
        for p in 1..=12 {
            statement(p, m * 30, m * 30 + 30, r)?;
        }
    }
    for goal in 1..=4i64 {
        tx.execute(
            "INSERT INTO goals (id, name, target, series, created_at) VALUES (?1, ?2, '5000', 'teal', 0)",
            params![goal, format!("Goal {goal}")],
        )?;
        for p in [1i64, 2, 8] {
            tx.execute(
                "INSERT INTO goal_sources (goal_id, product_id, amount, units) VALUES (?1, ?2, '100', ?3)",
                params![goal, p, (p == 8).then_some("1.5")],
            )?;
        }
    }
    // 30 currencies, each working day.
    let mut rate = tx.prepare("INSERT INTO fx_rates (date, currency, rate) VALUES (?1, ?2, ?3)")?;
    for day in (0..=365 * YEARS).filter(|d| d % 7 < 5) {
        for i in 0..30u8 {
            let code = match i {
                0 => "USD".to_string(),
                1 => "GBP".to_string(),
                i => format!("X{}{}", (b'A' + i % 26) as char, (b'A' + i / 26) as char),
            };
            rate.execute(params![
                (start + Duration::days(day)).to_string(),
                code,
                format!("1.{:04}", r.below(10_000))
            ])?;
        }
    }
    drop(rate);
    tx.commit()
}

/// A shared calendar as an .ics file: 3000 events, 80 of them repeating, with 400 moved occurrences.
fn shared_ics(today: NaiveDate) -> String {
    let r = &mut Rng(2);
    let mut out = String::from("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nX-WR-CALNAME:Shared\r\n");
    for i in 0..3000i64 {
        let day = today - Duration::days(r.below(365 * YEARS as u64) as i64);
        let d = day.format("%Y%m%d");
        let rule = if i < 80 { "RRULE:FREQ=WEEKLY\r\n" } else { "" };
        out += &format!(
            "BEGIN:VEVENT\r\nUID:event-{i}@example.test\r\nSUMMARY:Shared event {i}\r\nDTSTART;TZID=Europe/Berlin:{d}T100000\r\n\
             DTEND;TZID=Europe/Berlin:{d}T110000\r\n{rule}DESCRIPTION:Agenda item {i}\\, with some notes to read\r\n  before it starts\r\nEND:VEVENT\r\n"
        );
        for k in (1..=5).filter(|_| i < 80) {
            let d = (day + Duration::weeks(k)).format("%Y%m%d");
            out += &format!(
                "BEGIN:VEVENT\r\nUID:event-{i}@example.test\r\nRECURRENCE-ID;TZID=Europe/Berlin:{d}T100000\r\n\
                 SUMMARY:Moved {i}\r\nDTSTART;TZID=Europe/Berlin:{d}T140000\r\nDTEND;TZID=Europe/Berlin:{d}T150000\r\nEND:VEVENT\r\n"
            );
        }
    }
    out + "END:VCALENDAR\r\n"
}

fn own_calendar(c: &Connection, today: NaiveDate) -> rusqlite::Result<()> {
    let r = &mut Rng(3);
    let tx = c.unchecked_transaction()?;
    tx.execute(
        "INSERT INTO calendars (id, name, tint, kind, url, position, created_at, updated_at)
         VALUES (2, 'Shared', 'teal', 'link', 'https://example.test/a.ics', 2, 0, 0)",
        [],
    )?;
    // 3000 single events and 80 that repeat, a third with a reminder.
    for i in 0..3080i64 {
        let day = today - Duration::days(r.below(365 * YEARS as u64) as i64 - 60);
        let hour = 8 + r.below(10);
        let rule = (i >= 3000).then(|| ["daily", "weekly", "monthly", "yearly"][i as usize % 4]);
        tx.execute(
            "INSERT INTO events (calendar_id, uid, title, all_day, start, end, zone, place, notes, reminders, rule, created_at, updated_at)
             VALUES (1, ?1, ?2, 0, ?3, ?4, ?5, 'Office', ?6, ?7, ?8, 0, 0)",
            params![
                format!("own-{i}"),
                format!("Meeting {i}"),
                format!("{day}T{hour:02}:00"),
                format!("{day}T{:02}:00", hour + 1),
                (i % 3 == 0).then_some("Europe/London"),
                "Things to talk about, and where to park. ".repeat(4),
                if i % 3 == 0 { "[30]" } else { "[]" },
                rule.map(|f| json!({ "freq": f }).to_string()),
            ],
        )?;
    }
    tx.commit()
}

/// `days` days of health backup up to `today`: 20 metrics, a night and, every third day, a workout.
fn health_rows(today: NaiveDate, days: i64) -> Vec<health::Row> {
    let r = &mut Rng(4);
    let mut out = Vec::new();
    let mut put = |kind: String, key: String, date: &str, data: Value| {
        let digest = hex::encode(&Sha256::digest(data.to_string())[..8]);
        out.push(health::Row {
            kind,
            key,
            date: date.into(),
            digest,
            data,
        });
    };
    for back in (0..days).rev() {
        let date = (today - Duration::days(back)).to_string();
        for m in 0..20 {
            let data =
                json!({"value": r.below(20_000), "min": r.below(100), "max": r.below(200) + 100});
            put(format!("metric-{m}"), date.clone(), &date, data);
        }
        let stages: Vec<Value> = (0..30)
            .map(|i| json!({"stage": r.below(4), "from": i * 16, "to": i * 16 + 16}))
            .collect();
        put(
            "nights".into(),
            format!("{date}T00:10:00Z"),
            &date,
            json!({"minutes": 480, "stages": stages}),
        );
        if back % 3 == 0 {
            put(
                "workouts".into(),
                format!("{date}T18:00:00Z"),
                &date,
                json!({"type": "run", "km": 7.2, "minutes": 41}),
            );
        }
    }
    out
}

struct Bench {
    app: Router,
    token: String,
    only: String,
    runs: usize,
}

impl Bench {
    fn wants(&self, name: &str) -> bool {
        name.contains(&self.only)
    }

    fn report(&self, name: &str, mut ms: Vec<f64>, answer: &[u8]) {
        // JSON read back first, so the order of an object's fields doesn't matter.
        let read = serde_json::from_slice::<Value>(answer).map(|v| v.to_string().into_bytes());
        let answer = read.as_deref().unwrap_or(answer);
        ms.sort_by(f64::total_cmp);
        println!(
            "{name:<46} {:>9.3} ms  ({:.3} to {:.3})  {:>9} bytes  {}",
            ms[ms.len() / 2],
            ms[0],
            ms[ms.len() - 1],
            answer.len(),
            &hex::encode(Sha256::digest(answer))[..12]
        );
    }

    async fn call(&self, method: &str, uri: &str, body: Option<String>) {
        let name = format!("{method} {uri}");
        if !self.wants(&name) {
            return;
        }
        let mut ms = Vec::new();
        let mut answer = Default::default();
        for i in 0..=self.runs {
            let req = Request::builder()
                .method(method)
                .uri(uri)
                .header(header::AUTHORIZATION, format!("Bearer {}", self.token))
                .header(header::CONTENT_TYPE, "application/json")
                .body(Body::from(body.clone().unwrap_or_default()))
                .unwrap();
            let at = Instant::now();
            let resp = self.app.clone().oneshot(req).await.unwrap();
            assert!(resp.status().is_success(), "{name}: {}", resp.status());
            answer = resp.into_body().collect().await.unwrap().to_bytes();
            // The first run fills the caches: not counted.
            if i > 0 {
                ms.push(at.elapsed().as_secs_f64() * 1000.0);
            }
        }
        self.report(&name, ms, &answer);
    }

    fn time(&self, name: &str, mut f: impl FnMut() -> String) {
        if !self.wants(name) {
            return;
        }
        f();
        let mut answer = String::new();
        let ms = (0..self.runs)
            .map(|_| {
                let at = Instant::now();
                answer = f();
                at.elapsed().as_secs_f64() * 1000.0
            })
            .collect();
        self.report(name, ms, answer.as_bytes());
    }
}

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    let mut args = std::env::args().skip(1);
    let only = args.next().unwrap_or_default();
    let runs = args.next().map_or(Ok(15), |n| n.parse())?;

    let dir = tempfile::tempdir()?;
    let auth = DeviceAuth::new(dir.path());
    let token = auth.pair()?.to_string();
    let vaults = Arc::new(Vaults::new(dir.path()));
    // Cheap costs: the key derivation isn't what is measured.
    vaults.init(PASSPHRASE, KdfParams::with_costs(64, 1, 1))?;
    vaults.unlock_all(Secret::Passphrase(PASSPHRASE))?;
    let today = Utc::now().date_naive();
    let shared = shared_ics(today);
    vaults.with_conn(Domain::Finance, |c| finance(c, today))?;
    vaults.with_conn(Domain::Calendar, |c| own_calendar(c, today))?;
    let mut rows = health_rows(today, 365 * YEARS);
    // Two weeks sent again: what a phone's upload mostly is, unchanged.
    let recent = json!({"rows": health_rows(today, 365 * YEARS).split_off(rows.len() - 300).iter().map(|r| json!({
        "kind": r.kind, "key": r.key, "date": r.date, "digest": r.digest, "data": r.data})).collect::<Vec<_>>()});
    while !rows.is_empty() {
        let batch = rows.drain(..rows.len().min(health::MAX_ROWS)).collect();
        vaults.with_conn(Domain::Health, |c| {
            health::store(c, health::Upload { rows: batch }, 0).expect("stored");
            Ok(())
        })?;
    }
    let refresh = |now: i64| {
        let parsed = ics::parse(&shared, HOME).expect("an .ics file");
        vaults
            .with_conn(Domain::Calendar, |c| {
                Ok(links::store(c, 2, &parsed, true, now).expect("stored"))
            })
            .expect("open")
    };
    refresh(0);
    // As after a restart: the vaults opened anew, on what was written.
    vaults.lock_all();
    vaults.unlock_all(Secret::Passphrase(PASSPHRASE))?;

    let state = AppState::new(vaults.clone(), auth, Arc::new(|_| None));
    let b = Bench {
        app: router(state),
        token,
        only,
        runs,
    };
    let ago = |days: i64| (today - Duration::days(days)).to_string();

    b.call("GET", "/v1/status", None).await;
    b.call("GET", "/v1/finance/ledger", None).await;
    b.call("GET", "/v1/finance/goals", None).await;
    b.call("GET", "/v1/finance/fx", None).await;
    b.call(
        "PUT",
        "/v1/finance/goals/1/sources/1",
        Some(json!({"amount": "50"}).to_string()),
    )
    .await;
    let day = |b: NaiveDate| b.to_string();
    b.call(
        "GET",
        &format!(
            "/v1/calendar/events?from={}&to={}",
            ago(60),
            day(today + Duration::days(120))
        ),
        None,
    )
    .await;
    b.call("GET", "/v1/calendar/calendars", None).await;
    b.call("GET", "/v1/calendar/holidays", None).await;
    b.call(
        "GET",
        &format!("/v1/health/backup?from={}&to={}", ago(365), today),
        None,
    )
    .await;
    b.call(
        "GET",
        &format!("/v1/health/rows?from={}&to={}", ago(365), today),
        None,
    )
    .await;
    b.call("POST", "/v1/health/upload", Some(recent.to_string()))
        .await;

    let noon = today
        .and_hms_opt(12, 0, 0)
        .unwrap()
        .and_utc()
        .timestamp_millis();
    b.time("reminders::due (every 30 s)", || {
        let due = vaults.with_conn(Domain::Calendar, |c| {
            Ok(reminders::due(c, HOME, noon).expect("due"))
        });
        format!("{:?}", due.expect("open"))
    });
    b.time("ics::parse", || {
        format!("{:?}", ics::parse(&shared, HOME).expect("an .ics file"))
    });
    b.time("link refresh, nothing new", || format!("{:?}", refresh(1)));
    let mut round = 1;
    b.time("link refresh, every event changed", || {
        round += 1;
        let text = shared.replace("Agenda item", &format!("Agenda {round} item"));
        let parsed = ics::parse(&text, HOME).expect("an .ics file");
        let done = vaults.with_conn(Domain::Calendar, |c| {
            Ok(links::store(c, 2, &parsed, true, 1).expect("stored"))
        });
        format!("{:?}", done.expect("open"))
    });
    b.time("link added, then removed", || {
        let parsed = ics::parse(&shared, HOME).expect("an .ics file");
        let done = vaults.with_conn(Domain::Calendar, |c| {
            let cal = calendar::create_link(c, "Other", "sky", "https://example.test/b.ics", 0)
                .expect("created");
            let done = links::store(c, cal.id, &parsed, true, 0).expect("stored");
            calendar::delete_calendar(c, cal.id).expect("deleted");
            Ok(done)
        });
        format!("{:?}", done.expect("open"))
    });
    b.time("calendar::search", || {
        let found = vaults.with_conn(Domain::Calendar, |c| calendar::search(c, "event 29", 50));
        format!("{:?}", found.expect("open"))
    });
    let batch: Vec<ChangeInput> = serde_json::from_value(Value::Array(
        (0..500)
            .map(|i| {
                json!({"op": "create", "entity": "transaction", "fields": {"product": 1 + i % 6, "date": ago(i % 30),
                    "amount": format!("-{i}.10"), "description": format!("Statement line {i}"), "kind": "expense",
                    "category": 1 + i % 24}})
            })
            .collect(),
    ))?;
    let batch = changes::parse(batch).map_err(anyhow::Error::msg)?;
    b.time("proposal of 500 transactions, previewed", || {
        vaults
            .with_conn(Domain::Finance, |c| {
                Ok(changes::preview(c, "Statement", batch.clone())
                    .expect("previewed")
                    .1
                    .to_string())
            })
            .expect("open")
    });
    let sql = "SELECT top_category, substr(date, 1, 7) AS month, round(sum(CAST(amount AS REAL)), 2) AS total
               FROM v_transactions GROUP BY 1, 2 ORDER BY 1, 2";
    b.time("model query: spend by category and month", || {
        vaults
            .with_conn_mut(Domain::Finance, |c| {
                Ok::<_, nuo_server::vault::VaultError>(
                    readonly::query(c, sql, readonly::Limits::default()).expect("ran"),
                )
            })
            .map(|r| json!(r).to_string())
            .expect("open")
    });
    Ok(())
}
