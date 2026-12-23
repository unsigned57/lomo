// Independent media archive regression: RED omitted z.png from a separately granted root;
// GREEN history_trash_media_contract exports it and rejects different bytes at the same path.
// Excludes: remote HTTP downloads; archives preserve remote references as Markdown URLs.
// Capability export regression: Given a workspace accessible only by the bound executor,
// when exported, then its note appears in the archive without nominating a host root path.
// TDD proof: RED export_reads_bound returned archive_workspace_missing for a SAF URI;
// GREEN cargo test -p lomo-application --test history_trash_media_contract --locked.
//
//! Behavior Contract
//! Capability: history listing, trash restore, attachment protection, archive export/import,
//! and fail-closed soft delete when the activity Markdown source has been removed externally.
//! Scenarios: wikilink attachments survive soft delete via history/trash refs; restore rebinds
//! the original `MemoId` and returns a full store commit (`core_revision` + scopes); archive
//! volumes restore independent media roots and preserve sealed years; a corrupt legacy ZIP
//! fails closed; deleting a projected memo whose `.md`
//! was unlinked outside Lomo returns `memo_source_missing` and does not invent a trash record.
//! Observable outcomes: protected paths, restored bodies, restore commit clocks, volume contents,
//! unchanged live files, error code `memo_source_missing`, and no `.trash` record for the
//! rejected delete.
//! TDD proof: session lifecycle/media/archive APIs did not exist; missing-source delete used to
//! parse an empty document and fail later at identity resolution.
//! Excludes: Android SAF archive UI.

#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "contract tests fail closed on missing facts"
)]
mod tests {
    use std::{
        fs,
        sync::{
            Arc,
            atomic::{AtomicBool, Ordering},
        },
    };

    use lomo_application::{
        CreateMemoRequest, DeleteMemoRequest, PermanentDeleteManyRequest,
        PermanentDeleteManyTarget, TrashMemoRequest, UpdateMemoRequest, WorkspaceSession,
        WorkspaceSessionConfig, archive_cmd::ArchiveVolumeSource,
    };
    use lomo_core::{
        CapabilityToken, LomoError, OperationId, PlatformAction, PlatformActionBatch,
        PlatformActionExecutor, PlatformBatchResult, RelativeWorkspacePath,
    };
    use lomo_media::{MediaSource, PromotePlan, stage_media, suggest_human_relative_path};
    use lomo_platform_fs::FsPlatformActionExecutor;
    use lomo_workspace::{WorkspaceRootId, trash_record_relative_path};
    use tempfile::tempdir;

    const PNG: &[u8] = &[
        0x89, b'P', b'N', b'G', b'\r', b'\n', 0x1a, b'\n', 0x00, 0x00, 0x00, 0x0d, b'I', b'H',
        b'D', b'R', 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01, 0x08, 0x02, 0x00, 0x00, 0x00,
        0x90, 0x77, 0x53, 0xde, 0x00, 0x00, 0x00, 0x0c, b'I', b'D', b'A', b'T', 0x08, 0xd7, 0x63,
        0xf8, 0xcf, 0xc0, 0x00, 0x00, 0x03, 0x01, 0x01, 0x00, 0x18, 0xdd, 0x8d, 0xb4, 0x00, 0x00,
        0x00, 0x00, b'I', b'E', b'N', b'D', 0xae, 0x42, 0x60, 0x82,
    ];

    struct Ctx {
        session: WorkspaceSession,
        executor: Arc<FsPlatformActionExecutor>,
        workspace_path: std::path::PathBuf,
        _workspace: tempfile::TempDir,
        _state: tempfile::TempDir,
        _cache: tempfile::TempDir,
        _runtime: tempfile::TempDir,
        _exchange: tempfile::TempDir,
    }

    fn open_session() -> Ctx {
        open_session_with_executor(|executor, _exchange| executor)
    }

    fn open_session_with_executor(
        wrap: impl FnOnce(
            Arc<FsPlatformActionExecutor>,
            &std::path::Path,
        ) -> Arc<dyn PlatformActionExecutor>,
    ) -> Ctx {
        let workspace = tempdir().expect("ws");
        let state = tempdir().expect("st");
        let cache = tempdir().expect("ca");
        let runtime = tempdir().expect("rt");
        let exchange = tempdir().expect("ex");
        let executor = Arc::new(FsPlatformActionExecutor::new(exchange.path()).expect("exec"));
        let capability = CapabilityToken::parse("notes").expect("cap");
        executor
            .bind_root(capability.clone(), workspace.path())
            .expect("bind");
        let session_executor = wrap(Arc::clone(&executor), exchange.path());
        let session = WorkspaceSession::open(
            WorkspaceSessionConfig {
                capability,
                root_id: WorkspaceRootId::Notes,
                workspace_generation: lomo_workspace::WorkspaceGenerationId::mint()
                    .expect("workspace generation"),
                time_zone: "UTC".to_owned(),
                date_format: lomo_application::calendar::DateFormat::default(),
                state_dir: state.path().to_path_buf(),
                cache_dir: cache.path().to_path_buf(),
                runtime_dir: runtime.path().to_path_buf(),
                exchange_dir: exchange.path().to_path_buf(),
                media_stage_root: workspace.path().to_path_buf(),
            },
            session_executor,
        )
        .expect("open");
        Ctx {
            executor,
            workspace_path: workspace.path().to_path_buf(),
            session,
            _workspace: workspace,
            _state: state,
            _cache: cache,
            _runtime: runtime,
            _exchange: exchange,
        }
    }

