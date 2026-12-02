# 01 - Architecture

## Components

```
 Android phone (Nuo app)                         Hetzner server
 ┌──────────────────────────┐   encrypted    ┌─────────────────────────────┐
 │ Health Connect reader     │   tunnel/TLS   │ API (auth, sync, chat)       │
 │ Chat UI + traces          ├───────────────►│ Vault (encrypted SQLite)     │
 │ Encrypted local cache     │◄───────────────┤ Agent runtime + tools        │
 │ Key vault (biometric)     │                │ Scheduler (routines)         │
 │ Backup store              │                │ LLM gateway (ZDR only)       │──► OpenRouter
 └──────────────────────────┘                └─────────────────────────────┘
        ▲                                              │
        └──── content-free push ping (FCM / ntfy) ◄────┘
```

## Phone responsibilities

- Read Health Connect and upload deltas.
- Hold the user's master secret; unlock server vault on demand (biometric).
- Chat interface; show tool-call traces (useful for debugging routines).
- Keep an encrypted cache of daily stats and chat history for offline viewing.
- Store periodic encrypted backups pulled from the server.

## Server responsibilities

- Authenticate the phone (device key pairing).
- Store raw and derived data in an encrypted vault.
- Run the agent loop and the proactive routines.
- Be the only component that talks to OpenRouter.
- Produce encrypted backups.

## Process layout (server)

One small service plus a scheduler, no containers required for v1:

- `nuo-server`: HTTP API + agent runtime + scheduler in one process.
- Reverse path: none exposed publicly if the tunnel option is used (doc 02).
- Resource budget: 4 GB RAM is ample since there is no local model; keep the vault in SQLite.

## Vault layout

One vault per domain (`health`, later `finance`), each its own encrypted database file with its own key. The agent context for a domain can only open that domain's vault.

## Chat flow (one turn)

1. Phone sends message over the tunnel.
2. Server checks the vault key is in RAM (else replies "locked", phone prompts biometric unlock).
3. Agent loop runs: LLM requests tool calls, server executes them against the vault, results go back to the LLM via the ZDR gateway.
4. Final answer and trace stream back to the phone.

## Technology (undecided pieces marked)

| Piece | Choice |
|---|---|
| Server language | **Open**: Kotlin (max reuse of Strata agent code) vs TypeScript/Python (faster data-analysis iteration) |
| Vault | SQLite + SQLCipher (or equivalent) |
| Phone | Kotlin, Compose, Room + SQLCipher, same patterns as Strata |
| Transport | **Open**: WireGuard/Tailscale vs public HTTPS with pinned key + mTLS |
