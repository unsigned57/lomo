use std::{
    collections::BTreeSet,
    fs,
    path::Path,
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    },
};

use lomo_application::{
    CreateMemoRequest, DeleteMemoRequest, PinMemoRequest, PinPolicy, UpdateMemoRequest,
    WorkspaceSession, WorkspaceSessionConfig,
};
use lomo_core::{
    ActionEvidence, ActionOutcome, ActionResult, CapabilityToken, DocumentKind, DocumentMetadata,
    ErrorCategory, LomoError, MetadataPage, OperationId, PlatformAction, PlatformActionBatch,
    PlatformActionExecutor, PlatformActionOutput, PlatformBatchResult, RelativeWorkspacePath,
    RetryDisposition, WorkspaceTarget,
};
use lomo_platform_fs::FsPlatformActionExecutor;
use lomo_store::MemoQuery;
use lomo_workspace::WorkspaceRootId;
#[cfg(test)]
mod schema_support;
mod support;

#[cfg(test)]
#[expect(
    clippy::expect_used,
    clippy::too_many_lines,
    clippy::redundant_clone,
    clippy::excessive_nesting,
    clippy::similar_names,
    clippy::clone_on_ref_ptr,
    clippy::indexing_slicing,
    reason = "contract tests fail closed with panics on missing facts"
)]
mod tests {
    use super::*;
    use crate::support::TestWorkspace;
    use tempfile::tempdir;

    fn setup_test_context() -> TestWorkspace {
        TestWorkspace::open("test-notes-root").expect("open direct workspace")
    }

