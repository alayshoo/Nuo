//! `notify_user`: a notification on the user's phone (see
//! `crate::notifications`), offered only in the main chat.

use std::sync::Arc;

use serde::Deserialize;
use serde_json::json;

use super::tools::{BoxFuture, Tool, ToolError, TurnContext, parse_args};
use crate::{
    notifications::{self, NotifyError},
    vault::{Domain, VaultError},
};

pub const NAME: &str = "notify_user";

pub struct NotifyUser;

pub fn register(tools: &mut super::tools::Registry) {
    tools.register(Arc::new(NotifyUser));
}

fn unavailable() -> ToolError {
    ToolError::Failed("notifications aren't available right now".into())
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Args {
    title: String,
    #[serde(default)]
    body: String,
}

impl Tool for NotifyUser {
    fn name(&self) -> &'static str {
        NAME
    }

    fn description(&self) -> String {
        format!(
            "Send a notification to the user's phone, pointing them to this chat. Only for what \
             they'd want to know now, while away: what a check found that they asked to hear \
             about, a task's result, something time-sensitive. Not for what you're telling them \
             while they're chatting, and not for a check that found nothing. Keep it short: a \
             title (at most {} characters) and an optional line or two; the details go in your \
             reply. At most {} an hour.",
            notifications::MAX_TITLE_CHARS,
            notifications::MAX_PER_HOUR
        )
    }

    fn parameters(&self) -> serde_json::Value {
        json!({
            "type": "object",
            "properties": {
                "title": {"type": "string"},
                "body": {"type": "string"}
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
            let Args { title, body } = parse_args(args)?;
            let vaults = ctx.vaults.clone().ok_or_else(unavailable)?;
            let conversation = ctx.conversation_id;
            let now = chrono::Utc::now().timestamp_millis();
            let sent = tokio::task::spawn_blocking(move || {
                vaults.with_conn_try(Domain::Chat, |c| {
                    Ok::<_, VaultError>(notifications::send(c, conversation, &title, &body, now))
                })
            })
            .await
            .map_err(|_| unavailable())?
            .map_err(|_| unavailable())?
            .map_err(|e| match e {
                NotifyError::Invalid(why) => ToolError::InvalidArguments(why),
                NotifyError::TooMany(why) => ToolError::Failed(why),
                NotifyError::Db(e) => {
                    tracing::error!(error = %e, "notify_user");
                    unavailable()
                }
            })?;
            // Pushed to the phone in the background: the turn doesn't wait on Firebase.
            if let (Some(push), Some(vaults)) = (ctx.push.clone(), ctx.vaults.clone()) {
                tokio::spawn(async move { push.flush(&vaults).await });
            }
            Ok(json!({"sent": sent.id}))
        })
    }

    fn main_only(&self) -> bool {
        true
    }
}
