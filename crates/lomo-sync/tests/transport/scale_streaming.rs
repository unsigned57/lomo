#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "contract tests fail closed with panics on missing facts"
)]
mod tests {
    use crate::remote::FakeRemotePort;
    use lomo_core::ErrorCategory;
    use lomo_sync::{
        BaselineHead, ConflictBodySource, ContentDigest, LocalPathEntry, LocalSnapshot,
        MAX_ACTION_PAGE_ITEMS, PublishReceipt, RemoteDigestFact, RemoteListingStream,
        RemotePathEntry, RemoteSnapshot, RemoteValidator, SCALE_HOST_PATH_COUNT, SessionKind,
        SnapshotCompleteness, SyncIdentityFence, SyncPath, SyncPaths, SyncSession, TombstoneSet,
        VerifiedRemoteState, error_category, plan_intents_streaming, run_sync_cycle_streaming,
    };
    use lomo_workspace::{RemoteDatasetId, RemoteIdentityDigest, WorkspaceGenerationId};
    use tempfile::tempdir;

    struct StreamingLocal(WorkspaceGenerationId);

    impl lomo_sync::LocalSyncPort for StreamingLocal {
        fn workspace_generation(&self) -> Result<Option<String>, lomo_core::LomoError> {
            Ok(Some(self.0.as_str().to_owned()))
        }

        fn snapshot(&self) -> Result<LocalSnapshot, lomo_core::LomoError> {
            Err(lomo_core::LomoError::from_platform_boundary(
                ErrorCategory::ResourceLimit,
                "snapshot_too_large",
                lomo_core::RetryDisposition::Never,
                None,
                None,
                "whole snapshot exceeds budget",
            )?)
        }

        fn visit_sync_facts(
            &self,
            visit: &mut dyn FnMut(String, String) -> Result<(), lomo_core::LomoError>,
        ) -> Result<(), lomo_core::LomoError> {
            for index in 0..=MAX_ACTION_PAGE_ITEMS {
                let item = local_entry(index, 7);
                visit(
                    item.path.as_str().to_owned(),
                    item.digest.as_str().to_owned(),
                )?;
            }
            Ok(())
        }
    }

    #[test]
    fn composed_cloud_cycle_accepts_stream_only_local_evidence() {
        let root = tempdir().expect("workspace");
        let local = StreamingLocal(WorkspaceGenerationId::mint().expect("generation"));
        let remote = FakeRemotePort::new(
            RemoteSnapshot::new(SnapshotCompleteness::Complete, Vec::new()).expect("remote"),
            PublishReceipt {
                path_results: Vec::new(),
            },
            VerifiedRemoteState {
                results: Vec::new(),
            },
        );
        let summary = lomo_sync::run_composed_sync_cycle_with_ports(
            &SyncPaths::for_control_root(root.path()),
            &lomo_sync::SyncBackendConfig::WebDav {
                endpoint_url: "https://example.invalid/dav/".to_owned(),
                username: "user".to_owned(),
                remote_dataset_id: "stream-contract".to_owned(),
            },
            &local,
            &remote,
            false,
        )
        .expect("streamed plan");
        assert_eq!(
            summary.ensure_present_count as usize,
            MAX_ACTION_PAGE_ITEMS + 1
        );
        assert_eq!(summary.ensure_absent_count, 0);
    }

    fn dig(seed: u8) -> ContentDigest {
        ContentDigest::parse(&format!("{seed:02x}").repeat(32)).expect("digest")
    }

    fn path(raw: &str) -> SyncPath {
        SyncPath::parse(raw).expect("path")
    }

    fn remote_entry(index: usize, seed: u8) -> RemotePathEntry {
        RemotePathEntry {
            path: path(&format!("memo/scale-{index:05}.md")),
            digest: RemoteDigestFact::Known(dig(seed)),
            validator: RemoteValidator::Strong(format!("tok-{index}")),
        }
    }

    fn local_entry(index: usize, seed: u8) -> LocalPathEntry {
        LocalPathEntry {
            path: path(&format!("memo/local-{index:05}.md")),
            digest: dig(seed),
        }
    }

    /// Yields remote pages of at most `page_size` entries from a total count (lazy per page).
    fn remote_pages(
        total: usize,
        page_size: usize,
        seed: u8,
    ) -> impl Iterator<Item = Result<Vec<RemotePathEntry>, lomo_core::LomoError>> {
        let mut start = 0usize;
        std::iter::from_fn(move || {
            if start >= total {
                return None;
            }
            let end = (start + page_size).min(total);
            let page: Vec<_> = (start..end).map(|i| remote_entry(i, seed)).collect();
            start = end;
            Some(Ok(page))
        })
    }

