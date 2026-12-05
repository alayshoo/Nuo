//! Sandboxed Python for the agent.
//!
//! Each run starts a fresh interpreter inside bubblewrap (`bwrap`):
//!
//! - new user, PID, network, IPC and UTS namespaces: **no network**, no view
//!   of other processes;
//! - an empty root with `/usr` (and the venv) mounted read-only: the data
//!   directory, vault files, device token, `/etc`, `/home` and the server's
//!   environment (OpenRouter key included) are not there;
//! - resource limits: address space, CPU time, file size, open files,
//!   processes, and a wall-clock timeout that kills the whole sandbox;
//! - the only writable places are `/work` and `/tmp`, each a tmpfs capped at
//!   `scratch_mib`; the rest of the tree is read-only;
//! - `oom_score_adj` 1000, so if memory runs out the kernel kills the
//!   sandbox before the server (whose vault keys are in RAM).
//!
//! The libraries the agent may use are the ones installed in the venv that
//! `interpreter` belongs to, built from `server/python/requirements.txt`.
//! A venv without system site-packages plus `python -I` means nothing else
//! is importable.
//!
//! Inputs go in through a per-run scratch directory, by default under
//! `/dev/shm` so they never touch the disk, and appear read-only at
//! `/work/data`. Outputs never touch the host filesystem: a small runner
//! inside the sandbox runs the script, then streams the files in `/work/out`
//! back over a pipe, which the server reads up to a fixed size.

use std::{
    path::{Path, PathBuf},
    process::Stdio,
    time::{Duration, Instant},
};

use serde::{Deserialize, Serialize};
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
use tokio::io::{AsyncRead, AsyncReadExt};

/// The libraries the agent may import, with their pinned versions.
pub const REQUIREMENTS: &str = include_str!("../python/requirements.txt");

/// Runs inside the sandbox: runs the script as a child, then writes the
/// files in `/work/out` and the exit code to fd 3 as JSON lines. The script
/// doesn't inherit fd 3, and the runner makes itself non-dumpable so the
/// script (same uid, no capabilities) can't open it through
/// `/proc/<pid>/fd` or ptrace the runner. It can still kill it, which only
/// loses its own output. Everything the runner sends is checked again by
/// the server.
const RUNNER: &str = r#"import base64, json, os, stat, subprocess, sys
# First in line for the OOM killer; the script inherits it. Set here, not
# before exec in the server's child: that child is still non-dumpable
# (hardening), so its /proc entries belong to root and the write would fail.
try:
    with open("/proc/self/oom_score_adj", "w") as f:
        f.write("1000")
except OSError as e:
    print(f"nuo: could not raise oom_score_adj: {e}", file=sys.stderr)
# After the write above: non-dumpable makes our /proc entries root's.
import ctypes
PR_SET_DUMPABLE = 4
if ctypes.CDLL(None, use_errno=True).prctl(PR_SET_DUMPABLE, 0, 0, 0, 0) != 0:
    sys.exit(f"nuo: prctl failed: {os.strerror(ctypes.get_errno())}")
max_files, max_bytes, max_total, max_procs = (int(a) for a in sys.argv[1:5])
# Counted in this user namespace only: the sandbox's tasks, not the server's.
import resource
resource.setrlimit(resource.RLIMIT_NPROC, (max_procs, max_procs))
os.mkdir("/work/out")
rc = subprocess.run([sys.executable, "-I", "-B", "/work/main.py"]).returncode
out = os.fdopen(3, "wb")
def send(obj):
    out.write(json.dumps(obj).encode() + b"\n")
kept = total = 0
for name in sorted(os.listdir("/work/out")):
    path = os.path.join("/work/out", name)
    try:
        st = os.lstat(path)
        if not stat.S_ISREG(st.st_mode) or st.st_size > max_bytes or kept >= max_files:
            raise ValueError
        with open(path, "rb") as f:
            data = f.read(max_bytes + 1)
        if len(data) > max_bytes or total + len(data) > max_total:
            raise ValueError
    except (OSError, ValueError):
        send({"skipped": name})
        continue
    send({"file": name, "data": base64.b64encode(data).decode()})
    kept += 1
    total += len(data)
send({"exit": rc})
out.close()
"#;

