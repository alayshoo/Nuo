//! Nuo's own task list and its threads (see `crate::tasks`), offered only
//! in the user's main chat.

use std::sync::Arc;

use serde::Deserialize;
use serde_json::json;

use super::lenient;
use super::tools::{BoxFuture, Tool, ToolError, TurnContext, parse_args};
use crate::{
    tasks::{self, Author, Change, Task, TaskError},
    vault::{Domain, VaultError, Vaults},
};

pub struct AddTask;
pub struct UpdateTask;
pub struct ListTasks;
pub struct DelegateTask;

pub fn register(tools: &mut super::tools::Registry) {
    tools.register(Arc::new(AddTask));
    tools.register(Arc::new(UpdateTask));
    tools.register(Arc::new(ListTasks));
    tools.register(Arc::new(DelegateTask));
}

fn unavailable() -> ToolError {
    ToolError::Failed("the task list isn't available right now".into())
}

async fn with_chat<R: Send + 'static>(
    vaults: Option<Arc<Vaults>>,
    f: impl FnOnce(&rusqlite::Connection) -> Result<R, TaskError> + Send + 'static,
) -> Result<R, ToolError> {
    let vaults = vaults.ok_or_else(unavailable)?;
    tokio::task::spawn_blocking(move || {
        vaults.with_conn_try(Domain::Chat, |c| Ok::<_, VaultError>(f(c)))
    })
    .await
    .map_err(|_| unavailable())?
    .map_err(|e| {
        if !matches!(e, VaultError::Locked) {
            tracing::error!(error = %e, "tasks");
        }
        unavailable()
    })?
    .map_err(|e| match e {
        TaskError::Invalid(why) => ToolError::InvalidArguments(why),
        TaskError::NotFound => ToolError::Failed(e.to_string()),
        TaskError::Db(e) => {
            tracing::error!(error = %e, "tasks");
            unavailable()
        }
    })
}

fn now() -> i64 {
    chrono::Utc::now().timestamp_millis()
}

