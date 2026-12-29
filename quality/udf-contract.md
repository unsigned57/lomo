# UDF Contract

Defines Kotlin presentation state, event, and CAS boundaries. Read when changing ViewModels, UI events, paging presentation, or `// behavior-contract:` markers.

## Ownership and interface rules

1. **Authority**: Rust owns durable business rules, write transactions, and projections. Kotlin owns screen session state, input drafts, scroll position, and platform resource lifecycles. Write capability stays inside its owner.
2. **Screen ViewModel vs session facade**: a screen ViewModel holds at most one `StateFlow<XxxState>` state machine (or delegates a dependency-owned state) with exhaustive sealed-state handling. A platform session facade only relays platform lifecycles (recording, update, discovery) and holds no screen business state; remove `session-facade-ok` if it starts holding screen state.
3. **Derived & shared flows**: derive secondary business flows from their owning state, share long-lived UI upstreams with `appWhileSubscribed()`, and pass Paging flows through `cachedIn(scope)`. Flow derivations must be pure projections (mutations happen in sink-terminated subscriptions).
4. **No leaked mutability**: never expose `MutableStateFlow`/`MutableSharedFlow` outside the owner (applies to ViewModels, plain state holders, repositories, and facades). Payloads reaching the UI must be immutable snapshots (prefer explicit read-only types). ViewModel mutable `var` is reserved for `Job` cancellation handles.
5. **One-shot UI events**: use the single existing `PendingUiEvent<T>` + `UiEventQueueCoordinator<T>` (acknowledged by id); no parallel `Channel`/`MutableSharedFlow` effect stream or bare `StateFlow<Event>`. Durable commands still rely on Rust idempotent operation IDs for crash safety.
6. **Actions**: use lambda-typed `val handler`; never add a parallel `onIntent` forwarding layer. Delete old entries in the same refactor.
7. **CAS edit baseline**: edit submissions must take their CAS baseline from the edit session and never re-read the latest version before saving. Verify stale edits, deletes, task toggles, restores (including reverting to original text), and operation-ID retries via a second writer and reopened workspace.
8. **Mount coherence**: engine-session mount views (readiness, location, authority, freshness) publish from one `WorkspaceMount` source. Recovery may retain a projection for reads while write admission waits for verification.

## Keeping asynchronous results aligned with the screen

- [Search](../apps/android/app/src/feature/search/SearchViewModel.kt) keeps the query being typed separate from the query that produced the visible rows. During refresh, keep highlights aligned with those rows. Only the active request may publish a completion. Clear the old highlight when the query is cleared or workspace authority changes.
- [Editor transformations](../apps/android/app/src/feature/memo/MemoEditorInputTransformation.kt) may use parsed ranges only while the source text still matches. Check the same condition before [removing a reminder](../apps/android/app/src/feature/memo/MemoEditorController.kt). Exercise the case where the user [continues typing after inserting a reminder](../specs/memo/editor.feature).

## Bounded `// behavior-contract:` markers

Detekt enforces the UDF rules; exceptions require an adjacent comment `// behavior-contract: <marker>: <non-empty domain reason>` (never "historical" or "temporary") backed by behavior tests:

| Detekt rule | Allowed marker(s) |
| --- | --- |
| `NoMutableFlowExposure` | none |
| `ViewModelSingleStateFlow` | `session-facade-ok` |
| `NoEventInStateFlow` | `state-event-ok` |
| `NoMultipleEffectChannels` | `multiple-channels-ok` |
| `NoUnboundedFlowSharing` | `unbounded-flow-ok`, `lazy-flow-ok`, `eager-flow-ok` |
| `PagingDataCachedIn` | `uncached-paging-ok` (private intermediate values only) |
| `NoWriteOnlyStateFlow` | `write-only-flow-ok` |
| `NoCollaboratorDefaultArg` | `collaborator-default-ok` |
| `NoMutableStatePayload` / `NoInferredMutableStatePayload` | `mutable-payload-ok` |
| `NoWriteInFlowDerivation` | `derivation-write-ok` |

Static analysis cannot prove cross-file timing, cancellation, or retry semantics; prove those with observable behavior tests ([testing.md](testing.md)).
