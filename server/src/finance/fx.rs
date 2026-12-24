//! Exchange rates: the European Central Bank's daily reference rates, as
//! Frankfurter serves them, kept in the finance vault.
//!
//! Every rate is units of a currency per 1 EUR on a working day. A date with
//! no rate of its own (a weekend, a holiday, today before the ECB publishes
//! at about 16:00 CET) takes the last one before it. Converting between two
//! currencies goes through EUR.
//!
//! The server fetches rates while the finance vault is open: when it is
//! unlocked, and then every few hours. It keeps every currency Frankfurter
//! has, from the oldest date the ledger needs (its first snapshot or
//! transaction) to today, so a currency added later already has its history.

use std::{
    collections::{BTreeMap, HashMap},
    sync::{Arc, Mutex},
    time::Duration,
};

use chrono::{Datelike, NaiveDate, Utc};
use rusqlite::{Connection, OptionalExtension, params};
use rust_decimal::{Decimal, RoundingStrategy};
use serde::{Deserialize, Serialize};
use serde_json::Value;

use super::goals::decimal;
use crate::vault::{Domain, VaultError, Vaults};

/// The currency every rate is quoted against.
pub const BASE: &str = "EUR";

/// The first day the ECB published rates.
const FIRST_DAY: NaiveDate = NaiveDate::from_ymd_opt(1999, 1, 4).expect("valid date");

/// How far back to fetch when the ledger has no dates yet.
const EMPTY_LEDGER_DAYS: u64 = 14;

/// The latest rate of every currency stored (EUR included, at 1).
#[derive(Debug, Clone, Default)]
pub struct Latest {
    rates: HashMap<String, Decimal>,
    /// The newest date among them.
    pub as_of: Option<String>,
}

impl Latest {
    pub fn load(conn: &Connection) -> rusqlite::Result<Latest> {
        let mut rates = HashMap::from([(BASE.to_string(), Decimal::ONE)]);
        let mut as_of: Option<String> = None;
        // Steps from currency to currency in the primary key: grouping by
        // currency would read every rate of every day.
        let mut stmt = conn.prepare_cached(
            "WITH RECURSIVE c (currency) AS (
                 SELECT min(currency) FROM fx_rates
                 UNION ALL
                 SELECT (SELECT min(currency) FROM fx_rates WHERE currency > c.currency)
                 FROM c WHERE c.currency IS NOT NULL)
             SELECT f.currency, f.rate, f.date FROM c JOIN fx_rates f ON f.currency = c.currency
             WHERE f.date = (SELECT max(date) FROM fx_rates WHERE currency = c.currency)",
        )?;
        let rows = stmt.query_map([], |r| {
            Ok((
                r.get::<_, String>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, String>(2)?,
            ))
        })?;
        for row in rows {
            let (currency, rate, date) = row?;
            if let Some(rate) = decimal(&rate).filter(|r| *r > Decimal::ZERO) {
                rates.insert(currency, rate);
            }
            if as_of.as_ref().is_none_or(|a| date > *a) {
                as_of = Some(date);
            }
        }
        Ok(Latest { rates, as_of })
    }

    /// Units of `currency` per 1 EUR, if there is a rate for it.
    pub fn rate(&self, currency: &str) -> Option<Decimal> {
        self.rates.get(currency).copied()
    }

    /// `amount` of `from` in `to`, rounded to cents; None without a rate
    /// for both.
    pub fn convert(&self, amount: Decimal, from: &str, to: &str) -> Option<Decimal> {
        if from == to {
            return Some(cents(amount));
        }
        let (f, t) = (self.rate(from)?, self.rate(to)?);
        let converted = amount.checked_div(f)?.checked_mul(t)?;
        Some(cents(converted))
    }

    /// Every rate, by currency, as exact decimal text.
    pub fn all(&self) -> BTreeMap<String, String> {
        self.rates
            .iter()
            .map(|(c, r)| (c.clone(), r.normalize().to_string()))
            .collect()
    }
}

