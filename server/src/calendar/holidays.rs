//! Countries' national public holidays, from a table (`tools/gen_holidays.py`
//! writes it): showing a country's asks nobody on the internet about it.
//!
//! One table is built into the server (`holidays.tsv`). Where the
//! `nuo-holidays` timer is installed (doc 05), a newer one is written at boot
//! and every week, by a user of its own, and read from its file instead; a
//! file that is missing, older or not a sound table leaves the built-in one.
//!
//! A country's holidays are a calendar link whose address is `holidays:PT`.
//! They're stored, shown, hidden and refreshed like any link's, only read
//! from the table instead of fetched. They all wear `TINT`, which nothing
//! else can.

use std::{
    borrow::Cow, collections::HashSet, io::Read, os::unix::fs::OpenOptionsExt, path::Path,
    path::PathBuf, sync::OnceLock,
};

use serde::Serialize;

const BUILT_IN: &str = include_str!("holidays.tsv");
/// Where the timer writes its table, from the config.
static FILE: OnceLock<PathBuf> = OnceLock::new();
const MAX_BYTES: u64 = 4 * 1024 * 1024;
/// A table with fewer countries than this is a broken one.
const MIN_COUNTRIES: usize = 200;
/// Nor does a country have this many holidays, over all the table's years.
const MAX_DAYS: usize = 3_000;

/// What a holiday calendar's address starts with, before the country's code.
pub const SCHEME: &str = "holidays:";
/// The colour kept for holidays.
pub const TINT: &str = "holiday";

#[derive(Debug, Clone, Serialize, PartialEq)]
pub struct Country {
    /// ISO 3166: `PT`.
    pub code: String,
    /// In English.
    pub name: String,
}

/// Read the table from `path` from now on, whenever there is a sound one.
pub fn use_file(path: PathBuf) {
    let _ = FILE.set(path);
}

/// The country a holiday calendar's address names, if the table has it.
pub fn country(url: &str) -> Option<Country> {
    // Any other link has no need of the table.
    url.get(..SCHEME.len())
        .filter(|s| s.eq_ignore_ascii_case(SCHEME))?;
    Table::current().country(url)
}

pub struct Table(Cow<'static, str>);

impl Table {
    /// The timer's table if it's sound and no older than the built-in one, which it is otherwise.
    pub fn current() -> Table {
        let built_in = Table(Cow::Borrowed(BUILT_IN));
        match FILE.get() {
            Some(path) => Table::newest(path, built_in),
            None => built_in,
        }
    }

    fn newest(path: &Path, built_in: Table) -> Table {
        match Table::read(path) {
            Ok(t) if t.release() >= built_in.release() => t,
            Err(why) => {
                tracing::warn!("the holiday table wasn't used: {why}");
                built_in
            }
            Ok(_) => built_in,
        }
    }

    /// The table in a file; one that isn't there is the oldest of all, an empty one.
    fn read(path: &Path) -> Result<Table, String> {
        // Not blocking, so a pipe put there can't hold the server up.
        let open = std::fs::OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_NONBLOCK)
            .open(path);
        let file = match open {
            Ok(f) => f,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
                return Ok(Table(Cow::Borrowed("")));
            }
            Err(e) => return Err(e.to_string()),
        };
        if !file.metadata().is_ok_and(|m| m.is_file()) {
            return Err("it isn't a file".into());
        }
        let mut text = String::new();
        file.take(MAX_BYTES + 1)
            .read_to_string(&mut text)
            .map_err(|e| e.to_string())?;
        if text.len() as u64 > MAX_BYTES {
            return Err("it is over 4 MB".into());
        }
        check(&text)?;
        Ok(Table(Cow::Owned(text)))
    }

    /// Which table this is, as a link's ETag: a hash of all of it.
    pub fn version(&self) -> String {
        use sha2::Digest;
        hex::encode(sha2::Sha256::digest(self.0.as_bytes()))
    }

    /// The `holidays` package's release it was made with: `# holidays 0.111, ...` is [0, 111].
    fn release(&self) -> Vec<u32> {
        self.0
            .lines()
            .next()
            .unwrap_or_default()
            .strip_prefix("# holidays ")
            .and_then(|v| v.split(',').next())
            .map(|v| v.split('.').map_while(|n| n.parse().ok()).collect())
            .unwrap_or_default()
    }

    /// Every country in the table, by name.
    pub fn countries(&self) -> Vec<Country> {
        self.0
            .lines()
            .filter_map(|l| l.strip_prefix('@')?.split_once('\t'))
            .map(|(code, name)| Country {
                code: code.into(),
                name: name.into(),
            })
            .collect()
    }

    /// The country a holiday calendar's address names, if the table has it.
    pub fn country(&self, url: &str) -> Option<Country> {
        let head = url.get(..SCHEME.len())?;
        let code = &url[SCHEME.len()..];
        if !head.eq_ignore_ascii_case(SCHEME) {
            return None;
        }
        self.countries()
            .into_iter()
            .find(|c| c.code.eq_ignore_ascii_case(code))
    }

    /// The country's holidays as an .ics file, an all-day event each.
    pub fn ics(&self, country: &Country) -> String {
        let code = &country.code;
        let mut out = format!(
            "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nX-WR-CALNAME:Holidays in {}\r\n",
            escape(&country.name)
        );
        let head = format!("@{code}\t");
        let rows = self
            .0
            .lines()
            .skip_while(|l| !l.starts_with(&head))
            .skip(1)
            .take_while(|l| !l.starts_with('@'));
        for (title, days) in rows.filter_map(|l| l.split_once('\t')) {
            for day in days.split(' ') {
                // The title tells two holidays on one day apart.
                out += &format!(
                    "BEGIN:VEVENT\r\nUID:{code}-20{day}-{0}\r\nSUMMARY:{0}\r\nDTSTART;VALUE=DATE:20{day}\r\nEND:VEVENT\r\n",
                    escape(title)
                );
            }
        }
        out + "END:VCALENDAR\r\n"
    }
}

