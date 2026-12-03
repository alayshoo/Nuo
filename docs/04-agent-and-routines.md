# 04 - Agent and routines

## Agent loop

Same shape as Strata's agent: the LLM can only act through typed tools; the server validates every argument; writes are staged and applied by the user.

Per chat turn: build context (system prompt, short domain brief, recent conversation) then loop: model response, tool calls, results, until a final answer. Cap rounds, tokens and cost per turn; stream traces to the app.

## Tools (health, v1 sketch)

**Read**
- `get_daily_metrics(metric, from, to)`
- `get_sleep_sessions(from, to)`
- `compare_to_baseline(metric, date)`
- `get_trend(metric, window)`
- `list_alerts(status)`
- `calculate(expression)` (exact arithmetic, never mental math, can run python scripts with a codified whitelist of libraries)
- `sql_readonly(query)`

**Stage (nothing applied until the user confirms)**
- `stage_note(text)`
- `stage_goal(metric, target)`
- `dismiss_alert(id, reason)`

Tool results are aggregates and small row sets. The model never gets bulk raw exports.

## System prompt principles

- Nuo is a private assistant for one person.
- Describe patterns and deviations; suggest seeing a professional for persistent or severe findings.
- State uncertainty and data gaps (missing nights, short wear time).
- Always compute numbers with tools.

## Proactive routines

A scheduler runs routines against the unlocked vault. Each routine produces zero or more **alert candidates**.

### Alert pipeline

```
data → detector → alert candidate → (dedupe/cooldown) → explain → store → push ping
```

- **Cooldown and dedupe:** do not repeat the same alert daily; escalate only if it persists or worsens.
- **Severity levels:** info (in app only), notice (silent push), concern (normal push).
- **Content:** the push is content-free; the app shows the explanation.
- **Feedback:** the user can mark an alert "useful / not useful / dismissed"; use this to tune thresholds.

### The rules-versus-LLM question

- **LLM-judged:** the LLM reviews a compact summary and decides if anything is concerning. Plus has access to memories and can keep notes for to presist accross sessions.

## Cost and limits

- Per-turn and per-routine token/cost budgets, hard stop on exceed.
- Routines use the cheapest adequate model; chat can use a stronger one.
- Gateway enforces ZDR on every call (doc 02).

## Testing

- Replay tests: feed recorded days into detectors and assert alerts.
- Tool-flow tests like Strata's `ToolFlowTest`, with a fake LLM.
- Synthetic datasets for edge cases (travel, DST, gaps, sick weeks).
