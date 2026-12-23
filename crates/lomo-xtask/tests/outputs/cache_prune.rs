#[cfg(test)]
mod tests {
    use std::{
        fs,
        path::{Path, PathBuf},
        time::{Duration, SystemTime},
    };

    use anyhow::{Context, Result, bail, ensure};

    const STALE_AGE: Duration = Duration::from_hours(24 * 8);

    #[test]
    fn prune_delegates_cargo_retention_and_preserves_recent_files_and_deliverables() -> Result<()> {
        let temp = tempfile::tempdir()?;
        let fixture = temp.path();
        let target = fixture.join("cargo-target");

        let stale = write(
            &target.join("debug/deps/stale-aaaaaaaaaaaaaaaa.rlib"),
            STALE_AGE,
        )?;
        let fresh = write(
            &target.join("debug/deps/fresh-bbbbbbbbbbbbbbbb.rlib"),
            Duration::ZERO,
        )?;
        let dwp = write(
            &target.join("debug/deps/test-binary-cccccccccccccccc.dwp"),
            Duration::ZERO,
        )?;
        let cross = write(
            &target.join("x86_64-pc-windows-msvc/debug/deps/stale-dddddddddddddddd.rmeta"),
            STALE_AGE,
        )?;
        write(
            &target.join("llvm-cov-target/debug/instrumented.o"),
            Duration::ZERO,
        )?;
        fs::write(
            target.join("llvm-cov-target/CACHEDIR.TAG"),
            "Signature: 8a477f597d28d172789f06886806bc55\n",
        )?;
        let release_output = write(
            &target.join("lomo/artifacts/tui/dist/lomo-0.1.0.tar.gz"),
            STALE_AGE,
        )?;

        let stale_scratch = write(&target.join("lomo/tmp/old/probe.bin"), STALE_AGE)?;
        let fresh_scratch = write(&target.join("lomo/tmp/current/probe.bin"), Duration::ZERO)?;
        let reports = fixture.join("reports");
        let baseline_report = write(
            &reports.join("device-perf-engine-baseline.v2.json"),
            STALE_AGE,
        )?;

        fingerprint(&target.join("debug"), "stale-aaaaaaaaaaaaaaaa", STALE_AGE)?;
        fingerprint(
            &target.join("debug"),
            "fresh-bbbbbbbbbbbbbbbb",
            Duration::ZERO,
        )?;
        fingerprint(
            &target.join("debug"),
            "test-binary-cccccccccccccccc",
            Duration::ZERO,
        )?;
        fingerprint(
            &target.join("x86_64-pc-windows-msvc/debug"),
            "stale-dddddddddddddddd",
            STALE_AGE,
        )?;
        let output = crate::isolated_command(fixture, &target)
            .args(["cache", "prune"])
            .output()
            .context("run lomo-xtask cache prune")?;
        if !output.status.success() {
            bail!(
                "cache prune failed: {}",
                String::from_utf8_lossy(&output.stderr)
            );
        }

        for removed in [&stale, &cross, &stale_scratch] {
            ensure!(!removed.exists(), "{} should be pruned", removed.display());
        }
        ensure!(
            !target.join("llvm-cov-target").exists(),
            "llvm-cov instrumented artifacts should be pruned"
        );
        for kept in [
            &fresh,
            &dwp,
            &release_output,
            &fresh_scratch,
            &baseline_report,
        ] {
            ensure!(kept.exists(), "{} should be kept", kept.display());
        }
        Ok(())
    }

    #[test]
    fn prune_bounds_verification_runs_and_stale_detekt_symbols() -> Result<()> {
        let fixture = tempfile::tempdir()?;
        let reports = fixture.path().join("reports");
        let mut verification_runs = Vec::new();
        for ts in 1_u128..=12 {
            let run_dir = reports.join(format!("verification/{ts}-100"));
            write(&run_dir.join("results.json"), STALE_AGE)?;
            verification_runs.push(run_dir);
        }
        let symbols = reports.join("detekt/symbols");
        let published = symbols.join("index-app.json");
        fs::create_dir_all(&symbols)?;
        fs::write(&published, "[]")?;
        let old = SystemTime::now()
            .checked_sub(STALE_AGE)
            .context("directory timestamp")?;
        fs::File::open(&published)?.set_modified(old)?;
        let writing = write(&symbols.join("app.inflight/first.json"), Duration::ZERO)?;
        let stale_symbols = reports.join("detekt/symbols/app.stale");
        write(&stale_symbols.join("facts.json"), STALE_AGE)?;
        fs::File::open(&stale_symbols)?.set_modified(old)?;

        let output = crate::isolated_command(fixture.path(), &fixture.path().join("target"))
            .args(["cache", "prune"])
            .output()
            .context("run lomo-xtask cache prune")?;
        ensure!(
            output.status.success(),
            "cache prune failed: {}",
            String::from_utf8_lossy(&output.stderr)
        );
        for removed in [
            &stale_symbols,
            verification_runs.first().context("run 1")?,
            verification_runs.get(1).context("run 2")?,
        ] {
            ensure!(!removed.exists(), "{} should be pruned", removed.display());
        }
        for kept in [&published, &writing]
            .into_iter()
            .chain(verification_runs.iter().skip(2))
        {
            ensure!(kept.exists(), "{} should be kept", kept.display());
        }
        Ok(())
    }

