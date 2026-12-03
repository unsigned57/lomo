use std::{
    collections::BTreeMap,
    fs,
    path::{Path, PathBuf},
    time::{Duration, SystemTime},
};

use anyhow::{Context, Result, bail, ensure};
use serde_json::{Value, json};

use crate::{util::remove_if_exists, workspace::Workspace};

/// Project scratch files are disposable after a week without modification. Cargo artifact
/// retention is delegated to cargo-sweep, which enforces both a 7-day staleness window and a
/// hard size ceiling so rapid dependency/feature churn cannot exhaust the disk.
const STALE_SCRATCH_AGE: Duration = Duration::from_hours(24 * 7);
const CARGO_SWEEP_MAX_AGE_DAYS: &str = "7";
const CARGO_TARGET_MAX_SIZE: &str = "20GB";
const BOLTFFI_TARGET_MAX_SIZE: &str = "2GB";
const KOTLIN_LOG_RETAINED_RUNS: usize = 20;
const AUTO_PRUNE_CARGO_TRIGGER_BYTES: u64 = 25 * 1024 * 1024 * 1024;
const AUTO_PRUNE_BOLTFFI_TRIGGER_BYTES: u64 = 3 * 1024 * 1024 * 1024;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum CacheMode {
    Audit,
    Paths,
    Prune,
    Clean,
}

pub fn run_cache(workspace: &Workspace, mode: CacheMode) -> Result<Value> {
    match mode {
        CacheMode::Audit => audit(workspace),
        CacheMode::Paths => Ok(paths(workspace)),
        CacheMode::Prune => prune(workspace),
        CacheMode::Clean => clean(workspace),
    }
}

pub fn parse_mode(value: &str) -> Result<CacheMode> {
    match value {
        "audit" => Ok(CacheMode::Audit),
        "paths" => Ok(CacheMode::Paths),
        "prune" => Ok(CacheMode::Prune),
        "clean" => Ok(CacheMode::Clean),
        _ => bail!("cache mode must be `audit`, `paths`, `prune`, or `clean`, found `{value}`"),
    }
}

fn paths(workspace: &Workspace) -> Value {
    let lomo_output = workspace.lomo_output_dir();
    let artifacts = workspace.artifacts_dir();
    let apk_debug = workspace.apk_output_dir("debug");
    let apk_release = workspace.apk_output_dir("release");
    let tui_dist = workspace.tui_dist_dir();
    let build_state = workspace.build_state_dir();
    let reports = workspace.reports_dir();
    let corpora = workspace.corpora_dir();
    let paths: BTreeMap<_, _> = [
        ("home", &workspace.kotlin_home),
        ("xdg_cache", &workspace.kotlin_cache),
        ("xdg_data", &workspace.kotlin_data),
        ("xdg_config", &workspace.kotlin_config),
        ("android_user_home", &workspace.android_home),
        ("kotlin_cli_cache", &workspace.kotlin_cli_cache),
        ("gradle_user_home", &workspace.gradle_home),
        ("cargo_home", &workspace.cargo_home),
        ("cargo_target", &workspace.rust_target),
        ("lomo_output", &lomo_output),
        ("artifacts", &artifacts),
        ("android_apk_debug", &apk_debug),
        ("android_apk_release", &apk_release),
        ("tui_dist", &tui_dist),
        ("build_state", &build_state),
        ("reports", &reports),
        ("corpora", &corpora),
        ("cargo_tools", &workspace.tool_root),
        ("kotlin_build", &workspace.kotlin_build),
    ]
    .into_iter()
    .collect();
    json!({"paths": paths})
}