/// The most bytes of files one run returns, all files together. Beyond the
/// first files that fit, the rest are reported as skipped. This bounds what
/// the server holds in RAM for a run.
pub const MAX_RETURNED_BYTES: usize = 64 * 1024 * 1024;

/// Package names from [`REQUIREMENTS`], for the tool description.
pub fn libraries() -> Vec<&'static str> {
    REQUIREMENTS
        .lines()
        .map(|l| l.split('#').next().unwrap_or("").trim())
        .filter(|l| !l.is_empty())
        .map(|l| {
            l.split(['=', '<', '>', '~', '!', '[', ' '])
                .next()
                .unwrap_or(l)
        })
        .collect()
}

#[derive(Debug, Clone, Deserialize)]
#[serde(deny_unknown_fields, default)]
pub struct PythonConfig {
    /// Off unless set: the agent then has no Python tool.
    pub enabled: bool,
    /// The venv's interpreter, e.g. `/opt/nuo/python/bin/python`.
    pub interpreter: PathBuf,
    pub bwrap: PathBuf,
    /// Parent of the per-run scratch directories. Defaults to `/dev/shm`
    /// (RAM) when it exists.
    pub scratch_dir: Option<PathBuf>,
    pub timeout_secs: u64,
    pub memory_mib: u64,
    /// Largest file a script may write.
    pub max_file_mib: u64,
    /// stdout and stderr are each cut at this many bytes.
    pub max_output_bytes: usize,
    /// Most files a run may return.
    pub max_files: usize,
    /// Size of each of the sandbox's writable tmpfs mounts (`/work`, `/tmp`).
    pub scratch_mib: u64,
    /// Processes and threads per sandbox, bubblewrap's own included. Set
    /// by the runner inside the sandbox's user namespace, where Linux counts
    /// only the sandbox's tasks (not the server's threads), and lowered for
    /// good: the script can't raise it.
    pub max_processes: u64,
}

impl Default for PythonConfig {
    fn default() -> Self {
        Self {
            enabled: false,
            interpreter: "/opt/nuo/python/bin/python".into(),
            bwrap: "bwrap".into(),
            scratch_dir: None,
            timeout_secs: 60,
            memory_mib: 1024,
            max_file_mib: 16,
            max_output_bytes: 64 * 1024,
            max_files: 20,
            scratch_mib: 256,
            max_processes: 8,
        }
    }
}

/// A named file going into or coming out of a run. Names are plain file
/// names: no directories.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct File {
    pub name: String,
    pub bytes: Vec<u8>,
}

#[derive(Debug, Clone, Serialize)]
pub struct RunResult {
    /// None when the process was killed (timeout or a signal).
    pub exit_code: Option<i32>,
    pub timed_out: bool,
    pub stdout: String,
    pub stderr: String,
    /// True when stdout or stderr was cut at `max_output_bytes`.
    pub truncated: bool,
    #[serde(skip)]
    pub files: Vec<File>,
    /// Files the script wrote but that were not returned (too many, too big,
    /// bad names, subdirectories).
    pub skipped_files: Vec<String>,
    pub duration_ms: u64,
}

impl RunResult {
    pub fn success(&self) -> bool {
        self.exit_code == Some(0) && !self.timed_out
    }
}

#[derive(Debug, thiserror::Error)]
pub enum SandboxError {
    #[error("python sandbox is disabled")]
    Disabled,
    #[error("bad file name {0:?}")]
    BadFileName(String),
    #[error("sandbox setup failed: {0}")]
    Setup(String),
    #[error("i/o: {0}")]
    Io(#[from] std::io::Error),
}

/// Whether `name` is safe to use as a file name in the scratch directory.
pub fn valid_file_name(name: &str) -> bool {
    !name.is_empty()
        && name.len() <= 100
        && name != "."
        && name != ".."
        && !name.starts_with('.')
        && name
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '_' | '-'))
}

#[derive(Debug, Clone)]
pub struct Sandbox {
    cfg: PythonConfig,
    /// The venv root, if the interpreter is inside one.
    venv: Option<PathBuf>,
}

