//! Post-quantum encryption between the devices and the server (doc 02,
//! "In-flight encryption"), inside the tailnet's own.
//!
//! TLS 1.3 with one way to agree on keys, X25519MLKEM768: traffic recorded
//! today stays unreadable unless both X25519 and ML-KEM-768 are broken. The
//! server proves who it is with an ML-DSA-65 key it makes itself on first
//! start. There is no certificate authority: a device keeps the key it met
//! when it paired ([`Identity::fingerprint`]) and talks to no other.
//!
//! The same port still answers plain HTTP, told apart by a connection's first
//! byte, so an app from before this keeps working until it's updated. Those
//! answers carry [`SECURE_HEADER`], which tells a newer app to switch. The
//! config's `plain_http = false` ends that.

use std::{
    io,
    net::SocketAddr,
    path::Path,
    pin::Pin,
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
    task::{Context, Poll},
    time::Duration,
};

use anyhow::Context as _;
use axum::{
    Json, Router,
    extract::{ConnectInfo, Request, connect_info::Connected},
    http::{HeaderValue, StatusCode},
    middleware::{self, Next},
    response::{IntoResponse, Response},
    serve::{IncomingStream, Listener},
};
use rcgen::{CertificateParams, KeyPair, PKCS_ML_DSA_65, PublicKeyData};
use rustls::{
    ServerConfig,
    crypto::aws_lc_rs::{self, kx_group},
    pki_types::{PrivateKeyDer, PrivatePkcs8KeyDer},
    version::TLS13,
};
use sha2::{Digest, Sha256};
use tokio::{
    io::{AsyncRead, AsyncWrite, ReadBuf},
    net::{TcpListener, TcpStream},
    sync::{Semaphore, mpsc},
};
use tokio_rustls::{TlsAcceptor, server::TlsStream};
use zeroize::Zeroizing;

const KEY_FILE: &str = "tls_key.der";
/// On every plain answer: this server can be reached securely, on this port.
pub const SECURE_HEADER: &str = "nuo-secure";
/// The first byte of a TLS connection (a handshake record); no HTTP method starts with it.
const TLS_HANDSHAKE: u8 = 0x16;
/// For a new connection's first byte, and for its handshake.
const OPENING: Duration = Duration::from_secs(10);
/// Connections still opening at once.
const MAX_OPENING: usize = 256;

/// The server's own key, and the TLS settings that use it.
pub struct Identity {
    config: Arc<ServerConfig>,
    fingerprint: String,
}

impl Identity {
    /// The key kept in `data_dir`, made there the first time. It can't be
    /// encrypted under the passphrase: it's needed while the vaults are
    /// locked. Whoever steals it could pose as the server, but not read
    /// traffic recorded before.
    pub fn load(data_dir: &Path) -> anyhow::Result<Self> {
        let path = data_dir.join(KEY_FILE);
        let der = match std::fs::read(&path) {
            Ok(der) => Zeroizing::new(der),
            Err(e) if e.kind() == io::ErrorKind::NotFound => {
                let made = KeyPair::generate_for(&PKCS_ML_DSA_65).context("making the TLS key")?;
                let der = Zeroizing::new(made.serialize_der());
                crate::fsutil::write_atomic(&path, &der, 0o600)
                    .with_context(|| format!("writing {}", path.display()))?;
                der
            }
            Err(e) => return Err(e).with_context(|| format!("reading {}", path.display())),
        };
        // A damaged key stops the server: a new one in its place would be
        // refused by every paired device.
        Self::from_der(&der).with_context(|| {
            format!(
                "{} is damaged: restore it from a backup, or delete it and pair every device again",
                path.display()
            )
        })
    }

    fn from_der(der: &[u8]) -> anyhow::Result<Self> {
        let private = || PrivateKeyDer::from(PrivatePkcs8KeyDer::from(der.to_vec()));
        let key = KeyPair::from_der_and_sign_algo(&private(), &PKCS_ML_DSA_65)?;
        let fingerprint = hex::encode(Sha256::digest(key.subject_public_key_info()));
        // Only a wrapping for the key, as TLS wants one: devices look at the
        // key alone, so it's made again at each start.
        let cert = CertificateParams::new(vec!["nuo".to_string()])?.self_signed(&key)?;

        let mut provider = aws_lc_rs::default_provider();
        provider.kx_groups = vec![kx_group::X25519MLKEM768];
        let mut config = ServerConfig::builder_with_provider(Arc::new(provider))
            .with_protocol_versions(&[&TLS13])?
            .with_no_client_auth()
            .with_single_cert(vec![cert.der().clone()], private())?;
        config.alpn_protocols = vec![b"http/1.1".to_vec()];
        Ok(Self {
            config: Arc::new(config),
            fingerprint,
        })
    }