    #[test]
    fn scale_host_path_count_budget_is_locked_at_10k() {
        // Budget lock: residual contracts must not silently shrink the 10k-class gate or page cap.
        assert_eq!(SCALE_HOST_PATH_COUNT, 10_000);
        assert_eq!(MAX_ACTION_PAGE_ITEMS, 512);
        const {
            assert!(
                SCALE_HOST_PATH_COUNT > MAX_ACTION_PAGE_ITEMS,
                "scale count must exceed one action page so multi-page streaming is required"
            );
        }
    }

    #[test]
    fn streaming_10k_remote_only_pages_within_limit_and_no_full_materialize() {
        let local = LocalSnapshot {
            entries: Vec::new(),
            workspace_generation: None,
        };
        let outcome = plan_intents_streaming(
            SessionKind::Incremental,
            &local,
            remote_pages(SCALE_HOST_PATH_COUNT, MAX_ACTION_PAGE_ITEMS, 1),
            SnapshotCompleteness::Complete,
            &BaselineHead::empty(),
            &TombstoneSet::empty(),
        )
        .expect("stream plan");

        assert_eq!(outcome.remote_path_key_count, SCALE_HOST_PATH_COUNT);
        assert!(
            outcome.peak_remote_page_entries <= MAX_ACTION_PAGE_ITEMS,
            "peak page buffer must not exceed action page: {}",
            outcome.peak_remote_page_entries
        );
        assert!(
            outcome.pages_within_limit(),
            "every intent page must be ≤ {MAX_ACTION_PAGE_ITEMS}"
        );
        assert_eq!(outcome.pull_present_count(), SCALE_HOST_PATH_COUNT);
        assert_eq!(outcome.ensure_absent_count(), 0);
        assert_eq!(outcome.ensure_present_count(), 0);
        // Intent pages: ceil(10000 / 512) = 20 pages of 512 + remainder on last page.
        let expected_pages = SCALE_HOST_PATH_COUNT.div_ceil(MAX_ACTION_PAGE_ITEMS);
        assert_eq!(outcome.intent_pages.len(), expected_pages);
        for (idx, page) in outcome.intent_pages.iter().enumerate() {
            let page = page.expect("read intent page");
            assert!(
                page.intents.len() <= MAX_ACTION_PAGE_ITEMS,
                "page {idx} oversized: {}",
                page.intents.len()
            );
            if idx + 1 < expected_pages {
                assert_eq!(page.intents.len(), MAX_ACTION_PAGE_ITEMS);
            } else {
                assert_eq!(
                    page.intents.len(),
                    SCALE_HOST_PATH_COUNT % MAX_ACTION_PAGE_ITEMS
                );
            }
        }
    }

    #[test]
    fn streaming_10k_local_only_first_takeover_pages_and_no_deletes() {
        let local_entries: Vec<_> = (0..SCALE_HOST_PATH_COUNT)
            .map(|i| local_entry(i, 2))
            .collect();
        let local = LocalSnapshot {
            entries: local_entries,
            workspace_generation: None,
        };
        // Empty remote stream (zero pages).
        let empty_stream = std::iter::empty::<Result<Vec<RemotePathEntry>, lomo_core::LomoError>>();
        let outcome = plan_intents_streaming(
            SessionKind::FirstTakeover,
            &local,
            empty_stream,
            SnapshotCompleteness::Complete,
            &BaselineHead::empty(),
            &TombstoneSet::empty(),
        )
        .expect("stream plan");

        assert_eq!(outcome.remote_path_key_count, 0);
        assert_eq!(outcome.peak_remote_page_entries, 0);
        assert!(outcome.pages_within_limit());
        assert_eq!(outcome.ensure_absent_count(), 0);
        assert_eq!(outcome.ensure_present_count(), SCALE_HOST_PATH_COUNT);
        assert_eq!(
            outcome.intent_pages.len(),
            SCALE_HOST_PATH_COUNT.div_ceil(MAX_ACTION_PAGE_ITEMS)
        );
    }

    #[test]
    fn streaming_incomplete_never_emits_ensure_absent_for_missing_baseline() {
        let mut baseline = BaselineHead::empty();
        baseline.fence = Some(SyncIdentityFence {
            workspace_generation: "ab".repeat(32),
            remote_dataset_id: "ds".to_owned(),
            remote_identity_digest: "cd".repeat(32),
        });
        // Baseline tracks a path that does not appear in the remote stream.
        baseline.upsert(&path("memo/missing.md"), &dig(9), "tok-miss".to_owned());
        let local = LocalSnapshot {
            entries: Vec::new(),
            workspace_generation: None,
        };
        // Stream a few other paths so keys exist but missing.md does not.
        let outcome = plan_intents_streaming(
            SessionKind::Incremental,
            &local,
            remote_pages(64, 32, 3),
            SnapshotCompleteness::Incomplete,
            &baseline,
            &TombstoneSet::empty(),
        )
        .expect("stream plan");
        assert_eq!(outcome.ensure_absent_count(), 0);
        assert_eq!(outcome.completeness, SnapshotCompleteness::Incomplete);
    }

