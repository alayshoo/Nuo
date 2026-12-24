//! Countries' national public holidays, from a table built into the server
//! (`holidays.tsv`, written by `tools/gen_holidays.py`): showing a country's
//! asks nobody on the internet.
//!
//! A country's holidays are a calendar link whose address is `holidays:PT`.
//! They're stored, shown and hidden like any link's, only read from the
//! table instead of fetched, and refreshed when a new server brings a newer
//! table. They all wear `TINT`, which nothing else can.

use serde::Serialize;

const TABLE: &str = include_str!("holidays.tsv");

/// What a holiday calendar's address starts with, before the country's code.
pub const SCHEME: &str = "holidays:";
/// The colour kept for holidays.
pub const TINT: &str = "holiday";

#[derive(Debug, Clone, Serialize, PartialEq)]
pub struct Country {
    /// ISO 3166: `PT`.
    pub code: &'static str,
    /// In English.
    pub name: &'static str,
}

/// Which table this is, as a link's ETag: it changes when the table does.
pub fn version() -> &'static str {
    TABLE.lines().next().unwrap_or_default()
}

/// Every country in the table, by name.
pub fn countries() -> Vec<Country> {
    TABLE
        .lines()
        .filter_map(|l| l.strip_prefix('@')?.split_once('\t'))
        .map(|(code, name)| Country { code, name })
        .collect()
}

/// The country a holiday calendar's address names, if the table has it.
pub fn country(url: &str) -> Option<Country> {
    let head = url.get(..SCHEME.len())?;
    let code = &url[SCHEME.len()..];
    if !head.eq_ignore_ascii_case(SCHEME) {
        return None;
    }
    countries()
        .into_iter()
        .find(|c| c.code.eq_ignore_ascii_case(code))
}

/// The country's holidays as an .ics file, an all-day event each.
pub fn ics(country: &Country) -> String {
    let code = country.code;
    let mut out = format!(
        "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nX-WR-CALNAME:Holidays in {}\r\n",
        escape(country.name)
    );
    let rows = TABLE
        .lines()
        .skip_while(|l| {
            l.strip_prefix('@')
                .and_then(|l| l.split_once('\t'))
                .map(|(c, _)| c)
                != Some(code)
        })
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
        let all = countries();
        assert!(all.len() > 200);
        for c in &all {
            let p = parser::parse(&ics(c), chrono_tz::Europe::Lisbon).unwrap();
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
        let p = parser::parse(&ics(&country(&url).unwrap()), chrono_tz::Europe::Lisbon).unwrap();
        links::store(&c, cal.id, &p, true, 1).unwrap();
        let day = calendar::parse_day("2027-06-10").unwrap();
        let on = calendar::occurrences(&c, day, day, chrono_tz::Europe::Lisbon, &[]).unwrap();
        assert_eq!(on.len(), 1);
        // The comma in it came through.
        assert_eq!(
            on[0].title,
            "Day of Portugal, Camões, and the Portuguese Communities"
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
}
