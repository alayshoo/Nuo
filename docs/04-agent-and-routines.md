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
- `calculate(expression)` (exact arithmetic, never mental math)
- `sql_readonly(query)` (restricted, parameterized, row-limited; open question whether to allow at all)

**Stage (nothing applied until the user confirms)**
- `stage_note(text)`
- `stage_goal(metric, target)`
- `dismiss_alert(id, reason)`

Tool results are aggregates and small row sets. The model never gets bulk raw exports.

## System prompt principles

- Nuo is a private assistant for one person, not a doctor.
- Describe patterns and deviations; do not diagnose; suggest seeing a professional for persistent or severe findings.
- State uncertainty and data gaps (missing nights, short wear time).
- Always compute numbers with tools.

## Proactive routines

A scheduler runs routines against the unlocked vault. Each routine produces zero or more **alert candidates**.

### Routine 1: daily sleep check (v1)

- Trigger: morning, after the night's data has synced (or at a fixed time with a "data may be incomplete" flag).
- Inputs: last night vs personal baseline (for example rolling 14 to 30 nights), plus the last few nights' trend.
- Signals: short duration, large bedtime shift, fragmented sleep, unusually low HRV or elevated resting HR the same night.
- Output: nothing (most days), or an alert with severity and a short explanation.

### Alert pipeline

```
data → detector → alert candidate → (dedupe/cooldown) → explain → store → push ping
```

- **Cooldown and dedupe:** do not repeat the same alert daily; escalate only if it persists or worsens.
- **Severity levels:** info (in app only), notice (silent push), concern (normal push).
- **Content:** the push is content-free; the app shows the explanation.
- **Feedback:** the user can mark an alert "useful / not useful / dismissed"; use this to tune thresholds.

### The rules-versus-LLM question (open)

Two shapes, undecided:

- **A. Deterministic detector + LLM explainer:** thresholds and statistics decide *whether* to alert; the LLM only words it. Predictable, cheap, testable.
- **B. LLM-judged:** the LLM reviews a compact summary and decides if anything is concerning. More flexible, but less predictable, harder to test, more tokens.

Possible hybrid: deterministic screening for known patterns, with an occasional LLM review of the week's summary for things the rules miss. Decide once there is real data to evaluate against.

## Cost and limits

- Per-turn and per-routine token/cost budgets, hard stop on exceed.
- Routines use the cheapest adequate model; chat can use a stronger one.
- Gateway enforces ZDR on every call (doc 02).

## Testing

- Replay tests: feed recorded days into detectors and assert alerts.
- Tool-flow tests like Strata's `ToolFlowTest`, with a fake LLM.
- Synthetic datasets for edge cases (travel, DST, gaps, sick weeks).