/// Rounded to two decimals, halves away from zero.
pub fn cents(d: Decimal) -> Decimal {
    d.round_dp_with_strategy(2, RoundingStrategy::MidpointAwayFromZero)
        .normalize()
}

/// The rates of `currencies` (EUR left out: it is always 1) from the rate
/// in force on `from` onwards: currency → date → rate.
pub fn history(
    conn: &Connection,
    currencies: &[String],
    from: Option<&str>,
) -> rusqlite::Result<BTreeMap<String, BTreeMap<String, String>>> {
    let mut out: BTreeMap<String, BTreeMap<String, String>> = BTreeMap::new();
    let mut stmt = conn.prepare_cached(
        "SELECT date, rate FROM fx_rates WHERE currency = ?1
         AND date >= coalesce((SELECT max(date) FROM fx_rates WHERE currency = ?1 AND date <= ?2), ?2)
         ORDER BY date",
    )?;
    for c in currencies {
        if c == BASE || out.contains_key(c) {
            continue;
        }
        let rows = stmt
            .query_map(params![c, from.unwrap_or("0000-00-00")], |r| {
                Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
            })?
            .collect::<rusqlite::Result<BTreeMap<_, _>>>()?;
        if !rows.is_empty() {
            out.insert(c.clone(), rows);
        }
    }
    Ok(out)
}

/// Store rates, replacing any already there for the same date and currency
/// (the latest day's can still change). Returns how many were written.
pub fn store(conn: &Connection, rates: &[Rate]) -> rusqlite::Result<usize> {
    let tx = conn.unchecked_transaction()?;
    {
        let mut stmt = tx.prepare_cached(
            "INSERT INTO fx_rates (date, currency, rate) VALUES (?1, ?2, ?3)
             ON CONFLICT (currency, date) DO UPDATE SET rate = excluded.rate",
        )?;
        for r in rates {
            stmt.execute(params![r.date, r.currency, r.rate])?;
        }
    }
    tx.commit()?;
    Ok(rates.len())
}

#[derive(Debug, Clone, PartialEq)]
pub struct Rate {
    pub date: String,
    pub currency: String,
    pub rate: String,
}

/// The date ranges still to fetch: on from the newest rate stored (that
/// day again, as it may have changed), then back to the start of the year
/// of the oldest date the ledger needs (its first snapshot or transaction).
/// `forward`: whether to look for new rates at all.
pub fn plan(conn: &Connection, today: NaiveDate, forward: bool) -> rusqlite::Result<Vec<Span>> {
    let day = |s: Option<String>| s.and_then(|s| NaiveDate::parse_from_str(&s, "%Y-%m-%d").ok());
    let needed = day(conn.query_row(
        "SELECT min(d) FROM (SELECT min(date) AS d FROM snapshots
                             UNION ALL SELECT min(date) FROM transactions)",
        [],
        |r| r.get(0),
    )?)
    .unwrap_or(today - chrono::Days::new(EMPTY_LEDGER_DAYS))
    // From the start of that year: requests say less about the ledger.
    .with_day(1)
    .and_then(|d| d.with_month(1))
    .unwrap_or(FIRST_DAY)
    // Not clamp: a clock set before 1999 would make it panic.
    .max(FIRST_DAY)
    .min(today);
    let (oldest, newest): (Option<String>, Option<String>) = conn
        .query_row("SELECT min(date), max(date) FROM fx_rates", [], |r| {
            Ok((r.get(0)?, r.get(1)?))
        })
        .optional()?
        .unwrap_or_default();
    let mut ranges = Vec::new();
    match (day(oldest), day(newest)) {
        (Some(oldest), Some(newest)) => {
            // New rates first: a backfill that fails doesn't hold them up.
            if forward && newest < today {
                ranges.push(Span {
                    from: newest,
                    to: today,
                    backfill: false,
                });
            }
            if needed < oldest {
                ranges.push(Span {
                    from: needed,
                    to: oldest.pred_opt().unwrap_or(oldest),
                    backfill: true,
                });
            }
        }
        _ => ranges.push(Span {
            from: needed,
            to: today,
            backfill: false,
        }),
    }
    Ok(ranges)
}

