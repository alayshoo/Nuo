# nuo-server

The Nuo backend: HTTP API, encrypted vaults, the agent and the LLM gateway in one Rust process. Design in [`../docs`](../docs); running it on the home laptop in [`../docs/05-home-server.md`](../docs/05-home-server.md).

## Layout

| Module | What it does |
|---|---|
| `api` | HTTP routes (axum). Everything but `/healthz` needs the device token |
| `auth` | Device pairing: one random token per phone, only its SHA-256 stored |
| `keys` | Passphrase → Argon2id → master key → one HKDF key per vault; `kdf.json` holds the salt and costs |
| `vault` | One SQLCipher database per domain (`finance`, `health`, `chat`, `settings`), all unlocked by one passphrase, keys held in RAM only, schema migrations |
| `gateway` | The only code that calls OpenRouter; forces `zdr: true` and `data_collection: "deny"` on every request |
| `agent` | The agent loop (model, tool calls, results, until an answer or a limit), the tool trait and registry (`tools.rs`), the system prompt and `run_python` |
| `chat` | Conversations in the chat vault: turns, messages, traces, files |
| `settings` | What the phone sets, in the settings vault: the OpenRouter API key and the chat and title models |
| `python` | The Python sandbox: bubblewrap, no network, no data dir, resource limits; libraries from `python/requirements.txt` |
| `hardening` | Marks the process non-dumpable so vault keys don't end up in core dumps |
| `config` | TOML config (`nuo.example.toml`); no secrets in it |
| `finance` | Finance vault schema (`schema.rs`), its value types, the ledger read (`ledger.rs`), goals (`goals.rs`), editing holdings (`holdings.rs`), and the Strata-V2 backup import (`strata.rs`) |

## Develop

```sh
cargo test                 # unit + API tests, no network needed
                           # (sandbox tests skip without bubblewrap: apt install bubblewrap)
cargo clippy --all-targets -- -D warnings
cp nuo.example.toml nuo.toml   # set bind = "127.0.0.1:8740", data_dir = "./data"
cargo run -- serve
```

Setting up, pairing and unlocking are done from the app. Without it, a script can do what the app does: derive the master key with Argon2id from parameters it picks, `POST /v1/setup` with `{"kdf": {...}, "master_key": "..."}` to get a device token, then `POST /v1/unlock` with the same key. The API tests (`tests/api.rs`) show each call.

The first build compiles SQLCipher and OpenSSL from source (needs a C compiler, `make` and `perl`), so it takes a few minutes.

## API (v1, so far)

All calls except those marked "no token" need `Authorization: Bearer <device token>`. Errors are `{"error": "<code>"}`.

