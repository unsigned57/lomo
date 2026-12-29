//! Pluggable black-box `SystemDriver` contract for `lomo-bdd`.
//!
//! Every Gherkin step interacts exclusively through this domain-level trait so that refactoring
//! internal Rust crates, storage schemas, TEA models, or Android `ViewModels` never breaks specs or
//! step definitions.

pub mod android;
pub mod core;
pub mod tui;

use std::{fmt::Debug, path::Path};

use anyhow::Result;

/// Target surface executing a `.feature` scenario.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum TargetKind {
    Core,
    Tui,
    Android,
}

impl TargetKind {
    /// Defaults to the in-process suite for Cargo and coverage runs.
    ///
    /// # Errors
    /// Returns an error for an invalid or non-Unicode target.
    pub fn from_env() -> Result<Self> {
        match std::env::var("LOMO_BDD_TARGET") {
            Ok(raw) => Self::parse(&raw),
            Err(std::env::VarError::NotPresent) => Ok(Self::Core),
            Err(error) => Err(error.into()),
        }
    }

    /// Parses `LOMO_BDD_TARGET` (`core`, `tui`, `android`).
    ///
    /// # Errors
    /// Rejects unknown target values.
    pub fn parse(raw: &str) -> Result<Self> {
        match raw.trim() {
            "core" => Ok(Self::Core),
            "tui" => Ok(Self::Tui),
            "android" => Ok(Self::Android),
            other => anyhow::bail!("unknown LOMO_BDD_TARGET `{other}`; expected core|tui|android"),
        }
    }

    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Core => "core",
            Self::Tui => "tui",
            Self::Android => "android",
        }
    }
}

/// User-observable memo projection returned by a driver.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct ObservedMemo {
    pub content: String,
    pub pinned: bool,
}

/// User-observable Markdown task item returned by a driver.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct ObservedTask {
    pub text: String,
    pub done: bool,
}

/// User-observable summary of one synchronization cycle.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct SyncOutcome {
    pub ensure_present_count: u32,
    pub ensure_absent_count: u32,
    pub delete_requests: u64,
    pub pull_present_count: u32,
    pub open_conflict_count: u32,
    pub open_conflict_paths: u32,
    pub baseline_advanced: bool,
}

/// Domain-level black-box interface implemented per target (`CoreDriver`, `TuiDriver`, `AndroidDriver`).
pub trait SystemDriver: Debug + Send {
    fn target_kind(&self) -> TargetKind;

    /// Creates a new memo with the given Markdown body.
    ///
    /// # Errors
    /// Propagates driver or domain validation/storage failures.
    fn create_memo(&mut self, content: &str) -> Result<()>;

    /// Edits the active memo matching `original_snippet` to `new_content`.
    ///
    /// # Errors
    /// Fails if no unique active memo matches or the update fails.
    fn edit_memo(&mut self, original_snippet: &str, new_content: &str) -> Result<()>;

    /// Pins or unpins the active memo matching `snippet`.
    ///
    /// # Errors
    /// Fails if no unique active memo matches or the mutation fails.
    fn pin_memo(&mut self, snippet: &str, pinned: bool) -> Result<()>;

    /// Soft-deletes (moves to trash) the active memo matching `snippet`.
    ///
    /// # Errors
    /// Fails if no unique active memo matches or the delete fails.
    fn delete_memo(&mut self, snippet: &str) -> Result<()>;

    /// Restores the trashed memo matching `snippet` back to the active workspace.
    ///
    /// # Errors
    /// Fails if no unique trashed memo matches or the restore fails.
    fn restore_memo_from_trash(&mut self, snippet: &str) -> Result<()>;

    /// Permanently empties all memos currently in trash.
    ///
    /// # Errors
    /// Propagates trash purge failures.
    fn empty_trash(&mut self) -> Result<u64>;

    /// Lists all active visible memos in display order.
    ///
    /// # Errors
    /// Propagates query failures.
    fn list_visible_memos(&mut self) -> Result<Vec<ObservedMemo>>;

    /// Lists all memos currently in trash.
    ///
    /// # Errors
    /// Propagates trash query failures.
    fn list_trash_memos(&mut self) -> Result<Vec<ObservedMemo>>;

    /// Executes a user search query and stores/returns matching memos.
    ///
    /// # Errors
    /// Propagates search failures.
    fn search_memos(&mut self, query: &str) -> Result<Vec<ObservedMemo>>;

    /// Executes a fuzzy/Pinyin search query and returns matching memos.
    ///
    /// # Errors
    /// Propagates search failures.
    fn fuzzy_search_memos(&mut self, query: &str) -> Result<Vec<ObservedMemo>>;