    #[test]
    fn streaming_oversized_page_fails_closed() {
        let local = LocalSnapshot {
            entries: Vec::new(),
            workspace_generation: None,
        };
        let oversized: Vec<_> = (0..=MAX_ACTION_PAGE_ITEMS)
            .map(|i| remote_entry(i, 4))
            .collect();
        let oversized_stream = std::iter::once(Ok(oversized));
        let err = plan_intents_streaming(
            SessionKind::Incremental,
            &local,
            oversized_stream,
            SnapshotCompleteness::Complete,
            &BaselineHead::empty(),
            &TombstoneSet::empty(),
        )
        .expect_err("oversized page");
        assert_eq!(error_category(&err), ErrorCategory::ResourceLimit);
        assert_eq!(err.code(), "remote_snapshot_page_too_large");
    }

    #[test]
    fn streaming_over_100k_remote_paths_streams_without_key_ceiling_cliff() {
        let local = LocalSnapshot {
            entries: Vec::new(),
            workspace_generation: None,
        };
        // SQLite temp-table SyncRemoteSeenSession removes the legacy 100k key cliff while
        // keeping every remote and intent page <= MAX_ACTION_PAGE_ITEMS (512).
        let total = 105_000_usize;
        let outcome = plan_intents_streaming(
            SessionKind::Incremental,
            &local,
            remote_pages(total, MAX_ACTION_PAGE_ITEMS, 5),
            SnapshotCompleteness::Complete,
            &BaselineHead::empty(),
            &TombstoneSet::empty(),
        )
        .expect("over 100k keys stream via sync_remote_seen without cliff");
        assert_eq!(outcome.remote_path_key_count, total);
        assert_eq!(outcome.peak_remote_page_entries, MAX_ACTION_PAGE_ITEMS);
        assert!(outcome.pages_within_limit());
        assert_eq!(outcome.pull_present_count(), total);
    }

    #[test]
    fn streaming_duplicate_path_across_pages_fails_closed() {
        let local = LocalSnapshot {
            entries: Vec::new(),
            workspace_generation: None,
        };
        let first_chunk = vec![remote_entry(0, 6)];
        let second_chunk = vec![remote_entry(0, 6)]; // same path again
        let duplicate_stream = [Ok(first_chunk), Ok(second_chunk)].into_iter();
        let err = plan_intents_streaming(
            SessionKind::Incremental,
            &local,
            duplicate_stream,
            SnapshotCompleteness::Complete,
            &BaselineHead::empty(),
            &TombstoneSet::empty(),
        )
        .expect_err("duplicate path");
        assert_eq!(error_category(&err), ErrorCategory::Validation);
        assert_eq!(err.code(), "streaming_remote_duplicate_path");
    }

    #[test]
    fn streaming_complete_with_baseline_may_emit_ensure_absent_paged() {
        // Small scale (not 10k) proving Complete + established baseline + missing remote path
        // still yields EnsureAbsent under streaming (gates, not materialize).
        let mut baseline = BaselineHead::empty();
        baseline.fence = Some(SyncIdentityFence {
            workspace_generation: "ab".repeat(32),
            remote_dataset_id: "ds".to_owned(),
            remote_identity_digest: "cd".repeat(32),
        });
        baseline.upsert(&path("memo/gone.md"), &dig(7), "tok-gone".to_owned());
        let local = LocalSnapshot {
            entries: Vec::new(),
            workspace_generation: None,
        };
        let outcome = plan_intents_streaming(
            SessionKind::Incremental,
            &local,
            remote_pages(0, MAX_ACTION_PAGE_ITEMS, 7),
            SnapshotCompleteness::Complete,
            &baseline,
            &TombstoneSet::empty(),
        )
        .expect("stream plan");
        assert_eq!(outcome.ensure_absent_count(), 1);
        assert!(outcome.pages_within_limit());
    }

    // --- Wave-11: host residual cycle integration (paged port → plan_intents_streaming) ---

    fn fence() -> SyncIdentityFence {
        SyncIdentityFence::from_parts(
            &WorkspaceGenerationId::parse(&"ab".repeat(32)).expect("gen"),
            &RemoteDatasetId::parse("ds").expect("ds"),
            &RemoteIdentityDigest::parse(&"cd".repeat(32)).expect("id"),
        )
    }

    #[test]
    fn streaming_over_100k_local_only_intents_splits_into_512_item_pages() {
        let total = 102_000_usize;
        let local_entries: Vec<_> = (0..total).map(|i| local_entry(i, 6)).collect();
        let local = LocalSnapshot {
            entries: local_entries,
            workspace_generation: None,
        };
        let empty_stream = std::iter::empty::<Result<Vec<RemotePathEntry>, lomo_core::LomoError>>();
        let outcome = plan_intents_streaming(
            SessionKind::FirstTakeover,
            &local,
            empty_stream,
            SnapshotCompleteness::Complete,
            &BaselineHead::empty(),
            &TombstoneSet::empty(),
        )
        .expect("over 100k local intents stream cleanly in 512-item pages");
        assert!(outcome.pages_within_limit());
        assert_eq!(outcome.ensure_present_count(), total);
        assert_eq!(
            outcome.intent_pages.len(),
            total.div_ceil(MAX_ACTION_PAGE_ITEMS)
        );
    }