/// Dates to fetch. A backfill reaches back from the oldest rate stored;
/// anything else goes on from the newest.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Span {
    pub from: NaiveDate,
    pub to: NaiveDate,
    pub backfill: bool,
}

/// Read a Frankfurter time series: `{"rates": {"2026-12-07": {"USD": 1.0865, ...}}}`.
/// Numbers are taken as written (never through floats' rounding), and a
/// rate that isn't a positive decimal is skipped.
pub fn parse_series(body: &[u8]) -> Result<Vec<Rate>, String> {
    #[derive(Deserialize)]
    struct Series {
        rates: BTreeMap<String, BTreeMap<String, Value>>,
    }
    let s: Series = serde_json::from_slice(body).map_err(|e| format!("unreadable rates: {e}"))?;
    let mut out = Vec::new();
    for (date, rates) in s.rates {
        if NaiveDate::parse_from_str(&date, "%Y-%m-%d").is_err() || date.len() != 10 {
            continue;
        }
        for (currency, v) in rates {
            let text = match &v {
                Value::Number(n) => n.to_string(),
                Value::String(s) => s.clone(),
                _ => continue,
            };
            let valid_currency =
                currency.len() == 3 && currency.bytes().all(|b| b.is_ascii_uppercase());
            match decimal(&text) {
                Some(d) if d > Decimal::ZERO && valid_currency && currency != BASE => {
                    out.push(Rate {
                        date: date.clone(),
                        currency: currency.clone(),
                        rate: d.normalize().to_string(),
                    })
                }
                _ => {}
            }
        }
    }
    Ok(out)
}

/// Fetches rates and keeps them current while the finance vault is open.
pub struct FxSync {
    http: reqwest::Client,
    /// Frankfurter's v1 API, e.g. `https://api.frankfurter.dev/v1`.
    base_url: String,
    status: Mutex<SyncStatus>,
    /// When new rates were last fetched (not a backfill); None to fetch soon.
    forward_at: Mutex<Option<tokio::time::Instant>>,
    /// Woken to sync now (after an unlock).
    wake: tokio::sync::Notify,
    /// One sync at a time.
    running: tokio::sync::Mutex<()>,
}

/// How the last sync went, for the app.
#[derive(Debug, Clone, Default, Serialize, PartialEq)]
pub struct SyncStatus {
    /// When rates were last fetched and stored (ms since the epoch).
    pub synced_at: Option<i64>,
    /// Why the last attempt failed, if it did.
    pub error: Option<String>,
}

/// A random 30 s to 5 min.
fn unlock_delay() -> Duration {
    let mut b = [0u8; 2];
    let r = getrandom::fill(&mut b).map_or(0, |()| u16::from_le_bytes(b));
    Duration::from_secs(30 + u64::from(r) % 270)
}

/// New rates are looked for this often (the ECB publishes once a working day).
const FORWARD_EVERY: Duration = Duration::from_secs(6 * 3600);
/// How often the loop wakes to see whether a sync is due.
const TICK: Duration = Duration::from_secs(3600);

impl FxSync {
    pub fn new(base_url: &str) -> Result<Arc<FxSync>, reqwest::Error> {
        Ok(Arc::new(FxSync {
            http: reqwest::Client::builder()
                .timeout(Duration::from_secs(60))
                .build()?,
            base_url: base_url.trim_end_matches('/').to_string(),
            status: Mutex::default(),
            forward_at: Mutex::default(),
            wake: tokio::sync::Notify::new(),
            running: tokio::sync::Mutex::new(()),
        }))
    }

    pub fn status(&self) -> SyncStatus {
        self.status.lock().unwrap().clone()
    }

    /// Ask the loop to sync now (it does nothing while the vault is locked).
    pub fn wake(&self) {
        self.wake.notify_one();
    }

