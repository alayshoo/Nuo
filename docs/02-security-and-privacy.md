# 02 - Security and privacy

## Threat model

| Threat | Covered? |
|---|---|
| Stolen disk, provider snapshot, leaked offsite backup | Data is encrypted at rest, key not on disk |
| Network eavesdropping | Everything in flight is encrypted |
| Lost or stolen phone, including AFU extraction | All app data encrypted under a Keystore key that needs a fresh biometric (see Phone) |
| Compromise of the running server (root access while key is in RAM) | **No.** Accepted trade-off of decision D4 |
| Hypervisor-level memory access by the hosting provider | **No.** Same reason |
| LLM provider seeing prompt content | Reduced, not eliminated: ZDR plus minimal prompts |
| Metadata (push notifications, traffic timing) | Minimized: content-free pings |

## Key handling (D4, D12)

One passphrase, chosen by the user, unlocks everything. There is no other secret to keep.

```
passphrase ──Argon2id (salt + costs in kdf.json)──► master key (32 bytes)
master key ──HKDF-SHA256 ("nuo/vault/<domain>/v1")──► one SQLCipher key per vault
```

- `kdf.json` sits in the server's data directory: salt and Argon2id costs (chosen by the app at setup: 64 to 512 MiB, at least 3 passes, 1 to 4 lanes; the recommended 256 MiB, 3 passes, 1 lane takes about half a second on the laptop). None of it is secret. Test vectors in `server/src/keys.rs` were checked against an independent implementation, so the phone can verify its own derivation against them.
- **Setup, from the phone:** the app asks for the passphrase (at least 12 characters; four or five random words recommended), picks a random salt and the Argon2id costs, and derives the master key itself. `POST /v1/setup` sends only the parameters and the key; the server checks the parameters against a floor (Argon2id, a salt of at least 16 bytes, at least 64 MiB and 3 passes), creates every vault, writes `kdf.json`, and pairs the phone. It answers only while the server has never been set up: between installing the server and setting it up from the app, any device on the tailnet could claim it, so set it up right after installing.
- **Unlock:** `POST /v1/unlock` with the master key (the phone derives it from `/v1/kdf`; the route also takes the passphrase, but the app never sends it). Every vault opens at once.
- The server keeps the keys **in RAM only**, never on disk or in logs. A reboot or `POST /v1/lock` drops them; routines then pause until the next unlock.
- **Recovery is the passphrase.** Forgetting it means the data is gone, by design. Losing the phone costs nothing: pair a new one with the passphrase, which cuts the old one off.
- Implemented: locking a vault closes its SQLCipher connection (with `cipher_memory_security` on, so freed memory is wiped); buffers holding the passphrase or keys are zeroized; the process is marked non-dumpable and the systemd unit sets `LimitCORE=0`.
- Open: should the server lock itself after N days of no phone contact?
- Not yet: changing the passphrase (re-key every vault with `PRAGMA rekey` and write a new `kdf.json`).

## Phone (for the app)

The threat to design for is an **AFU extraction**: after the first unlock following a reboot ("After First Unlock"), Android keeps the file-encryption keys in memory, and forensic tools can copy app data off a seized phone in that state. A biometric screen in the UI does nothing against that; only keys the secure hardware refuses to use without a fresh biometric do.

