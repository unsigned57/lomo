#[cfg(test)]
#[expect(
    clippy::expect_used,
    clippy::too_many_lines,
    clippy::cognitive_complexity,
    reason = "contract tests fail closed with panics on missing facts; matrix is intentionally long"
)]
mod tests {
    use crate::support::{indexed_store, publish_pin, seed_memo};
    use lomo_core::{ErrorCategory, PageSize};
    use lomo_store::{
        MemoFilters, MemoQuery, MemoQueryBoundary, MemoQueryStart, MemoSort, MemoSortField,
        PageCursor, SortDirection, TagSelectionMode,
    };
    use tempfile::tempdir;

    #[test]
    fn memo_images_keep_markdown_order_and_remote_urls() {
        let dir = tempdir().expect("tempdir");
        seed_memo(
            dir.path(),
            "images",
            "![z](images/z.png)\n![remote](https://example.com/photo)\n![a](images/a.png)\n![voice](voice/a.m4a)\n![again](images/z.png)",
            &[],
        );
        let store = indexed_store(dir.path());
        let page = store
            .query_memos(
                &MemoQuery {
                    search_text: None,
                    filters: MemoFilters::default(),
                    sort: MemoSort::default(),
                },
                None,
                PageSize::new(10).expect("page"),
            )
            .expect("images page");
        assert_eq!(
            page.items.first().expect("image memo").image_urls,
            vec!["images/z.png", "https://example.com/photo", "images/a.png",]
        );
    }

    #[test]
    fn filters_and_stats_and_stale_cursor() {
        let dir = tempdir().expect("tempdir");
        seed_memo(
            dir.path(),
            "a",
            "todo item\n- [ ] work\nhttps://example.com",
            &["work"],
        );
        seed_memo(dir.path(), "b", "plain note", &["life"]);
        seed_memo(dir.path(), "c", "another", &["work"]);
        let mut store = indexed_store(dir.path());
        publish_pin(&mut store, "b", "op-pin-b");

        let todo_page = store
            .query_memos(
                &MemoQuery {
                    search_text: None,
                    filters: MemoFilters {
                        has_todo: Some(true),
                        ..MemoFilters::default()
                    },
                    sort: MemoSort::default(),
                },
                None,
                PageSize::new(10).expect("page"),
            )
            .expect("todo filter");
        assert_eq!(todo_page.items.len(), 1);
        assert_eq!(
            todo_page.items.first().map(|m| m.memo_id.as_str()),
            Some("a")
        );

        let tag_page = store
            .query_memos(
                &MemoQuery {
                    search_text: None,
                    filters: MemoFilters {
                        tag: Some("work".into()),
                        ..MemoFilters::default()
                    },
                    sort: MemoSort::default(),
                },
                None,
                PageSize::new(10).expect("page"),
            )
            .expect("tag filter");
        assert_eq!(tag_page.items.len(), 2);

        let pin_page = store
            .query_memos(
                &MemoQuery {
                    search_text: None,
                    filters: MemoFilters {
                        pinned_only: true,
                        ..MemoFilters::default()
                    },
                    sort: MemoSort::default(),
                },
                None,
                PageSize::new(10).expect("page"),
            )
            .expect("pin filter");
        assert_eq!(pin_page.items.len(), 1);
        assert_eq!(
            pin_page.items.first().map(|m| m.memo_id.as_str()),
            Some("b")
        );

        let url_page = store
            .query_memos(
                &MemoQuery {
                    search_text: None,
                    filters: MemoFilters {
                        has_url: Some(true),
                        ..MemoFilters::default()
                    },
                    sort: MemoSort::default(),
                },
                None,
                PageSize::new(10).expect("page"),
            )
            .expect("url filter");
        assert_eq!(url_page.items.len(), 1);

        let stats = store.stats().expect("stats");
        assert_eq!(stats.memo_count, 3);
        assert_eq!(stats.pinned_count, 1);
        let sidebar = store.sidebar_projection().expect("sidebar projection");
        assert_eq!(sidebar.schema_version, 1);
        assert_eq!(sidebar.memo_count, 3);
        assert_eq!(
            sidebar
                .date_counts
                .iter()
                .map(|bucket| bucket.count)
                .sum::<i64>(),
            3
        );

        let page1 = store
            .query_memos(
                &MemoQuery {
                    search_text: None,
                    filters: MemoFilters::default(),
                    sort: MemoSort::default(),
                },
                None,
                PageSize::new(2).expect("page"),
            )
            .expect("page1");
        assert_eq!(page1.items.len(), 2);
        let cursor = page1.next_cursor.expect("next cursor");
        let page2 = store
            .query_memos(
                &MemoQuery {
                    search_text: None,
                    filters: MemoFilters::default(),
                    sort: MemoSort::default(),
                },
                Some(&cursor),
                PageSize::new(2).expect("page"),
            )
            .expect("page2");
        assert_eq!(page2.items.len(), 1);
        let ids: Vec<_> = page1
            .items
            .iter()
            .chain(page2.items.iter())
            .map(|m| m.memo_id.as_str())
            .collect();
        assert_eq!(ids.len(), 3);
        assert_eq!(
            ids.iter().collect::<std::collections::BTreeSet<_>>().len(),
            3
        );

        let err = store
            .query_memos(
                &MemoQuery {
                    search_text: None,
                    filters: MemoFilters {
                        pinned_only: true,
                        ..MemoFilters::default()
                    },
                    sort: MemoSort::default(),
                },
                Some(&cursor),
                PageSize::new(2).expect("page"),
            )
            .expect_err("stale fingerprint");
        assert_eq!(err.category(), ErrorCategory::Validation);
        assert_eq!(err.code(), "stale_cursor");

        publish_pin(&mut store, "c", "op-pin-c-stale");
        let err = store
            .query_memos(
                &MemoQuery {
                    search_text: None,
                    filters: MemoFilters::default(),
                    sort: MemoSort::default(),
                },
                Some(&cursor),
                PageSize::new(2).expect("page"),
            )
            .expect_err("stale revision");
        assert_eq!(err.code(), "stale_cursor");

        let err = PageCursor::decode("not-json").expect_err("bad cursor");
        assert_eq!(err.code(), "invalid_page_cursor");

        // Encode/decode round-trip and tokenizer mismatch fail closed.
        let encoded = cursor.encode().expect("encode");
        let decoded = PageCursor::decode(&encoded).expect("decode");
        assert_eq!(decoded.high_water_revision, cursor.high_water_revision);
        let mut bad_tok = decoded;
        bad_tok.tokenizer_version = 0;
        let err = bad_tok
            .validate_against(&cursor.query_fingerprint, cursor.high_water_revision)
            .expect_err("tokenizer mismatch");
        assert_eq!(err.code(), "stale_cursor");

        let fp = lomo_store::fingerprint_query(
            Some("hello world"),
            "filters",
            lomo_store::TOKENIZER_VERSION,
        );
        assert_ne!(fp, "");
        assert_ne!(fp, cursor.query_fingerprint);
    }

