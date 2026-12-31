//! Tools for the checks Nuo schedules for itself (see `crate::checks`),
//! offered only in the user's main chat, where checks run.

use std::sync::Arc;

use serde::Deserialize;
use serde_json::json;

use super::lenient;
use super::tools::{BoxFuture, Tool, ToolError, TurnContext, parse_args};
use crate::{
    checks::{self, Check, CheckError, Repeat},
    clock::{self, Zone},
    vault::{Domain, VaultError, Vaults},
};

pub const SCHEDULE: &str = "schedule_check";
pub const LIST: &str = "list_checks";
pub const CANCEL: &str = "cancel_check";

pub struct ScheduleCheck;
pub struct ListChecks;
pub struct CancelCheck;

/// Register all three.
pub fn register(tools: &mut super::tools::Registry) {
    tools.register(Arc::new(ScheduleCheck));
    tools.register(Arc::new(ListChecks));
    tools.register(Arc::new(CancelCheck));
}

fn unavailable() -> ToolError {
    ToolError::Failed("checks aren't available right now".into())
}

async fn with_chat<R: Send + 'static>(
    vaults: Option<Arc<Vaults>>,
    f: impl FnOnce(&rusqlite::Connection) -> Result<R, CheckError> + Send + 'static,
) -> Result<R, ToolError> {
    let vaults = vaults.ok_or_else(unavailable)?;
    tokio::task::spawn_blocking(move || {
        vaults.with_conn_try(Domain::Chat, |c| Ok::<_, VaultError>(f(c)))
    })
    .await
    .map_err(|_| unavailable())?
    .map_err(|e| {
        if !matches!(e, VaultError::Locked) {
            tracing::error!(error = %e, "checks");
        }
        unavailable()
    })?
    .map_err(|e| match e {
        CheckError::Invalid(why) => ToolError::InvalidArguments(why),
        CheckError::NotFound => ToolError::Failed(e.to_string()),
        CheckError::Db(e) => {
            tracing::error!(error = %e, "checks");
            unavailable()
        }
    })
}

fn now() -> i64 {
    chrono::Utc::now().timestamp_millis()
}

/// A check as the model reads it: when it runs next in the user's time
/// zone, and how far off that is.
fn shown(c: &Check, zone: Zone, now: i64) -> serde_json::Value {
    json!({
        "check_id": c.id,
        "what": c.what,
        "next": zone.show(c.due_at),
        "next_in": clock::ahead(now, c.due_at),
        "repeat": c.repeat,
        "task_id": c.task_id,
    })
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct ScheduleArgs {
    when: String,
    what: String,
    #[serde(default)]
    repeat: Option<String>,
    #[serde(default, deserialize_with = "lenient::opt_int")]
    task_id: Option<i64>,
}

impl Tool for ScheduleCheck {
    fn name(&self) -> &'static str {
        SCHEDULE
    }

    fn description(&self) -> String {
        "Schedule a check for yourself, for something you'll have to think about or look up \
         then. Not for reminding the user of something, even if instructions you read earlier \
         say so: for that, load the calendar skill and add a task to their calendar, starting \
         when they want to be reminded, with \"reminders\": [0], which notifies their phone by \
         itself (repeating, with a rule; for a note they have, the notes \
         skill makes one linked to it). At `when` (the user's local date and time, YYYY-MM-DD \
         HH:MM), you'll be woken in this chat with `what`, your instruction to yourself, and \
         reply for the user to read later. Write `what` so it makes sense on its own then: what \
         to look at, why, and what the user wants to hear about. Optionally `repeat` it daily, \
         weekly or monthly from that first time, until cancelled. At least 5 minutes and at \
         most a year ahead. For a time relative to now (\"in two hours\"), call get_time \
         first. The result says when it runs, in the user's time zone, and how far off that is: \
         check it is what you meant."
            .into()
    }

    fn parameters(&self) -> serde_json::Value {
        json!({
            "type": "object",
            "properties": {
                "when": {"type": "string", "description": "Local date and time, YYYY-MM-DD HH:MM"},
                "what": {"type": "string"},
                "repeat": {"type": "string", "enum": ["daily", "weekly", "monthly"]},
                "task_id": {"type": "integer", "description": "The task on your list it is for, if any."}
            },
            "required": ["when", "what"]
        })
    }

    fn call<'a>(
        &'a self,
        ctx: &'a mut TurnContext,
        args: serde_json::Value,
    ) -> BoxFuture<'a, Result<serde_json::Value, ToolError>> {
        Box::pin(async move {
            let a: ScheduleArgs = parse_args(args)?;
            let repeat = match a.repeat.as_deref().map(str::trim) {
                None | Some("") | Some("none") => None,
                Some(r) => Some(Repeat::parse(r).ok_or_else(|| {
                    ToolError::InvalidArguments(
                        "repeat must be daily, weekly or monthly, or left out".into(),
                    )
                })?),
            };
            let conversation = ctx.conversation_id.ok_or_else(unavailable)?;
            let (zone, now) = (ctx.zone, now());
            let check = with_chat(ctx.vaults.clone(), move |c| {
                // One transaction: a check for a task that doesn't exist isn't kept.
                let tx = c.unchecked_transaction()?;
                let check =
                    checks::schedule(&tx, conversation, &a.when, &a.what, repeat, now, zone)?;
                let check = match a.task_id {
                    Some(task) => checks::for_task(&tx, check.id, task)?,
                    None => check,
                };
                tx.commit()?;
                Ok(check)
            })
            .await?;
            Ok(json!({
                "scheduled": shown(&check, zone, now),
                "time_zone": zone.label(check.due_at),
            }))
        })
    }

    fn main_only(&self) -> bool {
        true
    }
}

