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

use crate::{
    notifications::Notification,
    vault::{Domain, VaultError, Vaults},
};

/// Kept with the notifications, in the chat vault.
pub const MIGRATION: &str = "
CREATE TABLE push_devices (
    token TEXT PRIMARY KEY,
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL
);
ALTER TABLE notifications ADD COLUMN pushed_at INTEGER;
ALTER TABLE notifications ADD COLUMN push_attempts INTEGER NOT NULL DEFAULT 0;
";

/// Firebase's API, where messages are sent.
pub const FCM_BASE: &str = "https://fcm.googleapis.com";
/// Tries for each notification.
pub const MAX_ATTEMPTS: i64 = 3;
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
        if !token_uri.starts_with("https://") && !token_uri.starts_with("http://127.0.0.1") {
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

/// Remember a phone's FCM token; at most [`MAX_DEVICES`], the oldest
/// forgotten past that.
pub fn register(conn: &Connection, token: &str, now: i64) -> Result<(), &'static str> {
    let token = token.trim();
    if token.is_empty()
        || token.len() > MAX_TOKEN_CHARS
        || !token.bytes().all(|b| b.is_ascii_graphic())
    {
        return Err("token must be the FCM registration token the app got from Firebase");
    }
    let run = || -> rusqlite::Result<()> {
        conn.execute(
            "INSERT INTO push_devices (token, created_at, updated_at) VALUES (?1, ?2, ?2)
             ON CONFLICT (token) DO UPDATE SET updated_at = excluded.updated_at",
            params![token, now],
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

pub fn devices(conn: &Connection) -> rusqlite::Result<Vec<String>> {
    conn.prepare("SELECT token FROM push_devices ORDER BY updated_at DESC")?
        .query_map([], |r| r.get(0))?
        .collect()
}

/// Notifications still to push: not pushed, tried fewer than
/// [`MAX_ATTEMPTS`] times, sent within [`PUSH_WITHIN_MS`], not read.
pub fn pending(conn: &Connection, now: i64) -> rusqlite::Result<Vec<Notification>> {
    conn.prepare(
        "SELECT id, conversation_id, title, body, created_at, read_at FROM notifications
         WHERE pushed_at IS NULL AND read_at IS NULL AND push_attempts < ?1 AND created_at > ?2
         ORDER BY id",
    )?
    .query_map(params![MAX_ATTEMPTS, now - PUSH_WITHIN_MS], |r| {
        Ok(Notification {
            id: r.get(0)?,
            conversation_id: r.get(1)?,
            title: r.get(2)?,
            body: r.get(3)?,
            created_at: r.get(4)?,
            read_at: r.get(5)?,
        })
    })?
    .collect()
}

/// Pushes went out (`ok`), or failed this time.
pub fn pushed(conn: &Connection, id: i64, ok: bool, now: i64) -> rusqlite::Result<()> {
    if ok {
        conn.execute(
            "UPDATE notifications SET pushed_at = ?2 WHERE id = ?1",
            params![id, now],
        )?;
    } else {
        conn.execute(
            "UPDATE notifications SET push_attempts = push_attempts + 1 WHERE id = ?1",
            [id],
        )?;
    }
    Ok(())
}

/// Why one push failed.
#[derive(Debug, thiserror::Error)]
pub enum PushError {
    /// The phone's token is no longer valid: forget it.
    #[error("the device is no longer registered")]
    Gone,
    #[error("{0}")]
    Failed(String),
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
}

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

    /// Push `n` to the phone with FCM token `device`.
    pub async fn send(
        &self,
        account: &ServiceAccount,
        device: &str,
        n: &Notification,
    ) -> Result<(), PushError> {
        let access = self.access_token(account).await?;
        let mut data = json!({"notification_id": n.id.to_string()});
        if let Some(c) = n.conversation_id {
            data["conversation_id"] = json!(c.to_string());
        }
        let mut notification = json!({"title": n.title});
        if !n.body.is_empty() {
            notification["body"] = json!(n.body);
        }
        let message = json!({"message": {
            "token": device,
            "notification": notification,
            "data": data,
            "android": {
                "priority": "high",
                // One per notification, so a retry replaces rather than repeats it.
                "notification": {"tag": format!("nuo-{}", n.id)},
            },
        }});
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
        let body = res.text().await.unwrap_or_default();
        if status == reqwest::StatusCode::NOT_FOUND || body.contains("UNREGISTERED") {
            return Err(PushError::Gone);
        }
        if status == reqwest::StatusCode::UNAUTHORIZED {
            *self.token.lock().unwrap() = None;
        }
        Err(PushError::Failed(format!("Firebase answered {status}")))
    }

    /// Push every notification still to push to every registered phone.
    /// Nothing happens without a key or a phone. Returns how many
    /// notifications went out.
    pub async fn flush(&self, vaults: &std::sync::Arc<Vaults>) -> usize {
        let _one = self.round.lock().await;
        let now = chrono::Utc::now().timestamp_millis();
        let v = vaults.clone();
        let found = tokio::task::spawn_blocking(move || -> Result<_, VaultError> {
            let settings = v.with_conn(Domain::Settings, crate::settings::load)?;
            let Some(account) = settings.firebase_service_account() else {
                return Ok(None);
            };
            let (todo, devices) =
                v.with_conn(Domain::Chat, |c| Ok((pending(c, now)?, devices(c)?)))?;
            Ok(Some((account, todo, devices)))
        })
        .await;
        let Ok(Ok(Some((account, todo, devices)))) = found else {
            return 0;
        };
        if todo.is_empty() || devices.is_empty() {
            return 0;
        }
        let mut sent = 0;
        let mut gone: Vec<String> = Vec::new();
        let mut outcomes = Vec::new();
        for n in &todo {
            let mut failed = false;
            let mut reached = false;
            for d in &devices {
                if gone.contains(d) {
                    continue;
                }
                match self.send(&account, d, n).await {
                    Ok(()) => reached = true,
                    Err(PushError::Gone) => gone.push(d.clone()),
                    Err(PushError::Failed(why)) => {
                        tracing::warn!(notification = n.id, why, "push failed");
                        failed = true;
                    }
                }
            }
            // Every phone reached or gone: done. Any failed: tried again later.
            if reached && !failed {
                sent += 1;
            }
            outcomes.push((n.id, !failed));
        }
        let v = vaults.clone();
        let saved = tokio::task::spawn_blocking(move || {
            v.with_conn(Domain::Chat, |c| {
                for d in &gone {
                    forget(c, d)?;
                }
                for (id, ok) in outcomes {
                    pushed(c, id, ok, now)?;
                }
                Ok(())
            })
        })
        .await;
        if !matches!(saved, Ok(Ok(()))) {
            tracing::warn!("push results not saved");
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
    fn phones_are_remembered_up_to_ten() {
        let c = db();
        assert!(register(&c, "", 0).is_err());
        assert!(register(&c, "has space", 0).is_err());
        for i in 0..12 {
            register(&c, &format!("token-{i}"), i).unwrap();
        }
        register(&c, "token-5", 100).unwrap();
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
        assert_eq!(pending(&c, 2_000).unwrap().len(), 1);
        for _ in 0..MAX_ATTEMPTS {
            pushed(&c, n.id, false, 2_000).unwrap();
        }
        assert!(pending(&c, 2_000).unwrap().is_empty(), "given up");
        let m = crate::notifications::send(&c, None, "Parcel arrived", "", 3_000).unwrap();
        assert!(
            pending(&c, 3_000 + PUSH_WITHIN_MS).unwrap().is_empty(),
            "too old"
        );
        pushed(&c, m.id, true, 4_000).unwrap();
        assert!(pending(&c, 4_000).unwrap().is_empty(), "sent");
        let r = crate::notifications::send(&c, None, "Read already", "", 5_000).unwrap();
        crate::notifications::mark_read(&c, r.id, 5_000).unwrap();
        assert!(pending(&c, 5_000).unwrap().is_empty(), "read in the app");
    }
}
