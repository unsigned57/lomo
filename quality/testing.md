# Testing contract

**Verify every change. Default to reusing existing tests.** Choose [evidence for the change](README.md#gate-selection-and-evidence) separately from deciding whether to add a permanent test. Screenshots, recordings, traces, measurements, smoke checks and static checks can establish the result of a particular change without creating a new test or baseline.

## When to add a test

Start with the reported failure or requested outcome. Find the closest [existing journey](../crates/lomo-bdd/src/steps/README.md#finding-a-regression-scenario) or boundary suite and check its assertions and targets. If it already detects the regression, run it. A test that visits the right screen can still miss the defect.

For every proposed permanent test, briefly answer these questions in the change summary or review. Related cases protecting the same guarantee can share one explanation.

1. **Guarantee**. What lasting product outcome or technical constraint is directly affected by this task?
2. **Gap**. Which existing tests did you check, and what failure would they miss?
3. **Regression**. What concrete failure would break the proposed assertion? For a bug fix, check that the original defect fails there. A setup failure proves nothing about the defect.
4. **Independent expectation**. What requirement, format, externally observed fact, mathematical property or agreed baseline establishes the expected result? Could a different correct implementation pass unchanged?

Add a permanent test only when all four answers are clear, the gap is real and the test survives an implementation rewrite. Otherwise use direct verification and report any remaining gap. Choose the smallest case that protects the guarantee. Share examples across modes or targets when the outcome is identical. Add coverage at another layer only for a distinct failure that the first layer cannot detect.

## Permanent test categories

| Category | Admission rule | Where to verify |
| --- | --- | --- |
| Primary · BDD | A user action or business rule has a new, changed or uncovered outcome. | English Gherkin in `specs/**/*.feature` via `crates/lomo-bdd` against the relevant public surface. |
| Primary · Contracts and invariants | An independently defined guarantee needs a technical boundary, such as durable bytes, recovery, security, interoperability, resource limits or layout geometry. | The owning boundary suite, [characterization fixtures](../fixtures/README.md), `workspace_property_fuzz` or `crates/lomo-architecture-tests`. |
| Optional · Performance | An explicit long-term performance objective has a defined metric, reproducible workload and budget or comparison rule. | The relevant [benchmark](e2e-and-perf.md#benchmarks--performance-planes) with comparable environments and samples. |
| Optional · Visual regression | The user or design owner explicitly wants a stable visual result protected over time and has approved a reference image and comparison criteria. | A reproducible comparison with the agreed state, theme, viewport and rendering conditions. A `just uishot` capture alone provides inspection evidence. |

Unit and integration describe test scope. Kotest, Rust test targets and property generators are tools. None grants permission to add a test outside these categories. Keep existing required gates and baselines in force.

### Examples

| Change | Appropriate verification | What would miss the point |
| --- | --- | --- |
| A newly saved photo fails until restart in yearly storage | Check that the saved photo opens **before** restarting. Check the other storage mode with existing coverage where available. | Checking only that a file exists or that reopening works. |
| A gallery layout algorithm changes | Inspect the composition. If geometry lacks coverage, check that every input appears once and tiles stay in bounds without overlap across varied inputs. | Reimplementing the placement algorithm or fixing each tile to today's coordinates. |
| A sheet stutters or a backdrop lacks blur | Run the existing interaction, inspect blur on screen and check motion with animations enabled. Use frame measurements for a performance claim. | Adding a scenario that only checks that the sheet opened or the draft survived dismissal. |

### Reject source-coupled tests

Never generate a test per changed file, function or branch, or add tests solely to increase coverage. Never copy production algorithms into expected values or fakes, assert private helper truth tables, match production source text to infer behavior, verify internal call order, or lock ViewModel, Coordinator or Presenter state sequences. Reject internal SQL query plans and raw TUI buffer coordinates as proxies for product outcomes. Calling a test a contract or moving it to a different directory does not change this rule.

The [legacy white-box ratchet](../fixtures/baselines/legacy-test-ratchet.v1.json) caps test files and cases, public Rust modules and Kotlin test doubles. [Retire coupled tests](#replacing-legacy-tests) as each module changes. The ban on new source-coupled tests applies everywhere, even below a ceiling.

## BDD scope and confirmation

- When a product outcome is new, changes or lacks a regression scenario, apply the [admission rules](#when-to-add-a-test) first. Draft the smallest necessary English scenario and obtain user confirmation of a concise Chinese summary before implementation. Reuse the [step vocabulary](../crates/lomo-bdd/src/steps/README.md) and keep selectors, waits and platform details in the driver.
- When an existing specification already covers the intended outcome, run it and fix the regression directly. Routine appearance, motion, wiring and refactoring changes with unchanged outcomes need no new Gherkin or behavior confirmation. Apply this decision separately to each part of a mixed request.
- Use `@core`, `@tui` and `@android` for the relevant targets. The isolated `crates/lomo-bdd` runner uses cucumber-rs and `SystemDriver`. Automated interactive Android and TUI behavior journeys run exclusively through BDD (`just bdd --target android|tui`, `just uitest`, `just tuitest`). See [device and PTY guidance](e2e-and-perf.md).
- During refactors, preserve locked scenarios unchanged. Only adapt the thin driver when a top-level public facade changes. Never set `--allow-spec-change` or `LOMO_ALLOW_SPEC_CHANGE=1` without explicit user authorization in the current request. Scenario confirmation alone does not authorize a bypass.
- For failure evidence, use the current invocation's summary and the unique directory printed on stderr under `reports/bdd/<target>/`. Its `failure.json` identifies the feature, rule, expanded scenario, line and reason. A failure before workspace initialization may leave only that record. Earlier failures remain available.

## Replacing legacy tests

1. Run the existing test and identify the promise that would survive a rewrite. Keep independent format, recovery, security and platform contracts at their owners.
2. Find or add a [behavior scenario](../crates/lomo-bdd/src/steps/README.md#finding-a-regression-scenario) on the affected surface. Check that a plausible regression fails at the intended assertion. For example, [numbered lists](../specs/memo/list_editing.feature) exercise Enter, undo, redo and further typing. Removing the expected space after the number in a disposable copy should fail even when the number is correct. Keep the locked original intact.
3. Once the replacement passes, remove only the covered tests and test-only access they needed. Lower the affected ceilings in the same change. Run the surviving suite and cite the scenarios that cover the retired behavior.

[Spec-Lock](../crates/lomo-xtask/src/spec_lock.rs) identifies a scenario by file path, enclosing rule and scenario name. It compares effective tags, background and body steps separately, including step types, doc strings, tables and examples. Each outline needs data rows with distinct named columns. A new scenario is validated and listed as an addition until the [comparison base](README.md#gates-and-focused-commands) contains it. For a migration from an uncommitted tree, compare the existing specs with a pre-migration copy as well.

## Verification practice

- **Critical guarantees**. For fixes to durable data, format compatibility, deletion identity, sync, recovery, security, concurrency or resource bounds, reproduce the defect with a failing test at the owning boundary and verify the fix with the same test. Reuse an existing test whenever possible. Report the verification as blocked if required evidence is missing.
- **Consequential behavior**. Exercise the affected journey or boundary, including changes to navigation, date handling, locale, diffing and paging. Apply the [admission rules](#when-to-add-a-test) to uncovered regressions.
- **Routine changes**. Follow the [evidence table](README.md#gate-selection-and-evidence). Amper host JVM tests lack Android `R.*` resources. Verify UI and resource wiring on a device or redroid via `just uitest` or `just uishot`. Keep helpers extracted for lint or complexity limits private. Never widen visibility or add production hooks solely for tests.
- **Independent observations**. Inspect returned values, persisted bytes, reopened state, UI outcomes or typed errors. For example, a second writer on the same workspace can demonstrate stale edit rejection. A fake that implements the same reconciliation rules cannot establish their correctness.
- **Isolation**. Use fake clocks, `runTest`, seeded inputs, barriers, channels and temporary directories (`tempfile::tempdir()`, `Files.createTempDirectory`) with `LOMO_REPORTS_DIR` or `LOMO_GENERATED_ROOT` overrides. Name tests by the scenario and expected outcome. Avoid ceremonial headers and `.contract.md` sidecars.
- **Updating expectations**. Investigate implementation failures first. Update assertions or goldens only for intentional contract changes, factual errors or nondeterminism. Follow the [retirement procedure](#replacing-legacy-tests) before deleting covered legacy tests.
- **Coverage policy**. Kotlin host JVM JaCoCo percentages are **report-only**. The gate requires passing tests, a fresh HTML index and valid XML with execution sessions and nonempty line totals. Measured coverage may be zero. The Rust delivery gate cleans previous workspace coverage, runs the workspace tests with `@core`, then runs `@tui` through the instrumented PTY binary. Both suites require fresh, nonempty execution summaries. The combined report must meet the line floor in `crates/lomo-xtask/src/quality.rs`.

## Kotlin conventions

- **Stack**: Kotest (`FunSpec` / `*FunSpec` base with `InstancePerRoot`), Kotest assertions/property (`checkAll`/`forAll`), MockK (stateless seams/failure injection only), `kotlinx-coroutines-test`, Turbine. Test-style Detekt (`quality/detekt/config/test-style.yml`) enforces stack imports, single `init`/constructor block, no mocked `Dao`/`Repository`/`DataSource`, no relaxed product mocks, no verify-only tests, no `Thread.sleep`, no manual `Dispatchers.setMain`, no `.first()` on ViewModel state/event flows, and no source-string behavior tests.
- For surviving legacy ViewModel suites, reuse `apps/android/app/test/testing/MainDispatcherExtension.kt` for scopes and `StateFlow.value` for settled state.
- **Focused run**: `./kotlin test --include-module=<module> --include-classes=<fqcn>` (add `--platform=jvm` for `domain` iteration).

## Rust conventions

- **Keep Rust tests outside `src/`**. Put contract and invariant tests in `<crate>/tests/` inside `#[cfg(test)] mod tests { ... }`, cross-crate locks in `crates/lomo-architecture-tests/tests/`, and probes/benchmarks in `examples/` or bench targets. Register targets in `Cargo.toml` when `autotests = false`.
- Keep test helpers and fixtures in `[dev-dependencies]`. Group related scenarios into existing targets to avoid extra test binaries. Surface `Result` errors with `?` or `match`. Never use `unsafe`, `#[allow(...)]` or committed binary byte oracles.
- **Focused run**: `cargo test -p <crate> --locked --test <target> <case-filter>` and `cargo test -p <crate> --locked --doc`.