    #[test]
    fn ordering_boundary_excludes_new_rows_ahead_of_captured_head() {
        let dir = tempdir().expect("tempdir");
        seed_memo(dir.path(), "a", "first", &[]);
        seed_memo(dir.path(), "b", "second", &[]);
        let store = indexed_store(dir.path());

        let initial = store
            .query_memos(
                &MemoQuery {
                    search_text: None,
                    filters: MemoFilters::default(),
                    sort: MemoSort::default(),
                },
                None,
                PageSize::new(10).expect("page"),
            )
            .expect("initial page");
        let anchor = initial.items.first().expect("head");
        let boundary = MemoQueryBoundary {
            sort_pinned: anchor.is_pinned,
            sort_primary_ms: anchor.created_at_ms,
            sort_created_at_ms: anchor.created_at_ms,
            sort_memo_id: anchor.memo_id.clone(),
        };
        drop(store);

        seed_memo(dir.path(), "new-head", "new", &[]);
        let mut store = indexed_store(dir.path());
        publish_pin(&mut store, "new-head", "op-pin-new-head");

        let bounded = store
            .query_memos_with_boundary(
                &MemoQuery {
                    search_text: None,
                    filters: MemoFilters::default(),
                    sort: MemoSort::default(),
                },
                Some(&boundary),
                None,
                PageSize::new(10).expect("page"),
            )
            .expect("bounded page");
        assert!(!bounded.items.iter().any(|memo| memo.memo_id == "new-head"));
        assert!(
            bounded
                .items
                .iter()
                .any(|memo| memo.memo_id == anchor.memo_id)
        );
    }