    /// SHA-256 of the public key (its SubjectPublicKeyInfo), in hex: what a device keeps.
    pub fn fingerprint(&self) -> &str {
        &self.fingerprint
    }
}

/// Where a request came from, and how.
#[derive(Debug, Clone, Copy)]
pub struct Caller {
    pub addr: SocketAddr,
    pub secure: bool,
}

/// A connection, encrypted or not.
pub enum Io {
    Plain(TcpStream),
    Secure(Box<TlsStream<TcpStream>>),
}

/// Takes connections and opens them side by side, so a slow one holds up no other.
pub struct SecureListener {
    addr: SocketAddr,
    ready: mpsc::Receiver<(Io, Caller)>,
}

impl SecureListener {
    pub fn new(tcp: TcpListener, identity: &Identity) -> io::Result<Self> {
        let addr = tcp.local_addr()?;
        let (send, ready) = mpsc::channel(64);
        tokio::spawn(take(tcp, TlsAcceptor::from(identity.config.clone()), send));
        Ok(Self { addr, ready })
    }
}

async fn take(mut tcp: TcpListener, tls: TlsAcceptor, send: mpsc::Sender<(Io, Caller)>) {
    let opening = Arc::new(Semaphore::new(MAX_OPENING));
    loop {
        let Ok(permit) = opening.clone().acquire_owned().await else {
            return;
        };
        // Axum's own: waits and tries again when the system has no room. It
        // ends with the server, which frees the port.
        let (stream, addr) = tokio::select! {
            next = Listener::accept(&mut tcp) => next,
            () = send.closed() => return,
        };
        let (tls, send) = (tls.clone(), send.clone());
        tokio::spawn(async move {
            let opened = tokio::time::timeout(OPENING, open(stream, tls)).await;
            drop(permit);
            match opened {
                Ok(Ok(io)) => {
                    let secure = matches!(io, Io::Secure(_));
                    let _ = send.send((io, Caller { addr, secure })).await;
                }
                Ok(Err(e)) => tracing::debug!(%addr, error = %e, "a connection didn't open"),
                Err(_) => tracing::debug!(%addr, "a connection took too long to open"),
            }
        });
    }
}

async fn open(stream: TcpStream, tls: TlsAcceptor) -> io::Result<Io> {
    // A streamed answer's words go out as they come.
    let _ = stream.set_nodelay(true);
    let mut first = [0u8; 1];
    if stream.peek(&mut first).await? == 0 {
        return Err(io::ErrorKind::UnexpectedEof.into());
    }
    if first[0] == TLS_HANDSHAKE {
        Ok(Io::Secure(Box::new(tls.accept(stream).await?)))
    } else {
        Ok(Io::Plain(stream))
    }
}

impl Listener for SecureListener {
    type Io = Io;
    type Addr = Caller;

    async fn accept(&mut self) -> (Io, Caller) {
        match self.ready.recv().await {
            Some(next) => next,
            // Only if `take` is gone, which it isn't while this is here.
            None => std::future::pending().await,
        }
    }

    fn local_addr(&self) -> io::Result<Caller> {
        Ok(Caller {
            addr: self.addr,
            secure: false,
        })
    }
}

impl Connected<IncomingStream<'_, SecureListener>> for Caller {
    fn connect_info(stream: IncomingStream<'_, SecureListener>) -> Self {
        *stream.remote_addr()
    }
}

/// Serve `app` on `tcp`, both ways, until `stop`. Handlers get the caller's
/// address as from axum's own listener.
pub async fn serve(
    tcp: TcpListener,
    app: Router,
    identity: &Identity,
    plain_http: bool,
    stop: impl Future<Output = ()> + Send + 'static,
) -> io::Result<()> {
    let told = Arc::new(AtomicBool::new(false));
    let app = app.layer(middleware::from_fn(move |req: Request, next: Next| {
        let told = told.clone();
        async move { by_link(req, next, plain_http, &told).await }
    }));
    axum::serve(
        SecureListener::new(tcp, identity)?,
        app.into_make_service_with_connect_info::<Caller>(),
    )
    .with_graceful_shutdown(stop)
    .await
}