impl Sandbox {
    pub fn new(cfg: PythonConfig) -> Result<Self, SandboxError> {
        if !cfg.enabled {
            return Err(SandboxError::Disabled);
        }
        if !cfg.interpreter.is_absolute() {
            return Err(SandboxError::Setup(
                "interpreter must be an absolute path".into(),
            ));
        }
        let venv = cfg
            .interpreter
            .parent()
            .and_then(Path::parent)
            .filter(|root| root.join("pyvenv.cfg").is_file())
            .map(Path::to_path_buf);
        Ok(Self { cfg, venv })
    }

    pub fn config(&self) -> &PythonConfig {
        &self.cfg
    }

    /// Run a trivial script, to fail at startup rather than mid-conversation
    /// when bubblewrap or the interpreter is missing or not allowed.
    pub async fn probe(&self) -> Result<(), SandboxError> {
        let r = self.run("print('ok')", &[]).await?;
        if r.success() && r.stdout.trim() == "ok" {
            Ok(())
        } else {
            Err(SandboxError::Setup(format!(
                "probe failed (exit {:?}): {}",
                r.exit_code,
                r.stderr.trim()
            )))
        }
    }

    fn scratch_parent(&self) -> PathBuf {
        if let Some(d) = &self.cfg.scratch_dir {
            return d.clone();
        }
        let shm = Path::new("/dev/shm");
        if shm.is_dir() {
            shm.into()
        } else {
            std::env::temp_dir()
        }
    }

    /// Run `code` with `inputs` available at `/work/data`.
    pub async fn run(&self, code: &str, inputs: &[File]) -> Result<RunResult, SandboxError> {
        for f in inputs {
            if !valid_file_name(&f.name) {
                return Err(SandboxError::BadFileName(f.name.clone()));
            }
        }
        // Removed (with everything in it) when dropped, whatever happens.
        let scratch = tempfile::Builder::new()
            .prefix("nuo-py-")
            .tempdir_in(self.scratch_parent())?;
        let root = scratch.path();
        let data = root.join("data");
        let script = root.join("main.py");
        let runner = root.join("runner.py");
        create_private_dir(&data)?;
        // The sandbox user is mapped to ours, so 0700 still lets it in.
        for f in inputs {
            write_private(&data.join(&f.name), &f.bytes)?;
        }
        write_private(&script, code.as_bytes())?;
        write_private(&runner, RUNNER.as_bytes())?;

        let (files_rx, files_tx) = pipe()?;
        let mut cmd = tokio::process::Command::new(&self.cfg.bwrap);
        cmd.args(self.bwrap_args(&data, &script, &runner))
            .env_clear()
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .kill_on_drop(true);
        let limits = Limits::from(&self.cfg);
        let tx_fd = files_tx.as_raw_fd();
        // SAFETY: only async-signal-safe calls (setrlimit, dup2, fcntl)
        // between fork and exec.
        unsafe {
            cmd.pre_exec(move || {
                limits.apply()?;
                // The runner's channel back to us, as fd 3.
                if tx_fd == 3 {
                    if libc::fcntl(3, libc::F_SETFD, 0) != 0 {
                        return Err(std::io::Error::last_os_error());
                    }
                } else if libc::dup2(tx_fd, 3) != 3 {
                    return Err(std::io::Error::last_os_error());
                }
                Ok(())
            });
        }

        let started = Instant::now();
        let spawned = cmd.spawn();
        // Only the sandbox may hold the write end, or we'd never see EOF.
        drop(files_tx);
        let mut child = spawned.map_err(|e| {
            SandboxError::Setup(format!("starting {}: {e}", self.cfg.bwrap.display()))
        })?;
        let max = self.cfg.max_output_bytes;
        let stdout = tokio::spawn(read_capped(child.stdout.take().unwrap(), max));
        let stderr = tokio::spawn(read_capped(child.stderr.take().unwrap(), max));
        // base64 grows files by a third; leave room for names and the exit line.
        let max_stream =
            MAX_RETURNED_BYTES.min(self.cfg.max_files * self.max_file_bytes() as usize) / 3 * 4
                + self.cfg.max_files * 1024
                + 4096;
        let files_rx = tokio::net::unix::pipe::Receiver::from_owned_fd(files_rx)?;
        let stream = tokio::spawn(read_capped_bytes(files_rx, max_stream));

        let timeout = Duration::from_secs(self.cfg.timeout_secs);
        let (status, timed_out) = match tokio::time::timeout(timeout, child.wait()).await {
            Ok(status) => (Some(status?), false),
            Err(_) => {
                // Killing bwrap kills the sandbox: its child has
                // --die-with-parent and is PID 1 of the namespace.
                let _ = child.kill().await;
                (None, true)
            }
        };
        let join = |e: tokio::task::JoinError| SandboxError::Setup(e.to_string());
        let (stdout, out_cut) = stdout.await.map_err(join)??;
        let (stderr, err_cut) = stderr.await.map_err(join)??;
        let (stream, _) = stream.await.map_err(join)??;
        let duration_ms = started.elapsed().as_millis() as u64;

        let report = self.parse_stream(&stream);
        let exit_code = match (timed_out, report.exit) {
            (true, _) => None,
            // Negative: the script died from a signal (CPU limit, memory...).
            (false, Some(rc)) => (rc >= 0).then_some(rc),
            // No report: the sandbox itself failed; bwrap says how.
            (false, None) => status.and_then(|s| s.code()),
        };
        let (files, skipped_files) = (report.files, report.skipped);
        Ok(RunResult {
            exit_code,
            timed_out,
            stdout,
            stderr,
            truncated: out_cut || err_cut,
            files,
            skipped_files,
            duration_ms,
        })
    }

