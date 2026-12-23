//! Calendar tools: the model reads the user's calendars and proposes changes
//! to them, which the user approves or rejects as a card, as with finance.

use std::sync::Arc;

use serde::Deserialize;
use serde_json::{Value, json};

use super::lenient;
use super::tools::{BoxFuture, Tool, ToolError, TurnContext, parse_args};
use crate::calendar::{self, CalendarError, changes};
use crate::proposals::{Batch, Proposed};
use crate::vault::{Domain, VaultError, Vaults};

pub struct CalendarQuery;
pub struct ProposeCalendarChanges;

impl CalendarQuery {
    pub const NAME: &'static str = "calendar_query";
}

impl ProposeCalendarChanges {
    pub const NAME: &'static str = "propose_calendar_changes";
}

pub fn register(tools: &mut super::tools::Registry) {
    tools.register(Arc::new(CalendarQuery));
    tools.register(Arc::new(ProposeCalendarChanges));
}

/// Occurrences shown in one answer; past that, the model is asked for a shorter range.
const MAX_SHOWN: usize = 400;
/// Events a search returns.
const MAX_FOUND: usize = 50;

fn unavailable() -> ToolError {
    ToolError::Failed("the calendar isn't available right now".into())
}

/// Blocking work on the calendar vault, with the user's time zone.
async fn with_calendar<R: Send + 'static>(
    vaults: Option<Arc<Vaults>>,
    f: impl FnOnce(&rusqlite::Connection, chrono_tz::Tz) -> Result<R, ToolError> + Send + 'static,
) -> Result<R, ToolError> {
    let vaults = vaults.ok_or_else(unavailable)?;
    tokio::task::spawn_blocking(move || {
        let home = vaults
            .with_conn_try(Domain::Settings, |c| {
                Ok::<_, VaultError>(crate::settings::load(c)?)
            })
            .map(|s| s.time_zone())
            .unwrap_or_else(|_| crate::settings::server_zone());
        vaults.with_conn_try(Domain::Calendar, |c| Ok::<_, VaultError>(f(c, home)))
    })
    .await
    .map_err(|_| unavailable())?
    .map_err(|e| {
        if !matches!(e, VaultError::Locked) {
            tracing::error!(error = %e, "calendar");
        }
        unavailable()
    })?
}

fn failed(e: CalendarError) -> ToolError {
    match e {
        CalendarError::Db(e) => {
            tracing::error!(error = %e, "calendar");
            unavailable()
        }
        e => ToolError::InvalidArguments(e.to_string()),
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct QueryArgs {
    #[serde(default, deserialize_with = "lenient::opt_text")]
    from: Option<String>,
    #[serde(default, deserialize_with = "lenient::opt_text")]
    to: Option<String>,
    #[serde(default, deserialize_with = "lenient::opt_text")]
    search: Option<String>,
    #[serde(default)]
    calendars: Option<Vec<i64>>,
}

impl Tool for CalendarQuery {
    fn name(&self) -> &'static str {
        Self::NAME
    }

    fn description(&self) -> String {
        "Read the user's calendars: every calendar, and the events and tasks between two days \
         (repeats expanded), or those whose title, place or notes match a search. Read-only."
            .into()
    }

    fn parameters(&self) -> Value {
        json!({
            "type": "object",
            "properties": {
                "from": {"type": "string", "description": "First day, YYYY-MM-DD, in the user's time zone."},
                "to": {"type": "string", "description": "Last day, YYYY-MM-DD, inclusive. Up to three years after from."},
                "search": {"type": "string", "description": "Instead of a range: words in the title, place or notes, across all time."},
                "calendars": {"type": "array", "items": {"type": "integer"}, "description": "Only these calendars (ids); every one if left out."}
            },
            "additionalProperties": false
        })
    }

    fn call<'a>(
        &'a self,
        ctx: &'a mut TurnContext,
        args: Value,
    ) -> BoxFuture<'a, Result<Value, ToolError>> {
        Box::pin(async move {
            let a: QueryArgs = parse_args(args)?;
            with_calendar(ctx.vaults.clone(), move |c, home| {
                let cals = calendar::calendars(c).map_err(|e| failed(e.into()))?;
                let today = chrono::Utc::now().with_timezone(&home).date_naive();
                let calendars: Vec<Value> = cals
                    .iter()
                    .map(|k| {
                        json!({"id": k.id, "name": k.name, "kind": k.kind, "read_only": k.read_only,
                               "hidden_in_app": k.hidden, "events": k.count, "colour": k.tint})
                    })
                    .collect();
                let mut out = json!({
                    "today": today.format("%A %Y-%m-%d").to_string(),
                    "time_zone": home.name(),
                    "calendars": calendars,
                });
                if let Some(text) = a.search.filter(|s| !s.trim().is_empty()) {
                    let found = calendar::search(c, text.trim(), MAX_FOUND)
                        .map_err(|e| failed(e.into()))?;
                    out["events"] = found.iter().map(event_json).collect();
                    return Ok(out);
                }
                let day = |s: Option<String>, what: &str| -> Result<chrono::NaiveDate, ToolError> {
                    match s {
                        None => Ok(today),
                        Some(s) => calendar::parse_day(s.trim()).ok_or_else(|| {
                            ToolError::InvalidArguments(format!("{what} {s:?}: YYYY-MM-DD"))
                        }),
                    }
                };
                let from = day(a.from, "from")?;
                let to = match a.to {
                    None => from + chrono::Duration::days(6),
                    s => day(s, "to")?,
                };
                let only = a.calendars.unwrap_or_default();
                let found = calendar::occurrences(c, from, to, home, &only).map_err(failed)?;
                if found.len() > MAX_SHOWN {
                    return Err(ToolError::Failed(format!(
                        "{} events in that range: ask for a shorter one, or fewer calendars",
                        found.len()
                    )));
                }
                out["from"] = calendar::fmt_day(from).into();
                out["to"] = calendar::fmt_day(to).into();
                out["events"] = found.iter().map(occurrence_json).collect();
                Ok(out)
            })
            .await
        })
    }
}

