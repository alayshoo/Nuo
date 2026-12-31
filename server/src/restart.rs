//! Moving the running server over to a newer binary on the disk without
//! locking the vaults: the process replaces itself (`exec`) and hands the
//! open vaults' keys to the new version through a pipe, so they stay in
//! memory only (doc 02) and reminders and checks go on as before. If any of
//! it fails, systemd starts the server again as after a crash: locked, until
//! the phone opens it.

use std::{
    io::{Read, Write},
    os::{
        fd::{AsRawFd, FromRawFd, OwnedFd},
        unix::{fs::MetadataExt, process::CommandExt},
    },
    path::PathBuf,
};

use zeroize::Zeroizing;

use crate::vault::{Domain, KEY_LEN};

/// The hidden option of `serve` that says which file descriptor has the keys.
pub const KEYS_FD: &str = "--keys-fd";

pub type Keys = Vec<(Domain, Zeroizing<Vec<u8>>)>;

/// A file as it was: another in its place, or a change to it, differs.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
struct Stamp(u64, u64, i64, i64, u64);

fn stamp(path: &std::path::Path) -> Option<Stamp> {
    let m = std::fs::metadata(path).ok()?;
    Some(Stamp(m.dev(), m.ino(), m.mtime(), m.mtime_nsec(), m.size()))
}

/// Watches the server's binary on the disk for a newer one.
pub struct Installed {
    path: PathBuf,
    running: Stamp,
    /// What was there at the last look, and whether it was found to work.
    seen: Option<(Stamp, bool)>,
}

impl Installed {
    /// The binary this process runs; None where that can't be told.
    pub fn new() -> Option<Self> {
        let path = std::env::current_exe().ok()?;
        // By what is running, not what the path holds by now.
        let running = stamp(std::path::Path::new("/proc/self/exe"))?;
        Some(Self::at(path, running))
    }

    fn at(path: PathBuf, running: Stamp) -> Self {
        Self {
            path,
            running,
            seen: None,
        }
    }

    pub fn path(&self) -> &std::path::Path {
        &self.path
    }

    /// Whether another binary is there that works, unchanged since the last
    /// look (so not one still being copied). Blocking: it runs it once.
    pub fn replaced(&mut self) -> bool {
        let now = stamp(&self.path).filter(|s| *s != self.running);
        let Some(now) = now else {
            self.seen = None;
            return false;
        };
        match self.seen {
            Some((s, true)) if s == now => true,
            Some((s, false)) if s == now => match crate::update::version_of(&self.path) {
                Ok(v) => {
                    tracing::info!(version = %v, "a new version is installed; moving to it when nothing is going on");
                    self.seen = Some((now, true));
                    true
                }
                Err(e) => {
                    // Not tried again until it changes.
                    tracing::warn!("the binary on the disk isn't a server that runs: {e:#}");
                    self.running = now;
                    false
                }
            },
            _ => {
                self.seen = Some((now, false));
                false
            }
        }
    }
}

fn pack(keys: &Keys) -> Zeroizing<Vec<u8>> {
    // Room for all of it at once: growing would leave copies behind.
    let mut out = Zeroizing::new(Vec::with_capacity(keys.len() * (KEY_LEN + 16)));
    for (domain, key) in keys {
        let name = domain.as_str().as_bytes();
        out.push(name.len() as u8);
        out.extend_from_slice(name);
        out.extend_from_slice(key);
    }
    out
}

fn unpack(mut b: &[u8]) -> Option<Keys> {
    let mut keys = Keys::new();
    while let Some((&n, rest)) = b.split_first() {
        let (name, rest) = rest.split_at_checked(n as usize)?;
        let (key, rest) = rest.split_at_checked(KEY_LEN)?;
        b = rest;
        // A vault this version no longer has is left closed.
        if let Some(d) = Domain::ALL
            .into_iter()
            .find(|d| d.as_str().as_bytes() == name)
        {
            keys.push((d, Zeroizing::new(key.to_vec())));
        }
    }
    Some(keys)
}

