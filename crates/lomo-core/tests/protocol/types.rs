#[cfg(test)]
mod tests {

    use std::fs;

    use lomo_core::{
        CapabilityToken, ErrorCategory, JobId, PageSize, RelativeWorkspacePath,
        WorkspaceDescriptor, WorkspaceId,
    };
    use tempfile::tempdir;

    use crate::failure_support::ResultFailureTestExt;
    use crate::support::ResultTestExt;

    #[test]
    fn opaque_ids_reject_ambiguous_or_unbounded_values() {
        for invalid in [
            "", "   ", "job/1", "job\\1", "job\n1", "../job", "job 1", "任务-1",
        ] {
            let error = JobId::parse(invalid).must_fail("invalid id must be rejected");
            assert_eq!(error.category(), ErrorCategory::Validation);
            assert_eq!(error.code(), "invalid_job_id");
        }

        let oversized = "a".repeat(129);
        let error = JobId::parse(&oversized).must_fail("129-byte id must be rejected");
        assert_eq!(error.code(), "invalid_job_id");

        let boundary = format!("job-{}", "a".repeat(124));
        let id = JobId::parse(&boundary).must_succeed("128-byte id is valid");
        assert_eq!(id.as_str(), boundary);
    }

    #[test]
    fn workspace_paths_are_canonical_relative_values() {
        for invalid in [
            "",
            "/memo.md",
            "memo\\file.md",
            "memo//file.md",
            "memo/./file.md",
            "memo/../file.md",
            "../memo.md",
        ] {
            let error = RelativeWorkspacePath::parse(invalid)
                .must_fail("ambiguous or escaped path must be rejected");
            assert_eq!(error.category(), ErrorCategory::Validation);
            assert_eq!(error.code(), "invalid_workspace_path");
        }

        let boundary_segment = format!("{}.md", "a".repeat(252));
        RelativeWorkspacePath::parse(&boundary_segment).must_succeed("255-byte segment is valid");
        let oversized_segment = format!("{}.md", "a".repeat(253));
        RelativeWorkspacePath::parse(&oversized_segment)
            .must_fail("256-byte segment must be rejected");
        let oversized_path = (0..18)
            .map(|index| format!("{index:02}{}", "a".repeat(240)))
            .collect::<Vec<_>>()
            .join("/");
        RelativeWorkspacePath::parse(&oversized_path)
            .must_fail("path longer than 4096 bytes must be rejected");

        let path = RelativeWorkspacePath::parse("memos/2026-07-15.md").must_succeed("valid path");
        assert_eq!(path.as_str(), "memos/2026-07-15.md");
    }

    #[cfg(unix)]
    #[test]
    fn workspace_identity_uses_canonical_root_and_access_mode() {
        use std::os::unix::fs::symlink;

        let temporary = tempdir().must_succeed("temporary directory");
        let direct_root = temporary.path().join("workspace");
        fs::create_dir(&direct_root).must_succeed("workspace directory");
        let alias = temporary.path().join("workspace-alias");
        symlink(&direct_root, &alias).must_succeed("workspace symlink");

        let capability = CapabilityToken::parse("notes-root").must_succeed("direct capability");
        let direct = WorkspaceDescriptor::direct(&direct_root, capability.clone())
            .must_succeed("direct workspace");
        let aliased =
            WorkspaceDescriptor::direct(&alias, capability).must_succeed("canonical alias");
        assert_eq!(direct.identity(), aliased.identity());

        let stable_identity =
            WorkspaceId::parse("ws-saf-primary-lomo").must_succeed("stable SAF identity");
        let first = WorkspaceDescriptor::saf(
            stable_identity.clone(),
            CapabilityToken::parse("root-capability-1").must_succeed("first capability token"),
        );
        let rotated = WorkspaceDescriptor::saf(
            stable_identity,
            CapabilityToken::parse("root-capability-2").must_succeed("rotated capability token"),
        );
        let other_tree = WorkspaceDescriptor::saf(
            WorkspaceId::parse("ws-saf-secondary-lomo").must_succeed("other SAF identity"),
            CapabilityToken::parse("root-capability-3").must_succeed("other capability token"),
        );

        assert_eq!(first.identity(), rotated.identity());
        assert_ne!(first.identity(), other_tree.identity());
        assert_ne!(direct.identity(), first.identity());
    }

    #[test]
    fn page_size_is_rejected_instead_of_clamped() {
        for invalid in [0, 513, u32::MAX] {
            let error = PageSize::new(invalid).must_fail("out-of-range page size");
            assert_eq!(error.category(), ErrorCategory::ResourceLimit);
            assert_eq!(error.code(), "invalid_page_size");
        }
        assert_eq!(PageSize::new(512).must_succeed("upper bound").get(), 512);
    }

    #[test]
    fn durable_deserialization_reuses_constrained_boundaries() {
        assert!(serde_json::from_str::<JobId>(r#""bad/id""#).err().is_some());
        assert!(
            serde_json::from_str::<RelativeWorkspacePath>(r#""../escape.md""#)
                .err()
                .is_some()
        );
        assert!(serde_json::from_str::<PageSize>("513").err().is_some());
        let bounded = serde_json::from_str::<PageSize>("512")
            .unwrap_or_else(|error| panic!("bounded page should deserialize: {error}"));
        assert_eq!(bounded.get(), 512);
    }

    #[test]
    fn event_sequence_gap_requires_full_invalidate_scope() {
        use lomo_core::{
            EventSequence, InvalidationScope, event_sequence_requires_full_invalidate,
        };

        let last = EventSequence::from_raw(3);
        assert!(!event_sequence_requires_full_invalidate(
            last,
            EventSequence::from_raw(4)
        ));
        assert!(!event_sequence_requires_full_invalidate(
            last,
            EventSequence::from_raw(3)
        ));
        assert!(event_sequence_requires_full_invalidate(
            last,
            EventSequence::from_raw(6)
        ));
        assert!(event_sequence_requires_full_invalidate(
            last,
            EventSequence::from_raw(2)
        ));
        // Bounded scope set is part of the public contract surface.
        assert_ne!(InvalidationScope::Full, InvalidationScope::MemoList);
        let scopes = [
            InvalidationScope::MemoList,
            InvalidationScope::Search,
            InvalidationScope::Trash,
            InvalidationScope::Pin,
            InvalidationScope::Tags,
            InvalidationScope::Stats,
            InvalidationScope::Reminder,
            InvalidationScope::Full,
        ];
        assert_eq!(scopes.len(), 8);
    }

    #[test]
    fn core_event_carries_projection_scopes() {
        use lomo_core::{CoreEvent, CoreRevision, EventSequence, InvalidationScope};

        let event = CoreEvent::new(
            EventSequence::from_raw(4),
            CoreRevision::from_raw(3),
            None,
            vec![InvalidationScope::MemoList, InvalidationScope::Stats],
        );
        assert_eq!(event.event_sequence().get(), 4);
        assert_eq!(event.core_revision().get(), 3);
        assert_eq!(
            event.scopes(),
            &[InvalidationScope::MemoList, InvalidationScope::Stats]
        );
    }

    #[test]
    fn core_revision_checked_next_advances_monotonically() {
        use lomo_core::CoreRevision;
        let initial = CoreRevision::initial();
        assert_eq!(initial.get(), 0);
        let Some(next) = initial.checked_next() else {
            panic!("next revision must exist from initial")
        };
        assert_eq!(next.get(), 1);
        assert_eq!(CoreRevision::from_raw(42).get(), 42);
    }
}
