//! Installing newer releases of the server: `nuo-server update`, run as root
//! by the `nuo-update` timer (docs/05-home-server.md). It only replaces the
//! binary on the disk; the running server notices and moves over to it at a
//! quiet moment (see `restart`).
//!
//! A release is installed only if its description is signed with the key the
//! phone's app is signed with, and the file matches it: GitHub alone, or
//! someone who gets into it, can't put a binary here.

use std::{
    io::Write,
    os::unix::fs::PermissionsExt,
    path::{Path, PathBuf},
    process::Command,
    time::Duration,
};

use anyhow::{Context, bail, ensure};
use base64::{Engine, engine::general_purpose::STANDARD};
use serde::Deserialize;
use sha2::{Digest, Sha256};

const PRODUCT: &str = "nuo-server";
/// Which of a release's files is this machine's.
const PLATFORM: &str = "linux-x86_64";
const TAG: &str = "server-";
/// The public half of the app's signing key (PKCS#1, DER).
const KEY: &[u8] = include_bytes!("update_key.der");
/// Far bigger than the server: anything over it is a mistake.
const MAX_BINARY: u64 = 300 * 1024 * 1024;
const MAX_TEXT: u64 = 1024 * 1024;

/// Where releases are, and the key they're signed with.
pub struct Source {
    pub tags: String,
    pub downloads: String,
    pub key: Vec<u8>,
}

impl Default for Source {
    fn default() -> Self {
        Self {
            tags: format!("https://api.github.com/repos/alayshoo/nuo/git/matching-refs/tags/{TAG}"),
            downloads: "https://github.com/alayshoo/nuo/releases/download".into(),
            key: KEY.into(),
        }
    }
}

/// MAJOR.MINOR.PATCH, in the order they count up.
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
pub struct Version(u64, u64, u64);

impl Version {
    pub fn parse(s: &str) -> Option<Self> {
        let mut parts = s.split('.').map(|p| {
            p.bytes()
                .all(|b| b.is_ascii_digit())
                .then(|| p.parse().ok())
                .flatten()
        });
        let v = Self(parts.next()??, parts.next()??, parts.next()??);
        parts.next().is_none().then_some(v)
    }
}

impl std::fmt::Display for Version {
    fn fmt(&self, f: &mut std::fmt::Formatter) -> std::fmt::Result {
        write!(f, "{}.{}.{}", self.0, self.1, self.2)
    }
}

/// A release's `update.json`, written by `tools/SignUpdate.java`.
#[derive(Deserialize)]
struct Envelope {
    manifest: String,
    signature: String,
}

#[derive(Debug, Deserialize)]
struct Manifest {
    product: String,
    version: String,
    files: std::collections::HashMap<String, File>,
}

#[derive(Debug, Clone, Deserialize)]
struct File {
    name: String,
    size: u64,
    sha256: String,
}

/// The file for this machine, if the description is signed with `key` and
/// is of version `wanted` of the server.
fn verified(envelope: &[u8], key: &[u8], wanted: Version) -> anyhow::Result<File> {
    let e: Envelope = serde_json::from_slice(envelope).context("not a release's description")?;
    let manifest = STANDARD.decode(e.manifest)?;
    ring::signature::UnparsedPublicKey::new(&ring::signature::RSA_PKCS1_2048_8192_SHA256, key)
        .verify(&manifest, &STANDARD.decode(e.signature)?)
        .map_err(|_| anyhow::anyhow!("the release isn't signed with Nuo's key"))?;
    let m: Manifest = serde_json::from_slice(&manifest)?;
    ensure!(m.product == PRODUCT, "that's a release of {}", m.product);
    // An old release passed off as a new one would be signed too.
    ensure!(
        Version::parse(&m.version) == Some(wanted),
        "release {wanted} says it is {}",
        m.version
    );
    let file = m
        .files
        .get(PLATFORM)
        .cloned()
        .with_context(|| format!("nothing for {PLATFORM}"))?;
    ensure!(
        !file.name.contains('/') && file.size <= MAX_BINARY,
        "an odd file: {file:?}"
    );
    Ok(file)
}

async fn get(client: &reqwest::Client, url: &str, limit: u64) -> anyhow::Result<Vec<u8>> {
    let mut r = client
        .get(url)
        .send()
        .await
        .and_then(|r| r.error_for_status())
        .with_context(|| format!("fetching {url}"))?;
    let mut out = Vec::new();
    while let Some(chunk) = r.chunk().await? {
        ensure!(
            out.len() as u64 + chunk.len() as u64 <= limit,
            "{url} is bigger than it should be"
        );
        out.extend_from_slice(&chunk);
    }
    Ok(out)
}