fn audit(workspace: &Workspace) -> Result<Value> {
    let mut entries = Vec::new();
    for path in [
        workspace.rust_target(),
        workspace.artifacts_dir(),
        workspace.build_state_dir(),
        workspace.reports_dir(),
        workspace.corpora_dir(),
        workspace.lomo_output_dir().join("tmp"),
        workspace.root.join("apps/android/app/jniLibs"),
        workspace.root.join("apps/android/native-bindings/src"),
        // Surface divergent module-local outputs so they cannot shadow the shared build.
        workspace.root.join("apps/android/.kotlin"),
        workspace.root.join("apps/android/build"),
        workspace.root.join("apps/android/target"),
        workspace.root.join("apps/android/data/build"),
        workspace.root.join("apps/android/benchmark/.gradle"),
        workspace.root.join("crates/lomo-native/target"),
    ] {
        if path.try_exists()? {
            entries
                .push(json!({"path": path, "state": "present", "bytes": directory_size(&path)?}));
        } else {
            entries.push(json!({"path": path, "state": "absent"}));
        }
    }
    Ok(json!({"entries": entries}))
}

pub fn prune(workspace: &Workspace) -> Result<Value> {
    let target = &workspace.rust_target;
    crate::tools::ensure_pinned_tool(workspace, "cargo-sweep")?;
    let lomo_output = workspace.lomo_output_dir();
    let _cargo_locks = lock_cargo_profiles(target, &lomo_output)?;
    let removed_instrumented = clean_instrumented_target(workspace, target)?;
    let sweep_log = run_cargo_sweep(workspace, target, &["--time", CARGO_SWEEP_MAX_AGE_DAYS])?;
    let boltffi_target = target.join("boltffi-source-records");
    let boltffi_max_bytes = parse_byte_size(&sweep_size_limit(
        "LOMO_BOLTFFI_SWEEP_MAX_SIZE",
        BOLTFFI_TARGET_MAX_SIZE,
    )?)?;
    let freed_boltffi_bytes = if boltffi_target.try_exists()? {
        prune_cargo_to_budget(&boltffi_target, &lomo_output, boltffi_max_bytes)?
    } else {
        0
    };
    let cargo_max_bytes = parse_byte_size(&sweep_size_limit(
        "LOMO_CARGO_SWEEP_MAX_SIZE",
        CARGO_TARGET_MAX_SIZE,
    )?)?;
    let freed_budget_bytes = prune_cargo_to_budget(target, &lomo_output, cargo_max_bytes)?;
    let Some(cutoff) = SystemTime::now().checked_sub(STALE_SCRATCH_AGE) else {
        bail!("system clock predates the stale-artifact cutoff");
    };
    let scratch = lomo_output.join("tmp");
    let (removed, freed) = prune_stale_scratch(&scratch, cutoff)?;
    let reports_dir = workspace.reports_dir();
    let removed_verification_runs =
        crate::verification::prune_verification_reports(&reports_dir, None)?;
    let removed_detekt_symbol_dirs = prune_stale_detekt_symbols(&reports_dir)?;
    let removed_kotlin_log_dirs = prune_stale_kotlin_logs(&workspace.kotlin_build)?;
    crate::util::emit_stderr(format_args!(
        "xtask: prune freed {freed_budget_bytes} cargo budget bytes ({freed_boltffi_bytes} boltffi bytes), removed {removed} scratch files ({freed} bytes), {removed_verification_runs} old verification runs, {removed_detekt_symbol_dirs} stale detekt symbol dirs, and {removed_kotlin_log_dirs} old kotlin log dirs"
    ));
    Ok(json!({
        "target": target,
        "cargo_sweep": sweep_log,
        "freed_cargo_budget_bytes": freed_budget_bytes,
        "freed_boltffi_budget_bytes": freed_boltffi_bytes,
        "scratch": scratch,
        "removed_scratch_files": removed,
        "freed_scratch_bytes": freed,
        "removed_instrumented_directory": removed_instrumented,
        "removed_verification_runs": removed_verification_runs,
        "removed_detekt_symbol_dirs": removed_detekt_symbol_dirs,
        "removed_kotlin_log_dirs": removed_kotlin_log_dirs,
    }))
}

