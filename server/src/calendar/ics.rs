//! Reading iCalendar (RFC 5545) files: the events and tasks in an .ics file
//! or a calendar link, as calendar apps write them.
//!
//! Times are kept as written, in their own time zone (a `TZID`, mapped to
//! IANA when it's a Windows name), or the user's when floating; times in
//! UTC (`Z`) are put in the user's time zone. Repeats keep the part of
//! RRULE that `recur` understands; a rule it can't follow keeps only the
//! first occurrence.

use std::collections::HashMap;

use chrono::{Datelike, Duration, NaiveDate, NaiveDateTime, TimeZone, Weekday};

use super::recur::{Freq, Rule};
use super::{fmt_day, fmt_local};

/// The most an .ics file or link may hold.
pub const MAX_BYTES: usize = 10 * 1024 * 1024;
/// The most events taken from one.
pub const MAX_EVENTS: usize = 20_000;

/// An event or task as read, before it's given a calendar.
#[derive(Debug, Clone, PartialEq, Default)]
pub struct Item {
    pub uid: String,
    pub title: String,
    pub all_day: bool,
    pub start: String,
    pub end: String,
    pub zone: Option<String>,
    pub task: bool,
    pub done: bool,
    pub place: Option<String>,
    pub notes: Option<String>,
    pub reminders: Vec<i64>,
    pub rule: Option<Rule>,
    pub exdates: Vec<String>,
    /// For an occurrence moved or changed: the start it had.
    pub recurrence_id: Option<String>,
    /// An occurrence cancelled: it's skipped, not shown.
    pub cancelled: bool,
}

/// What a file holds.
#[derive(Debug, Default, PartialEq)]
pub struct Parsed {
    /// The calendar's own name (`X-WR-CALNAME`), if it gives one.
    pub name: Option<String>,
    pub items: Vec<Item>,
    /// Events left out, and why, for the first few.
    pub skipped: usize,
}

#[derive(Debug, thiserror::Error, PartialEq)]
pub enum IcsError {
    #[error("this isn't an iCalendar file")]
    NotIcs,
    #[error("the file is over 10 MB")]
    TooBig,
    #[error("the file holds over {MAX_EVENTS} events")]
    TooMany,
}

/// One content line: `NAME;PARAM=V:VALUE`.
struct Line<'a> {
    name: String,
    params: Vec<(String, String)>,
    value: &'a str,
}

impl Line<'_> {
    fn param(&self, key: &str) -> Option<&str> {
        self.params
            .iter()
            .find(|(k, _)| k == key)
            .map(|(_, v)| v.as_str())
    }
}

/// A file's bytes as text. Lines are folded by bytes, so a fold can be inside a letter:
/// those are joined here, before what's left of the letter is lost.
pub fn decode(bytes: &[u8]) -> String {
    let mut whole = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        let fold = match &bytes[i..] {
            [b'\r', b'\n', b' ' | b'\t', ..] => 3,
            [b'\n', b' ' | b'\t', ..] => 2,
            _ => 0,
        };
        // The next byte goes on with a letter.
        if fold > 0 && bytes.get(i + fold).is_some_and(|b| b & 0xC0 == 0x80) {
            i += fold;
            continue;
        }
        whole.push(bytes[i]);
        i += 1;
    }
    String::from_utf8_lossy(&whole).into_owned()
}

/// Lines joined back where they were folded.
fn unfold(text: &str) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    for raw in text.split('\n') {
        let raw = raw.strip_suffix('\r').unwrap_or(raw);
        if let Some(rest) = raw.strip_prefix([' ', '\t'])
            && let Some(last) = out.last_mut()
        {
            last.push_str(rest);
            continue;
        }
        if !raw.is_empty() {
            out.push(raw.to_string());
        }
    }
    out
}

fn split_line(s: &str) -> Option<Line<'_>> {
    // The value starts at the first colon outside quotes.
    let mut quoted = false;
    let mut colon = None;
    for (i, ch) in s.char_indices() {
        match ch {
            '"' => quoted = !quoted,
            ':' if !quoted => {
                colon = Some(i);
                break;
            }
            _ => {}
        }
    }
    let colon = colon?;
    let (head, value) = (&s[..colon], &s[colon + 1..]);
    let mut parts = head.split(';');
    let name = parts.next()?.trim().to_ascii_uppercase();
    let params = parts
        .filter_map(|p| {
            let (k, v) = p.split_once('=')?;
            Some((
                k.trim().to_ascii_uppercase(),
                v.trim().trim_matches('"').to_string(),
            ))
        })
        .collect();
    Some(Line {
        name,
        params,
        value,
    })
}

/// TEXT values: `\n` is a new line, `\,` `\;` `\\` themselves.
fn unescape(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut chars = s.chars();
    while let Some(c) = chars.next() {
        if c == '\\' {
            match chars.next() {
                Some('n' | 'N') => out.push('\n'),
                Some(o) => out.push(o),
                None => {}
            }
        } else {
            out.push(c);
        }
    }
    out.trim().to_string()
}