    struct SealedListingProbe {
        inner: Arc<FsPlatformActionExecutor>,
        deny_sealed: Arc<AtomicBool>,
    }

    impl PlatformActionExecutor for SealedListingProbe {
        fn execute(&self, batch: &PlatformActionBatch) -> Result<PlatformBatchResult, LomoError> {
            if self.deny_sealed.load(Ordering::Relaxed) && batch.actions().iter().any(|action| {
                matches!(action, PlatformAction::ListChildren { target: lomo_core::WorkspaceTarget::Relative(path), .. }
                    if path.as_str() == "images/2025-01")
            }) {
                return Err(lomo_application::error::storage(
                    "sealed_directory_unavailable", "a sealed directory must not be listed",
                ));
            }
            self.inner.execute(batch)
        }
    }

    #[test]
    fn folder_backup_reuses_sealed_volumes_without_listing_their_original_directories() {
        let deny_sealed = Arc::new(AtomicBool::new(false));
        let ctx = open_session_with_executor(|inner, _| {
            Arc::new(SealedListingProbe {
                inner,
                deny_sealed: Arc::clone(&deny_sealed),
            })
        });
        let images = ctx.workspace_path.join("images/2025-01");
        fs::create_dir_all(&images).expect("sealed image folder");
        fs::write(images.join("old.png"), PNG).expect("original image");
        let roots = tempdir().expect("backups");
        let previous = roots.path().join("previous");
        ctx.session
            .export_archive_volumes(
                &previous,
                None,
                ArchiveVolumeSource::PlatformExchange,
                false,
            )
            .expect("initial backup");
        // Sealing explicitly selects the old bytes, even if a third party edits the original.
        fs::write(images.join("old.png"), b"external change").expect("edit sealed original");
        deny_sealed.store(true, Ordering::Relaxed);

        let current = roots.path().join("current");
        fs::create_dir(&current).expect("new backup folder");
        ctx.session
            .export_archive_to_folder(
                &[],
                &[2025],
                false,
                |name, target, _| copy_archive_file(&previous.join(name), target),
                |name, source| copy_archive_file(source, &current.join(name)),
            )
            .expect("incremental backup");
        let restored = roots.path().join("restored");
        lomo_application::restore_archive_volumes(&current, &restored).expect("restore");
        assert_eq!(
            fs::read(restored.join("images/2025-01/old.png")).expect("sealed image"),
            PNG
        );
        assert_eq!(
            fs::read(images.join("old.png")).expect("live original"),
            b"external change"
        );
    }

    #[test]
    fn folder_restore_rejects_divergent_control_before_publishing_any_files() {
        let source = open_session();
        let destination = open_session();
        for (ctx, body) in [(&source, "source entry"), (&destination, "local entry")] {
            ctx.session
                .create_memo(CreateMemoRequest {
                    operation_id: OperationId::parse("archive-divergence").expect("operation"),
                    relative_path: Some(
                        RelativeWorkspacePath::parse("2026_09_10.md").expect("path"),
                    ),
                    time_token: Some("12:00:00".to_owned()),
                    content: body.to_owned(),
                    expected_document_fingerprint: None,
                    pinned: false,
                    pending_promotes: Vec::new(),
                    chronology_epoch_ms: None,
                    date_format: None,
                    timestamp_format: None,
                })
                .expect("create");
            ctx.session.settle_workspace().expect("commit");
        }
        fs::write(
            source.workspace_path.join("2025_12_01.md"),
            "- 10:00:00\nNew to destination\n",
        )
        .expect("additional note");
        let backups = tempdir().expect("backup parent");
        let archive = backups.path().join("backup");
        source
            .session
            .export_archive_volumes(&archive, None, ArchiveVolumeSource::PlatformExchange, false)
            .expect("backup");

        let fetch = |name: &str, target: &std::path::Path, _| {
            copy_archive_file(&archive.join(name), target)
        };
        let open = |name: &str| {
            fs::File::open(archive.join(name)).map_err(|error| {
                lomo_application::error::storage("test_archive_io", error.to_string())
            })
        };
        let error = destination
            .session
            .restore_archive_through_capability(fetch, open)
            .expect_err("divergent control fails before publishing");
        assert_eq!(error.code(), "library_control_conflict");
        assert!(!destination.workspace_path.join("2025_12_01.md").exists());

        let clean_destination = open_session();
        clean_destination
            .session
            .restore_archive_through_capability(fetch, open)
            .expect("restore without divergent records");
        assert_eq!(
            fs::read(clean_destination.workspace_path.join("2026_09_10.md"))
                .expect("restored note"),
            fs::read(source.workspace_path.join("2026_09_10.md")).expect("source note"),
        );
    }

    fn copy_archive_file(
        source: &std::path::Path,
        target: &std::path::Path,
    ) -> Result<(), LomoError> {
        fs::copy(source, target)
            .map(|_| ())
            .map_err(|err| lomo_application::error::storage("test_archive_io", err.to_string()))
    }

    struct ExportReadProbe {
        inner: Arc<FsPlatformActionExecutor>,
        exchange: std::path::PathBuf,
    }