/// Keeps verification runs (`just check`, `just dev`, `just ci`) bounded without slowing down
/// small incremental loops: always rotates Amper logs, and invokes full `prune` once Cargo
/// artifacts cross the soft trigger budget. Lock contention is logged rather than failing a
/// completed verification run.
pub fn prune_after_verification(workspace: &Workspace) {
    if let Err(error) = prune_stale_kotlin_logs(&workspace.kotlin_build) {
        crate::util::emit_stderr(format_args!(
            "xtask: skipped kotlin log rotation after verification: {error}"
        ));
    }
    let cargo_over =
        directory_exceeds_bytes(&workspace.rust_target, AUTO_PRUNE_CARGO_TRIGGER_BYTES)
            .unwrap_or(false);
    let boltffi_over = directory_exceeds_bytes(
        &workspace.rust_target.join("boltffi-source-records"),
        AUTO_PRUNE_BOLTFFI_TRIGGER_BYTES,
    )
    .unwrap_or(false);
    if !cargo_over && !boltffi_over {
        return;
    }
    crate::util::emit_stderr(format_args!(
        "xtask: cargo target exceeded auto-prune threshold; running bounded cache prune"
    ));
    if let Err(error) = prune(workspace) {
        crate::util::emit_stderr(format_args!(
            "xtask: deferred post-verification cache prune: {error}"
        ));
    }
}

fn clean_instrumented_target(workspace: &Workspace, target: &Path) -> Result<bool> {
    let instrumented = target.join("llvm-cov-target");
    let removed_instrumented = instrumented.try_exists()?;
    if removed_instrumented {
        crate::util::emit_stderr(format_args!("xtask: removing {}", instrumented.display()));
        let mut clean = crate::util::cargo(workspace);
        clean.args(["clean", "--target-dir"]).arg(&instrumented);
        crate::util::run(&mut clean)?;
    }
    Ok(removed_instrumented)
}

fn sweep_size_limit(env_key: &str, default: &str) -> Result<String> {
    match std::env::var(env_key) {
        Ok(value) => {
            let trimmed = value.trim();
            if trimmed.is_empty() {
                Ok(default.to_owned())
            } else {
                Ok(trimmed.to_owned())
            }
        }
        Err(std::env::VarError::NotPresent) => Ok(default.to_owned()),
        Err(std::env::VarError::NotUnicode(_)) => {
            bail!("{env_key} must be valid UTF-8")
        }
    }
}

fn parse_byte_size(raw: &str) -> Result<u64> {
    const SUFFIXES: [(&str, u64); 7] = [
        ("GIB", 1024 * 1024 * 1024),
        ("GB", 1024 * 1024 * 1024),
        ("MIB", 1024 * 1024),
        ("MB", 1024 * 1024),
        ("KIB", 1024),
        ("KB", 1024),
        ("B", 1),
    ];
    let normalized = raw.trim().to_ascii_uppercase();
    let (digits, multiplier) = SUFFIXES
        .iter()
        .find_map(|(suffix, factor)| normalized.strip_suffix(suffix).map(|p| (p, *factor)))
        .unwrap_or((normalized.as_str(), 1));
    let count = digits
        .trim()
        .parse::<u64>()
        .with_context(|| format!("invalid byte size `{raw}`"))?;
    count
        .checked_mul(multiplier)
        .with_context(|| format!("byte size overflow for `{raw}`"))
}

struct FingerprintBucket {
    latest: SystemTime,
    bytes: u64,
    paths: Vec<PathBuf>,
}

