//! The sections of a Markdown document, by its headings, so a long one is
//! opened where it matters and not from end to end.

use serde::Serialize;

/// Entries a table of contents shows; past that the deepest headings go first.
const MAX_ENTRIES: usize = 150;
const HEADING_CHARS: usize = 120;

/// From a heading to the next one of its level or above, in characters.
#[derive(Debug, Clone, PartialEq)]
pub struct Section {
    pub level: usize,
    pub heading: String,
    pub start: usize,
    pub end: usize,
}

#[derive(Debug, Serialize, PartialEq)]
pub struct Entry {
    /// Its place among all the headings of the document, from 1.
    pub section: usize,
    pub level: usize,
    pub heading: String,
    /// With the sections inside it.
    pub chars: usize,
}

fn heading(line: &str) -> Option<(usize, String)> {
    let t = line.trim_start_matches(' ');
    let level = t.chars().take_while(|c| *c == '#').count();
    if line.len() - t.len() > 3 || !(1..=6).contains(&level) {
        return None;
    }
    let rest = &t[level..];
    if !rest.starts_with([' ', '\t']) {
        return None;
    }
    let rest = rest.trim();
    // Closing marks: "## Head ##".
    let bare = rest.trim_end_matches('#');
    let text = if bare.len() < rest.len() && (bare.is_empty() || bare.ends_with([' ', '\t'])) {
        bare.trim_end()
    } else {
        rest
    };
    (!text.is_empty()).then(|| (level, text.chars().take(HEADING_CHARS).collect()))
}

/// The character a code fence is made of, how many, and what follows them.
fn fence(line: &str) -> Option<(char, usize, &str)> {
    let t = line.trim_start();
    let mark = t.chars().next().filter(|c| matches!(c, '`' | '~'))?;
    let n = t.chars().take_while(|c| *c == mark).count();
    (n >= 3).then(|| (mark, n, t[n..].trim()))
}

/// Every section, in the order of the text. A `#` in a code block is no heading.
pub fn sections(body: &str) -> Vec<Section> {
    let mut out: Vec<Section> = Vec::new();
    let mut code: Option<(char, usize)> = None;
    let mut at = 0;
    for line in body.split_inclusive('\n') {
        let start = at;
        at += line.chars().count();
        match (code, fence(line)) {
            (None, Some((mark, n, rest))) if mark == '~' || !rest.contains('`') => {
                code = Some((mark, n));
            }
            (Some((mark, n)), Some((m, k, ""))) if m == mark && k >= n => code = None,
            (None, _) => {
                if let Some((level, heading)) = heading(line) {
                    out.push(Section {
                        level,
                        heading,
                        start,
                        end: 0,
                    });
                }
            }
            _ => {}
        }
    }
    for i in 0..out.len() {
        let next = out[i + 1..].iter().find(|s| s.level <= out[i].level);
        out[i].end = next.map_or(at, |s| s.start);
    }
    out
}

/// Those of `all` that start in the characters from `start` to `end`, and
/// whether deeper ones were left out.
pub fn contents(all: &[Section], start: usize, end: usize) -> (Vec<Entry>, bool) {
    let inside = |deepest: usize| {
        all.iter()
            .enumerate()
            .filter(move |(_, s)| s.start >= start && s.start < end && s.level <= deepest)
    };
    let least = inside(6).map(|(_, s)| s.level).min().unwrap_or(6);
    let deepest = (least..=6)
        .rev()
        .find(|l| inside(*l).count() <= MAX_ENTRIES)
        .unwrap_or(least);
    let entries: Vec<Entry> = inside(deepest)
        .take(MAX_ENTRIES)
        .map(|(i, s)| Entry {
            section: i + 1,
            level: s.level,
            heading: s.heading.clone(),
            chars: s.end - s.start,
        })
        .collect();
    let cut = entries.len() < inside(6).count();
    (entries, cut)
}

/// The section the character `at` is in, the innermost one; none before the
/// first heading.
pub fn at(all: &[Section], at: usize) -> Option<usize> {
    all.partition_point(|s| s.start <= at).checked_sub(1)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sections_go_to_the_next_heading_of_their_level() {
        let t = "é intro\n# One\na\n## In ##\nb\n```sh\n# not one\n```\n#hash\n# C#\nlast";
        let all = sections(t);
        let seen: Vec<_> = all.iter().map(|s| (s.level, s.heading.as_str())).collect();
        assert_eq!(seen, [(1, "One"), (2, "In"), (1, "C#")]);
        let text =
            |s: &Section| -> String { t.chars().skip(s.start).take(s.end - s.start).collect() };
        assert_eq!(text(&all[2]), "# C#\nlast");
        assert!(text(&all[0]).starts_with("# One") && text(&all[0]).ends_with("#hash\n"));
        assert_eq!(all[0].end, all[1].end);
        assert_eq!(at(&all, 0), None);
        assert_eq!(at(&all, all[1].start + 9), Some(1));
    }

    #[test]
    fn too_many_headings_leave_out_the_deepest() {
        let t = "# A\n".to_string() + &"## b\n".repeat(200) + "# C\n";
        let all = sections(&t);
        let (e, cut) = contents(&all, 0, t.len());
        assert!(cut);
        assert_eq!(e.iter().map(|e| e.section).collect::<Vec<_>>(), [1, 202]);
        let (e, cut) = contents(&sections(&"# a\n".repeat(200)), 0, 800);
        assert!(cut);
        assert_eq!(e.len(), MAX_ENTRIES);
    }
}