    impl PlatformActionExecutor for ExportReadProbe {
        fn execute(&self, batch: &PlatformActionBatch) -> Result<PlatformBatchResult, LomoError> {
            if batch
                .actions()
                .iter()
                .any(|action| matches!(action, PlatformAction::ReadToExchange { .. }))
            {
                let retained: Vec<_> = fs::read_dir(&self.exchange)
                    .expect("exchange listing")
                    .map(|entry| entry.expect("exchange entry").path())
                    .filter(|path| path != &self.exchange.join("exports"))
                    .filter(|path| {
                        path.is_file()
                            || fs::read_dir(path)
                                .expect("temporary listing")
                                .next()
                                .is_some()
                    })
                    .collect();
                if !retained.is_empty() {
                    return Err(lomo_application::error::storage(
                        "archive_probe_retained_sources",
                        format!("source payloads retained across archive reads: {retained:?}"),
                    ));
                }
            }
            self.inner.execute(batch)
        }
    }

    #[test]
    fn volume_backup_reads_the_bound_workspace_and_restores_portable_bytes() {
        let ctx = open_session_with_executor(|inner, exchange| {
            Arc::new(ExportReadProbe {
                inner,
                exchange: exchange.to_path_buf(),
            })
        });
        let note = "- 10:00:00\nPortfolio ![photo](images/2025-01/photo.png)\n";
        fs::write(ctx.workspace_path.join("2026_10_26.md"), note).expect("seed note");
        let images = ctx.workspace_path.join("images/2025-01");
        fs::create_dir_all(&images).expect("image folder");
        fs::write(images.join("photo.png"), PNG).expect("seed image");
        let operations = ctx.workspace_path.join(".lomo/operations/v1");
        fs::create_dir_all(&operations).expect("old operations directory");
        fs::write(operations.join("operation.json"), b"device-local").expect("local operation");
        fs::write(ctx.workspace_path.join("local.db"), b"cache bytes").expect("local cache");
        let output = tempdir().expect("output");
        let archive = output.path().join("backup");
        let restored = output.path().join("restored");
        assert_eq!(
            ctx.session
                .export_archive_volumes(&archive, None, ArchiveVolumeSource::PlatformExchange, true)
                .expect("backup"),
            2
        );
        assert_eq!(
            lomo_application::restore_archive_volumes(&archive, &restored).expect("restore"),
            2
        );
        assert_eq!(
            fs::read_to_string(restored.join("2026_10_26.md")).expect("note"),
            note
        );
        assert_eq!(
            fs::read(restored.join("images/2025-01/photo.png")).expect("image"),
            PNG
        );
        assert!(!restored.join(".lomo/operations").exists());
        assert!(!restored.join("local.db").exists());
        let newer_note = "- 10:00:00\nRevised portfolio\n";
        fs::write(ctx.workspace_path.join("2026_10_26.md"), newer_note).expect("edit active note");
        fs::remove_file(images.join("photo.png")).expect("remove original sealed image");
        let incremental = output.path().join("incremental");
        let incremental_restore = output.path().join("incremental-restored");
        assert_eq!(
            ctx.session
                .export_archive_volumes(
                    &incremental,
                    Some((&archive, &[2025])),
                    ArchiveVolumeSource::PlatformExchange,
                    false,
                )
                .expect("backup with sealed volume"),
            2
        );
        lomo_application::restore_archive_volumes(&incremental, &incremental_restore)
            .expect("restore incremental backup");
        assert_eq!(
            fs::read_to_string(incremental_restore.join("2026_10_26.md")).expect("active note"),
            newer_note
        );
        assert_eq!(
            fs::read(incremental_restore.join("images/2025-01/photo.png")).expect("sealed image"),
            PNG
        );
    }