/// Enforces a hard byte ceiling across every Cargo profile under `root` by evicting the oldest
/// fingerprint hashes first. Unlike `cargo-sweep 0.8 --maxsize`, this tracks hashes per profile
/// so fresh cross-target or `BoltFFI` artifacts are never evicted by another profile's hash set.
fn prune_cargo_to_budget(root: &Path, lomo_output: &Path, max_bytes: u64) -> Result<u64> {
    if !root.try_exists()? || !directory_exceeds_bytes(root, max_bytes)? {
        return Ok(0);
    }
    let profiles = discover_cargo_profiles(root, lomo_output)?;
    let mut total_bytes = 0_u64;
    let mut buckets = Vec::new();
    for profile in profiles {
        let (profile_bytes, mut profile_buckets) = collect_profile_buckets(&profile)?;
        total_bytes = total_bytes.saturating_add(profile_bytes);
        buckets.append(&mut profile_buckets);
    }
    if total_bytes <= max_bytes {
        return Ok(0);
    }
    buckets.sort_by_key(|bucket| bucket.latest);
    let mut freed = 0_u64;
    for bucket in buckets {
        if total_bytes.saturating_sub(freed) <= max_bytes {
            break;
        }
        remove_bucket_paths(&bucket.paths)?;
        freed = freed.saturating_add(bucket.bytes);
    }
    Ok(freed)
}

fn discover_cargo_profiles(root: &Path, lomo_output: &Path) -> Result<Vec<PathBuf>> {
    let mut profiles = Vec::new();
    let mut pending = vec![root.to_path_buf()];
    let llvm_cov = root.join("llvm-cov-target");
    while let Some(directory) = pending.pop() {
        let entries = match fs::read_dir(&directory) {
            Ok(entries) => entries,
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => continue,
            Err(error) => {
                return Err(error).with_context(|| format!("read {}", directory.display()));
            }
        };
        if directory.join(".fingerprint").is_dir() {
            profiles.push(directory);
            continue;
        }
        for entry in entries {
            let path = entry?.path();
            let metadata =
                fs::symlink_metadata(&path).with_context(|| format!("stat {}", path.display()))?;
            if metadata.is_dir() && path != lomo_output && path != llvm_cov {
                pending.push(path);
            }
        }
    }
    Ok(profiles)
}

fn collect_profile_buckets(profile: &Path) -> Result<(u64, Vec<FingerprintBucket>)> {
    let mut by_hash: BTreeMap<String, FingerprintBucket> = BTreeMap::new();
    let mut total_bytes = 0_u64;
    let fp_dir = profile.join(".fingerprint");
    for entry in fs::read_dir(&fp_dir).with_context(|| format!("read {}", fp_dir.display()))? {
        let path = entry?.path();
        let Some(hash) = extract_cargo_hash(&path) else {
            continue;
        };
        let (bytes, latest) = entry_size_and_latest(&path)?;
        total_bytes = total_bytes.saturating_add(bytes);
        let bucket = by_hash.entry(hash).or_insert_with(|| FingerprintBucket {
            latest,
            bytes: 0,
            paths: Vec::new(),
        });
        if latest > bucket.latest {
            bucket.latest = latest;
        }
        bucket.bytes = bucket.bytes.saturating_add(bytes);
        bucket.paths.push(path);
    }
    for subdir in ["deps", "examples", "build"] {
        total_bytes = total_bytes.saturating_add(attach_profile_artifacts(
            &profile.join(subdir),
            &mut by_hash,
        )?);
    }
    Ok((total_bytes, by_hash.into_values().collect()))
}

fn attach_profile_artifacts(
    dir: &Path,
    by_hash: &mut BTreeMap<String, FingerprintBucket>,
) -> Result<u64> {
    let entries = match fs::read_dir(dir) {
        Ok(entries) => entries,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(0),
        Err(error) => return Err(error).with_context(|| format!("read {}", dir.display())),
    };
    let mut total_bytes = 0_u64;
    for entry in entries {
        let path = entry?.path();
        let (bytes, _) = entry_size_and_latest(&path)?;
        total_bytes = total_bytes.saturating_add(bytes);
        if let Some(hash) = extract_cargo_hash(&path)
            && let Some(bucket) = by_hash.get_mut(&hash)
        {
            bucket.bytes = bucket.bytes.saturating_add(bytes);
            bucket.paths.push(path);
        }
    }
    Ok(total_bytes)
}

