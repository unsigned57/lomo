#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "contract tests fail closed with panics on missing facts"
)]
mod tests {
    use crate::direct::PosixBatchHost;
    use crate::result_failure::ResultFailureTestExt;
    use crate::result_success::ResultTestExt;
    use std::{fs, path::Path};

    use lomo_core::CapabilityToken;
    use lomo_native::{
        EngineConfig, LomoEngine, MediaPromotePlanDto, MediaSourceKind, SessionCreateMemoRequest,
        WorkspaceDescriptor,
    };
    use lomo_platform_fs::FsPlatformActionExecutor;
    use tempfile::tempdir;

    const PNG_1X1: &[u8] = &[
        0x89, b'P', b'N', b'G', b'\r', b'\n', 0x1a, b'\n', 0x00, 0x00, 0x00, 0x0d, b'I', b'H',
        b'D', b'R', 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01, 0x08, 0x02, 0x00, 0x00, 0x00,
        0x90, 0x77, 0x53, 0xde, 0x00, 0x00, 0x00, 0x0c, b'I', b'D', b'A', b'T', 0x08, 0xd7, 0x63,
        0xf8, 0xcf, 0xc0, 0x00, 0x00, 0x03, 0x01, 0x01, 0x00, 0x18, 0xdd, 0x8d, 0xb4, 0x00, 0x00,
        0x00, 0x00, b'I', b'E', b'N', b'D', 0xae, 0x42, 0x60, 0x82,
    ];

    fn open_engine(workspace: &Path, control: &Path) -> LomoEngine {
        let exchange = control.join("exchange");
        fs::create_dir_all(control).expect("control");
        fs::create_dir_all(&exchange).expect("exchange");
        fs::create_dir_all(workspace).expect("ws");
        fs::create_dir_all(workspace.join("memos")).expect("memos");
        LomoEngine::open(EngineConfig {
            control_root: control.to_string_lossy().into_owned(),
            exchange_root: exchange.to_string_lossy().into_owned(),
            bootstrap_deadline_millis: 30_000,
            workspace: Some(WorkspaceDescriptor::Direct {
                root_path: workspace.to_string_lossy().into_owned(),
                capability_token: "notes-root".to_owned(),
            }),
        })
        .test_ok("open engine")
    }

    fn attach_posix_session(engine: &LomoEngine, workspace: &Path, exchange: &Path) {
        let executor = FsPlatformActionExecutor::new(exchange).test_ok("posix executor");
        let capability = CapabilityToken::parse("notes-root").test_ok("direct capability");
        executor
            .bind_root(capability, workspace)
            .test_ok("bind workspace");
        engine
            .open_workspace_session(
                Box::new(PosixBatchHost { executor }),
                "UTC".to_owned(),
                "yyyy_MM_dd".to_owned(),
                workspace.to_string_lossy().into_owned(),
            )
            .test_ok("open session");
    }

    #[test]
    fn stage_session_promote_consumes_staging_after_publish() {
        let tmp = tempdir().expect("tmp");
        let ws = tmp.path().join("ws");
        let control = tmp.path().join("control");
        let engine = open_engine(&ws, &control);
        attach_posix_session(&engine, &ws, &control.join("exchange"));
        let media_root = ws.clone();
        let src = tmp.path().join("shot.png");
        fs::write(&src, PNG_1X1).expect("png");

        let staged = engine
            .stage_media(
                media_root.to_string_lossy().into_owned(),
                MediaSourceKind::DirectPath,
                src.to_string_lossy().into_owned(),
                "shot.png".to_owned(),
            )
            .test_ok("stage");
        assert_eq!(staged.mime, "image/png");
        assert_ne!(staged.digest, "");
        assert!(Path::new(&staged.staging_path).is_file());

        let final_rel = format!("media/{}.png", staged.digest.get(..16).expect("digest"));
        let committed = engine
            .session_create_memo(
                SessionCreateMemoRequest {
                    operation_id: "op-promote-ffi".to_owned(),
                    relative_path: None,
                    time_token: Some("10:15:00".to_owned()),
                    content: format!("see ![]({final_rel})"),
                    expected_document_fingerprint: None,
                    pinned: false,
                    pending_promotes: vec![MediaPromotePlanDto {
                        operation_id: "op-promote-ffi".to_owned(),
                        staged: staged.clone(),
                        final_relative_path: final_rel,
                    }],
                    chronology_epoch_ms: None,
                    date_format: None,
                    timestamp_format: None,
                },
                crate::create_observer::returned_commit_only(),
            )
            .test_ok("session promote");
        assert!(committed.memo_id.starts_with("m_") && committed.memo_id.len() == 34);
        let published_path = committed_attachment_path(&engine, committed.memo_id);
        assert_eq!(
            fs::read(ws.join(&published_path)).expect("published attachment"),
            PNG_1X1
        );
        assert!(
            !Path::new(&staged.staging_path).exists(),
            "stage consumed after promote"
        );

        assert_eq!(
            lomo_media::ContentDigest::stream_from_path(&ws.join(&published_path))
                .expect("read final digest")
                .0
                .as_str(),
            staged.digest,
        );
    }

