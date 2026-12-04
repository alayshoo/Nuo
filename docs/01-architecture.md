# 01 - Architecture

## Components

```
 Android phone (Nuo app)                         Hetzner server
 ┌──────────────────────────┐   encrypted    ┌─────────────────────────────┐
 │ Health Connect reader    │   tunnel/TLS   │ API (auth, sync, chat)      │
 │ Chat UI + traces         ├───────────────►│ Vault (encrypted SQLite)    │
 │ Encrypted local cache    │◄───────────────┤ Agent runtime + tools       │
 │ Key vault (biometric)    │                │ Scheduler (routines)        │
 │ Backup store             │                │ LLM gateway (ZDR only)      │──► OpenRouter
 └──────────────────────────┘                └─────────────────────────────┘
        ▲                                              │
        └──── content-free push ping (FCM / ntfy) ◄────┘
```

## Phone responsibilities

- Read Health Connect and upload data.
- Unlock the server's vaults on demand: passphrase once, then biometric (doc 02).
- Encrypt everything it stores under a biometric-bound Keystore key.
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

One vault per domain (`finance`, `health`, `chat` for conversations), each its own encrypted database file with its own key derived from the one passphrase. The agent context for a domain can only open that domain's vault.

## Chat flow (one turn)

1. Phone sends message over the tunnel.
2. Server checks the vaults are unlocked (else replies "locked"; the phone asks for a biometric and sends the master key).
3. Agent loop runs: LLM requests tool calls, server executes them against the vault, results go back to the LLM via the ZDR gateway.
4. Final answer and trace stream back to the phone.

## Technology (undecided pieces marked)

| Piece | Choice |
|---|---|
| Server language | **Rust** (D9): axum + tokio, `rusqlite` with bundled SQLCipher, `reqwest` for OpenRouter. Code in `server/` |
| Vault | SQLite + SQLCipher, one file per domain, raw 256-bit key per domain |
| Phone | Kotlin, Compose, Room + SQLCipher, same patterns as Strata |
| Transport | Tailscale; server binds to its tailnet IP only |
| Host | Home laptop in WSL2 for now (D10, doc 05), Hetzner later |