async fn by_link(mut req: Request, next: Next, plain_http: bool, told: &AtomicBool) -> Response {
    let caller = req.extensions().get::<ConnectInfo<Caller>>().map(|c| c.0);
    if let Some(c) = caller {
        req.extensions_mut().insert(ConnectInfo(c.addr));
    }
    if caller.is_some_and(|c| c.secure) {
        return next.run(req).await;
    }
    // What a newer app asks first, to see that it can switch.
    let hello = req.uri().path() == "/healthz";
    let mut res = if plain_http || hello {
        if !hello && !told.swap(true, Ordering::Relaxed) {
            tracing::warn!(
                "a call came in plain HTTP: if it is from an app not updated yet, update it, then set \
                 plain_http = false; if it is from your own https proxy, leave it on"
            );
        }
        next.run(req).await
    } else {
        let body = serde_json::json!({
            "error": "secure_only",
            "detail": "this server takes encrypted connections only: update the app",
        });
        (StatusCode::UPGRADE_REQUIRED, Json(body)).into_response()
    };
    res.headers_mut()
        .insert(SECURE_HEADER, HeaderValue::from_static("1"));
    res
}

impl AsyncRead for Io {
    fn poll_read(
        self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        match self.get_mut() {
            Io::Plain(s) => Pin::new(s).poll_read(cx, buf),
            Io::Secure(s) => Pin::new(s).poll_read(cx, buf),
        }
    }
}

impl AsyncWrite for Io {
    fn poll_write(
        self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &[u8],
    ) -> Poll<io::Result<usize>> {
        match self.get_mut() {
            Io::Plain(s) => Pin::new(s).poll_write(cx, buf),
            Io::Secure(s) => Pin::new(s).poll_write(cx, buf),
        }
    }

    fn poll_flush(self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        match self.get_mut() {
            Io::Plain(s) => Pin::new(s).poll_flush(cx),
            Io::Secure(s) => Pin::new(s).poll_flush(cx),
        }
    }