    #[test]
    fn prune_refuses_an_active_cargo_profile_without_removing_files() -> Result<()> {
        let fixture = tempfile::tempdir()?;
        let target = fixture.path().join("target");
        let stale = write(
            &target.join("debug/deps/old-aaaaaaaaaaaaaaaa.rlib"),
            STALE_AGE,
        )?;
        fingerprint(&target.join("debug"), "old-aaaaaaaaaaaaaaaa", STALE_AGE)?;
        let lock_path = write(&target.join("debug/.cargo-lock"), STALE_AGE)?;
        let lock = fs::OpenOptions::new()
            .read(true)
            .write(true)
            .open(&lock_path)?;
        lock.lock()?;
        let output = crate::isolated_command(fixture.path(), &target)
            .args(["cache", "prune"])
            .output()?;
        ensure!(
            !output.status.success(),
            "an active compiler must block cleanup"
        );
        ensure!(String::from_utf8(output.stdout)?.contains("Cargo profile is busy"));
        ensure!(
            stale.exists() && lock_path.exists(),
            "failed cleanup must retain build state"
        );
        drop(lock);
        let output = crate::isolated_command(fixture.path(), &target)
            .args(["cache", "prune"])
            .output()?;
        ensure!(
            output.status.success(),
            "cleanup must proceed after the compiler releases its lock: {} {}",
            String::from_utf8_lossy(&output.stdout),
            String::from_utf8_lossy(&output.stderr)
        );
        ensure!(
            !stale.exists() && lock_path.exists(),
            "lock identity must survive cleanup"
        );
        Ok(())
    }

    #[cfg(unix)]
    #[test]
    fn prune_never_follows_scratch_symlinks_into_other_directories() -> Result<()> {
        let fixture = tempfile::tempdir()?;
        let target = fixture.path().join("target");
        let outside = write(&fixture.path().join("unowned/precious.txt"), STALE_AGE)?;
        let scratch = target.join("lomo/tmp");
        fs::create_dir_all(&scratch)?;
        std::os::unix::fs::symlink(
            outside.parent().context("outside parent")?,
            scratch.join("link"),
        )?;
        let output = crate::isolated_command(fixture.path(), &target)
            .args(["cache", "prune"])
            .output()?;
        ensure!(output.status.success());
        ensure!(
            outside.exists(),
            "unowned files must survive symlink traversal attempts"
        );
        Ok(())
    }

    #[test]
    fn prune_evicts_orphaned_hashed_artifacts_and_stale_incremental_dirs() -> Result<()> {
        let fixture = tempfile::tempdir()?;
        let target = fixture.path().join("target");
        fs::create_dir_all(target.join("debug/.fingerprint"))?;
        let orphan_stale = write(
            &target.join("debug/deps/orphan-dddddddddddddddd.rlib"),
            STALE_AGE,
        )?;
        let orphan_fresh = write(
            &target.join("debug/deps/orphan-eeeeeeeeeeeeeeee.rlib"),
            Duration::ZERO,
        )?;
        let stale_incremental = write(
            &target.join("debug/incremental/crate-old/s-1234/dep-graph.bin"),
            STALE_AGE,
        )?;
        let output = crate::isolated_command(fixture.path(), &target)
            .args(["cache", "prune"])
            .output()?;
        ensure!(
            output.status.success(),
            "cache prune failed: {}",
            String::from_utf8_lossy(&output.stderr)
        );
        ensure!(
            !orphan_stale.exists(),
            "stale orphaned hashed artifact must be pruned"
        );
        ensure!(
            orphan_fresh.exists(),
            "fresh orphaned hashed artifact within budget must survive"
        );
        ensure!(
            !stale_incremental.exists(),
            "stale incremental cache directory must be pruned"
        );
        Ok(())
    }

    #[test]
    fn budget_pressure_evicts_linked_binaries_before_reusable_dependencies() -> Result<()> {
        let fixture = tempfile::tempdir()?;
        let target = fixture.path().join("target");
        let profile = target.join("debug");
        let built_first = Duration::from_hours(3);
        fingerprint(&profile, "common-1111111111111111", built_first)?;
        fingerprint(&profile, "suite-2222222222222222", Duration::ZERO)?;
        let library = write_sized(
            &profile.join("deps/libcommon-1111111111111111.rlib"),
            built_first,
            2_000_000,
        )?;
        let program = write_sized(
            &profile.join("deps/suite-2222222222222222"),
            Duration::ZERO,
            2_000_000,
        )?;
        let output = crate::isolated_command(fixture.path(), &target)
            .args(["cache", "prune"])
            .env("LOMO_CARGO_SWEEP_MAX_SIZE", "3MB")
            .output()?;
        ensure!(
            output.status.success(),
            "{}",
            String::from_utf8_lossy(&output.stderr)
        );
        ensure!(
            library.exists(),
            "rebuilding the binary must not rebuild all its dependencies"
        );
        ensure!(!program.exists(), "cache must still fit its budget");
        Ok(())
    }

