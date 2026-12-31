//! Repeating events: the part of RFC 5545's RRULE that calendars use in
//! practice, worked out in the event's own wall-clock time (a weekly 9:00
//! stays at 9:00 across a change of clocks, as in every calendar app).

use chrono::{Datelike, Duration, NaiveDate, NaiveDateTime, NaiveTime, Weekday};
use serde::{Deserialize, Serialize};

/// How often a rule repeats.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Freq {
    Daily,
    Weekly,
    Monthly,
    Yearly,
}

/// A repeat rule. `by_day` holds weekdays as two letters (`MO`), or, for a
/// monthly rule, with an ordinal (`2TU` the second Tuesday, `-1FR` the
/// last Friday). `until` is a day (`2027-06-30`, inclusive) or a local
/// time (`2027-06-30T09:00`).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Rule {
    pub freq: Freq,
    #[serde(default = "one", skip_serializing_if = "is_one")]
    pub interval: u32,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub by_day: Vec<String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub by_month_day: Vec<i32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub count: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub until: Option<String>,
}

fn one() -> u32 {
    1
}

fn is_one(n: &u32) -> bool {
    *n == 1
}

/// Repeats checked before giving up on finding the next one: a rule that
/// can never match (the 31st of every February) stops here.
const MAX_STEPS: usize = 100_000;

/// Days one rule can list: more than any real one has. A monthly rule goes
/// through them all for each month.
const MAX_DAYS: usize = 100;

/// Longest a weekday is written (`-1FR`), with room for a space or two, and an
/// `until`. Each occurrence carries its rule, so a longer one, padded with
/// zeros or spaces, would be copied hundreds of times.
const MAX_DAY_BYTES: usize = 8;
const MAX_UNTIL_BYTES: usize = 32;

/// Most occurrences one event is expanded to, whatever the range.
pub const MAX_OCCURRENCES: usize = 5_000;

pub(crate) fn weekday(code: &str) -> Option<Weekday> {
    Some(match code {
        "MO" => Weekday::Mon,
        "TU" => Weekday::Tue,
        "WE" => Weekday::Wed,
        "TH" => Weekday::Thu,
        "FR" => Weekday::Fri,
        "SA" => Weekday::Sat,
        "SU" => Weekday::Sun,
        _ => return None,
    })
}

/// `2TU` → (Some(2), Tue); `MO` → (None, Mon).
fn parse_by_day(s: &str) -> Option<(Option<i32>, Weekday)> {
    if s.len() > MAX_DAY_BYTES {
        return None;
    }
    let s = s.trim().to_ascii_uppercase();
    if s.len() < 2 {
        return None;
    }
    // Checked: two bytes from the end may be inside a character that isn't a letter.
    let (n, day) = s.split_at_checked(s.len() - 2)?;
    let day = weekday(day)?;
    if n.is_empty() {
        return Some((None, day));
    }
    let n: i32 = n.trim_start_matches('+').parse().ok()?;
    ((1..=5).contains(&n.unsigned_abs())).then_some((Some(n), day))
}

/// 1st, 2nd, 3rd, 4th, 11th, 22nd.
fn ordinal(n: i32) -> String {
    let suffix = match (n % 10, n % 100) {
        (_, 11..=13) => "th",
        (1, _) => "st",
        (2, _) => "nd",
        (3, _) => "rd",
        _ => "th",
    };
    format!("{n}{suffix}")
}

/// The time an `until` names: a day means the end of it.
pub fn until_time(s: &str) -> Option<NaiveDateTime> {
    if let Ok(d) = NaiveDate::parse_from_str(s, "%Y-%m-%d") {
        return d.and_hms_opt(23, 59, 59);
    }
    // Any year: "no end" is often written as the last second of 9999 in UTC, which
    // is in the year 10000 further east. It is only compared, never added to.
    NaiveDateTime::parse_from_str(s, "%Y-%m-%dT%H:%M")
        .or_else(|_| NaiveDateTime::parse_from_str(s, "%Y-%m-%dT%H:%M:%S"))
        .ok()
}

