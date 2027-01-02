//! Push: notifications reach the phone while the app is closed, through
//! Firebase Cloud Messaging.
//!
//! - The phone registers its FCM token (`POST /v1/push/devices`).
//! - The user uploads their Firebase project's service account key once, as
//!   a setting (`firebase_service_account`); it is kept in the settings
//!   vault like the OpenRouter key.
//! - When Nuo sends a notification (`notify_user`), the server signs a
//!   short-lived token with that key, trades it for an access token at
//!   Google, and sends the notification to each registered phone. Android
//!   shows it even with the app closed; tapping it opens the app, which
//!   finds the conversation in the push's data.
//! - Calendar reminders go the same way when they fall due (see
//!   `reminders`). Each kind has its own Android channel, Nuo and Calendar,
//!   so the user can set them apart.
//! - A push that fails is tried again by the background loop (3 times, for
//!   an hour); a phone Firebase says is gone (the app was uninstalled) is
//!   forgotten. The app still fetches notifications itself
//!   (`GET /v1/notifications`), so nothing is lost when push isn't set up.

use std::sync::Mutex;

use base64::{
    Engine,
    engine::general_purpose::{STANDARD, URL_SAFE_NO_PAD},
};
use rusqlite::{Connection, params};
use secrecy::{ExposeSecret, SecretString};
use serde::Deserialize;
use serde_json::json;

use crate::vault::{Domain, VaultError, Vaults};

/// Where a push comes from: each has its own rows, and its own channel on
/// the phone.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Queue {
    /// Nuo's notifications (`notify_user`).
    Nuo,
    /// Calendar reminders.
    Calendar,
    /// Something happened to a parcel.
    Parcels,
}

impl Queue {
    fn items(self) -> &'static str {
        match self {
            Queue::Nuo => "notifications",
            Queue::Calendar => "calendar_reminders",
            Queue::Parcels => "parcel_news",
        }
    }
    fn deliveries(self) -> &'static str {
        match self {
            Queue::Nuo => "push_deliveries",
            Queue::Calendar => "calendar_reminder_deliveries",
            Queue::Parcels => "parcel_news_deliveries",
        }
    }
    fn column(self) -> &'static str {
        match self {
            Queue::Nuo => "notification_id",
            Queue::Calendar => "reminder_id",
            Queue::Parcels => "news_id",
        }
    }
    /// The Android channel it's shown in, as the app names it.
    pub fn channel(self) -> &'static str {
        match self {
            Queue::Nuo => "nuo",
            Queue::Calendar => "calendar",
            Queue::Parcels => "parcels",
        }
    }
    /// The app's drawable shown as its icon. The names and colours are the
    /// app's (`Push.show`), so a push looks the same drawn by Android (the
    /// app closed) or by the app (open).
    pub fn icon(self) -> &'static str {
        match self {
            Queue::Nuo => "ic_tab_nuo",
            Queue::Calendar => "ic_tab_calendar",
            Queue::Parcels => "ic_parcel",
        }
    }
    /// Its accent colour, `#rrggbb`.
    pub fn color(self) -> &'static str {
        match self {
            Queue::Nuo => "#006574",
            Queue::Calendar => "#D6407F",
            Queue::Parcels => "#B4690E",
        }
    }
}

/// One push: its queue and row.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Key {
    pub queue: Queue,
    pub id: i64,
}

impl Key {
    pub fn nuo(id: i64) -> Self {
        Key {
            queue: Queue::Nuo,
            id,
        }
    }
    pub fn calendar(id: i64) -> Self {
        Key {
            queue: Queue::Calendar,
            id,
        }
    }
    pub fn parcel(id: i64) -> Self {
        Key {
            queue: Queue::Parcels,
            id,
        }
    }
    /// The phone shows one notification per tag: a retry replaces, not repeats.
    fn tag(self) -> String {
        format!("{}-{}", self.queue.channel(), self.id)
    }
}

