//! The user's clock: the time zone that every date and time Nuo reads or
//! writes is in (the prompt's date, times in search results and summaries,
//! scheduled checks). The phone sets it as the `time_zone` setting; until
//! then it is the server's own.

use chrono::{Duration, Local, NaiveDate, NaiveDateTime, Offset, TimeZone, Utc};

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum Zone {
    /// The server's time zone: the user's isn't set.
    #[default]
    Server,
    Named(chrono_tz::Tz),
}

/// How the model reads a time: `Wed 2026-12-23 14:05`.
const SHOWN: &str = "%a %Y-%m-%d %H:%M";

impl Zone {
    /// An IANA time zone name, as the phone has it (`Europe/Lisbon`).
    pub fn parse(name: &str) -> Option<Self> {
        name.trim().parse().ok().map(Self::Named)
    }

    pub fn name(&self) -> Option<&'static str> {
        match self {
            Self::Server => None,
            Self::Named(tz) => Some(tz.name()),
        }
    }

    /// The local date and time at `ms` (Unix milliseconds).
    pub fn local(&self, ms: i64) -> Option<NaiveDateTime> {
        let utc = Utc.timestamp_millis_opt(ms).single()?;
        Some(match self {
            Self::Server => utc.with_timezone(&Local).naive_local(),
            Self::Named(tz) => utc.with_timezone(tz).naive_local(),
        })
    }

    /// The instant a local time names. One the clocks skip (spring forward)
    /// is moved to the first that exists after it; one that happens twice
    /// (fall back) is the first.
    pub fn instant(&self, local: NaiveDateTime) -> Option<i64> {
        (0..=16).find_map(|step| {
            let t = local + Duration::minutes(15 * step);
            match self {
                Self::Server => Local
                    .from_local_datetime(&t)
                    .earliest()
                    .map(|t| t.timestamp_millis()),
                Self::Named(tz) => tz
                    .from_local_datetime(&t)
                    .earliest()
                    .map(|t| t.timestamp_millis()),
            }
        })
    }

    pub fn now(&self) -> NaiveDateTime {
        self.local(Utc::now().timestamp_millis())
            .unwrap_or_else(|| Utc::now().naive_utc())
    }

    pub fn today(&self) -> NaiveDate {
        self.now().date()
    }

    /// When the day `day` starts (its first instant).
    pub fn day_start(&self, day: NaiveDate) -> i64 {
        let midnight = day.and_hms_opt(0, 0, 0).expect("midnight exists");
        // A day that starts in a DST gap starts at the first time that exists.
        (0..=24 * 4)
            .find_map(|q| self.instant(midnight + Duration::minutes(15 * q)))
            .unwrap_or_else(|| midnight.and_utc().timestamp_millis())
    }

    /// `ms` as the model reads it: `Wed 2026-12-23 14:05`.
    pub fn show(&self, ms: i64) -> String {
        self.local(ms)
            .map(|t| t.format(SHOWN).to_string())
            .unwrap_or_default()
    }

    /// The zone, with its offset from UTC at `ms`: `Europe/Lisbon (UTC+00:00)`,
    /// or `UTC+00:00` when it is the server's.
    pub fn label(&self, ms: i64) -> String {
        let seconds = match self {
            Self::Server => Local
                .offset_from_utc_datetime(&utc(ms))
                .fix()
                .local_minus_utc(),
            Self::Named(tz) => tz
                .offset_from_utc_datetime(&utc(ms))
                .fix()
                .local_minus_utc(),
        };
        let sign = if seconds < 0 { '-' } else { '+' };
        let (h, m) = (seconds.abs() / 3600, seconds.abs() % 3600 / 60);
        let offset = format!("UTC{sign}{h:02}:{m:02}");
        match self.name() {
            Some(name) => format!("{name} ({offset})"),
            None => offset,
        }
    }
}

fn utc(ms: i64) -> NaiveDateTime {
    Utc.timestamp_millis_opt(ms)
        .single()
        .map(|t| t.naive_utc())
        .unwrap_or_default()
}

/// How far ahead `to` is from `from`, roughly: `in 3 days 4 hours`,
/// `in 25 minutes`.
pub fn ahead(from: i64, to: i64) -> String {
    let minutes = (to - from).max(0) / 60_000;
    let (days, hours, mins) = (minutes / 1440, minutes % 1440 / 60, minutes % 60);
    let unit = |n: i64, one: &str| format!("{n} {one}{}", if n == 1 { "" } else { "s" });
    let parts = match (days, hours) {
        (0, 0) => vec![unit(mins, "minute")],
        (0, h) => [unit(h, "hour")]
            .into_iter()
            .chain((mins > 0).then(|| unit(mins, "minute")))
            .collect(),
        (d, h) => [unit(d, "day")]
            .into_iter()
            .chain((h > 0).then(|| unit(h, "hour")))
            .collect(),
    };
    format!("in {}", parts.join(" "))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn at(s: &str) -> NaiveDateTime {
        NaiveDateTime::parse_from_str(s, "%Y-%m-%d %H:%M").unwrap()
    }

    #[test]
    fn a_named_zone_reads_and_writes_its_own_local_time() {
        let lisbon = Zone::parse("Europe/Lisbon").unwrap();
        let tokyo = Zone::parse(" Asia/Tokyo ").unwrap();
        assert_eq!(Zone::parse("Mars/Olympus"), None);
        let noon = lisbon.instant(at("2026-12-23 12:00")).unwrap();
        assert_eq!(lisbon.show(noon), "Wed 2026-12-23 12:00");
        assert_eq!(tokyo.show(noon), "Wed 2026-12-23 21:00");
        assert_eq!(lisbon.label(noon), "Europe/Lisbon (UTC+00:00)");
        assert_eq!(tokyo.label(noon), "Asia/Tokyo (UTC+09:00)");
        let summer = lisbon.instant(at("2026-07-01 12:00")).unwrap();
        assert_eq!(lisbon.label(summer), "Europe/Lisbon (UTC+01:00)");
        let ny = Zone::parse("America/New_York").unwrap();
        assert_eq!(ny.label(noon), "America/New_York (UTC-05:00)");
        assert_eq!(
            tokyo.day_start(at("2026-12-24 00:00").date()),
            noon + 3 * 3_600_000
        );
    }

    #[test]
    fn skipped_times_move_forward_and_repeated_ones_are_the_first() {
        let lisbon = Zone::parse("Europe/Lisbon").unwrap();
        // 2027-03-28 01:00 -> 02:00 in Lisbon: 01:30 doesn't exist.
        let gap = lisbon.instant(at("2027-03-28 01:30")).unwrap();
        assert_eq!(lisbon.show(gap), "Sun 2027-03-28 02:00");
        // 2027-10-31 02:00 -> 01:00: 01:30 happens twice; the first is UTC+1.
        let twice = lisbon.instant(at("2027-10-31 01:30")).unwrap();
        assert_eq!(lisbon.label(twice), "Europe/Lisbon (UTC+01:00)");
    }

    #[test]
    fn how_far_ahead_reads_roughly() {
        let m = 60_000;
        assert_eq!(ahead(0, 25 * m), "in 25 minutes");
        assert_eq!(ahead(0, 61 * m), "in 1 hour 1 minute");
        assert_eq!(ahead(0, 120 * m), "in 2 hours");
        assert_eq!(ahead(0, (3 * 1440 + 4 * 60 + 5) * m), "in 3 days 4 hours");
        assert_eq!(ahead(0, 1440 * m), "in 1 day");
    }
}
