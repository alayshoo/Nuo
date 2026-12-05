//! Conversation titles, written by a model from the first message.
//!
//! The title call runs alongside the conversation's first turn, so it adds
//! no wait. It goes through the same gateway (ZDR enforced). If it fails or
//! returns nothing usable, the caller falls back to the message's first line.

use std::time::Duration;

use super::Agent;
use crate::gateway::{ChatRequest, Message, Usage};

/// The system prompt of every title request.
pub const TITLE_INSTRUCTIONS: &str = "You name conversations. Reply with a short title, \
at most six words, for a conversation that starts with the user's message. Use the \
message's language. Reply with the title only: no quotes, no trailing punctuation, \
no explanation.";

/// Only the start of a long first message is needed to name it.
const MAX_INPUT_CHARS: usize = 2000;
/// Room for a few words, plus some for models that think before answering.
const MAX_TOKENS: u32 = 200;
const TIMEOUT: Duration = Duration::from_secs(30);
pub const MAX_TITLE_CHARS: usize = 80;

#[derive(Debug)]
pub struct Title {
    /// None when the answer had nothing usable.
    pub text: Option<String>,
    /// What the call cost, to count with the turn.
    pub usage: Option<Usage>,
}

impl Agent {
    /// A title for a conversation starting with `first_message`. None
    /// (logged) when the call fails; `text` None when it answered with
    /// nothing usable (its cost still counts).
    pub async fn title(&self, first_message: &str) -> Option<Title> {
        let input: String = first_message.chars().take(MAX_INPUT_CHARS).collect();
        let request = ChatRequest {
            model: self
                .cfg
                .title_model
                .clone()
                .unwrap_or_else(|| self.model_id.clone()),
            messages: vec![Message::system(TITLE_INSTRUCTIONS), Message::user(input)],
            tools: vec![],
            max_tokens: Some(MAX_TOKENS),
            temperature: Some(0.2),
        };
        let response = match tokio::time::timeout(TIMEOUT, self.model.chat(&request)).await {
            Ok(Ok(r)) => r,
            Ok(Err(e)) => {
                tracing::warn!(error = %e, "title call failed");
                return None;
            }
            Err(_) => {
                tracing::warn!("title call timed out");
                return None;
            }
        };
        let text = response
            .choices
            .first()
            .and_then(|c| c.message.content.as_deref())
            .and_then(clean);
        if text.is_none() {
            tracing::warn!("title call returned no usable title");
        }
        Some(Title {
            text,
            usage: response.usage,
        })
    }
}

/// First non-empty line, without quotes, markdown or a "Title:" label,
/// trailing punctuation removed, cut to [`MAX_TITLE_CHARS`].
fn clean(raw: &str) -> Option<String> {
    let line = raw.lines().map(str::trim).find(|l| !l.is_empty())?;
    let line = line.trim_start_matches(['#', '*', '_', ' ']);
    let line = match line.split_once(':') {
        Some((label, rest)) if label.trim().eq_ignore_ascii_case("title") => rest,
        _ => line,
    };
    let quotes = ['"', '\'', '“', '”', '‘', '’', '«', '»', '`', '*', '_'];
    let line = line
        .trim()
        .trim_matches(&quotes[..])
        .trim()
        .trim_end_matches(['.', '!', '?', ':', ';', ','])
        .trim();
    if line.is_empty() {
        return None;
    }
    Some(match line.char_indices().nth(MAX_TITLE_CHARS) {
        Some((cut, _)) => format!("{}…", line[..cut].trim_end()),
        None => line.to_string(),
    })
}

#[cfg(test)]
mod tests {
    use std::sync::{Arc, Mutex};

    use super::*;
    use crate::{
        agent::{
            AgentConfig, ChatModel,
            tools::{BoxFuture, Registry},
        },
        gateway::{ChatResponse, GatewayError},
    };

    struct Fake(Mutex<Vec<ChatRequest>>);

    impl ChatModel for Fake {
        fn chat<'a>(
            &'a self,
            req: &'a ChatRequest,
        ) -> BoxFuture<'a, Result<ChatResponse, GatewayError>> {
            self.0.lock().unwrap().push(req.clone());
            Box::pin(async {
                Ok(serde_json::from_value(serde_json::json!({
                    "model": "small",
                    "choices": [{"message": {"role": "assistant", "content": "Title: Rent increase."}}],
                    "usage": {"prompt_tokens": 40, "completion_tokens": 4, "cost": 0.0001}
                }))
                .unwrap())
            })
        }
    }

    #[tokio::test]
    async fn asks_the_title_model_about_the_start_of_the_message() {
        let fake = Arc::new(Fake(Mutex::default()));
        let agent = Agent::new(
            fake.clone(),
            "big".into(),
            Registry::new(),
            AgentConfig {
                title_model: Some("small".into()),
                ..AgentConfig::default()
            },
        );
        let long = format!("My rent went up {}", "a".repeat(5000));
        let t = agent.title(&long).await.unwrap();
        assert_eq!(t.text.as_deref(), Some("Rent increase"));
        assert_eq!(t.usage.unwrap().completion_tokens, 4);

        let seen = fake.0.lock().unwrap();
        assert_eq!(seen[0].model, "small");
        assert_eq!(
            seen[0].messages[0].content.as_deref(),
            Some(TITLE_INSTRUCTIONS)
        );
        assert_eq!(
            seen[0].messages[1]
                .content
                .as_ref()
                .unwrap()
                .chars()
                .count(),
            MAX_INPUT_CHARS
        );
        assert!(seen[0].tools.is_empty());
    }

    #[test]
    fn cleans_what_models_actually_send() {
        assert_eq!(
            clean("Monthly spending review").as_deref(),
            Some("Monthly spending review")
        );
        assert_eq!(
            clean("\"Monthly spending review.\"").as_deref(),
            Some("Monthly spending review")
        );
        assert_eq!(
            clean("Title: Sleep and resting heart rate").as_deref(),
            Some("Sleep and resting heart rate")
        );
        assert_eq!(
            clean("**Gastos de dezembro**\n\nThis title...").as_deref(),
            Some("Gastos de dezembro")
        );
        assert_eq!(
            clean("# “Portfolio check”").as_deref(),
            Some("Portfolio check")
        );
        assert_eq!(clean("  \n \"\" \n"), None);
        assert_eq!(
            clean(&"x".repeat(200)).unwrap().chars().count(),
            MAX_TITLE_CHARS + 1
        );
    }
}