/// What a push says, and what the app needs when it's tapped.
#[derive(Debug, Clone, PartialEq)]
pub struct Outgoing {
    pub key: Key,
    pub title: String,
    pub body: String,
    pub data: Vec<(&'static str, String)>,
}

/// Kept with the notifications, in the chat vault.
pub const MIGRATION: &str = "
CREATE TABLE push_devices (
    token TEXT PRIMARY KEY,
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL
);
ALTER TABLE notifications ADD COLUMN pushed_at INTEGER;
ALTER TABLE notifications ADD COLUMN push_attempts INTEGER NOT NULL DEFAULT 0;
-- After a failed try, not before this: retries spread over the hour.
ALTER TABLE notifications ADD COLUMN push_next_at INTEGER;
-- Which phones each notification reached, so a retry goes only to the rest.
CREATE TABLE push_deliveries (
    notification_id INTEGER NOT NULL REFERENCES notifications(id) ON DELETE CASCADE,
    token TEXT NOT NULL,
    PRIMARY KEY (notification_id, token)
);
";

/// Whether a phone's app draws calendar reminders itself: only it can show one
/// in its event's colour and without the app's icon. An app from before
/// it could shows nothing for a push that it must draw, so it has to say it does.
pub const DRAWS_MIGRATION: &str =
    "ALTER TABLE push_devices ADD COLUMN draws_reminders INTEGER NOT NULL DEFAULT 0";

/// Firebase's API, where messages are sent.
pub const FCM_BASE: &str = "https://fcm.googleapis.com";
/// Tries for each notification.
pub const MAX_ATTEMPTS: i64 = 3;
/// How long after each failed try the next may be (ms): a short outage at
/// Google doesn't use them all up.
pub const RETRY_AFTER_MS: [i64; 3] = [2 * 60_000, 10 * 60_000, 30 * 60_000];
/// A notification older than this isn't pushed any more: by then it's news
/// the app will show when opened.
pub const PUSH_WITHIN_MS: i64 = 3_600_000;
/// Phones at most: a token is a phone's (or a reinstall's).
pub const MAX_DEVICES: i64 = 10;
/// FCM tokens are about 160 characters; far beyond any.
const MAX_TOKEN_CHARS: usize = 4096;

/// The parts of a Firebase service account key the server uses.
#[derive(Clone)]
pub struct ServiceAccount {
    pub project_id: String,
    pub client_email: String,
    pub token_uri: String,
    /// The private key, DER (PKCS#8).
    key: std::sync::Arc<ring::signature::RsaKeyPair>,
}

impl std::fmt::Debug for ServiceAccount {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("ServiceAccount")
            .field("project_id", &self.project_id)
            .field("client_email", &self.client_email)
            .finish_non_exhaustive()
    }
}

#[derive(Deserialize)]
struct KeyFile {
    #[serde(rename = "type")]
    kind: String,
    project_id: String,
    client_email: String,
    private_key: SecretString,
    #[serde(default)]
    token_uri: Option<String>,
}

const INVALID_KEY: &str = "firebase_service_account must be the JSON key file Firebase downloads \
                           (Project settings, Service accounts, Generate new private key)";

impl ServiceAccount {
    /// Read the key file Firebase downloads. The message never quotes it.
    pub fn parse(json: &str) -> Result<Self, &'static str> {
        let file: KeyFile = serde_json::from_str(json).map_err(|_| INVALID_KEY)?;
        if file.kind != "service_account"
            || file.project_id.trim().is_empty()
            || !file.client_email.contains('@')
        {
            return Err(INVALID_KEY);
        }
        let pem = file.private_key.expose_secret();
        let body: String = pem
            .lines()
            .filter(|l| !l.starts_with("-----"))
            .collect::<Vec<_>>()
            .concat();
        let der = zeroize::Zeroizing::new(STANDARD.decode(body.trim()).map_err(|_| INVALID_KEY)?);
        let key = ring::signature::RsaKeyPair::from_pkcs8(&der).map_err(|_| INVALID_KEY)?;
        let token_uri = file
            .token_uri
            .unwrap_or_else(|| "https://oauth2.googleapis.com/token".into());
        if !token_uri_allowed(&token_uri) {
            return Err(INVALID_KEY);
        }
        Ok(Self {
            project_id: file.project_id.trim().into(),
            client_email: file.client_email,
            token_uri,
            key: std::sync::Arc::new(key),
        })
    }

    /// The signed JWT traded for an access token (Google's OAuth "JWT
    /// bearer" grant), good for an hour from `now` (seconds).
    pub fn assertion(&self, now: i64) -> String {
        let header = URL_SAFE_NO_PAD.encode(br#"{"alg":"RS256","typ":"JWT"}"#);
        let claims = URL_SAFE_NO_PAD.encode(
            json!({
                "iss": self.client_email,
                "scope": "https://www.googleapis.com/auth/firebase.messaging",
                "aud": self.token_uri,
                "iat": now,
                "exp": now + 3600,
            })
            .to_string(),
        );
        let signed = format!("{header}.{claims}");
        let mut sig = vec![0; self.key.public().modulus_len()];
        self.key
            .sign(
                &ring::signature::RSA_PKCS1_SHA256,
                &ring::rand::SystemRandom::new(),
                signed.as_bytes(),
                &mut sig,
            )
            .expect("an RSA key signs");
        format!("{signed}.{}", URL_SAFE_NO_PAD.encode(sig))
    }
}