fn extract_cargo_hash(path: &Path) -> Option<String> {
    let file_name = path.file_name()?.to_str()?;
    let stem = file_name.split('.').next()?;
    let (_, suffix) = stem.rsplit_once('-')?;
    if suffix.len() == 16 && suffix.bytes().all(|byte| byte.is_ascii_hexdigit()) {
        Some(suffix.to_owned())
    } else {
        None
    }
}

fn entry_size_and_latest(path: &Path) -> Result<(u64, SystemTime)> {
    let metadata =
        fs::symlink_metadata(path).with_context(|| format!("stat {}", path.display()))?;
    let mut latest = newest_timestamp(&metadata);
    if metadata.is_file() {
        return Ok((metadata.len(), latest));
    }
    if !metadata.is_dir() {
        return Ok((0, latest));
    }
    let mut total = 0_u64;
    let mut pending = vec![path.to_path_buf()];
    while let Some(directory) = pending.pop() {
        for entry in
            fs::read_dir(&directory).with_context(|| format!("read {}", directory.display()))?
        {
            let child = entry?.path();
            let child_meta = fs::symlink_metadata(&child)
                .with_context(|| format!("stat {}", child.display()))?;
            let child_ts = newest_timestamp(&child_meta);
            if child_ts > latest {
                latest = child_ts;
            }
            if child_meta.is_dir() {
                pending.push(child);
            } else if child_meta.is_file() {
                total = total.saturating_add(child_meta.len());
            }
        }
    }
    Ok((total, latest))
}

fn newest_timestamp(metadata: &fs::Metadata) -> SystemTime {
    let modified = metadata.modified().unwrap_or(SystemTime::UNIX_EPOCH);
    let accessed = metadata.accessed().unwrap_or(SystemTime::UNIX_EPOCH);
    modified.max(accessed)
}

fn remove_bucket_paths(paths: &[PathBuf]) -> Result<()> {
    for path in paths {
        let metadata = match fs::symlink_metadata(path) {
            Ok(metadata) => metadata,
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => continue,
            Err(error) => return Err(error).with_context(|| format!("stat {}", path.display())),
        };
        if metadata.is_dir() {
            fs::remove_dir_all(path).with_context(|| format!("remove {}", path.display()))?;
        } else if metadata.is_file() {
            fs::remove_file(path).with_context(|| format!("remove {}", path.display()))?;
        }
    }
    Ok(())
}

fn run_cargo_sweep(workspace: &Workspace, target_dir: &Path, args: &[&str]) -> Result<String> {
    let mut sweep = crate::util::repository_command(
        workspace,
        workspace
            .tool_bin()
            .join(format!("cargo-sweep{}", std::env::consts::EXE_SUFFIX)),
    );
    sweep
        .arg("sweep")
        .args(args)
        .arg(&workspace.root)
        .env("CARGO_TARGET_DIR", target_dir);
    let output = crate::util::output(&mut sweep)?;
    let sweep_log = String::from_utf8(output.stdout).context("cargo-sweep output is not UTF-8")?;
    crate::util::emit_stderr(format_args!("{sweep_log}"));
    // cargo-sweep 0.8 reports per-target failures with [ERROR] but can still exit zero.
    ensure!(
        !sweep_log
            .lines()
            .any(|line| line.starts_with("[ERROR]") || line.starts_with("[WARN] Failed to remove:")),
        "cargo-sweep reported a cleanup failure"
    );
    Ok(sweep_log)
}

