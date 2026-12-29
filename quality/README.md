# Quality Contract

## Command protocol

Run commands from the repo root. `just` / `just commands` emits the catalog from `lomo-xtask`. Every xtask command writes one JSON object to stdout (`schema_version`, `command`, `status: succeeded|failed`, `data`, and on failure `error.message` + `error.causes`). Progress/diagnostics go to stderr; never merge with `2>&1`. Missing/malformed stdout JSON is incomplete, never success. Exit `0` does not promote `--plan`, diagnostics, or scoped runs into full integration evidence.

Task statuses: `Passed`, `Failed`, `Cancelled`, `NotScheduled`. `report_path` records one run's evidence (not a success cache). Failure cancels queued tasks and names the first failed task; zero-test runs in a required test task, input drift, and missing outputs fail closed.

The TUI suite includes wall-clock rendering budgets. In a mixed verification plan it waits for scheduled JVM checks and builds. Nextest isolates the timing cases from sibling Rust tests. Other Rust packages can still run concurrently with JVM work.

## Gate selection and evidence

Use this table to decide what to run and what evidence to report. Reuse existing tests by default. Apply the [test admission rules](testing.md#when-to-add-a-test) separately before adding a permanent case, benchmark or visual baseline.

| Changed surface | Required evidence |
| --- | --- |
| Read-only review | Findings and inspected evidence; run tests only to establish a finding |
| Prose / docs | Verify content, local links, referenced paths/commands, `git diff --check` |
| Routine UI / wiring / copy | Check the affected state directly with resource parity, a snapshot or a compile/smoke check as appropriate |
| Motion or performance | Inspect motion with animations enabled. Support performance claims with comparable measurements from the affected workload. See [device guidance](e2e-and-perf.md#device-and-evidence-requirements) |
| Critical guarantee or consequential behavior | Run the smallest relevant journey or contract suite at the owner. For critical fixes, [reproduce and verify](testing.md#verification-practice). Widen for other affected behavior |
| Test cleanup | Surviving owning suite and cited covering scenarios |
| Broad module refactor | Affected suites + static checks, or `just dev` (`--scope <owner>` when isolated) |
| Native, FFI, lock, or packaging | Regenerate and validate affected generated/packaged surface |
| Dependency manifests | `just deps check` (+ [dependencies.md](dependencies.md) for additions/replacements) |
| Verification graph / toolchain | `just check` + applicable generated/pack evidence |
| Shared-branch merge / delivery | Green GitHub `quality` aggregation for the commit, or local `just ci` when CI is unavailable |

For user-facing changes, also run the [affected Android or TUI flow](e2e-and-perf.md) against the updated app before delivery. If a flow only reaches the screen, inspect the actual visual or performance issue separately. [BDD confirmation](testing.md#bdd-scope-and-confirmation) applies when adding or changing a product behavior specification.

### Gates and focused commands

- `pre-commit` / `just fmt [staged|all|check]`: Rust + Kotlin formatting.
- `just dev [--scope <owner>] [--tests-only]` verifies affected worktree owners, including untracked and deleted files. Specify `--scope` once for a single owner. Repeating it fails because a later selection could silently exclude an earlier one. Omit the option for all affected owners and check `complete_worktree` and `excluded_owners`. Kotlin-only test edits skip product analysis. The `domain` and `ui-components` tests skip native binding generation. The `data` tests prepare host JNI via `bindings --jvm-test` and reuse it while inputs match.
- `just _preflight` (pre-push): policy contracts, string parity, affected formatting (not test evidence).
- `just bdd` runs Core by default. Use `--target tui|android|all`, `--feature specs/…` and `--tags '@memo and @labels'` for other surfaces or filtered runs. Check the emitted target, executed scenario and step counts, and Android `unavailable_tags`. [Steps and examples](../crates/lomo-bdd/src/steps/README.md) describe the vocabulary.
- [Spec-Lock](testing.md#replacing-legacy-tests) compares worktree scenarios against `HEAD`. Push verification checks committed changes against the remote base. Full verification uses the CI event base (`LOMO_CI_SPEC_BASE`) or the origin default branch. A plan lists tasks without enforcing the lock.
- Standalone BDD runs write summaries under `reports/bdd/<target>/runs/`. The verification graph checks `bdd-core.json` and `bdd-tui.json` for scheduled targets. In either case, require a successful command and a fresh summary matching the target with `failed: false`, positive `passed_scenarios` and positive `passed_steps`. See [rerunning interrupted scenarios](e2e-and-perf.md#rerunning-interrupted-scenarios) for partial results.
- `just check`: Spec-Lock, Core and TUI BDD, quick contracts, Rust fmt/Clippy/nextest/rustdoc/machete, architecture + FFI contract, dev bindings, Kotlin format, Detekt light+full, test style, Android Lint, shell contracts, host Kotlin tests, baseline profile syntax/receipt.
- `just ci`: `check` + doctests, property fuzz, `cargo-deny`, Rust/Kotlin coverage, 4-ABI release native, packaged Kotlin build, APK/ELF/dependency checks.
- Focused Rust: `cargo test -p <crate> --locked --test <target> <filter>`, `cargo clippy -p <crate> --all-targets --locked -- -D warnings`.
- Focused Kotlin: `./kotlin test --include-module=<module> --include-classes=<fqcn>` (add `--platform=jvm` for `domain` iteration; omit for full host targets).

## Canonical build inputs

Never duplicate version pins; read from authoritative files:

| Input | Source |
| --- | --- |
| Rust channel / MSRV | `rust-toolchain.toml` + `Cargo.toml` (bump via `just rust-toolchain-bump`) |
| JDK, Kotlin, Android SDKs, app version | `apps/android/app/module.yaml` (checked by `just kotlin-toolchain-check`) |
| Cargo tools & BoltFFI CLI | `quality/tools.toml` (`just bootstrap`) |
| Dependencies & capability map | Manifests/lockfiles + `quality/dependency-capabilities.toml` |
| NDK, native API, ABIs, profiles | `crates/lomo-xtask/src/workspace.rs`, `native.rs` |
| Rust / Kotlin coverage policy | `RUST_COVERAGE_MINIMUM` in `crates/lomo-xtask/src/quality.rs` applies to the combined workspace, Core BDD and instrumented TUI run. `quality/scripts/kotlin_coverage_check.sh` reports the percentage and blocks failed tests or invalid reports |
| Detekt, Android Lint, Rust deny | `quality/detekt/config/`, `quality/android/lint.xml`, `quality/rust/deny.toml` |

`just native` and `just build android debug|release` default to `arm64` (`all` builds 4 ABIs). No production dual stack, compatibility alias, or UniFFI fallback is permitted.

## Static policy limits

- Rust denies warnings, `unsafe_code`, unused `must_use`, and workspace Clippy lints; `lomo-architecture-tests` checks Cargo metadata, Amper scopes, capability boundaries, host/JNI isolation, and Rust syntax (including untracked files).
- Kotlin runs Detekt `light` + `full` (type-resolved), test-style Detekt, and Android Lint against the runtime closure without widening `app`'s compile classpath.
- Static checks cannot prove crypto nonces/AAD, crash ordering, TOCTOU, lock-held IO, or memory budgets; prove those with behavior tests. `// behavior-contract: <id>: <reason>` markers require a declared rule ID and real domain reason: the authoritative marker vocabulary lives in `apps/android/quality/detekt-rules/src/` and `crates/lomo-architecture-tests/tests/policy/` (enforced by `behavior_contract_markers_are_declared_and_reasoned`; UDF-specific markers are summarized in [udf-contract.md](udf-contract.md)).

## Directory layout, generated outputs, and cache retention

- Source roots: `apps/android/` (`app`, `data`, `domain`, `ui-components`, `native-bindings`, `benchmark`, `uitest` redroid container, `quality/detekt-rules`), `apps/tui/`, `crates/`, `fixtures/`, `specs/`, `quality/`, `docs/` (releases & product assets only), `.github/`, `.githooks/`.
- Generated/ignored build outputs: `target/cargo/` (`CARGO_TARGET_DIR`), `target/lomo/{artifacts,build,corpora,tmp}/` (`LOMO_GENERATED_ROOT`), `apps/android/app/jniLibs/`, `apps/android/native-bindings/src/`. Standard user caches (`CARGO_HOME`, `GRADLE_USER_HOME`, `XDG_*`, Kotlin CLI cache) are always reused.
- Tools own `reports/` (`LOMO_REPORTS_DIR`, gitignored, preserved by `just cache clean`). Outputs include `verification/`, `bdd/{core,tui,android}/`, `android-uisnap/`, `detekt/`, `detekt-test-style/`, `android-lint/`, `jacoco/`, `android-benchmark/`, `android-device-perf/`, `device-perf-engine-baseline.v2.json` and `feasibility/`.
- Cache pruning (`just cache prune`, auto-run before `just build android|tui`, bounds defined in `crates/lomo-xtask/src/cache.rs`): acquires Cargo profile `.cargo-lock` files before pruning (stops on contention, never unlinks locks), enforces age and per-profile size caps on Cargo artifacts and temp scratch/report retention, and preserves `artifacts/`, `corpora/`, baselines, SDKs, and global caches. Direct `cargo`/`./kotlin` bypasses pruning.
- On failure: inspect stdout JSON `error` and the first failed task log in `logs`. Distinguish task regressions from unrelated dirty worktree state and fix at the owner.
