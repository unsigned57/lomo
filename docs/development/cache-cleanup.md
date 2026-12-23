# Build cache cleanup decision

The cleanup hook lives in `lomo-xtask` (`just cache prune`). `just build android` and
`just build tui` run `prune` automatically before compiling; `reports/` lives at the repository root
outside disposable build output and is preserved by `just cache clean`.

## Dependency decision

Requirement: trim stale Cargo artifacts while preserving recent dependency builds, packages, and
reports, without racing an active compiler. Researched 2026-11-09 under pinned Rust; no product
dependency added.

| Candidate | Decision |
| --- | --- |
| [`cargo clean`](https://doc.rust-lang.org/cargo/commands/cargo-clean.html) | Used for disposable `llvm-cov-target` coverage trees and explicit full clean (`just cache clean`). |
| Built-in fingerprint pruner (`lomo-xtask/src/cache.rs`) | Selected: enforces both the 7-day staleness window and per-profile hard size ceilings (20GB `target/cargo`, 2GB `boltffi-source-records`) in a single filesystem pass, including orphaned hashed artifacts and `incremental/` caches, with zero external tool dependency. |
| `cargo-sweep 0.8.0` | Replaced: upstream marks itself unmaintained and its `--maxsize` mode does not isolate profiles cleanly. |
| `cargo-clean-all` | Rejected: deletes whole project target trees rather than trimming aged artifacts inside an active workspace. |
| `cargo-reclaim 0.6.1` | Deferred: active-process detection treats the enclosing `cargo run -p lomo-xtask` process as active and skips pruning. |

## Enforcement and retention

Verification rotates Kotlin logs. A plan that uses Cargo also checks for oversized Cargo outputs.
Kotlin-only iterations leave the Rust dependency cache intact. Under size pressure, pruning first
reclaims linked executables and then other artifacts, oldest first within each group. The seven-day
expiry and profile locks apply to both groups.

- **Locking and error handling**: acquires every Cargo profile `.cargo-lock` under `target/cargo`
  before pruning (never unlinks locks) and stops on contention without deleting files.
- **Scratch and report bounds**: `prune` removes files under `target/lomo/tmp/` unmodified for 7 days
  (without following directory symlinks), keeps only the newest 10 `reports/verification/` runs, and
  removes temporary analysis directories older than 7 days under `reports/detekt/symbols/`.
- **Preserved state**: recent builds, deliverables under `target/lomo/artifacts/`, corpora,
  `device-perf-engine-baseline.v2.json`, installed SDKs, and caller global caches stay untouched.
- Direct `cargo build` and `./kotlin` invocations bypass xtask and do not run `prune`.
