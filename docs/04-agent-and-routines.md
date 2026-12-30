# 04 - Agent and routines

## Agent loop

Same shape as Strata's agent: the LLM can only act through typed tools; the server validates every argument; writes are staged and applied by the user.

Per chat turn: build context (system prompt, short domain brief, recent conversation) then loop: model response, tool calls, results, until a final answer. Cap rounds, tokens and cost per turn; stream traces to the app.

**Implemented** (`server/src/agent`, `POST /v1/chat`):

- The loop, with per-turn limits on rounds (50), time (900 s), cost ($0.50) and tokens (1 500 000, for providers that don't report cost), all set in `[agent]`. After 30 rounds (`note_rounds`) the model gets a `[System: ...]` note saying how many are left and to wrap up; it is sent for the rest of that turn only, never stored. A turn stopped by a limit still leaves a valid history: every tool call gets a result. An empty answer (no text, no tool calls) ends the turn as `empty` and isn't stored, since providers reject empty assistant messages in later turns.
- A turn runs in its own task: if the phone disconnects, it still finishes and is saved. If the vault is locked before it finishes, the turn is dropped (nothing is saved, the message included) and the phone resends it after unlocking.
- Tools are typed (`Tool` trait, JSON schema, arguments parsed with `deny_unknown_fields`). Unknown tools, bad JSON and bad arguments go back to the model as errors it can fix.
- The system prompt is the server's (`server/src/agent/prompts/systemPrompt.md`); clients can't send `system` messages. It is rendered on a conversation's first turn and replayed unchanged until an update of Nuo changes its instructions (the next turn then renders it again, and a note says so and which loaded skills to load again) or a compaction renders it again (below), so the provider's prompt cache keeps working; later changes (the date, memories, the user's skills, decisions on proposals) reach the model as a short `[System: ...]` note before the user's next message, only when they change what it believes (`server/src/notes.rs`).
- The response carries the trace (every tool call with its arguments, outcome and duration), token and cost usage, and any files produced.
- `run_python` (below).
- **Skills:** instructions and tools the model loads only when it needs them, so a conversation about one thing doesn't pay for every tool's definition and guidance. The system prompt lists one line per skill; `load_skill` returns the skill's instructions and adds its tools from the next call on. Loaded skills are stored with the conversation (not worked out from its messages, which a summary replaces) and stay loaded.
- **Harness philosophy:** a few general tools over the data instead of one tool per question. Reading is SQL (read-only, enforced by SQLite's authorizer, not by trusting the model) plus `run_python`; views in the vault hold logic that is easy to get wrong (the latest snapshot per product, liabilities as negative). Big results go to `/work/data` as files, never into the context. Changing data goes through one door the user reviews (below).
- **Finance skill** (`server/src/agent/skills/finance.md`): `finance_query` (one `SELECT` over the finance vault) and `propose_changes`.
- **Changes to the ledger are proposed, never made:** the model sends a batch of changes to ledger items (create, update or delete an institution, asset class, category, product, snapshot, transaction or goal), not SQL. The server checks it against the real data (in a transaction it rolls back) and returns errors to the model; a good batch becomes a proposal the user sees as a card (names instead of ids, before and after for updates, totals) and approves or rejects as a whole, optionally with a note. Correcting a proposal still waiting replaces its card with the new version. Approval applies it as one revertable record, unless a row it touches changed meanwhile. The model learns the outcome from its own tool result in later turns.
- **Calendar changes** are proposals too, but a turn that changes a single event needs no approval: it is applied when the turn ends, shown in the chat as a small card, and can be undone from there. A turn that changes more than one event, in one call or several, waits for approval as above.
- **Memories:** plain text the model keeps across conversations, each with a one-line summary. The system prompt lists the summaries (and pinned memories, a short profile, in full); the model reads the rest when relevant. No approval: the model writes, updates and deletes them on its own, but every change is a version tied to the conversation and turn that made it, shown in the chat, and the user can read, edit, restore or delete any memory. Limits keep the index small (50 memories, 4000 characters each, pinned ones under 2000 together). Memories are the knowledge base: facts the data can't tell (who the user is, plans, how a document is laid out), written as statements, not copies of the data.
- **Past conversations:** `search_conversations` and `read_conversation` let the model find and read what it and the user said in earlier conversations (`server/src/search.rs`): a full-text index (SQLite FTS5, in the chat vault) of user and assistant messages, kept in step by triggers, so deleting a conversation removes it from the index. Tool calls and their results aren't indexed: the user's data is looked up again, not recalled. Matching ignores case and (Latin-script) accents and finds longer words from one of 3 or more letters, with no stemming, since the user may write in any language. Memories hold what matters in every conversation; search is for the rest. The app searches the same index (`GET /v1/conversations/search`).
- **The user's skills:** procedures the model writes down so it does a task the way this user wants next time (their monthly review, what to pull from a payslip): a name, a "Use when ..." line the system prompt lists, and instructions the model loads with `load_skill`, like Nuo's own skills. Written when the model and the user work out how a recurring task should go, or when the user corrects it; how one task is done goes in its skill, not in a memory. No approval, versioned and undoable like memories; leave out one-off details, unsolved problems and workarounds for a failing tool.
- Conversations are stored in the `chat` vault: messages, each turn's trace and usage, and files. A turn is saved together with the user's message or not at all. A turn that fails stores nothing, so what it spent before failing is only logged, not counted in the conversation's cost. If a stored history calls a tool the server no longer offers (the sandbox failed its startup check), its tool exchanges are sent to the model as plain text. Routes to list, read, rename and delete conversations and fetch files (`server/README.md`).
- **Reasoning:** the app sets a reasoning level for each model (the levels the model lists on OpenRouter), sent as `reasoning: {effort}`; unset leaves the model's default. For models that take a thinking budget OpenRouter makes the level a share of `max_tokens`, so with a level set a call gets at least 16 000 (titles 4 000, and no temperature, which some providers refuse while the model thinks). Choosing the model already set keeps its level. Within a turn, each assistant message goes back to the model with its `reasoning_details` unchanged (Gemini, for one, rejects a tool-calling continuation without them); they are dropped when the turn ends, so they are neither stored nor sent to the app.
- **Compaction** (`server/src/compaction.rs`): every turn sends the whole conversation, so a long one costs more each turn and models recall its middle less well. When a turn ends with the conversation at the threshold set in the app (`compaction_tokens`, 60 000 by default, 0 for never; measured as the last model call's prompt plus answer), its start is summarized after the reply, which doesn't wait; a message sent meanwhile waits for it. The model then gets, in order: the system prompt, rendered again (this is how the date and current lists of memories and skills get into it; a compaction resets most of the cache anyway); a checkpoint; and the last turns word for word (at least one, up to three while they fit in half the threshold, more while they fit in a quarter; the cut is always before a user message). The checkpoint holds:
  - a summary by the compaction model (`prompts/compactionPrompt.md`) under fixed headings: what the user wants, preferences and constraints, done so far, decisions, facts and figures (exact), unconfirmed, open items, the latest unanswered request. The next compaction updates it rather than summarizing a summary. A summary cut off at the token limit or not under the headings is refused, and the conversation stays as it was;
  - the conversation's files (sent by the user or made by Python), from the database;
  - the status of the proposals made in it;
  - the skills loaded: Nuo's own word for word; memories read and the user's skills loaded word for word as they read now, most recently used first, within a fifth of the threshold, and the rest by name to read or load again (they are stored, so nothing is lost).

  What the model knows (`notes`) becomes what the new prompt and the checkpoint say, so later notes tell what changed since. Messages stay stored: the app shows them all with a divider where the summary ends (`compactions` in the conversation), search finds them, and `read_conversation` reads them, which the checkpoint tells the model. A summary's cost counts in the conversation's.
- **The main chat:** one conversation per user that goes on for good (`GET /v1/main` opens it, created empty the first time; it can't be deleted). Everything else is a side chat: a separate, one-off conversation about a single topic. The main chat is where Nuo acts on its own: tools marked `main_only` (the check tools below; the orchestrator's ledger later) are offered only there, and refused elsewhere; side chats are told to send the user there for reminders and follow-ups. Its system prompt has a section saying what it is (`{{#if main}}`; `{{#if side}}` is the other kind). Compaction keeps its length in check.
- **Scheduled checks** (`server/src/checks.rs`, `agent/check_tools.rs`): in the main chat, Nuo schedules checks for itself with `schedule_check` (a local date and time, an instruction to itself, optionally repeating daily, weekly or monthly), and keeps them tidy with `list_checks` and `cancel_check`. Scheduling answers with when the check runs, in the user's time zone, and how far off that is, so the model can see a mistake. At most 100 wait at once, 5 minutes to a year ahead. A background task looks every 30 seconds and runs each due check as a turn in the main chat: the turn starts with a `[System: ...]` note saying what the check is (and that it is late, if it is) instead of a user message, and Nuo's answer waits there for the user, marked unread. Nothing runs while the vaults are locked; a check due meanwhile runs once they are open, and a repeating one then moves to its next time (missed times aren't run in a row). Repeats keep their wall-clock time across clock changes, and a monthly check on the 31st runs on the last day of shorter months. A check waits while the user is chatting in the main chat, and a message the user sends while a check runs waits for it and goes in after it. One whose run fails is tried again 10, then 20 minutes later; after 3 failures a one-off stops and a repeating one skips to its next time. A check cancelled while others ran before it doesn't run, and at most 48 check turns run in a day, so checks that keep scheduling checks can't run the model round the clock. Its turn has the usual limits and counts in the conversation's cost.
- **The orchestrator** (`server/src/tasks.rs`, `agent/task_tools.rs`): the main chat keeps Nuo's own task list (`add_task`, `update_task`, `list_tasks`) for what it is doing for the user over time: each task has a status (open, waiting, done, dropped), a next step and a log. It is separate from the user's own to-dos, which are tasks in their calendar. At most 100 open or waiting.
  - **Threads:** the main chat manages them as the user would someone working for them. `delegate_task` starts a task's thread, a side conversation of its own (named after the task, `task_id` set); the background loop runs the work there as a turn, started by a note with the main chat's instructions. A thread is a side chat, so it has no main-only tools and can't start threads of its own.
    - **Reports:** when a thread's turn ends, the main chat's inbox gets a report: the thread's last message (up to 4000 characters), why it stopped if it stopped short (a limit) or failed (an error, with nothing kept), the tools it used, its files' names and sizes, and its cost. Never the rest of the thread, which would fill the main chat's context; `read_conversation` can page through it if needed. Waiting reports run as one main chat turn.
    - **Then** the main chat can `message_thread` (carry on after a limit, answer its question, correct it, ask for more: its next turn, with everything before), `get_thread_files` (copy its files into the main chat), or `end_thread` (when it's done or going nowhere: a turn in progress is stopped and reports nothing; the conversation stays for the user; the task's next `delegate_task` starts a fresh thread).
    - **Limits:** up to 3 run at once, one piece of work per task at a time, 30 turns a day in all; a report whose main chat turn fails three times is dropped.
  - **Checks** can name a task (`task_id`), to come back to it.
  - **The user** sees the list, each task's log and its thread in the app, and can change a task (`PATCH /v1/tasks/{id}`): their changes are logged as theirs, and the main chat is told them in a note before its next turn (`Known.task_note` is the last it has seen). A compaction's checkpoint in the main chat lists the tasks as they stand.
  - **Turns** started by something other than the user say what: `wake` is `check`, `report` or `thread`, with `wake_text` (the check's instruction, the reports, the request).
- **Notifications** (`server/src/notifications.rs`, `agent/notify_tool.rs`): in the main chat, `notify_user` puts a notification on the user's phone: a title and an optional line, pointing to the chat, where the reply itself stays. It is for what Nuo found on its own and the user would want to know now (a check's result they asked to hear about, a task's outcome), not for replies while they chat; a check's note says so. At most 5 an hour and 20 a day, so a confused model can't flood the phone. The phone fetches them (`GET /v1/notifications?after=…&wait=…`, which waits up to a minute for the next one) and shows them as system notifications; they are also pushed through Firebase Cloud Messaging (`server/src/push.rs`), so they arrive with the app closed: the phone registers its FCM token (`POST /v1/push/devices`), and the user uploads their Firebase project's service account key once as a setting (`firebase_service_account`, kept encrypted in the settings vault). The server signs a token with it, trades it at Google for an access token (kept for its hour), and sends each new notification to each phone; each phone's delivery is recorded, so a failed push is retried by the background loop (3 times, within an hour) for the phones it didn't reach only; a phone whose token Firebase says will never work is forgotten, and a notification read in the app isn't pushed. The key must be for the same Firebase project as the app's `google-services.json` (project `nuo-agent`); the app's Settings has a Notifications card to pick the key file and allow notifications (Android 13 and later). The app registers the phone's FCM token each time it opens (`android/.../push/`); with the app open, its messaging service shows pushes itself. A failed try waits 2, then 10, then 30 minutes before the next; a key Firebase refuses, or one no phone takes (another project's), stops the round without forgetting any phone; a phone from another project, while the key reaches others, is forgotten. A failed sign-in counts no try.
- **Calendar reminders** (`server/src/reminders.rs`): events' and tasks' reminders (minutes before) are pushed the same way when they fall due. Every 30 seconds a loop of its own (`run_reminders`, so a long agent turn doesn't hold reminders up, and it runs with chat off) looks for reminders whose time has just come (up to 15 minutes late, so a server down longer skips them rather than sending stale ones), queues each once (each occurrence of a repeating event has its own), and pushes it; retries as above, for up to 30 minutes after its time. Done tasks and hidden calendars stay quiet; without a Firebase key nothing is queued. The body reads like "In 30 minutes · 14:00–15:00 · Place" (the day too when it isn't today; an all-day event's reminder counts back from its midnight). On the phone each kind has its own channel, **Nuo** and **Calendar** (the push names it, `android.notification.channel_id`, so Android uses it even with the app closed), which the user can set apart in Android's settings; tapping a reminder opens the calendar on its day (`calendar_day` in the push's data).
- **The user's clock** (`server/src/clock.rs`): every date and time the model sees (the prompt's date, notes, times in search results and summaries, checks) is in the user's time zone, the `time_zone` setting the phone keeps in sync (shared with the calendar); until it is set, the server's own. The prompt gives only the date, so `get_time` (in every chat) gives the time now with the zone and its UTC offset. When the zone changes (the user travels), waiting checks keep their local time in the new zone, as a phone's alarms do. The finance side's "today" still uses the server's zone.
- Not yet: streaming.
- **Titles:** when a conversation starts, a second model call (the title model set from the app, by default the chat model, with the prompt in `server/src/agent/prompts/titlePrompt.md`) names it from the first message, at the same time as the first turn, so it adds no wait. Its cost counts in that turn's usage. If it fails, the title is the message's first line. The user can rename it.

## Python sandbox (`run_python`)

The model writes a script; the server runs it in a fresh bubblewrap sandbox and returns stdout, stderr and any files written to `/work/out` (charts as PNG, CSVs).

- **Libraries:** the standard library plus exactly what `server/python/requirements.txt` installs into the venv (now numpy, pandas, scipy, matplotlib). That file is the whitelist; the tool description given to the model is built from it.
- **Isolation:** no network; no data directory, vault files, device token, `/etc` or `/home`; none of the server's environment variables (the OpenRouter key included). New user, PID and network namespaces, all capabilities dropped. The only writable places are `/work` and `/tmp`, each a tmpfs capped at 256 MiB; everything else is read-only.
- **Limits:** 60 s wall clock (kills the whole sandbox), 1 GiB of memory, 16 MiB per file, 20 files per run, 8 processes per sandbox (set by the runner inside the sandbox's user namespace, so the server's own threads don't count and the script can't raise it); output cut at 64 KiB. The memory limit applies to each process, so a script that forks can use several GiB; the hard ceiling for the server and its sandboxes together is the systemd unit's `MemoryMax=` (doc 05). The sandbox's runner sets `oom_score_adj` 1000 on itself (the server's child can't: hardening leaves it non-dumpable until exec), so if memory runs out the kernel kills it before the server, whose vault keys are in RAM.
- **Data flow:** the conversation's earlier files (the newest version of each, newest first up to 64 MiB; the tool result names any left out) appear read-only at `/work/data`; files a turn writes have their own 64 MiB; data tools will put their extracts there, so the model gets aggregates in its context and does bulk work in Python. Inputs go in through a scratch directory in `/dev/shm` (RAM), deleted after each run. Outputs never touch the host filesystem: a runner inside the sandbox runs the script, then streams `/work/out` back over a pipe that the server reads up to a fixed size and checks again.

## Tools (health, v1 sketch)

**Read**
- `get_daily_metrics(metric, from, to)`
- `get_sleep_sessions(from, to)`
- `compare_to_baseline(metric, date)`
- `get_trend(metric, window)`
- `list_alerts(status)`
- `run_python(code)` (implemented; replaces `calculate`: every number is computed, never mental math; whitelisted libraries, see below)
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