    /// Sync whenever woken, and every hour check whether one is due.
    pub async fn run(self: Arc<Self>, vaults: Arc<Vaults>) {
        loop {
            let forward = self
                .forward_at
                .lock()
                .unwrap()
                .is_none_or(|t| t.elapsed() >= FORWARD_EVERY);
            match self.sync(&vaults, forward).await {
                Ok(_) | Err(SyncError::Locked) => {}
                Err(e) => tracing::warn!(error = %e, "exchange rates not updated"),
            }
            tokio::select! {
                _ = tokio::time::sleep(TICK) => {}
                _ = self.wake.notified() => {
                    *self.forward_at.lock().unwrap() = None;
                    // Not at the moment of the unlock: a request then would
                    // tell Frankfurter when the user opens the app.
                    tokio::time::sleep(unlock_delay()).await;
                }
            }
        }
    }

    /// Fetch what is missing and store it. `forward`: look for new rates
    /// too, not only fill the past the ledger needs. Returns rates stored.
    pub async fn sync(&self, vaults: &Arc<Vaults>, forward: bool) -> Result<usize, SyncError> {
        let _one = self.running.lock().await;
        let today = Utc::now().date_naive();
        let v = vaults.clone();
        let ranges = tokio::task::spawn_blocking(move || {
            v.with_conn_try(Domain::Finance, |c| {
                Ok::<_, VaultError>(plan(c, today, forward)?)
            })
        })
        .await
        .map_err(|_| SyncError::Failed("sync task failed".into()))?
        .map_err(|e| match e {
            VaultError::Locked | VaultError::NotFound | VaultError::NotInitialized => {
                SyncError::Locked
            }
            e => SyncError::Failed(e.to_string()),
        })?;
        let mut stored = 0;
        // Each range on its own: one that fails doesn't stop the others.
        let mut result: Result<(), SyncError> = Ok(());
        for span in ranges {
            match self.fetch_and_store(vaults, span).await {
                Ok(n) => {
                    stored += n;
                    if !span.backfill {
                        *self.forward_at.lock().unwrap() = Some(tokio::time::Instant::now());
                    }
                }
                Err(SyncError::Locked) => {
                    result = Err(SyncError::Locked);
                    break;
                }
                Err(e) if result.is_ok() => result = Err(e),
                Err(_) => {}
            }
        }
        let mut status = self.status.lock().unwrap();
        match &result {
            Ok(()) => {
                if stored > 0 || forward {
                    status.synced_at = Some(Utc::now().timestamp_millis());
                }
                status.error = None;
                if stored > 0 {
                    tracing::info!(stored, "exchange rates updated");
                }
            }
            Err(SyncError::Locked) => {}
            Err(e) => {
                // Some ranges may have been stored all the same.
                if stored > 0 {
                    status.synced_at = Some(Utc::now().timestamp_millis());
                }
                status.error = Some(e.to_string());
            }
        }
        result.map(|()| stored)
    }

    /// Stored a few thousand at a time, so the vault isn't held for long.
    async fn fetch_and_store(&self, vaults: &Arc<Vaults>, span: Span) -> Result<usize, SyncError> {
        let mut rates = self.fetch(span.from, span.to).await?;
        // Kept contiguous with what is stored if this stops halfway: a
        // backfill newest first, so the oldest date stored marks how far
        // it got; new rates oldest first, so the newest does.
        if span.backfill {
            rates.reverse();
        }
        let mut stored = 0;
        for chunk in rates.chunks(5000) {
            let (v, chunk) = (vaults.clone(), chunk.to_vec());
            stored += tokio::task::spawn_blocking(move || {
                v.with_conn_try(Domain::Finance, |c| Ok::<_, VaultError>(store(c, &chunk)?))
            })
            .await
            .map_err(|_| SyncError::Failed("sync task failed".into()))?
            .map_err(|e| match e {
                VaultError::Locked => SyncError::Locked,
                e => SyncError::Failed(e.to_string()),
            })?;
        }
        Ok(stored)
    }

