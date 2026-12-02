# Nuo

A private personal AI agent for health/wellbeing and (later) finances. It runs on a small self-managed server, keeps all data encrypted at rest, talks to you through an Android app, and can proactively flag things (for example, a daily sleep check).

Status: **design phase, no code yet.**

## Docs

| Doc | What it covers |
|---|---|
| [00-overview](docs/00-overview.md) | Goals, non-goals, scope, decisions so far |
| [01-architecture](docs/01-architecture.md) | Components, data flow, server and app responsibilities |
| [02-security-and-privacy](docs/02-security-and-privacy.md) | Threat model, key handling, encryption, what leaves the server |
| [03-data-ingestion](docs/03-data-ingestion.md) | Health Connect to server pipeline, storage model |
| [04-agent-and-routines](docs/04-agent-and-routines.md) | Agent loop, tools, proactive routines, alerting |
| [05-roadmap-and-open-questions](docs/05-roadmap-and-open-questions.md) | Build order, open questions |

## Related

- Strata-V2 (private finance ledger, on-device): source of reusable pieces (key vault, encrypted backup, chat UI, agent/tool pattern). Nuo is a new codebase; Strata keeps running as-is.