impl Rule {
    /// Why the rule can't be used, if it can't.
    pub fn check(&self) -> Result<(), String> {
        if self.interval == 0 || self.interval > 1000 {
            return Err("interval: 1 to 1000".into());
        }
        if self.by_day.len() > MAX_DAYS || self.by_month_day.len() > MAX_DAYS {
            return Err(format!("by_day, by_month_day: up to {MAX_DAYS} each"));
        }
        for d in &self.by_day {
            match parse_by_day(d) {
                None => {
                    return Err(format!(
                        "by_day {d:?}: MO to SU, or 2TU, -1FR in a monthly rule"
                    ));
                }
                Some((Some(_), _)) if self.freq != Freq::Monthly => {
                    return Err(format!(
                        "by_day {d:?}: a numbered weekday only in a monthly rule"
                    ));
                }
                _ => {}
            }
        }
        if !self.by_month_day.is_empty() && self.freq != Freq::Monthly {
            return Err("by_month_day: only in a monthly rule".into());
        }
        if self
            .by_month_day
            .iter()
            .any(|d| *d == 0 || d.unsigned_abs() > 31)
        {
            return Err("by_month_day: 1 to 31, or -1 for the last day".into());
        }
        if self.count == Some(0) {
            return Err("count: at least 1".into());
        }
        if let Some(u) = &self.until
            && (u.len() > MAX_UNTIL_BYTES || until_time(u).is_none())
        {
            return Err(format!("until {u:?}: YYYY-MM-DD"));
        }
        Ok(())
    }

    /// A rule as stored, less any weekday too long to be one and days past
    /// the most it can list: kept from before they were refused.
    pub fn stored(mut self) -> Rule {
        self.by_day.retain(|d| d.len() <= MAX_DAY_BYTES);
        self.by_day.truncate(MAX_DAYS);
        self.by_month_day.truncate(MAX_DAYS);
        self
    }

    /// In a few words, for the model and the app: "every 2 weeks on Mon, Wed".
    pub fn describe(&self) -> String {
        let unit = match self.freq {
            Freq::Daily => "day",
            Freq::Weekly => "week",
            Freq::Monthly => "month",
            Freq::Yearly => "year",
        };
        let mut s = if self.interval == 1 {
            format!("every {unit}")
        } else {
            format!("every {} {unit}s", self.interval)
        };
        if !self.by_day.is_empty() {
            // "Tue", "the 2nd Tue", "the last Fri": words, never the codes.
            let days: Vec<String> = self
                .by_day
                .iter()
                .map(|d| match parse_by_day(d) {
                    Some((n, w)) => {
                        let w = ["Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"]
                            [w.num_days_from_monday() as usize];
                        match n {
                            None => w.to_string(),
                            Some(-1) => format!("the last {w}"),
                            Some(n) if n < 0 => format!("the {} from last {w}", ordinal(-n)),
                            Some(n) => format!("the {} {w}", ordinal(n)),
                        }
                    }
                    None => d.clone(),
                })
                .collect();
            s += &format!(" on {}", days.join(", "));
        }
        if !self.by_month_day.is_empty() {
            let days: Vec<String> = self
                .by_month_day
                .iter()
                .map(|d| match *d {
                    -1 => "the last day".into(),
                    d if d < 0 => format!("the {} from last day", ordinal(-d)),
                    d => format!("day {d}"),
                })
                .collect();
            s += &format!(" on {}", days.join(", "));
        }
        if let Some(c) = self.count {
            s += &format!(", {c} times");
        }
        if let Some(u) = &self.until {
            s += &format!(", until {u}");
        }
        s
    }