/// Windows names some calendars (Outlook, Exchange) use, for the zones most people are in.
const WINDOWS_ZONES: &[(&str, &str)] = &[
    ("GMT Standard Time", "Europe/London"),
    ("Greenwich Standard Time", "Atlantic/Reykjavik"),
    ("W. Europe Standard Time", "Europe/Berlin"),
    ("Romance Standard Time", "Europe/Paris"),
    ("Central Europe Standard Time", "Europe/Budapest"),
    ("Central European Standard Time", "Europe/Warsaw"),
    ("E. Europe Standard Time", "Europe/Chisinau"),
    ("FLE Standard Time", "Europe/Kiev"),
    ("GTB Standard Time", "Europe/Bucharest"),
    ("Russian Standard Time", "Europe/Moscow"),
    ("Turkey Standard Time", "Europe/Istanbul"),
    ("Israel Standard Time", "Asia/Jerusalem"),
    ("Arabian Standard Time", "Asia/Dubai"),
    ("India Standard Time", "Asia/Kolkata"),
    ("China Standard Time", "Asia/Shanghai"),
    ("Singapore Standard Time", "Asia/Singapore"),
    ("Tokyo Standard Time", "Asia/Tokyo"),
    ("Korea Standard Time", "Asia/Seoul"),
    ("AUS Eastern Standard Time", "Australia/Sydney"),
    ("New Zealand Standard Time", "Pacific/Auckland"),
    ("Eastern Standard Time", "America/New_York"),
    ("Central Standard Time", "America/Chicago"),
    ("Mountain Standard Time", "America/Denver"),
    ("US Mountain Standard Time", "America/Phoenix"),
    ("Pacific Standard Time", "America/Los_Angeles"),
    ("Alaskan Standard Time", "America/Anchorage"),
    ("Hawaiian Standard Time", "Pacific/Honolulu"),
    ("Atlantic Standard Time", "America/Halifax"),
    ("E. South America Standard Time", "America/Sao_Paulo"),
    ("SA Eastern Standard Time", "America/Cayenne"),
    ("Argentina Standard Time", "America/Buenos_Aires"),
    ("Mexico Standard Time", "America/Mexico_City"),
    ("Central Standard Time (Mexico)", "America/Mexico_City"),
    ("South Africa Standard Time", "Africa/Johannesburg"),
    ("Egypt Standard Time", "Africa/Cairo"),
    ("UTC", "UTC"),
    ("Coordinated Universal Time", "UTC"),
];

/// A TZID as an IANA name, if it can be read as one.
pub fn zone_of(tzid: &str) -> Option<chrono_tz::Tz> {
    let t = tzid.trim().trim_start_matches('/');
    if let Ok(z) = t.parse() {
        return Some(z);
    }
    if let Some((_, iana)) = WINDOWS_ZONES
        .iter()
        .find(|(w, _)| w.eq_ignore_ascii_case(t))
    {
        return iana.parse().ok();
    }
    // Some writers prefix a path: "/mozilla.org/20050126_1/Europe/Lisbon".
    // An IANA name has at most three parts, whatever comes before it.
    let mut parts: Vec<&str> = t.rsplitn(4, '/').take(3).collect();
    parts.reverse();
    (0..parts.len().saturating_sub(1)).find_map(|i| parts[i..].join("/").parse().ok())
}

/// A DATE or DATE-TIME value.
#[derive(Debug, Clone, Copy, PartialEq)]
enum When {
    Day(NaiveDate),
    /// A local time and the zone it's in; none: floating.
    Local(NaiveDateTime, Option<chrono_tz::Tz>),
}

/// Its year has four digits: chrono also reads `+262142`, the last it can
/// hold, and moving that to another zone panics.
fn parse_when(value: &str, zone: Option<chrono_tz::Tz>, date_only: bool) -> Option<When> {
    any_year(value, zone, date_only).filter(|w| {
        super::plain_year(match w {
            When::Day(d) => *d,
            When::Local(t, _) => t.date(),
        })
    })
}

fn any_year(value: &str, zone: Option<chrono_tz::Tz>, date_only: bool) -> Option<When> {
    let v = value.trim();
    if date_only || v.len() == 8 {
        return NaiveDate::parse_from_str(v.get(..8)?, "%Y%m%d")
            .ok()
            .map(When::Day);
    }
    // UTC stays UTC here: a repeat in UTC repeats in UTC, an hour off the user's clock half the year.
    if let Some(utc) = v.strip_suffix('Z').or_else(|| v.strip_suffix('z')) {
        let t = NaiveDateTime::parse_from_str(utc, "%Y%m%dT%H%M%S").ok()?;
        return Some(When::Local(t, Some(chrono_tz::UTC)));
    }
    let t = NaiveDateTime::parse_from_str(v, "%Y%m%dT%H%M%S")
        .or_else(|_| NaiveDateTime::parse_from_str(v, "%Y%m%dT%H%M"))
        .ok()?;
    Some(When::Local(t, zone))
}

/// A DURATION: `PT1H30M`, `P1D`, `-PT15M`, `P1W`. Negative is before.
fn parse_duration(s: &str) -> Option<Duration> {
    let s = s.trim();
    let (neg, s) = match s.strip_prefix('-') {
        Some(r) => (true, r),
        None => (false, s.strip_prefix('+').unwrap_or(s)),
    };
    let s = s.strip_prefix('P')?;
    let mut total = Duration::zero();
    let mut num = String::new();
    let mut in_time = false;
    for ch in s.chars() {
        match ch {
            'T' => in_time = true,
            '0'..='9' => num.push(ch),
            _ => {
                let n: i64 = num.parse().ok()?;
                num.clear();
                // Checked: the plain ones panic on a length out of range.
                let part = match (ch, in_time) {
                    ('W', false) => Duration::try_weeks(n),
                    ('D', false) => Duration::try_days(n),
                    ('H', true) => Duration::try_hours(n),
                    ('M', true) => Duration::try_minutes(n),
                    ('S', true) => Duration::try_seconds(n),
                    _ => return None,
                };
                total = total.checked_add(&part?)?;
            }
        }
    }
    if !num.is_empty() {
        return None;
    }
    Some(if neg { -total } else { total })
}