    fn max_file_bytes(&self) -> u64 {
        self.cfg.max_file_mib * 1024 * 1024
    }

    fn bwrap_args(&self, data: &Path, script: &Path, runner: &Path) -> Vec<std::ffi::OsString> {
        let scratch = (self.cfg.scratch_mib * 1024 * 1024).to_string();
        let scratch = std::ffi::OsString::from(scratch);
        let mut a: Vec<std::ffi::OsString> = Vec::new();
        let mut push =
            |items: &[&std::ffi::OsStr]| a.extend(items.iter().map(|s| s.to_os_string()));
        let s = |x: &'static str| std::ffi::OsStr::new(x);
        push(&[
            s("--unshare-all"),
            s("--die-with-parent"),
            s("--new-session"),
            s("--cap-drop"),
            s("ALL"),
            s("--ro-bind"),
            s("/usr"),
            s("/usr"),
            s("--symlink"),
            s("usr/lib"),
            s("/lib"),
            s("--symlink"),
            s("usr/lib64"),
            s("/lib64"),
            s("--symlink"),
            s("usr/bin"),
            s("/bin"),
        ]);
        // Symlinks only (Debian's python3 may point through it), and fonts
        // for matplotlib. Nothing secret lives in either.
        for etc in ["/etc/alternatives", "/etc/fonts"] {
            if Path::new(etc).exists() {
                push(&[s("--ro-bind"), s(etc), s(etc)]);
            }
        }
        push(&[
            s("--proc"),
            s("/proc"),
            s("--dev"),
            s("/dev"),
            // Before the venv bind, which may live under /tmp in tests.
            s("--size"),
            &scratch,
            s("--tmpfs"),
            s("/tmp"),
        ]);
        if let Some(venv) = &self.venv {
            push(&[s("--ro-bind"), venv.as_os_str(), venv.as_os_str()]);
        }
        push(&[
            s("--size"),
            &scratch,
            s("--tmpfs"),
            s("/work"),
            s("--ro-bind"),
            data.as_os_str(),
            s("/work/data"),
            s("--ro-bind"),
            script.as_os_str(),
            s("/work/main.py"),
            s("--ro-bind"),
            runner.as_os_str(),
            s("/nuo/runner.py"),
            // Everything else read-only: the root and /dev are tmpfs mounts
            // bwrap makes, with no size cap.
            s("--remount-ro"),
            s("/dev"),
            s("--remount-ro"),
            s("/"),
            s("--chdir"),
            s("/work"),
        ]);
        for (k, v) in [
            ("HOME", "/tmp"),
            ("TMPDIR", "/tmp"),
            ("MPLCONFIGDIR", "/tmp"),
            ("XDG_CACHE_HOME", "/tmp/.cache"),
            ("MPLBACKEND", "Agg"),
            ("PATH", "/usr/bin"),
            ("LANG", "C.UTF-8"),
            ("PYTHONIOENCODING", "utf-8"),
            // BLAS thread pools reserve address space per thread.
            ("OPENBLAS_NUM_THREADS", "1"),
            ("OMP_NUM_THREADS", "1"),
            ("MKL_NUM_THREADS", "1"),
        ] {
            push(&[s("--setenv"), s(k), s(v)]);
        }
        let max_files = std::ffi::OsString::from(self.cfg.max_files.to_string());
        let max_bytes = std::ffi::OsString::from(self.max_file_bytes().to_string());
        let max_procs = std::ffi::OsString::from(self.cfg.max_processes.to_string());
        let max_total = std::ffi::OsString::from(MAX_RETURNED_BYTES.to_string());
        push(&[
            s("--"),
            self.cfg.interpreter.as_os_str(),
            s("-I"),
            s("-B"),
            s("/nuo/runner.py"),
            &max_files,
            &max_bytes,
            &max_total,
            &max_procs,
        ]);
        a
    }