    /// Navigates to a secondary drawer surface (`daily_review`, `gallery`, `trash`, `settings`)
    /// and returns cleanly to the main feed.
    ///
    /// # Errors
    /// Propagates UI navigation failures.
    fn visit_surface_and_return(&mut self, surface: &str) -> Result<()>;

    /// Clears the active search filter.
    ///
    /// # Errors
    /// Propagates UI/query failures.
    fn clear_search(&mut self) -> Result<()>;

    /// Filters active memos by a tag name (without leading `#`).
    ///
    /// # Errors
    /// Propagates tag filter or UI navigation failures.
    fn filter_by_tag(&mut self, tag: &str) -> Result<Vec<ObservedMemo>>;

    /// Clears the active tag filter and returns to the unfiltered memo feed.
    ///
    /// # Errors
    /// Propagates UI/query failures.
    fn clear_tag_filter(&mut self) -> Result<()>;

    /// Restores the most recent earlier history revision for the memo matching `snippet`.
    ///
    /// # Errors
    /// Fails if no revision exists or restoration fails.
    fn restore_previous_revision(&mut self, snippet: &str) -> Result<()>;

    /// Navigates into settings and returns cleanly to the active memo feed.
    ///
    /// # Errors
    /// Propagates UI navigation failures.
    fn visit_settings_and_return(&mut self) -> Result<()>;

    /// Opens the statistics view/query and reads the reported active memo count.
    ///
    /// # Errors
    /// Propagates statistics query or UI navigation failures.
    fn statistics_active_memo_count(&mut self) -> Result<usize>;

    /// Opens search with `query` and leaves using either system back or toolbar back.
    ///
    /// # Errors
    /// Propagates UI navigation failures.
    fn open_search_and_leave_with_back(
        &mut self,
        query: &str,
        use_toolbar_back: bool,
    ) -> Result<()>;

    /// Lists all active checkbox tasks.
    ///
    /// # Errors
    /// Propagates task query failures.
    fn list_tasks(&mut self) -> Result<Vec<ObservedTask>>;

    /// Toggles the checkbox task matching `task_text`.
    ///
    /// # Errors
    /// Fails if no unique task matches or the toggle write fails.
    fn toggle_task(&mut self, task_text: &str) -> Result<()>;

    /// Fully closes and reopens the workspace/session against durable storage.
    ///
    /// # Errors
    /// Propagates persistence, recovery, or rebuild failures.
    fn reopen(&mut self) -> Result<()>;

    /// Verifies shutdown for processes owned by just this scenario. Core runs in-process
    /// and Android's shared server is closed once after the suite.
    ///
    /// # Errors
    /// Fails if a scenario-owned process cannot be closed cleanly.
    fn finish_scenario(&mut self) -> Result<()> {
        Ok(())
    }

    /// Reads concatenated persisted Markdown document content from the workspace directory.
    ///
    /// # Errors
    /// Propagates filesystem read failures or unsupported targets.
    fn workspace_markdown_concat(&self) -> Result<String>;

    /// Accesses capabilities for file-backed archive and remote sync scenarios.
    ///
    /// # Errors
    /// Returns an explicit error on UI-only targets.
    fn workspace_operations(&mut self) -> Result<&mut dyn WorkspaceOperations> {
        anyhow::bail!("workspace backup and sync scenarios require @core")
    }

    /// Performs an interaction with a mobile presentation surface.
    ///
    /// # Errors
    /// Rejects use outside Android and propagates navigation and observation failures.
    fn mobile_interaction(&mut self, _action: MobileInteraction<'_>) -> Result<()> {
        anyhow::bail!("mobile interactions require @android")
    }

    /// Writes failure diagnostics (workspace snapshot, screen dump, screenshots) into `dir`.
    ///
    /// # Errors
    /// Propagates I/O failures while capturing diagnostics.
    fn dump_diagnostics(&mut self, dir: &Path) -> Result<()>;
}