    #[test]
    fn query_and_get_memo_project_tags_and_image_urls() {
        let dir = tempdir().expect("tempdir");
        std::fs::create_dir_all(dir.path().join("images")).expect("images dir");
        std::fs::write(dir.path().join("images/cover.png"), b"x").expect("cover");
        seed_memo(
            dir.path(),
            "img1",
            "see #travel\n\n![cover](images/cover.png)\n",
            &["explicit"],
        );
        let store = indexed_store(dir.path());

        let page = store
            .query_memos(
                &MemoQuery {
                    search_text: None,
                    filters: MemoFilters::default(),
                    sort: MemoSort::default(),
                },
                None,
                PageSize::new(10).expect("page"),
            )
            .expect("query");
        let item = page.items.first().expect("one memo");
        assert!(
            item.tags.iter().any(|t| t == "travel"),
            "content tag missing: {:?}",
            item.tags
        );
        assert!(
            item.tags.iter().any(|t| t == "explicit"),
            "command tag missing: {:?}",
            item.tags
        );
        assert_eq!(item.image_urls, vec!["images/cover.png".to_owned()]);
        assert!(item.has_attachment);

        let snap = store.get_memo("img1").expect("get").expect("present");
        assert!(snap.summary.tags.iter().any(|t| t == "travel"));
        assert_eq!(snap.summary.image_urls, vec!["images/cover.png".to_owned()]);
    }

    #[test]
    fn tag_selection_distinguishes_exact_from_subtree() {
        let dir = tempdir().expect("tempdir");
        seed_memo(dir.path(), "root", "root", &["work"]);
        seed_memo(dir.path(), "child", "child", &["work/project"]);
        seed_memo(dir.path(), "sibling", "sibling", &["workspace"]);
        let store = indexed_store(dir.path());

        let exact = store
            .query_memos(
                &MemoQuery {
                    search_text: None,
                    filters: MemoFilters {
                        tag: Some("work".into()),
                        tag_selection: TagSelectionMode::Exact,
                        ..MemoFilters::default()
                    },
                    sort: MemoSort::default(),
                },
                None,
                PageSize::new(10).expect("page"),
            )
            .expect("exact tag");
        assert_eq!(
            exact
                .items
                .iter()
                .map(|item| item.memo_id.as_str())
                .collect::<Vec<_>>(),
            vec!["root"]
        );

        let subtree = store
            .query_memos(
                &MemoQuery {
                    search_text: None,
                    filters: MemoFilters {
                        tag: Some("work".into()),
                        tag_selection: TagSelectionMode::Subtree,
                        ..MemoFilters::default()
                    },
                    sort: MemoSort::default(),
                },
                None,
                PageSize::new(10).expect("page"),
            )
            .expect("subtree tag");
        let ids = subtree
            .items
            .iter()
            .map(|item| item.memo_id.as_str())
            .collect::<std::collections::BTreeSet<_>>();
        assert_eq!(ids, std::collections::BTreeSet::from(["child", "root"]));
    }