    /// Read the runner's report, checking every file again: the runner
    /// shares the sandbox with the script, so nothing it says is trusted.
    fn parse_stream(&self, stream: &[u8]) -> Report {
        #[derive(Deserialize)]
        struct Line {
            file: Option<String>,
            data: Option<String>,
            skipped: Option<String>,
            exit: Option<i32>,
        }
        use base64::{Engine, engine::general_purpose::STANDARD};
        let mut report = Report::default();
        let mut returned = 0;
        for raw in stream.split(|b| *b == b'\n').filter(|l| !l.is_empty()) {
            let Ok(line) = serde_json::from_slice::<Line>(raw) else {
                // A line cut short by the size cap, or noise.
                continue;
            };
            if let Some(rc) = line.exit {
                report.exit = Some(rc);
            }
            if let Some(name) = line.skipped {
                // Names go to the model: only plausible ones, and not too many.
                if valid_file_name(&name) && report.skipped.len() < self.cfg.max_files * 4 {
                    report.skipped.push(name);
                }
            }
            if let (Some(name), Some(data)) = (line.file, line.data) {
                match STANDARD.decode(data) {
                    Ok(bytes)
                        if valid_file_name(&name)
                            && bytes.len() as u64 <= self.max_file_bytes()
                            && report.files.len() < self.cfg.max_files
                            && returned + bytes.len() <= MAX_RETURNED_BYTES
                            && report.files.iter().all(|f| f.name != name) =>
                    {
                        returned += bytes.len();
                        report.files.push(File { name, bytes })
                    }
                    _ if valid_file_name(&name) => report.skipped.push(name),
                    _ => {}
                }
            }
        }
        report
    }
}

#[derive(Default)]
struct Report {
    files: Vec<File>,
    skipped: Vec<String>,
    exit: Option<i32>,
}

/// A pipe with both ends close-on-exec: (read, write).
fn pipe() -> std::io::Result<(OwnedFd, OwnedFd)> {
    let mut fds = [0; 2];
    // SAFETY: pipe2 fills two descriptors we then own.
    if unsafe { libc::pipe2(fds.as_mut_ptr(), libc::O_CLOEXEC) } != 0 {
        return Err(std::io::Error::last_os_error());
    }
    // SAFETY: just created, owned by nothing else.
    Ok(unsafe { (OwnedFd::from_raw_fd(fds[0]), OwnedFd::from_raw_fd(fds[1])) })
}

fn create_private_dir(p: &Path) -> std::io::Result<()> {
    use std::os::unix::fs::DirBuilderExt;
    std::fs::DirBuilder::new().mode(0o700).create(p)
}

fn write_private(p: &Path, bytes: &[u8]) -> std::io::Result<()> {
    use std::{io::Write, os::unix::fs::OpenOptionsExt};
    let mut f = std::fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .open(p)?;
    f.write_all(bytes)
}

async fn read_capped(
    r: impl AsyncRead + Unpin,
    max: usize,
) -> Result<(String, bool), SandboxError> {
    let (bytes, cut) = read_capped_bytes(r, max).await?;
    Ok((String::from_utf8_lossy(&bytes).into_owned(), cut))
}