    #[test]
    fn run_sync_cycle_streaming_consumes_paged_listing_plan_only() {
        // Multi-page remote listing (3 pages × 64) via FakeRemotePort::list_remote_pages.
        // Single-shot snapshot field stays empty (page-bounded; never multi-page materialize).
        let page_size = 64usize;
        let total = page_size * 3;
        let mut pages: Vec<Vec<RemotePathEntry>> = Vec::new();
        let mut start = 0usize;
        while start < total {
            let end = (start + page_size).min(total);
            pages.push((start..end).map(|i| remote_entry(i, 1)).collect());
            start = end;
        }
        let stream =
            RemoteListingStream::from_pages(SnapshotCompleteness::Complete, pages).expect("stream");
        let remote = FakeRemotePort::new(
            // Single-shot snapshot deliberately empty / not multi-page materialize.
            RemoteSnapshot::new(SnapshotCompleteness::Complete, Vec::new()).expect("snap"),
            PublishReceipt {
                path_results: Vec::new(),
            },
            VerifiedRemoteState {
                results: Vec::new(),
            },
        )
        .with_listing_pages(stream);
        let local = LocalSnapshot {
            workspace_generation: None,
            entries: Vec::new(),
        };
        let session =
            SyncSession::new(fence(), SessionKind::Incremental, "stream-cycle").expect("session");
        let result = run_sync_cycle_streaming(
            &session,
            &local,
            &remote,
            BaselineHead::empty(),
            None,
            false,
            None,
        )
        .expect("stream cycle");

        assert_eq!(remote.list_pages_call_count(), 1);
        assert_eq!(remote.publish_call_count(), 0);
        assert_eq!(result.pages_applied, 0);
        assert_eq!(result.plan.remote_path_key_count, total);
        assert!(result.plan.peak_remote_page_entries <= page_size);
        assert!(result.plan.pages_within_limit());
        assert_eq!(result.plan.pull_present_count(), total);
        assert_eq!(result.plan.ensure_absent_count(), 0);
        assert!(!result.baseline_advanced);
        assert!(result.receipt.is_none());
        // First page batch is the first intent page (≤ page action ceiling).
        assert!(result.first_page_batch.intents.len() <= MAX_ACTION_PAGE_ITEMS);
        assert_eq!(
            result.first_page_batch.intents.len(),
            result
                .plan
                .intent_pages
                .first()
                .expect("read first intent page")
                .map_or(0, |p| p.intents.len())
        );
    }

    #[test]
    fn run_sync_cycle_streaming_first_takeover_local_only_no_deletes() {
        let local = LocalSnapshot {
            workspace_generation: None,
            entries: vec![
                LocalPathEntry {
                    path: path("memo/local-a.md"),
                    digest: dig(2),
                },
                LocalPathEntry {
                    path: path("memo/local-b.md"),
                    digest: dig(3),
                },
            ],
        };
        // Empty multi-page stream (zero pages) under FirstTakeover.
        let stream =
            RemoteListingStream::from_pages(SnapshotCompleteness::Complete, Vec::new()).expect("s");
        let remote = FakeRemotePort::new(
            RemoteSnapshot::new(SnapshotCompleteness::Complete, Vec::new()).expect("snap"),
            PublishReceipt {
                path_results: Vec::new(),
            },
            VerifiedRemoteState {
                results: Vec::new(),
            },
        )
        .with_listing_pages(stream);
        let session =
            SyncSession::new(fence(), SessionKind::FirstTakeover, "stream-ft").expect("session");
        let result = run_sync_cycle_streaming(
            &session,
            &local,
            &remote,
            BaselineHead::empty(),
            None,
            false,
            None,
        )
        .expect("stream cycle");
        assert_eq!(result.plan.ensure_absent_count(), 0);
        assert_eq!(result.plan.ensure_present_count(), 2);
        assert_eq!(result.first_page_batch.ensure_absent_count(), 0);
        assert!(!result.baseline_advanced);
        assert_eq!(result.pages_applied, 0);
        assert_eq!(remote.list_pages_call_count(), 1);
    }