/// Only what's set, so long ranges stay short.
fn compact(mut v: Value) -> Value {
    if let Some(m) = v.as_object_mut() {
        m.retain(|_, x| !(x.is_null() || x == &json!(false) || x == &json!([])));
    }
    v
}

fn occurrence_json(o: &calendar::Occurrence) -> Value {
    compact(json!({
        "id": o.id, "calendar": o.calendar, "title": o.title, "task": o.task, "done": o.done,
        "all_day": o.all_day, "start": o.start, "end": o.end, "zone": o.zone, "place": o.place,
        "notes": o.notes, "reminders": o.reminders,
        "repeats": o.rule.as_ref().map(|r| r.describe()),
        "first_start": o.first_start, "read_only": o.read_only,
    }))
}

fn event_json(e: &calendar::Event) -> Value {
    compact(json!({
        "id": e.id, "calendar": e.calendar, "title": e.title, "task": e.task, "done": e.done,
        "all_day": e.all_day, "start": e.start, "end": e.end, "zone": e.zone, "place": e.place,
        "notes": e.notes, "reminders": e.reminders,
        "repeats": e.rule.as_ref().map(|r| r.describe()),
    }))
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct ProposeArgs {
    #[serde(deserialize_with = "lenient::text")]
    summary: String,
    changes: Value,
}

impl Tool for ProposeCalendarChanges {
    fn name(&self) -> &'static str {
        Self::NAME
    }

    fn description(&self) -> String {
        "Propose changes to the user's calendars: events and tasks to add, change or remove. \
         Nothing is applied: the user sees them as a card and approves or rejects them together. \
         They're checked first; if anything is wrong you get an error to fix and nothing is proposed."
            .into()
    }

    fn parameters(&self) -> Value {
        let event = json!({
            "type": "object",
            "properties": {
                "calendar": {"type": "integer", "description": "One of Nuo's own calendars (not read_only)."},
                "title": {"type": "string"},
                "all_day": {"type": "boolean"},
                "start": {"type": "string", "description": "YYYY-MM-DDTHH:MM, or YYYY-MM-DD for an all-day event. A task's start is when it's due."},
                "end": {"type": "string", "description": "Same form; an all-day event's last day. Left out: an hour after the start (a task: none)."},
                "zone": {"type": ["string", "null"], "description": "IANA time zone the times are in, when not the user's own."},
                "task": {"type": "boolean", "description": "A task, to tick off, rather than an event."},
                "done": {"type": "boolean"},
                "tint": {"type": ["string", "null"], "enum": calendar::TINTS, "description": "Its own colour; left out, the calendar's."},
                "place": {"type": ["string", "null"]},
                "notes": {"type": ["string", "null"]},
                "reminders": {"type": "array", "items": {"type": "integer"}, "description": "Minutes before the start to remind."},
                "rule": {
                    "type": ["object", "null"],
                    "description": "Repeats.",
                    "properties": {
                        "freq": {"type": "string", "enum": ["daily", "weekly", "monthly", "yearly"]},
                        "interval": {"type": "integer"},
                        "by_day": {"type": "array", "items": {"type": "string"}, "description": "MO..SU; in a monthly rule also 2TU (second Tuesday), -1FR (last Friday)."},
                        "by_month_day": {"type": "array", "items": {"type": "integer"}, "description": "Monthly only: 1 to 31, -1 for the last day."},
                        "count": {"type": "integer"},
                        "until": {"type": "string", "description": "Last day, YYYY-MM-DD."}
                    },
                    "required": ["freq"],
                    "additionalProperties": false
                }
            },
            "additionalProperties": false
        });
        json!({
            "type": "object",
            "properties": {
                "summary": {"type": "string", "description": "One line saying what the changes do, shown as the card's title."},
                "changes": {
                    "type": "array",
                    "items": {
                        "type": "object",
                        "properties": {
                            "op": {"type": "string", "enum": ["create", "update", "delete"]},
                            "event": event.clone(),
                            "id": {"type": "integer", "description": "The event to update or delete (from calendar_query)."},
                            "set": event
                        },
                        "required": ["op"],
                        "additionalProperties": false
                    },
                    "description": "create: {op, event}; update: {op, id, set} with only what changes; delete: {op, id}. Changing or deleting a repeating event changes every occurrence."
                }
            },
            "required": ["summary", "changes"],
            "additionalProperties": false
        })
    }

    fn call<'a>(
        &'a self,
        ctx: &'a mut TurnContext,
        args: Value,
    ) -> BoxFuture<'a, Result<Value, ToolError>> {
        Box::pin(async move {
            let ProposeArgs {
                summary,
                changes: raw,
            } = parse_args(args)?;
            let summary = summary
                .split(|c: char| c.is_control())
                .map(str::trim)
                .filter(|p| !p.is_empty())
                .collect::<Vec<_>>()
                .join(" ");
            let max = crate::finance::changes::MAX_SUMMARY_CHARS;
            if summary.is_empty() || summary.chars().count() > max {
                return Err(ToolError::InvalidArguments(format!(
                    "summary: one line of 1 to {max} characters"
                )));
            }
            // A model that sends the array as a JSON string is understood.
            let raw = match raw {
                Value::String(s) => serde_json::from_str(&s).map_err(|e| {
                    ToolError::InvalidArguments(format!("changes is not valid JSON: {e}"))
                })?,
                v => v,
            };
            let list: Vec<changes::Change> = serde_json::from_value(raw).map_err(|e| {
                ToolError::InvalidArguments(format!(
                    "changes: {e}. Each is {{\"op\": \"create\", \"event\": {{...}}}}, \
                     {{\"op\": \"update\", \"id\": 12, \"set\": {{...}}}} or {{\"op\": \"delete\", \"id\": 12}}"
                ))
            })?;
            let (checked, view) = with_calendar(ctx.vaults.clone(), move |c, _| {
                changes::preview(c, list).map_err(ToolError::InvalidArguments)
            })
            .await?;
            let counts = view["counts"].clone();
            ctx.proposals.push(Proposed {
                call_id: ctx.call_id.clone(),
                summary: summary.clone(),
                changes: Batch::Calendar(checked),
                view,
            });
            Ok(json!({
                "status": "pending",
                "summary": summary,
                "counts": counts,
                "meaning": "Checked and waiting for the user's review: nothing is applied yet. \
                            Tell the user what you proposed; don't assume it was applied.",
            }))
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_schema_names_every_tint() {
        let p = ProposeCalendarChanges.parameters();
        assert_eq!(p["properties"]["changes"]["items"]["properties"]["event"]["properties"]["tint"]["enum"].as_array().unwrap().len(), 8);
    }
}