    fn poll_shutdown(self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        match self.get_mut() {
            Io::Plain(s) => Pin::new(s).poll_shutdown(cx),
            Io::Secure(s) => Pin::new(s).poll_shutdown(cx),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::routing::get;
    use rustls::{
        ClientConfig, DigitallySignedStruct, NamedGroup, SignatureScheme,
        client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier},
        crypto::{CryptoProvider, SupportedKxGroup, verify_tls13_signature},
        pki_types::{CertificateDer, ServerName, UnixTime},
    };
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    /// Takes any certificate, but checks the handshake's signature with it.
    #[derive(Debug)]
    struct AnyKey(Arc<CryptoProvider>);

    impl ServerCertVerifier for AnyKey {
        fn verify_server_cert(
            &self,
            _: &CertificateDer<'_>,
            _: &[CertificateDer<'_>],
            _: &ServerName<'_>,
            _: &[u8],
            _: UnixTime,
        ) -> Result<ServerCertVerified, rustls::Error> {
            Ok(ServerCertVerified::assertion())
        }
        fn verify_tls12_signature(
            &self,
            _: &[u8],
            _: &CertificateDer<'_>,
            _: &DigitallySignedStruct,
        ) -> Result<HandshakeSignatureValid, rustls::Error> {
            unreachable!("TLS 1.3 only")
        }
        fn verify_tls13_signature(
            &self,
            message: &[u8],
            cert: &CertificateDer<'_>,
            dss: &DigitallySignedStruct,
        ) -> Result<HandshakeSignatureValid, rustls::Error> {
            assert_eq!(dss.scheme, SignatureScheme::ML_DSA_65);
            verify_tls13_signature(
                message,
                cert,
                dss,
                &self.0.signature_verification_algorithms,
            )
        }
        fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
            vec![SignatureScheme::ML_DSA_65]
        }
    }

    async fn start(plain_http: bool) -> (SocketAddr, tempfile::TempDir) {
        let dir = tempfile::tempdir().unwrap();
        let identity = Identity::load(dir.path()).unwrap();
        let tcp = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = tcp.local_addr().unwrap();
        let app = Router::new()
            .route("/healthz", get(|| async { "ok" }))
            .route(
                "/who",
                get(|ConnectInfo(a): ConnectInfo<SocketAddr>| async move { a.ip().to_string() }),
            );
        tokio::spawn(async move {
            serve(tcp, app, &identity, plain_http, std::future::pending())
                .await
                .unwrap()
        });
        (addr, dir)
    }

    async fn ask(mut io: impl AsyncRead + AsyncWrite + Unpin, path: &str) -> String {
        io.write_all(
            format!("GET {path} HTTP/1.1\r\nHost: nuo\r\nConnection: close\r\n\r\n").as_bytes(),
        )
        .await
        .unwrap();
        let mut text = Vec::new();
        let _ = io.read_to_end(&mut text).await;
        String::from_utf8(text).unwrap()
    }

    async fn secure(
        addr: SocketAddr,
        groups: Vec<&'static dyn SupportedKxGroup>,
    ) -> io::Result<tokio_rustls::client::TlsStream<TcpStream>> {
        let mut provider = aws_lc_rs::default_provider();
        provider.kx_groups = groups;
        let provider = Arc::new(provider);
        let config = ClientConfig::builder_with_provider(provider.clone())
            .with_safe_default_protocol_versions()
            .unwrap()
            .dangerous()
            .with_custom_certificate_verifier(Arc::new(AnyKey(provider)))
            .with_no_client_auth();
        tokio_rustls::TlsConnector::from(Arc::new(config))
            .connect(
                "nuo".try_into().unwrap(),
                TcpStream::connect(addr).await.unwrap(),
            )
            .await
    }

    #[tokio::test]
    async fn one_port_answers_both_and_says_when_it_was_plain() {
        let (addr, _dir) = start(true).await;
        let plain = ask(TcpStream::connect(addr).await.unwrap(), "/who").await;
        assert!(plain.starts_with("HTTP/1.1 200"), "{plain}");
        assert!(plain.contains("nuo-secure: 1") && plain.ends_with("127.0.0.1"));

        let tls = secure(addr, vec![kx_group::X25519MLKEM768]).await.unwrap();
        let group = tls.get_ref().1.negotiated_key_exchange_group().unwrap();
        assert_eq!(group.name(), NamedGroup::X25519MLKEM768);
        let answer = ask(tls, "/who").await;
        assert!(answer.starts_with("HTTP/1.1 200") && answer.ends_with("127.0.0.1"));
        assert!(!answer.contains("nuo-secure"), "{answer}");
    }

    #[tokio::test]
    async fn a_key_exchange_a_quantum_computer_breaks_is_refused() {
        let (addr, _dir) = start(true).await;
        assert!(
            secure(addr, vec![kx_group::X25519, kx_group::SECP256R1])
                .await
                .is_err()
        );
    }

    #[tokio::test]
    async fn with_plain_http_off_only_the_health_check_answers() {
        let (addr, _dir) = start(false).await;
        let who = ask(TcpStream::connect(addr).await.unwrap(), "/who").await;
        assert!(
            who.starts_with("HTTP/1.1 426") && who.contains("secure_only"),
            "{who}"
        );
        let health = ask(TcpStream::connect(addr).await.unwrap(), "/healthz").await;
        assert!(health.starts_with("HTTP/1.1 200") && health.contains("nuo-secure: 1"));
        let tls = secure(addr, vec![kx_group::X25519MLKEM768]).await.unwrap();
        assert!(ask(tls, "/who").await.starts_with("HTTP/1.1 200"));
    }

    #[tokio::test]
    async fn a_silent_connection_holds_up_no_other() {
        let (addr, _dir) = start(true).await;
        let _silent = TcpStream::connect(addr).await.unwrap();
        let mut half = TcpStream::connect(addr).await.unwrap();
        half.write_all(&[TLS_HANDSHAKE]).await.unwrap();
        let answer = tokio::time::timeout(
            Duration::from_secs(5),
            ask(TcpStream::connect(addr).await.unwrap(), "/healthz"),
        );
        assert!(answer.await.unwrap().starts_with("HTTP/1.1 200"));
    }

    #[test]
    fn the_key_is_made_once_kept_private_and_never_replaced() {
        use std::os::unix::fs::PermissionsExt;
        let dir = tempfile::tempdir().unwrap();
        let first = Identity::load(dir.path()).unwrap();
        let again = Identity::load(dir.path()).unwrap();
        assert_eq!(first.fingerprint(), again.fingerprint());
        assert_eq!(first.fingerprint().len(), 64);
        let file = dir.path().join(KEY_FILE);
        let mode = std::fs::metadata(&file).unwrap().permissions().mode();
        assert_eq!(mode & 0o777, 0o600);
        std::fs::write(&file, b"damaged").unwrap();
        assert!(Identity::load(dir.path()).is_err());
        assert_eq!(std::fs::read(&file).unwrap(), b"damaged");
    }

    /// Calls out (OpenRouter, Firebase, calendar links) use reqwest, which
    /// takes rustls's defaults: post-quantum first, for the hosts that have it.
    #[test]
    fn calls_out_offer_post_quantum_first() {
        let first = aws_lc_rs::default_provider().kx_groups[0].name();
        assert_eq!(first, NamedGroup::X25519MLKEM768);
    }
}