/// Whether `text` is a whole table: every line one it should have, within
/// bounds, and no fewer countries than there are.
fn check(text: &str) -> Result<(), String> {
    let mut lines = text.lines().enumerate();
    if !lines
        .next()
        .is_some_and(|(_, l)| l.starts_with("# holidays "))
    {
        return Err("it doesn't start as a holiday table does".into());
    }
    let mut countries = HashSet::new();
    let mut held = 0;
    for (i, line) in lines {
        let sound = !line.chars().any(|c| c.is_control() && c != '\t')
            && line.split_once('\t').is_some_and(|(a, b)| {
                if let Some(code) = a.strip_prefix('@') {
                    held = 0;
                    code.len() == 2
                        && code.bytes().all(|c| c.is_ascii_uppercase())
                        && countries.insert(code)
                        && (1..=super::MAX_NAME_CHARS).contains(&b.chars().count())
                } else {
                    held += b.split(' ').count();
                    !countries.is_empty()
                        && held <= MAX_DAYS
                        && (1..=super::MAX_TITLE_CHARS).contains(&a.chars().count())
                        && b.split(' ').all(day)
                }
            });
        if !sound {
            return Err(format!("line {} isn't a country or a holiday", i + 1));
        }
    }
    if countries.len() < MIN_COUNTRIES {
        return Err(format!("it has only {} countries", countries.len()));
    }
    Ok(())
}

/// `261225`.
fn day(d: &str) -> bool {
    d.len() == 6 && chrono::NaiveDate::parse_from_str(&format!("20{d}"), "%Y%m%d").is_ok()
}

