# 00 - Overview

## Goal

Nuo is a trusted personal agent that organizes, analyzes and answers questions about your health data and finances, on demand and proactively, without handing your raw data to a third-party app.

## Non-goals

- Not multi-user. One person, one server, one phone.
- No iOS (Android only; iOS may follow later).
- No public API.

## Scope by phase

1. **Finance vault:** relationship with Strata-V2 might have to tweak a bit the model but the user wants to be able to import data from there, phase one will be basically translating Strata-V2 into the Nuo UI plus slight update to the model.
2. **Hardening:** encrypted backups to phone, unlock flow, notification path.
3. **Memory System:** ability for the model to setup memories so the model can have more context in the long run like remembering financial or health goals of the user.
4. **Health vault:** ingest everything from Android Health Connect, plus allow the user to upload test results and have the model figure out db entries for each data point which can then be surfaced and graphed out in the UI, store encrypted, chat with it, one proactive routine.

## Decisions so far

| # | Decision | Notes |
|---|---|---|
| D1 | Name: **Nuo**, for both app and agent |  |
| D2 | Server: Hetzner, 2 vCPU / 4 GB RAM / 40 GB disk | Inference is remote, so the box only runs DB, scheduler, agent loop |
| D3 | Inference: OpenRouter, **always** with zero data retention (ZDR) | Enforced in one gateway module; fail closed |
| D4 | Encryption model: data encrypted at rest, **keys held in server RAM after the user unlocks** | Compromise chosen so proactive routines can run in the server |
| D5 | Android first, ingest **all** Health Connect data | |
| D6 | Phone keeps an encrypted local cache (stats, chat, ten years of calendar, which also works offline) plus periodic encrypted backups from the server |  |
| D7 | Everything in flight is encrypted | Tunnel/TLS; details in doc 02 |
| D8 | Reuse selected code from Strata-V2 | Keep Strata running for now |
| D9 | Server written in **Rust** (axum, tokio, rusqlite + SQLCipher) | Chosen for control over key material in RAM (wipe on lock, no GC copies), a small hardened single binary, and compile-time checks on tool arguments. Cost: Strata's Kotlin agent code is ported, not reused |
| D10 | Interim host: Windows laptop at home, server in WSL2 (systemd), reached only over Tailscale | No Docker for now; moves to Hetzner (D2) unchanged. Setup in doc 05 |
| D11 | Strata data comes into Nuo through Strata's encrypted backup file, imported by the server | Finance model follows the Nuo app's (`Ledger.kt`): Strata's plus sub-categories and renames |
| D12 | **One passphrase unlocks everything** (Argon2id, then a key per vault). The phone encrypts everything it stores under a biometric-bound Keystore key | Replaces Strata-style random master secret plus recovery phrase. Covers AFU extraction on the phone; doc 02 |

## Principles

- Anything numeric is computed by code, not by the LLM.
- The agent proposes; the user applies (staged changes pattern from Strata). The exception: a single calendar event changed in a turn is applied at once, and can be undone.