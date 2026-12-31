//! Memory tools (doc 04): the model reads and changes its memories without
//! asking; every change is a version the user can see and undo.

use std::sync::Arc;

use serde::Deserialize;

use super::lenient;
use serde_json::json;

use super::tools::{BoxFuture, Tool, ToolError, TurnContext, parse_args};
use crate::{
    memory::{self, Author, By, Edit, MemoryError},
    notes::{self, Seen},
    vault::{Domain, VaultError, Vaults},
};

pub struct ReadMemory;
pub struct WriteMemory;
pub struct DeleteMemory;

/// Register all three.
pub fn register(tools: &mut super::tools::Registry) {
    tools.register(Arc::new(ReadMemory));
    tools.register(Arc::new(WriteMemory));
    tools.register(Arc::new(DeleteMemory));
}

fn unavailable() -> ToolError {
    ToolError::Failed("memory isn't available right now".into())
}

/// Run against the chat vault, where memories live.
async fn with_chat<R: Send + 'static>(
    vaults: Option<Arc<Vaults>>,
    f: impl FnOnce(&rusqlite::Connection) -> Result<R, MemoryError> + Send + 'static,
) -> Result<R, ToolError> {
    let vaults = vaults.ok_or_else(unavailable)?;
    tokio::task::spawn_blocking(move || {
        vaults.with_conn_try(Domain::Chat, |c| Ok::<_, VaultError>(f(c)))
    })
    .await
    .map_err(|_| unavailable())?
    .map_err(|e| match e {
        VaultError::Locked => unavailable(),
        e => {
            tracing::error!(error = %e, "memory");
            unavailable()
        }
    })?
    .map_err(|e| match e {
        MemoryError::Invalid(why) => ToolError::InvalidArguments(why),
        MemoryError::NotFound => ToolError::Failed("there is no memory with that id".into()),
        MemoryError::Db(e) => {
            tracing::error!(error = %e, "memory");
            unavailable()
        }
    })
}

fn by(ctx: &TurnContext) -> By {
    By {
        author: Author::Agent,
        conversation_id: ctx.conversation_id,
        reach: ctx.kind.reach(),
    }
}

fn now() -> i64 {
    chrono::Utc::now().timestamp_millis()
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct IdArgs {
    #[serde(deserialize_with = "lenient::int")]
    id: i64,
}

impl Tool for ReadMemory {
    fn name(&self) -> &'static str {
        "read_memory"
    }

    fn description(&self) -> String {
        "Read one of your memories in full, by the id the system prompt lists it under.".into()
    }

    fn parameters(&self) -> serde_json::Value {
        json!({
            "type": "object",
            "properties": {"id": {"type": "integer"}},
            "required": ["id"],
            "additionalProperties": false
        })
    }

    fn call<'a>(
        &'a self,
        ctx: &'a mut TurnContext,
        args: serde_json::Value,
    ) -> BoxFuture<'a, Result<serde_json::Value, ToolError>> {
        Box::pin(async move {
            let IdArgs { id } = parse_args(args)?;
            let reach = ctx.kind.reach();
            let m = with_chat(ctx.vaults.clone(), move |c| {
                memory::get_live(c, id, reach)?.ok_or(MemoryError::NotFound)
            })
            .await?;
            ctx.seen.push(Seen::Read {
                id: m.id,
                summary: m.summary.clone(),
                text: notes::digest(&m.text),
            });
            Ok(json!({"id": m.id, "summary": m.summary, "pinned": m.pinned, "text": m.text}))
        })
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct WriteArgs {
    #[serde(default, deserialize_with = "lenient::opt_int")]
    id: Option<i64>,
    #[serde(default, deserialize_with = "lenient::opt_text")]
    text: Option<String>,
    #[serde(default, deserialize_with = "lenient::opt_text")]
    summary: Option<String>,
    #[serde(default, deserialize_with = "lenient::opt_bool")]
    pinned: Option<bool>,
}

impl Tool for WriteMemory {
    fn name(&self) -> &'static str {
        "write_memory"
    }

    fn description(&self) -> String {
        format!(
            "Save a memory that lasts across conversations, or change one: what helps you know the \
             user. Something for them to look back at (a list, an idea, a code) goes in their notes \
             (the notes skill), and something to do, in their calendar (the calendar skill). Without id it creates \
             a memory (text and summary required); with id it replaces the fields you give (read \
             the memory first, and send the whole new text). text: up to {} characters. summary: \
             one line of up to {} characters saying what the memory holds and when it is useful; \
             only summaries are shown in later conversations. pinned: show the full text in every \
             conversation (only for a short profile). The user sees every change.",
            memory::MAX_TEXT_CHARS,
            memory::MAX_SUMMARY_CHARS
        )
    }

    fn parameters(&self) -> serde_json::Value {
        json!({
            "type": "object",
            "properties": {
                "id": {"type": "integer", "description": "The memory to change; leave out to create one."},
                "text": {"type": "string"},
                "summary": {"type": "string"},
                "pinned": {"type": "boolean"}
            },
            "additionalProperties": false
        })
    }

    fn call<'a>(
        &'a self,
        ctx: &'a mut TurnContext,
        args: serde_json::Value,
    ) -> BoxFuture<'a, Result<serde_json::Value, ToolError>> {
        Box::pin(async move {
            let a: WriteArgs = parse_args(args)?;
            if a.id.is_some() && a.text.is_none() && a.summary.is_none() && a.pinned.is_none() {
                return Err(ToolError::InvalidArguments("nothing to change".into()));
            }
            let by = by(ctx);
            let sent_text = a.text.is_some();
            let (m, version) = with_chat(ctx.vaults.clone(), move |c| {
                memory::write(
                    c,
                    a.id,
                    Edit {
                        text: a.text,
                        summary: a.summary,
                        pinned: a.pinned,
                        computers: None,
                    },
                    by,
                    now(),
                )
            })
            .await?;
            ctx.memory_versions.push(version);
            ctx.seen.push(Seen::Wrote {
                id: m.id,
                summary: m.summary.clone(),
                text: sent_text.then(|| notes::digest(&m.text)),
            });
            Ok(json!({"saved": m.id, "summary": m.summary, "pinned": m.pinned}))
        })
    }
}

impl Tool for DeleteMemory {
    fn name(&self) -> &'static str {
        "delete_memory"
    }

    fn description(&self) -> String {
        "Delete a memory that is wrong or no longer useful. The user can bring it back.".into()
    }

    fn parameters(&self) -> serde_json::Value {
        json!({
            "type": "object",
            "properties": {"id": {"type": "integer"}},
            "required": ["id"],
            "additionalProperties": false
        })
    }

    fn call<'a>(
        &'a self,
        ctx: &'a mut TurnContext,
        args: serde_json::Value,
    ) -> BoxFuture<'a, Result<serde_json::Value, ToolError>> {
        Box::pin(async move {
            let IdArgs { id } = parse_args(args)?;
            let by = by(ctx);
            let version = with_chat(ctx.vaults.clone(), move |c| {
                memory::delete(c, id, by, now())
            })
            .await?;
            ctx.memory_versions.push(version);
            ctx.seen.push(Seen::Deleted { id });
            Ok(json!({"deleted": id}))
        })
    }
}