    async fn fetch(&self, from: NaiveDate, to: NaiveDate) -> Result<Vec<Rate>, SyncError> {
        let url = format!("{}/{from}..{to}", self.base_url);
        let resp = self
            .http
            .get(&url)
            .send()
            .await
            .map_err(|e| SyncError::Failed(format!("Frankfurter unreachable: {e}")))?;
        let status = resp.status();
        if !status.is_success() {
            return Err(SyncError::Failed(format!("Frankfurter answered {status}")));
        }
        let body = resp
            .bytes()
            .await
            .map_err(|e| SyncError::Failed(format!("Frankfurter unreachable: {e}")))?;
        parse_series(&body).map_err(SyncError::Failed)
    }
}

#[derive(Debug, thiserror::Error)]
pub enum SyncError {
    /// The finance vault is locked: nothing to write to yet.
    #[error("the vault is locked")]
    Locked,
    #[error("{0}")]
    Failed(String),
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::finance::test_db as db;

    fn rate(date: &str, currency: &str, rate: &str) -> Rate {
        Rate {
            date: date.into(),
            currency: currency.into(),
            rate: rate.into(),
        }
    }

    fn spans(r: rusqlite::Result<Vec<Span>>) -> Vec<(NaiveDate, NaiveDate)> {
        r.unwrap().into_iter().map(|s| (s.from, s.to)).collect()
    }

    fn d(s: &str) -> NaiveDate {
        NaiveDate::parse_from_str(s, "%Y-%m-%d").unwrap()
    }

