//! Fetching a web page for the agent (`web_read`), safely.
//!
//! The server fetches on the model's behalf, so a URL must not reach what
//! only the server can: its own ports, the home network, a cloud metadata
//! address. Only http(s) to public addresses is fetched: the host is
//! resolved first, every address it names must be public, and the request
//! goes to exactly those addresses (a second lookup can't swap in a private
//! one). Redirects are followed by hand, each checked the same way. A page
//! is cut off past [`MAX_BYTES`], and the whole fetch past [`TIMEOUT`].

use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::time::Duration;

/// The most a page may be: enough for any article or PDF worth reading.
pub const MAX_BYTES: usize = 10 * 1024 * 1024;
/// The whole fetch, redirects included.
pub const TIMEOUT: Duration = Duration::from_secs(25);
const MAX_REDIRECTS: usize = 5;
/// No user's details: a plain name for the client, like a feed reader's.
const USER_AGENT: &str = "Mozilla/5.0 (compatible; NuoReader/1.0)";

#[derive(Debug, thiserror::Error, PartialEq)]
pub enum FetchError {
    #[error("{0}")]
    Refused(String),
    #[error("{0}")]
    Failed(String),
}

/// What a URL answered.
#[derive(Debug, Clone)]
pub struct Page {
    /// Where it ended up, after redirects.
    pub url: String,
    /// Its media type, lowercase, without parameters (`text/html`).
    pub media_type: String,
    /// Its charset, if it said.
    pub charset: Option<String>,
    pub bytes: Vec<u8>,
}

#[derive(Debug, Clone, Default)]
pub struct Fetcher {
    /// Tests only: their pages are on 127.0.0.1.
    allow_private: bool,
}

impl Fetcher {
    pub fn new() -> Self {
        Self::default()
    }

    /// For tests, whose pages are served on this machine.
    pub fn allowing_private() -> Self {
        Self {
            allow_private: true,
        }
    }

    /// Fetch `url`, following redirects.
    pub async fn fetch(&self, url: &str) -> Result<Page, FetchError> {
        tokio::time::timeout(TIMEOUT, self.fetch_inner(url))
            .await
            .map_err(|_| {
                FetchError::Failed(format!(
                    "the page took longer than {} seconds",
                    TIMEOUT.as_secs()
                ))
            })?
    }

    async fn fetch_inner(&self, url: &str) -> Result<Page, FetchError> {
        let mut url = parse(url)?;
        for _ in 0..=MAX_REDIRECTS {
            let addrs = self.addresses(&url).await?;
            let host = url.host_str().unwrap_or_default().to_string();
            // Never through a proxy from the environment: it would look the
            // host up itself, and could reach what the checks keep out.
            let client = reqwest::Client::builder()
                .redirect(reqwest::redirect::Policy::none())
                .user_agent(USER_AGENT)
                .resolve_to_addrs(&host, &addrs)
                .no_proxy()
                .build()
                .map_err(|e| FetchError::Failed(format!("can't fetch: {e}")))?;
            let mut res = client
                .get(url.clone())
                .header(
                    reqwest::header::ACCEPT,
                    "text/html,application/xhtml+xml,text/plain,application/pdf;q=0.9,*/*;q=0.5",
                )
                .send()
                .await
                .map_err(|e| FetchError::Failed(format!("the site can't be reached: {e}")))?;
            let status = res.status();
            if status.is_redirection() {
                let to = res
                    .headers()
                    .get(reqwest::header::LOCATION)
                    .and_then(|l| l.to_str().ok())
                    .ok_or_else(|| FetchError::Failed(format!("{status} with nowhere to go")))?;
                let next = url
                    .join(to)
                    .map_err(|_| FetchError::Failed(format!("a redirect to {to:?}, not a URL")))?;
                url = check_scheme(next)?;
                continue;
            }
            if !status.is_success() {
                return Err(FetchError::Failed(format!("the site answered {status}")));
            }
            let content_type = res
                .headers()
                .get(reqwest::header::CONTENT_TYPE)
                .and_then(|v| v.to_str().ok())
                .unwrap_or_default()
                .to_ascii_lowercase();
            let mut parts = content_type.split(';').map(str::trim);
            let media_type = parts.next().unwrap_or_default().to_string();
            let charset = parts
                .filter_map(|p| {
                    let (k, v) = p.split_once('=')?;
                    (k.trim() == "charset").then(|| v.trim().trim_matches('"').to_string())
                })
                .next();
            if res.content_length().is_some_and(|n| n as usize > MAX_BYTES) {
                return Err(too_large());
            }
            let mut bytes = Vec::new();
            while let Some(chunk) = res
                .chunk()
                .await
                .map_err(|e| FetchError::Failed(format!("the page stopped coming: {e}")))?
            {
                if bytes.len() + chunk.len() > MAX_BYTES {
                    return Err(too_large());
                }
                bytes.extend_from_slice(&chunk);
            }
            return Ok(Page {
                url: url.to_string(),
                media_type,
                charset,
                bytes,
            });
        }
        Err(FetchError::Failed(format!(
            "more than {MAX_REDIRECTS} redirects"
        )))
    }