/// RRULE, if `recur` can follow it, of an event on `start` (its first day). `zone`: for an UNTIL in UTC.
fn parse_rule(value: &str, start: NaiveDate, zone: Option<chrono_tz::Tz>) -> Option<Rule> {
    let mut freq = None;
    let mut months: Vec<u32> = Vec::new();
    let mut week_start = Weekday::Mon;
    let mut rule = Rule {
        freq: Freq::Daily,
        interval: 1,
        by_day: vec![],
        by_month_day: vec![],
        count: None,
        until: None,
    };
    // Some calendars end the rule with a semicolon too.
    for part in value.split(';').filter(|p| !p.trim().is_empty()) {
        let (k, v) = part.split_once('=')?;
        match k.trim().to_ascii_uppercase().as_str() {
            "FREQ" => {
                freq = Some(match v.to_ascii_uppercase().as_str() {
                    "DAILY" => Freq::Daily,
                    "WEEKLY" => Freq::Weekly,
                    "MONTHLY" => Freq::Monthly,
                    "YEARLY" => Freq::Yearly,
                    _ => return None,
                })
            }
            "INTERVAL" => rule.interval = v.parse().ok()?,
            "COUNT" => rule.count = Some(v.parse().ok()?),
            "BYDAY" => {
                rule.by_day = v
                    .split(',')
                    .map(|d| d.trim().to_ascii_uppercase())
                    .collect()
            }
            "BYMONTHDAY" => {
                rule.by_month_day = v
                    .split(',')
                    .map(|d| d.trim().parse())
                    .collect::<Result<_, _>>()
                    .ok()?
            }
            "UNTIL" => {
                rule.until = Some(match parse_when(v, None, false)? {
                    When::Day(d) => fmt_day(d),
                    When::Local(t, from) => {
                        // UTC, or another zone: put in the event's own.
                        let t = match (from, zone) {
                            (Some(a), Some(b)) if a != b => a
                                .from_local_datetime(&t)
                                .earliest()?
                                .with_timezone(&b)
                                .naive_local(),
                            _ => t,
                        };
                        // "No end" as the last second of 9999 is the next year further east.
                        if super::plain_year(t.date()) {
                            fmt_local(t)
                        } else {
                            "9999-12-31".into()
                        }
                    }
                })
            }
            "WKST" => week_start = super::recur::weekday(v.trim().to_ascii_uppercase().as_str())?,
            "BYMONTH" => {
                months = v
                    .split(',')
                    .map(|m| m.trim().parse())
                    .collect::<Result<_, _>>()
                    .ok()?
            }
            // Other parts change which days a rule picks, so a rule with them isn't followed.
            _ => return None,
        }
    }
    let freq = freq?;
    rule.freq = freq;
    // A yearly rule on the start's own month, and day of it, is the same as one that
    // names neither. Any other, or by weekday (the last Sunday of March), isn't followed.
    if months.iter().any(|m| *m != start.month()) || (!months.is_empty() && freq != Freq::Yearly) {
        return None;
    }
    if freq == Freq::Yearly {
        let own_day = !months.is_empty() && rule.by_month_day == [start.day() as i32];
        if !rule.by_day.is_empty() || !(rule.by_month_day.is_empty() || own_day) {
            return None;
        }
        rule.by_month_day.clear();
    }
    // A weekly rule's numbered days ("1MO") mean every such weekday.
    if rule.freq != Freq::Monthly {
        for d in &mut rule.by_day {
            *d = d
                .trim_start_matches(|c: char| c.is_ascii_digit() || c == '-' || c == '+')
                .trim()
                .to_string();
        }
    }
    // Weeks start on Monday here. Every other week from another day is the same only if
    // the start and the rule's days all fall before that day of the week, or all from it.
    if freq == Freq::Weekly && rule.interval > 1 && week_start != Weekday::Mon {
        let from = |w: Weekday| w.num_days_from_monday() >= week_start.num_days_from_monday();
        let starts = from(start.weekday());
        let mut days = rule.by_day.iter().filter_map(|d| super::recur::weekday(d));
        if days.any(|w| from(w) != starts) {
            return None;
        }
    }
    rule.check().ok()?;
    Some(rule)
}

/// How a start looks stored, to match it against EXDATE and RECURRENCE-ID.
fn stored(w: When, all_day: bool, zone: Option<chrono_tz::Tz>) -> String {
    match w {
        When::Day(d) => fmt_day(d),
        When::Local(t, z) => {
            // In the event's own zone, as its start is.
            let t = match (z, zone) {
                (Some(from), Some(to)) if from != to => from
                    .from_local_datetime(&t)
                    .earliest()
                    .map_or(t, |d| d.with_timezone(&to).naive_local()),
                _ => t,
            };
            if all_day {
                fmt_day(t.date())
            } else {
                fmt_local(t)
            }
        }
    }
}