| Method | Path | Body | Result |
|---|---|---|---|
| GET | `/healthz` | | `ok` (no token) |
| GET | `/v1/status` | | `initialized`, each vault's state (`absent`, `locked`, `unlocked`) for `finance`, `health`, `chat` and `settings`, and the agent's `model`, `title_model`, `search_model` (the model web searches run on, as it falls back), `tools` and `skills` (the skills the model can load; null when chat is off: locked, or no API key or chat model set) |
| GET | `/v1/kdf` | | (no token) the Argon2id salt and costs, for the phone to derive the master key; `not_initialized` 409 before setup, which tells the app to offer setup rather than pairing |
| POST | `/v1/setup` | (no token) `{"kdf": {"algorithm": "argon2id", "salt": "<16 to 64 bytes, base64>", "m_cost": 262144, "t_cost": 3, "p_cost": 1}, "master_key": "<32 bytes, base64>"}` | 201 `{"device_token": "..."}`: the vaults exist (locked) and this phone is paired; `already_initialized` 409, `invalid_kdf` 422 (with `detail`; 64 to 512 MiB, at least 3 passes), `bad_request` 400 |
| POST | `/v1/pair` | (no token) `{"master_key": "<32 bytes, base64>"}` | `{"device_token": "..."}`, and the previous device is revoked; `wrong_passphrase` 403, then `too_many_attempts` 429 (with `detail`) until a wait that doubles with each wrong key from the same address (1 s to 60 s) has passed; `not_initialized` 409 |
| POST | `/v1/unlock` | `{"passphrase": "..."}` or `{"master_key": "<32 bytes, base64>"}` | 204, every vault unlocked; `wrong_passphrase` 403, `not_initialized` 409, `bad_request` 400 |
| POST | `/v1/lock` | | 204, every vault locked |
| GET | `/v1/settings` | | `openrouter_api_key_set` (never the key), `chat_model`, `title_model`, `search_model`, `chat_reasoning`, `title_reasoning`, `search_reasoning` (null if unset); `locked` 423 |
| PATCH | `/v1/settings` | any of `openrouter_api_key`, `chat_model`, `title_model`, `search_model`, `chat_reasoning`, `title_reasoning`, `search_reasoning`; a field left out stays, `null` clears it. A reasoning level is one of `max`, `xhigh`, `high`, `medium`, `low`, `minimal`, `none` (off), sent to OpenRouter as `reasoning.effort`; null leaves the model's default. Changing a model clears its level unless the same change sets one (with no title model set, a new chat model clears the title level too; the search model falls back to the title model, then the chat model, and its level is cleared whenever the model searches run on changes) | the settings as now stored, as GET returns them; `invalid_settings` 422 (with `detail`, never quoting the key), `locked` 423 |
| POST | `/v1/chat` | `{"message": "...", "conversation_id": 1}` (omit the id to start a conversation) | one agent turn, stored: `conversation_id`, `turn_id`, `reply`, `stop` (`done`, `empty`, `max_rounds`, `budget`, `timeout`), `messages` (what the turn added), `trace` (each tool call), `usage` (calls, tokens, cost), `files` (id, name, media type, size, base64), `proposals` (changes the turn proposed, as `GET /v1/proposals/{id}` returns them), `memory_changes` (what it did to memories, as `GET /v1/memories/changes` lists them); `agent_unavailable` 503, `locked` 423, `conversation_not_found` 404, `conversation_busy` 409, `llm_error` 502 |
| POST | `/v1/chat/stream` | as `/v1/chat` | the same turn, streamed as `application/x-ndjson`, one JSON object per line with a `type`: `round` (a model call starts), `reasoning` (`round`, `text`: the model's reasoning in words, or its summary, as it reasons), `text` (`round`, `text`: what the model just wrote; in a round that goes on to call tools it was thinking aloud, otherwise it is the answer), `tool_start` (`round`, `call_id`, `tool`, `arguments`), `tool_end` (the trace step, plus `result` as the model got it), `ping` (every 15 s, so quiet connections stay open), then `done` with `turn` (exactly what `/v1/chat` returns) or `error` with `error` and `detail`. Refusals before the turn starts (`agent_unavailable`, `locked`, `conversation_busy`, `bad_request`) are plain error responses; `conversation_not_found` and failures during the turn come as the `error` line |
| GET | `/v1/conversations` | | every conversation, most recent first: id, title, timestamps, turn count, total cost |
| GET | `/v1/conversations/{id}` | | the conversation: messages (with their turn), turns (model, stop, usage, trace), files (metadata), proposals, memory_changes (each with its `turn_id`) |
| PATCH | `/v1/conversations/{id}` | `{"title": "..."}` | 204 |
| DELETE | `/v1/conversations/{id}` | | 204; the conversation, its turns, messages and files |
| GET | `/v1/conversations/{id}/files/{file_id}` | | the file's bytes, with its content type |
| GET | `/v1/finance/ledger` | | the whole ledger in one response (below); `locked` 423 |
| GET | `/v1/finance/goals` | | every goal, oldest first; `locked` 423 |
| POST | `/v1/finance/goals` | `{"name": "Jacket", "target": "180", "series": "jade", "saved": "0", "currency": "EUR"}` (`saved` and `currency` optional) | 201 and the goal; `invalid_goal` 422 with a `detail` for any bad body (a value out of range, a name with control characters, an amount sent as a number instead of a string, an unknown colour or field), `locked` 423 |
| PATCH | `/v1/finance/goals/{id}` | any of `name`, `target`, `saved`, `currency`, `series`, and nothing else (not `id` or `created_at`) | the goal as changed; `goal_not_found` 404, `invalid_goal` 422, `locked` 423 |
| DELETE | `/v1/finance/goals/{id}` | | 204; `goal_not_found` 404, `locked` 423 |
<<<<<<< HEAD
| POST | `/v1/finance/records/{id}/revert` | | 204: the record's changes are undone in one transaction; `record_not_found` 404, `already_reverted` 409, `revert_conflict` 409 (with `detail`: a row it touched changed since, or a row it created is now used by others; nothing is undone), `not_revertable` 422 (records not made from a proposal, such as a Strata import) |
| GET | `/v1/memories` | | live memories, oldest first: `id`, `text`, `summary`, `pinned`, `created_at`, `updated_at`; with `?deleted=true`, the deleted ones (with `deleted_at`) |
| POST | `/v1/memories` | `{"text": "...", "summary": "...", "pinned": false}` (`pinned` optional) | 201 and the memory, written by the user; `invalid_memory` 422 with `detail` (text 1 to 4000 characters, summary one line of 1 to 150, at most 50 memories, pinned ones under 2000 characters together) |
| GET | `/v1/memories/{id}` | | the memory (deleted or not) and `versions`: every state it has been in, oldest first, each with `id`, `text`, `summary`, `pinned`, `deleted`, `author` (`agent` or `user`), `conversation_id`, `turn_id`, `at`; `memory_not_found` 404 |
| PATCH | `/v1/memories/{id}` | any of `text`, `summary`, `pinned` | the memory as changed (a new version by the user); `memory_not_found` 404 (deleted ones too), `invalid_memory` 422 |
| DELETE | `/v1/memories/{id}` | | 204; the memory is deleted but kept with its versions, so it can be restored. With `?forever=true`, it and its versions are removed for good |
| POST | `/v1/memories/{id}/restore` | `{"version_id": 3}` | the memory as that version left it, as a new version by the user (restoring a deleted memory brings it back) |
| GET | `/v1/memories/changes` | `?limit=50` (1 to 500) | the latest changes to any memory, newest first: `memory_id`, `version_id`, `action` (`created`, `updated`, `deleted`), `summary`, `author`, `conversation_id`, `turn_id`, `at` |
| GET | `/v1/proposals` | | every proposal not yet settled (`pending`, or `applying`), oldest first |
| GET | `/v1/proposals/{id}` | | the proposal: `id`, `conversation_id`, `turn_id`, `call_id`, `summary`, `status` (`pending`, `applying` while an approval is being applied, `applied`, `rejected`, `failed`, `reverted` once its record is undone), `note`, `record_id`, `created_at`, `decided_at`, and `view` (below); `proposal_not_found` 404 |
| POST | `/v1/proposals/{id}/approve` | | the proposal, now `applied` with its `record_id`; `proposal_decided` 409 (`detail`: its status), `proposal_stale` 409 (`detail`: what changed since; the proposal is now `failed` and nothing was applied) |
| POST | `/v1/proposals/{id}/reject` | `{"note": "..."}` (optional, up to 2000 characters) | the proposal, now `rejected`; `proposal_decided` 409 |
=======
| POST | `/v1/finance/asset_classes` | `{"name": "Cash", "series": "teal", "is_liability": false, "sort_order": 0}` (the last two optional; the order defaults to after the last class) | 201 and the class as the ledger has it |
| PATCH | `/v1/finance/asset_classes/{id}` | any of `name`, `series`, `is_liability`, `sort_order` | the class as changed |
| DELETE | `/v1/finance/asset_classes/{id}` | | 204; `holding_conflict` 409 while a product is in it |
| POST | `/v1/finance/categories` | top-level: `{"name": "Food", "kind": "expense", "series": "saffron"}`; sub-category: `{"name": "Groceries", "parent_id": 3}` (it takes its parent's kind and colour) | 201 and the category as the ledger has it |
| PATCH | `/v1/finance/categories/{id}` | any of `name`, `series` (top-level only), `parent_id` (sub-categories only, to a top-level category of the same kind) | the category as changed |
| DELETE | `/v1/finance/categories/{id}` | | 204: a sub-category's transactions move to its parent, a top-level one's become uncategorised; `holding_conflict` 409 while it has sub-categories |
| POST | `/v1/finance/transactions` | `{"product_id": 3, "date": "2026-11-03", "amount": "-42.10", "description": "Pingo Doce", "kind": "expense"}`, plus optional `counterparty`, `category_id` and `quantity`. `amount` is signed from the product's point of view (money out is negative) and can't be 0; `kind` is `expense`, `income`, `transfer`, `trade`, `dividend`, `interest` or `fee` | 201 with the transaction |
| PATCH | `/v1/finance/transactions/{id}` | any of the fields above; `category_id` and `quantity` may be `null`. Spending takes a spending category and income an income one (top-level or sub); transfers, trades and investment flows take none (`invalid_holding` 422). A change of kind with no `category_id` drops a category that no longer fits. Moving it to a product in another currency drops its `fx_rate`. The other side of a transfer or trade is a row of its own and stays as it is | the transaction as the ledger has it; `holding_not_found` 404 for a missing transaction or category |
| DELETE | `/v1/finance/transactions/{id}` | | 204; only this row, not the other side of a transfer or trade |
| POST | `/v1/finance/institutions` | `{"name": "Millennium", "type": "bank", "notes": ""}` (`notes` optional) | 201 and the institution |
| PATCH | `/v1/finance/institutions/{id}` | any of `name`, `type`, `notes` | the institution as changed |
| DELETE | `/v1/finance/institutions/{id}` | | 204; `holding_conflict` 409 while it holds products |
| POST | `/v1/finance/products` | `{"institution_id": 1, "asset_class_id": 1, "name": "Current account", "currency": "EUR", "identifier": "", "archived": false}` (the last three optional) | 201 and the product |
| PATCH | `/v1/finance/products/{id}` | any of the fields above | the product as changed |
| DELETE | `/v1/finance/products/{id}` | | 204; its snapshots and transactions go with it |
| POST | `/v1/finance/snapshots` | `{"product_id": 1, "date": "2026-11-30", "value": "1250.50", "quantity": "3", "note": ""}` (`quantity` and `note` optional) | 201 and the snapshot; `holding_conflict` 409 if the product has one on that date |
| PATCH | `/v1/finance/snapshots/{id}` | any of `date`, `value`, `quantity` (`null` clears it), `note` | the snapshot as changed; a stored `unit_price` is cleared when the value or quantity changes |
| DELETE | `/v1/finance/snapshots/{id}` | | 204 |
>>>>>>> origin/main

The CLI has two commands: `serve`, and `import-strata` (below). Everything else is the app's. Passphrases are always asked for, never taken as arguments.

## Finance ledger

The schema follows the app's model (`android/.../finance/Ledger.kt`), which is Strata's with these changes: sources are **institutions**, spending categories are **categories** with one level of **sub-categories** (a sub-category has no colour of its own and takes its parent's kind; the schema enforces both), imports are **records**, and colours are the app's eight `Series` hues. Fields the app doesn't show yet (snapshot unit price and note, transaction quantity and FX rate) are kept, since valuation needs them.

Amounts are exact decimals stored as text, dates `YYYY-MM-DD`, enums lowercase.

`GET /v1/finance/ledger` returns everything the app's `Ledger` holds, read in one go so the parts agree: `institutions`, `asset_classes`, `categories` (a sub-category carries its parent's `series`), `products`, `snapshots` and `transactions` (oldest first), `records` (newest first, with `added`, `edited` and `removed` counts), and `goals`. Fields are named as in the schema (`server/src/finance/schema.rs`), in snake_case. Amounts, values, quantities and rates are exact decimal strings in the product's currency; dates are `YYYY-MM-DD`; timestamps are milliseconds since the epoch; kinds, types and colours are lowercase names. There is no paging: years of transactions are a few MB. Goals live in the finance vault too, but outside the ledger proper: a Strata import, `replace` included, leaves them alone. Their amounts are decimal strings as well (`target` above 0, `saved` 0 or more; plain digits with an optional point, at most 28 significant digits), stored normalized (`"180.00"` comes back as `"180"`).

The holdings edits (asset classes, institutions, products, snapshots, categories, transactions) are the user's own: they create no record, and a row a record added keeps its `record_id`. Every one answers `invalid_holding` 422 with a `detail` for a bad body (an unknown field, a name over 100 characters or with control characters, a reference to a row that doesn't exist, a value that isn't a plain decimal, a date that isn't `YYYY-MM-DD`), `holding_conflict` 409 with a `detail` when it clashes with what is there (a name taken, a date taken), `holding_not_found` 404 for an unknown id, and `locked` 423 while the vault is locked. Values may be negative (an overdrawn account); liabilities still store what is owed as a positive value. A value or quantity sent back unchanged as a number (`"1250.5"` for a stored `"1250.50"`) keeps its stored text and unit price. Deleting a product removes only its own transactions: the other leg of a transfer or trade it was part of stays. Records keep what they changed as it was then, so reverting one after the user edited or deleted its rows (not offered yet) will need to check them first.

## Importing from Strata

Export a backup in Strata (Setup, encrypted backup) and copy the file to the server, readable by the server's user. Once Nuo is set up (from the app), as that user:

```sh
nuo-server import-strata strata-backup.bin    # asks for the Nuo passphrase, then the backup's
```

Importing is the server's job only: the API has no import route, and the app has no screen for it. The command opens the vaults itself with the Nuo passphrase, so it needs no device token and works whether or not the server is running (SQLite's locking keeps the two apart; a running server sees the data at once). It opens only the finance vault and changes nothing about it but the data: if the vault isn't at this binary's schema version (a newer binary installed, the server not yet restarted), it stops and says to restart and unlock first. It decrypts and checks the whole file before writing anything, then writes it in one transaction, keeping Strata's ids. Strata's `sky` becomes `teal`; `graphite` takes the next hue not yet used in its group (the summary lists every colour it changed). Chats aren't in Strata backups, so records lose their chat link. If the finance vault already has data the import stops; `--replace` overwrites it, and is safe to repeat.