/// A task as the model reads it, times in the user's zone.
fn shown(t: &Task, ctx: &TurnContext) -> serde_json::Value {
    json!({
        "task_id": t.id,
        "title": t.title,
        "status": t.status,
        "next_step": t.next_step,
        "thread_conversation_id": t.thread_id,
        "updated": ctx.zone.show(t.updated_at),
        "log": t.notes.iter().map(|n| json!({
            "when": ctx.zone.show(n.created_at),
            "by": n.author,
            "text": n.text,
        })).collect::<Vec<_>>(),
    })
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct AddArgs {
    title: String,
    #[serde(default)]
    next_step: Option<String>,
    #[serde(default)]
    note: Option<String>,
}

impl Tool for AddTask {
    fn name(&self) -> &'static str {
        "add_task"
    }

    fn description(&self) -> String {
        "Add a task to your own task list: something you're working on for the user over time, \
         that takes more than this conversation (\"renew the passport\", \"find a cheaper energy \
         plan\"). Not the user's own to-dos: those are tasks in their calendar. Give the next \
         step (what you'll do next, or what you're waiting for) and, optionally, a note for its \
         log."
            .into()
    }

    fn parameters(&self) -> serde_json::Value {
        json!({
            "type": "object",
            "properties": {
                "title": {"type": "string"},
                "next_step": {"type": "string"},
                "note": {"type": "string"}
            },
            "required": ["title"]
        })
    }

    fn call<'a>(
        &'a self,
        ctx: &'a mut TurnContext,
        args: serde_json::Value,
    ) -> BoxFuture<'a, Result<serde_json::Value, ToolError>> {
        Box::pin(async move {
            let a: AddArgs = parse_args(args)?;
            let task = with_chat(ctx.vaults.clone(), move |c| {
                tasks::add(
                    c,
                    &a.title,
                    a.next_step.as_deref(),
                    a.note.as_deref(),
                    now(),
                )
            })
            .await?;
            Ok(json!({"added": shown(&task, ctx)}))
        })
    }

    fn main_only(&self) -> bool {
        true
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct UpdateArgs {
    #[serde(deserialize_with = "lenient::int")]
    task_id: i64,
    #[serde(default)]
    title: Option<String>,
    #[serde(default)]
    status: Option<String>,
    #[serde(default)]
    next_step: Option<String>,
    #[serde(default)]
    note: Option<String>,
}

impl Tool for UpdateTask {
    fn name(&self) -> &'static str {
        "update_task"
    }

    fn description(&self) -> String {
        "Change a task on your list: its status (open; waiting, on someone or something; done; \
         dropped), its next step (\"\" clears it), its title, and add a note to its log: what \
         you did or learned. Keep it current as you work."
            .into()
    }

    fn parameters(&self) -> serde_json::Value {
        json!({
            "type": "object",
            "properties": {
                "task_id": {"type": "integer"},
                "status": {"type": "string", "enum": ["open", "waiting", "done", "dropped"]},
                "next_step": {"type": "string"},
                "title": {"type": "string"},
                "note": {"type": "string"}
            },
            "required": ["task_id"]
        })
    }

    fn call<'a>(
        &'a self,
        ctx: &'a mut TurnContext,
        args: serde_json::Value,
    ) -> BoxFuture<'a, Result<serde_json::Value, ToolError>> {
        Box::pin(async move {
            let a: UpdateArgs = parse_args(args)?;
            let change = Change {
                title: a.title,
                status: a.status,
                next_step: a.next_step,
                note: a.note,
            };
            let task = with_chat(ctx.vaults.clone(), move |c| {
                tasks::update(c, a.task_id, change, Author::Nuo, now())
            })
            .await?;
            Ok(json!({"updated": shown(&task, ctx)}))
        })
    }

    fn main_only(&self) -> bool {
        true
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct ListArgs {
    #[serde(default)]
    include_closed: bool,
}

impl Tool for ListTasks {
    fn name(&self) -> &'static str {
        "list_tasks"
    }

    fn description(&self) -> String {
        "Your task list: tasks open or waiting (with include_closed, done and dropped too), \
         most recently changed first, each with its last few log entries."
            .into()
    }

    fn parameters(&self) -> serde_json::Value {
        json!({
            "type": "object",
            "properties": {"include_closed": {"type": "boolean"}}
        })
    }

    fn call<'a>(
        &'a self,
        ctx: &'a mut TurnContext,
        args: serde_json::Value,
    ) -> BoxFuture<'a, Result<serde_json::Value, ToolError>> {
        Box::pin(async move {
            let ListArgs { include_closed } = parse_args(args)?;
            let all = with_chat(ctx.vaults.clone(), move |c| {
                Ok(tasks::list(c, include_closed, true)?)
            })
            .await?;
            Ok(json!({"tasks": all.iter().map(|t| shown(t, ctx)).collect::<Vec<_>>()}))
        })
    }

    fn main_only(&self) -> bool {
        true
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct DelegateArgs {
    #[serde(deserialize_with = "lenient::int")]
    task_id: i64,
    instructions: String,
}

impl Tool for DelegateTask {
    fn name(&self) -> &'static str {
        "delegate_task"
    }

    fn description(&self) -> String {
        format!(
            "Hand work on a task to its thread: a side conversation of its own, started the \
             first time, where another turn of you does it in the background (searching, \
             comparing, drafting, working out numbers) with the usual tools, but not this \
             chat's. Write the instructions so they stand on their own: the thread doesn't see \
             this chat, only what earlier work in it saw. Its report comes back here as a \
             \"[System: ...]\" note when it's done; one piece of work per task at a time, at \
             most {} a day. For something quick, just do it here.",
            tasks::MAX_RUNS_PER_DAY
        )
    }

    fn parameters(&self) -> serde_json::Value {
        json!({
            "type": "object",
            "properties": {
                "task_id": {"type": "integer"},
                "instructions": {"type": "string"}
            },
            "required": ["task_id", "instructions"]
        })
    }

    fn call<'a>(
        &'a self,
        ctx: &'a mut TurnContext,
        args: serde_json::Value,
    ) -> BoxFuture<'a, Result<serde_json::Value, ToolError>> {
        Box::pin(async move {
            let DelegateArgs {
                task_id,
                instructions,
            } = parse_args(args)?;
            with_chat(ctx.vaults.clone(), move |c| {
                tasks::delegate(c, task_id, &instructions, now())
            })
            .await?;
            if let Some(wake) = &ctx.background {
                wake.notify_one();
            }
            Ok(json!({
                "delegated": task_id,
                "note": "Its thread is working on it; its report will come back here."
            }))
        })
    }

    fn main_only(&self) -> bool {
        true
    }
}
