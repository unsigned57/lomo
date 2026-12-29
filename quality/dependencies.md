# Dependency Selection

Read before adding, replacing, or substantially redesigning a reusable technical capability (routine API use or local fixes do not reopen selection).

## Research & decision

- Baseline against standard-library/platform APIs and existing dependencies. Prefer technically advanced, actively maintained libraries and measured local performance over age, familiarity, or popularity; pre-1.0/prerelease versions are eligible if compatible with toolchain, license, security, transitive cost, and prescribed stacks.
- Verify versions, APIs, and issues from registries/official docs/upstream repos (not model memory alone). Report unavailable tools/network as an evidence gap instead of writing custom machinery.
- State a concise **Dependency Decision** before implementing: requirements, candidates/versions (including rejected/deferred), source links, rationale, and local validation plan/gaps.
- Custom infrastructure is allowed only for a proven blocker (missing capability, incompatible target/license, or measured budget failure) — never for "more control", "fewer lines", or speculative speed. Add dependencies at the architectural owner with minimal features and remove displaced code/wrappers/unused deps in the same change (no parallel stacks).

## Capability boundaries (`quality/dependency-capabilities.toml`)

Manifests own concrete versions and features; `dependency-capabilities.toml` classifies every production/build external package once by capability (`portable`, `filesystem`, `database`, `network`, `ui`, `platform`, `ffi`, `dependency-injection`) so `lomo-architecture-tests` enforces module boundaries without per-module allowlists.

- Use exact Cargo package names or unversioned Maven `group:artifact`. Unclassified dependencies fail closed.
- Never misclassify a driver as `portable` to bypass module ownership; genuine authority changes update [ARCHITECTURE.md](../ARCHITECTURE.md) and its tests.
- Pin versions in `Cargo.toml`/`Cargo.lock` or Amper `module.yaml` (no floating `latest`, no duplicate pins, no unrelated bulk upgrades). Validate with `just deps check`.