    /// The starts of every occurrence from `start` (the first, which the
    /// rule always includes) that begin from `after` and before `before`,
    /// in order, minus those in `skip`. `count` counts skipped and earlier
    /// ones too, as RFC 5545 says. The work done is taken from `budget`: one
    /// for each repeat gone through, and for each day a monthly rule lists; it
    /// stops when none is left.
    pub fn starts(
        &self,
        start: NaiveDateTime,
        after: NaiveDateTime,
        before: NaiveDateTime,
        skip: &dyn Fn(NaiveDateTime) -> bool,
        budget: &mut usize,
    ) -> Vec<NaiveDateTime> {
        let max_steps = MAX_STEPS.min(*budget);
        let until = self.until.as_deref().and_then(until_time);
        let mut out = Vec::new();
        let mut made = 0u32;
        let mut steps = 0usize;
        let mut emit = |t: NaiveDateTime, out: &mut Vec<NaiveDateTime>| -> bool {
            // false: stop.
            if t >= before || until.is_some_and(|u| t > u) || self.count.is_some_and(|c| made >= c)
            {
                return false;
            }
            made += 1;
            // Before the range: counted for COUNT, not kept.
            if t >= after && !skip(t) {
                out.push(t);
            }
            out.len() < MAX_OCCURRENCES
        };
        let time = start.time();
        let mut days: Vec<(Option<i32>, Weekday)> =
            self.by_day.iter().filter_map(|d| parse_by_day(d)).collect();
        days.sort_by_key(|(n, w)| (*n, w.num_days_from_monday()));
        days.dedup();
        let step = i64::from(self.interval);
        // Without a count to keep, a long series needn't be gone through from its
        // start: how many whole steps of `len` days fit before the range.
        let ahead = |from: NaiveDate, len: i64| match self.count {
            None => ((after.date() - from).num_days() / len - 1).max(0) * len,
            Some(_) => 0,
        };
        match self.freq {
            Freq::Daily => {
                let mut d = start.date();
                d += Duration::days(ahead(d, step));
                loop {
                    steps += 1;
                    if steps > max_steps {
                        break;
                    }
                    if days.is_empty() || days.iter().any(|(_, w)| *w == d.weekday()) {
                        let t = d.and_time(time);
                        if !emit(t, &mut out) {
                            break;
                        }
                    } else if d.and_time(time) >= before {
                        break;
                    }
                    d += Duration::days(step);
                }
            }
            Freq::Weekly => {
                let mut wanted: Vec<Weekday> = if days.is_empty() {
                    vec![start.weekday()]
                } else {
                    days.iter().map(|(_, w)| *w).collect()
                };
                wanted.sort_by_key(|w| w.num_days_from_monday());
                wanted.dedup();
                let mut monday = start.date()
                    - Duration::days(i64::from(start.weekday().num_days_from_monday()));
                monday += Duration::days(ahead(monday, 7 * step));
                'weeks: loop {
                    steps += 1;
                    if steps > max_steps || monday.and_time(time) >= before {
                        break;
                    }
                    for w in &wanted {
                        let t = (monday + Duration::days(i64::from(w.num_days_from_monday())))
                            .and_time(time);
                        if t < start {
                            continue;
                        }
                        if !emit(t, &mut out) {
                            break 'weeks;
                        }
                    }
                    monday += Duration::weeks(step);
                }
            }
            Freq::Monthly => {
                let (mut y, mut m) = (start.year(), start.month());
                let mut month_day = self.by_month_day.clone();
                month_day.sort();
                month_day.dedup();
                'months: loop {
                    steps += 1 + month_day.len() + days.len();
                    let first = match NaiveDate::from_ymd_opt(y, m, 1) {
                        Some(d) => d,
                        None => break,
                    };
                    if steps > max_steps || first.and_time(time) >= before {
                        break;
                    }
                    let mut these = month_days(first, start.date(), &month_day, &days);
                    these.sort();
                    these.dedup();
                    for d in these {
                        let t = d.and_time(time);
                        if t < start {
                            continue;
                        }
                        if !emit(t, &mut out) {
                            break 'months;
                        }
                    }
                    let months = m as i64 - 1 + step;
                    y += (months / 12) as i32;
                    m = (months % 12) as u32 + 1;
                }
            }
            Freq::Yearly => {
                let mut y = start.year();
                loop {
                    steps += 1;
                    if steps > max_steps || y > 9999 {
                        break;
                    }
                    // The 29th of February only comes in leap years.
                    if let Some(d) = NaiveDate::from_ymd_opt(y, start.month(), start.day()) {
                        let t = d.and_time(time);
                        if t >= before {
                            break;
                        }
                        if !emit(t, &mut out) {
                            break;
                        }
                    }
                    y += self.interval as i32;
                }
            }
        }
        *budget -= steps.min(*budget);
        out
    }
}