/// Google's sign-in, over HTTPS; or a stand-in on this machine, for tests.
fn token_uri_allowed(uri: &str) -> bool {
    let Ok(url) = reqwest::Url::parse(uri) else {
        return false;
    };
    if !url.username().is_empty() || url.password().is_some() {
        return false;
    }
    matches!(
        (url.scheme(), url.host_str()),
        ("https", Some("oauth2.googleapis.com")) | ("http", Some("127.0.0.1"))
    )
}

/// Remember a phone's FCM token; at most [`MAX_DEVICES`], the oldest
/// forgotten past that. `draws`: its app draws calendar reminders itself.
pub fn register(conn: &Connection, token: &str, draws: bool, now: i64) -> Result<(), &'static str> {
    let token = token.trim();
    if token.is_empty()
        || token.len() > MAX_TOKEN_CHARS
        || !token.bytes().all(|b| b.is_ascii_graphic())
    {
        return Err("token must be the FCM registration token the app got from Firebase");
    }
    let run = || -> rusqlite::Result<()> {
        conn.execute(
            "INSERT INTO push_devices (token, draws_reminders, created_at, updated_at) VALUES (?1, ?2, ?3, ?3)
             ON CONFLICT (token) DO UPDATE SET
               updated_at = excluded.updated_at, draws_reminders = excluded.draws_reminders",
            params![token, draws, now],
        )?;
        conn.execute(
            "DELETE FROM push_devices WHERE token NOT IN
               (SELECT token FROM push_devices ORDER BY updated_at DESC LIMIT ?1)",
            [MAX_DEVICES],
        )?;
        Ok(())
    };
    run().map_err(|e| {
        tracing::error!(error = %e, "push device not saved");
        "the device couldn't be saved"
    })
}

pub fn forget(conn: &Connection, token: &str) -> rusqlite::Result<bool> {
    Ok(conn.execute("DELETE FROM push_devices WHERE token = ?1", [token.trim()])? > 0)
}

/// Forget every phone: another was paired, and one that is cut off (lost,
/// say) must not go on getting notifications. The new one registers when
/// its app opens. A vault from before push has none to forget.
pub fn forget_all(conn: &Connection) -> rusqlite::Result<usize> {
    let there: bool = conn.query_row(
        "SELECT EXISTS (SELECT 1 FROM sqlite_schema WHERE name = 'push_devices')",
        [],
        |r| r.get(0),
    )?;
    if !there {
        return Ok(0);
    }
    conn.execute("DELETE FROM push_devices", [])
}

/// The phones whose app draws calendar reminders itself.
fn drawing(conn: &Connection) -> rusqlite::Result<Vec<String>> {
    conn.prepare("SELECT token FROM push_devices WHERE draws_reminders = 1")?
        .query_map([], |r| r.get(0))?
        .collect()
}

pub fn devices(conn: &Connection) -> rusqlite::Result<Vec<String>> {
    conn.prepare("SELECT token FROM push_devices ORDER BY updated_at DESC")?
        .query_map([], |r| r.get(0))?
        .collect()
}

