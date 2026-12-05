//! Process-level protections for keys held in RAM (decision D4).

/// Stop the process from being dumped or attached to by other processes of
/// the same user: no core files containing vault keys, no ptrace.
pub fn harden_process() {
    #[cfg(target_os = "linux")]
    {
        // SAFETY: prctl with PR_SET_DUMPABLE only changes this process's flags.
        let rc = unsafe { libc::prctl(libc::PR_SET_DUMPABLE, 0, 0, 0, 0) };
        if rc != 0 {
            tracing::warn!("could not mark process non-dumpable");
        }
    }
}