fn prune_stale_kotlin_logs(kotlin_build: &Path) -> Result<u64> {
    let logs_dir = kotlin_build.join("logs");
    let entries = match fs::read_dir(&logs_dir) {
        Ok(entries) => entries,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(0),
        Err(error) => {
            return Err(error).with_context(|| format!("failed to read {}", logs_dir.display()));
        }
    };
    let mut runs: Vec<(String, PathBuf)> = Vec::new();
    for entry in entries {
        let path = entry?.path();
        let metadata = fs::symlink_metadata(&path)
            .with_context(|| format!("failed to stat {}", path.display()))?;
        if !metadata.is_dir() {
            continue;
        }
        if let Some(name) = path.file_name().and_then(|name| name.to_str())
            && name.starts_with("amper_")
        {
            runs.push((name.to_owned(), path));
        }
    }
    runs.sort_by(|(left, _), (right, _)| right.cmp(left));
    let mut removed = 0_u64;
    for (_, path) in runs.into_iter().skip(KOTLIN_LOG_RETAINED_RUNS) {
        fs::remove_dir_all(&path)
            .with_context(|| format!("failed to remove {}", path.display()))?;
        removed += 1;
    }
    Ok(removed)
}

fn directory_exceeds_bytes(root: &Path, limit: u64) -> Result<bool> {
    if !root.try_exists()? {
        return Ok(false);
    }
    let mut total = 0_u64;
    let mut pending = vec![root.to_path_buf()];
    while let Some(directory) = pending.pop() {
        let entries = match fs::read_dir(&directory) {
            Ok(entries) => entries,
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => continue,
            Err(error) => return Err(error.into()),
        };
        for entry in entries {
            let path = entry?.path();
            let metadata = match fs::symlink_metadata(&path) {
                Ok(metadata) => metadata,
                Err(error) if error.kind() == std::io::ErrorKind::NotFound => continue,
                Err(error) => return Err(error.into()),
            };
            if metadata.is_dir() {
                pending.push(path);
            } else if metadata.is_file() {
                total = total.saturating_add(metadata.len());
                if total > limit {
                    return Ok(true);
                }
            }
        }
    }
    Ok(false)
}

fn prune_stale_scratch(scratch: &Path, cutoff: SystemTime) -> Result<(u64, u64)> {
    let mut removed = 0_u64;
    let mut freed = 0_u64;
    let mut pending = vec![scratch.to_path_buf()];
    while let Some(directory) = pending.pop() {
        let entries = match fs::read_dir(&directory) {
            Ok(entries) => entries,
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => continue,
            Err(error) => {
                return Err(error)
                    .with_context(|| format!("failed to read {}", directory.display()));
            }
        };
        for entry in entries {
            let path = entry?.path();
            let metadata = fs::symlink_metadata(&path)
                .with_context(|| format!("failed to stat {}", path.display()))?;
            if metadata.is_dir() {
                pending.push(path);
                continue;
            }
            let stale = metadata
                .modified()
                .with_context(|| format!("read mtime {}", path.display()))?
                < cutoff;
            if stale {
                freed = freed.saturating_add(metadata.len());
                removed += 1;
                fs::remove_file(&path)
                    .with_context(|| format!("failed to remove {}", path.display()))?;
            }
        }
    }
    Ok((removed, freed))
}

fn prune_stale_detekt_symbols(reports_dir: &Path) -> Result<u64> {
    let symbols_dir = reports_dir.join("detekt/symbols");
    let entries = match fs::read_dir(&symbols_dir) {
        Ok(entries) => entries,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(0),
        Err(error) => {
            return Err(error).with_context(|| format!("failed to read {}", symbols_dir.display()));
        }
    };
    let mut active_dirs = std::collections::BTreeSet::new();
    let mut candidates = Vec::new();
    for entry in entries {
        let path = entry?.path();
        let metadata = fs::symlink_metadata(&path)
            .with_context(|| format!("failed to stat {}", path.display()))?;
        if metadata.is_dir() {
            candidates.push(path);
        } else if metadata.is_file() && is_detekt_symbol_index(&path) {
            record_indexed_symbol_dir(&path, &mut active_dirs)?;
        }
    }
    let mut removed = 0_u64;
    for candidate in candidates {
        if is_active_symbol_dir(&candidate, &active_dirs) {
            continue;
        }
        fs::remove_dir_all(&candidate)
            .with_context(|| format!("failed to remove {}", candidate.display()))?;
        removed += 1;
    }
    Ok(removed)
}