/// User actions and observations available in the Android app.
#[derive(Clone, Copy, Debug)]
pub enum MobileInteraction<'a> {
    Nearby(NearbyExchange<'a>),
    StartDraft(&'a str),
    ChangeDraft(&'a str),
    EnterAfterLine(usize),
    TypeAtCursor(&'a str),
    TapMemoText(&'a str),
    CheckDraft(&'a str),
    Quote(&'a str),
    Choose(&'a str),
    ScrollTo(&'a str),
    Visible(&'a str),
    Hidden(&'a str),
    Back,
    ExerciseDrawer,
    HoldPreview,
    SwipeBall(&'a str),
    PhotoStorage(&'a str),
    SharedMediaFolder,
    SelectMediaFolder(&'a str, &'a str),
    Attach(&'a str),
    OneCard(&'a str),
    SwipeImage(&'a str),
    TestLocation { north: f64, east: f64 },
    PauseVideo,
    CheckVideoPosition,
    ReturnToFeed,
}

/// Two-device actions on the real nearby sharing screens.
#[derive(Clone, Copy, Debug)]
pub enum NearbyExchange<'a> {
    Open { photo: &'a str, reply: &'a str },
    Discover,
    RequestPairing,
    CompareCodes,
    Confirm,
    Decline,
    VerifyRejection,
    AcceptPhotos,
    FindPhotos,
    AcceptReply,
    FindReply,
    Restart,
    VerifyBoth,
}

/// Receiver-side operations after a nearby device has offered a transfer.
#[derive(Clone, Copy, Debug)]
pub enum IncomingShare<'a> {
    Offer(&'a str),
    Approve,
    Decline,
    InterruptAfterSave,
    SaveAfterMinutes(u32),
}

/// Public file and server observations used by the Core acceptance suite.
pub trait WorkspaceOperations {
    /// Writes a backdated note at a UTC date and time.
    ///
    /// # Errors
    /// Invalid date, invalid time or a rejected write.
    fn create_dated_memo(&mut self, date: &str, time: &str, content: &str) -> Result<()>;

    /// Reads a daily review in the chosen time zone, including page transitions.
    ///
    /// # Errors
    /// Invalid sort, query failure or inconsistent paging.
    fn monthly_review(&self, recent_first: bool, zone: &str) -> Result<Vec<String>>;

    /// Drives a nearby share through the durable receive journal and the workspace writer.
    ///
    /// # Errors
    /// Propagates transfer, approval, replay, and workspace errors.
    fn receive_share(&self, action: IncomingShare<'_>) -> Result<()>;

    /// Restores the checked-in v2 backup, optionally damaged before import.
    ///
    /// # Errors
    /// Propagates fixture read errors and the session's validation failures.
    fn restore_legacy_zip(&mut self, damaged: bool) -> Result<()>;

    /// Compares a restored file with the fixture's original bytes.
    ///
    /// # Errors
    /// Rejects missing, invalid, or mismatched files.
    fn verify_restored_file(&self, relative: &str) -> Result<()>;

    /// Sets availability on the configured test server without altering its files.
    ///
    /// # Errors
    /// Requires an existing remote.
    fn set_remote_available(&self, available: bool) -> Result<()>;

    /// Checks the remote against each locally published document, including its path.
    ///
    /// # Errors
    /// Rejects an empty workspace, missing paths or byte differences.
    fn verify_published_markdown(&self) -> Result<()>;

    /// Exports a full archive backup with control state and restores it into a fresh workspace.
    ///
    /// # Errors
    /// Propagates archive export, restore, or reopen failures.
    fn export_and_restore_archive(&mut self) -> Result<()>;

    /// Attaches a local loopback HTTP provider for deterministic sync scenarios.
    ///
    /// # Errors
    /// Propagates remote setup failures.
    fn configure_remote_sync(&mut self, provider: &str) -> Result<()>;

    /// Reads the durable baseline for the active workspace.
    ///
    /// # Errors
    /// Propagates persistence errors.
    fn baseline_contains(&self, relative_path: &str) -> Result<bool>;

    /// Checks open conflicts on disk, independently of the last cycle report.
    ///
    /// # Errors
    /// Propagates conflict session and pagination errors.
    fn has_open_conflict(&self) -> Result<bool>;

    /// Writes a document directly onto the configured remote server (simulating another device).
    ///
    /// # Errors
    /// Fails if no remote is configured.
    fn write_remote_document(&mut self, relative_path: &str, content: &str) -> Result<()>;

    /// Modifies the primary workspace Markdown file directly on the remote server.
    ///
    /// # Errors
    /// Fails if no remote or local document exists.
    fn overwrite_first_synced_remote_document(&mut self, content: &str) -> Result<()>;

    /// Reads a document directly from the configured remote server.
    ///
    /// # Errors
    /// Fails if no remote is configured.
    fn read_remote_document(&self, relative_path: &str) -> Result<Option<String>>;

    /// Lists all relative document paths currently stored on the configured remote server.
    ///
    /// # Errors
    /// Fails if no remote is configured.
    fn list_remote_documents(&self) -> Result<Vec<String>>;

    /// Runs one real synchronization cycle against the configured remote server.
    ///
    /// # Errors
    /// Propagates sync failures.
    fn sync_with_remote(&mut self) -> Result<SyncOutcome>;
}