    #[test]
    fn run_sync_cycle_streaming_incomplete_never_deletes_missing_baseline() {
        let mut baseline = BaselineHead::empty();
        baseline.fence = Some(fence());
        baseline.upsert(&path("memo/missing.md"), &dig(9), "tok-miss".to_owned());
        let local = LocalSnapshot {
            workspace_generation: None,
            entries: Vec::new(),
        };
        let pages = vec![vec![remote_entry(0, 3), remote_entry(1, 3)]];
        let stream =
            RemoteListingStream::from_pages(SnapshotCompleteness::Incomplete, pages).expect("s");
        let remote = FakeRemotePort::new(
            RemoteSnapshot::new(SnapshotCompleteness::Incomplete, Vec::new()).expect("snap"),
            PublishReceipt {
                path_results: Vec::new(),
            },
            VerifiedRemoteState {
                results: Vec::new(),
            },
        )
        .with_listing_pages(stream);
        let session =
            SyncSession::new(fence(), SessionKind::Incremental, "stream-inc").expect("session");
        let result =
            run_sync_cycle_streaming(&session, &local, &remote, baseline, None, false, None)
                .expect("stream cycle");
        assert_eq!(result.plan.ensure_absent_count(), 0);
        assert_eq!(result.plan.completeness, SnapshotCompleteness::Incomplete);
        assert_eq!(result.first_page_batch.ensure_absent_count(), 0);
        assert_eq!(result.pages_applied, 0);
    }

    #[test]
    fn takeover_establishes_a_verified_same_byte_baseline_on_later_listing_pages() {
        let temp = tempdir().expect("tempdir");
        let paths = SyncPaths::for_control_root(temp.path());
        let later = remote_entry(1, 7);
        let local = LocalSnapshot {
            workspace_generation: None,
            entries: vec![LocalPathEntry {
                path: later.path.clone(),
                digest: dig(7),
            }],
        };
        let stream = RemoteListingStream::from_pages(
            SnapshotCompleteness::Complete,
            vec![vec![remote_entry(0, 1)], vec![later.clone()]],
        )
        .expect("stream");
        let remote = FakeRemotePort::new(
            RemoteSnapshot::new(SnapshotCompleteness::Complete, Vec::new()).expect("snapshot"),
            PublishReceipt {
                path_results: Vec::new(),
            },
            VerifiedRemoteState {
                results: vec![lomo_sync::VerifyStatus::Verified {
                    path: later.path.clone(),
                    digest: dig(7),
                    remote_token: "tok-1".to_owned(),
                }],
            },
        )
        .with_listing_pages(stream);
        let session = SyncSession::new(fence(), SessionKind::FirstTakeover, "later-baseline")
            .expect("session");

        let result = run_sync_cycle_streaming(
            &session,
            &local,
            &remote,
            BaselineHead::empty(),
            Some(&paths),
            true,
            None,
        )
        .expect("streaming takeover");
        assert!(result.baseline_advanced);
        let committed = lomo_sync::read_baseline(&paths).expect("read durable baseline");
        assert!(committed.get(later.path.as_str()).is_some());
        assert_eq!(remote.publish_call_count(), 0);
    }

    // --- Wave-12: multi-page apply residual under run_sync_cycle_streaming ---

    #[test]
    fn run_sync_cycle_streaming_applies_all_intent_pages_in_order() {
        // Local-only EnsurePresent past one action page: 512+64 → 2 intent pages, 2 publishes.
        let total = MAX_ACTION_PAGE_ITEMS + 64;
        let local = LocalSnapshot {
            workspace_generation: None,
            entries: (0..total).map(|i| local_entry(i, 4)).collect(),
        };
        let stream =
            RemoteListingStream::from_pages(SnapshotCompleteness::Complete, Vec::new()).expect("s");

        // Canned receipt/verify cover every path; FakeRemotePort returns the same fixture each publish.
        let path_results: Vec<_> = (0..total)
            .map(|i| {
                (
                    path(&format!("memo/local-{i:05}.md")),
                    lomo_sync::PathPublishStatus::Applied {
                        new_token: format!("tok-{i}"),
                    },
                )
            })
            .collect();
        let verify_results: Vec<_> = (0..total)
            .map(|i| lomo_sync::VerifyStatus::Verified {
                path: path(&format!("memo/local-{i:05}.md")),
                digest: dig(4),
                remote_token: format!("tok-{i}"),
            })
            .collect();
        let remote = FakeRemotePort::new(
            RemoteSnapshot::new(SnapshotCompleteness::Complete, Vec::new()).expect("snap"),
            PublishReceipt { path_results },
            VerifiedRemoteState {
                results: verify_results,
            },
        )
        .with_listing_pages(stream);

        let session =
            SyncSession::new(fence(), SessionKind::FirstTakeover, "stream-apply").expect("session");
        let result = run_sync_cycle_streaming(
            &session,
            &local,
            &remote,
            BaselineHead::empty(),
            None,
            true,
            None,
        )
        .expect("stream apply");

        assert_eq!(result.plan.ensure_present_count(), total);
        assert_eq!(result.plan.ensure_absent_count(), 0);
        let expected_pages = total.div_ceil(MAX_ACTION_PAGE_ITEMS);
        assert_eq!(expected_pages, 2);
        assert_eq!(result.plan.intent_pages.len(), expected_pages);
        let expected_pages_u32 = u32::try_from(expected_pages).expect("page count fits u32");
        assert_eq!(result.pages_applied, expected_pages_u32);
        assert_eq!(remote.publish_call_count(), expected_pages_u32);
        assert_eq!(remote.verify_call_count(), expected_pages_u32);
        assert!(result.baseline_advanced);
        assert!(result.receipt.is_some());
        // Page-scoped honesty: each publish returns only paths in that intent page.
        // Combined receipt is the concatenation of per-page slices (total paths, not canned × pages).
        assert_eq!(
            result.receipt.as_ref().map(|r| r.path_results.len()),
            Some(total)
        );
    }