    #[test]
    fn created_and_updated_sort_directions_are_query_and_cursor_identity() {
        let dir = tempdir().expect("tempdir");
        seed_memo(dir.path(), "a", "first", &[]);
        seed_memo(dir.path(), "b", "second", &[]);
        let older = std::time::UNIX_EPOCH + std::time::Duration::from_secs(1_700_000_000);
        let newer = std::time::UNIX_EPOCH + std::time::Duration::from_secs(1_700_000_001);
        std::fs::File::open(dir.path().join("memos/a.md"))
            .expect("open a")
            .set_modified(older)
            .expect("mtime a");
        std::fs::File::open(dir.path().join("memos/b.md"))
            .expect("open b")
            .set_modified(newer)
            .expect("mtime b");
        let store = indexed_store(dir.path());

        let cases = [
            (
                MemoSortField::CreatedAt,
                SortDirection::Ascending,
                vec!["a", "b"],
            ),
            (
                MemoSortField::CreatedAt,
                SortDirection::Descending,
                vec!["b", "a"],
            ),
            (
                MemoSortField::UpdatedAt,
                SortDirection::Ascending,
                vec!["a", "b"],
            ),
            (
                MemoSortField::UpdatedAt,
                SortDirection::Descending,
                vec!["b", "a"],
            ),
        ];
        for (field, direction, expected) in cases {
            let page = store
                .query_memos(
                    &MemoQuery {
                        search_text: None,
                        filters: MemoFilters::default(),
                        sort: MemoSort {
                            field,
                            direction,
                            ..MemoSort::default()
                        },
                    },
                    None,
                    PageSize::new(1).expect("page"),
                )
                .expect("sorted first page");
            assert_eq!(page.items.len(), 1);
            assert_eq!(
                page.items.first().map(|memo| memo.memo_id.as_str()),
                expected.first().copied()
            );
            let cursor = page.next_cursor.expect("second page cursor");
            let second = store
                .query_memos(
                    &MemoQuery {
                        search_text: None,
                        filters: MemoFilters::default(),
                        sort: MemoSort {
                            field,
                            direction,
                            ..MemoSort::default()
                        },
                    },
                    Some(&cursor),
                    PageSize::new(1).expect("page"),
                )
                .expect("sorted second page");
            assert_eq!(
                second.items.first().map(|memo| memo.memo_id.as_str()),
                expected.get(1).copied()
            );

            let opposite = match direction {
                SortDirection::Ascending => SortDirection::Descending,
                SortDirection::Descending => SortDirection::Ascending,
            };
            let error = store
                .query_memos(
                    &MemoQuery {
                        search_text: None,
                        filters: MemoFilters::default(),
                        sort: MemoSort {
                            seed: 0,
                            field,
                            direction: opposite,
                            ..MemoSort::default()
                        },
                    },
                    Some(&cursor),
                    PageSize::new(1).expect("page"),
                )
                .expect_err("cursor must be coupled to sort direction");
            assert_eq!(error.code(), "stale_cursor");
        }
    }

    #[test]
    fn positional_pages_rank_identity_start_and_exclusive_before() {
        let dir = tempdir().expect("tempdir");
        for id in ["m1", "m2", "m3", "m4", "m5"] {
            seed_memo(dir.path(), id, id, &[]);
        }
        let store = indexed_store(dir.path());
        let query = MemoQuery {
            search_text: None,
            filters: MemoFilters::default(),
            sort: MemoSort::default(),
        };
        let page_size = PageSize::new(2).expect("page");
        let ordered: Vec<String> = store
            .query_memos(&query, None, PageSize::new(10).expect("all"))
            .expect("full order")
            .items
            .into_iter()
            .map(|memo| memo.memo_id)
            .collect();
        assert_eq!(ordered.len(), 5);

        let head = store
            .query_memos(&query, None, page_size)
            .expect("head page");
        assert_eq!(head.items.len(), 2);
        assert_eq!(head.items_before, 0);
        assert_eq!(head.items_after, 3);
        assert!(head.prev_cursor.is_none());
        assert!(head.next_cursor.is_some());
        assert_eq!(
            head.items
                .iter()
                .map(|memo| memo.memo_id.as_str())
                .collect::<Vec<_>>(),
            ordered
                .iter()
                .take(2)
                .map(String::as_str)
                .collect::<Vec<_>>()
        );

        let page2 = store
            .query_memos(&query, head.next_cursor.as_ref(), page_size)
            .expect("second page");
        assert_eq!(page2.items_before, 2);
        assert_eq!(page2.items_after, 1);
        assert!(page2.prev_cursor.is_some());
        assert_eq!(
            page2
                .items
                .iter()
                .map(|memo| memo.memo_id.as_str())
                .collect::<Vec<_>>(),
            ordered
                .iter()
                .skip(2)
                .take(2)
                .map(String::as_str)
                .collect::<Vec<_>>()
        );

        let start_id = ordered.get(2).expect("middle identity");
        let from_identity = store
            .query_memos_starting_at(&query, None, MemoQueryStart::AtMemo(start_id), page_size)
            .expect("identity start");
        assert_eq!(
            from_identity
                .items
                .first()
                .map(|memo| memo.memo_id.as_str()),
            Some(start_id.as_str())
        );
        assert_eq!(from_identity.items_before, 2);
        assert_eq!(from_identity.items_after, 1);

        let missing = store
            .query_memos_starting_at(&query, None, MemoQueryStart::AtMemo("missing"), page_size)
            .expect("missing identity");
        assert_eq!(missing.items_before, 0);
        assert_eq!(
            missing.items.first().map(|memo| memo.memo_id.as_str()),
            ordered.first().map(String::as_str)
        );

        let prepended = store
            .query_memos_starting_at(
                &query,
                None,
                MemoQueryStart::Before(page2.prev_cursor.as_ref().expect("prev cursor")),
                page_size,
            )
            .expect("exclusive before");
        assert_eq!(prepended.items_before, 0);
        assert_eq!(
            prepended
                .items
                .iter()
                .map(|memo| memo.memo_id.as_str())
                .collect::<Vec<_>>(),
            ordered
                .iter()
                .take(2)
                .map(String::as_str)
                .collect::<Vec<_>>()
        );
        assert_eq!(
            prepended.items.last().map(|memo| memo.memo_id.as_str()),
            head.items.last().map(|memo| memo.memo_id.as_str())
        );
    }

