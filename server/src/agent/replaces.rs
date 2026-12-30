//! `replaces`: how a proposing tool corrects a proposal that is still
//! waiting. The new one takes its place, so the user has one card to decide
//! on rather than one per attempt. The model names proposals by their id,
//! which its own calls' results, the notes and the checkpoints all give.

use serde_json::{Value, json};

use super::tools::{ToolError, TurnContext};
use crate::{
    proposals::{self, Proposal},
    vault::Domain,
};

/// When to use it, for the end of a tool's description. Said here and in
/// [`schema`] only, not in the skills or the system prompt: tool definitions
/// go with every request once their skill is loaded, so conversations that
/// loaded it before have this too.
pub const WHEN: &str = " When the user wants something different in a proposal still waiting for \
    them, or you find a mistake in it, call this again with replaces: never leave them two \
    versions to choose from. A correction always waits for approval, whatever its size. Once \
    they decided on it, propose anew, without replaces.";

/// The `replaces` argument, for a tool's schema.
pub fn schema() -> Value {
    json!({
        "type": "array",
        "items": {"type": "integer"},
        "description": "To correct a proposal of yours that is still waiting for the user: its \
                        id (proposal in its call's result). This one takes its place in the \
                        chat, so send everything it should do, not only what differs."
    })
}

/// The waiting proposals a new one takes the place of.
#[derive(Debug, Default)]
pub struct Replaces {
    /// All of them, as the model named them.
    ids: Vec<i64>,
    /// From earlier turns, still waiting and not replaced: `12 "Add rent"`.
    others: Vec<String>,
}

fn listed(id: i64, summary: &str) -> String {
    format!("{id} \"{summary}\"")
}

fn failed() -> ToolError {
    ToolError::Failed("your proposals can't be read now".into())
}

/// Checks that the proposals `ids` for `domain` are waiting. If one isn't,
/// the error says what became of it, and which are.
pub async fn find(
    ctx: &TurnContext,
    domain: &'static str,
    ids: Vec<i64>,
) -> Result<Replaces, ToolError> {
    let stored: Vec<Proposal> = match (ctx.conversation_id, ctx.vaults.clone()) {
        (Some(id), Some(vaults)) => tokio::task::spawn_blocking(move || {
            vaults.with_conn(Domain::Chat, |c| proposals::of_conversation(c, id))
        })
        .await
        .ok()
        .and_then(Result::ok)
        .ok_or_else(failed)?
        .into_iter()
        .filter(|p| p.domain == domain)
        .collect(),
        _ => Vec::new(),
    };
    // One this turn already replaced is no longer waiting.
    let earlier: Vec<&Proposal> = stored
        .iter()
        .filter(|p| p.status == "pending")
        .filter(|p| !ctx.proposals.iter().any(|n| n.replaces.contains(&p.id)))
        .collect();
    let in_turn = || {
        let all = ctx.proposals.iter();
        all.filter(|p| p.changes.domain() == domain)
    };
    for id in &ids {
        if earlier.iter().any(|p| p.id == *id) || in_turn().any(|p| p.id == *id) {
            continue;
        }
        let mut why = format!("replaces: proposal {id} isn't waiting for the user.");
        if let Some(p) = stored.iter().find(|p| p.id == *id && p.status != "pending") {
            why.push(' ');
            why.push_str(proposals::meaning(&p.status, p.auto));
        }
        let left: Vec<String> = earlier
            .iter()
            .map(|p| listed(p.id, &p.summary))
            .chain(in_turn().map(|p| listed(p.id, &p.summary)))
            .collect();
        why.push_str(&if left.is_empty() {
            " None is waiting: leave replaces out, and propose from the data as it is.".into()
        } else {
            format!(" Waiting: {}.", left.join(", "))
        });
        return Err(ToolError::InvalidArguments(why));
    }
    let others = earlier
        .iter()
        .filter(|p| !ids.contains(&p.id))
        .map(|p| listed(p.id, &p.summary))
        .collect();
    Ok(Replaces { ids, others })
}

/// An id for a proposal being made, which it is stored with as the turn ends.
pub async fn reserve_id(ctx: &TurnContext) -> Result<i64, ToolError> {
    let vaults = ctx.vaults.clone().ok_or_else(failed)?;
    tokio::task::spawn_blocking(move || vaults.with_conn(Domain::Chat, proposals::reserve_id))
        .await
        .map_err(|_| failed())?
        .map_err(|e| {
            tracing::error!(error = %e, "reserving a proposal's id");
            failed()
        })
}

impl Replaces {
    /// This turn's proposal `id` is replaced too, whether or not it was named.
    pub fn also(&mut self, id: i64) {
        if !self.ids.contains(&id) {
            self.ids.push(id);
        }
    }

    /// Once the new proposal is known to be good: drops those made in this
    /// turn, and gives the stored ones it replaces, theirs included.
    pub fn settle(&self, ctx: &mut TurnContext) -> Vec<i64> {
        let mut stored = self.ids.clone();
        ctx.proposals.retain(|p| {
            let dropped = self.ids.contains(&p.id);
            if dropped {
                stored.retain(|id| *id != p.id);
                stored.extend(&p.replaces);
            }
            !dropped
        });
        stored.sort_unstable();
        stored.dedup();
        stored
    }

    /// Says in the result of the call that made proposal `id` what it
    /// replaced, or else what it may have been meant to.
    pub fn tell(&self, id: i64, result: &mut Value) {
        if !self.ids.is_empty() {
            result["replaces"] = json!(self.ids);
        } else if let Some(other) = self.others.first() {
            let other = other.split(' ').next().unwrap_or_default();
            result["also_waiting"] = format!(
                "{}. If this corrects one of them, the user now has both: call again with the \
                 whole proposal and both ids, as in \"replaces\": [{other}, {id}].",
                self.others.join(", ")
            )
            .into();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::agent::{calendar_tools, finance_tools, notes_tools, tools::Tool};

    /// It is explained nowhere else.
    #[test]
    fn every_proposing_tool_says_how_to_correct_a_proposal() {
        let tools: [&dyn Tool; 3] = [
            &finance_tools::ProposeChanges,
            &calendar_tools::ProposeCalendarChanges,
            &notes_tools::ProposeNoteChanges,
        ];
        for t in tools {
            assert!(t.description().ends_with(WHEN), "{}", t.name());
            assert_eq!(t.parameters()["properties"]["replaces"], schema());
        }
    }
}