fn is_detekt_symbol_index(path: &Path) -> bool {
    path.file_name()
        .and_then(|name| name.to_str())
        .is_some_and(|name| name.starts_with("index-"))
        && path
            .extension()
            .is_some_and(|ext| ext.eq_ignore_ascii_case("json"))
}

fn record_indexed_symbol_dir(
    index_path: &Path,
    active_dirs: &mut std::collections::BTreeSet<PathBuf>,
) -> Result<()> {
    let raw = fs::read_to_string(index_path)
        .with_context(|| format!("failed to read {}", index_path.display()))?;
    let doc: Value = serde_json::from_str(&raw)
        .with_context(|| format!("failed to parse {}", index_path.display()))?;
    if let Some(directory) = doc.get("directory").and_then(Value::as_str) {
        let dir_path = PathBuf::from(directory);
        active_dirs.insert(dir_path.clone());
        if let Ok(canonical) = fs::canonicalize(&dir_path) {
            active_dirs.insert(canonical);
        }
    }
    Ok(())
}

fn is_active_symbol_dir(
    candidate: &Path,
    active_dirs: &std::collections::BTreeSet<PathBuf>,
) -> bool {
    active_dirs.contains(candidate)
        || fs::canonicalize(candidate).is_ok_and(|canonical| active_dirs.contains(&canonical))
}

// Cargo holds these same profile locks while compiling. Acquire every existing profile lock
// before deleting anything, and retain the handles until pruning finishes. Never unlink locks.
fn lock_cargo_profiles(target: &Path, lomo_output: &Path) -> Result<Vec<fs::File>> {
    let mut locks = Vec::new();
    let mut pending = vec![target.to_path_buf()];
    while let Some(directory) = pending.pop() {
        let entries = match fs::read_dir(&directory) {
            Ok(entries) => entries,
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => continue,
            Err(error) => {
                return Err(error).with_context(|| format!("read {}", directory.display()));
            }
        };
        let lock_path = directory.join(".cargo-lock");
        if lock_path.try_exists()? {
            let lock = fs::OpenOptions::new()
                .read(true)
                .write(true)
                .open(&lock_path)?;
            lock.try_lock().with_context(|| {
                format!(
                    "Cargo profile is busy: {}; retry after the other build finishes",
                    directory.display()
                )
            })?;
            locks.push(lock);
        }
        for entry in entries {
            let entry = entry?;
            if entry.file_type()?.is_dir()
                && entry.path() != lomo_output
                && entry.path() != target.join("llvm-cov-target")
            {
                pending.push(entry.path());
            }
        }
    }
    Ok(locks)
}

fn clean(workspace: &Workspace) -> Result<Value> {
    let mut removed = Vec::new();
    for relative in [
        // Divergent build trees outside the canonical target/lomo layout;
        // regenerable output, removed so a stale graph can never shadow the shared one.
        "apps/android/.kotlin",
        "apps/android/build",
        "apps/android/target",
        "apps/android/data/build",
        "apps/android/benchmark/.gradle",
        "crates/lomo-native/target",
        "target",
        "apps/android/app/jniLibs",
        "apps/android/native-bindings/src",
    ] {
        let path = workspace.root.join(relative);
        if path.try_exists()? {
            remove_if_exists(&path)?;
            removed.push(path);
        }
    }
    Ok(json!({"removed": removed}))
}

fn directory_size(path: &Path) -> Result<u64> {
    if path.is_file() {
        return Ok(fs::metadata(path)?.len());
    }
    let mut total = 0_u64;
    let mut pending = vec![PathBuf::from(path)];
    while let Some(directory) = pending.pop() {
        for entry in fs::read_dir(&directory)
            .with_context(|| format!("failed to read {}", directory.display()))?
        {
            let path = entry?.path();
            if path.is_dir() {
                pending.push(path);
            } else {
                total = total.saturating_add(fs::metadata(path)?.len());
            }
        }
    }
    Ok(total)
}
