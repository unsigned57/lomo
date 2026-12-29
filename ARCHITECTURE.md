# Architecture

This document defines the immutable architecture and authority model for Lomo. It is deliberately free of migration stages, transient implementation details, and feature-specific workflows.

## Module Authority Matrix

### Applications
- `apps/android`: Android composition root (Compose UI, SAF executor, WorkManager, JNI session adapter).
- `apps/tui` (`lomo-tui`, binary `lomo`): Cross-platform desktop terminal composition root (Linux, macOS, Windows). Owns TEA state, responsive layout, key dispatch, external editor/process spawning, terminal graphics/clipboard/player capability reporting, and per-OS private paths (XDG, `~/Library`, `%APPDATA%`/`%LOCALAPPDATA%`). It injects `lomo-platform-fs` into `lomo-application` and owns lightweight multiline quick capture for new memos. Existing memo editing runs in an external editor. All durable memo writes go through `lomo-application`; the TUI must not write workspace business files itself.

### Kotlin Modules (`apps/android/`)
- `domain`: Platform-neutral contracts, use cases, and pure models. Zero Android, persistence, network, DI, or FFI dependencies.
- `data`: Platform executor and persistence implementations (SAF, Keystore, WorkManager, engine session lifecycle). Sole production consumer of generated `native-bindings`.
- `app`: UI screens, navigation, and state presentation. Business code consumes domain contracts; reusable UI comes from `ui-components`. The composition root packages `data` as a runtime-only dependency, without a compile-time dependency on its implementations. The app manifest owns APK permissions and OS component registrations, including data-owned background receivers and services; these declarative runtime registrations do not create a Kotlin compile dependency. Data activities/application classes remain forbidden in the app manifest. UI/framework dependencies do not confer domain or storage authority.
- `ui-components`: Pure, reusable presentation components without business logic or platform integration.
- `native-bindings`: Generated Kotlin/JNI declarations. Build output only; never committed.
- `quality/detekt-rules`: Custom Detekt architecture and test-style rules enforcing Kotlin boundaries. Ships no product code and holds no domain authority.
- `benchmark`: Standalone Gradle instrumented-test harness (AndroidX Macrobenchmark) measuring the installed debug APK through `just build android benchmark`. Not an Amper module, ships no product code and holds no domain authority.

### Rust Crates (`crates/`)
- `lomo-application`: Sole authority for workspace session orchestration, durable document write transactions, dual-mode retrieval, task aggregation, statistics, daily review, reminder planning, history/trash/archive lifecycle, platform action staging via exchange tokens, operation idempotency journals, private state/cache isolation, and full/incremental query projection rebuilds.
- `lomo-core`: Platform-independent engine runtime, identity, concurrency locks, journals, and execution protocols.
- `lomo-workspace`: Sole authority for Markdown, document rendering/patching, durable memo identity mappings and conflict evidence, trash records, and workspace record codecs. Durable `MemoId` values are independent of source-version `MemoLocator` addresses.
- `lomo-store`: Sole local SQLite, Tantivy, and vector-index persistence owner; never the primary authority for Markdown documents. Owns two distinct storage classes: (1) disposable derived query/search/handle caches (`store.db`, compressed `content.db`, Tantivy search index, opt-in vector generations, `saf_doc_cache`, and media location, geometry, and content-keyed preview caches) rebuildable from workspace facts, and (2) non-Markdown-rebuildable device-private durable databases (`control.db` for memo identity maps, pin/purge/state metadata, and bounded history; `sync.db` for sync baseline, tombstones, and partition state) mutated only through their owning `lomo-application` and `lomo-sync` workflows.
- `lomo-sync` / `lomo-git`: Sole remote synchronization planner (Git, WebDAV, S3) and provider adapters.
- `lomo-archive`: Portable streaming archive format and integrity validation. The application owns workspace reads and restore publication.
- `lomo-lan`: Local network discovery, pairing, trust, and peer-to-peer transfer protocols.
- `lomo-media`: Media identity, lifecycle operations, and content-derived image metadata and thumbnails.
- `lomo-platform-fs`: Host filesystem implementation of the core `PlatformActionExecutor` protocol for desktop targets (Linux, macOS, Windows). Owns root capabilities bound to pinned directory anchors, SHA-256 checked atomic file I/O, process file locks, local file handle transfer, and directory change observation. Per-OS mechanisms live in this crate; its domain evidence contract stays shared. It contains no application, SQLite, UI, or network policy.
- `lomo-native`: Sole business FFI facade and JNI boundary. Converts foreign DTOs onto `lomo-application` and owner crates; it does not own document, projection, or network policy.
- `boltffi-facade` (package `boltffi`): Repository-owned facade over `boltffi_core` controlling macro expansion without enabling codec features.
- `lomo-feasibility`: Corpus extraction, redaction, and offline feasibility analysis tooling. Uses platform-neutral `lomo-core` codecs and the local HTTP fixture for device synchronization probes.
- `lomo-xtask`: Build, packaging, and quality orchestration tooling. Uses `lomo-feasibility`, platform-neutral `lomo-core` codecs and the host WebDriver session for UI snapshots.
- `lomo-pty-harness` owns the headless pseudo-terminal and `vte` screen grid used by `TuiDriver`. Both `just tuitest` and `just bdd --target tui` invoke that driver.
- `lomo-webdriver` owns the host-only W3C session, ADB port forwarding, instrumentation lifetime and XML hierarchy parser shared by Android BDD and `just uishot`. The Android SDK is a runtime prerequisite for device commands.
- `lomo-sync-fixture` serves local WebDAV and S3 protocol fixtures for Core BDD and device performance probes. Bare Git remote preparation belongs to `lomo-feasibility`. None of these helpers participates in production workspace decisions.
- `lomo-bdd`: Black-box behavior-driven acceptance test runner (`cucumber-rs` + pluggable `SystemDriver`) executing `specs/**/*.feature` against top-level public facades (`lomo-application`, `lomo-sync`, `lomo-lan`, `lomo-platform-fs`), real TUI binaries, and real Android APKs. Ships no product code and is forbidden from importing internal crates (`lomo-store`, `lomo-workspace`, `lomo-core`, `lomo-media`, `lomo-archive`, `lomo-git`, `lomo-native`, `lomo-tui`).
- `lomo-architecture-tests`: Repository and cross-language architecture locks.

