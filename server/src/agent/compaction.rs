//! The summary a compaction keeps of a long conversation's start (see
//! `crate::compaction`), written by the compaction model under fixed
//! headings. A summary that is cut off, empty or not under the headings is
//! refused: the conversation stays as it is, and the next turn tries again.

use std::time::Duration;

use super::Agent;
use crate::{
    compaction::Summary,
    gateway::{ChatRequest, GatewayError, Message, Reasoning},
};

/// The system prompt of every summary request (`prompts/compactionPrompt.md`).
pub const COMPACTION_INSTRUCTIONS: &str = include_str!("prompts/compactionPrompt.md");

/// The first heading the summary starts with.
const FIRST_HEADING: &str = "## What the user wants";
/// Room for a long summary (about 4,500 words), and more to think first
/// with a reasoning level set.
const MAX_TOKENS: u32 = 6_000;
const MAX_TOKENS_REASONING: u32 = 16_000;
const TIMEOUT: Duration = Duration::from_secs(240);

#[derive(Debug, thiserror::Error)]
pub enum CompactionError {
    #[error(transparent)]
    Model(#[from] GatewayError),
    #[error("timed out")]
    Timeout,
    /// It answered, but not with a usable summary; its cost still counts.
    #[error("unusable summary: {0}")]
    Unusable(&'static str),
}

impl Agent {
    /// The skills this agent's model can load, with their instructions as
    /// `load_skill` gives them.
    pub fn skill_instructions(&self) -> Vec<(String, String)> {
        self.skills
            .iter()
            .map(|s| {
                (
                    s.name.to_string(),
                    s.instructions.replace("{{currency}}", &self.cfg.currency),
                )
            })
            .collect()
    }

    /// A summary of `transcript` (the messages to fold in), updating
    /// `previous` when there is one.
    pub async fn summarize(
        &self,
        previous: Option<&str>,
        transcript: &str,
    ) -> Result<Summary, CompactionError> {
        let thinking = !matches!(
            self.cfg.compaction_reasoning.as_deref(),
            None | Some("none")
        );
        let input = match previous {
            Some(p) => format!(
                "PREVIOUS SUMMARY:\n\n{}\n\nMESSAGES SINCE:\n\n{transcript}",
                p.trim()
            ),
            None => format!("MESSAGES:\n\n{transcript}"),
        };
        let model = self.compaction_model_id().to_string();
        let request = ChatRequest {
            model: model.clone(),
            messages: vec![
                Message::system(COMPACTION_INSTRUCTIONS),
                Message::user(input),
            ],
            tools: vec![],
            max_tokens: Some(if thinking {
                MAX_TOKENS_REASONING
            } else {
                MAX_TOKENS
            }),
            // Some providers refuse a temperature while the model thinks.
            temperature: (!thinking).then_some(0.2),
            reasoning: Reasoning::effort(self.cfg.compaction_reasoning.as_deref()),
            plugins: Vec::new(),
            cache_control: None,
        };
        let response = tokio::time::timeout(TIMEOUT, self.model.chat(&request))
            .await
            .map_err(|_| CompactionError::Timeout)??;
        let usage = response.usage.clone().unwrap_or_default();
        let choice = response.choices.into_iter().next();
        if choice
            .as_ref()
            .and_then(|c| c.finish_reason.as_deref())
            .is_some_and(|r| r.eq_ignore_ascii_case("length"))
        {
            log_cost(&usage);
            return Err(CompactionError::Unusable("cut off at the token limit"));
        }
        let text = choice.and_then(|c| c.message.content).unwrap_or_default();
        // Anything before the first heading is preamble ("Here is the
        // summary:"); without the heading, it is no summary (a refusal).
        let Some(start) = text.find(FIRST_HEADING) else {
            log_cost(&usage);
            return Err(CompactionError::Unusable("not under the headings"));
        };
        let text = text[start..].trim().to_string();
        Ok(Summary {
            text,
            model,
            prompt_tokens: usage.prompt_tokens,
            completion_tokens: usage.completion_tokens,
            cost_usd: usage.cost.unwrap_or(0.0),
        })
    }
}

fn log_cost(usage: &crate::gateway::Usage) {
    tracing::warn!(
        prompt_tokens = usage.prompt_tokens,
        completion_tokens = usage.completion_tokens,
        cost = usage.cost,
        "compaction summary refused; its usage is not stored"
    );
}

#[cfg(test)]
mod tests {
    use std::sync::{Arc, Mutex};

    use super::*;
    use crate::{
        agent::{AgentConfig, ChatModel, tools::BoxFuture, tools::Registry},
        gateway::ChatResponse,
    };

    struct Once {
        reply: serde_json::Value,
        seen: Mutex<Vec<ChatRequest>>,
    }

    impl ChatModel for Once {
        fn chat<'a>(
            &'a self,
            req: &'a ChatRequest,
        ) -> BoxFuture<'a, Result<ChatResponse, GatewayError>> {
            self.seen.lock().unwrap().push(req.clone());
            let reply = self.reply.clone();
            Box::pin(async move { Ok(serde_json::from_value(reply).unwrap()) })
        }
    }

