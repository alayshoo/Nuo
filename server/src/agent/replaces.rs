//! `replaces`: how a proposing tool corrects a proposal that is still
//! waiting. The new one takes its place, so the user has one card to decide
//! on rather than one per attempt. The model names proposals by their
//! summary, as its own calls, the notes and the checkpoints all do.

use serde_json::{Value, json};

use super::tools::{ToolError, TurnContext};
use crate::{
    proposals::{self, Proposal},
    vault::Domain,
};

/// The `replaces` argument, for a tool's schema.
pub fn schema() -> Value {
    json!({
        "type": "array",
        "items": {"type": "string"},
        "description": "To correct a proposal of yours that is still waiting for the user: its \
                        summary, exactly. This one takes its place in the chat, so send \
                        everything it should do, not only what differs."
    })
}

/// The waiting proposals a new one takes the place of.
#[derive(Debug, Default)]
pub struct Replaces {
    /// Stored by earlier turns.
    ids: Vec<i64>,
    /// Made earlier in this turn: places in `TurnContext::proposals`, ascending.
    in_turn: Vec<usize>,
    pub summaries: Vec<String>,
    /// From earlier turns, still waiting and not replaced.
    others: Vec<String>,
}

fn same(a: &str, b: &str) -> bool {
    a.trim().to_lowercase() == b.trim().to_lowercase()
}

fn quoted(names: &[String]) -> String {
    let q: Vec<String> = names.iter().map(|s| format!("\"{s}\"")).collect();
    q.join(", ")
}

/// Finds the waiting proposals for `domain` that `names` call for: every one
/// with that summary. An error says which are waiting, if a name isn't.
pub async fn find(
    ctx: &TurnContext,
    domain: &'static str,
    names: &[String],
) -> Result<Replaces, ToolError> {
    let stored: Vec<Proposal> = match (ctx.conversation_id, ctx.vaults.clone()) {
        (Some(id), Some(vaults)) => tokio::task::spawn_blocking(move || {
            vaults.with_conn(Domain::Chat, |c| proposals::of_conversation(c, id))
        })
        .await
        .ok()
        .and_then(Result::ok)
        .ok_or_else(|| ToolError::Failed("your earlier proposals can't be read now".into()))?
        .into_iter()
        .filter(|p| p.domain == domain)
        .collect(),
        _ => Vec::new(),
    };
    // One this turn already replaced is no longer waiting.
    let waiting = |p: &&Proposal| {
        p.status == "pending" && !ctx.proposals.iter().any(|n| n.replaces.contains(&p.id))
    };
    let mine = || {
        let all = ctx.proposals.iter().enumerate();
        all.filter(|(_, p)| p.changes.domain() == domain)
    };
    let mut out = Replaces::default();
    for name in names {
        let ids: Vec<&Proposal> = stored
            .iter()
            .filter(waiting)
            .filter(|p| same(&p.summary, name))
            .collect();
        let in_turn: Vec<usize> = mine()
            .filter(|(_, p)| same(&p.summary, name))
            .map(|(i, _)| i)
            .collect();
        if ids.is_empty() && in_turn.is_empty() {
            let mut why = format!("replaces: no proposal \"{name}\" is waiting for the user.");
            if let Some(p) = stored
                .iter()
                .rev()
                .find(|p| p.status != "pending" && same(&p.summary, name))
            {
                why.push(' ');
                why.push_str(proposals::meaning(&p.status, p.auto));
            }
            let left: Vec<String> = stored
                .iter()
                .filter(waiting)
                .map(|p| p.summary.clone())
                .chain(mine().map(|(_, p)| p.summary.clone()))
                .collect();
            why.push_str(&if left.is_empty() {
                " None is waiting: leave replaces out, and propose from the data as it is.".into()
            } else {
                format!(" Waiting: {}.", quoted(&left))
            });
            return Err(ToolError::InvalidArguments(why));
        }
        let found = ids.iter().map(|p| &p.summary);
        let found = found.chain(in_turn.iter().map(|i| &ctx.proposals[*i].summary));
        for s in found {
            if !out.summaries.contains(s) {
                out.summaries.push(s.clone());
            }
        }
        out.ids.extend(ids.iter().map(|p| p.id));
        out.in_turn.extend(in_turn);
    }
    out.ids.sort_unstable();
    out.ids.dedup();
    out.in_turn.sort_unstable();
    out.in_turn.dedup();
    out.others = stored
        .iter()
        .filter(waiting)
        .filter(|p| !out.ids.contains(&p.id))
        .map(|p| p.summary.clone())
        .collect();
    Ok(out)
}

impl Replaces {
    /// Once the new proposal is known to be good: drops those made in this
    /// turn, and gives the stored ones it replaces, theirs included.
    pub fn settle(&mut self, ctx: &mut TurnContext) -> Vec<i64> {
        let mut ids = std::mem::take(&mut self.ids);
        for i in std::mem::take(&mut self.in_turn).into_iter().rev() {
            ids.extend(ctx.proposals.remove(i).replaces);
        }
        ids.sort_unstable();
        ids.dedup();
        ids
    }

    /// Says in a call's result what was replaced, or else what may have been meant to be.
    pub fn tell(&self, result: &mut Value) {
        if !self.summaries.is_empty() {
            result["replaces"] = json!(self.summaries);
        } else if !self.others.is_empty() {
            result["also_waiting"] = format!(
                "{}. If this corrects one of them, the user now has both: call again with the \
                 whole proposal and replaces naming the old one and this one.",
                quoted(&self.others)
            )
            .into();
        }
    }
}