#[derive(Default)]
struct Draft {
    kind: &'static str,
    uid: Option<String>,
    title: Option<String>,
    start: Option<When>,
    end: Option<When>,
    due: Option<When>,
    duration: Option<Duration>,
    place: Option<String>,
    notes: Option<String>,
    rrule: Option<String>,
    exdates: Vec<When>,
    recurrence_id: Option<When>,
    status: Option<String>,
    reminders: Vec<i64>,
}

/// Reads an .ics file. `home`: the user's time zone, for times in UTC.
pub fn parse(text: &str, home: chrono_tz::Tz) -> Result<Parsed, IcsError> {
    if text.len() > MAX_BYTES {
        return Err(IcsError::TooBig);
    }
    let text = text.strip_prefix('\u{feff}').unwrap_or(text);
    if !text
        .trim_start()
        .to_ascii_uppercase()
        .starts_with("BEGIN:VCALENDAR")
    {
        return Err(IcsError::NotIcs);
    }
    let mut out = Parsed::default();
    let mut stack: Vec<String> = Vec::new();
    let mut draft: Option<Draft> = None;
    // The occurrence each of `out.items` replaces, as written.
    let mut replaces: Vec<Option<When>> = Vec::new();
    for raw in unfold(text) {
        let Some(line) = split_line(&raw) else {
            continue;
        };
        match line.name.as_str() {
            "BEGIN" => {
                let what = line.value.trim().to_ascii_uppercase();
                if stack.last().map(String::as_str) == Some("VCALENDAR")
                    && (what == "VEVENT" || what == "VTODO")
                {
                    draft = Some(Draft {
                        kind: if what == "VEVENT" { "event" } else { "task" },
                        ..Default::default()
                    });
                }
                stack.push(what);
                continue;
            }
            "END" => {
                let what = line.value.trim().to_ascii_uppercase();
                if stack.last() == Some(&what) {
                    stack.pop();
                }
                if (what == "VEVENT" || what == "VTODO")
                    && stack.last().map(String::as_str) == Some("VCALENDAR")
                    && let Some(d) = draft.take()
                {
                    let slot = d.recurrence_id;
                    match finish(d, home) {
                        Some(item) => {
                            replaces.push(slot);
                            out.items.push(item);
                            if out.items.len() > MAX_EVENTS {
                                return Err(IcsError::TooMany);
                            }
                        }
                        None => out.skipped += 1,
                    }
                }
                continue;
            }
            _ => {}
        }
        let depth = stack.last().map(String::as_str);
        if depth == Some("VCALENDAR") && line.name == "X-WR-CALNAME" {
            out.name = Some(unescape(line.value)).filter(|n| !n.is_empty());
            continue;
        }
        let Some(d) = draft.as_mut() else { continue };
        if depth == Some("VALARM") {
            if line.name == "TRIGGER"
                && line
                    .param("RELATED")
                    .is_none_or(|r| r.eq_ignore_ascii_case("START"))
                && let Some(before) = parse_duration(line.value).filter(|t| *t <= Duration::zero())
            {
                d.reminders.push(-before.num_minutes());
            }
            continue;
        }
        if depth != Some("VEVENT") && depth != Some("VTODO") {
            continue;
        }
        let date_only = line
            .param("VALUE")
            .is_some_and(|v| v.eq_ignore_ascii_case("DATE"));
        // Once a line, however many values it has.
        let zone = line.param("TZID").and_then(zone_of);
        match line.name.as_str() {
            "UID" => d.uid = Some(line.value.trim().to_string()),
            "SUMMARY" => d.title = Some(unescape(line.value)),
            "LOCATION" => d.place = Some(unescape(line.value)).filter(|s| !s.is_empty()),
            "DESCRIPTION" => d.notes = Some(unescape(line.value)).filter(|s| !s.is_empty()),
            "DTSTART" => d.start = parse_when(line.value, zone, date_only),
            "DTEND" => d.end = parse_when(line.value, zone, date_only),
            "DUE" => d.due = parse_when(line.value, zone, date_only),
            "DURATION" => d.duration = parse_duration(line.value),
            "RRULE" => d.rrule = Some(line.value.trim().to_string()),
            "EXDATE" => {
                d.exdates.extend(
                    line.value
                        .split(',')
                        .filter_map(|v| parse_when(v, zone, date_only)),
                );
            }
            "RECURRENCE-ID" => d.recurrence_id = parse_when(line.value.trim(), zone, date_only),
            "STATUS" => d.status = Some(line.value.trim().to_ascii_uppercase()),
            _ => {}
        }
    }
    if stack.first().map(String::as_str) != Some("VCALENDAR")
        && out.items.is_empty()
        && out.skipped == 0
    {
        return Err(IcsError::NotIcs);
    }
    // An occurrence can be moved to another zone, or to a whole day: which one it
    // replaces is matched as its series writes its starts, not as it does its own.
    let series: HashMap<String, (bool, Option<chrono_tz::Tz>)> = out
        .items
        .iter()
        .rev()
        .filter(|i| i.recurrence_id.is_none() && !i.cancelled)
        .map(|i| {
            let zone = i.zone.as_deref().and_then(|z| z.parse().ok());
            (i.uid.clone(), (i.all_day, zone))
        })
        .collect();
    for (item, slot) in out.items.iter_mut().zip(replaces) {
        if let (Some(w), Some((all_day, zone))) = (slot, series.get(&item.uid)) {
            item.recurrence_id = Some(stored(w, *all_day, *zone));
        }
    }
    Ok(out)
}