    #[test]
    fn complete_volume_restore_preserves_memo_identity_pins_and_history() {
        let ctx = open_session();
        let created = ctx
            .session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse("archive-create-history").expect("operation"),
                relative_path: Some(RelativeWorkspacePath::parse("2026_09_10.md").expect("path")),
                time_token: Some("12:00:00".to_owned()),
                content: "original content before backup".to_owned(),
                expected_document_fingerprint: None,
                pinned: true,
                pending_promotes: Vec::new(),
                chronology_epoch_ms: None,
                date_format: None,
                timestamp_format: None,
            })
            .expect("create");
        ctx.session.settle_workspace().expect("commit");
        ctx.session
            .update_memo(UpdateMemoRequest {
                operation_id: OperationId::parse("archive-edit-history").expect("operation"),
                version: lomo_application::MemoVersion::try_from(&created.commit_result)
                    .expect("version"),
                content: "new content in the backup".to_owned(),
                pending_promotes: Vec::new(),
            })
            .expect("edit");
        ctx.session.settle_workspace().expect("commit update");
        let before = ctx
            .session
            .list_history(&created.memo_id, None, 10)
            .expect("history");
        assert_eq!(before.items.len(), 2);
        let output = tempdir().expect("backup parent");
        let archive = output.path().join("backup");
        ctx.session
            .export_archive_volumes(
                &archive,
                None,
                ArchiveVolumeSource::BoundFile(&|path| {
                    ctx.executor
                        .open_document(&CapabilityToken::parse("notes")?, path)
                }),
                true,
            )
            .expect("backup");
        let restored = output.path().join("complete");
        lomo_application::restore_archive_volumes_with_control(&archive, &restored)
            .expect("restore");
        let workspace = restored.join("workspace");
        let exchange = tempdir().expect("exchange");
        let cache = tempdir().expect("cache");
        let runtime = tempdir().expect("runtime");
        let executor = Arc::new(FsPlatformActionExecutor::new(exchange.path()).expect("executor"));
        let capability = CapabilityToken::parse("restored-notes").expect("capability");
        executor
            .bind_root(capability.clone(), &workspace)
            .expect("bind");
        let session = WorkspaceSession::open(
            WorkspaceSessionConfig {
                capability,
                root_id: WorkspaceRootId::Notes,
                workspace_generation: lomo_workspace::WorkspaceGenerationId::mint()
                    .expect("generation"),
                time_zone: "UTC".to_owned(),
                date_format: lomo_application::calendar::DateFormat::default(),
                state_dir: restored.join("private"),
                cache_dir: cache.path().to_owned(),
                runtime_dir: runtime.path().to_owned(),
                exchange_dir: exchange.path().to_owned(),
                media_stage_root: workspace,
            },
            executor,
        )
        .expect("open restored session");
        let memo = session
            .get_memo(&created.memo_id)
            .expect("lookup")
            .expect("same ID");
        assert!(memo.summary.is_pinned);
        assert_eq!(memo.body, "new content in the backup");
        assert_eq!(
            session
                .list_history(&created.memo_id, None, 10)
                .expect("history")
                .items,
            before.items
        );
        let corrupt = output.path().join("corrupt-control");
        lomo_archive::VolumeWriter::begin(&corrupt)
            .expect("begin archive")
            .append_control(8, b"not a db".as_slice())
            .expect("append invalid database")
            .finish()
            .expect("publish archive");
        let rejected = output.path().join("rejected");
        let error = lomo_application::restore_archive_volumes_with_control(&corrupt, &rejected)
            .expect_err("reject invalid SQLite snapshot");
        assert_eq!(error.code(), "sqlite_error");
        assert!(!rejected.exists());
    }

    // Given independent notes/media grants, when exported, then the portable archive retains
    // media at its original relative name and refuses differing bytes with the same name.
    #[test]
    fn archive_retains_independent_media_roots_without_overwriting_collisions() {
        let ctx = open_session();
        let media = tempdir().expect("media");
        let capability = CapabilityToken::parse("independent-images").expect("media cap");
        ctx.executor
            .bind_root(capability.clone(), media.path())
            .expect("media bind");
        fs::write(media.path().join("z.png"), PNG).expect("image");
        fs::write(media.path().join("voice.m4a"), b"voice bytes").expect("voice");
        fs::write(media.path().join("secret.md"), b"not media").expect("unrelated note");
        fs::write(
            ctx.workspace_path.join("2026_10_26.md"),
            "- 10:00:00\n![z](z.png)\n",
        )
        .expect("note");
        ctx.session.settle_workspace().expect("project workspace");
        let staging = tempdir().expect("backup folder");
        let publish = |folder: &std::path::Path| {
            fs::create_dir_all(folder).expect("create backup folder");
            let folder = folder.to_path_buf();
            move |name: &str, source: &std::path::Path| {
                fs::copy(source, folder.join(name)).map_err(|error| {
                    lomo_application::error::storage("test_archive_io", error.to_string())
                })?;
                Ok(())
            }
        };
        let backup = staging.path().join("backup");
        ctx.session
            .export_archive_to_folder(
                std::slice::from_ref(&capability),
                &[],
                false,
                |_, _, _| panic!("no sealed volumes"),
                publish(&backup),
            )
            .expect("backup independent media roots");
        let restored = staging.path().join("restored");
        lomo_application::restore_archive_volumes(&backup, &restored).expect("restore");
        assert_eq!(fs::read(restored.join("z.png")).expect("image"), PNG);
        assert_eq!(
            fs::read(restored.join("voice.m4a")).expect("voice"),
            b"voice bytes"
        );
        assert!(!restored.join("secret.md").exists());

        fs::write(ctx.workspace_path.join("z.png"), PNG).expect("identical copy");
        let duplicate = staging.path().join("identical");
        ctx.session
            .export_archive_to_folder(
                std::slice::from_ref(&capability),
                &[],
                false,
                |_, _, _| panic!("no sealed volumes"),
                publish(&duplicate),
            )
            .expect("identical media coalesce");

        fs::write(ctx.workspace_path.join("z.png"), b"different image").expect("collision");
        let conflicting = staging.path().join("conflicting");
        let error = ctx
            .session
            .export_archive_to_folder(
                &[capability],
                &[],
                false,
                |_, _, _| panic!("no sealed volumes"),
                publish(&conflicting),
            )
            .expect_err("reject collision");
        assert_eq!(error.code(), "archive_media_collision");
        assert!(!conflicting.join("manifest.ndjson").exists());
    }

    #[test]
    fn soft_delete_keeps_wikilink_attachments_and_restore_rebinds_id() {
        let ctx = open_session();
        fs::write(ctx.workspace_path.join("image.png"), PNG).expect("png");
        let created = ctx
            .session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse("pic").expect("op"),
                relative_path: Some(RelativeWorkspacePath::parse("2026_09_10.md").expect("path")),
                time_token: Some("12:00:00".to_owned()),
                content: "see ![[image.png]]".to_owned(),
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
        let history = ctx
            .session
            .list_history(&created.memo_id, None, 10)
            .expect("history");
        assert_ne!(history.items, Vec::<lomo_store::MemoHistoryRevision>::new());
        ctx.session
            .delete_memo(DeleteMemoRequest {
                operation_id: OperationId::parse("del").expect("op"),
                version: lomo_application::MemoVersion::try_from(&created.commit_result)
                    .expect("version"),
                trashed_at_ms: Some(1_757_500_000_000),
            })
            .expect("delete");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");
        assert!(
            ctx.session
                .attachment_is_protected("image.png")
                .expect("protected")
        );
        assert!(ctx.workspace_path.join("image.png").exists());
        let restored_commit = ctx
            .session
            .apply_trash_action(&TrashMemoRequest {
                operation_id: OperationId::parse("undel").expect("op"),
                version: lomo_application::MemoVersion::try_from(
                    &ctx.session
                        .projected_memo(created.memo_id.as_str())
                        .expect("read trash")
                        .expect("trashed memo")
                        .summary,
                )
                .expect("version"),
                action: lomo_application::TrashAction::Restore,
            })
            .expect("restore");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");
        assert!(
            restored_commit.core_revision > created.commit_result.core_revision,
            "restore must publish a later store clock than create"
        );
        assert!(
            !restored_commit.scopes.is_empty(),
            "restore commit must carry rust-owned scopes"
        );
        let restored = ctx
            .session
            .get_memo(&created.memo_id)
            .expect("get")
            .expect("found");
        assert!(restored.body.contains("image.png"));
    }

    #[test]
    fn delete_fails_closed_when_markdown_was_removed_externally() {
        let ctx = open_session();
        let created = ctx
            .session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse("gone-src").expect("op"),
                relative_path: Some(RelativeWorkspacePath::parse("2026_09_10.md").expect("path")),
                time_token: Some("12:00:00".to_owned()),
                content: "about to vanish".to_owned(),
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
        fs::remove_file(ctx.workspace_path.join("2026_09_10.md")).expect("unlink source");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");
        let error = ctx
            .session
            .delete_memo(DeleteMemoRequest {
                operation_id: OperationId::parse("del-missing").expect("op"),
                version: lomo_application::MemoVersion::try_from(&created.commit_result)
                    .expect("version"),
                trashed_at_ms: Some(1_757_500_000_000),
            })
            .expect_err("missing activity source must fail closed");
        assert_eq!(error.code(), "memo_source_missing");
        let trash = trash_record_relative_path(created.memo_id.as_str(), "2026_09_10.md")
            .expect("trash path");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");
        assert!(
            !ctx.workspace_path.join(trash.as_str()).exists(),
            "delete must not invent a trash record for a missing source"
        );
    }

    #[test]
    fn corrupt_legacy_archive_leaves_live_workspace() {
        let ctx = open_session();
        ctx.session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse("note").expect("op"),
                relative_path: Some(RelativeWorkspacePath::parse("2026_09_10.md").expect("path")),
                time_token: Some("13:00:00".to_owned()),
                content: "archive me".to_owned(),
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
        let original =
            fs::read_to_string(ctx.workspace_path.join("2026_09_10.md")).expect("original");
        let archives = tempdir().expect("archives");
        let staging = archives.path().join("pending");
        let bad = archives.path().join("bad.zip");
        fs::write(&bad, b"not a zip").expect("bad zip");
        let error = ctx
            .session
            .import_archive(&ctx.workspace_path, &bad, &staging)
            .expect_err("corrupt ZIP");
        assert_eq!(error.code(), "archive_not_zip");
        assert!(!staging.exists());
        assert_eq!(
            original,
            fs::read_to_string(ctx.workspace_path.join("2026_09_10.md")).expect("live journal")
        );
    }

    #[test]
    fn legacy_history_must_be_readable_before_switching_the_live_workspace() {
        use lomo_store::{
            ARCHIVE_MANIFEST_ENTRY, ARCHIVE_MANIFEST_SCHEMA_V2, ArchiveEntryKind,
            ArchiveManifestEntry, ArchiveManifestV2,
        };
        use lomo_workspace::{LomoPayload, LomoRecordKind, encode_record};
        use sha2::{Digest, Sha256};
        use std::io::Write;
        use zip::{ZipWriter, write::SimpleFileOptions};

        let ctx = open_session();
        let note = ctx.workspace_path.join("2026_09_10.md");
        let original = b"- 09:15 keep this memo\n";
        fs::write(&note, original).expect("original");
        let folder = tempdir().expect("archive");
        let path = folder.path().join("legacy.zip");
        let staging = folder.path().join("import");
        let mut zip = ZipWriter::new(fs::File::create(&path).expect("archive"));
        let options = SimpleFileOptions::default();
        let record_path = ".lomo/history/v1/incomplete.rec";
        let payload = encode_record(&LomoPayload {
            kind: LomoRecordKind::History,
            record_id: "incomplete".to_owned(),
            body_json: "{}".to_owned(),
        })
        .expect("valid frame with missing history fields");
        let manifest = ArchiveManifestV2 {
            schema_version: ARCHIVE_MANIFEST_SCHEMA_V2,
            entries: vec![ArchiveManifestEntry {
                path: record_path.to_owned(),
                kind: ArchiveEntryKind::LomoHistory,
                size: payload.len() as u64,
                digest: lomo_core::hex_encode(&Sha256::digest(&payload)),
            }],
        };
        zip.start_file(record_path, options).expect("history entry");
        zip.write_all(&payload).expect("history data");
        zip.start_file(ARCHIVE_MANIFEST_ENTRY, options)
            .expect("manifest");
        serde_json::to_writer(&mut zip, &manifest).expect("manifest content");
        zip.finish().expect("valid zip");

        let failure = ctx
            .session
            .import_archive(&ctx.workspace_path, &path, &staging)
            .expect_err("invalid history");
        assert_eq!(failure.code(), "migration_v1_history_payload_invalid");
        assert_eq!(
            fs::read(note).expect("live note is still in place"),
            original
        );
        assert!(
            !staging.exists(),
            "the next attempt can reuse the staging location"
        );
        assert!(!folder.path().join("import.previous").exists());
    }

    #[test]
    fn dated_creation_keeps_the_storage_selection_and_rewrites_the_actual_link() {
        for namespace in ["media", "images"] {
            let ctx = open_session();
            let src = ctx.workspace_path.join("in.png");
            fs::write(&src, PNG).expect("source");
            let staged = stage_media(
                &ctx.workspace_path,
                MediaSource::DirectPath { path: src },
                "shot.png",
            )
            .expect("stage");
            let original = format!("{namespace}/shot.png");
            let journal = "2026/note/2026_09_10.md";
            ctx.session
                .create_memo(CreateMemoRequest {
                    operation_id: OperationId::parse("dated-photo").expect("op"),
                    relative_path: Some(RelativeWorkspacePath::parse(journal).expect("path")),
                    time_token: Some("14:00:00".to_owned()),
                    content: format!("![photo]({original})"),
                    expected_document_fingerprint: None,
                    pinned: false,
                    pending_promotes: vec![PromotePlan {
                        operation_id: "dated-photo".to_owned(),
                        staged,
                        final_relative_path: lomo_media::MediaRelativePath::parse(&original)
                            .expect("destination"),
                    }],
                    chronology_epoch_ms: None,
                    date_format: None,
                    timestamp_format: None,
                })
                .expect("save photo");
            ctx.session.settle_workspace().expect("commit");
            let partition = "2026/media";
            let mut files = fs::read_dir(ctx.workspace_path.join(partition)).expect("partition");
            let file = files.next().expect("one photo").expect("file");
            assert!(files.next().is_none());
            assert_eq!(fs::read(file.path()).expect("photo"), PNG);
            let markdown =
                fs::read_to_string(ctx.workspace_path.join(journal)).expect("dated journal");
            let filename = file.file_name().into_string().expect("name");
            assert!(markdown.contains(&format!("![photo]({partition}/{filename})")));
            assert!(!ctx.workspace_path.join(&original).exists());
            if namespace == "media" {
                assert!(!ctx.workspace_path.join("images").exists());
                assert!(!ctx.workspace_path.join("voice").exists());
            }
        }
    }

    #[test]
    fn create_promotes_staged_attachment_in_the_same_frozen_transaction() {
        let ctx = open_session();
        let src = ctx.workspace_path.join("in.png");
        fs::write(&src, PNG).expect("write source");
        let staged = stage_media(
            &ctx.workspace_path,
            MediaSource::DirectPath { path: src },
            "shot.png",
        )
        .expect("stage");
        let final_rel = suggest_human_relative_path("shot", staged.mime).expect("path");
        let staging_path = staged.staging_path.clone();
        let body = format!("see ![[{}]]", final_rel.as_str());
        let created = ctx
            .session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse("pic-attach").expect("op"),
                relative_path: Some(RelativeWorkspacePath::parse("2026_09_10.md").expect("path")),
                time_token: Some("14:00:00".to_owned()),
                content: body,
                expected_document_fingerprint: None,
                pinned: false,
                pending_promotes: vec![PromotePlan {
                    operation_id: "pic-attach".to_owned(),
                    staged,
                    final_relative_path: final_rel.clone(),
                }],
                chronology_epoch_ms: None,
                date_format: None,
                timestamp_format: None,
            })
            .expect("create with attachment");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");
        let dest = ctx.workspace_path.join(final_rel.as_str());
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");
        assert!(dest.is_file(), "attachment must land in the workspace");
        assert_eq!(fs::read(&dest).expect("dest bytes"), PNG);
        assert!(
            !staging_path.exists(),
            "private stage file is consumed after commit"
        );
        assert!(
            !ctx.workspace_path
                .join("memos")
                .join(format!("{}.md", created.memo_id.as_str()))
                .exists(),
            "session writes must not create Store Direct memos/<id>.md sidecars"
        );
        let loaded = ctx
            .session
            .get_memo(&created.memo_id)
            .expect("get")
            .expect("found");
        assert!(loaded.body.contains(final_rel.as_str()));
    }

    #[test]
    fn create_fails_closed_when_the_staged_attachment_file_is_missing() {
        let ctx = open_session();
        let src = ctx.workspace_path.join("in.png");
        fs::write(&src, PNG).expect("write source");
        let staged = stage_media(
            &ctx.workspace_path,
            MediaSource::DirectPath { path: src },
            "shot.png",
        )
        .expect("stage");
        let final_rel = suggest_human_relative_path("shot", staged.mime).expect("path");
        fs::remove_file(&staged.staging_path).expect("remove staged");
        let body = format!("see ![[{}]]", final_rel.as_str());
        let error = ctx
            .session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse("pic-missing").expect("op"),
                relative_path: Some(RelativeWorkspacePath::parse("2026_09_10.md").expect("path")),
                time_token: Some("14:00:00".to_owned()),
                content: body,
                expected_document_fingerprint: None,
                pinned: false,
                pending_promotes: vec![PromotePlan {
                    operation_id: "pic-missing".to_owned(),
                    staged,
                    final_relative_path: final_rel.clone(),
                }],
                chronology_epoch_ms: None,
                date_format: None,
                timestamp_format: None,
            })
            .expect_err("missing staged file");
        assert_eq!(error.code(), "promote_staged_missing");
        assert!(
            !ctx.workspace_path.join(final_rel.as_str()).exists(),
            "failed promote must not publish the destination file"
        );
        assert!(
            !ctx.workspace_path.join("2026_09_10.md").exists(),
            "failed promote must not publish the dated document"
        );
    }

    #[test]
    fn create_uses_sender_chronology_for_the_dated_filename() {
        let ctx = open_session();
        ctx.session
            .choose_initial_layout(lomo_workspace::WorkspaceLayoutMode::Sharded)
            .expect("yearly");
        let chronology = 1_736_942_400_000;
        let stamp = lomo_application::calendar::journal_stamp(
            chronology,
            "UTC",
            lomo_application::calendar::DateFormat::default(),
        )
        .expect("stamp");
        let created = ctx
            .session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse("lan-chrono").expect("op"),
                relative_path: None,
                time_token: None,
                content: "received from peer".to_owned(),
                expected_document_fingerprint: None,
                pinned: false,
                pending_promotes: Vec::new(),
                chronology_epoch_ms: Some(chronology),
                date_format: None,
                timestamp_format: None,
            })
            .expect("create");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");
        assert!(
            ctx.workspace_path
                .join("2025/note")
                .join(&stamp.filename)
                .is_file(),
            "dated file must follow sender chronology, expected 2025/note/{}",
            stamp.filename
        );
        let loaded = ctx
            .session
            .get_memo(&created.memo_id)
            .expect("get")
            .expect("found");
        assert_eq!(loaded.summary.created_at_ms, chronology);
        assert!(
            !ctx.workspace_path
                .join("memos")
                .join(format!("{}.md", created.memo_id.as_str()))
                .exists(),
            "session writes must not create Store Direct memos/<id>.md sidecars"
        );
    }

    fn trash_memo(
        ctx: &Ctx,
        op_seed: &str,
        file: &str,
        content: &str,
    ) -> PermanentDeleteManyTarget {
        let created = ctx
            .session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse(&format!("{op_seed}-create")).expect("op"),
                relative_path: Some(RelativeWorkspacePath::parse(file).expect("path")),
                time_token: Some("12:00:00".to_owned()),
                content: content.to_owned(),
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
        let deleted = ctx
            .session
            .delete_memo(DeleteMemoRequest {
                operation_id: OperationId::parse(&format!("{op_seed}-delete")).expect("op"),
                version: lomo_application::MemoVersion::try_from(&created.commit_result)
                    .expect("version"),
                trashed_at_ms: Some(1_757_500_000_000),
            })
            .expect("delete");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");
        PermanentDeleteManyTarget {
            memo_id: created.memo_id,
            source_path: file.to_owned(),
            expected_revision: deleted.commit_result.content_revision,
            expected_fingerprint: deleted.commit_result.file_fingerprint,
        }
    }

    fn trash_record_exists(ctx: &Ctx, target: &PermanentDeleteManyTarget) -> bool {
        let path = trash_record_relative_path(target.memo_id.as_str(), &target.source_path)
            .expect("trash path");
        ctx.workspace_path.join(path.as_str()).exists()
    }

    #[test]
    fn permanent_delete_many_commits_sorted_batch_with_durable_receipt() {
        let ctx = open_session();
        let alpha = trash_memo(&ctx, "b-a", "2026_09_11.md", "alpha");
        let beta = trash_memo(&ctx, "b-b", "2026_09_12.md", "beta");
        let gamma = trash_memo(&ctx, "b-c", "2026_09_13.md", "gamma");
        let result = ctx
            .session
            .permanently_delete_many(&PermanentDeleteManyRequest {
                operation_id: OperationId::parse("purge-1").expect("op"),
                // Deliberately unsorted: the batch must canonicalize target order.
                targets: vec![gamma.clone(), alpha.clone(), beta.clone()],
            })
            .expect("batch delete");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");
        let mut expected = vec![
            alpha.memo_id.clone(),
            beta.memo_id.clone(),
            gamma.memo_id.clone(),
        ];
        expected.sort();
        assert_eq!(result.deleted, expected, "deleted set must be sorted");
        assert_eq!(
            result.batches.len(),
            1,
            "three targets fit one bounded batch"
        );
        assert!(!result.batches.first().expect("one batch").idempotent_replay);
        assert_ne!(
            result.commit_result.scopes,
            Vec::<lomo_core::InvalidationScope>::new()
        );
        for target in [&alpha, &beta, &gamma] {
            assert!(
                ctx.session
                    .get_memo(&target.memo_id)
                    .expect("get")
                    .is_none(),
                "permanently deleted memo must leave the projection"
            );
            ctx.session
                .settle_workspace()
                .expect("committed writes converge");
            assert!(
                !trash_record_exists(&ctx, target),
                "durable trash record must be deleted with the memo"
            );
        }
    }

    #[test]
    fn permanent_delete_many_replays_committed_batch_without_reexecuting() {
        let ctx = open_session();
        let alpha = trash_memo(&ctx, "r-a", "2026_09_14.md", "alpha");
        let beta = trash_memo(&ctx, "r-b", "2026_09_15.md", "beta");
        let request = PermanentDeleteManyRequest {
            operation_id: OperationId::parse("purge-replay").expect("op"),
            targets: vec![alpha, beta],
        };
        ctx.session
            .permanently_delete_many(&request)
            .expect("first batch");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");
        let replayed = ctx
            .session
            .permanently_delete_many(&request)
            .expect("replay must succeed");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");
        assert!(replayed.idempotent_replay);
        assert_eq!(replayed.batches.len(), 1);
        assert!(
            replayed
                .batches
                .first()
                .expect("one batch")
                .idempotent_replay
        );
        assert_eq!(replayed.deleted.len(), 2);
    }

    #[test]
    fn permanent_delete_many_retry_after_failure_never_redoes_committed_batches() {
        let ctx = open_session();
        let chunk_capacity = 128_usize;
        let target_count = chunk_capacity + 1;
        let mut targets = Vec::with_capacity(target_count);
        for index in 0..target_count {
            targets.push(trash_memo(
                &ctx,
                &format!("k-{index:04}"),
                &format!("2026_{:02}_{:02}.md", index / 28 + 1, index % 28 + 1),
                &format!("memo {index}"),
            ));
        }
        targets.sort_by(|left, right| left.memo_id.as_str().cmp(right.memo_id.as_str()));
        // Corrupt the baseline of the last-sorted target so only the second batch fails.
        let mut stale = targets.last().expect("last").clone();
        stale.expected_fingerprint = "00".repeat(32);
        let first_request = PermanentDeleteManyRequest {
            operation_id: OperationId::parse("purge-k").expect("op"),
            targets: {
                let mut list: Vec<_> = targets.iter().take(chunk_capacity).cloned().collect();
                list.push(stale);
                list
            },
        };
        let error = ctx
            .session
            .permanently_delete_many(&first_request)
            .expect_err("stale baseline must fail closed");
        assert_eq!(error.code(), "stale_snapshot");
        let committed = ctx
            .session
            .permanently_delete_many(&PermanentDeleteManyRequest {
                operation_id: OperationId::parse("purge-k").expect("op"),
                targets: targets.clone(),
            })
            .expect("retry with corrected baseline");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");
        assert!(
            committed.batches.len() > 1,
            "129 targets must split into multiple durable batches"
        );
        assert!(
            committed
                .batches
                .first()
                .expect("first batch")
                .idempotent_replay,
            "the batch committed before the failure must replay instead of re-executing"
        );
        assert!(!committed.batches.last().expect("last").idempotent_replay);
        assert_eq!(committed.deleted.len(), target_count);
        for target in &targets {
            assert!(
                ctx.session
                    .get_memo(&target.memo_id)
                    .expect("get")
                    .is_none()
            );
            assert!(!trash_record_exists(&ctx, target));
        }
    }

    #[test]
    fn permanent_delete_many_rejects_target_restored_since_walk() {
        let ctx = open_session();
        let kept = trash_memo(&ctx, "keep", "2026_09_16.md", "keep me");
        let restored = trash_memo(&ctx, "back", "2026_09_17.md", "restore me");
        ctx.session
            .apply_trash_action(&TrashMemoRequest {
                operation_id: OperationId::parse("bring-back").expect("op"),
                version: lomo_application::MemoVersion {
                    id: restored.memo_id.clone(),
                    revision: restored.expected_revision,
                    fingerprint: restored.expected_fingerprint.clone(),
                },
                action: lomo_application::TrashAction::Restore,
            })
            .expect("restore");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");
        let error = ctx
            .session
            .permanently_delete_many(&PermanentDeleteManyRequest {
                operation_id: OperationId::parse("purge-stale").expect("op"),
                targets: vec![kept.clone(), restored.clone()],
            })
            .expect_err("a restored target must reject the batch");
        assert_eq!(error.code(), "memo_not_trashed");
        assert!(
            ctx.session
                .get_memo(&restored.memo_id)
                .expect("get")
                .is_some(),
            "a restored memo must never be deleted by a stale clear-trash batch"
        );
        assert!(
            trash_record_exists(&ctx, &kept),
            "the surviving trash target must remain recoverable"
        );
    }

    #[test]
    fn permanent_delete_many_rejects_unknown_and_untrashed_targets() {
        let ctx = open_session();
        let live = ctx
            .session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse("live-c").expect("op"),
                relative_path: Some(RelativeWorkspacePath::parse("2026_09_18.md").expect("path")),
                time_token: Some("12:00:00".to_owned()),
                content: "still active".to_owned(),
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
        let untrashed = PermanentDeleteManyTarget {
            memo_id: live.memo_id.clone(),
            source_path: "2026_09_18.md".to_owned(),
            expected_revision: live.commit_result.content_revision,
            expected_fingerprint: live.commit_result.file_fingerprint,
        };
        let error = ctx
            .session
            .permanently_delete_many(&PermanentDeleteManyRequest {
                operation_id: OperationId::parse("purge-live").expect("op"),
                targets: vec![untrashed],
            })
            .expect_err("an active memo must reject permanent delete");
        assert_eq!(error.code(), "memo_not_trashed");
        let ghost = PermanentDeleteManyTarget {
            memo_id: lomo_workspace::MemoId::parse("ghost.memo").expect("id"),
            source_path: "2026_09_19.md".to_owned(),
            expected_revision: 1,
            expected_fingerprint: "ab".repeat(32),
        };
        let error = ctx
            .session
            .permanently_delete_many(&PermanentDeleteManyRequest {
                operation_id: OperationId::parse("purge-ghost").expect("op"),
                targets: vec![ghost],
            })
            .expect_err("an absent memo must be rejected explicitly");
        assert_eq!(error.code(), "memo_not_found");
        let empty = ctx
            .session
            .permanently_delete_many(&PermanentDeleteManyRequest {
                operation_id: OperationId::parse("purge-empty").expect("op"),
                targets: Vec::new(),
            })
            .expect_err("empty target list must be rejected");
        assert_eq!(empty.code(), "invalid_batch_targets");
    }
}