    #[test]
    fn gallery_page_uses_partial_index_filters_orders_pages_and_fails_closed() {
        let dir = tempdir().expect("tempdir");
        seed_memo(dir.path(), "plain", "just text", &[]);
        seed_memo(dir.path(), "audio", "![voice](voice/clip.m4a)", &[]);
        seed_memo(dir.path(), "g1", "![img](images/g1.png)", &[]);
        seed_memo(dir.path(), "g2", "![img](images/g2.png)", &[]);
        seed_memo(dir.path(), "g3", "![img](images/g3.png)", &[]);
        seed_memo(
            dir.path(),
            "g4",
            "![z](images/z.png)\n![remote](https://cdn.example.com/r.png)\n![a](images/a.png)\n![voice](voice/skip.m4a)",
            &[],
        );
        seed_memo(dir.path(), "trashed-img", "![gone](images/gone.png)", &[]);

        let mut store = indexed_store(dir.path());
        publish_pin(&mut store, "g2", "op-gallery-pin-g2");
        crate::support::publish_trash(&mut store, "trashed-img", "op-gallery-trash");

        let db_path = store.open_info().database_path;
        let explain_conn = rusqlite::Connection::open(&db_path).expect("open explain conn");
        for sql in [
            "SELECT m.memo_id FROM memo m INDEXED BY idx_memo_gallery \
             WHERE m.is_trashed = 0 AND m.has_attachment = 1 AND m.image_urls_json <> '[]' \
             ORDER BY m.is_pinned DESC, m.created_at_ms DESC, m.memo_id DESC LIMIT 21",
            "SELECT m.memo_id FROM memo m INDEXED BY idx_memo_gallery \
             WHERE m.is_trashed = 0 AND m.has_attachment = 1 AND m.image_urls_json <> '[]' \
             AND (m.is_pinned, m.created_at_ms, m.memo_id) < (0, 1000, 'm1') \
             ORDER BY m.is_pinned DESC, m.created_at_ms DESC, m.memo_id DESC LIMIT 21",
            "SELECT m.memo_id FROM memo m INDEXED BY idx_memo_gallery \
             WHERE m.is_trashed = 0 AND m.has_attachment = 1 AND m.image_urls_json <> '[]' \
             AND (m.is_pinned, m.created_at_ms, m.memo_id) > (0, 1000, 'm1') \
             ORDER BY m.is_pinned ASC, m.created_at_ms ASC, m.memo_id ASC LIMIT 21",
            "SELECT EXISTS(SELECT 1 FROM memo m INDEXED BY idx_memo_gallery \
             WHERE m.is_trashed = 0 AND m.has_attachment = 1 AND m.image_urls_json <> '[]' \
             AND (m.is_pinned, m.created_at_ms, m.memo_id) > (0, 1000, 'm1'))",
        ] {
            let mut stmt = explain_conn
                .prepare(&format!("EXPLAIN QUERY PLAN {sql}"))
                .expect("prepare explain");
            let plan = stmt
                .query_map([], |row| row.get::<_, String>(3))
                .expect("query explain")
                .map(|r| r.expect("detail"))
                .collect::<Vec<_>>()
                .join("\n");
            assert!(
                plan.contains("idx_memo_gallery"),
                "expected idx_memo_gallery in plan:\n{plan}"
            );
            assert!(
                !plan.contains("TEMP B-TREE"),
                "unexpected TEMP B-TREE in gallery plan:\n{plan}"
            );
        }
        drop(explain_conn);

        let all = store
            .query_gallery_page(MemoQueryStart::Head, PageSize::new(10).expect("page"))
            .expect("full gallery");
        let [first, second, third, fourth] = all.items.as_slice() else {
            panic!("expected four image rows, got {}", all.items.len());
        };
        assert!(first.is_pinned);
        assert_eq!(first.memo_id, "g2");
        assert!(all.items.iter().all(|row| row.memo_id != "plain"));
        assert!(all.items.iter().all(|row| row.memo_id != "audio"));
        assert!(all.items.iter().all(|row| row.memo_id != "trashed-img"));
        let g4 = all
            .items
            .iter()
            .find(|row| row.memo_id == "g4")
            .expect("g4 present");
        assert_eq!(
            g4.image_urls,
            vec![
                "images/z.png",
                "https://cdn.example.com/r.png",
                "images/a.png"
            ]
        );

        let page1 = store
            .query_gallery_page(MemoQueryStart::Head, PageSize::new(2).expect("p1"))
            .expect("page 1");
        assert!(page1.prev_cursor.is_none());
        let cursor1 = page1.next_cursor.clone().expect("next_cursor on page 1");
        assert_eq!(
            page1
                .items
                .iter()
                .map(|row| row.memo_id.as_str())
                .collect::<Vec<_>>(),
            vec![first.memo_id.as_str(), second.memo_id.as_str()]
        );

        let page2 = store
            .query_gallery_page(
                MemoQueryStart::After(&cursor1),
                PageSize::new(2).expect("p2"),
            )
            .expect("page 2");
        assert!(page2.next_cursor.is_none());
        let cursor2_prev = page2.prev_cursor.clone().expect("prev_cursor on page 2");
        assert_eq!(
            page2
                .items
                .iter()
                .map(|row| row.memo_id.as_str())
                .collect::<Vec<_>>(),
            vec![third.memo_id.as_str(), fourth.memo_id.as_str()]
        );

        let back = store
            .query_gallery_page(
                MemoQueryStart::Before(&cursor2_prev),
                PageSize::new(2).expect("back"),
            )
            .expect("back page");
        assert!(back.prev_cursor.is_none());
        assert!(back.next_cursor.is_some());
        assert_eq!(
            back.items
                .iter()
                .map(|row| row.memo_id.as_str())
                .collect::<Vec<_>>(),
            vec![first.memo_id.as_str(), second.memo_id.as_str()]
        );

        let anchored = store
            .query_gallery_page(
                MemoQueryStart::AtMemo(&second.memo_id),
                PageSize::new(2).expect("anchor"),
            )
            .expect("anchored");
        assert!(anchored.prev_cursor.is_some());
        assert!(anchored.next_cursor.is_some());
        assert_eq!(
            anchored
                .items
                .iter()
                .map(|row| row.memo_id.as_str())
                .collect::<Vec<_>>(),
            vec![second.memo_id.as_str(), third.memo_id.as_str()]
        );

        let fallback = store
            .query_gallery_page(
                MemoQueryStart::AtMemo("plain"),
                PageSize::new(2).expect("fallback"),
            )
            .expect("filtered anchor falls back to head");
        assert!(fallback.prev_cursor.is_none());
        assert_eq!(
            fallback
                .items
                .iter()
                .map(|row| row.memo_id.as_str())
                .collect::<Vec<_>>(),
            vec![first.memo_id.as_str(), second.memo_id.as_str()]
        );

        let pool = lomo_store::StoreReaderPool::new(
            dir.path().to_owned(),
            lomo_store::ReaderPoolOptions::new(2, std::time::Duration::ZERO).expect("pool opts"),
        );
        let reader_lease = pool.checkout().expect("checkout reader");
        let reader_page = reader_lease
            .reader()
            .expect("reader")
            .query_gallery_page(MemoQueryStart::Head, PageSize::new(4).expect("rp"))
            .expect("reader gallery");
        assert_eq!(
            reader_page
                .items
                .iter()
                .map(|row| row.memo_id.as_str())
                .collect::<Vec<_>>(),
            [first, second, third, fourth].map(|row| row.memo_id.as_str())
        );
        drop(reader_lease);

        publish_pin(&mut store, "g3", "op-gallery-pin-g3");
        let stale = store
            .query_gallery_page(
                MemoQueryStart::After(&cursor1),
                PageSize::new(2).expect("stale"),
            )
            .expect_err("mutation must stale gallery cursor");
        assert_eq!(stale.code(), "stale_cursor");
        drop(store);

        let corrupt_conn = rusqlite::Connection::open(&db_path).expect("corrupt conn");
        corrupt_conn
            .execute(
                "UPDATE memo SET image_urls_json = '{not-json' WHERE memo_id = 'g4'",
                [],
            )
            .expect("corrupt row");
        drop(corrupt_conn);

        let reopened = lomo_store::Store::open(dir.path()).expect("reopen");
        let err = reopened
            .query_gallery_page(MemoQueryStart::Head, PageSize::new(10).expect("corrupt"))
            .expect_err("corrupt image_urls_json must fail closed");
        assert_eq!(err.category(), ErrorCategory::Corruption);
        assert_eq!(err.code(), "invalid_image_urls_projection");
    }

