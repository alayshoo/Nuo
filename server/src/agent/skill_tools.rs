//! Tools for the user's skills (see `user_skills`): the model writes down
//! how this user wants a task done, and loads it with `load_skill` next
//! time. Every change is a version the user can see and undo.

use std::sync::Arc;

use serde::Deserialize;
use serde_json::json;

use super::lenient;
use super::tools::{BoxFuture, Tool, ToolError, TurnContext, parse_args};
use crate::{
    memory::{Author, By, Reach},
    notes::{self, Seen},
    user_skills::{self, Edit, SkillError, UserSkill},
    vault::{Domain, VaultError, Vaults},
};

pub struct WriteSkill;
pub struct DeleteSkill;

pub const WRITE: &str = "write_skill";

/// Register both.
pub fn register(tools: &mut super::tools::Registry) {
    tools.register(Arc::new(WriteSkill));
    tools.register(Arc::new(DeleteSkill));
}

/// Names the user's skills can't take: Nuo's own skills, every one the
/// server knows, so that `load_skill` by name is never ambiguous.
pub fn reserved() -> Vec<&'static str> {
    super::skills::catalog().iter().map(|s| s.name).collect()
}

fn unavailable() -> ToolError {
    ToolError::Failed("skills aren't available right now".into())
}

/// Run against the chat vault, where the user's skills live.
pub(super) async fn with_chat<R: Send + 'static>(
    vaults: Option<Arc<Vaults>>,
    f: impl FnOnce(&rusqlite::Connection) -> Result<R, SkillError> + Send + 'static,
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
            tracing::error!(error = %e, "skills");
            unavailable()
        }
    })?
    .map_err(|e| match e {
        SkillError::Invalid(why) => ToolError::InvalidArguments(why),
        SkillError::NotFound => ToolError::Failed("there is no skill with that name".into()),
        SkillError::Db(e) => {
            tracing::error!(error = %e, "skills");
            unavailable()
        }
    })
}

/// The user's live skill named `name`, if there is one within `reach`, and
/// the names of all there.
pub(super) async fn find(
    vaults: Option<Arc<Vaults>>,
    name: String,
    reach: Reach,
) -> Result<(Option<UserSkill>, Vec<String>), ToolError> {
    with_chat(vaults, move |c| {
        let all = user_skills::list_in(c, reach)?;
        let names = all.iter().map(|s| s.name.clone()).collect();
        Ok((all.into_iter().find(|s| s.name == name), names))
    })
    .await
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
struct WriteArgs {
    name: String,
    #[serde(default, deserialize_with = "lenient::opt_text")]
    new_name: Option<String>,
    #[serde(default, deserialize_with = "lenient::opt_text")]
    description: Option<String>,
    #[serde(default, deserialize_with = "lenient::opt_text")]
    instructions: Option<String>,
}

impl Tool for WriteSkill {
    fn name(&self) -> &'static str {
        WRITE
    }

    fn description(&self) -> String {
        format!(
            "Write down how this user wants a task done, as a skill you load with load_skill the \
             next time the task comes up, in any conversation; or change one of their skills. With \
             a new name it creates the skill (description and instructions required); with the \
             name of one of their skills it replaces the fields you give (load it first, and send \
             the whole new instructions). name: lowercase words joined by _. description: one line \
             of up to {} characters saying when to use it, starting \"Use when\"; it is all later \
             conversations see until they load the skill. instructions: up to {} characters, the \
             steps and the user's choices, written to your future self. The user sees every change.",
            user_skills::MAX_DESCRIPTION_CHARS,
            user_skills::MAX_INSTRUCTIONS_CHARS
        )
    }

    fn parameters(&self) -> serde_json::Value {
        json!({
            "type": "object",
            "properties": {
                "name": {"type": "string", "description": "The skill to create or change."},
                "new_name": {"type": "string", "description": "To rename an existing skill."},
                "description": {"type": "string"},
                "instructions": {"type": "string"}
            },
            "required": ["name"],
            "additionalProperties": false
        })
    }

    fn call<'a>(
        &'a self,
        ctx: &'a mut TurnContext,
        args: serde_json::Value,
    ) -> BoxFuture<'a, Result<serde_json::Value, ToolError>> {
        Box::pin(async move {
            let mut a: WriteArgs = parse_args(args)?;
            // Models send "" for "unchanged".
            for f in [&mut a.new_name, &mut a.description, &mut a.instructions] {
                if f.as_deref().is_some_and(|t| t.trim().is_empty()) {
                    *f = None;
                }
            }
            // Names are lowercase: a skill asked for as "Monthly_Review" is monthly_review.
            let name = a.name.trim().to_lowercase();
            a.new_name = a.new_name.map(|n| n.trim().to_lowercase());
            let by = by(ctx);
            let sent = a.instructions.is_some();
            let ((s, created), version) = with_chat(ctx.vaults.clone(), move |c| {
                let current = user_skills::by_name(c, &name)?.filter(|s| by.reach.has(s.computers));
                if current.is_some()
                    && a.new_name.is_none()
                    && a.description.is_none()
                    && a.instructions.is_none()
                {
                    return Err(SkillError::Invalid("nothing to change".into()));
                }
                if current.is_none() && a.new_name.is_some() {
                    return Err(SkillError::Invalid(format!(
                        "there is no skill {name:?} to rename: leave out new_name to create it"
                    )));
                }
                let created = current.is_none();
                let (s, v) = user_skills::write(
                    c,
                    current.map(|s| s.id),
                    Edit {
                        // The name only when it changes: one a newer Nuo
                        // took for its own skill can still be updated.
                        name: if created { Some(name) } else { a.new_name },
                        description: a.description,
                        instructions: a.instructions,
                        computers: None,
                    },
                    &reserved(),
                    by,
                    now(),
                )?;
                Ok(((s, created), v))
            })
            .await?;
            ctx.skill_versions.push(version);
            ctx.seen.push(Seen::SkillWrote {
                id: s.id,
                name: s.name.clone(),
                description: s.description.clone(),
                instructions: sent.then(|| notes::digest(&s.instructions)),
            });
            let mut out = json!({"description": s.description});
            out[if created { "created" } else { "saved" }] = s.name.into();
            Ok(out)
        })
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct NameArgs {
    name: String,
}

impl Tool for DeleteSkill {
    fn name(&self) -> &'static str {
        "delete_skill"
    }

    fn description(&self) -> String {
        "Delete one of the user's skills that is wrong or no longer wanted. The user can bring it back."
            .into()
    }

    fn parameters(&self) -> serde_json::Value {
        json!({
            "type": "object",
            "properties": {"name": {"type": "string"}},
            "required": ["name"],
            "additionalProperties": false
        })
    }

    fn call<'a>(
        &'a self,
        ctx: &'a mut TurnContext,
        args: serde_json::Value,
    ) -> BoxFuture<'a, Result<serde_json::Value, ToolError>> {
        Box::pin(async move {
            let NameArgs { name } = parse_args(args)?;
            let name = name.trim().to_lowercase();
            let by = by(ctx);
            let deleted = name.clone();
            let (id, version) = with_chat(ctx.vaults.clone(), move |c| {
                let s = user_skills::by_name(c, &name)?.ok_or(SkillError::NotFound)?;
                Ok((s.id, user_skills::delete(c, s.id, by, now())?))
            })
            .await?;
            ctx.skill_versions.push(version);
            ctx.seen.push(Seen::SkillDeleted { id });
            Ok(json!({"deleted": deleted}))
        })
    }
}