    #[test]
    fn run_sync_cycle_streaming_stops_apply_after_verify_failure_mid_stream() {
        // Two intent pages (local-only EnsurePresent). Verify fails → stop after first page.
        // page split: put 600 locals so intent pages = 2 (512 + 88).
        let total = MAX_ACTION_PAGE_ITEMS + 88;
        let local = LocalSnapshot {
            workspace_generation: None,
            entries: (0..total).map(|i| local_entry(i, 5)).collect(),
        };
        let stream =
            RemoteListingStream::from_pages(SnapshotCompleteness::Complete, Vec::new()).expect("s");
        let path_results: Vec<_> = (0..total)
            .map(|i| {
                (
                    path(&format!("memo/local-{i:05}.md")),
                    lomo_sync::PathPublishStatus::Applied {
                        new_token: format!("tok-{i}"),
                    },
                )
            })
            .collect();
        // Verify reports Failed for every path → all_verified() false on first page.
        let verify_results: Vec<_> = (0..total)
            .map(|i| lomo_sync::VerifyStatus::Failed {
                path: path(&format!("memo/local-{i:05}.md")),
                code: "verify_failed".to_owned(),
            })
            .collect();
        let remote = FakeRemotePort::new(
            RemoteSnapshot::new(SnapshotCompleteness::Complete, Vec::new()).expect("snap"),
            PublishReceipt { path_results },
            VerifiedRemoteState {
                results: verify_results,
            },
        )
        .with_listing_pages(stream);
        let session =
            SyncSession::new(fence(), SessionKind::FirstTakeover, "stream-stop").expect("session");
        let result = run_sync_cycle_streaming(
            &session,
            &local,
            &remote,
            BaselineHead::empty(),
            None,
            true,
            None,
        )
        .expect("stream apply with verify fail");

        assert_eq!(result.plan.intent_pages.len(), 2);
        // Stops after first page verify failure — no second publish.
        assert_eq!(result.pages_applied, 1);
        assert_eq!(remote.publish_call_count(), 1);
        assert_eq!(remote.verify_call_count(), 1);
        assert!(!result.baseline_advanced);
        // First page verify is page-scoped: only first-page paths appear in verify results.
        let verified = result.verified.as_ref().expect("verified");
        assert_eq!(verified.results.len(), MAX_ACTION_PAGE_ITEMS);
    }

    fn body_digest(bytes: &[u8]) -> ContentDigest {
        ContentDigest::from_bytes(bytes)
    }

    /// Both-modified paths split across two intent pages (`MAX_ACTION_PAGE_ITEMS` + 1).
    fn multi_page_open_conflict_ports() -> (LocalSnapshot, FakeRemotePort, BaselineHead, usize) {
        let local_d = body_digest(b"# local body\n");
        let remote_d = body_digest(b"# remote body\n");
        let baseline_d = body_digest(b"# base body\n");
        let total = MAX_ACTION_PAGE_ITEMS + 1;
        let listing_page = 64usize;
        let local = LocalSnapshot {
            workspace_generation: None,
            entries: (0..total)
                .map(|i| LocalPathEntry {
                    path: path(&format!("memo/c-{i:05}.md")),
                    digest: local_d.clone(),
                })
                .collect(),
        };
        let page_count = total.div_ceil(listing_page);
        let mut pages = Vec::with_capacity(page_count);
        for page_idx in 0..page_count {
            let start = page_idx * listing_page;
            let end = (start + listing_page).min(total);
            let page: Vec<_> = (start..end)
                .map(|i| RemotePathEntry {
                    path: path(&format!("memo/c-{i:05}.md")),
                    digest: RemoteDigestFact::Known(remote_d.clone()),
                    validator: RemoteValidator::Strong(format!("tok-{i}")),
                })
                .collect();
            pages.push(page);
        }
        let stream =
            RemoteListingStream::from_pages(SnapshotCompleteness::Complete, pages).expect("stream");
        let remote = FakeRemotePort::new(
            RemoteSnapshot::new(SnapshotCompleteness::Complete, Vec::new()).expect("snap"),
            PublishReceipt {
                path_results: Vec::new(),
            },
            VerifiedRemoteState {
                results: Vec::new(),
            },
        )
        .with_listing_pages(stream);
        let mut baseline = BaselineHead::empty();
        baseline.fence = Some(fence());
        for i in 0..total {
            baseline.upsert(
                &path(&format!("memo/c-{i:05}.md")),
                &baseline_d,
                format!("base-tok-{i}"),
            );
        }
        (local, remote, baseline, total)
    }

