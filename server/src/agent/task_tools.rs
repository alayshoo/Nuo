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
    tools.register(Arc::new(MessageThread));
    tools.register(Arc::new(EndThread));
    tools.register(Arc::new(GetThreadFiles));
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
    #[serde(default, deserialize_with = "lenient::opt_bool")]
    include_closed: Option<bool>,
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
                Ok(tasks::list(c, include_closed.unwrap_or_default(), true)?)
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

fn wake(ctx: &TurnContext) {
    if let Some(bg) = &ctx.background {
        bg.wake.notify_one();
    }
}

impl Tool for DelegateTask {
    fn name(&self) -> &'static str {
        "delegate_task"
    }

    fn description(&self) -> String {
        format!(
            "Start a thread for a task: a side conversation of its own, where another turn of \
             you works on it in the background (searching, comparing, drafting, working out \
             numbers) with the usual tools, but not this chat's. It doesn't see this chat: write \
             the instructions so they stand on their own. When its turn ends, a report comes \
             back here as a \"[System: ...]\" note: its last message only (never the whole \
             thread), why it stopped if it stopped short, the tools it used, its files and its \
             cost. Then you can message it (message_thread) or end it (end_thread), as you'd \
             manage someone working for you. One thread per task; at most {} thread turns a day. \
             For something quick, just do it here.",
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
            wake(ctx);
            Ok(json!({
                "started": task_id,
                "note": "Its thread is working on it; its report will come back here."
            }))
        })
    }

    fn main_only(&self) -> bool {
        true
    }
}

pub struct MessageThread;
pub struct EndThread;
pub struct GetThreadFiles;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct MessageArgs {
    #[serde(deserialize_with = "lenient::int")]
    task_id: i64,
    message: String,
}

impl Tool for MessageThread {
    fn name(&self) -> &'static str {
        "message_thread"
    }

    fn description(&self) -> String {
        "Send a message to a task's thread once its report is in: more work, an answer to its \
         question, a correction, or \"carry on\" when it stopped short (a limit, an error). It \
         runs as its next turn, with everything it did before, and reports back the same way."
            .into()
    }

    fn parameters(&self) -> serde_json::Value {
        json!({
            "type": "object",
            "properties": {
                "task_id": {"type": "integer"},
                "message": {"type": "string"}
            },
            "required": ["task_id", "message"]
        })
    }

    fn call<'a>(
        &'a self,
        ctx: &'a mut TurnContext,
        args: serde_json::Value,
    ) -> BoxFuture<'a, Result<serde_json::Value, ToolError>> {
        Box::pin(async move {
            let MessageArgs { task_id, message } = parse_args(args)?;
            with_chat(ctx.vaults.clone(), move |c| {
                tasks::message(c, task_id, &message, now())
            })
            .await?;
            wake(ctx);
            Ok(json!({
                "sent": task_id,
                "note": "Its thread is working on it; its report will come back here."
            }))
        })
    }

    fn main_only(&self) -> bool {
        true
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct TaskArgs {
    #[serde(deserialize_with = "lenient::int")]
    task_id: i64,
}

impl Tool for EndThread {
    fn name(&self) -> &'static str {
        "end_thread"
    }

    fn description(&self) -> String {
        "End a task's thread: when its work is done, or it's going nowhere. A turn it is in the \
         middle of stops, and what that turn was doing is lost (what it finished before stays). \
         The conversation stays for the user to read; the task's next delegate_task starts a \
         fresh thread. Bring over any files you need first (get_thread_files)."
            .into()
    }

    fn parameters(&self) -> serde_json::Value {
        json!({
            "type": "object",
            "properties": {"task_id": {"type": "integer"}},
            "required": ["task_id"]
        })
    }

    fn call<'a>(
        &'a self,
        ctx: &'a mut TurnContext,
        args: serde_json::Value,
    ) -> BoxFuture<'a, Result<serde_json::Value, ToolError>> {
        Box::pin(async move {
            let TaskArgs { task_id } = parse_args(args)?;
            let thread = with_chat(ctx.vaults.clone(), move |c| {
                tasks::end_thread(c, task_id, now())
            })
            .await?;
            let stopped = ctx.background.as_ref().is_some_and(|bg| bg.stop(task_id));
            Ok(json!({
                "ended": task_id,
                "conversation_id": thread,
                "stopped_a_turn": stopped,
            }))
        })
    }

    fn main_only(&self) -> bool {
        true
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct FilesArgs {
    #[serde(deserialize_with = "lenient::int")]
    task_id: i64,
    #[serde(default)]
    names: Option<Vec<String>>,
}

impl Tool for GetThreadFiles {
    fn name(&self) -> &'static str {
        "get_thread_files"
    }

    fn description(&self) -> String {
        "Bring files from a task's thread into this chat (all, or those named), to open with \
         read_file or use in Python here. A file with the same name as one here replaces it."
            .into()
    }

    fn parameters(&self) -> serde_json::Value {
        json!({
            "type": "object",
            "properties": {
                "task_id": {"type": "integer"},
                "names": {"type": "array", "items": {"type": "string"}}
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
            let FilesArgs { task_id, names } = parse_args(args)?;
            let (files, left_out) = with_chat(ctx.vaults.clone(), move |c| {
                tasks::thread_files(c, task_id, super::tools::WORKSPACE_MAX_BYTES)
            })
            .await?;
            let wanted = |name: &str| {
                names
                    .as_ref()
                    .is_none_or(|n| n.iter().any(|w| w.trim().rsplit('/').next() == Some(name)))
            };
            if let Some(n) = &names {
                let missing: Vec<&String> = n
                    .iter()
                    .filter(|w| {
                        let w = w.trim().rsplit('/').next().unwrap_or_default();
                        !files.iter().any(|f| f.name == w)
                    })
                    .collect();
                if !missing.is_empty() {
                    let have: Vec<&str> = files.iter().map(|f| f.name.as_str()).collect();
                    return Err(ToolError::InvalidArguments(format!(
                        "names: the thread has no {missing:?}; its files are: {}",
                        have.join(", ")
                    )));
                }
            }
            let mut brought = Vec::new();
            let mut too_big = Vec::new();
            for f in files.into_iter().filter(|f| wanted(&f.name)) {
                let name = f.name.clone();
                if ctx.workspace.put(f) {
                    brought.push(name);
                } else {
                    too_big.push(name);
                }
            }
            let mut out = json!({"brought": brought});
            if !too_big.is_empty() || !left_out.is_empty() {
                too_big.extend(left_out);
                out["left_out"] = json!(too_big);
                out["note"] = json!("Too large to bring in this turn.");
            }
            Ok(out)
        })
    }

    fn main_only(&self) -> bool {
        true
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn include_closed_is_understood_however_it_is_written() {
        for (args, want) in [
            (json!({}), None),
            (json!({"include_closed": null}), None),
            (json!({"include_closed": true}), Some(true)),
            (json!({"include_closed": "true"}), Some(true)),
        ] {
            let a: ListArgs = parse_args(args.clone()).unwrap_or_else(|e| panic!("{args}: {e}"));
            assert_eq!(a.include_closed, want, "{args}");
        }
    }
}
