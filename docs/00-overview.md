# 00 - Overview

## Goal

One trusted assistant ("Nuo") that organizes, analyzes and answers questions about your health data (first) and finances (later), on demand and proactively, without handing your raw data to a third-party app.

## Non-goals

- Not a medical device and not medical advice. Alerts say "worth a look", never diagnose.
- Not multi-user. One person, one server, one phone.
- No iOS in v1 (Android only; iOS may follow later).
- No public API, no web UI in v1.

## Scope by phase

1. **Health vault (v1):** ingest everything from Android Health Connect, store encrypted, chat with it, one proactive routine (daily sleep check).
2. **Hardening:** encrypted backups to phone and offsite, unlock flow, notification path.
3. **Finance vault:** a second, separately keyed vault. Relationship with Strata-V2 (absorb vs sync) is open.

## Decisions so far

| # | Decision | Notes |
|---|---|---|
| D1 | Name: **Nuo**, for both app and agent | Check domain, Play Store, trademark before committing |
| D2 | Server: Hetzner, 2 vCPU / 4 GB RAM / 40 GB disk | Inference is remote, so the box only runs DB, scheduler, agent loop |
| D3 | Inference: OpenRouter, **always** with zero data retention (ZDR) | Enforced in one gateway module; fail closed |
| D4 | Encryption model: data encrypted at rest, **key held in server RAM after phone unlock** | Compromise chosen so proactive routines can run; see doc 02 for what this does and does not protect |
| D5 | Android first, ingest **all** Health Connect data | |
| D6 | Phone keeps an encrypted local cache (stats, chat) plus periodic encrypted backups from the server | Offsite copy too |
| D7 | Everything in flight is encrypted | Tunnel/TLS; details in doc 02 |
| D8 | New repo; reuse selected code from Strata-V2 | Keep Strata running |

## Principles

- The model sees summaries and query results, not the raw database.
- Anything numeric is computed by code, not by the LLM.
- The agent proposes; the user applies (staged changes pattern from Strata).
- Separate domains (health, finance) get separate keys, databases and agent contexts.