    fn multi_page_conflict_bodies(total: usize) -> ConflictBodySource {
        ConflictBodySource::from_entries((0..total).map(|i| {
            (
                format!("memo/c-{i:05}.md"),
                Some(b"# local body\n".to_vec()),
                Some(b"# remote body\n".to_vec()),
                Some(b"# base body\n".to_vec()),
            )
        }))
    }

    // --- Wave-13: streaming conflict materialize across intent pages (C1) ---

    #[test]
    fn run_sync_cycle_streaming_materializes_open_conflict_across_intent_pages() {
        let (local, remote, baseline, total) = multi_page_open_conflict_ports();
        let temporary = tempdir().expect("temp");
        let paths = SyncPaths::for_control_root(temporary.path());
        paths.ensure_layout().expect("layout");
        let bodies = multi_page_conflict_bodies(total);
        let session = SyncSession::new(fence(), SessionKind::Incremental, "stream-conflict")
            .expect("session");
        let result = run_sync_cycle_streaming(
            &session,
            &local,
            &remote,
            baseline,
            Some(&paths),
            false,
            Some(&bodies),
        )
        .expect("later-page OpenConflict must persist into the durable session");
        assert!(result.plan.intent_pages.len() > 1);
        assert_eq!(result.plan.open_conflict_count(), total);
        let conflict = result
            .conflict_session
            .as_ref()
            .expect("durable conflict session");
        assert_eq!(conflict.open_count(), total);
        let last = format!("memo/c-{:05}.md", total - 1);
        assert!(
            conflict.paths.iter().any(|record| record.path == last),
            "last intent-page path must be in the same session: {last}"
        );
        assert_eq!(
            conflict
                .paths
                .iter()
                .find(|record| record.path == last)
                .expect("last")
                .remote_token
                .as_deref(),
            Some(format!("tok-{}", total - 1).as_str())
        );
    }

    #[test]
    fn run_sync_cycle_streaming_later_page_open_conflict_without_bodies_fails_closed() {
        let (local, remote, baseline, _total) = multi_page_open_conflict_ports();
        let temporary = tempdir().expect("temp");
        let paths = SyncPaths::for_control_root(temporary.path());
        paths.ensure_layout().expect("layout");
        let session =
            SyncSession::new(fence(), SessionKind::Incremental, "stream-hollow").expect("session");
        let err = run_sync_cycle_streaming(
            &session,
            &local,
            &remote,
            baseline,
            Some(&paths),
            false,
            None,
        )
        .expect_err("OpenConflict without bodies must fail closed");
        assert_eq!(err.code(), "conflict_candidate_body_missing");
        assert_eq!(error_category(&err), ErrorCategory::Validation);
    }

    #[test]
    fn run_sync_cycle_streaming_first_page_open_conflict_still_allowed() {
        // Single intent page of OpenConflict stays on the first-page materialize path.
        let local = LocalSnapshot {
            workspace_generation: None,
            entries: vec![LocalPathEntry {
                path: path("memo/only.md"),
                digest: dig(1),
            }],
        };
        let remote_entries = vec![RemotePathEntry {
            path: path("memo/only.md"),
            digest: RemoteDigestFact::Known(dig(2)),
            validator: RemoteValidator::Strong("tok-r".to_owned()),
        }];
        let stream = RemoteListingStream::from_pages(
            SnapshotCompleteness::Complete,
            vec![remote_entries.clone()],
        )
        .expect("stream");
        let remote = FakeRemotePort::new(
            RemoteSnapshot::new(SnapshotCompleteness::Complete, remote_entries).expect("snap"),
            PublishReceipt {
                path_results: Vec::new(),
            },
            VerifiedRemoteState {
                results: Vec::new(),
            },
        )
        .with_listing_pages(stream);
        let mut baseline = BaselineHead::empty();
        baseline.fence = Some(fence());
        baseline.upsert(&path("memo/only.md"), &dig(3), "base-tok".to_owned());
        let session =
            SyncSession::new(fence(), SessionKind::Incremental, "stream-first").expect("session");
        let result =
            run_sync_cycle_streaming(&session, &local, &remote, baseline, None, false, None)
                .expect("first-page open conflict allowed without paths");
        assert_eq!(result.plan.open_conflict_count(), 1);
        assert_eq!(result.plan.intent_pages.len(), 1);
        assert_eq!(result.first_page_batch.open_conflict_count(), 1);
        assert!(result.conflict_session.is_none());
    }

