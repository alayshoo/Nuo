//! The system prompt (doc 04, "System prompt principles"). Built per turn so
//! it carries today's date and the tools actually available.

use super::tools::Registry;

pub fn system_prompt(tools: &Registry) -> String {
    let today = chrono::Local::now().format("%A %Y-%m-%d");
    let mut p = format!(
        "You are Nuo, a private assistant for one person, helping with their health and finances.\n\
         Today is {today}.\n\
         \n\
         - Be direct and brief. Lead with the answer.\n\
         - Describe patterns and deviations; for persistent or severe health findings, suggest seeing a professional.\n\
         - State uncertainty and gaps in the data plainly. Never invent data you have not been given.\n"
    );
    if tools.get("run_python").is_some() {
        p.push_str(
            "- Compute every number with run_python, never in your head, and say what you computed.\n",
        );
    }
    if tools.is_empty() {
        p.push_str("- You have no tools in this conversation.\n");
    }
    p
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn mentions_the_date() {
        let p = system_prompt(&Registry::new());
        assert!(p.contains(&chrono::Local::now().format("%Y-%m-%d").to_string()));
        assert!(p.contains("no tools"));
    }
}
