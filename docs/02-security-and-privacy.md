# 02 - Security and privacy

## Threat model

| Threat | Covered? |
|---|---|
| Stolen disk, provider snapshot, leaked offsite backup | Data is encrypted at rest, key not on disk |
| Network eavesdropping | Everything in flight is encrypted |
| Lost or stolen phone, including AFU extraction | All app data encrypted under a Keystore key that needs a fresh biometric, but for the little the Home Screen widget shows (see Phone, "The open bucket") |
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
- **A newer version of the server takes over without a lock:** the process replaces itself with the new binary and hands it the open vaults' keys through a pipe, which is kernel memory: never the disk, the environment or the command line. For this the server keeps each open vault's key beside SQLCipher's own copy, wiped when the vault locks; not the master key, so a vault added in the new version waits for the phone. What this trusts is the binary on the disk, which only root can change, and which the updater takes only if signed (below).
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
- Re-lock after five minutes in the background, `FLAG_SECURE` (unless screenshots are allowed in Settings), no cloud backup or phone-to-phone transfer of app data. The timer runs in the background, so the master key leaves memory there; Android can hold a background app's timers up, so the time away is checked again on coming back.

- **Copies of the server's data** (the ledger, the calendar from five years back to five ahead, and the last 30 turns of the main chat and of the 5 side chats written in last, with the chat list; files in chats are not kept) are sealed with AES-256-GCM, each under its own key derived from the master key (`Seal`), so they open only while the app is unlocked. They let a tab open at once and be read with the server away; they are not backups, and changes other than the calendar's still need the server. Calendar changes made with the server away wait on the phone, sealed the same way under a key of their own, until it can be reached: that takes the app unlocked, since a locked phone has no key to open them with. Forgetting the server deletes all of it, changes still waiting included.
- **Docs** and the files they show are kept on the phone and on the computer, sealed the same way, each in its own file under a name that says nothing. The computer's are under its own key.
  - **The exception: shared ones.** A doc the user marks as shared on the computer is also a plain `.md` file, with its pictures, in `Nuo docs` in their user folder. Any program of theirs can read it, and it stays readable while Nuo is locked. They go when the doc stops being shared, when it's deleted, and when the computer is unpaired or removed. Copies the user exports are theirs: Nuo doesn't touch them again.
- **What was read from Health Connect** (a year of it, what is still to go up to the server, and how far the reads have got) is sealed the same way, row by row, in `health.sealed`: the rows' names are keyed hashes, so the file doesn't say which kinds or days it holds. It stays when the server is forgotten, unreadable without the passphrase's key; paired with a server that has another master key, it is emptied, even if it was the last copy: a new server never has the same master key, so after losing the server restore its backup rather than set up a new one. Nuo then reads Health Connect again, which goes back a year only with its history permission (else about 30 days), and never to what came from an earlier phone. Nuos before this kept it unsealed in `health.db`, which is taken over and deleted the first time the app is unlocked after the update.
- **The exception: files handed to other apps.** Opening or sharing a file from a chat puts an unsealed copy in the app's cache, as the other app has to read it. It is deleted ten minutes later (up to twenty if another file is handed over meanwhile), by an alarm that works with Nuo closed, and at once on "Lock now" and "Forget this server".

- **Events from other apps** ("Add to calendar", or an `.ics` file opened or shared) come in one way: any app can ask Nuo to add one, and the form opens filled in, after the fingerprint as usual. A file opens the import page instead. Only the fields the form has are read, nothing is saved until the user taps Save or Import, and nothing goes back to the app that asked. Nuo's events aren't put in Android's shared calendar, where every app with the calendar permission could read them.

- **Issue reports** (a hard shake of the phone, or Settings) open GitHub's new-issue page in the browser with the text filled in; the user submits it there, and the app holds no GitHub key. The repository is public, so a report has only what the user typed, the app's and Android's versions, the phone's model and the general name of the screen ("Finance"), all shown before it goes. Never add chats, health, finance or notes data, logs or screenshots to it. The draft is kept in memory only, and dropped when the app locks, as the window opens without a fingerprint. The accelerometer is read only while the app is in front.

### The open bucket