    fn full_apply_remote(total: usize, seed: u8) -> FakeRemotePort {
        let path_results: Vec<_> = (0..total)
            .map(|i| {
                (
                    path(&format!("memo/local-{i:05}.md")),
                    lomo_sync::PathPublishStatus::Applied {
                        new_token: format!("tok-{i}"),
                    },
                )
            })
            .collect();
        let verify_results: Vec<_> = (0..total)
            .map(|i| lomo_sync::VerifyStatus::Verified {
                path: path(&format!("memo/local-{i:05}.md")),
                digest: dig(seed),
                remote_token: format!("tok-{i}"),
            })
            .collect();
        FakeRemotePort::new(
            RemoteSnapshot::new(SnapshotCompleteness::Complete, Vec::new()).expect("snap"),
            PublishReceipt { path_results },
            VerifiedRemoteState {
                results: verify_results,
            },
        )
        .with_listing_pages(
            RemoteListingStream::from_pages(SnapshotCompleteness::Complete, Vec::new())
                .expect("stream"),
        )
    }

    #[test]
    fn run_sync_cycle_streaming_persists_multi_page_apply_to_sync_db_and_reopens() {
        let total = MAX_ACTION_PAGE_ITEMS * 2 + 17;
        let local = LocalSnapshot {
            workspace_generation: None,
            entries: (0..total).map(|i| local_entry(i, 4)).collect(),
        };
        let remote = full_apply_remote(total, 4);
        let temporary = tempdir().expect("temp");
        let paths = SyncPaths::for_control_root(temporary.path());
        paths.ensure_layout().expect("layout");
        let session = SyncSession::new(fence(), SessionKind::FirstTakeover, "durable-multi-page")
            .expect("session");
        let result = run_sync_cycle_streaming(
            &session,
            &local,
            &remote,
            BaselineHead::empty(),
            Some(&paths),
            true,
            None,
        )
        .expect("durable multi-page apply");

        assert_eq!(result.pages_applied, 3);
        assert!(result.baseline_advanced);
        assert_eq!(
            result.baseline_entry_count,
            u32::try_from(total).expect("u32")
        );

        let reopened_baseline = lomo_sync::read_baseline(&paths).expect("reopen baseline");
        assert_eq!(reopened_baseline.entries.len(), total);
        let updated_path = path(&format!("memo/local-{:05}.md", total - 1));
        assert_eq!(
            reopened_baseline
                .get(updated_path.as_str())
                .map(|entry| entry.remote_token.as_str()),
            Some(format!("tok-{}", total - 1).as_str())
        );

        let mut updated_local_entries: Vec<_> = (0..total).map(|i| local_entry(i, 4)).collect();
        updated_local_entries.last_mut().expect("last").digest = dig(9);
        let remote_entries: Vec<_> = (0..total)
            .map(|i| RemotePathEntry {
                path: path(&format!("memo/local-{i:05}.md")),
                digest: RemoteDigestFact::Known(dig(4)),
                validator: RemoteValidator::Strong(format!("tok-{i}")),
            })
            .collect();
        let remote_pages: Vec<Vec<_>> = remote_entries
            .chunks(MAX_ACTION_PAGE_ITEMS)
            .map(<[RemotePathEntry]>::to_vec)
            .collect();
        let remote2 = FakeRemotePort::new(
            RemoteSnapshot::new(SnapshotCompleteness::Complete, Vec::new()).expect("snap"),
            PublishReceipt {
                path_results: vec![(
                    updated_path.clone(),
                    lomo_sync::PathPublishStatus::Applied {
                        new_token: "tok-updated".to_owned(),
                    },
                )],
            },
            VerifiedRemoteState {
                results: vec![lomo_sync::VerifyStatus::Verified {
                    path: updated_path.clone(),
                    digest: dig(9),
                    remote_token: "tok-updated".to_owned(),
                }],
            },
        )
        .with_listing_pages(
            RemoteListingStream::from_pages(SnapshotCompleteness::Complete, remote_pages)
                .expect("stream2"),
        );
        let session2 =
            SyncSession::new(fence(), SessionKind::Incremental, "durable-inc-2").expect("s2");
        let result2 = run_sync_cycle_streaming(
            &session2,
            &LocalSnapshot {
                workspace_generation: None,
                entries: updated_local_entries,
            },
            &remote2,
            reopened_baseline,
            Some(&paths),
            true,
            None,
        )
        .expect("incremental update");
        assert!(result2.baseline_advanced);
        let reloaded2 = lomo_sync::read_baseline(&paths).expect("reload 2");
        assert_eq!(reloaded2.entries.len(), total);
        assert_eq!(
            reloaded2
                .get(updated_path.as_str())
                .map(|entry| entry.remote_token.as_str()),
            Some("tok-updated")
        );
    }
}