    /// The addresses `url`'s host names, every one of them public.
    async fn addresses(&self, url: &url::Url) -> Result<Vec<SocketAddr>, FetchError> {
        let port = url.port_or_known_default().unwrap_or(443);
        let addrs: Vec<SocketAddr> = match url.host() {
            Some(url::Host::Ipv4(ip)) => vec![SocketAddr::new(IpAddr::V4(ip), port)],
            Some(url::Host::Ipv6(ip)) => vec![SocketAddr::new(IpAddr::V6(ip), port)],
            Some(url::Host::Domain(d)) => tokio::net::lookup_host((d, port))
                .await
                .map_err(|_| FetchError::Failed(format!("no site is called {d}")))?
                .collect(),
            None => return Err(FetchError::Refused("the URL has no host".into())),
        };
        if addrs.is_empty() {
            return Err(FetchError::Failed("the site has no address".into()));
        }
        if !self.allow_private && addrs.iter().any(|a| !public(a.ip())) {
            return Err(FetchError::Refused(
                "that address is on a private network or this server, which can't be read".into(),
            ));
        }
        Ok(addrs)
    }
}

fn too_large() -> FetchError {
    FetchError::Failed(format!(
        "the page is larger than {} MB",
        MAX_BYTES / (1024 * 1024)
    ))
}

fn parse(raw: &str) -> Result<url::Url, FetchError> {
    let url = url::Url::parse(raw.trim())
        .map_err(|_| FetchError::Refused(format!("{raw:?} isn't a full URL (https://…)")))?;
    check_scheme(url)
}

fn check_scheme(url: url::Url) -> Result<url::Url, FetchError> {
    if !matches!(url.scheme(), "http" | "https") {
        return Err(FetchError::Refused(
            "only http and https pages can be read".into(),
        ));
    }
    if !url.username().is_empty() || url.password().is_some() {
        return Err(FetchError::Refused(
            "a URL with a user name or password in it isn't read".into(),
        ));
    }
    Ok(url)
}

/// Whether `ip` is on the public internet: not this machine, a private or
/// shared network, link-local (cloud metadata), multicast or reserved.
pub fn public(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => public_v4(v4),
        IpAddr::V6(v6) => {
            if let Some(v4) = v6.to_ipv4_mapped() {
                return public_v4(v4);
            }
            let s = v6.segments();
            // IPv4-translated (::ffff:0:a.b.c.d), which can name a private v4.
            if s[..6] == [0, 0, 0, 0, 0xffff, 0] {
                return false;
            }
            // IPv4-compatible (::a.b.c.d), deprecated: never public.
            if s[..6].iter().all(|&x| x == 0) {
                return false;
            }
            !(v6.is_unspecified()
                || v6.is_loopback()
                || v6.is_multicast()
                || (s[0] & 0xfe00) == 0xfc00 // unique local
                || (s[0] & 0xffc0) == 0xfe80 // link-local
                || (s[0] & 0xffc0) == 0xfec0 // site-local
                || (s[0] == 0x2001 && s[1] == 0) // Teredo, which carries a v4
                || (s[0] == 0x0100 && s[1..4].iter().all(|&x| x == 0)) // discard
                || (s[0] == 0x2001 && s[1] == 0x0db8) // documentation
                || (s[0] == 0x3fff && s[1] < 0x1000) // documentation
                || (s[0] == 0x0064 && s[1] == 0xff9b) // NAT64, which can name a private v4
                || (s[0] == 0x2002)) // 6to4, likewise
        }
    }
}

fn public_v4(ip: Ipv4Addr) -> bool {
    let o = ip.octets();
    !(ip.is_unspecified()
        || ip.is_loopback()
        || ip.is_private()
        || ip.is_link_local()
        || ip.is_broadcast()
        || ip.is_multicast()
        || ip.is_documentation()
        || o[0] == 0
        || (o[0] == 100 && (o[1] & 0xc0) == 64) // shared (CGNAT)
        || (o[0] == 192 && o[1] == 0 && o[2] == 0) // IETF
        || (o[0] == 192 && o[1] == 88 && o[2] == 99) // 6to4 relays
        || (o[0] == 198 && (o[1] & 0xfe) == 18) // benchmarking
        || o[0] >= 240) // reserved
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_public_addresses_count() {
        for private in [
            "127.0.0.1",
            "10.1.2.3",
            "172.16.0.1",
            "192.168.1.1",
            "169.254.169.254",
            "100.64.0.1",
            "0.0.0.0",
            "192.88.99.1",
            "::ffff:0:7f00:1",
            "3fff::1",
            "255.255.255.255",
            "::1",
            "fd00::1",
            "fe80::1",
            "::ffff:192.168.1.1",
            "64:ff9b::a00:1",
            "::127.0.0.1",
            "::169.254.169.254",
            "fec0::1",
            "2001::1",
            "100::1",
        ] {
            assert!(!public(private.parse().unwrap()), "{private}");
        }
        for open in ["93.184.216.34", "1.1.1.1", "2606:4700:4700::1111"] {
            assert!(public(open.parse().unwrap()), "{open}");
        }
    }

    #[tokio::test]
    async fn private_and_odd_urls_are_refused() {
        let f = Fetcher::new();
        for url in [
            "http://127.0.0.1:8080/",
            "http://localhost/",
            "http://[::1]/",
            "http://169.254.169.254/latest/meta-data/",
            "http://10.0.0.1/",
        ] {
            assert!(
                matches!(f.fetch(url).await, Err(FetchError::Refused(_))),
                "{url}"
            );
        }
        for url in [
            "file:///etc/passwd",
            "ftp://example.com/",
            "not a url",
            "https://u:p@example.com/",
        ] {
            assert!(
                matches!(f.fetch(url).await, Err(FetchError::Refused(_))),
                "{url}"
            );
        }
    }
}