    // Behavior Contract: retained startup reads the previous projection without enumerating
    // the workspace; revalidation then includes external changes. RED/GREEN command:
    // cargo test -p lomo-application --test session_transaction_contract retained_startup --locked.
    #[test]
    fn retained_startup_serves_previous_page_before_external_revalidation() {
        let context = setup_test_context();
        let config = context.config.clone();
        let executor = context.executor.clone();
        fs::write(
            context.workspace_path.join("2026_11_01.md"),
            "## 12:00:00\n\nfirst memo\n",
        )
        .expect("seed first document");
        context
            .session
            .rebuild_projection()
            .expect("verified index");
        drop(context.session);
        fs::write(
            context.workspace_path.join("2026_11_02.md"),
            "## 12:00:00\n\nexternal memo\n",
        )
        .expect("external document");
        let session =
            WorkspaceSession::open_for_presentation(config, executor).expect("retained open");
        let page = session
            .query_memos_page(
                &MemoQuery {
                    search_text: None,
                    filters: lomo_store::MemoFilters::default(),
                    sort: lomo_store::MemoSort::default(),
                },
                None,
                None,
                lomo_core::PageSize::new(20).expect("page size"),
            )
            .expect("cached page");
        assert_eq!(
            page.items.len(),
            1,
            "first page must precede the workspace walk"
        );
        assert!(!session.projection_is_verified());
        let rejected = session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse("op-retained-write").expect("operation"),
                relative_path: Some(RelativeWorkspacePath::parse("2026_11_03.md").expect("path")),
                time_token: Some("12:00:00".to_owned()),
                content: "must wait for verification".to_owned(),
                expected_document_fingerprint: None,
                pinned: false,
                pending_promotes: Vec::new(),
                chronology_epoch_ms: None,
                date_format: None,
                timestamp_format: None,
            })
            .expect_err("retained projection cannot write");
        assert_eq!(rejected.code(), "projection_revalidating");
        assert!(!context.workspace_path.join("2026_11_03.md").exists());
        fs::write(context.workspace_path.join("2026_11_04.md"), [0xff])
            .expect("invalid external document");
        let failure = session
            .rebuild_projection()
            .expect_err("reject malformed external bytes");
        assert_eq!(failure.code(), "source_not_utf8");
        assert!(
            !session.projection_is_verified(),
            "failed revalidation cannot open writes"
        );
        fs::remove_file(context.workspace_path.join("2026_11_04.md"))
            .expect("remove invalid input");
        session.rebuild_projection().expect("revalidate");
        session
            .settle_workspace()
            .expect("committed writes converge");
        assert!(session.projection_is_verified());
        let page = session
            .query_memos_page(
                &MemoQuery {
                    search_text: None,
                    filters: lomo_store::MemoFilters::default(),
                    sort: lomo_store::MemoSort::default(),
                },
                None,
                None,
                lomo_core::PageSize::new(20).expect("page size"),
            )
            .expect("fresh page");
        assert_eq!(page.items.len(), 2);
    }

    /// Records every action kind and every layout-head byte read the executor receives.
    struct WorkspaceActionWitness {
        inner: Arc<FsPlatformActionExecutor>,
        actions: Mutex<Vec<String>>,
    }

    struct InterruptedRebuild {
        inner: Arc<FsPlatformActionExecutor>,
        staged_projection: std::path::PathBuf,
        saw_staging: AtomicBool,
    }

    impl PlatformActionExecutor for InterruptedRebuild {
        fn execute(&self, batch: &PlatformActionBatch) -> Result<PlatformBatchResult, LomoError> {
            if batch.actions().iter().any(|action| {
                matches!(action, PlatformAction::Read { path, .. } if path.as_str() == "2026_11_30.md")
            }) {
                self.saw_staging.store(self.staged_projection.is_file(), Ordering::Relaxed);
                return Err(lomo_application::error::storage("test_rebuild_interrupted", "interrupted document read"));
            }
            self.inner.execute(batch)
        }
    }

    #[test]
    fn an_interrupted_full_rebuild_discards_staging_and_preserves_the_live_projection() {
        let context = setup_test_context();
        let original = context
            .session
            .create_memo(create_request("before-failed-scan", "2026_11_01.md"))
            .expect("seed live memo");
        context
            .session
            .settle_workspace()
            .expect("persist seeded memo");
        fs::write(
            context.workspace_path.join("2026_11_30.md"),
            "- 09:00:00\npending sibling\n",
        )
        .expect("seed external memo");
        let staged_projection = context
            .config
            .cache_dir
            .join(lomo_store::SQLITE_DIR_NAME)
            .join("store.saf.rebuild.db");
        let probe = Arc::new(InterruptedRebuild {
            inner: context.executor.clone(),
            staged_projection,
            saw_staging: AtomicBool::new(false),
        });
        let executor: Arc<dyn PlatformActionExecutor> = probe.clone();

        let error = lomo_application::rebuild::rebuild_projection(&context.config, &executor)
            .expect_err("source read was interrupted");

        assert_eq!(error.code(), "test_rebuild_interrupted");
        assert!(probe.saw_staging.load(Ordering::Relaxed));
        assert!(!probe.staged_projection.exists());
        assert!(
            context
                .session
                .get_memo(&original.memo_id)
                .expect("query live projection")
                .is_some()
        );
    }

    impl WorkspaceActionWitness {
        fn take(&self) -> Vec<String> {
            std::mem::take(&mut *self.actions.lock().expect("action witness"))
        }
    }

    impl PlatformActionExecutor for WorkspaceActionWitness {
        fn execute(&self, batch: &PlatformActionBatch) -> Result<PlatformBatchResult, LomoError> {
            let mut actions = self.actions.lock().expect("action witness");
            for action in batch.actions() {
                actions.push(match action {
                    PlatformAction::Read { path, .. }
                    | PlatformAction::ReadToExchange { path, .. } => {
                        format!("read:{}", path.as_str())
                    }
                    PlatformAction::Stat { .. } => "stat".to_owned(),
                    PlatformAction::Inspect { .. } => "inspect".to_owned(),
                    PlatformAction::ListChildren { target, .. } => match target {
                        WorkspaceTarget::Root => "list".to_owned(),
                        WorkspaceTarget::Relative(path) => format!("list:{}", path.as_str()),
                    },
                    PlatformAction::EnsureDirectory { .. } => "ensure".to_owned(),
                    PlatformAction::WriteFromExchange { .. }
                    | PlatformAction::ArtifactWrite { .. } => "write".to_owned(),
                    PlatformAction::Move { .. } => "move".to_owned(),
                    PlatformAction::Delete { .. } => "delete".to_owned(),
                });
            }
            drop(actions);
            self.inner.execute(batch)
        }
    }

    const LAYOUT_HEAD_READ: &str = "read:.lomo/layout_head.rec";

    fn unsupported_layout_head() -> Vec<u8> {
        lomo_workspace::encode_record(&lomo_workspace::LomoPayload {
            kind: lomo_workspace::LomoRecordKind::LayoutHead,
            record_id: "layout".to_owned(),
            body_json: r#"{"layout":"V999"}"#.to_owned(),
        })
        .expect("layout head record")
    }

    fn create_request(operation: &str, path: &str) -> CreateMemoRequest {
        CreateMemoRequest {
            operation_id: OperationId::parse(operation).expect("operation"),
            relative_path: Some(RelativeWorkspacePath::parse(path).expect("path")),
            time_token: Some("12:00:00".to_owned()),
            content: format!("memo for {operation}"),
            expected_document_fingerprint: None,
            pinned: false,
            pending_promotes: Vec::new(),
            chronology_epoch_ms: None,
            date_format: None,
            timestamp_format: None,
        }
    }

    #[test]
    fn sync_reuses_verified_bytes_only_for_the_same_metadata_observation() {
        let context = setup_test_context();
        let directory = context.workspace_path.join("images/2026-11");
        fs::create_dir_all(&directory).expect("media shard");
        let file = directory.join("photo.png");
        fs::write(&file, b"image-one").expect("original image");
        drop(context.session);
        let witness = Arc::new(WorkspaceActionWitness {
            inner: context.executor.clone(),
            actions: Mutex::new(Vec::new()),
        });
        let session = WorkspaceSession::open(context.config, witness.clone()).expect("session");
        witness.take();
        let snapshots = || {
            session
                .snapshot_sync_workspace_files(|path| path == "images/2026-11/photo.png", |_| true)
        };
        let first = snapshots().expect("first inventory");
        let first_stats = witness
            .take()
            .iter()
            .filter(|action| action.as_str() == "stat")
            .count();
        assert_eq!(first_stats, 1);
        assert_eq!(snapshots().expect("unchanged inventory"), first);
        assert!(!witness.take().iter().any(|action| action == "stat"));

        fs::write(file, b"image-two").expect("same-length edit");
        let modified = snapshots().expect("changed inventory");
        assert_ne!(first.documents, modified.documents);
        assert!(witness.take().iter().any(|action| action == "stat"));
    }

    #[test]
    fn text_inventory_prunes_media_before_opening_its_directory() {
        let context = setup_test_context();
        fs::write(
            context.workspace_path.join("2026_11_03.md"),
            "- 12:00:00 note\n",
        )
        .expect("journal");
        let images = context.workspace_path.join("images");
        fs::create_dir(&images).expect("media folder");
        fs::write(images.join("photo.png"), b"image bytes").expect("attachment");
        drop(context.session);
        let witness = Arc::new(WorkspaceActionWitness {
            inner: context.executor.clone(),
            actions: Mutex::new(Vec::new()),
        });
        let session = WorkspaceSession::open(context.config, witness.clone()).expect("session");
        witness.take();
        let result = session
            .snapshot_sync_workspace_files(|path| path == "2026_11_03.md", |dir| dir != "images")
            .expect("snapshot");
        assert_eq!(result.documents.len(), 1);
        assert_eq!(result.documents[0].path.as_str(), "2026_11_03.md");
        assert!(!witness.take().iter().any(|action| action == "list:images"));
    }

    #[test]
    fn mounting_a_bound_layout_does_not_walk_the_retained_workspace() {
        let context = setup_test_context();
        context
            .session
            .create_memo(create_request("op-mount-mode", "2026_11_03.md"))
            .expect("seed flat journal");
        context.session.settle_workspace().expect("commit");
        drop(context.session);
        let witness = Arc::new(WorkspaceActionWitness {
            inner: context.executor,
            actions: Mutex::new(Vec::new()),
        });
        let session = WorkspaceSession::open_for_presentation(context.config, witness.clone())
            .expect("retained session");
        assert!(!session.projection_is_verified());
        witness.take();
        assert_eq!(
            session.workspace_mount_layout().expect("mounted mode"),
            lomo_workspace::WorkspaceLayoutMode::FlatLegacy,
        );
        assert_eq!(witness.take(), Vec::<String>::new());
    }

    #[test]
    fn choosing_a_layout_skips_hidden_subtrees_but_rechecks_visible_nested_journals() {
        let (context, session, witness) = witnessed_session();
        let root = &context.workspace_path;
        fs::create_dir_all(root.join(".cache/nested")).expect("hidden directory");
        fs::write(root.join(".cache/nested/2026_11_03.md"), "ignored").expect("hidden file");
        session
            .choose_initial_layout(lomo_workspace::WorkspaceLayoutMode::Sharded)
            .expect("empty layout");
        assert_eq!(witness.take(), ["list"]);
        fs::create_dir(root.join("archive")).expect("visible directory");
        fs::write(root.join("archive/2026_11_03.md"), "external").expect("journal");
        assert_eq!(
            session
                .choose_initial_layout(lomo_workspace::WorkspaceLayoutMode::Sharded)
                .expect_err("changed layout")
                .code(),
            "workspace_layout_conflict",
        );
    }

    #[test]
    fn initial_layout_choice_controls_first_write_and_rejects_stale_choices() {
        let context = setup_test_context();
        let session = &context.session;
        assert!(
            session
                .workspace_layout_health()
                .expect("unbound")
                .can_choose
        );
        // Empty workspaces allow toggling freely between layouts before the first write.
        session
            .choose_initial_layout(lomo_workspace::WorkspaceLayoutMode::Sharded)
            .expect("choose sharded");
        let after_sharded = session.workspace_layout_health().expect("sharded pref");
        assert!(after_sharded.can_choose);
        assert_eq!(
            after_sharded.mode,
            lomo_workspace::WorkspaceLayoutMode::Sharded
        );

        session
            .choose_initial_layout(lomo_workspace::WorkspaceLayoutMode::FlatLegacy)
            .expect("switch back to flat while empty");
        let after_flat = session.workspace_layout_health().expect("flat pref");
        assert!(after_flat.can_choose);
        assert_eq!(
            after_flat.mode,
            lomo_workspace::WorkspaceLayoutMode::FlatLegacy
        );

        let mut request = create_request("op-new-flat-workspace", "2026_11_03.md");
        request.relative_path = None;
        request.chronology_epoch_ms = Some(1_793_664_000_000);
        let created = session.create_memo(request).expect("create journal");
        session.settle_workspace().expect("commit");
        assert!(
            !session
                .workspace_layout_health()
                .expect("committed")
                .can_choose
        );
        let memo = session
            .get_memo(&created.memo_id)
            .expect("query")
            .expect("memo");
        assert!(!memo.summary.source_path.contains('/'));
        assert_eq!(
            session
                .choose_initial_layout(lomo_workspace::WorkspaceLayoutMode::Sharded)
                .expect_err("must migrate")
                .code(),
            "workspace_layout_conflict"
        );
    }

    #[test]
    fn initial_choice_rechecks_external_files_under_the_write_lock() {
        let context = setup_test_context();
        let session = &context.session;
        assert!(
            session
                .workspace_layout_health()
                .expect("unbound")
                .can_choose
        );
        fs::write(context.workspace_path.join("2026_11_03.md"), "external").expect("journal");
        assert_eq!(
            session
                .choose_initial_layout(lomo_workspace::WorkspaceLayoutMode::Sharded)
                .expect_err("stale selection")
                .code(),
            "workspace_layout_conflict"
        );
        assert!(!session.workspace_layout_health().expect("flat").can_choose);
    }

    #[test]
    fn first_journal_defaults_to_manual_storage() {
        let context = setup_test_context();
        let mut request = create_request("op-new-sharded-workspace", "2026_11_03.md");
        request.relative_path = None;
        request.chronology_epoch_ms = Some(1_793_664_000_000);
        let created = context
            .session
            .create_memo(request)
            .expect("create journal");
        context.session.settle_workspace().expect("commit journal");
        let memo = context
            .session
            .get_memo(&created.memo_id)
            .expect("query")
            .expect("memo");
        assert!(!memo.summary.source_path.contains('/'));
        assert!(
            context
                .workspace_path
                .join(&memo.summary.source_path)
                .is_file()
        );
    }

    #[test]
    fn discovering_a_large_flat_image_library_recommends_migration()
    -> Result<(), Box<dyn std::error::Error>> {
        let context = setup_test_context();
        let images = context.workspace_path.join("images");
        fs::create_dir(&images)?;
        for index in 0..5_000 {
            fs::write(images.join(format!("{index}.jpg")), [])?;
        }
        fs::write(images.join("index.txt"), [])?;
        let health = context.session.workspace_layout_health()?;
        if health.flat_images != 5_000 || !health.should_migrate() {
            return Err(format!(
                "Expected a migration recommendation at 5,000 images, got {health:?}"
            )
            .into());
        }
        Ok(())
    }

    #[test]
    fn sharded_media_only_workspace_keeps_the_same_layout_for_its_first_journal() {
        let context = setup_test_context();
        let images = context.workspace_path.join("images/2026-11");
        fs::create_dir_all(&images).expect("media partition");
        fs::write(images.join("photo.png"), b"image bytes").expect("attachment");
        assert_eq!(
            context
                .session
                .workspace_layout_health()
                .expect("health")
                .mode,
            lomo_workspace::WorkspaceLayoutMode::Sharded,
        );
        assert_eq!(
            context
                .session
                .workspace_layout_mode()
                .expect("durable mode"),
            Some(lomo_workspace::WorkspaceLayoutMode::Sharded),
        );
    }

    #[test]
    fn layout_discovery_rejects_mixed_media_across_pages_before_binding() {
        let context = setup_test_context();
        let images = context.workspace_path.join("images");
        let sharded = images.join("2026-11");
        fs::create_dir_all(&sharded).expect("media partition");
        for index in 0..130 {
            fs::write(sharded.join(format!("photo-{index:03}.png")), b"image")
                .expect("sharded attachment");
        }
        let legacy = images.join("legacy.png");
        fs::write(&legacy, b"image").expect("legacy attachment");

        let error = context
            .session
            .workspace_layout_health()
            .expect_err("reject mixed layout");
        assert_eq!(error.code(), "workspace_layout_mixed");
        assert_eq!(
            context.session.workspace_layout_mode().expect("binding"),
            None
        );

        fs::remove_file(legacy).expect("remove conflicting attachment");
        let health = context.session.workspace_layout_health().expect("health");
        assert_eq!(health.mode, lomo_workspace::WorkspaceLayoutMode::Sharded);
    }

    // Behavior Contract: stale identity or layout evidence must fail before any write.
    // A write receipt alone cannot attest to bytes at the time a source is removed.
    // RED/GREEN: cargo test --locked -p lomo-application --test session_transaction_contract layout_migration
    fn migrate(session: &WorkspaceSession) -> Result<(), LomoError> {
        session.migrate_workspace_layout(lomo_application::WorkspaceLayoutDestination::Provider {
            available_bytes: None,
        })
    }

    fn migration_fixture() -> TestWorkspace {
        let context = setup_test_context();
        fs::write(
            context.workspace_path.join("2024_02_03.md"),
            "- 10:00:00\n  original\n\n",
        )
        .expect("seed journal");
        context.session.rebuild_projection().expect("index journal");
        context
    }

    #[test]
    fn dated_layout_only_moves_previous_journals_after_explicit_migration() {
        let context = setup_test_context();
        let root = &context.workspace_path;
        fs::create_dir_all(root.join("2024")).expect("year");
        let old = root.join("2024/2024_02_03.md");
        let new = root.join("2024/note/2024_02_03.md");
        let markdown = "- 10:00:00\n  original\n\n";
        fs::write(&old, markdown).expect("old journal");
        context.session.rebuild_projection().expect("index");
        assert!(old.is_file() && !new.exists());
        migrate(&context.session).expect("organize year");
        assert_eq!(fs::read_to_string(new).expect("moved journal"), markdown);
        assert!(!old.exists());
    }

    #[test]
    fn dated_layout_consolidation_preserves_pins_ids_and_current_media() {
        let context = setup_test_context();
        let root = &context.workspace_path;
        let session = &context.session;
        let path = "2024/note/2024_02_03.md";
        for name in [
            "images/2024-02/photo.png",
            "voice/2024-02/take.m4a",
            "media/2024-02/test.mp4",
        ] {
            let file = root.join(name);
            fs::create_dir_all(file.parent().expect("month")).expect("shard");
            fs::write(file, name).expect("attachment");
        }
        let mut request = create_request("dated-consolidation", path);
        request.content = "![photo](images/2024-02/photo.png) ![audio](voice/2024-02/take.m4a) ![video](media/2024-02/test.mp4)".to_owned();
        request.pinned = true;
        let created = session.create_memo(request).expect("create");
        session.settle_workspace().expect("commit");
        migrate(session).expect("consolidate attachments");
        migrate(session).expect("repeat");
        let memo = session
            .get_memo(&created.memo_id)
            .expect("read")
            .expect("same id");
        assert!(memo.summary.is_pinned);
        assert_eq!(memo.summary.source_path, "2024/note/2024_02_03.md");
        assert_eq!(
            memo.body,
            "![photo](2024/media/photo.png) ![audio](2024/media/take.m4a) ![video](2024/media/test.mp4)"
        );
        for (folder, file) in [
            ("images", "photo.png"),
            ("voice", "take.m4a"),
            ("media", "test.mp4"),
        ] {
            let old = format!("{folder}/2024-02/{file}");
            assert_eq!(
                fs::read_to_string(root.join(format!("2024/media/{file}")))
                    .expect("preserved bytes"),
                old
            );
            assert!(!root.join(old).exists());
        }
    }

    #[test]
    fn dated_layout_consolidation_refuses_to_overwrite_existing_media() {
        let context = setup_test_context();
        let root = &context.workspace_path;
        for folder in ["images", "media"] {
            let month = root.join(folder).join("2024-02");
            fs::create_dir_all(&month).expect("shard");
            fs::write(month.join("photo.png"), folder).expect("seed");
        }
        fs::create_dir_all(root.join("2024")).expect("year");
        fs::write(
            root.join("2024/2024_02_03.md"),
            "- 10:00:00\n  original\n\n",
        )
        .expect("journal");
        context.session.rebuild_projection().expect("index");
        assert_eq!(
            migrate(&context.session).expect_err("collision").code(),
            "workspace_migration_conflict"
        );
        for folder in ["images", "media"] {
            assert_eq!(
                fs::read_to_string(root.join(folder).join("2024-02/photo.png")).expect("untouched"),
                folder
            );
        }
    }

    #[test]
    fn layout_migration_preflights_all_identities_before_writing_any_file() {
        let context = migration_fixture();
        let root = &context.workspace_path;
        fs::write(root.join("2024_02_02.md"), "- 10:00:00\n  earlier\n").expect("earlier");
        context.session.rebuild_projection().expect("index both");
        fs::write(
            root.join("2024_02_03.md"),
            "- 10:00:00\n  original\n\n- 11:00:00\n  external\n",
        )
        .expect("edit");
        migrate(&context.session).expect_err("stale identity");
        assert!(
            !root.join("2024").exists(),
            "preflight must not publish any file"
        );
        assert!(root.join("2024_02_02.md").exists());
        assert!(context.session.projection_is_verified());
        drop(context.session);
        WorkspaceSession::open(context.config, context.executor).expect("no stranded migration");
    }

    #[test]
    fn layout_migration_rejects_an_unsupported_layout_before_file_changes() {
        let context = migration_fixture();
        let root = &context.workspace_path;
        fs::create_dir_all(root.join(".lomo")).expect("metadata");
        fs::write(
            root.join(".lomo/layout_head.rec"),
            unsupported_layout_head(),
        )
        .expect("future layout");
        assert_eq!(
            migrate(&context.session).expect_err("future layout").code(),
            "unsupported_workspace_layout"
        );
        assert!(root.join("2024_02_03.md").exists());
        assert!(!root.join("2024").exists());
    }

    struct ReplaceAfterWrite {
        inner: Arc<dyn PlatformActionExecutor>,
        root: std::path::PathBuf,
        prefix: &'static str,
    }

    impl PlatformActionExecutor for ReplaceAfterWrite {
        fn execute(&self, batch: &PlatformActionBatch) -> Result<PlatformBatchResult, LomoError> {
            let receipt = self.inner.execute(batch)?;
            for action in batch.actions() {
                if let PlatformAction::WriteFromExchange { path, .. }
                | PlatformAction::ArtifactWrite { path, .. } = action
                    && path.as_str().starts_with(self.prefix)
                {
                    if self.prefix == "2024/media/"
                        && !matches!(action, PlatformAction::ArtifactWrite { .. })
                    {
                        return Err(lomo_application::error::storage(
                            "unexpected_inline_media",
                            "media must use the streaming platform operation",
                        ));
                    }
                    fs::write(self.root.join(path.as_str()), b"external replacement")
                        .expect("replace after receipt");
                }
            }
            Ok(receipt)
        }
    }

    #[test]
    fn layout_migration_preserves_original_when_destination_changed_after_write() {
        for prefix in ["2024/note/", "2024/media/"] {
            let context = setup_test_context();
            let root = &context.workspace_path;
            let source = root.join("2024_02_03.md");
            fs::create_dir(root.join("images")).expect("media");
            let image = root.join("images/shot.png");
            fs::write(&image, b"original media").expect("picture");
            let original = b"- 10:00:00\n  ![photo](images/shot.png)\n";
            fs::write(&source, original).expect("reference");
            drop(context.session);
            let executor = Arc::new(ReplaceAfterWrite {
                inner: context.executor.clone(),
                root: root.clone(),
                prefix,
            });
            let session = WorkspaceSession::open(context.config.clone(), executor).expect("reopen");
            assert_eq!(
                migrate(&session)
                    .expect_err("detect changed destination")
                    .code(),
                "workspace_migration_conflict"
            );
            assert_eq!(
                fs::read(&source).expect("original document must survive"),
                original
            );
            assert_eq!(
                fs::read(&image).expect("original image must survive"),
                b"original media"
            );
            assert!(!session.projection_is_verified());
        }
    }

    #[test]
    fn layout_migration_failure_keeps_rebuild_and_writes_closed_until_retry() {
        let context = migration_fixture();
        drop(context.session);
        let fault = Arc::new(FaultInjectingExecutor {
            inner: context.executor,
            fail_on_write_path_substring: Some("2024/note/2024_02_03.md".to_owned()),
            failed: AtomicBool::new(false),
        });
        let session = WorkspaceSession::open(context.config, fault).expect("open legacy");
        migrate(&session).expect_err("injected failure");
        session
            .rebuild_projection()
            .expect_err("a rebuild cannot bypass migration");
        assert!(!session.projection_is_verified());
        migrate(&session).expect("resume migration");
        assert!(session.projection_is_verified());
    }

    #[test]
    fn layout_migration_does_not_delete_media_when_journal_aliases_source() {
        let context = migration_fixture();
        let root = &context.workspace_path;
        fs::create_dir(root.join("images")).expect("media");
        let photo = root.join("images/shot.png");
        fs::write(&photo, b"only copy").expect("original image");
        drop(context.session);
        let fault = Arc::new(FaultInjectingExecutor {
            inner: context.executor,
            fail_on_write_path_substring: Some("media/".to_owned()),
            failed: AtomicBool::new(false),
        });
        let session = WorkspaceSession::open(context.config.clone(), fault).expect("open legacy");
        migrate(&session).expect_err("stop before copy");
        let db = rusqlite::Connection::open(context.config.state_dir.join("control.db"))
            .expect("open journal");
        assert_eq!(db.execute("UPDATE migration_journal SET destination_path=source_path, action=2 WHERE action=0",[]).expect("simulate damaged journal"),1);
        migrate(&session).expect_err("a source cannot be its own backup");
        assert_eq!(fs::read(photo).expect("original survives"), b"only copy");
    }

    #[test]
    fn layout_migration_checks_in_place_rewrites_before_removing_media() {
        let context = migration_fixture();
        let root = &context.workspace_path;
        fs::create_dir(root.join("images")).expect("media");
        let photo = root.join("images/shot.png");
        fs::write(&photo, b"image").expect("original image");
        let original = b"![photo](images/shot.png)\n";
        fs::write(root.join("index.md"), original).expect("other Markdown");
        let original_digest = lomo_workspace::SourceFingerprint::of_bytes(original);
        let private_copy =
            lomo_workspace::SessionStateLayout::for_state_dir(&context.config.state_dir)
                .baselines
                .join(original_digest.as_str());
        drop(context.session);
        let executor = Arc::new(ReplaceAfterWrite {
            inner: context.executor,
            root: root.clone(),
            prefix: "index.md",
        });
        let session = WorkspaceSession::open(context.config, executor).expect("open legacy");
        migrate(&session).expect_err("third party changed the rewritten document");
        assert_eq!(fs::read(photo).expect("original survives"), b"image");
        assert_eq!(
            fs::read(root.join("index.md")).expect("third party edit"),
            b"external replacement"
        );
        assert_eq!(
            fs::read(private_copy).expect("recoverable pre-write bytes"),
            original
        );
    }

    struct InterruptDelete {
        inner: Arc<dyn PlatformActionExecutor>,
        after: bool,
    }

    impl PlatformActionExecutor for InterruptDelete {
        fn execute(&self, batch: &PlatformActionBatch) -> Result<PlatformBatchResult, LomoError> {
            if batch.actions().iter().any(|action| matches!(action, PlatformAction::Delete { path, .. } if path.as_str()=="2024_02_03.md")) {
                if self.after {
                    self.inner.execute(batch)?;
                }
                return Err(lomo_application::error::storage("interrupted_cleanup", "interrupted source removal"));
            }
            self.inner.execute(batch)
        }
    }

    #[test]
    fn layout_migration_resume_after_identity_transfer_preserves_bytes_and_ids() {
        for after in [false, true] {
            let context = migration_fixture();
            let root = &context.workspace_path;
            let source = "2024_02_03.md";
            let destination = "2024/note/2024_02_03.md";
            let original = fs::read(root.join(source)).expect("original");
            let ids = context
                .session
                .active_memo_ids_for_source_path(source)
                .expect("ids");
            assert_eq!(ids.len(), 1);
            drop(context.session);
            let fault = Arc::new(InterruptDelete {
                inner: context.executor.clone(),
                after,
            });
            let session =
                WorkspaceSession::open(context.config.clone(), fault).expect("open legacy");
            assert_eq!(
                migrate(&session).expect_err("interrupt cleanup").code(),
                "interrupted_cleanup"
            );
            assert_eq!(root.join(source).exists(), !after);
            assert_eq!(
                fs::read(root.join(destination)).expect("verified copy"),
                original
            );
            drop(session);
            let resumed = WorkspaceSession::open(context.config, context.executor).expect("resume");
            assert!(!root.join(source).exists());
            assert_eq!(
                resumed
                    .active_memo_ids_for_source_path(destination)
                    .expect("ids"),
                ids
            );
            assert_eq!(
                fs::read(root.join(destination)).expect("resumed copy"),
                original
            );
            migrate(&resumed).expect("already migrated");
        }
    }

    #[test]
    fn layout_migration_preserves_recoverable_trash_and_its_attachment() {
        let context = migration_fixture();
        let root = &context.workspace_path;
        fs::create_dir(root.join("images")).expect("media");
        fs::write(root.join("images/photo.png"), b"original attachment").expect("picture");
        let mut request = create_request("layout-picture", "2024_02_03.md");
        request.content = "photo ![[images/photo.png]]".to_owned();
        let session = &context.session;
        let created = session.create_memo(request).expect("create");
        session.settle_workspace().expect("settle");
        session
            .delete_memo(DeleteMemoRequest {
                operation_id: OperationId::parse("layout-delete").expect("operation"),
                version: lomo_application::MemoVersion::try_from(&created.commit_result)
                    .expect("version"),
                trashed_at_ms: Some(1_757_500_000_000),
            })
            .expect("trash");
        session.settle_workspace().expect("settle");
        migrate(session).expect("migrate");
        session
            .apply_trash_action(&lomo_application::TrashMemoRequest {
                operation_id: OperationId::parse("layout-restore").expect("operation"),
                version: lomo_application::MemoVersion::try_from(
                    &session
                        .projected_memo(created.memo_id.as_str())
                        .expect("read trash")
                        .expect("trashed memo")
                        .summary,
                )
                .expect("version"),
                action: lomo_application::TrashAction::Restore,
            })
            .expect("restore");
        session.settle_workspace().expect("settle");
        let restored = session
            .get_memo(&created.memo_id)
            .expect("get")
            .expect("restored");
        assert_eq!(restored.summary.source_path, "2024/note/2024_02_03.md");
        let body = lomo_workspace::SourceBytes::try_from_str(&restored.body).expect("body");
        let facts = lomo_workspace::project_markdown_facts(&body).expect("links");
        let [image] = facts.attachment_destinations() else {
            panic!("expected one restored attachment")
        };
        assert!(image.raw().starts_with("2024/media/"));
        assert_eq!(
            fs::read(root.join(image.raw())).expect("restored image"),
            b"original attachment"
        );
    }

    #[test]
    fn layout_migration_low_space_and_ambiguous_links_leave_originals_intact() {
        let context = migration_fixture();
        let root = &context.workspace_path;
        for folder in ["images/one", "images/two"] {
            fs::create_dir_all(root.join(folder)).expect("media");
            fs::write(root.join(folder).join("same.png"), folder).expect("picture");
        }
        let index = root.join("index.md");
        fs::write(&index, "![[same.png]]").expect("ambiguous reference");
        let limited = lomo_application::WorkspaceLayoutDestination::Provider {
            available_bytes: Some(1),
        };
        assert_eq!(
            context
                .session
                .migrate_workspace_layout(limited)
                .expect_err("space")
                .code(),
            "workspace_migration_space_insufficient"
        );
        assert_eq!(
            migrate(&context.session)
                .expect_err("ambiguous reference")
                .code(),
            "ambiguous_attachment_destination"
        );
        assert_eq!(
            fs::read_to_string(index).expect("reference"),
            "![[same.png]]"
        );
        assert!(root.join("2024_02_03.md").is_file());
        assert!(!root.join("2024").exists());
        for folder in ["images/one", "images/two"] {
            assert_eq!(
                fs::read_to_string(root.join(folder).join("same.png")).expect("original"),
                folder
            );
        }
    }

    #[test]
    fn layout_migration_keeps_media_for_journals_created_during_interruption() {
        let context = migration_fixture();
        let root = &context.workspace_path;
        fs::create_dir(root.join("images")).expect("images");
        let image = root.join("images/new.png");
        fs::write(&image, b"picture").expect("seed");
        drop(context.session);
        let fault = Arc::new(FaultInjectingExecutor {
            inner: context.executor,
            fail_on_write_path_substring: Some("2024/note/2024_02_03.md".to_owned()),
            failed: AtomicBool::new(false),
        });
        let session = WorkspaceSession::open(context.config, fault).expect("open legacy");
        assert_eq!(
            migrate(&session).expect_err("interrupt").code(),
            "injected_executor_failure"
        );
        let late = root.join("2024_02_04.md");
        let new_bytes = b"- 12:34:56\n  ![[images/new.png]]\n";
        fs::write(&late, new_bytes).expect("external journal");
        migrate(&session).expect_err("new legacy journal");
        assert_eq!(
            fs::read(&image).expect("old link must stay readable"),
            b"picture"
        );
        assert_eq!(fs::read(&late).expect("external document"), new_bytes);
        assert_eq!(
            session.workspace_layout_mode().expect("mode"),
            Some(lomo_workspace::WorkspaceLayoutMode::FlatLegacy)
        );
        let external = tempdir().expect("external writer");
        let index = root.join("index.md");
        fs::rename(late, &index).expect("external writer renames document");
        migrate(&session).expect_err("non-journal Markdown still links the old file");
        assert_eq!(
            fs::read(&image).expect("old image still present"),
            b"picture"
        );
        fs::rename(index, external.path().join("unrelated.md"))
            .expect("external writer withdraws document");
        migrate(&session).expect("retry");
        assert!(!image.exists());
    }

    #[test]
    fn layout_migration_resumes_an_interrupted_move_and_keeps_the_memo_id() {
        let context = setup_test_context();
        let source = "2026_11_03.md";
        let destination = "2026/note/2026_11_03.md";
        let created = context
            .session
            .create_memo(create_request("op-migrate-journal", source))
            .expect("create legacy journal");
        context
            .session
            .settle_workspace()
            .expect("commit legacy journal");
        let expected = fs::read(context.workspace_path.join(source)).expect("legacy bytes");
        drop(context.session);

        let fault = Arc::new(FaultInjectingExecutor {
            inner: context.executor.clone(),
            fail_on_write_path_substring: Some(destination.to_owned()),
            failed: AtomicBool::new(false),
        });
        let session = WorkspaceSession::open(context.config.clone(), fault).expect("open legacy");
        let error = session
            .migrate_workspace_layout(lomo_application::WorkspaceLayoutDestination::Provider {
                available_bytes: None,
            })
            .expect_err("interrupted migration");
        assert_eq!(error.code(), "injected_executor_failure");
        assert_eq!(
            fs::read(context.workspace_path.join(source)).expect("original survives"),
            expected
        );
        drop(session);

        let session = WorkspaceSession::open_for_presentation(context.config, context.executor)
            .expect("recover layout migration on startup");
        let memo = session
            .get_memo(&created.memo_id)
            .expect("query")
            .expect("original memo");
        assert_eq!(memo.summary.source_path, destination);
        assert_eq!(
            fs::read(context.workspace_path.join(destination)).expect("migrated bytes"),
            expected
        );
        assert!(!context.workspace_path.join(source).exists());
    }

    #[test]
    fn layout_migration_rewrites_media_destinations_and_preserves_literal_bytes() {
        let context = setup_test_context();
        let source = context.workspace_path.join("2024_02_03.md");
        let images = context.workspace_path.join("images");
        fs::create_dir(&images).expect("images directory");
        let image = images.join("photo.png");
        fs::write(&image, b"image content").expect("legacy image");
        fs::write(
            &source,
            concat!(
                "- 12:00:00\r\n",
                "  ![photo](images/photo.png#crop)\r\n",
                "  ![[images/photo.png|alias]]\r\n",
                "  <img src='images/photo.png' alt='literal'>\r\n",
                "  `<img src='images/photo.png'>`\r\n",
            ),
        )
        .expect("legacy journal");
        context
            .session
            .rebuild_projection()
            .expect("index legacy journal");
        let old_ids = context
            .session
            .active_memo_ids_for_source_path("2024_02_03.md")
            .expect("legacy memo IDs");
        assert_eq!(old_ids.len(), 1);

        context
            .session
            .migrate_workspace_layout(lomo_application::WorkspaceLayoutDestination::Provider {
                available_bytes: None,
            })
            .expect("shard library");
        let target = "2024/note/2024_02_03.md";
        let markdown =
            fs::read_to_string(context.workspace_path.join(target)).expect("sharded Markdown");
        let media = fs::read_dir(context.workspace_path.join("2024/media"))
            .expect("media month")
            .next()
            .expect("one attachment")
            .expect("attachment file")
            .path();
        assert_eq!(
            fs::read(&media).expect("attachment bytes"),
            b"image content"
        );
        let name = media
            .file_name()
            .and_then(std::ffi::OsStr::to_str)
            .expect("attachment name");
        assert!(markdown.contains(&format!("![photo](2024/media/{name}#crop)\r\n")));
        assert!(markdown.contains(&format!("![[2024/media/{name}|alias]]\r\n")));
        assert!(markdown.contains(&format!("<img src='2024/media/{name}' alt='literal'>\r\n")));
        assert!(markdown.contains("`<img src='images/photo.png'>`\r\n"));
        assert!(!image.exists());
        assert_eq!(
            context
                .session
                .active_memo_ids_for_source_path(target)
                .expect("migrated IDs"),
            old_ids
        );
    }

    #[test]
    fn layout_migration_preserves_explicit_links_to_duplicate_legacy_media_names() {
        let context = setup_test_context();
        let root = &context.workspace_path;
        for path in ["images/first/photo.png", "images/second/photo.png"] {
            let target = root.join(path);
            fs::create_dir_all(target.parent().expect("image parent")).expect("directory");
            fs::write(target, b"same image bytes").expect("legacy image");
        }
        fs::write(
            root.join("2024_02_03.md"),
            "- 12:00:00\n  ![first](images/first/photo.png)\n  ![second](images/second/photo.png)\n",
        )
        .expect("legacy journal");
        context
            .session
            .rebuild_projection()
            .expect("index legacy workspace");
        context
            .session
            .migrate_workspace_layout(lomo_application::WorkspaceLayoutDestination::Provider {
                available_bytes: None,
            })
            .expect("shard duplicate names");

        let markdown = fs::read_to_string(root.join("2024/note/2024_02_03.md")).expect("journal");
        let targets = lomo_workspace::project_markdown_facts(
            &lomo_workspace::SourceBytes::try_from_str(&markdown).expect("source"),
        )
        .expect("parse journal");
        let [first, second] = targets.attachment_destinations() else {
            panic!("both attachments must survive");
        };
        assert_ne!(first.raw(), second.raw());
        for target in [first, second] {
            assert!(target.raw().starts_with("2024/media/"));
            assert_eq!(
                fs::read(root.join(target.raw())).expect("image"),
                b"same image bytes"
            );
        }
    }

    #[test]
    fn layout_authority_presentation_open_issues_no_workspace_action() {
        let context = setup_test_context();
        fs::write(
            context.workspace_path.join("2026_11_01.md"),
            "- 12:00:00\nretained memo\n",
        )
        .expect("seed document");
        context
            .session
            .rebuild_projection()
            .expect("verified index");
        let config = context.config.clone();
        let witness = Arc::new(WorkspaceActionWitness {
            inner: context.executor.clone(),
            actions: Mutex::new(Vec::new()),
        });
        drop(context.session);

        let session = WorkspaceSession::open_for_presentation(config, witness.clone())
            .expect("retained open");

        assert_eq!(
            witness.take(),
            Vec::<String>::new(),
            "presentation open touched the workspace"
        );
        let page = session
            .query_memos_page(
                &MemoQuery {
                    search_text: None,
                    filters: lomo_store::MemoFilters::default(),
                    sort: lomo_store::MemoSort::default(),
                },
                None,
                None,
                lomo_core::PageSize::new(20).expect("page size"),
            )
            .expect("retained page");
        assert_eq!(page.items.len(), 1);
    }

    #[test]
    fn retained_projection_is_visible_only_under_its_verified_workspace_binding() {
        let context = setup_test_context();
        fs::write(
            context.workspace_path.join("2026_11_01.md"),
            "- 12:00:00\nbound workspace memo\n",
        )
        .expect("seed document");
        let witness = Arc::new(WorkspaceActionWitness {
            inner: context.executor.clone(),
            actions: Mutex::new(Vec::new()),
        });
        drop(context.session);
        let open = |binding: &str| {
            WorkspaceSession::open_bound_for_presentation(
                context.config.clone(),
                witness.clone(),
                binding.to_owned(),
            )
            .expect("open")
        };
        let first = open("workspace-a");
        assert!(first.projection_is_verified());
        assert_ne!(witness.take(), Vec::<String>::new());
        drop(first);

        let retained = open("workspace-a");
        assert!(!retained.projection_is_verified());
        assert_eq!(witness.take(), Vec::<String>::new());
        drop(retained);

        let rebound = open("workspace-b");
        assert!(rebound.projection_is_verified());
        assert_ne!(witness.take(), Vec::<String>::new());
    }

    #[test]
    fn layout_authority_unsupported_head_fails_revalidation_after_presentation() {
        let context = setup_test_context();
        fs::write(
            context.workspace_path.join("2026_11_01.md"),
            "- 12:00:00\nretained memo\n",
        )
        .expect("seed document");
        context
            .session
            .rebuild_projection()
            .expect("verified index");
        let config = context.config.clone();
        let executor = context.executor.clone();
        drop(context.session);
        let lomo_dir = context.workspace_path.join(".lomo");
        fs::create_dir_all(&lomo_dir).expect("lomo dir");
        let head = unsupported_layout_head();
        fs::write(lomo_dir.join("layout_head.rec"), &head).expect("foreign layout head");

        let session = WorkspaceSession::open_for_presentation(config, executor)
            .expect("presentation never consumes workspace layout facts");
        let failure = session
            .rebuild_projection()
            .expect_err("revalidation consumes workspace facts and must reject the layout");

        assert_eq!(failure.code(), "unsupported_workspace_layout");
        assert!(
            !session.projection_is_verified(),
            "an unsupported layout cannot open writes"
        );
        assert_eq!(
            fs::read(lomo_dir.join("layout_head.rec")).expect("head bytes"),
            head
        );
    }

    #[test]
    fn layout_authority_create_observes_layout_head_once() {
        let context = setup_test_context();
        let config = context.config.clone();
        let witness = Arc::new(WorkspaceActionWitness {
            inner: context.executor.clone(),
            actions: Mutex::new(Vec::new()),
        });
        drop(context.session);
        let session = WorkspaceSession::open(config, witness.clone()).expect("open session");
        witness.take();

        session
            .create_memo(create_request("op-layout-once", "2026_11_05.md"))
            .expect("create");
        session
            .settle_workspace()
            .expect("committed writes converge");

        let layout_reads = witness
            .take()
            .into_iter()
            .filter(|action| action == LAYOUT_HEAD_READ)
            .count();
        assert_eq!(
            layout_reads, 1,
            "the transaction apply boundary owns the layout check"
        );
    }

    #[test]
    fn layout_authority_create_is_rejected_before_writing_an_unsupported_layout() {
        let context = setup_test_context();
        let lomo_dir = context.workspace_path.join(".lomo");
        fs::create_dir_all(&lomo_dir).expect("lomo dir");
        fs::write(lomo_dir.join("layout_head.rec"), unsupported_layout_head())
            .expect("foreign layout head");

        // The intent commits; the apply boundary refuses the foreign layout while converging,
        // so no byte reaches the workspace and the stall is surfaced to the next settle.
        context
            .session
            .create_memo(create_request("op-layout-reject", "2026_11_06.md"))
            .expect("intent commits");
        let failure = context
            .session
            .settle_workspace()
            .expect_err("unsupported layout");

        assert_eq!(failure.code(), "unsupported_workspace_layout");
        assert!(!context.workspace_path.join("2026_11_06.md").exists());
    }

    fn first_page(session: &WorkspaceSession) -> Vec<lomo_store::MemoSummary> {
        session
            .query_memos_page(
                &MemoQuery {
                    search_text: None,
                    filters: lomo_store::MemoFilters::default(),
                    sort: lomo_store::MemoSort::default(),
                },
                None,
                None,
                lomo_core::PageSize::new(20).expect("page size"),
            )
            .expect("page")
            .items
    }

    fn witnessed_session() -> (TestWorkspace, WorkspaceSession, Arc<WorkspaceActionWitness>) {
        let context = setup_test_context();
        let witness = Arc::new(WorkspaceActionWitness {
            inner: context.executor.clone(),
            actions: Mutex::new(Vec::new()),
        });
        let config = context.config.clone();
        let session = WorkspaceSession::open(config, witness.clone()).expect("open session");
        witness.take();
        (context, session, witness)
    }

    #[test]
    fn accepted_create_is_visible_before_workspace_io_and_commits_in_place() {
        let (context, session, witness) = witnessed_session();

        let (accepted_id, accepted_revision, chronology, committed) = {
            let accepted = session
                .accept_create(create_request("op-accept", "2026_11_07.md"))
                .expect("accept");
            let accepted_id = accepted.publication().memo_id.clone();
            let accepted_revision = accepted.publication().core_revision;

            assert_eq!(
                witness.take(),
                Vec::<String>::new(),
                "acceptance touched the workspace"
            );
            let pending = first_page(&session);
            assert_eq!(pending.len(), 1);
            assert_eq!(pending[0].memo_id, accepted_id);
            assert!(
                pending[0].is_pending,
                "an accepted create is published as pending"
            );
            let chronology = lomo_application::calendar::memo_chronology(
                "2026_11_07",
                "12:00:00",
                &context.config.time_zone,
            )
            .expect("document chronology");
            assert_eq!(pending[0].created_at_ms, chronology);
            assert!(accepted_revision > 0);
            assert!(!context.workspace_path.join("2026_11_07.md").exists());

            (
                accepted_id,
                accepted_revision,
                chronology,
                accepted.commit().expect("commit"),
            )
        };

        assert_eq!(committed.memo_id.as_str(), accepted_id);
        assert!(committed.commit_result.core_revision > accepted_revision);
        let page = first_page(&session);
        assert_eq!(page.len(), 1);
        assert_eq!(page[0].memo_id, accepted_id);
        assert!(!page[0].is_pending);
        assert_eq!(page[0].created_at_ms, chronology);
        session
            .settle_workspace()
            .expect("committed writes converge");
        assert!(context.workspace_path.join("2026_11_07.md").exists());
    }

    #[test]
    fn accepted_create_retry_recovers_the_original_receipt_in_the_same_session() {
        let context = setup_test_context();
        let executor = Arc::new(FaultInjectingExecutor {
            inner: context.executor.clone(),
            fail_on_write_path_substring: Some(".md".to_owned()),
            failed: AtomicBool::new(false),
        });
        let session = WorkspaceSession::open(context.config.clone(), executor).expect("open");
        let request = create_request("op-live-retry", "2026_11_09.md");
        let (identity, _) = {
            let first = session
                .accept_create(request.clone())
                .expect("first acceptance");
            // Write-behind publishes the intent; an injected identity write fails during convergence.
            (
                first.publication().memo_id.clone(),
                first.commit().expect("intent commits"),
            )
        };
        let failure = session
            .settle_workspace()
            .expect_err("injected write failure");
        assert_eq!(failure.code(), "injected_executor_failure");

        let committed = {
            let retry = session.accept_create(request).expect("accept retry");
            assert_eq!(retry.publication().memo_id, identity);
            assert!(
                retry.publication().idempotent_replay,
                "the retry drains the queued intent first and answers with its committed receipt"
            );
            let page = first_page(&session);
            assert_eq!(page.len(), 1);
            assert!(
                !page[0].is_pending,
                "recovery already committed the original create"
            );
            retry.commit().expect("return recovered receipt")
        };
        assert_eq!(committed.memo_id.as_str(), identity);
        let bytes = fs::read_to_string(context.workspace_path.join("2026_11_09.md"))
            .expect("durable document");
        assert_eq!(bytes.matches("memo for op-live-retry").count(), 1);
    }

    #[test]
    fn accepted_create_failing_its_commit_withdraws_the_pending_row() {
        let (context, session, _witness) = witnessed_session();
        let mut request = create_request("op-accept-conflict", "2026_11_08.md");
        request.expected_document_fingerprint = Some("0".repeat(64));

        let (accepted_revision, withdrawn) = {
            let accepted = session.accept_create(request).expect("accept");
            (
                accepted.publication().core_revision,
                accepted
                    .commit()
                    .expect_err("stale baseline must fail the commit"),
            )
        };

        let withdrawal = withdrawn
            .withdrawal
            .as_ref()
            .expect("withdrawal succeeded")
            .as_ref()
            .expect("pending row removed");
        assert!(withdrawal.core_revision > accepted_revision);
        assert_eq!(first_page(&session), Vec::new());
        assert!(!context.workspace_path.join("2026_11_08.md").exists());
    }

    #[test]
    fn dropped_accepted_create_withdraws_the_pending_row() {
        let (_context, session, _witness) = witnessed_session();

        let accepted = session
            .accept_create(create_request("op-accept-dropped", "2026_11_09.md"))
            .expect("accept");
        assert_eq!(first_page(&session).len(), 1);
        drop(accepted);

        assert_eq!(first_page(&session), Vec::new());
        session
            .create_memo(create_request("op-after-drop", "2026_11_09.md"))
            .expect("the transaction lock is released with the acceptance");
        session
            .settle_workspace()
            .expect("committed writes converge");
        assert_eq!(first_page(&session).len(), 1);
    }

    #[test]
    fn accepted_create_replay_reports_the_committed_receipt_without_a_pending_row() {
        let (_context, session, _witness) = witnessed_session();
        let first = session
            .create_memo(create_request("op-accept-replay", "2026_11_10.md"))
            .expect("first create");
        session
            .settle_workspace()
            .expect("committed writes converge");

        let replayed = session
            .accept_create(create_request("op-accept-replay", "2026_11_10.md"))
            .expect("replay accept");

        assert!(replayed.publication().idempotent_replay);
        assert_eq!(replayed.publication().memo_id, first.memo_id.as_str());
        assert!(first_page(&session).iter().all(|memo| !memo.is_pending));
        assert_eq!(replayed.commit().expect("replay").memo_id, first.memo_id);
    }

    #[test]
    fn memo_reference_creation_navigation_and_edit_leave_the_target_file_untouched() {
        let ctx = setup_test_context();
        let session = &ctx.session;
        let target = session
            .create_memo(create_request("reference-target", "2026_09_09.md"))
            .expect("target");
        session.settle_workspace().expect("target on disk");
        let path = ctx.workspace_path.join("2026_09_09.md");
        let original = fs::read(&path).expect("target bytes");
        let id = target.memo_id.as_str();
        let quote = session
            .format_memo_reference(id, None, true, None)
            .expect("compose quote");
        assert!(quote.contains("[[2026_09_09#12:00:00|"), "{quote}");
        let mut request = create_request("reference-source", "2026_09_10.md");
        request.content = format!("{quote}\n\nNew thought");
        let source = session.create_memo(request).expect("publish");
        session.settle_workspace().expect("source on disk");
        let source_id = source.memo_id.as_str();
        assert_eq!(
            session.memo_references(id, None, 0).expect("incoming").ids,
            [source_id]
        );
        assert_eq!(
            session
                .memo_references(source_id, Some("2026_09_09#12:00:00"), 0)
                .expect("target")
                .ids,
            [id]
        );
        session
            .update_memo(UpdateMemoRequest {
                operation_id: OperationId::parse("remove-reference").expect("operation"),
                version: lomo_application::MemoVersion::try_from(&source.commit_result)
                    .expect("version"),
                content: "New thought".to_owned(),
                pending_promotes: Vec::new(),
            })
            .expect("edit");
        session.settle_workspace().expect("edit on disk");
        assert_eq!(
            session.memo_references(id, None, 0).expect("updated").total,
            0
        );
        assert_eq!(fs::read(path).expect("target unchanged"), original);
    }

    #[test]
    fn same_second_identical_content_memos_have_independent_stable_ids_and_clean_markdown() {
        let ctx = setup_test_context();
        let path = RelativeWorkspacePath::parse("2026_09_09.md").expect("valid path");

        // 1. Create three identical memos at the exact same second
        let body = "Same identical memo text";
        let res1 = ctx
            .session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse("op-create-1").expect("valid op"),
                relative_path: Some(path.clone()),
                time_token: Some("10:00:00".to_string()),
                content: body.to_string(),
                expected_document_fingerprint: None,
                pinned: false,
                pending_promotes: Vec::new(),
                chronology_epoch_ms: None,
                date_format: None,
                timestamp_format: None,
            })
            .expect("create 1");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");

        let res2 = ctx
            .session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse("op-create-2").expect("valid op"),
                relative_path: Some(path.clone()),
                time_token: Some("10:00:00".to_string()),
                content: body.to_string(),
                expected_document_fingerprint: Some(res1.commit_result.file_fingerprint.clone()),
                pinned: false,
                pending_promotes: Vec::new(),
                chronology_epoch_ms: None,
                date_format: None,
                timestamp_format: None,
            })
            .expect("create 2");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");

        let res3 = ctx
            .session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse("op-create-3").expect("valid op"),
                relative_path: Some(path.clone()),
                time_token: Some("10:00:00".to_string()),
                content: body.to_string(),
                expected_document_fingerprint: Some(res2.commit_result.file_fingerprint.clone()),
                pinned: false,
                pending_promotes: Vec::new(),
                chronology_epoch_ms: None,
                date_format: None,
                timestamp_format: None,
            })
            .expect("create 3");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");

        // All three IDs must be distinct and non-empty
        assert_ne!(res1.memo_id, res2.memo_id);
        assert_ne!(res2.memo_id, res3.memo_id);
        assert_ne!(res1.memo_id, res3.memo_id);

        // Markdown file inspection: No machine markers, clean standard Markdown
        let md_content =
            fs::read_to_string(ctx.workspace_path.join("2026_09_09.md")).expect("read md");
        assert!(!md_content.contains("<!--"));
        assert!(!md_content.contains("-->"));
        assert!(!md_content.contains("id:"));
        assert!(!md_content.contains("memo-"));
        assert_eq!(
            md_content.trim(),
            "- 10:00:00\nSame identical memo text\n\n- 10:00:00\nSame identical memo text\n\n- 10:00:00\nSame identical memo text"
        );

        // 2. Update middle item (res2)
        let update_res = ctx
            .session
            .update_memo(UpdateMemoRequest {
                operation_id: OperationId::parse("op-update-mid").expect("valid op"),
                version: lomo_application::MemoVersion {
                    id: res2.memo_id.clone(),
                    revision: res2.commit_result.content_revision,
                    fingerprint: res3.commit_result.file_fingerprint.clone(),
                },
                content: "Updated middle content".to_string(),
                pending_promotes: Vec::new(),
            })
            .expect("update middle");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");

        // Sibling memos (res1, res3) must retain their original identities! No renumbering!
        let proj1 = ctx
            .session
            .get_memo(&res1.memo_id)
            .expect("get 1")
            .expect("found 1");
        let proj2 = ctx
            .session
            .get_memo(&res2.memo_id)
            .expect("get 2")
            .expect("found 2");
        let proj3 = ctx
            .session
            .get_memo(&res3.memo_id)
            .expect("get 3")
            .expect("found 3");

        assert_eq!(proj1.summary.memo_id, res1.memo_id.as_str());
        assert_eq!(proj1.body, body);
        assert_eq!(proj2.summary.memo_id, res2.memo_id.as_str());
        assert_eq!(proj2.body, "Updated middle content");
        assert_eq!(proj3.summary.memo_id, res3.memo_id.as_str());
        assert_eq!(proj3.body, body);

        // 3. Delete middle item (res2)
        let _del_res = ctx
            .session
            .delete_memo(DeleteMemoRequest {
                operation_id: OperationId::parse("op-del-mid").expect("valid op"),
                version: lomo_application::MemoVersion::try_from(&update_res.commit_result)
                    .expect("version"),
                trashed_at_ms: Some(1_700_000_000_000),
            })
            .expect("delete middle");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");

        // Verify remaining memos on disk still retain original IDs
        let remaining1 = ctx
            .session
            .get_memo(&res1.memo_id)
            .expect("get 1")
            .expect("found 1");
        let remaining3 = ctx
            .session
            .get_memo(&res3.memo_id)
            .expect("get 3")
            .expect("found 3");
        assert_eq!(remaining1.summary.memo_id, res1.memo_id.as_str());
        assert_eq!(remaining3.summary.memo_id, res3.memo_id.as_str());

        let md_after_delete =
            fs::read_to_string(ctx.workspace_path.join("2026_09_09.md")).expect("read md");
        assert_eq!(
            md_after_delete.trim(),
            "- 10:00:00\nSame identical memo text\n\n- 10:00:00\nSame identical memo text"
        );
    }

    #[test]
    fn cold_cache_and_copied_workspace_recovers_same_ids_history_and_pins_from_physical_facts() {
        let ctx = setup_test_context();
        let path = RelativeWorkspacePath::parse("2026_09_09.md").expect("valid path");

        let res1 = ctx
            .session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse("op-cold-1").expect("valid op"),
                relative_path: Some(path.clone()),
                time_token: Some("09:00:00".to_string()),
                content: "First pinned memo".to_string(),
                expected_document_fingerprint: None,
                pinned: true,
                pending_promotes: Vec::new(),
                chronology_epoch_ms: None,
                date_format: None,
                timestamp_format: None,
            })
            .expect("create 1");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");

        let res2 = ctx
            .session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse("op-cold-2").expect("valid op"),
                relative_path: Some(path.clone()),
                time_token: Some("11:00:00".to_string()),
                content: "Second memo with history".to_string(),
                expected_document_fingerprint: Some(res1.commit_result.file_fingerprint.clone()),
                pinned: false,
                pending_promotes: Vec::new(),
                chronology_epoch_ms: None,
                date_format: None,
                timestamp_format: None,
            })
            .expect("create 2");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");

        // Update res2 to create history snapshot
        let _up_res = ctx
            .session
            .update_memo(UpdateMemoRequest {
                operation_id: OperationId::parse("op-cold-update").expect("valid op"),
                version: lomo_application::MemoVersion::try_from(&res2.commit_result)
                    .expect("version"),
                content: "Second memo updated text".to_string(),
                pending_promotes: Vec::new(),
            })
            .expect("update 2");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");

        // Explicitly pin res1 to ensure state record is written
        let _pin_res = ctx
            .session
            .pin_memo(
                PinMemoRequest::new(
                    OperationId::parse("op-cold-pin").expect("valid op"),
                    res1.memo_id.clone(),
                    PinPolicy::Pinned {
                        at_ms: Some(1_700_000_100_000),
                    },
                )
                .expect("valid pin command"),
            )
            .expect("pin memo");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");

        let orig_device_id = ctx.session.device_id().to_string();

        // Now open a brand new session in a fresh cache/exchange/runtime with copied control.db
        // (and fresh state dir except control.db, so device_id is freshly minted)!
        drop(ctx.session);
        let new_state_dir = tempdir().expect("new state dir");
        fs::copy(
            ctx.config.state_dir.join("control.db"),
            new_state_dir.path().join("control.db"),
        )
        .expect("copy control.db to copied device");
        let new_cache_dir = tempdir().expect("new cache dir");
        let new_runtime_dir = tempdir().expect("new runtime dir");
        let new_exchange_dir = tempdir().expect("new exchange dir");

        let new_executor =
            Arc::new(FsPlatformActionExecutor::new(new_exchange_dir.path()).expect("new executor"));
        new_executor
            .bind_root(ctx.config.capability.clone(), &ctx.workspace_path)
            .expect("bind root to same workspace");

        let new_config = WorkspaceSessionConfig {
            capability: ctx.config.capability.clone(),
            root_id: WorkspaceRootId::Notes,
            workspace_generation: lomo_workspace::WorkspaceGenerationId::mint()
                .expect("workspace generation"),
            time_zone: "UTC".to_owned(),
            date_format: lomo_application::calendar::DateFormat::default(),
            state_dir: new_state_dir.path().to_path_buf(),
            cache_dir: new_cache_dir.path().to_path_buf(),
            runtime_dir: new_runtime_dir.path().to_path_buf(),
            exchange_dir: new_exchange_dir.path().to_path_buf(),
            media_stage_root: new_exchange_dir.path().join("media-stage"),
        };

        let session2 = WorkspaceSession::open(new_config, new_executor).expect("open session 2");

        // Device identity must NOT be inherited from workspace!
        assert_ne!(session2.device_id(), orig_device_id);

        // Open already rebuilt from physical facts. A later refresh must reconcile.
        let rebuild_res = session2.rebuild_projection().expect("rebuild projection");
        assert!(!rebuild_res.rewritten);
        assert_eq!(rebuild_res.memos_indexed, 2);
        let high_water = rebuild_res.high_water_revision;
        let reconciled = session2
            .rebuild_projection()
            .expect("unchanged workspace must reconcile");
        assert!(!reconciled.rewritten);
        assert_eq!(reconciled.high_water_revision, high_water);
        assert_eq!(reconciled.memos_indexed, 2);

        fs::write(
            ctx.workspace_path.join("2026_09_10.md"),
            "- 08:00:00\nexternal added memo\n",
        )
        .expect("external memo");
        let rewritten = session2
            .rebuild_projection()
            .expect("external markdown must rewrite");
        assert!(rewritten.rewritten);
        assert_eq!(rewritten.memos_indexed, 3);

        // Assert that res1 is pinned and has identical memo_id
        let memo1 = session2
            .get_memo(&res1.memo_id)
            .expect("get 1")
            .expect("found 1");
        assert_eq!(memo1.summary.memo_id, res1.memo_id.as_str());
        assert!(
            memo1.summary.is_pinned,
            "memo1 must be reconstructed as pinned from .lomo state facts!"
        );

        // Assert that res2 has identical memo_id and updated text
        let memo2 = session2
            .get_memo(&res2.memo_id)
            .expect("get 2")
            .expect("found 2");
        assert_eq!(memo2.summary.memo_id, res2.memo_id.as_str());
        assert_eq!(memo2.body, "Second memo updated text");

        // Query pinned list
        let pinned_list = session2
            .list_memos(&MemoQuery {
                search_text: None,
                filters: lomo_store::MemoFilters {
                    pinned_only: true,
                    ..lomo_store::MemoFilters::default()
                },
                sort: lomo_store::MemoSort::default(),
            })
            .expect("list pinned");
        assert_eq!(pinned_list.items.len(), 1);
        assert_eq!(pinned_list.items[0].memo_id, res1.memo_id.as_str());
    }

    #[test]
    fn stale_baseline_rejects_overwrite_and_preserves_three_way_evidence() {
        let ctx = setup_test_context();
        let path = RelativeWorkspacePath::parse("2026_09_09.md").expect("valid path");

        let res = ctx
            .session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse("op-stale-1").expect("valid op"),
                relative_path: Some(path.clone()),
                time_token: Some("12:00:00".to_string()),
                content: "Original baseline text".to_string(),
                expected_document_fingerprint: None,
                pinned: false,
                pending_promotes: Vec::new(),
                chronology_epoch_ms: None,
                date_format: None,
                timestamp_format: None,
            })
            .expect("create");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");

        let baseline_fingerprint = res.commit_result.file_fingerprint.clone();

        // Simulate external edit: modifying the file on disk directly
        let file_path = ctx.workspace_path.join("2026_09_09.md");
        let external_content = "- 12:00:00 Externally modified text\n";
        fs::write(&file_path, external_content).expect("external write");

        // Now attempt to update using the stale baseline
        let update_err = ctx
            .session
            .update_memo(UpdateMemoRequest {
                operation_id: OperationId::parse("op-stale-update").expect("valid op"),
                version: lomo_application::MemoVersion {
                    id: res.memo_id.clone(),
                    revision: res.commit_result.content_revision,
                    fingerprint: baseline_fingerprint.clone(),
                },
                content: "My local draft edit".to_string(),
                pending_promotes: Vec::new(),
            })
            .expect_err("must reject stale baseline");

        assert_eq!(update_err.category(), ErrorCategory::Conflict);

        // Disk content must NOT be overwritten!
        let disk_now = fs::read_to_string(&file_path).expect("read disk");
        assert_eq!(disk_now, external_content);

        // Draft evidence must be preserved in state_dir/drafts/
        let drafts_dir = ctx.config.state_dir.join("drafts");
        assert!(drafts_dir.exists(), "drafts directory must exist");
        let draft_evidence = fs::read_to_string(drafts_dir.join("op-stale-update.json"))
            .expect("read draft evidence");
        assert!(draft_evidence.contains("My local draft edit"));
        assert!(draft_evidence.contains(&baseline_fingerprint));
    }

    /// A wrapper around `PlatformActionExecutor` that can inject failures on specific actions.
    struct SourceBatchWitness {
        inner: Arc<FsPlatformActionExecutor>,
        width: std::sync::atomic::AtomicUsize,
    }

    impl PlatformActionExecutor for SourceBatchWitness {
        fn execute(&self, batch: &PlatformActionBatch) -> Result<PlatformBatchResult, LomoError> {
            let sources = batch.actions().iter().filter(|action| {
                matches!(action, PlatformAction::Read { path, .. }
                    if path.as_str() == "2026_09_09.md" || path.as_str().starts_with(".lomo/identity/"))
            }).count();
            if batch.actions().iter().any(|action| {
                matches!(action, PlatformAction::Read { path, .. } if path.as_str().starts_with(".lomo/identity/"))
            }) {
                let err = LomoError::from_platform_boundary(
                    ErrorCategory::Validation,
                    "unexpected_identity_read",
                    RetryDisposition::Never,
                    None,
                    None,
                    "identity now comes from control.db with zero platform reads",
                );
                return match err {
                    Ok(e) | Err(e) => Err(e),
                };
            }
            self.width.fetch_max(sources, Ordering::SeqCst);
            self.inner.execute(batch)
        }
    }

    #[test]
    fn appending_reads_the_document_and_identity_in_one_independent_batch() {
        let ctx = setup_test_context();
        let create = |operation: &str, body: &str| CreateMemoRequest {
            operation_id: OperationId::parse(operation).expect("op"),
            relative_path: Some(RelativeWorkspacePath::parse("2026_09_09.md").expect("path")),
            time_token: Some("10:00:00".to_owned()),
            content: body.to_owned(),
            expected_document_fingerprint: None,
            pinned: false,
            pending_promotes: Vec::new(),
            chronology_epoch_ms: None,
            date_format: None,
            timestamp_format: None,
        };
        ctx.session
            .create_memo(create("batch-seed", "original memo"))
            .expect("seed");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");
        let witness = Arc::new(SourceBatchWitness {
            inner: Arc::clone(&ctx.executor),
            width: std::sync::atomic::AtomicUsize::new(0),
        });
        let executor: Arc<dyn PlatformActionExecutor> = Arc::<SourceBatchWitness>::clone(&witness);
        let session = WorkspaceSession::open(ctx.config.clone(), executor).expect("reopen");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");
        witness.width.store(0, Ordering::SeqCst);
        let result = session
            .create_memo(create("batch-append", "new memo"))
            .expect("append");
        session
            .settle_workspace()
            .expect("committed writes converge");
        assert_eq!(
            witness.width.load(Ordering::SeqCst),
            1,
            "appending reads only the document from platform storage now that control.db owns identity"
        );
        assert_eq!(
            session
                .get_memo(&result.memo_id)
                .expect("read")
                .expect("memo")
                .body,
            "new memo"
        );
        assert!(
            fs::read_to_string(ctx.workspace_path.join("2026_09_09.md"))
                .expect("bytes")
                .contains("original memo")
        );
    }

    /// One transient write fault; recovery on this same executor then uses the real platform.
    struct FaultInjectingExecutor {
        inner: Arc<dyn PlatformActionExecutor>,
        fail_on_write_path_substring: Option<String>,
        failed: AtomicBool,
    }

    impl PlatformActionExecutor for FaultInjectingExecutor {
        fn execute(&self, batch: &PlatformActionBatch) -> Result<PlatformBatchResult, LomoError> {
            if let Some(target) = &self.fail_on_write_path_substring {
                for action in batch.actions() {
                    if let PlatformAction::WriteFromExchange { path, .. }
                    | PlatformAction::ArtifactWrite { path, .. } = action
                    {
                        if !path.as_str().contains(target)
                            || self.failed.swap(true, Ordering::SeqCst)
                        {
                            continue;
                        }
                        return Err(LomoError::from_platform_boundary(
                            ErrorCategory::Storage,
                            "injected_executor_failure",
                            RetryDisposition::Never,
                            None,
                            None,
                            &format!("injected failure on writing {}", path.as_str()),
                        )
                        .unwrap_or_else(|e| e));
                    }
                }
            }
            self.inner.execute(batch)
        }
    }

    #[test]
    fn failure_recovery_reuses_operation_and_memo_id_without_duplication_and_rejects_mismatched_replay()
     {
        let workspace_dir = tempdir().expect("workspace dir");
        let state_dir = tempdir().expect("state dir");
        let cache_dir = tempdir().expect("cache dir");
        let runtime_dir = tempdir().expect("runtime dir");
        let exchange_dir = tempdir().expect("exchange dir");

        let real_executor =
            Arc::new(FsPlatformActionExecutor::new(exchange_dir.path()).expect("executor"));
        let capability = CapabilityToken::parse("test-notes-root").expect("capability token");
        real_executor
            .bind_root(capability.clone(), workspace_dir.path())
            .expect("bind root");

        let fault_executor = Arc::new(FaultInjectingExecutor {
            inner: real_executor.clone(),
            fail_on_write_path_substring: Some(".md".to_string()),
            failed: AtomicBool::new(false),
        });

        let config = WorkspaceSessionConfig {
            capability,
            root_id: WorkspaceRootId::Notes,
            workspace_generation: lomo_workspace::WorkspaceGenerationId::mint()
                .expect("workspace generation"),
            time_zone: "UTC".to_owned(),
            date_format: lomo_application::calendar::DateFormat::default(),
            state_dir: state_dir.path().to_path_buf(),
            cache_dir: cache_dir.path().to_path_buf(),
            runtime_dir: runtime_dir.path().to_path_buf(),
            exchange_dir: exchange_dir.path().to_path_buf(),
            media_stage_root: exchange_dir.path().join("media-stage"),
        };

        let session = WorkspaceSession::open(config.clone(), fault_executor).expect("open session");
        let op_id = OperationId::parse("op-fail-retry-1").expect("valid op");
        let path = RelativeWorkspacePath::parse("2026_09_09.md").expect("valid path");

        // Create with injected failure on .lomo/identity: the intent commits and the failure
        // surfaces while its bytes converge.
        session
            .create_memo(CreateMemoRequest {
                operation_id: op_id.clone(),
                relative_path: Some(path.clone()),
                time_token: Some("14:00:00".to_string()),
                content: "Fault injection memo text".to_string(),
                expected_document_fingerprint: None,
                pinned: false,
                pending_promotes: Vec::new(),
                chronology_epoch_ms: None,
                date_format: None,
                timestamp_format: None,
            })
            .expect("intent commits");
        let err = session
            .settle_workspace()
            .expect_err("should fail due to injected failure");

        assert_eq!(err.code(), "injected_executor_failure");
        drop(session);

        // Now remove the fault injection and retry with the SAME operation_id and SAME payload.
        // Recovery is a new process: the previous session must release the private projection.
        let session_recovered =
            WorkspaceSession::open(config, real_executor).expect("open recovered session");

        let _retry_res = session_recovered
            .create_memo(CreateMemoRequest {
                operation_id: op_id.clone(),
                relative_path: Some(path.clone()),
                time_token: Some("14:00:00".to_string()),
                content: "Fault injection memo text".to_string(),
                expected_document_fingerprint: None,
                pinned: false,
                pending_promotes: Vec::new(),
                chronology_epoch_ms: None,
                date_format: None,
                timestamp_format: None,
            })
            .expect("retry must succeed");
        session_recovered
            .settle_workspace()
            .expect("committed writes converge");

        // Must NOT append a second duplicate entry into markdown!
        let md_content =
            fs::read_to_string(workspace_dir.path().join("2026_09_09.md")).expect("read md");
        let count = md_content.matches("Fault injection memo text").count();
        assert_eq!(count, 1, "Duplicate memo must not be appended on retry!");

        // Now attempt to replay the SAME operation_id with a DIFFERENT payload: must be rejected!
        let replay_err = session_recovered
            .create_memo(CreateMemoRequest {
                operation_id: op_id,
                relative_path: Some(path),
                time_token: Some("14:00:00".to_string()),
                content: "Different payload with same op_id".to_string(),
                expected_document_fingerprint: None,
                pinned: false,
                pending_promotes: Vec::new(),
                chronology_epoch_ms: None,
                date_format: None,
                timestamp_format: None,
            })
            .expect_err("must reject replay with different payload");

        assert_eq!(replay_err.category(), ErrorCategory::Conflict);
    }

    #[test]
    fn sqlite_publication_after_durable_write_refreshes_sibling_fingerprints_monotonically() {
        let ctx = setup_test_context();
        let path = RelativeWorkspacePath::parse("2026_09_09.md").expect("valid path");

        let res_a = ctx
            .session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse("op-sib-a").expect("valid op"),
                relative_path: Some(path.clone()),
                time_token: Some("15:00:00".to_string()),
                content: "Memo A body".to_string(),
                expected_document_fingerprint: None,
                pinned: false,
                pending_promotes: Vec::new(),
                chronology_epoch_ms: None,
                date_format: None,
                timestamp_format: None,
            })
            .expect("create a");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");

        let res_b = ctx
            .session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse("op-sib-b").expect("valid op"),
                relative_path: Some(path.clone()),
                time_token: Some("15:01:00".to_string()),
                content: "Memo B body".to_string(),
                expected_document_fingerprint: Some(res_a.commit_result.file_fingerprint.clone()),
                pinned: false,
                pending_promotes: Vec::new(),
                chronology_epoch_ms: None,
                date_format: None,
                timestamp_format: None,
            })
            .expect("create b");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");

        // Initially, both memo A and memo B share the document's fingerprint after creating B
        let memo_a_before = ctx
            .session
            .get_memo(&res_a.memo_id)
            .expect("get a")
            .expect("found a");
        let memo_b_before = ctx
            .session
            .get_memo(&res_b.memo_id)
            .expect("get b")
            .expect("found b");
        assert_eq!(
            memo_a_before.summary.file_fingerprint,
            res_b.commit_result.file_fingerprint
        );
        assert_eq!(
            memo_b_before.summary.file_fingerprint,
            res_b.commit_result.file_fingerprint
        );

        let seq_before = res_b.commit_result.event_sequence;

        // Now update memo A
        let update_a = ctx
            .session
            .update_memo(UpdateMemoRequest {
                operation_id: OperationId::parse("op-sib-update-a").expect("valid op"),
                version: lomo_application::MemoVersion {
                    id: res_a.memo_id.clone(),
                    revision: res_a.commit_result.content_revision,
                    fingerprint: res_b.commit_result.file_fingerprint.clone(),
                },
                content: "Memo A body updated".to_string(),
                pending_promotes: Vec::new(),
            })
            .expect("update a");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");

        assert!(
            update_a.event_sequence > seq_before,
            "event sequence must be monotonic!"
        );

        // Check sibling memo B in SQLite: its file_fingerprint must have been refreshed to the new document fingerprint!
        let memo_b_after = ctx
            .session
            .get_memo(&res_b.memo_id)
            .expect("get b")
            .expect("found b");
        assert_eq!(
            memo_b_after.summary.file_fingerprint, update_a.file_fingerprint,
            "Sibling memo B fingerprint must be incrementally refreshed in SQLite!"
        );
    }

    struct MarkdownReadCounter {
        inner: Arc<FsPlatformActionExecutor>,
        markdown_reads: Mutex<Vec<String>>,
    }

    #[test]
    fn sync_snapshot_returns_one_verified_fact_per_document_and_rejects_external_edits() {
        let context = setup_test_context();
        let path = "2026_11_26.md";
        let file = context.workspace_path.join(path);
        let body = "- 09:00:00\nfirst #shared\n\n- 10:00:00\nsecond #shared\n";
        fs::write(&file, body).expect("workspace document");
        context.session.rebuild_projection().expect("admit source");

        let snapshot = context
            .session
            .snapshot_sync_documents()
            .expect("sync facts");
        assert_eq!(snapshot.documents.len(), 1);
        let fact = snapshot.documents.first().expect("source fact");
        assert_eq!(fact.path.as_str(), path);
        assert_eq!(
            fact.fingerprint,
            lomo_workspace::SourceFingerprint::of_bytes(body.as_bytes())
        );

        fs::write(&file, body.replace("first", "other")).expect("external same-length edit");
        let error = context
            .session
            .snapshot_sync_documents()
            .expect_err("reject stale source");
        assert_eq!(error.code(), "sync_snapshot_fingerprint_mismatch");
    }

    impl PlatformActionExecutor for MarkdownReadCounter {
        fn execute(&self, batch: &PlatformActionBatch) -> Result<PlatformBatchResult, LomoError> {
            for action in batch.actions() {
                let read_path = match action {
                    PlatformAction::ReadToExchange { path, .. }
                    | PlatformAction::Read { path, .. } => Some(path),
                    PlatformAction::Stat { .. }
                    | PlatformAction::Inspect { .. }
                    | PlatformAction::ListChildren { .. }
                    | PlatformAction::EnsureDirectory { .. }
                    | PlatformAction::WriteFromExchange { .. }
                    | PlatformAction::ArtifactWrite { .. }
                    | PlatformAction::Move { .. }
                    | PlatformAction::Delete { .. } => None,
                };
                if let Some(path) = read_path
                    && Path::new(path.as_str())
                        .extension()
                        .is_some_and(|ext| ext.eq_ignore_ascii_case("md"))
                {
                    self.markdown_reads
                        .lock()
                        .expect("markdown read counter")
                        .push(path.as_str().to_owned());
                }
            }
            self.inner.execute(batch)
        }
    }

    #[test]
    fn remounting_an_unchanged_workspace_skips_markdown_body_reads() {
        let workspace_dir = tempdir().expect("workspace dir");
        let state_dir = tempdir().expect("state dir");
        let cache_dir = tempdir().expect("cache dir");
        let runtime_dir = tempdir().expect("runtime dir");
        let exchange_dir = tempdir().expect("exchange dir");
        let capability = CapabilityToken::parse("test-notes-root").expect("capability token");
        let first_executor =
            Arc::new(FsPlatformActionExecutor::new(exchange_dir.path()).expect("first executor"));
        first_executor
            .bind_root(capability.clone(), workspace_dir.path())
            .expect("bind first root");
        let config = WorkspaceSessionConfig {
            capability: capability.clone(),
            root_id: WorkspaceRootId::Notes,
            workspace_generation: lomo_workspace::WorkspaceGenerationId::mint()
                .expect("workspace generation"),
            time_zone: "UTC".to_owned(),
            date_format: lomo_application::calendar::DateFormat::default(),
            state_dir: state_dir.path().to_path_buf(),
            cache_dir: cache_dir.path().to_path_buf(),
            runtime_dir: runtime_dir.path().to_path_buf(),
            exchange_dir: exchange_dir.path().to_path_buf(),
            media_stage_root: exchange_dir.path().join("media-stage"),
        };
        let session = WorkspaceSession::open(config.clone(), first_executor).expect("open first");
        session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse("op-remount-create").expect("valid op"),
                relative_path: Some(RelativeWorkspacePath::parse("2026_09_12.md").expect("path")),
                time_token: Some("12:00:00".to_string()),
                content: "durable memo".to_string(),
                expected_document_fingerprint: None,
                pinned: false,
                pending_promotes: Vec::new(),
                chronology_epoch_ms: None,
                date_format: None,
                timestamp_format: None,
            })
            .expect("create");
        session
            .settle_workspace()
            .expect("committed writes converge");
        let seeded = session.rebuild_projection().expect("seed listing digest");
        session
            .settle_workspace()
            .expect("committed writes converge");
        assert!(!seeded.rewritten);
        drop(session);

        let remount_executor =
            Arc::new(FsPlatformActionExecutor::new(exchange_dir.path()).expect("remount executor"));
        remount_executor
            .bind_root(capability, workspace_dir.path())
            .expect("bind remount root");
        let counter = Arc::new(MarkdownReadCounter {
            inner: remount_executor,
            markdown_reads: Mutex::new(Vec::new()),
        });
        let remounted = WorkspaceSession::open(config, counter.clone()).expect("remount");
        let mount = remounted.last_mount_result().expect("mount result");
        assert!(!mount.rewritten);
        assert_eq!(mount.memos_indexed, 1);
        let markdown_reads = counter
            .markdown_reads
            .lock()
            .expect("markdown read counter")
            .clone();
        assert!(
            markdown_reads.is_empty(),
            "unchanged remount must not reread markdown: {markdown_reads:?}"
        );
    }

    #[test]
    fn remounting_with_a_hashed_empty_file_skips_markdown_body_reads() {
        let workspace_dir = tempdir().expect("workspace dir");
        let state_dir = tempdir().expect("state dir");
        let cache_dir = tempdir().expect("cache dir");
        let runtime_dir = tempdir().expect("runtime dir");
        let exchange_dir = tempdir().expect("exchange dir");
        let capability = CapabilityToken::parse("test-notes-root").expect("capability token");
        let first_executor =
            Arc::new(FsPlatformActionExecutor::new(exchange_dir.path()).expect("first executor"));
        first_executor
            .bind_root(capability.clone(), workspace_dir.path())
            .expect("bind first root");
        let config = WorkspaceSessionConfig {
            capability: capability.clone(),
            root_id: WorkspaceRootId::Notes,
            workspace_generation: lomo_workspace::WorkspaceGenerationId::mint()
                .expect("workspace generation"),
            time_zone: "UTC".to_owned(),
            date_format: lomo_application::calendar::DateFormat::default(),
            state_dir: state_dir.path().to_path_buf(),
            cache_dir: cache_dir.path().to_path_buf(),
            runtime_dir: runtime_dir.path().to_path_buf(),
            exchange_dir: exchange_dir.path().to_path_buf(),
            media_stage_root: exchange_dir.path().join("media-stage"),
        };
        fs::write(workspace_dir.path().join("empty.dat"), []).expect("write empty file");
        let session = WorkspaceSession::open(config.clone(), first_executor).expect("open first");
        session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse("op-empty-file-create").expect("valid op"),
                relative_path: Some(RelativeWorkspacePath::parse("2026_09_12.md").expect("path")),
                time_token: Some("12:00:00".to_string()),
                content: "durable memo".to_string(),
                expected_document_fingerprint: None,
                pinned: false,
                pending_promotes: Vec::new(),
                chronology_epoch_ms: None,
                date_format: None,
                timestamp_format: None,
            })
            .expect("create");
        session
            .settle_workspace()
            .expect("committed writes converge");
        let seeded = session.rebuild_projection().expect("seed listing digest");
        session
            .settle_workspace()
            .expect("committed writes converge");
        assert!(!seeded.rewritten);
        drop(session);

        let remount_executor =
            Arc::new(FsPlatformActionExecutor::new(exchange_dir.path()).expect("remount executor"));
        remount_executor
            .bind_root(capability, workspace_dir.path())
            .expect("bind remount root");
        let counter = Arc::new(MarkdownReadCounter {
            inner: remount_executor,
            markdown_reads: Mutex::new(Vec::new()),
        });
        let remounted = WorkspaceSession::open(config, counter.clone()).expect("remount");
        let mount = remounted.last_mount_result().expect("mount result");
        assert!(!mount.rewritten);
        assert_eq!(mount.memos_indexed, 1);
        let markdown_reads = counter
            .markdown_reads
            .lock()
            .expect("markdown read counter")
            .clone();
        assert!(
            markdown_reads.is_empty(),
            "verified empty file must not make remount reread markdown: {markdown_reads:?}"
        );
    }

    /// Records every byte-level observation the executor receives, so the contract can pin
    /// that a planned create target is observed exactly once — at plan time — and the apply
    /// phase delegates its conflict/replay check to the write's own platform arbitration.
    struct PathObservationCounter {
        inner: Arc<FsPlatformActionExecutor>,
        byte_reads: Mutex<Vec<String>>,
        writes: Mutex<Vec<String>>,
    }

    impl PlatformActionExecutor for PathObservationCounter {
        fn execute(&self, batch: &PlatformActionBatch) -> Result<PlatformBatchResult, LomoError> {
            for action in batch.actions() {
                match action {
                    PlatformAction::ReadToExchange { path, .. }
                    | PlatformAction::Read { path, .. } => {
                        self.byte_reads
                            .lock()
                            .expect("byte read counter")
                            .push(path.as_str().to_owned());
                    }
                    PlatformAction::WriteFromExchange { path, .. }
                    | PlatformAction::ArtifactWrite { path, .. } => {
                        self.writes
                            .lock()
                            .expect("write counter")
                            .push(path.as_str().to_owned());
                    }
                    PlatformAction::Stat { .. }
                    | PlatformAction::Inspect { .. }
                    | PlatformAction::ListChildren { .. }
                    | PlatformAction::EnsureDirectory { .. }
                    | PlatformAction::Move { .. }
                    | PlatformAction::Delete { .. } => {}
                }
            }
            self.inner.execute(batch)
        }
    }

    #[test]
    fn create_memo_apply_never_re_reads_create_targets() {
        let workspace_dir = tempdir().expect("workspace dir");
        let state_dir = tempdir().expect("state dir");
        let cache_dir = tempdir().expect("cache dir");
        let runtime_dir = tempdir().expect("runtime dir");
        let exchange_dir = tempdir().expect("exchange dir");
        let capability = CapabilityToken::parse("test-notes-root").expect("capability token");
        let executor =
            Arc::new(FsPlatformActionExecutor::new(exchange_dir.path()).expect("executor"));
        executor
            .bind_root(capability.clone(), workspace_dir.path())
            .expect("bind root");
        let counter = Arc::new(PathObservationCounter {
            inner: executor,
            byte_reads: Mutex::new(Vec::new()),
            writes: Mutex::new(Vec::new()),
        });
        let config = WorkspaceSessionConfig {
            capability,
            root_id: WorkspaceRootId::Notes,
            workspace_generation: lomo_workspace::WorkspaceGenerationId::mint()
                .expect("workspace generation"),
            time_zone: "UTC".to_owned(),
            date_format: lomo_application::calendar::DateFormat::default(),
            state_dir: state_dir.path().to_path_buf(),
            cache_dir: cache_dir.path().to_path_buf(),
            runtime_dir: runtime_dir.path().to_path_buf(),
            exchange_dir: exchange_dir.path().to_path_buf(),
            media_stage_root: exchange_dir.path().join("media-stage"),
        };
        let session = WorkspaceSession::open(config, counter.clone()).expect("open session");

        session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse("op-observe-once").expect("valid op"),
                relative_path: Some(RelativeWorkspacePath::parse("2026_10_20.md").expect("path")),
                time_token: Some("12:00:00".to_string()),
                content: "delegated arbitration memo".to_string(),
                expected_document_fingerprint: None,
                pinned: false,
                pending_promotes: Vec::new(),
                chronology_epoch_ms: None,
                date_format: None,
                timestamp_format: None,
            })
            .expect("create");
        session
            .settle_workspace()
            .expect("committed writes converge");

        let byte_reads = counter
            .byte_reads
            .lock()
            .expect("byte read counter")
            .clone();
        let writes = counter.writes.lock().expect("write counter").clone();
        assert!(!writes.is_empty(), "create must plan durable writes");
        assert!(
            byte_reads
                .iter()
                .all(|path| !path.starts_with(".lomo/history/v2/heads/")),
            "fresh identities have no history baseline: {byte_reads:?}"
        );
        for path in &writes {
            let count = byte_reads
                .iter()
                .filter(|read| read.as_str() == path)
                .count();
            let expected_reads = usize::from(!path.starts_with(".lomo/history/v2/"));
            assert_eq!(
                count, expected_reads,
                "mutable baselines need one plan read; immutable creates arbitrate at the \
                 platform write boundary; target {path}, reads {byte_reads:?}"
            );
        }
    }

    struct MetadataOnlyListing {
        inner: Arc<FsPlatformActionExecutor>,
        markdown_reads: Mutex<Vec<String>>,
    }

    impl PlatformActionExecutor for MetadataOnlyListing {
        fn execute(&self, batch: &PlatformActionBatch) -> Result<PlatformBatchResult, LomoError> {
            for action in batch.actions() {
                let read_path = match action {
                    PlatformAction::ReadToExchange { path, .. }
                    | PlatformAction::Read { path, .. } => Some(path),
                    PlatformAction::Stat { .. }
                    | PlatformAction::Inspect { .. }
                    | PlatformAction::ListChildren { .. }
                    | PlatformAction::EnsureDirectory { .. }
                    | PlatformAction::WriteFromExchange { .. }
                    | PlatformAction::ArtifactWrite { .. }
                    | PlatformAction::Move { .. }
                    | PlatformAction::Delete { .. } => None,
                };
                if let Some(path) = read_path
                    && Path::new(path.as_str())
                        .extension()
                        .is_some_and(|ext| ext.eq_ignore_ascii_case("md"))
                {
                    self.markdown_reads
                        .lock()
                        .expect("markdown read counter")
                        .push(path.as_str().to_owned());
                }
            }
            let result = self.inner.execute(batch)?;
            let action_results = result
                .action_results()
                .iter()
                .map(|action_result| {
                    let outcome = match action_result.outcome() {
                        ActionOutcome::Applied(output) => {
                            ActionOutcome::Applied(redact_listed_content_digests(output)?)
                        }
                        ActionOutcome::AlreadySatisfied(output) => {
                            ActionOutcome::AlreadySatisfied(redact_listed_content_digests(output)?)
                        }
                        ActionOutcome::Failed(error) => ActionOutcome::Failed(error.clone()),
                    };
                    Ok(ActionResult::new(
                        action_result.action_id().clone(),
                        outcome,
                    ))
                })
                .collect::<Result<Vec<_>, LomoError>>()?;
            Ok(PlatformBatchResult::new(
                result.schema_version(),
                result.job_id().clone(),
                result.batch_id().clone(),
                result.attempt(),
                action_results,
            ))
        }
    }

    fn redact_listed_content_digests(
        output: &PlatformActionOutput,
    ) -> Result<PlatformActionOutput, LomoError> {
        let PlatformActionOutput::Listed { page } = output else {
            return Ok(output.clone());
        };
        let items = page
            .items()
            .iter()
            .map(|item| {
                if item.kind() != DocumentKind::File {
                    return Ok(item.clone());
                }
                DocumentMetadata::new_with_handle(
                    item.target().clone(),
                    item.document_handle().clone(),
                    item.kind(),
                    item.mime_type(),
                    ActionEvidence::unknown(
                        item.evidence().length(),
                        item.evidence().fingerprint(),
                    )?,
                )
            })
            .collect::<Result<Vec<_>, LomoError>>()?;
        Ok(PlatformActionOutput::Listed {
            page: MetadataPage::new(items, page.next_cursor().map(CapabilityToken::as_str))?,
        })
    }

    struct IncompleteListing {
        inner: Arc<FsPlatformActionExecutor>,
        rejected_target: Mutex<Option<WorkspaceTarget>>,
    }

    impl PlatformActionExecutor for IncompleteListing {
        fn execute(&self, batch: &PlatformActionBatch) -> Result<PlatformBatchResult, LomoError> {
            let rejected = self
                .rejected_target
                .lock()
                .expect("rejected listing target");
            if let Some(action) = batch.actions().iter().find(|action| {
                matches!(action, PlatformAction::ListChildren { target, .. } if Some(target) == rejected.as_ref())
            }) {
                let observed = self.inner.execute(batch)?;
                let failure = LomoError::from_platform_boundary(
                    ErrorCategory::Storage,
                    "metadata_enumeration_incomplete",
                    RetryDisposition::AfterUserAction,
                    None,
                    None,
                    "the platform document provider could not enumerate the target",
                )?;
                return Ok(PlatformBatchResult::new(
                    batch.schema_version(),
                    batch.job_id().clone(),
                    batch.batch_id().clone(),
                    batch.attempt(),
                    observed.action_results().iter().map(|result| {
                        if result.action_id() == action.id() {
                            ActionResult::new(action.id().clone(), ActionOutcome::Failed(failure.clone()))
                        } else {
                            result.clone()
                        }
                    }).collect(),
                ));
            }
            self.inner.execute(batch)
        }
    }

    #[test]
    fn note_projection_opens_without_enumerating_the_attachment_namespaces() {
        let ctx = setup_test_context();
        drop(ctx.session);
        fs::create_dir(ctx.workspace_path.join("images")).expect("image directory");
        fs::write(
            ctx.workspace_path.join("images/2026_09_12.md"),
            "## 12:00:00\n\nattachment text\n",
        )
        .expect("attachment fixture");
        fs::write(
            ctx.workspace_path.join("2026_09_12.md"),
            "## 12:00:00\n\nnote text\n",
        )
        .expect("note fixture");
        fs::write(
            ctx.workspace_path.join("README.md"),
            "Workspace documentation",
        )
        .expect("unrelated Markdown fixture");
        let executor = Arc::new(IncompleteListing {
            inner: ctx.executor.clone(),
            rejected_target: Mutex::new(Some(WorkspaceTarget::Relative(
                RelativeWorkspacePath::parse("images").expect("image path"),
            ))),
        });
        let session = WorkspaceSession::open(ctx.config.clone(), executor)
            .expect("open despite an unavailable attachment listing");
        let result = session.rebuild_projection().expect("refresh notes");
        assert_eq!(result.memos_indexed, 1);
    }

    #[test]
    fn workspace_open_ignores_non_daily_and_invalid_date_markdown_including_in_trash() {
        let ctx = setup_test_context();
        drop(ctx.session);
        fs::write(
            ctx.workspace_path.join("2026_09_12.md"),
            "## 12:00:00\n\nnote text\n",
        )
        .expect("note fixture");
        fs::write(
            ctx.workspace_path.join("12345678.md"),
            "8-digit non-date Markdown fixture",
        )
        .expect("8-digit non-date fixture");
        fs::write(
            ctx.workspace_path.join("2024-02-30.md"),
            "Invalid calendar date Markdown fixture",
        )
        .expect("invalid calendar date fixture");
        fs::create_dir(ctx.workspace_path.join(".trash")).expect("trash directory");
        fs::write(
            ctx.workspace_path.join(".trash/README.md"),
            "Foreign Markdown inside trash",
        )
        .expect("foreign trash fixture");
        fs::write(
            ctx.workspace_path.join(".trash/2026_09_13.md"),
            "- 11:00:00 trashed daily note\n",
        )
        .expect("valid plain trash fixture");

        let session = WorkspaceSession::open(ctx.config.clone(), ctx.executor.clone())
            .expect("open workspace with non-daily markdown and foreign trash file");
        let page = session
            .query_memos_page(
                &MemoQuery {
                    search_text: None,
                    filters: lomo_store::MemoFilters::default(),
                    sort: lomo_store::MemoSort::default(),
                },
                None,
                None,
                lomo_core::PageSize::new(10).expect("page"),
            )
            .expect("query active memos");
        assert_eq!(page.items.len(), 1);
        assert!(
            ctx.workspace_path.join(".trash/README.md").exists(),
            "foreign trash markdown must stay untouched"
        );
    }

    #[test]
    fn metadata_only_listing_cannot_skip_rebuild_after_content_changes() {
        let workspace_dir = tempdir().expect("workspace dir");
        let state_dir = tempdir().expect("state dir");
        let cache_dir = tempdir().expect("cache dir");
        let runtime_dir = tempdir().expect("runtime dir");
        let exchange_dir = tempdir().expect("exchange dir");
        let capability = CapabilityToken::parse("test-notes-root").expect("capability token");
        let posix =
            Arc::new(FsPlatformActionExecutor::new(exchange_dir.path()).expect("posix executor"));
        posix
            .bind_root(capability.clone(), workspace_dir.path())
            .expect("bind root");
        let executor = Arc::new(MetadataOnlyListing {
            inner: posix,
            markdown_reads: Mutex::new(Vec::new()),
        });
        let config = WorkspaceSessionConfig {
            capability,
            root_id: WorkspaceRootId::Notes,
            workspace_generation: lomo_workspace::WorkspaceGenerationId::mint()
                .expect("workspace generation"),
            time_zone: "UTC".to_owned(),
            date_format: lomo_application::calendar::DateFormat::default(),
            state_dir: state_dir.path().to_path_buf(),
            cache_dir: cache_dir.path().to_path_buf(),
            runtime_dir: runtime_dir.path().to_path_buf(),
            exchange_dir: exchange_dir.path().to_path_buf(),
            media_stage_root: exchange_dir.path().join("media-stage"),
        };
        let session = WorkspaceSession::open(config.clone(), executor.clone()).expect("open");
        session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse("op-weak-listing-create").expect("valid op"),
                relative_path: Some(RelativeWorkspacePath::parse("2026_09_12.md").expect("path")),
                time_token: Some("12:00:00".to_string()),
                content: "durable memo".to_string(),
                expected_document_fingerprint: None,
                pinned: false,
                pending_promotes: Vec::new(),
                chronology_epoch_ms: None,
                date_format: None,
                timestamp_format: None,
            })
            .expect("create");
        session
            .settle_workspace()
            .expect("committed writes converge");
        session
            .rebuild_projection()
            .expect("seed weak listing digest");
        let markdown_path = workspace_dir.path().join("2026_09_12.md");
        let original = fs::read_to_string(&markdown_path).expect("read markdown");
        session
            .settle_workspace()
            .expect("committed writes converge");
        assert!(
            original.contains("durable memo"),
            "created memo must be present before the content swap: {original:?}"
        );
        fs::write(
            &markdown_path,
            original.replace("durable memo", "changed body"),
        )
        .expect("replace markdown body");
        executor
            .markdown_reads
            .lock()
            .expect("markdown read counter")
            .clear();
        let rebuilt = session.rebuild_projection();
        assert!(
            rebuilt
                .as_ref()
                .is_err_and(|error| error.code() != "metadata_enumeration_incomplete")
                || rebuilt.as_ref().is_ok_and(|result| result.rewritten),
            "weak metadata-only listing must not certify an unchanged projection: {rebuilt:?}"
        );
        let markdown_reads = executor
            .markdown_reads
            .lock()
            .expect("markdown read counter")
            .clone();
        assert!(
            markdown_reads
                .iter()
                .any(|path| path.ends_with("2026_09_12.md")),
            "content change under a weak listing must reread markdown: {markdown_reads:?}"
        );
    }

    #[test]
    fn incomplete_listing_does_not_empty_the_live_projection() {
        let workspace_dir = tempdir().expect("workspace dir");
        let state_dir = tempdir().expect("state dir");
        let cache_dir = tempdir().expect("cache dir");
        let runtime_dir = tempdir().expect("runtime dir");
        let exchange_dir = tempdir().expect("exchange dir");
        let capability = CapabilityToken::parse("test-notes-root").expect("capability token");
        let posix =
            Arc::new(FsPlatformActionExecutor::new(exchange_dir.path()).expect("posix executor"));
        posix
            .bind_root(capability.clone(), workspace_dir.path())
            .expect("bind root");
        let executor = Arc::new(IncompleteListing {
            inner: posix,
            rejected_target: Mutex::new(None),
        });
        let config = WorkspaceSessionConfig {
            capability,
            root_id: WorkspaceRootId::Notes,
            workspace_generation: lomo_workspace::WorkspaceGenerationId::mint()
                .expect("workspace generation"),
            time_zone: "UTC".to_owned(),
            date_format: lomo_application::calendar::DateFormat::default(),
            state_dir: state_dir.path().to_path_buf(),
            cache_dir: cache_dir.path().to_path_buf(),
            runtime_dir: runtime_dir.path().to_path_buf(),
            exchange_dir: exchange_dir.path().to_path_buf(),
            media_stage_root: exchange_dir.path().join("media-stage"),
        };
        let session = WorkspaceSession::open(config, executor.clone()).expect("open");
        let created = session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse("op-incomplete-listing-create").expect("valid op"),
                relative_path: Some(RelativeWorkspacePath::parse("2026_09_12.md").expect("path")),
                time_token: Some("12:00:00".to_string()),
                content: "keep this memo".to_string(),
                expected_document_fingerprint: None,
                pinned: false,
                pending_promotes: Vec::new(),
                chronology_epoch_ms: None,
                date_format: None,
                timestamp_format: None,
            })
            .expect("create");
        session
            .settle_workspace()
            .expect("committed writes converge");
        *executor
            .rejected_target
            .lock()
            .expect("rejected listing target") = Some(WorkspaceTarget::Root);
        let error = session
            .rebuild_projection()
            .expect_err("incomplete enumeration cannot rebuild");
        assert_eq!(error.code(), "metadata_enumeration_incomplete");
        let viewed = session
            .get_memo(&created.memo_id)
            .expect("query after incomplete listing")
            .expect("prior memo remains");
        assert_eq!(viewed.body, "keep this memo");
    }

    /// CAS baselines exist only so a future conflict can cite committed bytes. A read
    /// must never materialize one; a write retains exactly the committed bytes; a blob
    /// no live document fingerprint and no retained draft evidence cites is stale and
    /// is evicted at the next session open. Foreign filenames are never eviction's
    /// business.
    #[test]
    fn reads_never_materialize_baselines_and_stale_baselines_evict_on_open() {
        let ctx = setup_test_context();
        let baselines_dir = ctx.config.state_dir.join("baselines");
        let baseline_names = |dir: &Path| -> BTreeSet<String> {
            let Ok(entries) = fs::read_dir(dir) else {
                return BTreeSet::new();
            };
            entries
                .filter_map(|entry| {
                    entry
                        .expect("baseline entry")
                        .file_name()
                        .to_str()
                        .map(str::to_owned)
                })
                .collect()
        };

        // A committed write retains its committed bytes as a CAS baseline.
        let created = ctx
            .session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse("op-baseline-create").expect("valid op"),
                relative_path: Some(RelativeWorkspacePath::parse("2026_09_09.md").expect("path")),
                time_token: Some("12:00:00".to_string()),
                content: "baseline create body".to_string(),
                expected_document_fingerprint: None,
                pinned: false,
                pending_promotes: Vec::new(),
                chronology_epoch_ms: None,
                date_format: None,
                timestamp_format: None,
            })
            .expect("create");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");
        let v1_fingerprint = created.commit_result.file_fingerprint.clone();
        assert!(
            baseline_names(&baselines_dir).contains(&v1_fingerprint),
            "a committed write must baseline exactly the committed bytes"
        );

        // A file version the session only ever *reads* (an external edit re-scanned
        // through `io.read`) must never appear as a baseline. The edit appends a
        // block so the existing memo's identity binding stays resolvable.
        let doc_path = ctx.workspace_path.join("2026_09_09.md");
        let mut external = fs::read_to_string(&doc_path).expect("read committed doc");
        external.push_str("- 12:30:00\nexternal tail memo\n");
        fs::write(&doc_path, &external).expect("external write");
        let external_fingerprint = lomo_workspace::SourceFingerprint::of_bytes(external.as_bytes())
            .as_str()
            .to_owned();
        ctx.session
            .rebuild_projection()
            .expect("external edit reconciles");
        assert!(
            !baseline_names(&baselines_dir).contains(&external_fingerprint),
            "io.read must not materialize a baseline for bytes it only read"
        );

        // A committed update against the external bytes baselines the new committed
        // document; the superseded v1 baseline is stale evidence.
        let updated = ctx
            .session
            .update_memo(UpdateMemoRequest {
                operation_id: OperationId::parse("op-baseline-update").expect("valid op"),
                version: lomo_application::MemoVersion {
                    id: created.memo_id.clone(),
                    revision: created.commit_result.content_revision,
                    fingerprint: external_fingerprint.clone(),
                },
                content: "baseline update body".to_string(),
                pending_promotes: Vec::new(),
            })
            .expect("update against the observed baseline");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");
        let v3_fingerprint = updated.commit_result.file_fingerprint.clone();
        assert!(baseline_names(&baselines_dir).contains(&v3_fingerprint));

        // A fingerprint-shaped blob nothing cites is stale; a foreign filename is not
        // evidence the CAS wrote and must be left alone.
        let stale_bytes = b"bytes no committed document or retained draft still cites";
        let stale_name = lomo_workspace::SourceFingerprint::of_bytes(stale_bytes)
            .as_str()
            .to_owned();
        fs::write(baselines_dir.join(&stale_name), stale_bytes).expect("seed stale blob");
        fs::write(baselines_dir.join("not-a-fingerprint.bin"), b"foreign")
            .expect("seed foreign blob");

        drop(ctx.session);
        let reopened = WorkspaceSession::open(ctx.config.clone(), ctx.executor.clone())
            .expect("reopen runs baseline eviction");

        let kept = baseline_names(&baselines_dir);
        assert!(
            !kept.contains(&stale_name),
            "an unreferenced baseline must be evicted at open"
        );
        assert!(
            !kept.contains(&v1_fingerprint),
            "a superseded baseline must be evicted at open"
        );
        assert!(
            kept.contains(&v3_fingerprint),
            "the live committed baseline survives eviction"
        );
        assert!(
            kept.contains("not-a-fingerprint.bin"),
            "eviction never reaches for foreign files"
        );
        assert_eq!(
            reopened
                .get_memo(&created.memo_id)
                .expect("get")
                .map(|memo| memo.body),
            Some("baseline update body".to_string())
        );
    }

    /// CAS baselines exist only so a future conflict can cite committed *document*
    /// bytes. The same transaction also commits `.lomo` records (the memo-identity
    /// binding plus the history head/object) whose bytes no live `memo`
    /// fingerprint and no retained draft evidence can ever cite — retaining them
    /// is write-time garbage that open-time eviction must unlink+fsync one blob at
    /// a time. The commit boundary therefore baselines only the document write.
    #[test]
    fn internal_record_writes_never_materialize_baselines() {
        let ctx = setup_test_context();
        let baselines_dir = ctx.config.state_dir.join("baselines");
        let baseline_names = |dir: &Path| -> BTreeSet<String> {
            let Ok(entries) = fs::read_dir(dir) else {
                return BTreeSet::new();
            };
            entries
                .filter_map(|entry| {
                    entry
                        .expect("baseline entry")
                        .file_name()
                        .to_str()
                        .map(str::to_owned)
                })
                .collect()
        };

        // A create commits the document plus its `.lomo` cohort (identity record,
        // history object, history head). Exactly one baseline may exist: the
        // committed document bytes.
        let created = ctx
            .session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse("op-record-baseline-create").expect("valid op"),
                relative_path: Some(RelativeWorkspacePath::parse("2026_09_09.md").expect("path")),
                time_token: Some("12:00:00".to_string()),
                content: "baseline create body".to_string(),
                expected_document_fingerprint: None,
                pinned: false,
                pending_promotes: Vec::new(),
                chronology_epoch_ms: None,
                date_format: None,
                timestamp_format: None,
            })
            .expect("create");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");
        let v1_fingerprint = created.commit_result.file_fingerprint.clone();
        assert_eq!(
            baseline_names(&baselines_dir),
            BTreeSet::from([v1_fingerprint.clone()]),
            "only committed document bytes may occupy the baseline CAS; every \
             `.lomo` record write in the same transaction is unreferenceable \
             churn"
        );

        // An update repeats the cohort under a new revision — still exactly the
        // document baselines (the superseded one is retained until open-time
        // eviction, which is the previous test's concern).
        let updated = ctx
            .session
            .update_memo(UpdateMemoRequest {
                operation_id: OperationId::parse("op-record-baseline-update").expect("valid op"),
                version: lomo_application::MemoVersion {
                    id: created.memo_id.clone(),
                    revision: created.commit_result.content_revision,
                    fingerprint: v1_fingerprint.clone(),
                },
                content: "baseline update body".to_string(),
                pending_promotes: Vec::new(),
            })
            .expect("update");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");
        assert_eq!(
            baseline_names(&baselines_dir),
            BTreeSet::from([v1_fingerprint, updated.commit_result.file_fingerprint]),
            "the `.lomo` record cohort of an update is likewise never baselined"
        );
    }

    #[test]
    fn mixed_format_workspace_scans_file_native_timestamps_while_create_uses_requested_formats() {
        let dir = tempdir().expect("tempdir");
        let ws = dir.path().join("notes");
        fs::create_dir_all(&ws).expect("ws dir");
        fs::write(ws.join("2026_05_01.md"), "- 9:05\nunderscore short\n").expect("seed 1");
        fs::write(ws.join("2026-05-02.md"), "- 14:30:45\nhyphen full\n").expect("seed 2");
        fs::write(ws.join("05-03-2026.md"), "- 08:15\nus date\n").expect("seed 3");

        let state = dir.path().join("state");
        let cache = dir.path().join("cache");
        let runtime = dir.path().join("runtime");
        let exchange = dir.path().join("exchange");
        let stage = dir.path().join("stage");
        fs::create_dir_all(&state).expect("state");
        fs::create_dir_all(&cache).expect("cache");
        fs::create_dir_all(&runtime).expect("runtime");
        fs::create_dir_all(&exchange).expect("exchange");
        fs::create_dir_all(&stage).expect("stage");

        let cap = CapabilityToken::parse("notes").expect("cap");
        let exec_inner = Arc::new(FsPlatformActionExecutor::new(&exchange).expect("exec"));
        exec_inner.bind_root(cap.clone(), &ws).expect("bind");
        let session = WorkspaceSession::open(
            WorkspaceSessionConfig {
                capability: cap,
                root_id: WorkspaceRootId::Notes,
                workspace_generation: lomo_workspace::WorkspaceGenerationId::mint().expect("gen"),
                time_zone: "UTC".to_owned(),
                date_format: lomo_application::calendar::DateFormat::YyyyMmDdUnderscore,
                state_dir: state,
                cache_dir: cache,
                runtime_dir: runtime,
                exchange_dir: exchange,
                media_stage_root: stage,
            },
            exec_inner,
        )
        .expect("open session");

        let page = session
            .list_memos(&MemoQuery {
                search_text: None,
                filters: lomo_store::MemoFilters::default(),
                sort: lomo_store::MemoSort::default(),
            })
            .expect("list scanned memos");
        let by_path: std::collections::BTreeMap<String, String> = page
            .items
            .into_iter()
            .map(|item| (item.source_path, item.time_part))
            .collect();
        assert_eq!(
            by_path.get("2026_05_01.md").map(String::as_str),
            Some("9:05")
        );
        assert_eq!(
            by_path.get("2026-05-02.md").map(String::as_str),
            Some("14:30:45")
        );
        assert_eq!(
            by_path.get("05-03-2026.md").map(String::as_str),
            Some("08:15")
        );

        // Per-request format override applies immediately without reopening the session.
        let created = session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse("op-override-fmt").expect("op"),
                relative_path: None,
                time_token: None,
                content: "created with dot and short time".to_owned(),
                expected_document_fingerprint: None,
                pinned: false,
                pending_promotes: Vec::new(),
                // 2026-05-04T16:07:09Z
                chronology_epoch_ms: Some(1_777_910_829_000),
                date_format: Some(lomo_application::calendar::DateFormat::YyyyMmDdDot),
                timestamp_format: Some(lomo_application::calendar::TimestampFormat::HhMm),
            })
            .expect("create with format override");
        session.settle_workspace().expect("settle");

        let listed = session
            .list_memos(&MemoQuery {
                search_text: None,
                filters: lomo_store::MemoFilters::default(),
                sort: lomo_store::MemoSort::default(),
            })
            .expect("list after create");
        let summary = listed
            .items
            .into_iter()
            .find(|item| item.memo_id == created.memo_id.as_str())
            .expect("created summary");
        assert_eq!(summary.source_path, "2026.05.04.md");
        assert_eq!(summary.time_part, "16:07");
    }

    #[test]
    fn reopening_recovers_a_missing_private_content_database_from_workspace_bytes() {
        let context = setup_test_context();
        let source = context.workspace_path.join("2026_05_01.md");
        let document = "- 09:05:30\nprivate content recovery witness\n";
        fs::write(&source, document).expect("seed source");
        context
            .session
            .rebuild_projection()
            .expect("build projection");
        let ids = context
            .session
            .active_memo_ids_for_source_path("2026_05_01.md")
            .expect("memo IDs");
        let id = ids.first().expect("seeded memo");
        drop(context.session);
        let cold =
            lomo_store::database_path(&context.config.cache_dir).with_file_name("content.db");
        fs::remove_file(cold).expect("remove independently cleared cold cache");

        let session = WorkspaceSession::open_for_presentation(context.config, context.executor)
            .expect("rebuild incomplete projection");
        assert!(session.projection_is_verified());
        let memo = session
            .projected_memo(id)
            .expect("hydrate rebuilt body")
            .expect("memo");
        assert_eq!(memo.body, "private content recovery witness");
        assert_eq!(fs::read_to_string(source).expect("read source"), document);
    }

    #[test]
    fn v17_upgrade_with_intact_file_listing_rebuilds_file_native_time_parts() {
        let context = setup_test_context();
        let config = context.config.clone();
        let executor = context.executor.clone();
        fs::write(
            context.workspace_path.join("2026_05_01.md"),
            "- 09:05:30\nunderscore full\n",
        )
        .expect("seed underscore doc");
        fs::write(
            context.workspace_path.join("05-03-2026.md"),
            "- 08:15\nus date\n",
        )
        .expect("seed us date doc");
        context
            .session
            .rebuild_projection()
            .expect("initial verified index");
        drop(context.session);

        {
            let conn = lomo_store::open_store(&config.cache_dir)
                .expect("open store")
                .connection;
            conn.execute_batch(
                "UPDATE memo SET body = lomo_read_body(body);
                 UPDATE revision_index SET content = lomo_read_body(content);",
            )
            .expect("restore historical inline body columns");
            schema_support::use_external_content_fts(&conn).expect("legacy FTS shape");
            conn.execute_batch(
                "DROP INDEX IF EXISTS idx_memo_empty_time_part;\
                 DROP INDEX IF EXISTS idx_memo_gallery;\
                 ALTER TABLE memo DROP COLUMN image_urls_json;\
                 ALTER TABLE memo DROP COLUMN time_part;\
                 PRAGMA user_version = 17;",
            )
            .expect("simulate v17 projection with intact file_listing");
        }

        let reopened = WorkspaceSession::open_for_presentation(config, executor)
            .expect("reopen upgraded v17 projection");
        assert!(
            reopened.projection_is_verified(),
            "upgraded projection with empty time_part must force a full verify instead of staying retained",
        );
        let page = reopened
            .list_memos(&MemoQuery {
                search_text: None,
                filters: lomo_store::MemoFilters::default(),
                sort: lomo_store::MemoSort::default(),
            })
            .expect("list healed memos");
        let by_path: std::collections::BTreeMap<String, String> = page
            .items
            .into_iter()
            .map(|item| (item.source_path, item.time_part))
            .collect();
        assert_eq!(
            by_path.get("2026_05_01.md").map(String::as_str),
            Some("09:05:30")
        );
        assert_eq!(
            by_path.get("05-03-2026.md").map(String::as_str),
            Some("08:15")
        );
    }

    #[test]
    fn v19_projection_with_empty_time_part_self_heals_on_open_for_presentation() {
        let context = setup_test_context();
        let config = context.config.clone();
        let executor = context.executor.clone();
        fs::write(
            context.workspace_path.join("2026_05_01.md"),
            "- 09:05:30\nunderscore full\n",
        )
        .expect("seed underscore doc");
        fs::write(
            context.workspace_path.join("05-03-2026.md"),
            "- 08:15\nus date\n",
        )
        .expect("seed us date doc");
        context
            .session
            .rebuild_projection()
            .expect("initial verified index");
        drop(context.session);

        {
            let conn = lomo_store::open_store(&config.cache_dir)
                .expect("open store")
                .connection;
            conn.execute_batch(
                "UPDATE memo SET body = lomo_read_body(body);
                 UPDATE revision_index SET content = lomo_read_body(content);",
            )
            .expect("restore historical inline body columns");
            schema_support::use_external_content_fts(&conn).expect("legacy FTS shape");
            conn.execute_batch(
                "DROP INDEX IF EXISTS idx_memo_empty_time_part;\
                 UPDATE memo SET time_part = '';\
                 PRAGMA user_version = 19;",
            )
            .expect("simulate v2.0.3 v19 projection with empty time_part");
        }

        let healed = WorkspaceSession::open_for_presentation(config.clone(), executor.clone())
            .expect("self-heal v19 projection");
        assert!(
            healed.projection_is_verified(),
            "v19 projection with empty time_part must self-heal during open",
        );
        let page = healed
            .list_memos(&MemoQuery {
                search_text: None,
                filters: lomo_store::MemoFilters::default(),
                sort: lomo_store::MemoSort::default(),
            })
            .expect("list healed memos");
        let by_path: std::collections::BTreeMap<String, String> = page
            .items
            .into_iter()
            .map(|item| (item.source_path, item.time_part))
            .collect();
        assert_eq!(
            by_path.get("2026_05_01.md").map(String::as_str),
            Some("09:05:30")
        );
        assert_eq!(
            by_path.get("05-03-2026.md").map(String::as_str),
            Some("08:15")
        );
        drop(healed);

        let retained = WorkspaceSession::open_for_presentation(config, executor)
            .expect("retained open after self-heal");
        assert!(
            !retained.projection_is_verified(),
            "healthy projection after self-heal should use retained fast path",
        );
        let reconcile = retained.rebuild_projection().expect("reconcile after heal");
        assert!(
            !reconcile.rewritten,
            "healthy projection should converge without rewriting",
        );
    }
}