- **Everything the app stores is encrypted** with a key that never exists outside the Keystore unwrapped: the local database (SQLCipher, as in Strata), the device token, the cached master key and any cached files.
- That key is an Android Keystore AES key with `setUserAuthenticationRequired(true)` and `setUserAuthenticationParameters(30, AUTH_BIOMETRIC_STRONG or AUTH_DEVICE_CREDENTIAL)`, `setUnlockedDeviceRequired(true)`, and `setIsStrongBoxBacked(true)` where available (the Pixel's Titan M2). Biometric enrollment changes invalidate it; the app then asks for the passphrase again.
- **Unlock should feel instant.** The 30-second window means any strong authentication in the last 30 s releases the key, unlocking the phone included: open Nuo right after unlocking with a Class 3 face or fingerprint and there is no prompt at all. Otherwise show `BiometricPrompt` (`BIOMETRIC_STRONG or DEVICE_CREDENTIAL`) with `setConfirmationRequired(false)`, so a recognised face closes the prompt without a confirm tap (Android may still show one if the user turned on "require confirmation" in face unlock settings). Weak (Class 2) biometrics can't release the key; on phones where face unlock is weak, the prompt offers fingerprint or PIN.
- An AFU extraction still gets nothing: the window only opens after a real strong authentication, which a seized phone hasn't had.
- **Unlocking the server from the phone:** the first time, the user types the passphrase; the app fetches `GET /v1/kdf`, derives the master key itself with Argon2id, sends `{"master_key": ...}` to `POST /v1/unlock`, and stores the master key encrypted under the Keystore key. Later unlocks are one biometric prompt. The passphrase itself is never stored.
- Re-lock after a short time in the background, `FLAG_SECURE`, no cloud backup of app data (as in Strata).

## LLM gateway (D3)

- All inference goes through one module; nothing else may call OpenRouter.
- Every request carries `provider: { zdr: true, data_collection: "deny" }` (checked against OpenRouter's provider-routing docs). The request type has no provider field, so callers cannot override it.
- **Fail closed:** if no ZDR-eligible provider is available for the chosen model, the request errors out rather than falling back.
- **Retries:** temporary failures (failed connections, 429, 5xx, and "no endpoint matches your data policy") are retried up to 5 times with backoff (0.5 s doubling to 8 s, about 15 s at most). Each retry carries the same ZDR policy; errors such as 400, 401 or 402, other 404s (a mistyped model id), and timeouts, dropped responses and empty replies (which may already have been billed) are not retried.
- **Dictation** goes through the same module: the phone records a message, sends the audio to the server (`POST /v1/transcribe`), and the server sends it once to the chosen speech-to-text model with the same ZDR policy, so a model with no ZDR endpoint fails rather than falling back. The audio is held in memory for that one request and never written: not to disk, not to a vault, not to logs (which carry its size, length and cost only). The phone keeps the recording in memory only until its words are back, so a failed transcription can be tried again without speaking twice. What is stored is the text, as an ordinary message flagged `dictated`. The app only offers speech models that OpenRouter lists with a ZDR endpoint.
- Prompts are built from query results and aggregates, not raw record dumps.
- Log request metadata (model, tokens, cost, latency) but never prompt or response bodies on the server.

## Agent code execution

The agent's `run_python` tool runs model-written code, so it is treated as untrusted. Each run is a fresh bubblewrap sandbox with no network, none of the server's files (data directory, vault files, device token), none of its environment or memory (the OpenRouter key), a read-only `/usr`, and limits on time, memory and file size. It sees only the files the turn gave it, in a RAM-backed scratch directory deleted after the run. Only the libraries in `server/python/requirements.txt` can be imported. Details in doc 04.

## In-flight encryption

- **Private tunnel** (WireGuard or Tailscale): server has no public API port; phone must be on the tunnel.

Either way, add an application-layer layer of device authentication so a leaked URL is useless.

- Implemented (v0): a random 256-bit device token, returned once and stored only as its SHA-256. The phone gets one at setup, or later from `POST /v1/pair` by proving it knows the passphrase: it sends the master key derived from it, which the server checks against a vault without unlocking anything. Pairing revokes the previous token. Pairing attempts are taken one at a time. Each wrong key doubles the wait before the next attempt from the same address (1 s, up to 60 s, forgotten an hour after the last wrong key), on top of the Argon2id derivation each guess costs the guesser. The wait is per address so that a device sending wrong keys can't keep the phone from pairing; behind a local reverse proxy (`tailscale serve`, say) every caller would share one address, and one wait. Every route except `/healthz`, `/v1/kdf`, `/v1/setup` and `/v1/pair` requires the token. A signed-request scheme with a device key pair in the Android Keystore can replace it later.

## Notifications

- Push (FCM or self-hosted ntfy/UnifiedPush) carries no health content: just "Nuo has something for you".
- The app fetches the alert text over the secure channel when opened.

## Backups

- Server produces encrypted backup archives on a schedule.
- Copies go to the phone (encrypted local storage).
- Backups are encrypted with a key derived from the passphrase, so offsite copies stay unreadable even if the server is lost.
- Test restores regularly.

## Hygiene

- No plaintext vault data in logs, crash reports or analytics. No analytics SDKs.
- Server: SSH keys only, firewall default-deny, unattended security updates, minimal packages.
- App: `FLAG_SECURE`, no cloud backup of app data, re-lock after short background time (as in Strata).