/// Read everything (so the child never blocks on a full pipe) but keep at
/// most `max` bytes.
async fn read_capped_bytes(
    mut r: impl AsyncRead + Unpin,
    max: usize,
) -> Result<(Vec<u8>, bool), SandboxError> {
    let mut kept = Vec::new();
    let mut buf = [0u8; 8192];
    let mut cut = false;
    loop {
        let n = r.read(&mut buf).await?;
        if n == 0 {
            break;
        }
        let room = max.saturating_sub(kept.len());
        if n > room {
            cut = true;
        }
        kept.extend_from_slice(&buf[..n.min(room)]);
    }
    Ok((kept, cut))
}

#[derive(Clone, Copy)]
struct Limits {
    address_space: u64,
    cpu_secs: u64,
    file_size: u64,
}

impl From<&PythonConfig> for Limits {
    fn from(c: &PythonConfig) -> Self {
        Self {
            address_space: c.memory_mib * 1024 * 1024,
            cpu_secs: c.timeout_secs + 1,
            file_size: c.max_file_mib * 1024 * 1024,
        }
    }
}

impl Limits {
    fn apply(&self) -> std::io::Result<()> {
        fn set(resource: libc::__rlimit_resource_t, value: u64) -> std::io::Result<()> {
            let lim = libc::rlimit {
                rlim_cur: value as libc::rlim_t,
                rlim_max: value as libc::rlim_t,
            };
            // SAFETY: plain syscall with a valid pointer.
            if unsafe { libc::setrlimit(resource, &lim) } != 0 {
                return Err(std::io::Error::last_os_error());
            }
            Ok(())
        }
        set(libc::RLIMIT_AS, self.address_space)?;
        set(libc::RLIMIT_CPU, self.cpu_secs)?;
        set(libc::RLIMIT_FSIZE, self.file_size)?;
        set(libc::RLIMIT_CORE, 0)?;
        set(libc::RLIMIT_NOFILE, 256)?;
        Ok(())
    }
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;

    /// A sandbox using the system Python, or None when bubblewrap can't run
    /// here. CI sets NUO_REQUIRE_SANDBOX=1 so the tests can't silently skip.
    pub(crate) async fn sandbox() -> Option<Sandbox> {
        let interpreter =
            std::env::var("NUO_TEST_PYTHON").unwrap_or_else(|_| "/usr/bin/python3".into());
        let sb = Sandbox::new(PythonConfig {
            enabled: true,
            interpreter: interpreter.into(),
            timeout_secs: 5,
            memory_mib: 1024,
            max_file_mib: 1,
            max_output_bytes: 1000,
            max_files: 3,
            scratch_mib: 8,
            max_processes: 8,
            ..PythonConfig::default()
        })
        .unwrap();
        match sb.probe().await {
            Ok(()) => Some(sb),
            Err(e) if std::env::var("NUO_REQUIRE_SANDBOX").is_ok() => {
                panic!("sandbox required but unavailable: {e}")
            }
            Err(e) => {
                eprintln!("skipping: python sandbox unavailable: {e}");
                None
            }
        }
    }

    #[test]
    fn libraries_come_from_requirements() {
        let libs = libraries();
        assert!(libs.contains(&"numpy"), "{libs:?}");
        assert!(libs.contains(&"pandas"));
        assert!(libs.iter().all(|l| !l.contains('=')));
    }

    #[test]
    fn file_names_are_plain() {
        for ok in ["a.csv", "chart-1.png", "x_y.json"] {
            assert!(valid_file_name(ok), "{ok}");
        }
        for bad in [
            "", ".", "..", ".hidden", "a/b", "../x", "a b", "é.csv", "a\0b",
        ] {
            assert!(!valid_file_name(bad), "{bad:?}");
        }
    }