    #[test]
    fn reads_frankfurter_numbers_exactly() {
        let body =
            br#"{"amount":1.0,"base":"EUR","start_date":"2026-11-27","end_date":"2026-12-01",
            "rates":{"2026-11-27":{"GBP":0.83504,"USD":1.0957,"ISK":137.0,"IDR":19963.79},
                     "2026-12-01":{"USD":1.0907,"bad":1,"EUR":1,"XYZ":-1,"ABC":"oops"}}}"#;
        let rates = parse_series(body).unwrap();
        assert_eq!(
            rates,
            vec![
                rate("2026-11-27", "GBP", "0.83504"),
                rate("2026-11-27", "IDR", "19963.79"),
                rate("2026-11-27", "ISK", "137"),
                rate("2026-11-27", "USD", "1.0957"),
                rate("2026-12-01", "USD", "1.0907"),
            ]
        );
        assert!(parse_series(b"<html>").is_err());
    }

    #[test]
    fn each_currency_has_its_own_latest_rate() {
        let c = db();
        let none = Latest::load(&c).unwrap();
        assert_eq!((none.all().len(), none.as_of), (1, None));
        // A currency no longer quoted (HRK) keeps its last rate.
        let rates = [
            rate("2022-12-29", "HRK", "7.5365"),
            rate("2022-12-30", "HRK", "7.5345"),
            rate("2022-12-30", "USD", "1.0666"),
            rate("2026-12-01", "USD", "1.0907"),
            rate("2026-11-30", "GBP", "0.835"),
        ];
        store(&c, &rates).unwrap();
        let l = Latest::load(&c).unwrap();
        assert_eq!(l.as_of.as_deref(), Some("2026-12-01"));
        let all: Vec<(String, String)> = l.all().into_iter().collect();
        let of = |c: &str, r: &str| (c.to_string(), r.to_string());
        assert_eq!(
            all,
            [
                of("EUR", "1"),
                of("GBP", "0.835"),
                of("HRK", "7.5345"),
                of("USD", "1.0907")
            ]
        );
    }

    #[test]
    fn the_latest_rate_converts_through_eur() {
        let c = db();
        store(
            &c,
            &[
                rate("2026-12-01", "USD", "1.0907"),
                rate("2026-12-02", "USD", "1.08"),
                rate("2026-12-01", "GBP", "0.8"),
            ],
        )
        .unwrap();
        // The latest day can be stored again, changed.
        store(&c, &[rate("2026-12-02", "USD", "1.2")]).unwrap();
        let l = Latest::load(&c).unwrap();
        assert_eq!(l.as_of.as_deref(), Some("2026-12-02"));
        assert_eq!(l.rate("USD"), Some(Decimal::new(12, 1)));
        let dec = |s: &str| decimal(s).unwrap();
        assert_eq!(l.convert(dec("120"), "USD", "EUR"), Some(dec("100")));
        assert_eq!(l.convert(dec("120"), "USD", "GBP"), Some(dec("80")));
        assert_eq!(l.convert(dec("10"), "GBP", "USD"), Some(dec("15")));
        assert_eq!(l.convert(dec("1"), "EUR", "USD"), Some(dec("1.2")));
        assert_eq!(l.convert(dec("1"), "JPY", "EUR"), None);
        assert_eq!(l.convert(dec("7"), "JPY", "JPY"), Some(dec("7")));
        // Thirds round to cents.
        assert_eq!(
            l.convert(dec("1"), "EUR", "USD").map(cents),
            Some(dec("1.2"))
        );
        assert_eq!(l.convert(dec("10"), "USD", "EUR"), Some(dec("8.33")));

        let h = history(
            &c,
            &["USD".into(), "EUR".into(), "JPY".into()],
            Some("2026-12-02"),
        )
        .unwrap();
        assert_eq!(h.len(), 1);
        assert_eq!(h["USD"].keys().collect::<Vec<_>>(), ["2026-12-02"]);
        // From a date with no rate of its own: the one in force then.
        let h = history(&c, &["USD".into()], Some("2026-12-01")).unwrap();
        assert_eq!(h["USD"].len(), 2);
        let h = history(&c, &["GBP".into()], Some("2026-12-31")).unwrap();
        assert_eq!(h["GBP"].keys().collect::<Vec<_>>(), ["2026-12-01"]);
    }

    #[test]
    fn plans_back_to_the_ledger_and_on_to_today() {
        let c = db();
        let today = d("2026-12-08");
        // Nothing yet: the last two weeks, from the start of the year.
        assert_eq!(spans(plan(&c, today, true)), [(d("2026-01-01"), today)]);
        c.execute_batch(
            "INSERT INTO institutions (id, name, type, created_at) VALUES (1, 'B', 'bank', 0);
             INSERT INTO asset_classes (id, name, series) VALUES (1, 'Cash', 'teal');
             INSERT INTO products (id, institution_id, asset_class_id, name, currency, created_at)
               VALUES (1, 1, 1, 'Current', 'USD', 0);
             INSERT INTO snapshots (product_id, date, value) VALUES (1, '2026-01-15', '10');
             INSERT INTO transactions (product_id, date, amount, description, kind, created_at)
               VALUES (1, '2025-06-01', '-1', 'x', 'expense', 0);",
        )
        .unwrap();
        assert_eq!(spans(plan(&c, today, true)), [(d("2025-01-01"), today)]);
        store(
            &c,
            &[
                rate("2025-09-01", "USD", "1.1"),
                rate("2026-12-04", "USD", "1.1"),
            ],
        )
        .unwrap();
        assert_eq!(
            spans(plan(&c, today, true)),
            [(d("2026-12-04"), today), (d("2025-01-01"), d("2025-08-31"))]
        );
        assert_eq!(
            spans(plan(&c, today, false)),
            [(d("2025-01-01"), d("2025-08-31"))]
        );
        store(
            &c,
            &[
                rate("2024-12-31", "USD", "1.1"),
                rate("2026-12-08", "USD", "1.1"),
            ],
        )
        .unwrap();
        assert!(spans(plan(&c, today, true)).is_empty());
    }

    /// Against the real Frankfurter: `cargo test -- --ignored live_frankfurter`.
    #[tokio::test]
    #[ignore = "needs the network"]
    async fn live_frankfurter() {
        let fx = FxSync::new("https://api.frankfurter.dev/v1").unwrap();
        let rates = fx.fetch(d("2026-11-27"), d("2026-12-02")).await.unwrap();
        assert!(
            rates
                .iter()
                .any(|r| r.date == "2026-11-27" && r.currency == "USD")
        );
        assert!(rates.len() > 100, "{}", rates.len());
        // A weekend alone still brings the Friday before.
        let rates = fx.fetch(d("2026-11-28"), d("2026-11-29")).await.unwrap();
        assert!(rates.iter().all(|r| r.date == "2026-11-27"), "{rates:?}");
        assert!(!rates.is_empty());
    }
}
