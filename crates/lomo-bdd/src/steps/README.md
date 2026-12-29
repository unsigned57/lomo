# Lomo behavior vocabulary

Find an existing journey that would fail on the reported regression. If it already covers the outcome, run it. For a [genuine coverage gap](../../../../quality/testing.md#when-to-add-a-test) in product behavior, write the smallest English scenario in [specs](../../../../specs) using existing steps and follow the [confirmation workflow](../../../../quality/testing.md#bdd-scope-and-confirmation) before implementation. Keep locked scenarios intact during refactors.

## Choosing a target

Put `@core`, `@tui` or `@android` on each scenario or its enclosing Feature or Rule. Multiple target tags mean exactly the same scenario runs against each named surface. Additional tags narrow a run. For example, `just bdd --target all --tags '@memo and @labels'` checks content that could be mistaken for a control. A filter that executes no scenarios or no steps fails.

## Finding a regression scenario

Choose the journey that exposes the failure, then check its target tags. A single shared feature can cover several former Android and TUI flows.

| Journey | Starting points | What distinguishes a pass |
| --- | --- | --- |
| Workspace and notes | [Setup](../../../../specs/memo/workspace_setup.feature), [lifecycle](../../../../specs/memo/lifecycle.feature), [pins](../../../../specs/memo/pin_and_markdown.feature), [restart](../../../../specs/memo/persistence.feature) | Reopen the same folder and compare the visible notes with persisted Markdown. |
| Tasks and controls | [Tasks](../../../../specs/memo/tasks.feature), [misleading labels](../../../../specs/memo/content_labels.feature) | A note containing “Pinned” can be unpinned. Toggling the second checkbox must leave the first untouched. |
| Undo and recovery | [Trash](../../../../specs/memo/trash_and_history.feature), [history](../../../../specs/memo/history_restore.feature) | Restore the intended revision, recover it from trash and edit it again. |
| Drafts | [Editor](../../../../specs/memo/editor.feature), [list editing](../../../../specs/memo/list_editing.feature), [location](../../../../specs/memo/location.feature) | Verify exact text after further input, undo and permission denial. |
| Reading and media | [Expansion](../../../../specs/memo/reading.feature), [code](../../../../specs/memo/code_and_multiline.feature), [tables](../../../../specs/memo/table.feature), [attachments](../../../../specs/memo/attachments.feature) | Check the final line, cell contents or selected image. Video import and playback have separate tags. |
| Search and filtering | [Search](../../../../specs/memo/search.feature), [Pinyin](../../../../specs/memo/pinyin_search.feature), [index updates](../../../../specs/memo/search_updates.feature), [tags](../../../../specs/memo/tags_and_filters.feature), [exit paths](../../../../specs/memo/search_navigation.feature) | Check missing and duplicate hits after edits and restart. Exercise both ways back to the feed. |
| Navigation and preferences | [Gestures and filters](../../../../specs/memo/navigation_controls.feature), [screens](../../../../specs/memo/screens_and_review.feature), [statistics](../../../../specs/memo/navigation_and_stats.feature), [settings](../../../../specs/memo/preferences.feature) | Distinguish previewing a gesture or palette from applying it. Check retained settings after reopening. |

## Shared vocabulary

| Intent | Steps to reuse | Evidence |
| --- | --- | --- |
| Set up or reopen | `Given an empty workspace`, `Given a workspace containing memos:`, `When I reopen the workspace` | Each scenario gets its own data. Reopening keeps the workspace and restarts the session or process. |
| Write | `I create a memo "…"`, `I create a multiline memo:`, `I edit the memo "…" to "…"`, `I pin the memo "…"`, `I unpin the memo "…"` | Identify a note by a unique phrase. Use a Gherkin doc string for Markdown with newlines. |
| Find | `I search for "…"`, `I clear the search`, `I filter memos by tag "…"`, `I clear the tag filter` | Check both a hit and a nonmatch, then verify the restored list. |
| Tasks | `I toggle the task "…"`, `the task "…" is open`, `the task "…" is completed` | Identify the task row. Check its sibling, reopen and check the Markdown checkbox. |
| Delete and restore | `I delete the memo "…"`, `the memo "…" is in trash`, `I restore the memo "…" from trash`, `I empty the trash`, `the trash is empty` | Check both surfaces and persistence. |
| Observe | `the memo "…" is visible`, `the memo "…" is not visible`, `the memo "…" is pinned`, `the memo list shows:`, `the workspace markdown contains "…"` | A memo table has one nonempty cell per row, no header. Each observed note must satisfy one unambiguous row. Repeated rows count separately. |

Gherkin removes table padding made of spaces and tabs. Escaped newlines and nonbreaking spaces remain part of a cell. Keep every row the same width, including rows in `Examples`. Put steps that use example placeholders in the scenario body. Cucumber leaves background steps unexpanded.

## Surface-specific steps

- [Daily review](../../../../specs/memo/review_order.feature) places dated notes around local midnight. Use `reviewing "recent" first in "Asia/Shanghai" shows these monthly groups in order:` with one comma-separated group per row. Order between months matters. The driver also compares full pages with forward and backward one-note pages for the same seed.
- Core sync separates [publication and conflict safety](../../../../specs/sync/safe_behavior.feature), [repeated sync](../../../../specs/sync/remote_pull_and_recovery.feature) and [recovery after failure](../../../../specs/sync/failure_recovery.feature). Check remote bytes, delete requests, conflicts and the durable baseline independently.
- [Provider scenarios](../../../../specs/sync/provider_safety.feature) use `a configured local "WebDAV" sync server` or `"S3"`. A scheduled pull must remain retryable until the document lands. For an outage, confirm a request reached the fixture while it was returning HTTP 503. A broken fixture can also produce a connection error.
- [Full-volume restore](../../../../specs/archive/backup_restore.feature) checks notes, pins and task state in a fresh workspace. [Archive compatibility](../../../../specs/archive/compatibility.feature) covers v2 ZIP import, exact attachment bytes and rejection of damaged input.
- [Nearby sharing](../../../../specs/lan/receive.feature) starts at the private receive journal. It exercises decisions, interrupted acknowledgement, retry and workspace-generation checks. Network discovery and pairing have their own protocol suites.
- [Two-device sharing](../../../../specs/lan/nearby_devices.feature) follows discovery, bilateral pairing, a rejected offer, an accepted retry, a reply and a restart. The `@lan_pair` scenario needs two resettable test apps. See the [device instructions](../../../../quality/e2e-and-perf.md#nearby-sharing-on-two-dedicated-devices).
- [List editing](../../../../specs/memo/list_editing.feature) uses one quoted line per table row, including `""` for a blank line. The quotes preserve indentation and trailing spaces. Press Enter on the specified line, then type at the cursor to check where the editor left it.
- [Android interactions](memo/interactions.rs) describe user actions such as `I choose "…"`, `I start a draft "…"`, `the draft reads "…"` and `the screen shows "…"`. Leave Android resource IDs, gestures, permission handling and waits in the driver. Use the [table example](../../../../specs/memo/table.feature) to check readable cells and preserved Markdown at phone and landscape sizes. See [device requirements](../../../../quality/e2e-and-perf.md).

The step registrations in [memo.rs](memo.rs), [sync_archive.rs](sync_archive.rs) and [nearby.rs](sync_archive/nearby.rs) define the accepted wording. Extend a parameter or a table before adding another synonym. Use scenario outlines for provider variants. Preserve an independent oracle, such as reopened data, durable bytes or a visible control, when adapting a driver.