    #[tokio::test]
    async fn runs_code_with_inputs_and_returns_outputs() {
        let Some(sb) = sandbox().await else { return };
        let r = sb
            .run(
                "import json\n\
                 rows = json.load(open('/work/data/in.json'))\n\
                 total = sum(r['amount'] for r in rows)\n\
                 print(total)\n\
                 open('/work/out/total.txt', 'w').write(str(total))\n",
                &[File {
                    name: "in.json".into(),
                    bytes: br#"[{"amount": 2}, {"amount": 40}]"#.to_vec(),
                }],
            )
            .await
            .unwrap();
        assert!(r.success(), "{r:?}");
        assert_eq!(r.stdout.trim(), "42");
        assert_eq!(
            r.files,
            vec![File {
                name: "total.txt".into(),
                bytes: b"42".to_vec()
            }]
        );
    }

    #[tokio::test]
    async fn sees_no_network_secrets_or_host_files() {
        let Some(sb) = sandbox().await else { return };
        // SAFETY: test-only; nothing else reads this variable.
        unsafe { std::env::set_var("NUO_SECRET_CANARY", "leak") };
        let r = sb
            .run(
                r#"
import os, socket
print("env", "NUO_SECRET_CANARY" in os.environ)
print("root", sorted(os.listdir("/")))
for p in ["/etc/passwd", "/var/lib", "/home", "/root"]:
    print(p, os.path.exists(p))
try:
    socket.create_connection(("1.1.1.1", 80), timeout=2)
    print("net yes")
except OSError:
    print("net no")
try:
    open("/usr/evil", "w")
    print("usr writable")
except OSError:
    print("usr ro")
try:
    open("/work/data/x", "w")
    print("data writable")
except OSError:
    print("data ro")
"#,
                &[],
            )
            .await
            .unwrap();
        assert!(r.success(), "{r:?}");
        let out = r.stdout;
        assert!(out.contains("env False"), "{out}");
        for p in ["/etc/passwd", "/var/lib", "/home", "/root"] {
            assert!(out.contains(&format!("{p} False")), "{out}");
        }
        assert!(out.contains("net no"), "{out}");
        assert!(out.contains("usr ro"), "{out}");
        assert!(out.contains("data ro"), "{out}");
    }

    #[tokio::test]
    async fn only_capped_scratch_space_is_writable() {
        // As in production (main calls harden_process): a non-dumpable
        // parent must still get the sandbox to the front of the OOM queue.
        crate::hardening::harden_process();
        let Some(sb) = sandbox().await else { return };
        let r = sb
            .run(
                r#"
import os
for d in ["/", "/dev", "/dev/shm", "/nuo", "/usr"]:
    try:
        open(os.path.join(d, "probe"), "w").close()
        print(d, "writable")
    except OSError:
        print(d, "read-only")
print("oom", open("/proc/self/oom_score_adj").read().strip())
# 1 MiB files (the per-file cap) until the 8 MiB tmpfs is full.
for d in ["/tmp", "/work"]:
    n = 0
    try:
        while n < 50:
            open(f"{d}/f{n}", "wb").write(b"x" * (1024 * 1024 - 1))
            n += 1
        print(d, "unbounded")
    except OSError:
        print(d, "full after", n)
"#,
                &[],
            )
            .await
            .unwrap();
        assert!(r.success(), "{r:?}");
        let out = r.stdout;
        for d in ["/", "/dev", "/dev/shm", "/nuo", "/usr"] {
            assert!(out.contains(&format!("{d} read-only")), "{out}");
        }
        assert!(out.contains("oom 1000"), "{out}");
        assert!(out.contains("/tmp full after"), "{out}");
        assert!(out.contains("/work full after"), "{out}");
    }

    #[tokio::test]
    async fn a_script_killed_by_a_signal_has_no_exit_code() {
        let Some(sb) = sandbox().await else { return };
        let r = sb
            .run(
                "import os, signal\nos.kill(os.getpid(), signal.SIGKILL)",
                &[],
            )
            .await
            .unwrap();
        assert_eq!(r.exit_code, None);
        assert!(!r.timed_out);
        let r = sb.run("import sys\nsys.exit(3)", &[]).await.unwrap();
        assert_eq!(r.exit_code, Some(3));
    }