    fn agent(content: &str, finish: &str, cfg: AgentConfig) -> (Agent, Arc<Once>) {
        let model = Arc::new(Once {
            reply: serde_json::json!({"model": "m", "choices": [{"message": {"role": "assistant",
                "content": content}, "finish_reason": finish}],
                "usage": {"prompt_tokens": 100, "completion_tokens": 20, "cost": 0.002}}),
            seen: Mutex::new(Vec::new()),
        });
        (
            Agent::new(model.clone(), "p/chat".into(), Registry::new(), cfg),
            model,
        )
    }

    #[tokio::test]
    async fn a_summary_starts_at_its_first_heading_on_the_compaction_model() {
        let (a, model) = agent(
            "Here is the summary:\n\n## What the user wants\n- A trip.\n",
            "stop",
            AgentConfig {
                compaction_model: Some("p/cheap".into()),
                compaction_reasoning: Some("low".into()),
                ..AgentConfig::default()
            },
        );
        let s = a
            .summarize(Some("## What the user wants\n- Old."), "USER:\nhi")
            .await
            .unwrap();
        assert_eq!(s.text, "## What the user wants\n- A trip.");
        assert_eq!(
            (s.model.as_str(), s.prompt_tokens, s.cost_usd),
            ("p/cheap", 100, 0.002)
        );
        let seen = model.seen.lock().unwrap();
        assert_eq!(seen[0].model, "p/cheap");
        assert_eq!(seen[0].temperature, None, "no temperature while thinking");
        assert_eq!(seen[0].max_tokens, Some(MAX_TOKENS_REASONING));
        let input = seen[0].messages[1].content.as_deref().unwrap();
        assert!(
            input.starts_with("PREVIOUS SUMMARY:\n\n## What the user wants\n- Old."),
            "{input}"
        );
        assert!(input.ends_with("MESSAGES SINCE:\n\nUSER:\nhi"), "{input}");
    }

    #[tokio::test]
    async fn cut_off_or_headless_answers_are_refused() {
        let (a, _) = agent(
            "## What the user wants\n- A tr",
            "length",
            AgentConfig::default(),
        );
        assert!(matches!(
            a.summarize(None, "x").await,
            Err(CompactionError::Unusable(_))
        ));
        let (a, _) = agent("I can't help with that.", "stop", AgentConfig::default());
        assert!(matches!(
            a.summarize(None, "x").await,
            Err(CompactionError::Unusable(_))
        ));
        // Without a compaction or title model, the chat model summarizes.
        let (a, model) = agent(
            "## What the user wants\nNone.",
            "stop",
            AgentConfig::default(),
        );
        a.summarize(None, "x").await.unwrap();
        assert_eq!(model.seen.lock().unwrap()[0].model, "p/chat");
    }
}