/// The days of the month starting `first` that a monthly rule picks. With days
/// of the month and weekdays both, those that are both: Friday the 13th.
fn month_days(
    first: NaiveDate,
    start: NaiveDate,
    by_month_day: &[i32],
    by_day: &[(Option<i32>, Weekday)],
) -> Vec<NaiveDate> {
    let len = days_in_month(first);
    let mut out = Vec::new();
    for &d in by_month_day {
        let day = if d > 0 { d } else { len as i32 + 1 + d };
        if day >= 1 && day as u32 <= len {
            out.push(first.with_day(day as u32).expect("in the month"));
        }
    }
    let dates = out.len();
    for &(n, w) in by_day {
        // The first such weekday, and how many the month has.
        let day = 1 + w.days_since(first.weekday());
        let many = ((len - day) / 7 + 1) as i32;
        let mut pick = |i: i32| {
            if (0..many).contains(&i) {
                out.push(first.with_day(day + 7 * i as u32).expect("in the month"));
            }
        };
        match n {
            None => (0..many).for_each(pick),
            Some(n) if n > 0 => pick(n - 1),
            Some(n) => pick(many + n),
        }
    }
    if !by_month_day.is_empty() && !by_day.is_empty() {
        let weekdays = out.split_off(dates);
        out.retain(|d| weekdays.contains(d));
    }
    if by_month_day.is_empty() && by_day.is_empty() {
        // The start's day; months without it are skipped.
        if start.day() <= len {
            out.push(first.with_day(start.day()).expect("in the month"));
        }
    }
    out
}

fn days_in_month(first: NaiveDate) -> u32 {
    let next = if first.month() == 12 {
        NaiveDate::from_ymd_opt(first.year() + 1, 1, 1)
    } else {
        NaiveDate::from_ymd_opt(first.year(), first.month() + 1, 1)
    };
    next.map_or(31, |n| (n - first).num_days() as u32)
}