## Agent and Python

The phone sets the OpenRouter API key and the models (`/v1/settings`); the config file sets neither. They're stored in the `settings` vault, encrypted like everything else, and the server builds the agent from them at unlock and again after every change. At lock the agent is dropped, so the key is in memory only while the vaults are open, apart from a turn already running when they lock: it keeps the agent it started with until it ends (at most `max_turn_secs`), and its result is then lost, since the chat vault is closed. Chat answers `agent_unavailable` until a key and a chat model are set. The title model defaults to the chat model. Turn limits stay in `nuo.toml` (`[agent]`). The settings vault is created at the next unlock on an existing install.

**Upgrading an install from before this change:** the config file no longer accepts `api_key_env` (in `[openrouter]`) or `model` and `title_model` (in `[agent]`), so remove them or the server won't start. Delete `/etc/nuo/env`, which held the key in plain text, and the `EnvironmentFile=` line in the systemd unit. Then set the key and the models from the app.

`POST /v1/chat` runs one turn: the server adds its own system prompt (clients can't send `system` messages; the text is `src/agent/prompts/systemPrompt.md`, compiled in, with `{{today}}` and `{{#if tool:NAME}}`/`{{#if no_tools}}` … `{{/if}}` blocks filled in per turn), then loops model call → tool calls → results until the model answers. Limits per turn come from `[agent]`: rounds, seconds, USD, and tokens (a backstop for providers that don't report cost). The turn runs in its own task, so it still finishes and is saved if the phone disconnects. `/v1/chat/stream` runs the same turn but asks OpenRouter to stream (`stream: true`) and passes the model's text on as it arrives; a call that fails before any text went out is retried as usual, one that fails after is not, so nothing shown is shown twice. The model's reasoning in words (OpenRouter's `reasoning`, or the text and summaries in `reasoning_details` when that is all a model gives) is kept on its message as `reasoning`, returned and stored for the app to show, and never sent to the model in later turns; the encrypted `reasoning_details` still go back only within the turn that produced them. An answer with no text and no tool calls ends the turn as `empty` and isn't stored. When one is hit the turn still ends with a valid history (every tool call gets a result, possibly "not run"). Conversations live in the `chat` vault (a vault added after the first release is created at the next unlock). A new conversation is named by a model from its first message (`title_model`), in parallel with the first turn; if that call fails, the title is the message's first line. Each turn is saved in one transaction with the user's message, or not at all if it fails, so the phone can just resend. The model gets the stored history every turn. One turn at a time per conversation (`conversation_busy` otherwise). Files a turn writes are stored, returned inline, and fetchable later; the newest version of each is in `/work/data` for later turns' scripts.

Tools implement `agent::tools::Tool`: a name, a description, a JSON schema, and an async `call` that parses its arguments with `parse_args` into a struct with `deny_unknown_fields`. Errors go back to the model as `{"error": ...}` so it can correct itself. Register a tool in `agent_builder` (`main.rs`). A tool that returns a JSON string reaches the model as plain text.

**Tool arguments are read generously** (`src/agent/lenient.rs`): empty or `null` arguments are `{}`, arguments in a code fence, encoded twice or followed by stray text are read, a key set to `null` is left out, and numbers and booleans may come as text. Unknown keys are still refused (unless null), so a misspelt one isn't dropped silently: the error names the right ones. `propose_changes` also takes its list as a JSON string, under `changes`, or a single change; `op` and `entity` in any case or spelling it plainly means ("add", "Transactions"); fields beside `op` instead of inside `fields`; a field by its column name (`category_id`); on a new row, `null` for a field that can't be null as the field left out; `null` on a text field that may be blank as clearing it. Nothing is read in a way that could change what a change does: a delete with fields, a numeric `ref`, a field given twice with different values, and `changes` together with `file` are refused. Only what has no sensible reading is refused, with an error that says what to send. A turn is still bounded by its rounds and cost, so a model that keeps getting it wrong stops.

**Skills** (`src/agent/skills/*.md`, compiled in): a header with `name`, a one-line `description` and the `tools` the skill adds, then instructions. The system prompt lists each skill's name and description (`{{#if skills}}`, `{{skills}}`); the model calls `load_skill`, gets the instructions back as the tool result, and from its next call the skill's tools are sent with every request. Loaded skills are stored per conversation (`conversation_skills` in the chat vault), so they stay loaded in later turns. A skill whose tools aren't all registered is left out. Tools: `run_python` always, `load_skill` whenever there is a skill to load; the `finance` skill adds `finance_query`, one read-only SQL query over the finance vault (`src/readonly.rs`: an SQLite authorizer allows reading the vault's tables and views and nothing else, plus a 5 s limit, 100 000 rows, 1 MB per value; up to 200 rows come back, more with `save_as` to a CSV in `/work/data`). The finance vault has views for it (`v_transactions`, `v_products`, `v_latest_snapshots`, `v_categories`). The `web` skill adds `web_search` (`src/agent/web_search.rs`): each search is a request of its own on the search model (`search_model` in the settings), with OpenRouter's `openrouter:web_search` server tool (`[agent] search_engine`, default `exa`, and `search_max_results`, 1 to 15, default 5; at most 3 searches and 15 results a call). Only the query the model wrote goes into it, never the conversation. ZDR routing covers the search model; the query itself goes to the search engine (or the provider's own search, with `native`), which keeps it under its own retention policy, so the skill tells the model to keep personal details out of queries; it returns `{"answer", "sources": [{"title", "url"}]}`, and its cost counts toward the turn's budget.