fn finish(d: Draft, home: chrono_tz::Tz) -> Option<Item> {
    let task = d.kind == "task";
    // A task is due at DUE, or failing that its start.
    let start = if task { d.due.or(d.start)? } else { d.start? };
    let (all_day, zone) = match start {
        When::Day(_) => (true, None),
        When::Local(_, z) => (false, z),
    };
    let (start_s, end_s) = match start {
        When::Day(s) => {
            // DTEND is the day after the last.
            let last = match (task, d.end, d.duration) {
                (false, Some(When::Day(e)), _) if e > s => e - Duration::days(1),
                (false, None, Some(len)) if len.num_days() > 1 => s
                    .checked_add_signed(Duration::days(len.num_days() - 1))
                    .unwrap_or(s),
                _ => s,
            };
            (fmt_day(s), fmt_day(last))
        }
        When::Local(s, z) => {
            let end = match (task, d.end, d.duration) {
                (true, _, _) => s,
                (false, Some(When::Local(e, ez)), _) => match (ez, z) {
                    (Some(a), Some(b)) if a != b => a
                        .from_local_datetime(&e)
                        .earliest()
                        .map_or(e, |t| t.with_timezone(&b).naive_local()),
                    _ => e,
                },
                (false, Some(When::Day(e)), _) => e.and_time(s.time()),
                (false, None, Some(len)) => s.checked_add_signed(len).unwrap_or(s),
                (false, None, None) => s,
            };
            (fmt_local(s), fmt_local(end.max(s)))
        }
    };
    let first = match start {
        When::Day(s) => s,
        When::Local(s, _) => s.date(),
    };
    let rule = d.rrule.as_deref().and_then(|r| parse_rule(r, first, zone));
    let recurrence_id = d.recurrence_id.map(|w| stored(w, all_day, zone));
    // A single event in UTC reads better on the user's clock; a repeat keeps UTC (see parse_when).
    let (start_s, end_s, zone) = match zone {
        Some(chrono_tz::UTC) if rule.is_none() && !all_day => {
            let home_of = |s: &str| {
                super::parse_local(s).map_or(s.to_string(), |t| {
                    fmt_local(
                        chrono::Utc
                            .from_utc_datetime(&t)
                            .with_timezone(&home)
                            .naive_local(),
                    )
                })
            };
            (home_of(&start_s), home_of(&end_s), Some(home))
        }
        _ => (start_s, end_s, zone),
    };
    let exdates = d
        .exdates
        .iter()
        .map(|w| stored(*w, all_day, zone))
        .collect();
    let mut reminders = d.reminders;
    reminders.retain(|m| (0..=40 * 24 * 60).contains(m));
    reminders.sort_unstable();
    reminders.dedup();
    reminders.truncate(super::MAX_REMINDERS);
    let title: String = d
        .title
        .filter(|t| !t.is_empty())
        .unwrap_or_else(|| "Busy".into())
        .chars()
        .take(super::MAX_TITLE_CHARS)
        .collect();
    Some(Item {
        uid: d
            .uid
            .filter(|u| !u.is_empty())
            .unwrap_or_else(|| format!("{start_s}-{title}")),
        title,
        all_day,
        start: start_s,
        end: end_s,
        zone: zone.map(|z| z.name().to_string()),
        task,
        done: task && d.status.as_deref() == Some("COMPLETED"),
        place: d
            .place
            .map(|p| p.chars().take(super::MAX_PLACE_CHARS).collect()),
        notes: d
            .notes
            .map(|n| n.chars().take(super::MAX_NOTES_CHARS).collect()),
        reminders,
        rule,
        exdates,
        recurrence_id,
        cancelled: d.status.as_deref() == Some("CANCELLED"),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    const LISBON: chrono_tz::Tz = chrono_tz::Europe::Lisbon;

    fn ics(body: &str) -> String {
        format!("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nX-WR-CALNAME:Proton\r\n{body}END:VCALENDAR\r\n")
    }

    #[test]
    fn reads_events_with_zones_folds_and_escapes() {
        let text = ics(concat!(
            "BEGIN:VEVENT\r\nUID:a1\r\nSUMMARY:Lunch\\, with Marta\r\nDTSTART;TZID=Europe/Lisbon:20261215T130000\r\n",
            "DTEND;TZID=Europe/Lisbon:20261215T140000\r\nLOCATION:Time Out\r\n  Market\r\n",
            "DESCRIPTION:Table booked.\\nShe owes me a book.\r\n",
            "BEGIN:VALARM\r\nTRIGGER:-PT30M\r\nACTION:DISPLAY\r\nEND:VALARM\r\nEND:VEVENT\r\n",
            "BEGIN:VEVENT\r\nUID:a2\r\nSUMMARY:Call\r\nDTSTART:20261216T080000Z\r\nDURATION:PT45M\r\nEND:VEVENT\r\n",
            "BEGIN:VEVENT\r\nUID:a3\r\nSUMMARY:Porto\r\nDTSTART;VALUE=DATE:20261218\r\nDTEND;VALUE=DATE:20261221\r\nEND:VEVENT\r\n",
            "BEGIN:VEVENT\r\nUID:a4\r\nSUMMARY:Review\r\nDTSTART;TZID=Tokyo Standard Time:20261217T170000\r\nDTEND;TZID=Tokyo Standard Time:20261217T180000\r\nEND:VEVENT\r\n",
        ));
        let p = parse(&text, LISBON).unwrap();
        assert_eq!(p.name.as_deref(), Some("Proton"));
        let [lunch, call, porto, review] = &p.items[..] else {
            panic!("{:?}", p.items)
        };
        assert_eq!(lunch.title, "Lunch, with Marta");
        assert_eq!(lunch.place.as_deref(), Some("Time Out Market"));
        assert_eq!(
            lunch.notes.as_deref(),
            Some("Table booked.\nShe owes me a book.")
        );
        assert_eq!(
            (
                lunch.start.as_str(),
                lunch.end.as_str(),
                lunch.zone.as_deref()
            ),
            (
                "2026-12-15T13:00",
                "2026-12-15T14:00",
                Some("Europe/Lisbon")
            )
        );
        assert_eq!(lunch.reminders, [30]);
        assert_eq!(
            (call.start.as_str(), call.end.as_str()),
            ("2026-12-16T08:00", "2026-12-16T08:45")
        );
        assert!(porto.all_day);
        assert_eq!(
            (porto.start.as_str(), porto.end.as_str()),
            ("2026-12-18", "2026-12-20")
        );
        assert_eq!(review.zone.as_deref(), Some("Asia/Tokyo"));
    }

    #[test]
    fn repeats_skips_and_moved_occurrences() {
        let text = ics(concat!(
            "BEGIN:VEVENT\r\nUID:gym\r\nSUMMARY:Gym\r\nDTSTART;TZID=Europe/Lisbon:20261201T073000\r\nDTEND;TZID=Europe/Lisbon:20261201T083000\r\n",
            "RRULE:FREQ=WEEKLY;BYDAY=TU,TH;UNTIL=20270131T235959Z\r\nEXDATE;TZID=Europe/Lisbon:20261217T073000,20261224T073000\r\nEND:VEVENT\r\n",
            "BEGIN:VEVENT\r\nUID:gym\r\nRECURRENCE-ID;TZID=Europe/Lisbon:20261222T073000\r\nSUMMARY:Gym\r\nDTSTART;TZID=Europe/Lisbon:20261222T190000\r\nDTEND;TZID=Europe/Lisbon:20261222T200000\r\nEND:VEVENT\r\n",
            "BEGIN:VEVENT\r\nUID:odd\r\nSUMMARY:Odd\r\nDTSTART:20261201T100000\r\nRRULE:FREQ=MONTHLY;BYSETPOS=-1;BYDAY=MO,TU\r\nEND:VEVENT\r\n",
        ));
        let p = parse(&text, LISBON).unwrap();
        let gym = &p.items[0];
        let rule = gym.rule.as_ref().unwrap();
        assert_eq!(
            (rule.freq, rule.by_day.clone(), rule.until.as_deref()),
            (
                Freq::Weekly,
                vec!["TU".to_string(), "TH".into()],
                Some("2027-01-31T23:59")
            )
        );
        assert_eq!(gym.exdates, ["2026-12-17T07:30", "2026-12-24T07:30"]);
        assert_eq!(
            p.items[1].recurrence_id.as_deref(),
            Some("2026-12-22T07:30")
        );
        // A rule it can't follow keeps the first occurrence.
        assert!(p.items[2].rule.is_none());
        assert!(p.items[2].zone.is_none());
    }

    #[test]
    fn a_repeat_in_utc_keeps_utc_and_a_single_event_moves_home() {
        let text = ics(concat!(
            "BEGIN:VEVENT\r\nUID:u1\r\nSUMMARY:Sync\r\nDTSTART:20270104T090000Z\r\nDTEND:20270104T093000Z\r\n",
            "RRULE:FREQ=WEEKLY;UNTIL=20270801T000000Z\r\nEXDATE:20270705T090000Z\r\nEND:VEVENT\r\n",
            "BEGIN:VEVENT\r\nUID:u2\r\nSUMMARY:Launch\r\nDTSTART:20270701T170000Z\r\nDTEND:20270701T180000Z\r\nEND:VEVENT\r\n",
        ));
        let p = parse(&text, LISBON).unwrap();
        let [sync, launch] = &p.items[..] else {
            panic!("{:?}", p.items)
        };
        assert_eq!(
            (sync.start.as_str(), sync.zone.as_deref()),
            ("2027-01-04T09:00", Some("UTC"))
        );
        assert_eq!(sync.exdates, ["2027-07-05T09:00"]);
        assert_eq!(
            sync.rule.as_ref().unwrap().until.as_deref(),
            Some("2027-08-01T00:00")
        );
        // 17:00 UTC in July is 18:00 in Lisbon.
        assert_eq!(
            (
                launch.start.as_str(),
                launch.end.as_str(),
                launch.zone.as_deref()
            ),
            (
                "2027-07-01T18:00",
                "2027-07-01T19:00",
                Some("Europe/Lisbon")
            )
        );
    }

    #[test]
    fn tasks_and_cancelled_events() {
        let text = ics(concat!(
            "BEGIN:VTODO\r\nUID:t1\r\nSUMMARY:Pay rent\r\nDUE;VALUE=DATE:20261201\r\nSTATUS:COMPLETED\r\nEND:VTODO\r\n",
            "BEGIN:VEVENT\r\nUID:c1\r\nSUMMARY:Off\r\nDTSTART:20261201T100000\r\nSTATUS:CANCELLED\r\nEND:VEVENT\r\n",
            "BEGIN:VEVENT\r\nUID:x\r\nSUMMARY:No start\r\nEND:VEVENT\r\n",
        ));
        let p = parse(&text, LISBON).unwrap();
        assert!(p.items[0].task && p.items[0].done && p.items[0].all_day);
        assert!(p.items[1].cancelled);
        assert_eq!(p.skipped, 1);
    }

    #[test]
    fn refuses_what_isnt_a_calendar() {
        assert_eq!(parse("<html>nope</html>", LISBON), Err(IcsError::NotIcs));
    }

    #[test]
    fn durations_and_zone_names() {
        assert_eq!(parse_duration("-PT15M"), Some(-Duration::minutes(15)));
        assert_eq!(parse_duration("P1DT2H"), Some(Duration::hours(26)));
        assert_eq!(parse_duration("P1W"), Some(Duration::weeks(1)));
        assert_eq!(parse_duration("PT"), Some(Duration::zero()));
        assert_eq!(
            zone_of("/mozilla.org/20050126_1/Europe/Lisbon"),
            Some(chrono_tz::Europe::Lisbon)
        );
        assert_eq!(
            zone_of("Pacific Standard Time"),
            Some(chrono_tz::America::Los_Angeles)
        );
        assert_eq!(zone_of("Nowhere"), None);
    }

    #[test]
    fn lengths_out_of_range_are_left_out_not_a_panic() {
        for length in [
            "P9223372036854775807W",
            "P99999999999999D",
            "PT9223372036854775807S",
            "P15250284452471W15250284452471W",
            // In range on its own, past the calendar's end from its start.
            "P100000000D",
        ] {
            for start in ["DTSTART:20261215T130000", "DTSTART;VALUE=DATE:20261215"] {
                let text = ics(&format!(
                    "BEGIN:VEVENT\r\nUID:a\r\n{start}\r\nDURATION:{length}\r\n\
                     BEGIN:VALARM\r\nTRIGGER:-{length}\r\nEND:VALARM\r\nEND:VEVENT\r\n"
                ));
                let p = parse(&text, LISBON).unwrap();
                assert_eq!(p.items[0].end, p.items[0].start, "{length}");
                assert!(p.items[0].reminders.is_empty(), "{length}");
            }
        }
    }

    #[test]
    fn a_rule_that_never_ends_keeps_repeating_in_every_zone() {
        for zone in ["Europe/Berlin", "Asia/Tokyo", "America/New_York"] {
            for until in ["99991231T235959Z", "99991231T235959", "99991231"] {
                let text = ics(&format!(
                    "BEGIN:VEVENT\r\nUID:a\r\nDTSTART;TZID={zone}:20260105T090000\r\n\
                     RRULE:FREQ=WEEKLY;UNTIL={until}\r\nEND:VEVENT\r\n"
                ));
                let p = parse(&text, LISBON).unwrap();
                let rule = p.items[0].rule.as_ref().expect("still repeats");
                assert!(rule.until.as_deref().unwrap().starts_with("9999-12-31"));
            }
        }
        // As stored before: still a rule that can be used.
        assert!(super::super::recur::until_time("+10000-01-01T00:59").is_some());
    }

    #[test]
    fn years_at_the_end_of_time_are_left_out_not_a_panic() {
        for (zone, far) in [
            ("Asia/Tokyo", "+262142 1231T235959Z"),
            ("America/Los_Angeles", "-262143 0101T000000Z"),
        ] {
            for line in [
                "DTEND:",
                "EXDATE:",
                "RECURRENCE-ID:",
                "RRULE:FREQ=DAILY;UNTIL=",
            ] {
                let text = ics(&format!(
                    "BEGIN:VEVENT\r\nUID:a\r\nDTSTART;TZID={zone}:20260105T090000\r\n\
                     {line}{far}\r\nEND:VEVENT\r\n"
                ));
                let p = parse(&text, LISBON).unwrap();
                assert_eq!(p.items.len(), 1, "{line}{far}");
                assert_eq!(p.items[0].start, "2026-01-05T09:00", "{line}{far}");
            }
            let text = ics(&format!(
                "BEGIN:VEVENT\r\nUID:a\r\nDTSTART:{far}\r\nEND:VEVENT\r\n"
            ));
            assert_eq!(parse(&text, LISBON).unwrap().skipped, 1);
        }
    }

    #[test]
    fn every_other_week_starting_on_sunday_isnt_taken_for_monday() {
        let rule = |start: &str, rrule: &str| {
            let text = ics(&format!(
                "BEGIN:VEVENT\r\nUID:a\r\nDTSTART:{start}T090000\r\nRRULE:FREQ=WEEKLY;{rrule}\r\nEND:VEVENT\r\n"
            ));
            parse(&text, LISBON).unwrap().items.remove(0).rule
        };
        // From Wednesday the 2nd: the next is Sunday the 13th, not the 6th.
        assert_eq!(rule("20261202", "INTERVAL=2;WKST=SU;BYDAY=SU,WE"), None);
        // The rule names Wednesday only, but its weeks are counted from a Sunday.
        assert_eq!(rule("20261206", "WKST=SU;INTERVAL=2;BYDAY=WE"), None);
        // The same dates whichever day the week starts on.
        for (start, same) in [
            ("20261202", "WKST=SU;BYDAY=SU,WE"),
            ("20261202", "INTERVAL=2;WKST=MO;BYDAY=SU,WE"),
            ("20261202", "INTERVAL=2;BYDAY=SU,WE"),
            ("20261202", "INTERVAL=2;WKST=SU;BYDAY=MO,WE,FR"),
            ("20261206", "INTERVAL=2;WKST=SU;BYDAY=SU"),
            ("20261206", "INTERVAL=2;WKST=SU"),
            ("20261205", "INTERVAL=2;WKST=SA;BYDAY=SA,SU"),
        ] {
            assert!(rule(start, same).is_some(), "{same}");
        }
    }

    #[test]
    fn a_line_folded_inside_a_letter_is_read_whole() {
        // Lines are folded by bytes, so some servers cut one through an accented letter.
        let mut file = ics("BEGIN:VEVENT\r\nUID:a\r\nDTSTART:20261215T090000\r\nSUMMARY:Reuni~o em Set~bal\r\nEND:VEVENT\r\n").into_bytes();
        for (letter, fold) in [("ã", &b"\r\n "[..]), ("ú", b"\n\t")] {
            let at = file.iter().position(|b| *b == b'~').unwrap();
            let l = letter.as_bytes();
            file.splice(at..=at, [&l[..1], fold, &l[1..]].concat());
        }
        let p = parse(&decode(&file), LISBON).unwrap();
        assert_eq!(p.items[0].title, "Reunião em Setúbal");
        // Any other fold is left to `unfold`, and bytes that aren't text are marked.
        assert_eq!(decode(b"a\r\n b\xff"), "a\r\n b\u{fffd}");
    }

    #[test]
    fn a_yearly_rule_that_names_its_own_day_repeats() {
        let rule = |rrule: &str| {
            let text = ics(&format!(
                "BEGIN:VEVENT\r\nUID:a\r\nDTSTART;VALUE=DATE:20261225\r\nRRULE:{rrule}\r\nEND:VEVENT\r\n"
            ));
            parse(&text, LISBON).unwrap().items.remove(0).rule
        };
        // As Outlook writes a birthday, in whichever order.
        for same in [
            "FREQ=YEARLY",
            "FREQ=YEARLY;BYMONTH=12",
            "FREQ=YEARLY;INTERVAL=1;BYMONTHDAY=25;BYMONTH=12",
            "BYMONTH=12;BYMONTHDAY=25;FREQ=YEARLY",
            // Ended with a semicolon, as some calendars do.
            "FREQ=YEARLY;",
        ] {
            let r = rule(same).unwrap_or_else(|| panic!("{same}: no rule"));
            assert_eq!((r.freq, r.by_month_day.len()), (Freq::Yearly, 0), "{same}");
        }
        // Other days than the start's: not a rule that can be followed.
        for other in [
            "FREQ=YEARLY;BYMONTH=6,12",
            "FREQ=YEARLY;BYMONTH=6",
            "FREQ=YEARLY;BYMONTHDAY=25",
            "FREQ=YEARLY;BYMONTH=12;BYMONTHDAY=24,25",
            "FREQ=YEARLY;BYMONTH=12;BYDAY=-1FR",
            "FREQ=DAILY;BYMONTH=12",
        ] {
            assert_eq!(rule(other), None, "{other}");
        }
    }

    #[test]
    fn a_weekday_that_isnt_one_is_no_rule_not_a_panic() {
        let text = ics("BEGIN:VEVENT\r\nUID:a\r\nDTSTART:20260105T090000\r\n\
             RRULE:FREQ=WEEKLY;BYDAY=€\r\nEND:VEVENT\r\n");
        assert_eq!(parse(&text, LISBON).unwrap().items[0].rule, None);
    }

    #[test]
    fn a_rule_is_never_kept_long() {
        let (zeros, spaces) = ("0".repeat(100_000), " ".repeat(100_000));
        for rule in [
            format!("FREQ=MONTHLY;BYDAY={zeros}1MO"),
            format!("FREQ=MONTHLY;BYDAY=1{spaces}MO"),
            format!("FREQ=WEEKLY;BYDAY=1{spaces}MO"),
            format!("FREQ=WEEKLY;BYDAY={spaces}MO{spaces}"),
            format!("FREQ=DAILY;UNTIL={spaces}20270101T000000Z{spaces}"),
        ] {
            let text = ics(&format!(
                "BEGIN:VEVENT\r\nUID:a\r\nDTSTART:20260105T090000\r\nRRULE:{rule}\r\nEND:VEVENT\r\n"
            ));
            let p = parse(&text, LISBON).unwrap();
            let kept = serde_json::to_string(&p.items[0].rule).unwrap();
            assert!(kept.len() < 200, "{} bytes", kept.len());
        }
    }

    #[test]
    fn a_long_zone_name_costs_no_more_than_its_line() {
        let zone = "a/".repeat(500_000);
        let text = ics(&format!(
            "BEGIN:VEVENT\r\nUID:a\r\nDTSTART:20261215T130000\r\nRRULE:FREQ=DAILY\r\n\
             EXDATE;TZID={zone}Europe/Lisbon:20261216T130000{}\r\nEND:VEVENT\r\n",
            ",20261217T130000".repeat(100_000)
        ));
        let started = std::time::Instant::now();
        let p = parse(&text, LISBON).unwrap();
        assert_eq!(p.items[0].exdates.len(), 100_001);
        assert_eq!(p.items[0].exdates[0], "2026-12-16T13:00");
        assert!(started.elapsed().as_secs() < 10, "{:?}", started.elapsed());
        assert_eq!(
            zone_of("/mozilla.org/20050126_1/America/Argentina/Salta"),
            Some(chrono_tz::America::Argentina::Salta)
        );
    }
}