    #[test]
    fn gallery_page_resolves_unique_bare_basename_geometry_and_skips_ambiguous_ones() {
        let dir = tempdir().expect("tempdir");
        seed_memo(dir.path(), "unique-bare", "![](solo.jpg)", &[]);
        seed_memo(dir.path(), "ambiguous-bare", "![](dup.jpg)", &[]);
        seed_memo(dir.path(), "root-collision", "![](root.jpg)", &[]);
        seed_memo(dir.path(), "qualified", "![](images/2026-04/dup.jpg)", &[]);

        let store = indexed_store(dir.path());
        let db_path = store.open_info().database_path;
        let conn = rusqlite::Connection::open(&db_path).expect("seed media tables");
        conn.execute(
            "INSERT INTO media_location_scan(id, active_scan) VALUES (1, 'scan-1')
             ON CONFLICT(id) DO UPDATE SET active_scan = excluded.active_scan",
            [],
        )
        .expect("set active scan");
        for (rel, base, loc, w, h) in [
            ("root.jpg", "root.jpg", "content://tree/root", 100, 200),
            (
                "media/root.jpg",
                "root.jpg",
                "content://tree/nested",
                200,
                300,
            ),
            (
                "images/2026-05/solo.jpg",
                "solo.jpg",
                "content://tree/solo",
                1600i64,
                1200i64,
            ),
            (
                "images/2026-04/dup.jpg",
                "dup.jpg",
                "content://tree/dup-a",
                800i64,
                600i64,
            ),
            (
                "images/2026-05/dup.jpg",
                "dup.jpg",
                "content://tree/dup-b",
                900i64,
                700i64,
            ),
        ] {
            conn.execute(
                "INSERT INTO media_location(scan, relative_path, basename, location) VALUES ('scan-1', ?1, ?2, ?3)",
                rusqlite::params![rel, base, loc],
            )
            .expect("insert location");
            conn.execute(
                "INSERT INTO media_index(source_key, size_bytes, source_stamp, content_blake3, width, height, orientation, thumbhash)
                 VALUES (?1, 1024, 'stamp', ?1, ?2, ?3, 1, ?4)",
                rusqlite::params![loc, w, h, vec![1u8, 2, 3, 4, 5]],
            )
            .expect("insert media_index");
        }
        conn.execute(
            "INSERT INTO media_index(source_key, size_bytes, source_stamp, content_blake3, width, height, orientation, thumbhash)
             VALUES ('dup.jpg', 1024, 'old', 'stale', 240, 360, 1, X'01020304')",
            [],
        )
        .expect("cache predating duplicate filenames");
        drop(conn);

        let reader = lomo_store::StoreReader::open(dir.path()).expect("reader");
        let page = reader
            .query_gallery_grid_page(
                MemoQueryStart::Head,
                PageSize::new(10).expect("page"),
                &jiff::tz::TimeZone::UTC,
            )
            .expect("gallery page");
        let unique = page
            .items
            .iter()
            .find(|item| item.memo_id == "unique-bare")
            .expect("unique-bare");
        let geom = unique
            .primary_image_geometry
            .as_ref()
            .expect("unique bare basename should resolve geometry");
        assert_eq!(geom.source_key, "content://tree/solo");
        assert_eq!((geom.width, geom.height), (1600, 1200));

        let qualified = page
            .items
            .iter()
            .find(|item| item.memo_id == "qualified")
            .and_then(|item| item.primary_image_geometry.as_ref())
            .expect("explicit path selects the named file");
        assert_eq!(qualified.source_key, "content://tree/dup-a");
        for id in ["root-collision", "ambiguous-bare"] {
            let row = page
                .items
                .iter()
                .find(|item| item.memo_id == id)
                .expect("row");
            assert!(row.primary_image_geometry.is_none(), "ambiguous {id}");
        }
    }
}