fn escape(s: &str) -> String {
    s.replace('\\', "\\\\")
        .replace(',', "\\,")
        .replace(';', "\\;")
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::calendar::{self, ics as parser, links, tests::db};

    #[test]
    fn every_country_reads_back_whole() {
        let table = Table(Cow::Borrowed(BUILT_IN));
        let all = table.countries();
        assert!(all.len() > 200);
        for c in &all {
            let p = parser::parse(&table.ics(c), chrono_tz::Europe::Lisbon).unwrap();
            assert_eq!(p.skipped, 0, "{}", c.name);
            assert!(!p.items.is_empty(), "{}", c.name);
            assert!(p.items.iter().all(|i| i.all_day && i.start == i.end));
            let uids: std::collections::HashSet<_> = p.items.iter().map(|i| &i.uid).collect();
            assert_eq!(uids.len(), p.items.len(), "{}", c.name);
        }
    }

    #[test]
    fn a_countrys_holidays_are_a_link_in_their_own_colour() {
        let c = db();
        let url = links::fetchable("holidays:pt").unwrap();
        assert_eq!(url, "holidays:PT");
        assert!(links::fetchable("holidays:XX").is_err());
        assert!(calendar::create_link(&c, "x", "pink", &url, 1).is_err());
        assert!(calendar::create_link(&c, "x", TINT, "https://a.b/c.ics", 1).is_err());
        let cal = calendar::create_link(&c, "Holidays in Portugal", TINT, &url, 1).unwrap();
        let p = parser::parse(
            &Table::current().ics(&country(&url).unwrap()),
            chrono_tz::Europe::Lisbon,
        )
        .unwrap();
        links::store(&c, cal.id, &p, true, 1).unwrap();
        let day = calendar::parse_day("2027-06-10").unwrap();
        let on = calendar::occurrences(&c, day, day, chrono_tz::Europe::Lisbon, &[]).unwrap();
        assert_eq!(on.len(), 1);
        // The comma in it came through.
        assert_eq!(
            on[0].title,
            "Day of Portugal, Camões, and the Portuguese Communities"
        );
        // Added again, it's the one there is.
        let there = |url| calendar::holiday_calendar(&c, url).unwrap().map(|k| k.id);
        assert_eq!(there("holidays:PT"), Some(cal.id));
        assert_eq!(there("holidays:ES"), None);
        // Sixteen years of Christmas don't push the user's own out of a search.
        let own = calendar::tests::own(&c, "Personal");
        let dinner = calendar::tests::input(own, "Christmas dinner", "2026-12-24T20:00");
        calendar::create_event(&c, dinner, 1).unwrap();
        let found = calendar::search(&c, "christmas", 5).unwrap();
        assert_eq!(
            (found.len(), found[0].title.as_str()),
            (5, "Christmas dinner")
        );
        // Its colour stays; the rest can change.
        let to = |tint: Option<&str>, hidden| calendar::CalendarPatch {
            name: None,
            tint: tint.map(str::to_string),
            hidden,
        };
        assert!(calendar::change_calendar(&c, cal.id, to(Some("sky"), None), 2).is_err());
        assert!(
            calendar::change_calendar(&c, cal.id, to(None, Some(true)), 2)
                .unwrap()
                .hidden
        );
    }

    #[test]
    fn a_file_is_used_only_when_sound() {
        check(BUILT_IN).unwrap();
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("holidays.tsv");
        assert!(Table::read(&path).unwrap().release().is_empty());
        let built_in = Table(Cow::Borrowed(BUILT_IN));
        let first = BUILT_IN.lines().next().unwrap();
        std::fs::write(
            &path,
            BUILT_IN.replacen(first, "# holidays 0.112, 2025-2041", 1),
        )
        .unwrap();
        // By number, not as text: 0.112 is after 0.99.
        let newer = Table::read(&path).unwrap();
        assert_eq!(newer.release(), [0, 112]);
        assert!(newer.release() > built_in.release() && built_in.release() > vec![0, 99]);
        // Cut short, not a table, or a line that would write its own event.
        for bad in [
            BUILT_IN[..BUILT_IN.len() / 4]
                .rsplit_once('\n')
                .unwrap()
                .0
                .to_string(),
            "<html></html>".into(),
            format!("{BUILT_IN}Day\r\nBEGIN:VEVENT\t250101\n"),
            format!("{BUILT_IN}Day\t251301\n"),
            format!("{BUILT_IN}@PT\tPortugal\n"),
            format!("{BUILT_IN}{}\t250101\n", "x".repeat(301)),
            format!("{BUILT_IN}Day\t{}\n", vec!["250101"; 3_001].join(" ")),
        ] {
            std::fs::write(&path, bad).unwrap();
            assert!(Table::read(&path).is_err());
            let kept = Table::newest(&path, Table(Cow::Borrowed(BUILT_IN)));
            assert!(kept.0 == BUILT_IN);
        }
        // Sound, but older; then newer.
        for (release, used) in [("0.99", false), ("0.112", true)] {
            let text = BUILT_IN.replacen(first, &format!("# holidays {release}, 2025-2040"), 1);
            std::fs::write(&path, &text).unwrap();
            let got = Table::newest(&path, Table(Cow::Borrowed(BUILT_IN)));
            assert_eq!(got.0 == text, used);
        }
        // A pipe nobody writes to is refused, not waited on.
        std::fs::remove_file(&path).unwrap();
        let name = std::ffi::CString::new(path.to_str().unwrap()).unwrap();
        // SAFETY: `name` is a valid C string for the call.
        assert_eq!(unsafe { libc::mkfifo(name.as_ptr(), 0o600) }, 0);
        assert!(Table::read(&path).is_err());
    }
}