    fn committed_attachment_path(engine: &LomoEngine, memo_id: String) -> String {
        let memo = engine
            .get_memo(memo_id)
            .test_ok("read committed memo")
            .expect("memo present");
        let attachments = lomo_store::project_content_facts(&memo.body)
            .test_ok("parse committed attachment")
            .attachment_paths;
        assert_eq!(attachments.len(), 1);
        attachments.into_iter().next().expect("attachment path")
    }

    #[test]
    fn session_import_legacy_zip_rebuilds_projection() {
        let tmp = tempdir().expect("tmp");
        let source = tmp.path().join("source");
        let control = tmp.path().join("control");
        let engine = open_engine(&source, &control);
        fs::create_dir_all(source.join("memos")).expect("memos");
        let archive = tmp.path().join("legacy.zip");
        fs::write(
            &archive,
            include_bytes!(concat!(
                env!("CARGO_MANIFEST_DIR"),
                "/../../fixtures/archive/legacy-workspace-v2.zip.fixture"
            )),
        )
        .expect("write legacy ZIP fixture");
        let staging2 = tmp.path().join("staging2");
        let restore = || {
            engine
                .session_import_archive(
                    source.to_string_lossy().into_owned(),
                    archive.to_string_lossy().into_owned(),
                    staging2.to_string_lossy().into_owned(),
                )
                .map_err(Box::new)
        };
        assert_eq!(
            restore()
                .test_err("restore requires a bound session")
                .code(),
            "workspace_session_unavailable"
        );
        attach_posix_session(&engine, &source, &control.join("exchange"));

        // Session-owned restore keeps the previous generation at "<staging>.previous".
        fs::write(source.join("memos/1999_01_01.md"), b"old generation").expect("old");
        let rebuild = restore().test_ok("session import archive");
        assert!(
            rebuild.memos_indexed >= 1,
            "rebuild must project imported memos"
        );
        assert_ne!(rebuild.store_digest, "");
        let previous = tmp.path().join("staging2.previous");
        assert!(
            previous.join("memos/1999_01_01.md").is_file(),
            "previous generation remains under <staging>.previous after activate"
        );
        assert!(
            !source.join("memos/1999_01_01.md").is_file(),
            "previous live generation must be swapped out"
        );
    }

    #[test]
    fn allocate_and_finalize_recording_path_only() {
        let tmp = tempdir().expect("tmp");
        let ws = tmp.path().join("ws");
        let control = tmp.path().join("control");
        let engine = open_engine(&ws, &control);
        let target = engine
            .allocate_recording_target(ws.to_string_lossy().into_owned(), "m4a".to_owned())
            .test_ok("allocate");
        // Minimal ftyp/M4A header for magic detect.
        let mut header = vec![0_u8; 12];
        header
            .get_mut(4..8)
            .expect("ftyp slot")
            .copy_from_slice(b"ftyp");
        header
            .get_mut(8..12)
            .expect("brand slot")
            .copy_from_slice(b"M4A ");
        fs::write(Path::new(&target), &header).expect("write rec");
        let staged = engine
            .finalize_recording(
                ws.to_string_lossy().into_owned(),
                target.clone(),
                "rec.m4a".to_owned(),
            )
            .test_ok("finalize");
        assert_eq!(staged.mime, "audio/mp4");
        assert!(!Path::new(&target).exists() || Path::new(&staged.staging_path).is_file());
    }