/// Become the binary at `path`, with this process's own arguments and
/// `keys`. Returns only if that failed.
pub fn become_new(path: &std::path::Path, keys: Keys) -> anyhow::Error {
    let args: Vec<_> = std::env::args_os().skip(1).collect();
    match exec(path, args, keys) {
        Ok(never) => match never {},
        Err(e) => anyhow::Error::from(e).context(format!("starting {}", path.display())),
    }
}

fn exec(
    path: &std::path::Path,
    args: Vec<std::ffi::OsString>,
    keys: Keys,
) -> std::io::Result<std::convert::Infallible> {
    let mut command = std::process::Command::new(path);
    // Without the last move's descriptor.
    let mut args = args.into_iter();
    while let Some(a) = args.next() {
        if a == KEYS_FD {
            args.next();
        } else {
            command.arg(a);
        }
    }
    let _reader;
    if !keys.is_empty() {
        // A few hundred bytes: a pipe holds them with no one reading yet.
        let (reader, mut writer) = std::io::pipe()?;
        writer.write_all(&pack(&keys))?;
        let fd = reader.as_raw_fd();
        command.arg(KEYS_FD).arg(fd.to_string());
        // Kept open across this exec alone, not in any other child.
        // SAFETY: fcntl is async-signal-safe, and fd is open until the exec.
        unsafe {
            command.pre_exec(move || match libc::fcntl(fd, libc::F_SETFD, 0) {
                -1 => Err(std::io::Error::last_os_error()),
                _ => Ok(()),
            });
        }
        _reader = reader;
    }
    drop(keys);
    Err(command.exec())
}

/// The keys the version before handed over on descriptor `fd`; none if
/// they can't be read, and the server starts locked.
pub fn handed_over(fd: i32) -> Keys {
    // SAFETY: only asks about the descriptor.
    if fd <= 2 || unsafe { libc::fcntl(fd, libc::F_GETFD) } == -1 {
        return Keys::new();
    }
    // SAFETY: open, and this process's alone: `become_new` left it for this.
    let pipe = std::fs::File::from(unsafe { OwnedFd::from_raw_fd(fd) });
    let mut buf = Zeroizing::new(Vec::with_capacity(4096));
    if let Err(e) = pipe.take(2048).read_to_end(&mut buf) {
        tracing::warn!("the last version's keys couldn't be read: {e}");
        return Keys::new();
    }
    unpack(&buf).unwrap_or_default()
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::PermissionsExt;

    #[test]
    fn keys_come_out_as_they_went_in() {
        let keys: Keys = Domain::ALL
            .into_iter()
            .enumerate()
            .map(|(i, d)| (d, Zeroizing::new(vec![i as u8; KEY_LEN])))
            .collect();
        assert_eq!(unpack(&pack(&keys)).unwrap(), keys);
        assert_eq!(unpack(&[]).unwrap(), Keys::new());
        assert!(unpack(&pack(&keys)[..60]).is_none());
    }

    #[test]
    fn a_new_binary_counts_once_it_has_settled_and_runs() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("nuo-server");
        let put = |text: &str| {
            let new = dir.path().join("new");
            std::fs::write(&new, text).unwrap();
            std::fs::set_permissions(&new, std::fs::Permissions::from_mode(0o755)).unwrap();
            std::fs::rename(&new, &path).unwrap();
        };
        put("#!/bin/sh\necho nuo-server 1.0.0\n");
        let mut i = Installed::at(path.clone(), stamp(&path).unwrap());
        assert!(!i.replaced() && !i.replaced());
        put("#!/bin/sh\necho nuo-server 1.0.1\n");
        assert!(!i.replaced(), "it may still be being written");
        assert!(i.replaced() && i.replaced());
        // One that doesn't run is left alone, until there's another.
        put("half a file");
        assert!(!i.replaced() && !i.replaced() && !i.replaced());
        put("#!/bin/sh\necho nuo-server 1.0.2\n");
        assert!(!i.replaced());
        assert!(i.replaced());
        // Gone for a moment, as `install` does it.
        std::fs::remove_file(&path).unwrap();
        assert!(!i.replaced());
    }
}