/// The newest version released.
async fn newest(client: &reqwest::Client, source: &Source) -> anyhow::Result<Option<Version>> {
    #[derive(Deserialize)]
    struct Tag {
        r#ref: String,
    }
    let tags: Vec<Tag> = serde_json::from_slice(&get(client, &source.tags, MAX_TEXT).await?)
        .context("reading the releases")?;
    Ok(tags
        .iter()
        .filter_map(|t| Version::parse(t.r#ref.strip_prefix("refs/tags/")?.strip_prefix(TAG)?))
        .max())
}

/// Replace `installed`, which is at version `current`, with the newest
/// release if that's higher; returns the version installed. `config` is
/// tried with the new binary first. The old one stays beside it, as
/// `<name>.previous`.
pub async fn update(
    source: &Source,
    current: &str,
    installed: &Path,
    config: &Path,
) -> anyhow::Result<Option<Version>> {
    let current = Version::parse(current).context("this build has no version")?;
    let client = reqwest::Client::builder()
        .user_agent("nuo-server")
        .connect_timeout(Duration::from_secs(20))
        .read_timeout(Duration::from_secs(60))
        .build()?;
    let Some(new) = newest(&client, source).await?.filter(|v| *v > current) else {
        return Ok(None);
    };
    let release = format!("{}/{TAG}{new}", source.downloads);
    let envelope = get(&client, &format!("{release}/update.json"), MAX_TEXT).await?;
    let file = verified(&envelope, &source.key, new)?;
    let bytes = get(&client, &format!("{release}/{}", file.name), file.size).await?;
    ensure!(
        hex::encode(Sha256::digest(&bytes)).eq_ignore_ascii_case(&file.sha256),
        "{} isn't the file that was signed",
        file.name
    );
    install(&bytes, new, installed, config)?;
    Ok(Some(new))
}

fn install(bytes: &[u8], new: Version, installed: &Path, config: &Path) -> anyhow::Result<()> {
    let dir = installed.parent().context("the server has no folder")?;
    // In the same folder, so it can take the old one's place in one step.
    let mut staged = tempfile::Builder::new()
        .prefix(".nuo-server-")
        .tempfile_in(dir)?;
    staged.write_all(bytes)?;
    staged
        .as_file()
        .set_permissions(std::fs::Permissions::from_mode(0o755))?;
    staged.as_file().sync_all()?;
    // Closed for writing: Linux won't run a file that's open for it.
    let staged = staged.into_temp_path();
    try_out(&staged, new, config)?;

    let mut previous = installed.as_os_str().to_owned();
    previous.push(".previous");
    let previous = PathBuf::from(previous);
    match std::fs::remove_file(&previous) {
        Err(e) if e.kind() != std::io::ErrorKind::NotFound => return Err(e.into()),
        _ => {}
    }
    std::fs::hard_link(installed, &previous).context("keeping the old version")?;
    staged.persist(installed)?;
    std::fs::File::open(dir)?.sync_all()?;
    Ok(())
}

/// It starts on this machine (its libraries are here), is the version it
/// should be, and takes the config there is.
fn try_out(binary: &Path, new: Version, config: &Path) -> anyhow::Result<()> {
    let v = version_of(binary)?;
    ensure!(v == new, "the binary of {new} says it is {v}");
    let out = Command::new(binary)
        .arg("--config")
        .arg(config)
        .arg("check")
        .output()?;
    if !out.status.success() {
        bail!(
            "version {new} doesn't take {}: {}",
            config.display(),
            String::from_utf8_lossy(&out.stderr).trim()
        );
    }
    Ok(())
}

/// The version a server's binary says it is, by running it.
pub fn version_of(binary: &Path) -> anyhow::Result<Version> {
    let out = Command::new(binary).arg("--version").output()?;
    let said = String::from_utf8_lossy(&out.stdout);
    said.trim()
        .strip_prefix("nuo-server ")
        .filter(|_| out.status.success())
        .and_then(Version::parse)
        .with_context(|| {
            format!(
                "{} doesn't run here: {}",
                binary.display(),
                String::from_utf8_lossy(&out.stderr).trim()
            )
        })
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::{Router, routing::get};

    // Made with tools/SignUpdate.java and a key thrown away since.
    const UPDATE: &[u8] = include_bytes!("../tests/fixtures/update/update.json");
    const BINARY: &[u8] = include_bytes!("../tests/fixtures/update/nuo-server-9.9.9");
    const TEST_KEY: &[u8] = include_bytes!("../tests/fixtures/update/test_key.der");
    const NINE: Version = Version(9, 9, 9);

    /// A stand-in for GitHub, with `binary` as version 9.9.9's file.
    async fn github(binary: &'static [u8]) -> Source {
        let tags = r#"[{"ref":"refs/tags/server-0.10.0"},{"ref":"refs/tags/server-9.9.9"},
                       {"ref":"refs/tags/server-10.0.0-beta"},{"ref":"refs/tags/server-0.9.0"}]"#;
        let app = Router::new()
            .route("/tags", get(move || async move { tags }))
            .route(
                "/server-9.9.9/update.json",
                get(|| async { UPDATE.to_vec() }),
            )
            .route(
                "/server-9.9.9/nuo-server-9.9.9",
                get(move || async move { binary.to_vec() }),
            );
        let l = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base = format!("http://{}", l.local_addr().unwrap());
        tokio::spawn(async move { axum::serve(l, app).await });
        Source {
            tags: format!("{base}/tags"),
            downloads: base,
            key: TEST_KEY.into(),
        }
    }

    fn installed() -> (tempfile::TempDir, PathBuf) {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("nuo-server");
        std::fs::write(&path, "old").unwrap();
        (dir, path)
    }

    fn files(dir: &tempfile::TempDir) -> usize {
        std::fs::read_dir(dir.path()).unwrap().count()
    }

    #[test]
    fn versions_count_up_by_number() {
        let v = |s| Version::parse(s).unwrap();
        assert!(v("0.10.0") > v("0.9.9") && v("1.0.0") > v("0.10.0") && v("0.2.10") > v("0.2.9"));
        for bad in [
            "1.2",
            "1.2.3.4",
            "1.2.x",
            "v1.2.3",
            "",
            "1..2",
            "+1.2.3",
            "1.2.3-beta",
        ] {
            assert_eq!(Version::parse(bad), None, "{bad}");
        }
    }

    #[test]
    fn only_what_nuo_signed_counts() {
        assert_eq!(verified(UPDATE, TEST_KEY, NINE).unwrap().size, 116);
        // The real key didn't sign this; and it can be read.
        let e = verified(UPDATE, KEY, NINE).unwrap_err().to_string();
        assert!(e.contains("isn't signed"), "{e}");
        assert_eq!(KEY.len(), 526);
        // Changed after signing.
        let mut e: serde_json::Value = serde_json::from_slice(UPDATE).unwrap();
        let m = STANDARD.decode(e["manifest"].as_str().unwrap()).unwrap();
        let other = String::from_utf8(m).unwrap().replace("9.9.9", "9.9.8");
        e["manifest"] = STANDARD.encode(other).into();
        assert!(verified(e.to_string().as_bytes(), TEST_KEY, NINE).is_err());
        // An older release under a newer one's tag.
        assert!(verified(UPDATE, TEST_KEY, Version(9, 9, 10)).is_err());
    }

    #[tokio::test]
    async fn a_newer_release_takes_the_old_ones_place() {
        let source = github(BINARY).await;
        let (dir, path) = installed();
        let config = dir.path().join("nuo.toml");
        let done = update(&source, "0.2.0", &path, &config).await.unwrap();
        assert_eq!(done, Some(NINE));
        assert_eq!(std::fs::read(&path).unwrap(), BINARY);
        let previous = dir.path().join("nuo-server.previous");
        assert_eq!(std::fs::read(&previous).unwrap(), b"old");
        assert_eq!(files(&dir), 2);
        // Up to date now, and nothing is touched.
        let again = update(&source, "9.9.9", &path, &config).await.unwrap();
        assert_eq!(again, None);
        assert_eq!(std::fs::read(&previous).unwrap(), b"old");
    }

    #[tokio::test]
    async fn a_file_swapped_after_signing_is_refused() {
        // As long as the real one, and longer.
        let mut same = BINARY.to_vec();
        same[20] ^= 1;
        for other in [same, [BINARY, b"more"].concat()] {
            let source = github(other.leak()).await;
            let (dir, path) = installed();
            assert!(update(&source, "0.2.0", &path, dir.path()).await.is_err());
            assert_eq!(std::fs::read(&path).unwrap(), b"old");
            assert_eq!(files(&dir), 1);
        }
    }

    #[test]
    fn one_that_doesnt_run_or_take_the_config_isnt_installed() {
        for script in [
            "#!/bin/sh\necho 'GLIBC_9.9 not found' >&2; exit 1\n",
            "#!/bin/sh\n[ \"$1\" = --version ] && { echo nuo-server 9.9.9; exit; }\necho bad key >&2; exit 1\n",
            "#!/bin/sh\necho nuo-server 9.9.8\n",
        ] {
            let (dir, path) = installed();
            assert!(install(script.as_bytes(), NINE, &path, dir.path()).is_err());
            assert_eq!(std::fs::read(&path).unwrap(), b"old");
            assert_eq!(files(&dir), 1);
        }
    }
}
