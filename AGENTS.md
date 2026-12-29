# Lomo Agent Contract

Work from the current tree and preserve existing edits. Code and manifests own implementation facts. Read only the contract needed for the task:

| Task | Contract |
| --- | --- |
| Module authority, boundaries, source layout | [ARCHITECTURE.md](ARCHITECTURE.md) |
| Gates, command protocol, paths, caches, triage | [quality/README.md](quality/README.md) |
| When to add tests, BDD, contracts and baselines | [quality/testing.md](quality/testing.md) |
| Dependencies, replacements, custom infra | [quality/dependencies.md](quality/dependencies.md) |
| ViewModel state, events, paging, markers | [quality/udf-contract.md](quality/udf-contract.md) |
| Android/TUI E2E flows, snapshots, perf, profiles | [quality/e2e-and-perf.md](quality/e2e-and-perf.md) |
| Release signing, validation, release notes | [quality/release.md](quality/release.md) |
| Fixture semantics and characterization goldens | [fixtures/README.md](fixtures/README.md) |

## Project facts & gotchas

- **Build system**: Kotlin modules use **Amper** (`./kotlin`, `module.yaml`, `src/` and `test/` without `src/main/kotlin`); only `apps/android/benchmark` uses Gradle. Orchestration runs through `just` (`lomo-xtask`) with JSON on stdout and logs on stderr — never merge with `2>&1`.
- **Module boundary**: `apps/android/app` consumes `data` at runtime only (never import `com.lomo.data.*`). Durable domain rules belong to Rust crates; Kotlin owns presentation and platform adapters.
- **Generated outputs**: `apps/android/native-bindings/src/` and `apps/android/app/jniLibs/` are generated build outputs — never edit or commit them.
- **Host JVM test limit**: Amper host JVM tests do not load Android `R.*` resources; verify UI/resource wiring via `just uitest` / `just uishot`, never by slicing `internal` helpers out of UI files.
- **Android strings**: always update both `values/strings.xml` and `values-zh-rCN/strings.xml`.
- **Workspace hygiene**: `reports/` is strictly tool-owned (never write handoffs/notes/logs there or into the repo tree). Never redirect `HOME`/`XDG_*`/Cargo/Gradle/Kotlin caches into the repo; put temporary scratch in OS temp or `target/lomo/tmp/<command>/`.

## Common commands

```bash
just bdd                                               # black-box BDD core scenarios (fast)
just bdd --target tui                                  # black-box BDD against real TUI PTY
just dev --scope <owner> --tests-only                  # fast scoped iteration
just dev                                               # full affected worktree verification + Spec-Lock
cargo test -p <crate> --locked --test <target> <case>  # focused Rust behavior test
./kotlin test --include-module=<mod> --include-classes=<fqcn>  # focused Kotlin test
just uitest <feature>  |  just tuitest <feature>       # Android / TUI BDD under specs/
```

## Working rules

- **Autonomy**: an implement/fix request authorizes investigation, reversible local edits, tests, and task-scoped dependency changes — proceed through verification without pausing at a plan. Ask only when missing info affects correctness, irreversible actions, or authority. Publishing, pushing release tags, installing system packages, and destructive actions require explicit authorization.
- **Test selection**. Verify every change. Default to reusing existing tests and direct evidence. Before adding a permanent test, [justify the gap](quality/testing.md#when-to-add-a-test) with the guarantee, missing coverage, regression it catches and independent source of the expected result. Use BDD for product outcomes and contract tests for independent technical invariants. Reserve performance and visual regression tests for explicit long-term targets or approved baselines. Never mirror implementation logic, test private helpers, duplicate coverage or add cases solely for coverage numbers.
- **Spec-first workflow**. When adding or changing a product behavior specification, including a missing regression scenario, draft English Gherkin under `specs/**/*.feature` and obtain user confirmation of a concise Chinese summary before implementation. Reusing scenarios, restoring already specified behavior, or changing appearance or motion alone requires no new scenario or confirmation. See [BDD scope](quality/testing.md#bdd-scope-and-confirmation).
- **Regression safeguards**. During refactors, never modify or delete locked `.feature` scenarios. Only adapt the thin driver in `crates/lomo-bdd` when a public facade changes. Never pass `--allow-spec-change` / `LOMO_ALLOW_SPEC_CHANGE=1` without explicit user authorization in the current request. Keep the [legacy white-box ratchet](fixtures/baselines/legacy-test-ratchet.v1.json) in force.
- **Fix at the owner**: resolve invariant violations at their authoritative owner and delete obsolete code in the same change. Keep a single production path — no compensating fallbacks, compatibility overloads, feature flags, `TODO`/`FIXME`/`STOPSHIP`, placeholders, or `@Suppress`/`#[allow(...)]` waivers.
- **Explicit errors**: model, reject, or propagate invalid state and `Result`/`Throwable` failures (no silent `getOrNull`/`getOrDefault`/Elvis fallbacks). Intentional silent `runCatching` requires `// behavior-contract: silent-result-ok: <reason>`. No first-party Rust `unsafe` without an explicit architecture exception.
- **Honest verification**: follow [quality/testing.md](quality/testing.md) and [quality/README.md#gate-selection-and-evidence](quality/README.md#gate-selection-and-evidence). Report actual scope and results (`--plan` is not execution evidence); a failed required gate is blocked, not green.
