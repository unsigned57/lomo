use std::collections::BTreeMap;
use std::mem::MaybeUninit;
use std::path::{Path, PathBuf};

use lomo_core::LomoError;
use rustix::fd::OwnedFd;
use rustix::fs::inotify::{self, CreateFlags, ReadFlags, WatchFlags};
use rustix::io::Errno;

use super::{ChangeKind, DirectoryChangeEvent};
use crate::error::{storage, validation, watch_root_lost};

/// Inotify-based directory change observer for Linux.
pub struct DirectoryWatcher {
    root: PathBuf,
    includes: fn(&Path) -> bool,
    fd: OwnedFd,
    watch_descriptors: BTreeMap<i32, PathBuf>,
    /// The root watch died with its inode. Every poll retries the rebind so a
    /// replaced root is re-observed; while the root stays unreadable the watcher
    /// reports the failure instead of staying silently deaf.
    root_lost: bool,
}

fn watch_flags() -> WatchFlags {
    WatchFlags::CREATE
        | WatchFlags::DELETE
        | WatchFlags::MODIFY
        | WatchFlags::CLOSE_WRITE
        | WatchFlags::MOVED_FROM
        | WatchFlags::MOVED_TO
        | WatchFlags::DELETE_SELF
        | WatchFlags::MOVE_SELF
        | WatchFlags::DONT_FOLLOW
}

fn add_watch_recursive(
    fd: &OwnedFd,
    root: &Path,
    dir: &Path,
    includes: fn(&Path) -> bool,
    flags: WatchFlags,
    wds: &mut BTreeMap<i32, PathBuf>,
) -> Result<(), LomoError> {
    let wd = inotify::add_watch(fd, dir, flags).map_err(|err| {
        storage(
            "inotify_watch_failed",
            &format!("failed to watch directory '{}': {err}", dir.display()),
        )
    })?;
    wds.insert(wd, dir.to_path_buf());

    let entries = std::fs::read_dir(dir).map_err(|err| {
        storage(
            "inotify_read_dir_failed",
            &format!("failed to read directory '{}': {err}", dir.display()),
        )
    })?;

    for entry_res in entries {
        let entry = entry_res.map_err(|err| {
            storage(
                "inotify_read_entry_failed",
                &format!("failed to read entry in '{}': {err}", dir.display()),
            )
        })?;
        let path = entry.path();
        if !super::includes_path(root, &path, includes) {
            continue;
        }
        let ft = entry.file_type().map_err(|err| {
            storage(
                "inotify_file_type_failed",
                &format!("failed to query file type in '{}': {err}", dir.display()),
            )
        })?;
        if ft.is_dir() && !ft.is_symlink() {
            add_watch_recursive(fd, root, &path, includes, flags, wds)?;
        }
    }
    Ok(())
}

impl DirectoryWatcher {
    /// Initializes a directory change watcher for `root` and all nested subdirectories.
    ///
    /// # Errors
    ///
    /// Returns `LomoError` if inotify cannot be initialized or the watch cannot be registered.
    pub fn new(root: impl AsRef<Path>) -> Result<Self, LomoError> {
        Self::new_filtered(root, |_| true)
    }

    /// Watches paths admitted by a workspace-relative filter, pruning excluded subtrees.
    ///
    /// # Errors
    /// The watch root or included directories cannot be observed.
    pub fn new_filtered(
        root: impl AsRef<Path>,
        includes: fn(&Path) -> bool,
    ) -> Result<Self, LomoError> {
        let root = root.as_ref().to_path_buf();
        let fd = inotify::init(CreateFlags::CLOEXEC | CreateFlags::NONBLOCK).map_err(|err| {
            storage(
                "inotify_init_failed",
                &format!("inotify_init1 failed: {err}"),
            )
        })?;

        let mut watch_descriptors = BTreeMap::new();
        add_watch_recursive(
            &fd,
            &root,
            &root,
            includes,
            watch_flags(),
            &mut watch_descriptors,
        )?;

        Ok(Self {
            root,
            includes,
            fd,
            watch_descriptors,
            root_lost: false,
        })
    }