**Changing data** goes through `propose_changes` (finance skill) and the user. The model sends a batch of `{op, entity, id, ref, fields}` changes (create, update or delete an institution, asset class, category, product, snapshot, transaction or goal), inline or as a JSON file it wrote. `src/finance/changes.rs` checks each field, then applies the batch in a transaction that is rolled back, so the ledger's own rules run on the real data; anything wrong goes back to the model as an error and nothing is proposed. Deleting a row others still point to is refused, so every row that changes is in the batch. A good batch is stored with the turn (`proposals` in the chat vault) with each touched row as it was, and a `view` for the review card: `summary`, `counts` (`create`, `update`, `delete`), `new_transactions` (totals per product and per top-level category, per currency) and `changes`, each with `op`, `entity`, `id` (not for creates), `ref`, `before` and `after` (the row with names, not ids: product, institution, category...) and, for updates, `changed` (the fields that differ). Approving applies it in one transaction as a finance `record` (`proposal_id`, `chat_id`) holding every row before and after, refused if any row it updates, deletes or points to changed since (the proposal becomes `failed`). In later turns the model sees the proposal's current status, and the user's note, as the result of its call.

**Memories** (`src/memory.rs`, chat vault): plain text the model keeps across conversations with `write_memory`, `read_memory` and `delete_memory` (always available, no approval). Each has a one-line summary the model writes; the system prompt lists the summaries (`{{#if memories}}`, `{{memories}}`) and pinned memories in full (`{{#if pinned}}`, `{{pinned}}`). Every change, the model's or the user's, is a version: kept with its conversation and turn, returned with the turn as `memory_changes`, and restorable. Deleting a conversation keeps its memories. Memory writes are saved as they happen: if the turn then fails, their versions stay, with no turn.

`run_python` runs each script in a fresh bubblewrap sandbox: no network; an empty filesystem except `/usr`, the venv and `/work`; no environment variables from the server; only `/work` and `/tmp` writable, each a tmpfs capped at 256 MiB; 60 s, 1 GiB, 16 MiB per file, 8 processes per sandbox by default (`[python]`); first in line for the OOM killer. The memory limit is per process, so one script can use at most about 8 GiB in theory (plus the two tmpfs mounts); the systemd unit's `MemoryMax=` (doc 05) is the hard ceiling for the server and every sandbox together. The conversation's earlier files are read-only at `/work/data`; what the script writes to `/work/out` is kept. Inputs pass through a scratch directory in `/dev/shm`, so data never reaches the disk; outputs come back over a pipe, at most 64 MiB of files per run. The runner that reports them is non-dumpable, so the script can't write to its pipe; the server checks every file again anyway. The libraries are exactly what `python/requirements.txt` installs into the venv; the tool description given to the model lists them. To add one, add it there and reinstall the venv.

```sh
sudo apt install -y bubblewrap python3-venv
python3 -m venv /opt/nuo/python && /opt/nuo/python/bin/pip install -r python/requirements.txt
```