## Irreducible Architectural Invariants

External library choices and versions are implementation facts, not immutable per-module name
allowlists. [Dependency Selection](quality/dependencies.md#capability-boundaries-qualitydependency-capabilitiestoml)
defines how the shared capability catalogue is maintained. The executable owner policies admit
capabilities within the boundaries below and retain explicit first-party module/path edges.
Selecting a different library does not grant it another module's business authority.

1. **Inward Dependency Direction**: Platform-neutral domain and planning code must not acquire Android, JNI or UI dependencies or take over driver authority. SQLite and remote-provider drivers belong to the storage and synchronization owners above; platform execution belongs to its adapters. JNI is confined to the native facade and Android binding boundary. Generated bindings and native binaries are build outputs, not versioned facts.
2. **Exclusive Domain Authority**: Each domain subsystem has exactly one authoritative owner crate. Derived query/search projections and document-handle caches are disposable and rebuildable from primary facts, whereas durable control and sync databases (`control.db`, `sync.db`) hold device-private state that cannot be reconstructed from Markdown alone and are mutated solely through their owning `lomo-application` and `lomo-sync` workflows.
3. **Core Planning vs Platform Execution**: Durable workspace business rules, transactions and protocols are owned by Rust. Kotlin owns presentation and platform-resource state machines (SAF I/O, OS integration and rendering), without duplicating durable domain rules. The [UDF contract](quality/udf-contract.md) defines the presentation interface.
4. **Strict Boundary Facade**: Cross-language interactions flow strictly through the single native facade (`lomo-native` -> `native-bindings` -> `data`). No component may bypass this boundary.
5. **Linux Host Independence**: The host crate closure (`lomo-application`, `lomo-core`, `lomo-workspace`, `lomo-store`, `lomo-media`, `lomo-platform-fs`, `lomo-tui`, `lomo-architecture-tests`, `lomo-xtask`) must have zero dependencies on Android SDK, NDK, JNI, or Android-specific runtime artifacts. Desktop OS backends remain within their owning adapters. The `host_dependency_closure_is_free_from_android_and_jni` architecture test enforces the Android/JNI exclusion in every verification gate.

## Workspace storage

The selected workspace carries Markdown documents, committed attachments, and recoverable memo
Markdown under `.trash/`. Device-private identity bindings, bounded history, pins, purges,
generation fences, journals, sync control (`control.db`, `sync.db`), media staging, and derived
indexes live in host-supplied private storage rather than inside the shared workspace. Android
supplies app-private control and media staging roots. The TUI supplies its per-OS private control
roots and retains its explicit host `media_dir` staging configuration.

Image locations are observed in bounded platform batches and published in the private projection.
Android resolves visible attachments by path or basename. Lomo rejects ambiguous bare names.
The Rust media owner derives display geometry and thumbnail data from the opened original.
The local store owns the disposable `thumbs/320` and `thumbs/1024` file tiers and their
allocation ledger. The default byte quota is 2 GiB and hosts can set `LOMO_THUMBNAIL_CACHE_BYTES`.
Each tier fits the original aspect ratio without enlarging small images. Catalog v3 marks v2
derivatives stale on upgrade. They stay charged against the quota until demand replaces them
or eviction reclaims them, with stale entries evicted first.

Retired workspace control records are read through the selected workspace capability during the
one-time import, and their original files remain untouched. Device-private
`control.db` and `sync.db` state cannot be rebuilt from Markdown alone and is maintained by its owning
application and sync workflows, while derived projection caches rebuild from workspace facts.
The application owns layout migration and commits its complete journal to `control.db` before
moving user files. The store owns its disposable, disk-backed preflight indexes, and the workspace
owner validates Markdown destination spans before replacement.
Synchronization carries user documents and attachments. Git text and object-media providers
can keep independent private synchronization baselines and conflict state. A full volume backup
also captures a consistent control snapshot in a reserved archive volume. Previously created v2
ZIP backups can still be restored through the session. Complete restore
publishes the restored workspace beside its private control directory.

## Source layout

Kotlin modules use Amper `src/`, `test/` and resource roots without Maven/Java or common package-root
directories; package declarations remain `com.lomo.*`. Test conventions belong to the language
guides. The sole source-layout exception is the pair of Android baseline profile inputs:
`apps/android/app/src/main/baselineProfiles/startup-prof.txt` and
`apps/android/app/src/main/baselineProfiles/generated.txt`. Device collection and validation belong to
[Android performance](quality/e2e-and-perf.md#baseline-and-startup-profiles).