    #[test]
    fn session_media_orphan_sweep_moves_unreferenced_and_reports() {
        let tmp = tempdir().expect("tmp");
        let ws = tmp.path().join("ws");
        let control = tmp.path().join("control");
        let engine = open_engine(&ws, &control);
        attach_posix_session(&engine, &ws, &control.join("exchange"));
        fs::create_dir_all(ws.join("media")).expect("media");
        fs::write(ws.join("media/orphan.png"), PNG_1X1).expect("png");

        let sweep = engine
            .session_media_orphan_sweep_guarding(Some(20_000), 1_000, Vec::new())
            .test_ok("sweep");
        assert_eq!(sweep.candidates, 1);
        assert_eq!(sweep.moved_to_trash.len(), 1);
        assert!(sweep.protections.is_empty());
        assert!(sweep.failures.is_empty());
        assert!(!ws.join("media/orphan.png").exists());
        assert!(
            Path::new(
                &engine
                    .sync_private_state_root(ws.display().to_string())
                    .test_ok("private state root")
            )
            .join(".lomo-media-trash")
            .read_dir()
            .expect("trash dir")
            .count()
                == 1,
            "orphan must land in durable media-trash"
        );

        // A second run keeps nothing new: the trash entry still sits inside its window.
        let again = engine
            .session_media_orphan_sweep_guarding(Some(20_500), 1_000, Vec::new())
            .test_ok("second sweep");
        assert!(again.moved_to_trash.is_empty());
        assert_eq!(again.permanently_deleted_digests, Vec::<String>::new());
    }

    #[test]
    fn session_media_orphan_sweep_protects_referenced_media() {
        let tmp = tempdir().expect("tmp");
        let ws = tmp.path().join("ws");
        let control = tmp.path().join("control");
        let engine = open_engine(&ws, &control);
        attach_posix_session(&engine, &ws, &control.join("exchange"));
        fs::create_dir_all(ws.join("media")).expect("media");
        fs::write(ws.join("media/keep.png"), PNG_1X1).expect("png");
        engine
            .session_create_memo(
                SessionCreateMemoRequest {
                    operation_id: "sweep-protect".to_owned(),
                    relative_path: None,
                    time_token: None,
                    content: "see ![[media/keep.png]]".to_owned(),
                    expected_document_fingerprint: None,
                    pinned: false,
                    pending_promotes: Vec::new(),
                    chronology_epoch_ms: None,
                    date_format: None,
                    timestamp_format: None,
                },
                crate::create_observer::returned_commit_only(),
            )
            .test_ok("create memo");

        let sweep = engine
            .session_media_orphan_sweep_guarding(Some(20_000), 1_000, Vec::new())
            .test_ok("sweep");
        assert!(sweep.moved_to_trash.is_empty());
        assert_eq!(sweep.protections.len(), 1);
        let protection = sweep.protections.first().expect("protection");
        assert_eq!(protection.relative_path, "media/keep.png");
        assert_eq!(protection.source, "current");
        assert!(ws.join("media/keep.png").exists());
    }

    #[test]
    fn stage_media_staged_temp_path_only() {
        let tmp = tempdir().expect("tmp");
        let ws = tmp.path().join("ws");
        let control = tmp.path().join("control");
        let engine = open_engine(&ws, &control);
        let src = tmp.path().join("temp-upload.png");
        fs::write(&src, PNG_1X1).expect("png");
        let staged = engine
            .stage_media(
                ws.to_string_lossy().into_owned(),
                MediaSourceKind::StagedTemp,
                src.to_string_lossy().into_owned(),
                "upload.png".to_owned(),
            )
            .test_ok("stage temp");
        assert!(Path::new(&staged.staging_path).is_file());
        assert!(!src.exists(), "StagedTemp source consumed");
    }
}