/// Midnight, for all-day events, which repeat by day.
pub fn midnight(d: NaiveDate) -> NaiveDateTime {
    d.and_time(NaiveTime::MIN)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn at(s: &str) -> NaiveDateTime {
        super::super::parse_local(s).unwrap()
    }

    fn rule(json: serde_json::Value) -> Rule {
        let r: Rule = serde_json::from_value(json).unwrap();
        r.check().unwrap();
        r
    }

    fn starts(r: &Rule, from: &str, before: &str) -> Vec<String> {
        r.starts(at(from), at(from), at(before), &|_| false, &mut {
            MAX_STEPS
        })
        .into_iter()
        .map(|t| t.format("%Y-%m-%dT%H:%M").to_string())
        .collect()
    }

    #[test]
    fn days_of_the_month_are_said_in_words() {
        let said = |days: serde_json::Value| {
            rule(serde_json::json!({"freq": "monthly", "by_month_day": days})).describe()
        };
        assert_eq!(said(serde_json::json!([15])), "every month on day 15");
        assert_eq!(
            said(serde_json::json!([1, -1])),
            "every month on day 1, the last day"
        );
        assert_eq!(
            said(serde_json::json!([-2])),
            "every month on the 2nd from last day"
        );
    }

    #[test]
    fn weekly_on_chosen_days_from_the_start() {
        let r = rule(serde_json::json!({"freq": "weekly", "by_day": ["MO", "WE"]}));
        // Starts on a Wednesday, so the Monday before isn't one.
        assert_eq!(
            starts(&r, "2026-12-16T09:00", "2026-12-29T00:00"),
            [
                "2026-12-16T09:00",
                "2026-12-21T09:00",
                "2026-12-23T09:00",
                "2026-12-28T09:00"
            ]
        );
    }

    #[test]
    fn every_other_week_with_a_count() {
        let r = rule(serde_json::json!({"freq": "weekly", "interval": 2, "count": 3}));
        assert_eq!(
            starts(&r, "2026-12-15T18:00", "2027-12-31T00:00"),
            ["2026-12-15T18:00", "2026-12-29T18:00", "2027-01-12T18:00"]
        );
    }

    #[test]
    fn monthly_skips_months_without_the_day_and_knows_last_weekdays() {
        let r = rule(serde_json::json!({"freq": "monthly"}));
        assert_eq!(
            starts(&r, "2027-01-31T10:00", "2027-06-01T00:00"),
            ["2027-01-31T10:00", "2027-03-31T10:00", "2027-05-31T10:00"]
        );
        let r = rule(serde_json::json!({"freq": "monthly", "by_day": ["-1FR"], "count": 2}));
        assert_eq!(
            starts(&r, "2026-12-01T12:00", "2028-01-01T00:00"),
            ["2026-12-25T12:00", "2027-01-29T12:00"]
        );
        let r = rule(serde_json::json!({"freq": "monthly", "by_month_day": [-1], "count": 2}));
        assert_eq!(
            starts(&r, "2027-02-01T08:00", "2028-01-01T00:00"),
            ["2027-02-28T08:00", "2027-03-31T08:00"]
        );
    }

    #[test]
    fn a_weekday_and_a_day_of_the_month_are_both_needed() {
        // Friday the 13th, not every Friday and every 13th.
        let r =
            rule(serde_json::json!({"freq": "monthly", "by_day": ["FR"], "by_month_day": [13]}));
        assert_eq!(
            starts(&r, "2026-02-13T10:00", "2027-12-31T00:00"),
            [
                "2026-02-13T10:00",
                "2026-03-13T10:00",
                "2026-11-13T10:00",
                "2027-08-13T10:00"
            ]
        );
        // The first Saturday from the 7th on.
        let days: Vec<i32> = (7..=13).collect();
        let r = rule(
            serde_json::json!({"freq": "monthly", "by_day": ["SA"], "by_month_day": days, "count": 2}),
        );
        assert_eq!(
            starts(&r, "2026-12-01T10:00", "2027-12-31T00:00"),
            ["2026-12-12T10:00", "2027-01-09T10:00"]
        );
    }

    #[test]
    fn yearly_until_a_day_and_leap_days() {
        let r = rule(serde_json::json!({"freq": "yearly", "until": "2032-03-01"}));
        assert_eq!(
            starts(&r, "2024-02-29T00:00", "2040-01-01T00:00"),
            ["2024-02-29T00:00", "2028-02-29T00:00", "2032-02-29T00:00"]
        );
    }

    #[test]
    fn daily_skips_and_stops_before_the_end_of_the_range() {
        let r =
            rule(serde_json::json!({"freq": "daily", "by_day": ["MO", "TU", "WE", "TH", "FR"]}));
        let skip = at("2026-12-17T07:30");
        let got = r.starts(
            at("2026-12-17T07:30"),
            at("2026-12-17T07:30"),
            at("2026-12-22T00:00"),
            &|t| t == skip,
            &mut { MAX_STEPS },
        );
        assert_eq!(got, [at("2026-12-18T07:30"), at("2026-12-21T07:30")]);
    }

    #[test]
    fn nonsense_is_refused() {
        for bad in [
            serde_json::json!({"freq": "weekly", "interval": 0}),
            serde_json::json!({"freq": "weekly", "by_day": ["2MO"]}),
            serde_json::json!({"freq": "daily", "by_month_day": [3]}),
            // Not a panic: the last two bytes aren't a character of their own.
            serde_json::json!({"freq": "weekly", "by_day": ["€"]}),
            serde_json::json!({"freq": "monthly", "by_day": ["1€"]}),
            serde_json::json!({"freq": "monthly", "by_day": ["😀"]}),
            // Not an overflow either.
            serde_json::json!({"freq": "monthly", "by_month_day": [i32::MIN]}),
            serde_json::json!({"freq": "monthly", "by_day": ["0000000001MO"]}),
            serde_json::json!({"freq": "weekly", "by_day": ["         MO"]}),
            serde_json::json!({"freq": "daily", "until": format!("{}2027-06-30", " ".repeat(100))}),
            serde_json::json!({"freq": "monthly", "until": "soon"}),
            serde_json::json!({"freq": "daily", "by_day": vec!["MO"; 1000]}),
            serde_json::json!({"freq": "monthly", "by_month_day": vec![1; 1000]}),
        ] {
            let r: Rule = serde_json::from_value(bad).unwrap();
            assert!(r.check().is_err());
        }
        assert!(serde_json::from_value::<Rule>(serde_json::json!({"freq": "hourly"})).is_err());
    }

    #[test]
    fn a_long_rule_stored_before_is_cut() {
        let mut by_day = vec!["MO".to_string(); 1000];
        by_day.push(format!("{}1TU", "0".repeat(1000)));
        let r: Rule = serde_json::from_value(serde_json::json!(
            {"freq": "monthly", "by_day": by_day, "by_month_day": vec![1; 1000]}))
        .unwrap();
        let r = r.stored();
        assert!(r.check().is_ok());
        assert_eq!((r.by_day.len(), r.by_month_day.len()), (MAX_DAYS, MAX_DAYS));
    }

    #[test]
    fn numbered_weekdays_of_every_month() {
        // Against a day-by-day count, over months of every length and first weekday.
        for i in 0..12 * 28 {
            let first = NaiveDate::from_ymd_opt(2000 + i / 12, i as u32 % 12 + 1, 1).unwrap();
            for w in ["MO", "TU", "WE", "TH", "FR", "SA", "SU"] {
                let (_, w) = parse_by_day(w).unwrap();
                let all: Vec<NaiveDate> = first
                    .iter_days()
                    .take_while(|d| d.month() == first.month())
                    .filter(|d| d.weekday() == w)
                    .collect();
                assert_eq!(month_days(first, first, &[], &[(None, w)]), all);
                for n in 1..=5usize {
                    let pick = |n: i32| month_days(first, first, &[], &[(Some(n), w)]);
                    let from_start: Vec<_> = all.iter().skip(n - 1).take(1).copied().collect();
                    let from_end: Vec<_> = all.iter().rev().skip(n - 1).take(1).copied().collect();
                    assert_eq!(pick(n as i32), from_start);
                    assert_eq!(pick(-(n as i32)), from_end);
                }
            }
        }
    }

    #[test]
    fn starting_near_the_range_changes_nothing() {
        // The same rule with a count too high to matter is gone through from its start.
        for freq in ["daily", "weekly"] {
            for interval in [1, 2, 3, 7, 10] {
                for by_day in [vec![], vec!["MO"], vec!["TU", "SA", "SU"]] {
                    let short = rule(serde_json::json!(
                        {"freq": freq, "interval": interval, "by_day": by_day}));
                    let long = Rule {
                        count: Some(1_000_000),
                        ..short.clone()
                    };
                    for after in ["2019-12-30", "2020-01-02", "2020-01-09", "2026-12-14"] {
                        let after = at(&format!("{after}T10:00"));
                        let get = |r: &Rule| {
                            let before = after + Duration::days(60);
                            let from = at("2020-01-02T09:30");
                            r.starts(from, after, before, &|_| false, &mut { MAX_STEPS })
                        };
                        assert_eq!(get(&short), get(&long), "{short:?} {after}");
                    }
                }
            }
        }
        // And costs next to nothing.
        let mut budget = 100;
        let r = rule(serde_json::json!({"freq": "daily"}));
        let (from, after) = (at("0001-01-01T08:00"), at("2026-12-14T00:00"));
        let got = r.starts(
            from,
            after,
            after + Duration::days(3),
            &|_| false,
            &mut budget,
        );
        assert_eq!((got.len(), budget > 90), (3, true));
    }

    #[test]
    fn a_series_from_long_ago_still_reaches_today() {
        // A weekday stand-up since 2006: far more than the cap before the range, none of it kept.
        let r =
            rule(serde_json::json!({"freq": "weekly", "by_day": ["MO", "TU", "WE", "TH", "FR"]}));
        let got: Vec<String> = r
            .starts(
                at("2006-01-02T09:30"),
                at("2026-12-14T00:00"),
                at("2026-12-17T00:00"),
                &|_| false,
                &mut { MAX_STEPS },
            )
            .into_iter()
            .map(|t| t.format("%Y-%m-%dT%H:%M").to_string())
            .collect();
        assert_eq!(
            got,
            ["2026-12-14T09:30", "2026-12-15T09:30", "2026-12-16T09:30"]
        );
        // A count still counts from the first one.
        let r = rule(serde_json::json!({"freq": "daily", "count": 10}));
        assert_eq!(
            r.starts(
                at("2026-12-01T08:00"),
                at("2026-12-09T00:00"),
                at("2027-01-01T00:00"),
                &|_| false,
                &mut { MAX_STEPS }
            )
            .len(),
            2
        );
    }
}