    #[test]
    fn prune_enforces_size_cap_sweeps_boltffi_and_rotates_kotlin_logs() -> Result<()> {
        let fixture = tempfile::tempdir()?;
        let target = fixture.path().join("target");
        let kotlin_build = fixture.path().join("kotlin-build");

        let oldest = write_sized(
            &target.join("debug/deps/oldest-1111111111111111.rlib"),
            Duration::from_hours(3),
            2 * 1024 * 1024,
        )?;
        let middle = write_sized(
            &target.join("debug/deps/middle-2222222222222222.rlib"),
            Duration::from_hours(2),
            2 * 1024 * 1024,
        )?;
        let newest = write_sized(
            &target.join("debug/deps/newest-3333333333333333.rlib"),
            Duration::ZERO,
            2 * 1024 * 1024,
        )?;
        fingerprint(
            &target.join("debug"),
            "oldest-1111111111111111",
            Duration::from_hours(3),
        )?;
        fingerprint(
            &target.join("debug"),
            "middle-2222222222222222",
            Duration::from_hours(2),
        )?;
        fingerprint(
            &target.join("debug"),
            "newest-3333333333333333",
            Duration::ZERO,
        )?;

        let boltffi = target.join("boltffi-source-records/x86_64-unknown-linux-gnu");
        let boltffi_stale = write(
            &boltffi.join("debug/deps/liblomo_native-aaaaaaaaaaaaaaaa.a"),
            STALE_AGE,
        )?;
        let boltffi_fresh = write(
            &boltffi.join("debug/deps/liblomo_native-bbbbbbbbbbbbbbbb.a"),
            Duration::ZERO,
        )?;
        fingerprint(
            &boltffi.join("debug"),
            "lomo-native-aaaaaaaaaaaaaaaa",
            STALE_AGE,
        )?;
        fingerprint(
            &boltffi.join("debug"),
            "lomo-native-bbbbbbbbbbbbbbbb",
            Duration::ZERO,
        )?;

        let mut kotlin_logs = Vec::new();
        for index in 1_u32..=22 {
            let dir = kotlin_build
                .join("logs")
                .join(format!("amper_2026-11-{index:02}_00-00-00_test"));
            write(&dir.join("amper.log"), Duration::ZERO)?;
            kotlin_logs.push(dir);
        }

        let output = crate::isolated_command(fixture.path(), &target)
            .args(["cache", "prune"])
            .env("LOMO_KOTLIN_BUILD_DIR", &kotlin_build)
            .env("LOMO_CARGO_SWEEP_MAX_SIZE", "5MB")
            .output()
            .context("run lomo-xtask cache prune")?;
        ensure!(
            output.status.success(),
            "cache prune failed: {}",
            String::from_utf8_lossy(&output.stderr)
        );

        ensure!(
            !oldest.exists(),
            "artifact exceeding maxsize must be pruned"
        );
        ensure!(
            middle.exists() && newest.exists(),
            "recent artifacts within maxsize must survive"
        );
        ensure!(
            !boltffi_stale.exists(),
            "stale boltffi-source-records artifact must be pruned"
        );
        ensure!(
            boltffi_fresh.exists(),
            "fresh boltffi-source-records artifact must survive"
        );
        for removed in kotlin_logs.iter().take(2) {
            ensure!(!removed.exists(), "{} should be pruned", removed.display());
        }
        for kept in kotlin_logs.iter().skip(2) {
            ensure!(kept.exists(), "{} should be kept", kept.display());
        }
        Ok(())
    }

    fn fingerprint(profile: &Path, name: &str, age: Duration) -> Result<()> {
        fs::create_dir_all(profile.join("build"))?;
        let path = write(
            &profile.join(".fingerprint").join(name).join("lib-fixture"),
            age,
        )?;
        let accessed = SystemTime::now()
            .checked_sub(age)
            .context("fingerprint atime")?;
        fs::File::options().write(true).open(path)?.set_times(
            fs::FileTimes::new()
                .set_accessed(accessed)
                .set_modified(accessed),
        )?;
        Ok(())
    }

    fn write(path: &Path, age: Duration) -> Result<PathBuf> {
        write_sized(path, age, 4096)
    }

    fn write_sized(path: &Path, age: Duration, len: u64) -> Result<PathBuf> {
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent).with_context(|| format!("create {}", parent.display()))?;
        }
        let file = fs::File::create(path).with_context(|| format!("create {}", path.display()))?;
        file.set_len(len)?;
        let modified = SystemTime::now()
            .checked_sub(age)
            .context("derive fixture mtime")?;
        file.set_times(
            fs::FileTimes::new()
                .set_accessed(modified)
                .set_modified(modified),
        )
        .with_context(|| format!("stamp {}", path.display()))?;
        Ok(path.to_path_buf())
    }
}