/// Pushes still to send: calendar reminders (see `reminders::pending`),
/// parcels' news, then notifications not pushed, tried fewer than [`MAX_ATTEMPTS`] times,
/// sent within [`PUSH_WITHIN_MS`], not read.
pub fn pending(conn: &Connection, now: i64) -> rusqlite::Result<Vec<Outgoing>> {
    let mut out = crate::reminders::pending(conn, now)?;
    out.extend(crate::parcels::pending(conn, now)?);
    let nuo = conn
        .prepare(
            "SELECT id, conversation_id, title, body FROM notifications
             WHERE pushed_at IS NULL AND read_at IS NULL AND push_attempts < ?1 AND created_at > ?2
               AND (push_next_at IS NULL OR push_next_at <= ?3)
             ORDER BY id",
        )?
        .query_map(params![MAX_ATTEMPTS, now - PUSH_WITHIN_MS, now], |r| {
            let id: i64 = r.get(0)?;
            let mut data = vec![("notification_id", id.to_string())];
            if let Some(c) = r.get::<_, Option<i64>>(1)? {
                data.push(("conversation_id", c.to_string()));
            }
            Ok(Outgoing {
                key: Key::nuo(id),
                title: r.get(2)?,
                body: r.get(3)?,
                data,
            })
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    out.extend(nuo);
    Ok(out)
}

/// The phones of `devices` push `key` hasn't reached yet.
pub fn undelivered(
    conn: &Connection,
    key: Key,
    devices: &[String],
) -> rusqlite::Result<Vec<String>> {
    let q = key.queue;
    let mut stmt = conn.prepare(&format!(
        "SELECT EXISTS (SELECT 1 FROM {} WHERE {} = ?1 AND token = ?2)",
        q.deliveries(),
        q.column()
    ))?;
    let mut left = Vec::new();
    for d in devices {
        if !stmt.query_row(params![key.id, d], |r| r.get::<_, bool>(0))? {
            left.push(d.clone());
        }
    }
    Ok(left)
}

/// One round's results for push `key`: the phones it reached, those
/// Firebase says are gone (forgotten), and whether any failed (tried again
/// later, for those only). Reached by every phone: it is pushed.
pub fn pushed(
    conn: &Connection,
    key: Key,
    reached: &[String],
    gone: &[String],
    failed: bool,
    now: i64,
) -> rusqlite::Result<()> {
    let (q, id) = (key.queue, key.id);
    let tx = conn.unchecked_transaction()?;
    for d in reached {
        tx.execute(
            &format!(
                "INSERT OR IGNORE INTO {} ({}, token) VALUES (?1, ?2)",
                q.deliveries(),
                q.column()
            ),
            params![id, d],
        )?;
    }
    for d in gone {
        forget(&tx, d)?;
    }
    if failed {
        let tried: i64 = tx.query_row(
            &format!("SELECT push_attempts FROM {} WHERE id = ?1", q.items()),
            [id],
            |r| r.get(0),
        )?;
        let wait = RETRY_AFTER_MS[(tried.max(0) as usize).min(RETRY_AFTER_MS.len() - 1)];
        tx.execute(
            &format!(
                "UPDATE {} SET push_attempts = push_attempts + 1, push_next_at = ?2 WHERE id = ?1",
                q.items()
            ),
            params![id, now + wait],
        )?;
    } else {
        tx.execute(
            &format!("UPDATE {} SET pushed_at = ?2 WHERE id = ?1", q.items()),
            params![id, now],
        )?;
    }
    tx.commit()
}

/// Why one push failed.
#[derive(Debug, thiserror::Error)]
pub enum PushError {
    /// The phone's token is no longer valid: forget it.
    #[error("the device is no longer registered")]
    Gone,
    /// The key, not the phone: Firebase refused its access token. Nothing
    /// more is sent this round, and no phone is forgotten.
    #[error("{0}")]
    Key(String),
    /// The phone's token is another Firebase project's than the key's: a
    /// phone left from another build of the app if the key reaches other
    /// phones, or the wrong key if it reaches none.
    #[error("the token is another Firebase project's")]
    Mismatch,
    #[error("{0}")]
    Failed(String),
}

/// Firebase's errorCodes in an error answer.
fn error_codes(body: &serde_json::Value) -> Vec<&str> {
    body["error"]["details"]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(|d| d["errorCode"].as_str())
        .collect()
}

/// Firebase's answer says the phone's token will never work again: the app
/// was uninstalled (`UNREGISTERED`), or the token isn't one. Not
/// `SENDER_ID_MISMATCH`: that is the key's project, not the phone.
fn token_gone(status: reqwest::StatusCode, body: &serde_json::Value) -> bool {
    let codes = error_codes(body);
    if codes.contains(&"UNREGISTERED") {
        return true;
    }
    // A token that isn't one is refused as an invalid argument naming it.
    status == reqwest::StatusCode::BAD_REQUEST
        && codes.contains(&"INVALID_ARGUMENT")
        && body["error"]["message"]
            .as_str()
            .is_some_and(|m| m.to_ascii_lowercase().contains("registration token"))
}

/// Sends pushes, one round at a time, keeping Google's access token while
/// it lasts.
pub struct Pusher {
    http: reqwest::Client,
    base: String,
    /// The access token, for the account that got it, and when it expires (seconds).
    token: Mutex<Option<(String, String, i64)>>,
    /// One round at a time, so a notification isn't pushed twice.
    round: tokio::sync::Mutex<()>,
    /// After a problem with the key or Google's sign-in, no round before
    /// this (ms): the next tries come every few minutes, not every tick.
    cool_until: Mutex<i64>,
}

/// How long the rounds wait after a problem with the key or the sign-in.
pub const KEY_COOLDOWN_MS: i64 = 5 * 60_000;

impl Default for Pusher {
    fn default() -> Self {
        Self::new(FCM_BASE)
    }
}

impl Pusher {
    /// Sending to `base` (Firebase's API, or a stand-in in tests).
    pub fn new(base: &str) -> Self {
        Self {
            http: reqwest::Client::builder()
                .timeout(std::time::Duration::from_secs(20))
                .build()
                .expect("the HTTP client builds"),
            base: base.trim_end_matches('/').into(),
            token: Mutex::new(None),
            round: tokio::sync::Mutex::new(()),
            cool_until: Mutex::new(0),
        }
    }

    async fn access_token(&self, account: &ServiceAccount) -> Result<String, PushError> {
        let now = chrono::Utc::now().timestamp();
        if let Some((email, token, expires)) = self.token.lock().unwrap().as_ref()
            && *email == account.client_email
            && *expires > now + 60
        {
            return Ok(token.clone());
        }
        #[derive(Deserialize)]
        struct Granted {
            access_token: String,
            #[serde(default)]
            expires_in: Option<i64>,
        }
        let res = self
            .http
            .post(&account.token_uri)
            // The assertion is base64url and dots: nothing in it to escape.
            .header("content-type", "application/x-www-form-urlencoded")
            .body(format!(
                "grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Ajwt-bearer&assertion={}",
                account.assertion(now)
            ))
            .send()
            .await
            .map_err(|e| PushError::Failed(format!("Google's sign-in can't be reached: {e}")))?;
        if !res.status().is_success() {
            return Err(PushError::Failed(format!(
                "Google refused the service account key ({})",
                res.status()
            )));
        }
        let granted: Granted = res
            .json()
            .await
            .map_err(|_| PushError::Failed("Google's sign-in answered oddly".into()))?;
        let expires = now + granted.expires_in.unwrap_or(3600);
        *self.token.lock().unwrap() = Some((
            account.client_email.clone(),
            granted.access_token.clone(),
            expires,
        ));
        Ok(granted.access_token)
    }

    /// Push `n` to the phone with FCM token `device`. `drawn`: the app draws
    /// it, so it goes as data alone, which Android hands to the app even closed.
    pub async fn send(
        &self,
        account: &ServiceAccount,
        access: &str,
        device: &str,
        n: &Outgoing,
        drawn: bool,
    ) -> Result<(), PushError> {
        let mut data = json!({"kind": n.key.queue.channel()});
        for (k, v) in &n.data {
            data[*k] = json!(v);
        }
        let mut message = json!({"token": device, "android": {"priority": "high"}});
        if drawn {
            data["title"] = json!(n.title);
            data["body"] = json!(n.body);
        } else {
            message["notification"] = json!({"title": n.title});
            if !n.body.is_empty() {
                message["notification"]["body"] = json!(n.body);
            }
            // One per push, so a retry replaces rather than repeats it;
            // in its kind's channel, with its icon and colour.
            message["android"]["notification"] = json!({
                "tag": n.key.tag(),
                "channel_id": n.key.queue.channel(),
                "icon": n.key.queue.icon(),
                "color": n.key.queue.color(),
            });
        }
        message["data"] = data;
        let message = json!({"message": message});
        let url = format!(
            "{}/v1/projects/{}/messages:send",
            self.base, account.project_id
        );
        let res = self
            .http
            .post(url)
            .bearer_auth(access)
            .json(&message)
            .send()
            .await
            .map_err(|e| PushError::Failed(format!("Firebase can't be reached: {e}")))?;
        let status = res.status();
        if status.is_success() {
            return Ok(());
        }
        let body: serde_json::Value = res.json().await.unwrap_or_default();
        if token_gone(status, &body) {
            return Err(PushError::Gone);
        }
        let why = body["error"]["message"].as_str().unwrap_or_default();
        if status == reqwest::StatusCode::UNAUTHORIZED {
            *self.token.lock().unwrap() = None;
            return Err(PushError::Key(format!(
                "Firebase refused the access token: {why}"
            )));
        }
        if error_codes(&body).contains(&"SENDER_ID_MISMATCH") {
            return Err(PushError::Mismatch);
        }
        Err(PushError::Failed(format!(
            "Firebase answered {status}: {why}"
        )))
    }

    /// The key changed: what was learnt about the old one (its access token,
    /// a wait after its problems) no longer holds.
    pub fn key_changed(&self) {
        *self.token.lock().unwrap() = None;
        *self.cool_until.lock().unwrap() = 0;
    }

    /// A round is going.
    pub fn busy(&self) -> bool {
        self.round.try_lock().is_err()
    }

    /// Push every notification still to push to every registered phone it
    /// hasn't reached. Nothing happens without a key or a phone. Each
    /// notification's results are saved as they come. Returns how many
    /// notifications reached every phone.
    pub async fn flush(&self, vaults: &std::sync::Arc<Vaults>) -> usize {
        let _one = self.round.lock().await;
        let now = chrono::Utc::now().timestamp_millis();
        if now < *self.cool_until.lock().unwrap() {
            return 0;
        }
        let cool = || *self.cool_until.lock().unwrap() = now + KEY_COOLDOWN_MS;
        let v = vaults.clone();
        let found = tokio::task::spawn_blocking(move || -> Result<_, VaultError> {
            let settings = v.with_conn(Domain::Settings, crate::settings::load)?;
            let Some(account) = settings.firebase_service_account() else {
                return Ok(None);
            };
            let todo = v.with_conn(Domain::Chat, |c| {
                let devices = devices(c)?;
                let drawing = drawing(c)?;
                let mut todo = Vec::new();
                for n in pending(c, now)? {
                    let left = undelivered(c, n.key, &devices)?;
                    // Some phone already has it: the key worked for it.
                    let reached_before = left.len() < devices.len();
                    todo.push((n, left, reached_before));
                }
                Ok((todo, drawing))
            })?;
            Ok(Some((account, todo)))
        })
        .await;
        let Ok(Ok(Some((account, (todo, drawing))))) = found else {
            return 0;
        };
        if todo.iter().all(|(_, left, _)| left.is_empty()) {
            return 0;
        }
        // One sign-in for the round. Without it nothing was sent: no try is
        // counted, and the next round signs in again.
        let access = match self.access_token(&account).await {
            Ok(a) => a,
            Err(e) => {
                tracing::warn!(error = %e, "push sign-in failed");
                cool();
                return 0;
            }
        };
        let mut sent = 0;
        // Phones not to send to again this round: gone, or another project's.
        let mut skip: Vec<String> = Vec::new();
        let mut stop = false;
        // The key reached a phone this round.
        let mut reached_any = false;
        for (n, left, reached_before) in todo {
            if left.is_empty() || stop {
                continue;
            }
            let mut reached = Vec::new();
            let mut gone_now = Vec::new();
            let mut failed = false;
            let mut mismatched = Vec::new();
            for d in left.iter().filter(|d| !skip.contains(d)) {
                let drawn = n.key.queue == Queue::Calendar && drawing.contains(d);
                match self.send(&account, &access, d, &n, drawn).await {
                    Ok(()) => reached.push(d.clone()),
                    Err(PushError::Gone) => gone_now.push(d.clone()),
                    Err(PushError::Mismatch) => mismatched.push(d.clone()),
                    Err(PushError::Failed(why)) => {
                        tracing::warn!(push = n.key.id, why, "push failed");
                        failed = true;
                    }
                    // Every send would fail the same way: the round stops here.
                    Err(PushError::Key(why)) => {
                        tracing::warn!(why, "push stopped");
                        failed = true;
                        stop = true;
                        cool();
                        break;
                    }
                }
            }
            reached_any |= !reached.is_empty();
            if !mismatched.is_empty() {
                if !reached_any && !reached_before {
                    // No phone takes this key: the key is likely the wrong
                    // project's. Nothing is forgotten or counted; the round stops.
                    tracing::warn!("push stopped: no phone takes the key's Firebase project");
                    cool();
                    // Phones found gone are still forgotten; nothing else is kept.
                    if !gone_now.is_empty() {
                        let v = vaults.clone();
                        let _ = tokio::task::spawn_blocking(move || {
                            v.with_conn(Domain::Chat, |c| {
                                gone_now.iter().try_for_each(|d| forget(c, d).map(|_| ()))
                            })
                        })
                        .await;
                    }
                    break;
                }
                // The key works for other phones: these are left from another build.
                gone_now.extend(mismatched);
            }
            if !failed && !reached.is_empty() {
                sent += 1;
            }
            skip.extend(gone_now.iter().cloned());
            let v = vaults.clone();
            let saved = tokio::task::spawn_blocking(move || {
                v.with_conn(Domain::Chat, |c| {
                    pushed(c, n.key, &reached, &gone_now, failed, now)
                })
            })
            .await;
            if !matches!(saved, Ok(Ok(()))) {
                tracing::warn!(push = n.key.id, "push results not saved");
            }
        }
        sent
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    pub const TEST_KEY: &str = include_str!("../tests/fixtures/test_service_account_key.pem");

    pub fn key_file(token_uri: &str) -> String {
        json!({
            "type": "service_account",
            "project_id": "nuo-test",
            "private_key_id": "abc",
            "private_key": TEST_KEY,
            "client_email": "firebase-adminsdk@nuo-test.iam.gserviceaccount.com",
            "token_uri": token_uri,
        })
        .to_string()
    }

    fn db() -> Connection {
        let c = Connection::open_in_memory().unwrap();
        c.execute_batch("CREATE TABLE conversations (id INTEGER PRIMARY KEY);")
            .unwrap();
        c.execute_batch(crate::notifications::MIGRATION).unwrap();
        c.execute_batch(MIGRATION).unwrap();
        c.execute_batch(DRAWS_MIGRATION).unwrap();
        c.execute_batch(crate::reminders::MIGRATION).unwrap();
        c.execute_batch(crate::reminders::TINT_MIGRATION).unwrap();
        c.execute_batch(crate::parcels::PUSH_MIGRATION).unwrap();
        c
    }

    #[test]
    fn a_service_account_key_is_read_and_signs_tokens() {
        let a = ServiceAccount::parse(&key_file("https://oauth2.googleapis.com/token")).unwrap();
        assert_eq!(a.project_id, "nuo-test");
        let jwt = a.assertion(1_000);
        let parts: Vec<&str> = jwt.split('.').collect();
        assert_eq!(parts.len(), 3);
        let claims: serde_json::Value =
            serde_json::from_slice(&URL_SAFE_NO_PAD.decode(parts[1]).unwrap()).unwrap();
        assert_eq!(
            claims["iss"],
            "firebase-adminsdk@nuo-test.iam.gserviceaccount.com"
        );
        assert_eq!(claims["aud"], "https://oauth2.googleapis.com/token");
        assert_eq!(claims["exp"], 4_600);
        // The signature checks out with the key's public half.
        let public = ring::signature::UnparsedPublicKey::new(
            &ring::signature::RSA_PKCS1_2048_8192_SHA256,
            a.key.public().as_ref().to_vec(),
        );
        let sig = URL_SAFE_NO_PAD.decode(parts[2]).unwrap();
        public
            .verify(format!("{}.{}", parts[0], parts[1]).as_bytes(), &sig)
            .unwrap();
        // No key quoted in its Debug.
        assert!(!format!("{a:?}").contains("PRIVATE"));
    }

    #[test]
    fn anything_but_a_service_account_key_is_refused() {
        let good: serde_json::Value =
            serde_json::from_str(&key_file("https://oauth2.googleapis.com/token")).unwrap();
        let mut bad = vec!["not json".to_string(), "{}".to_string()];
        for (field, value) in [
            ("type", json!("authorized_user")),
            (
                "private_key",
                json!("-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----"),
            ),
            ("client_email", json!("nobody")),
            ("token_uri", json!("http://evil.example/token")),
            ("token_uri", json!("http://127.0.0.1.evil.example/token")),
            ("token_uri", json!("http://127.0.0.1@evil.example/token")),
            ("token_uri", json!("https://evil.example/token")),
        ] {
            let mut v = good.clone();
            v[field] = value;
            bad.push(v.to_string());
        }
        for b in bad {
            assert_eq!(ServiceAccount::parse(&b).unwrap_err(), INVALID_KEY, "{b}");
        }
    }

    #[test]
    fn only_a_token_that_can_never_work_is_forgotten() {
        use reqwest::StatusCode as S;
        let err = |status: &str, code: &str, message: &str| {
            json!({"error": {"status": status, "message": message,
                "details": [{"@type": "type.googleapis.com/google.firebase.fcm.v1.FcmError", "errorCode": code}]}})
        };
        assert!(token_gone(
            S::NOT_FOUND,
            &err(
                "NOT_FOUND",
                "UNREGISTERED",
                "Requested entity was not found."
            )
        ));
        // The key's project, not the phone: kept.
        assert!(!token_gone(
            S::FORBIDDEN,
            &err(
                "PERMISSION_DENIED",
                "SENDER_ID_MISMATCH",
                "SenderId mismatch"
            )
        ));
        assert!(token_gone(
            S::BAD_REQUEST,
            &err(
                "INVALID_ARGUMENT",
                "INVALID_ARGUMENT",
                "The registration token is not a valid FCM registration token"
            )
        ));
        // Not about the phone: the payload, the project, Firebase itself.
        assert!(!token_gone(
            S::BAD_REQUEST,
            &err(
                "INVALID_ARGUMENT",
                "INVALID_ARGUMENT",
                "Invalid value at 'message.android.priority'"
            )
        ));
        assert!(!token_gone(
            S::NOT_FOUND,
            &json!({"error": {"message": "Requested entity was not found."}})
        ));
        assert!(!token_gone(
            S::SERVICE_UNAVAILABLE,
            &err("UNAVAILABLE", "UNAVAILABLE", "")
        ));
        assert!(!token_gone(S::NOT_FOUND, &json!(null)));
    }

    #[test]
    fn a_retry_goes_only_to_the_phones_not_reached() {
        let c = db();
        let n = crate::notifications::send(&c, None, "Rent is due", "", 1_000).unwrap();
        let phones = vec!["a".to_string(), "b".to_string(), "c".to_string()];
        for p in &phones {
            register(&c, p, false, 0).unwrap();
        }
        pushed(
            &c,
            Key::nuo(n.id),
            &["a".into()],
            &["c".into()],
            true,
            2_000,
        )
        .unwrap();
        assert_eq!(devices(&c).unwrap().len(), 2, "c forgotten");
        assert_eq!(
            undelivered(&c, Key::nuo(n.id), &devices(&c).unwrap()).unwrap(),
            ["b"]
        );
        assert!(pending(&c, 2_000).unwrap().is_empty(), "not again at once");
        let retry = 2_000 + RETRY_AFTER_MS[0];
        assert_eq!(pending(&c, retry).unwrap().len(), 1);
        pushed(&c, Key::nuo(n.id), &["b".into()], &[], false, retry).unwrap();
        assert!(pending(&c, retry).unwrap().is_empty());
        assert!(undelivered(&c, Key::nuo(n.id), &phones).unwrap() == ["c"]);
    }

    #[test]
    fn phones_are_remembered_up_to_ten() {
        let c = db();
        assert!(register(&c, "", false, 0).is_err());
        assert!(register(&c, "has space", false, 0).is_err());
        for i in 0..12 {
            register(&c, &format!("token-{i}"), false, i).unwrap();
        }
        register(&c, "token-5", false, 100).unwrap();
        let d = devices(&c).unwrap();
        assert_eq!(d.len(), 10);
        assert_eq!(d[0], "token-5");
        assert!(!d.contains(&"token-1".to_string()), "the oldest forgotten");
        assert!(forget(&c, "token-5").unwrap());
        assert!(!forget(&c, "token-5").unwrap());
    }

    #[test]
    fn a_notification_is_pushed_until_it_goes_out_or_gives_up() {
        let c = db();
        let n = crate::notifications::send(&c, None, "Rent is due", "", 1_000).unwrap();
        // Each failed try waits longer before the next.
        let mut at = 2_000;
        for wait in RETRY_AFTER_MS {
            assert_eq!(pending(&c, at).unwrap().len(), 1);
            pushed(&c, Key::nuo(n.id), &[], &[], true, at).unwrap();
            assert!(
                pending(&c, at + wait - 1).unwrap().is_empty(),
                "waits {wait}"
            );
            at += wait;
        }
        assert!(pending(&c, at).unwrap().is_empty(), "given up");
        let m = crate::notifications::send(&c, None, "Parcel arrived", "", at).unwrap();
        assert!(
            pending(&c, at + PUSH_WITHIN_MS).unwrap().is_empty(),
            "too old"
        );
        pushed(&c, Key::nuo(m.id), &[], &[], false, at).unwrap();
        assert!(pending(&c, at).unwrap().is_empty(), "sent");
        let r = crate::notifications::send(&c, None, "Read already", "", at).unwrap();
        crate::notifications::mark_read(&c, r.id, at).unwrap();
        assert!(pending(&c, at).unwrap().is_empty(), "read in the app");
    }
}