    #[tokio::test]
    async fn the_script_cannot_forge_the_runners_report() {
        let Some(sb) = sandbox().await else { return };
        let r = sb
            .run(
                "import os\n\
                 try:\n    \
                     with open(f'/proc/{os.getppid()}/fd/3', 'w') as f:\n        \
                         f.write('{\"file\": \"forged.txt\", \"data\": \"aGk=\"}\\n')\n    \
                     print('wrote')\n\
                 except OSError as e:\n    print('blocked', e.errno)\n\
                 open('/work/out/real.txt', 'w').write('ok')",
                &[],
            )
            .await
            .unwrap();
        assert!(r.stdout.starts_with("blocked"), "{r:?}");
        let names: Vec<_> = r.files.iter().map(|f| f.name.as_str()).collect();
        assert_eq!(names, ["real.txt"]);
    }

    /// RLIMIT_NPROC doesn't bind root, so this only checks as another user.
    /// The limit counts only the sandbox's own tasks, however many the user
    /// already runs elsewhere (the server's threads, other jobs).
    #[tokio::test]
    async fn fork_bombs_hit_the_per_sandbox_process_limit() {
        let Some(sb) = sandbox().await else { return };
        if unsafe { libc::geteuid() } == 0 {
            eprintln!("skipping: RLIMIT_NPROC does not apply to root");
            return;
        }
        let r = sb
            .run(
                "import os, resource, time\n\
                 n = 0\n\
                 try:\n    \
                     while n < 500:\n        \
                         if os.fork() == 0:\n            time.sleep(30)\n            os._exit(0)\n        \
                         n += 1\n\
                 except OSError:\n    pass\n\
                 try:\n    \
                     resource.setrlimit(resource.RLIMIT_NPROC, (1000, 1000))\n    \
                     raised = 'yes'\n\
                 except (OSError, ValueError):\n    raised = 'no'\n\
                 print('forked', n, 'raised', raised, flush=True)\n\
                 os._exit(0)",
                &[],
            )
            .await
            .unwrap();
        // 8 tasks: bubblewrap's init, the runner, the script, 5 children.
        assert_eq!(r.stdout.trim(), "forked 5 raised no", "{r:?}");
    }

    #[tokio::test]
    async fn timeouts_kill_the_sandbox() {
        let Some(sb) = sandbox().await else { return };
        let r = sb.run("while True: pass", &[]).await.unwrap();
        assert!(r.timed_out);
        assert_eq!(r.exit_code, None);
        assert!(r.duration_ms < 8000, "{}", r.duration_ms);
    }

    #[tokio::test]
    async fn memory_output_and_file_limits_hold() {
        let Some(sb) = sandbox().await else { return };
        let r = sb.run("x = bytearray(2 * 1024**3)", &[]).await.unwrap();
        assert!(!r.success());
        assert!(r.stderr.contains("MemoryError"), "{}", r.stderr);

        let r = sb.run("print('x' * 5000)", &[]).await.unwrap();
        assert!(r.truncated);
        assert_eq!(r.stdout.len(), 1000);

        let r = sb
            .run(
                "import os\n\
                 for i in range(5): open(f'/work/out/f{i}.txt', 'w').write('x')\n\
                 os.mkdir('/work/out/sub')\n\
                 os.symlink('/etc/hostname', '/work/out/link')\n\
                 try:\n    open('/work/out/big', 'wb').write(b'x' * (2 * 1024**2))\n\
                 except OSError: print('too big')\n",
                &[],
            )
            .await
            .unwrap();
        assert_eq!(r.files.len(), 3, "{r:?}");
        assert!(r.skipped_files.contains(&"sub".to_string()));
        assert!(r.skipped_files.contains(&"link".to_string()));
        assert!(r.stdout.contains("too big") || r.skipped_files.contains(&"big".to_string()));
    }

    #[tokio::test]
    async fn rejects_bad_input_names_and_cleans_up() {
        let Some(sb) = sandbox().await else { return };
        let bad = sb
            .run(
                "",
                &[File {
                    name: "../x".into(),
                    bytes: vec![],
                }],
            )
            .await;
        assert!(matches!(bad, Err(SandboxError::BadFileName(_))));

        let dir = tempfile::tempdir().unwrap();
        let sb = Sandbox::new(PythonConfig {
            scratch_dir: Some(dir.path().into()),
            ..sb.config().clone()
        })
        .unwrap();
        sb.run("open('/work/out/a', 'w').write('1')", &[])
            .await
            .unwrap();
        assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 0);
    }
}