    /// Polls pending filesystem events without blocking.
    ///
    /// # Errors
    ///
    /// Returns `LomoError` if inotify event reading fails unexpectedly,
    /// a non-UTF-8 filename is encountered, or an unknown watch descriptor is reported.
    pub fn poll_events(&mut self) -> Result<Vec<DirectoryChangeEvent>, LomoError> {
        let mut events = Vec::new();
        let mut rebuild = self.root_lost;
        {
            let mut buf = [MaybeUninit::uninit(); 4096];
            let mut reader = inotify::Reader::new(&self.fd, &mut buf);
            loop {
                let entry = match reader.next() {
                    Ok(entry) => entry,
                    Err(Errno::WOULDBLOCK) => break,
                    Err(Errno::INTR) => continue,
                    Err(error) => return Err(storage("inotify_read_failed", &error.to_string())),
                };
                let mask = entry.events();
                if mask.contains(ReadFlags::QUEUE_OVERFLOW) {
                    rebuild = true;
                    continue;
                }
                let Some(base) = self.watch_descriptors.get(&entry.wd()) else {
                    // Kernel descriptors may be retired together in one read. Rebuild the watch
                    // graph and require a full scan instead of inventing a path for lost events.
                    rebuild = true;
                    continue;
                };
                if mask.intersects(
                    ReadFlags::IGNORED
                        | ReadFlags::DELETE_SELF
                        | ReadFlags::MOVE_SELF
                        | ReadFlags::UNMOUNT,
                ) {
                    events.push(DirectoryChangeEvent {
                        kind: ChangeKind::Invalidated,
                        path: base.clone(),
                    });
                    rebuild = true;
                    continue;
                }
                let path = match entry.file_name() {
                    Some(name) => base.join(name.to_str().map_err(|error| {
                        validation("invalid_utf8_filename", &error.to_string())
                    })?),
                    None => base.clone(),
                };
                if !super::includes_path(&self.root, &path, self.includes) {
                    continue;
                }
                if mask.contains(ReadFlags::ISDIR)
                    && mask.intersects(
                        ReadFlags::CREATE
                            | ReadFlags::DELETE
                            | ReadFlags::MOVED_FROM
                            | ReadFlags::MOVED_TO,
                    )
                {
                    rebuild = true;
                }
                if let Some(kind) = map_change_kind(mask) {
                    events.push(DirectoryChangeEvent { kind, path });
                }
            }
        }
        if rebuild {
            // Register the new graph before publishing Rescan — including after a root
            // invalidation, where the old watches died with the moved inode. Any changes
            // in the transition window are covered by the following application scan.
            match Self::new_filtered(&self.root, self.includes) {
                Ok(next) => {
                    self.fd = next.fd;
                    self.watch_descriptors = next.watch_descriptors;
                    self.root_lost = false;
                    events.push(DirectoryChangeEvent {
                        kind: ChangeKind::Rescan,
                        path: self.root.clone(),
                    });
                }
                Err(error) => {
                    // A root that is gone (or replaced by something unreadable) leaves
                    // this watcher's descriptors dead; clearing them keeps the next poll
                    // retrying the rebind instead of trusting a stale graph. Buffered
                    // events are still delivered first — the error reports once the
                    // queue is drained and the rebind is still failing, typed
                    // `watch_root_lost` so the consumer may bounded-retry the
                    // transient instead of dying on first strike (P-58).
                    self.watch_descriptors.clear();
                    self.root_lost = true;
                    if events.is_empty() {
                        return Err(watch_root_lost(&format!(
                            "watch root '{}' is not observable: {error}",
                            self.root.display()
                        )));
                    }
                }
            }
        }

        Ok(events)
    }

    /// Blocks until at least one filesystem event is pending or `timeout`
    /// elapses, then returns the drained batch (empty on timeout).
    ///
    /// # Errors
    /// Same surface as `poll_events`, plus `poll(2)` failures.
    pub fn wait_events(
        &mut self,
        timeout: std::time::Duration,
    ) -> Result<Vec<DirectoryChangeEvent>, LomoError> {
        let deadline = std::time::Instant::now() + timeout;
        loop {
            let events = self.poll_events()?;
            if !events.is_empty() {
                return Ok(events);
            }
            let remaining = deadline.saturating_duration_since(std::time::Instant::now());
            if remaining.is_zero() {
                return Ok(Vec::new());
            }
            let timespec = rustix::event::Timespec::try_from(remaining)
                .map_err(|error| storage("inotify_poll_failed", &error.to_string()))?;
            let mut fds = [rustix::event::PollFd::new(
                &self.fd,
                rustix::event::PollFlags::IN,
            )];
            match rustix::event::poll(&mut fds, Some(&timespec)) {
                // EINTR during the timed wait retries with a fresh deadline slice.
                Ok(_) | Err(Errno::INTR) => {}
                Err(error) => {
                    return Err(storage("inotify_poll_failed", &error.to_string()));
                }
            }
        }
    }
}

const fn map_change_kind(mask: ReadFlags) -> Option<ChangeKind> {
    if mask.contains(ReadFlags::CREATE) {
        Some(ChangeKind::Created)
    } else if mask.contains(ReadFlags::DELETE) {
        Some(ChangeKind::Deleted)
    } else if mask.contains(ReadFlags::MOVED_FROM) || mask.contains(ReadFlags::MOVED_TO) {
        Some(ChangeKind::Renamed)
    } else if mask.contains(ReadFlags::MODIFY) || mask.contains(ReadFlags::CLOSE_WRITE) {
        Some(ChangeKind::Modified)
    } else {
        None
    }
}