Some things have to work while Nuo is locked and can't ask for a fingerprint, such as the Home Screen widget. What they need goes in a second, separate store, `OpenBucket`. **Nothing may be put in it that isn't listed here.**

| What | Fields | For |
|---|---|---|
| Calendar, today and the next 14 days, plus tasks still to do from the last 3 | title, start and end (with their time zone), all-day, colour, task, done | The agenda widget |
| Notes on the main wall (not the archive or the bin), pinned first then the latest changed, up to 16 | title, the first 400 characters of the text, the first 8 list lines still to do, how many more and how many are ticked, colour, pinned, the note's id; the parcel it tracks: number, carrier, stage, dates, pickup place, the latest of its history, when its carrier last answered and why it couldn't | The notes widget |

- **Not in it:** events' places, an event's notes, calendar names, which events a note is linked to, a parcel's tracking link, what its carrier asks for and what was given for it (a postcode, say), link addresses (which can work like passwords), and anything from hidden calendars. With "Hide titles" on, titles aren't written either: the widget says "Busy". That setting is the calendar widget's: the notes widget always shows its notes' titles and text, as it's there to show them; remove it to keep them off the open part.
- It is encrypted under a Keystore key of its own that asks for nothing but works only while the phone is unlocked (`setUnlockedDeviceRequired`). So files taken by an AFU extraction from a locked phone stay unreadable. That key opens this bucket only: never the master key, the device token or the copies above.
- It is filled by the app when it syncs (and for notes, as each change is made), and only while that widget is placed; each widget has its own part, emptied when the last of its kind is removed. The widget never talks to the server. It empties when the last widget is removed, and on "Lock now", on "Forget this server", and when the app learns that another phone was paired. The app locking itself after five minutes leaves it.
- **What it doesn't protect against:** anyone holding the unlocked phone reads the widget. Android and the launcher also keep what is drawn in memory, locked or not. The widget opts out of the lock screen (`not_keyguard`, on Android versions that know it).
- At midnight the phone is usually locked and the bucket can't be read, so the widget moves on to the new day a minute or two after the phone is next unlocked. The notes widget redraws then too while a note on it has a parcel, so "Arrives tomorrow" turns to today; a parcel's news reaches it when Nuo next syncs, not with the push. A sync that ends after the phone was locked can't write it either: the last copy stays until Nuo is next opened, unless it has titles or a calendar hidden since, when it is emptied. Past the last day it has, the agenda says "Open Nuo to update", never that a day is free.
- Before Android 9 the Keystore has no such key, so there is no widget.

## LLM gateway (D3)