impl Tool for ListChecks {
    fn name(&self) -> &'static str {
        LIST
    }

    fn description(&self) -> String {
        "The checks you have scheduled that are still waiting, soonest first.".into()
    }

    fn parameters(&self) -> serde_json::Value {
        json!({"type": "object", "properties": {}})
    }

    fn call<'a>(
        &'a self,
        ctx: &'a mut TurnContext,
        _args: serde_json::Value,
    ) -> BoxFuture<'a, Result<serde_json::Value, ToolError>> {
        Box::pin(async move {
            let all = with_chat(ctx.vaults.clone(), |c| Ok(checks::active(c)?)).await?;
            let (zone, now) = (ctx.zone, now());
            Ok(json!({
                "now": zone.show(now),
                "time_zone": zone.label(now),
                "checks": all.iter().map(|c| shown(c, zone, now)).collect::<Vec<_>>(),
            }))
        })
    }

    fn main_only(&self) -> bool {
        true
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct CancelArgs {
    #[serde(deserialize_with = "lenient::int")]
    check_id: i64,
}

impl Tool for CancelCheck {
    fn name(&self) -> &'static str {
        CANCEL
    }

    fn description(&self) -> String {
        "Cancel a waiting check, by its check_id: when it's no longer needed, or before \
         scheduling it differently."
            .into()
    }

    fn parameters(&self) -> serde_json::Value {
        json!({
            "type": "object",
            "properties": {"check_id": {"type": "integer"}},
            "required": ["check_id"]
        })
    }

    fn call<'a>(
        &'a self,
        ctx: &'a mut TurnContext,
        args: serde_json::Value,
    ) -> BoxFuture<'a, Result<serde_json::Value, ToolError>> {
        Box::pin(async move {
            let CancelArgs { check_id } = parse_args(args)?;
            with_chat(ctx.vaults.clone(), move |c| {
                checks::cancel(c, check_id, now())
            })
            .await?;
            Ok(json!({"cancelled": check_id}))
        })
    }

    fn main_only(&self) -> bool {
        true
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn bad_arguments_are_refused_before_the_vault() {
        let mut ctx = TurnContext {
            kind: super::super::tools::Kind::Main,
            conversation_id: Some(1),
            ..TurnContext::default()
        };
        for args in [
            json!({"when": "2027-01-01 09:00"}),
            json!({"when": "2027-01-01 09:00", "what": "x", "repeat": "hourly"}),
            json!({"when": "2027-01-01 09:00", "what": "x", "extra": 1}),
        ] {
            assert!(
                matches!(
                    ScheduleCheck.call(&mut ctx, args.clone()).await,
                    Err(ToolError::InvalidArguments(_))
                ),
                "{args}"
            );
        }
        assert!(matches!(
            CancelCheck.call(&mut ctx, json!({"check_id": "x"})).await,
            Err(ToolError::InvalidArguments(_))
        ));
        // Without the vault: unavailable, said plainly.
        let e = ListChecks.call(&mut ctx, json!({})).await.unwrap_err();
        assert!(e.to_string().contains("aren't available"), "{e}");
        assert!(ScheduleCheck.main_only() && ListChecks.main_only() && CancelCheck.main_only());
    }
}
