//! The system prompt (doc 04, "System prompt principles"). The text lives in
//! `prompts/systemPrompt.md`, compiled into the binary; it is filled in per
//! turn with today's date and the tools actually available.
//!
//! The template knows three markers, each on a line of its own for the
//! blocks:
//!
//! - `{{today}}`: the date, e.g. `Saturday 2026-12-05`.
//! - `{{#if tool:NAME}}` … `{{/if}}`: kept only when tool NAME is available.
//! - `{{#if no_tools}}` … `{{/if}}`: kept only when no tool is.

use super::tools::Registry;

const SYSTEM_PROMPT: &str = include_str!("prompts/systemPrompt.md");

pub fn system_prompt(tools: &Registry) -> String {
    let today = chrono::Local::now().format("%A %Y-%m-%d").to_string();
    render(SYSTEM_PROMPT, &today, tools)
}

fn render(template: &str, today: &str, tools: &Registry) -> String {
    let mut out = String::with_capacity(template.len());
    // Whether the lines being read are kept: false inside a block whose
    // condition doesn't hold. Blocks don't nest.
    let mut keep = true;
    for line in template.lines() {
        let marker = line.trim();
        if let Some(cond) = marker
            .strip_prefix("{{#if ")
            .and_then(|m| m.strip_suffix("}}"))
        {
            keep = match cond.trim() {
                "no_tools" => tools.is_empty(),
                c => match c.strip_prefix("tool:") {
                    Some(name) => tools.get(name.trim()).is_some(),
                    None => panic!("systemPrompt.md: unknown condition {c:?}"),
                },
            };
            continue;
        }
        if marker == "{{/if}}" {
            keep = true;
            continue;
        }
        if keep {
            out.push_str(&line.replace("{{today}}", today));
            out.push('\n');
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use std::sync::Arc;

    use super::*;
    use crate::agent::tools::{BoxFuture, Tool, ToolError, TurnContext};

    struct Named(&'static str);

    impl Tool for Named {
        fn name(&self) -> &'static str {
            self.0
        }
        fn description(&self) -> String {
            String::new()
        }
        fn parameters(&self) -> serde_json::Value {
            serde_json::json!({})
        }
        fn call<'a>(
            &'a self,
            _: &'a mut TurnContext,
            _: serde_json::Value,
        ) -> BoxFuture<'a, Result<serde_json::Value, ToolError>> {
            Box::pin(async { Ok(serde_json::Value::Null) })
        }
    }

    #[test]
    fn mentions_the_date() {
        let p = system_prompt(&Registry::new());
        assert!(p.contains(&chrono::Local::now().format("%Y-%m-%d").to_string()));
    }

    #[test]
    fn keeps_only_the_blocks_for_the_tools_there_are() {
        let none = render(SYSTEM_PROMPT, "Saturday 2026-12-05", &Registry::new());
        assert!(none.contains("Today is Saturday 2026-12-05.\n"));
        assert!(none.contains("no tools"));
        assert!(!none.contains("run_python"));
        assert!(!none.contains("{{"), "{none}");

        let mut tools = Registry::new();
        tools.register(Arc::new(Named("run_python")));
        let with = render(SYSTEM_PROMPT, "Saturday 2026-12-05", &tools);
        assert!(with.contains("run_python"));
        assert!(!with.contains("no tools"));
        assert!(!with.contains("{{"), "{with}");
    }

    /// The renderer's exact output, on a template of its own so that
    /// rewording systemPrompt.md never breaks this test.
    #[test]
    fn renders_exactly() {
        let template = "Hello.\n\
                        Today is {{today}}.\n\
                        {{#if tool:run_python}}\n\
                        - Use run_python.\n\
                        {{/if}}\n\
                        {{#if tool:other}}\n\
                        - Use other.\n\
                        {{/if}}\n\
                        {{#if no_tools}}\n\
                        - No tools.\n\
                        {{/if}}\n\
                        Bye.\n";
        let mut tools = Registry::new();
        tools.register(Arc::new(Named("run_python")));
        assert_eq!(
            render(template, "Saturday 2026-12-05", &tools),
            "Hello.\nToday is Saturday 2026-12-05.\n- Use run_python.\nBye.\n"
        );
        assert_eq!(
            render(template, "x", &Registry::new()),
            "Hello.\nToday is x.\n- No tools.\nBye.\n"
        );
    }

    /// Every condition in the file is one the renderer knows (it panics on
    /// others), and every block is closed.
    #[test]
    fn the_template_is_well_formed() {
        let opens = SYSTEM_PROMPT.matches("{{#if ").count();
        assert_eq!(opens, SYSTEM_PROMPT.matches("{{/if}}").count());
        render(SYSTEM_PROMPT, "x", &Registry::new());
    }
}