- All inference goes through one module; nothing else may call OpenRouter.
- Every request carries `provider: { zdr: true, data_collection: "deny" }` (checked against OpenRouter's provider-routing docs). The request type has no provider field, so callers cannot override it.
- **Fail closed:** if no ZDR-eligible provider is available for the chosen model, the request errors out rather than falling back.
- **Retries:** temporary failures (failed connections, 429, 5xx, and "no endpoint matches your data policy") are retried up to 5 times with backoff (0.5 s doubling to 8 s, about 15 s at most). Each retry carries the same ZDR policy; errors such as 400, 401 or 402, other 404s (a mistyped model id), and timeouts, dropped responses and empty replies (which may already have been billed) are not retried.
- **Dictation** goes through the same module: the phone records a message, sends the audio to the server (`POST /v1/transcribe`), and the server sends it once to the chosen speech-to-text model with the same ZDR policy, so a model with no ZDR endpoint fails rather than falling back. The audio is held in memory for that one request and never written: not to disk, not to a vault, not to logs (which carry its size, length and cost only). The phone keeps the recording in memory only until its words are back, so a failed transcription can be tried again without speaking twice; one sent while the server can't be reached waits there too, and is gone if the app locks first. What is stored is the text, as an ordinary message flagged `dictated`. The app only offers speech models that OpenRouter lists with a ZDR endpoint.
- Prompts are built from query results and aggregates, not raw record dumps.
- Log request metadata (model, tokens, cost, latency) but never prompt or response bodies on the server.

## Parcels

- To say where a parcel is, the server asks the tracking service beside it (doc 05), which asks the carrier's own site; for post between countries it may ask the Universal Postal Union's too. They learn the tracking number, the server's IP address, and a postcode or the like if the carrier wants one and the user gave it. Nothing else of the note goes along. Carriers are asked only while the vaults are unlocked, every few hours, until the parcel arrives.
- The service has no database and runs as a user that can't reach the vaults. What it answers is checked and cut to size, and names, addresses and pick-up codes in it are dropped before anything is stored, in the calendar vault with the notes.
- The push that a parcel moved says what happened ("A parcel is out for delivery"), never which parcel, whose or what it's for. Its data holds the note's number, so a tap opens it.

## Agent code execution

The agent's `run_python` tool runs model-written code, so it is treated as untrusted. Each run is a fresh bubblewrap sandbox with no network, none of the server's files (data directory, vault files, device token), none of its environment or memory (the OpenRouter key), a read-only `/usr`, and limits on time, memory and file size. It sees only the files the turn gave it, in a RAM-backed scratch directory deleted after the run. Only the libraries in `server/python/requirements.txt` can be imported. Details in doc 04.

## In-flight encryption

- **Private tunnel** (WireGuard or Tailscale): server has no public API port; phone must be on the tunnel. Its key agreement is Curve25519, which a large quantum computer would break, so traffic recorded today could be read then. Hence the next layer.
- **Post-quantum TLS inside it** (`server/src/secure.rs`, the apps' `SecureLink`): TLS 1.3, keys agreed with X25519MLKEM768 and nothing else, AES-256-GCM or ChaCha20-Poly1305. Both X25519 and ML-KEM-768 have to be broken to read it.
  - **Who the server is:** an ML-DSA-65 key it makes on first start (`tls_key.der`, readable by the server's user only; it can't be under the passphrase, as it's needed while the vaults are locked). There's no certificate authority and nothing to renew. A device keeps the key's SHA-256 the first time it meets the server and refuses any other from then on, before sending anything, until it's paired anew. A signed-out phone takes a new key at the same address only after saying so and the user going on. Someone who stole the key could pose as the server from inside the tailnet, but not read recorded traffic.
  - **The first meeting is taken on trust,** inside the tailnet, as every call was before this. The key is shown in the settings of the phone and of the computer, and logged by the server as it starts (`key=`), to compare.
  - **Devices from before** go on in plain HTTP on the same port until updated; the server warns in its log. An updated device switches by the next time it is opened and never goes back. `plain_http = false` refuses plain HTTP, but for `/healthz`. The passphrase's key (setup, pairing) and a computer's code are never sent in plain HTTP by an updated app.
  - An `https://` address (someone's own proxy) uses that proxy's certificate and whatever it agrees on; this layer doesn't apply, and `plain_http` has to stay on, as the proxy speaks plain HTTP to the server.

Either way, add an application-layer layer of device authentication so a leaked URL is useless.

- Implemented (v0): a random 256-bit device token, returned once and stored only as its SHA-256. The phone gets one at setup, or later from `POST /v1/pair` by proving it knows the passphrase: it sends the master key derived from it, which the server checks against a vault without unlocking anything. Pairing revokes the previous token, and forgets the phones registered for push, so a lost phone gets no more notifications. Pairing attempts are taken one at a time. Each wrong key doubles the wait before the next attempt from the same address (1 s, up to 60 s, forgotten an hour after the last wrong key), on top of the Argon2id derivation each guess costs the guesser. The wait is per address so that a device sending wrong keys can't keep the phone from pairing; behind a local reverse proxy (`tailscale serve`, say) every caller would share one address, and one wait. Every route except `/healthz`, `/v1/kdf`, `/v1/setup` and `/v1/pair` requires the token. A signed-request scheme with a device key pair in the Android Keystore can replace it later.

- **Computers** pair beside the phone, with less: a computer's token reaches the calendar, the notes (with looking up their parcels), the docs and the chats started on a computer, and nothing else (no finance, health, other chats, settings, unlocking or locking). The limit is in the server's router, where every other route asks for the phone's token.
  - **Chats:** computers list, open and write in only the chats started on one of them; any other is answered as if it didn't exist, and so are the changes proposed in it. As every computer reads these chats, nothing else of the user's may get into one: the server gives Nuo only the calendar, notes and docs tools there (an allowlist, `Kind::Computer`), with no finances, health, other conversations or web, and of its memories and the user's skills only those the user switched on for computers on the phone, or that were written in such a chat. That stays so when the phone goes on with the chat. Switching one off, or taking words out of one, takes that out of the prompt of every computer's chat from its next message. What is already in a chat's messages stays there until the chat is deleted: what was said of it, what Nuo looked up or loaded there, and the notes that told it of a change. The switch is on the memory, not its wording: what Nuo adds to a shared one from the phone, computers' chats have too, so the card in the chat that says it changed has a computer on it. That there are others can still be told: a memory's number counts them all, and a skill can't take the name of one it can't see. And what is written in a computer's chat, the phone's chats have: whoever holds an unlocked, paired computer can leave Nuo a memory or a skill, which shows in the phone's pages and can be deleted there. What the user writes there, or a file they add from the phone and have Nuo read, computers do see. So a computer's token can also spend on the chat model, within each turn's budget.
  - **Pairing:** the phone asks for a one-time code (Settings, Computers), which is typed on the computer. A code has 40 random bits, lasts five minutes, works once, and stops after five wrong tries; it is kept in memory only. The computer never sees the passphrase or the master key, so it can't unlock the server: after a restart it waits for the phone to.
  - **Removing** one on the phone ends its access at once; the computer deletes what it kept the next time it reaches the server, which remembers the last 50 removed (by token hash, not name) to tell them. A server that merely doesn't know a computer, as after a restore, has it delete nothing. Pairing a new phone leaves the computers paired, so after losing a phone, check that list too.
  - The server keeps each computer's name, when it was added and its token's SHA-256 in `computers.json`, beside the phone's token hash. The names aren't encrypted: tokens are checked while the vaults are locked.
  - A computer can add a calendar from a link, which the server fetches: so its token can have the server ask any address it can reach, its own network's too. What comes back is only ever read as a calendar.

## Quantum computers

What one would break is public-key cryptography: RSA and elliptic curves. Symmetric ciphers and hashes with 256-bit keys keep about 128 bits, which is enough.

| What | With | Safe? |
|---|---|---|
| Vaults, copies on the devices, Keystore keys, passphrase | AES-256, HMAC, HKDF, Argon2id | Yes. A weak passphrase is still weak |
| Devices to server | TLS 1.3 with X25519MLKEM768 and ML-DSA-65 | Yes |
| A computer's key under Windows Hello | Hello's RSA-2048, wrapped again by the Windows sign-in (DPAPI) | Yes at rest, as far as the Windows password is strong, but not on a computer joined to a company's domain, where Windows keeps a spare of the sign-in's key under RSA. Hello offers nothing but RSA; a key from before is wrapped again at the next unlock |
| Server to OpenRouter, Firebase, calendar links and web pages | TLS, X25519MLKEM768 offered first | Where the other side has it. Not forced, as those that don't would stop working |
| Phone to OpenRouter (the public list of models) and Google (push) | Android's own TLS | Up to Android. No Nuo data in it: pushes carry no content |
| Signing in to Firebase, and signing the APK and the releases (see Updates) | RSA | No. Google and Android choose the first two; the releases use the APK's key. Forging them takes a quantum computer at the time; recording them now gains nothing |
| Server certificates of outside services | RSA, elliptic curves | No, for the same reasons. The web has none that are post-quantum yet |

## Updates

- The phone, the server and the Windows app update themselves from the project's GitHub releases. Each release's description (its version, and its files' SHA-256) is signed in CI with the app's signing key; the server and the Windows app have the public half built in and refuse anything else, and Android itself refuses an APK signed with another key. So someone who can only change files on GitHub can't get code onto a device. Someone who can push to `main`, or read the repository's secrets, can: that account needs its own strong protection.
- An older release can't be passed off as a new one: the version is signed too, and only a higher one is taken.
- GitHub sees each device's IP address and that it asked, nothing more: requests carry no sign-in, no name and no version.
- On the server, the updater runs as root to write the binary, with the vaults, the Windows drives and everything else but `/usr/local/bin` closed to it.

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
- App: `FLAG_SECURE` unless screenshots are allowed in Settings (off by default; on Android 13 and later the recents list stays blank either way), no cloud backup or phone-to-phone transfer of app data, re-lock after short background time (as in Strata).
