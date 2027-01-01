# Nuo

A private personal AI agent for health and finances. It runs on a small self-managed server, keeps all data encrypted at rest, talks to you through an Android app, and can proactively flag things.

## Docs

| Doc | What it covers |
|---|---|
| [00-overview](docs/00-overview.md) | Goals, non-goals, scope, decisions so far |
| [01-architecture](docs/01-architecture.md) | Components, data flow, server and app responsibilities |
| [02-security-and-privacy](docs/02-security-and-privacy.md) | Threat model, key handling, encryption, what leaves the server |
| [03-data-ingestion](docs/03-data-ingestion.md) | Health Connect to server pipeline, storage model |
| [04-agent-and-routines](docs/04-agent-and-routines.md) | Agent loop, tools, proactive routines, alerting |
| [05-home-server](docs/05-home-server.md) | Running the server on the home laptop (WSL2 + Tailscale) |
| [06-protonmail-plan](docs/06-protonmail-plan.md) | Plan for reading Proton Mail through the phone: decisions, reasoning, order of work (not built) |

## Code

| Folder | What |
|---|---|
| [`android`](android) | The Nuo app (Kotlin, Compose) |
| [`desktop`](desktop) | The calendar, notes and Markdown docs on Windows (Kotlin, Compose), paired from the phone |
| [`server`](server) | `nuo-server` (Rust): API, encrypted vaults, LLM gateway |

## Related

- Strata-V2 (private finance ledger, on-device): source of reusable pieces (key vault, encrypted backup, chat UI, agent/tool pattern). Nuo is a new codebase; Strata is kept as-is.
