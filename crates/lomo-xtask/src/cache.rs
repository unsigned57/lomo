use std::{
    collections::BTreeMap,
    fs,
    path::{Path, PathBuf},
    time::{Duration, SystemTime},
};

use anyhow::{Context, Result, bail};
use serde_json::{Value, json};

use crate::{
    util::remove_if_exists,
    verification::{Resource, VerificationPlan},
    workspace::Workspace,
};

/// Project scratch files and Cargo artifacts are pruned in-process without external tools.
/// Each Cargo profile enforces both a 7-day staleness window and a hard size ceiling so rapid
/// dependency/feature churn cannot exhaust the disk.
const STALE_ARTIFACT_AGE: Duration = Duration::from_hours(24 * 7);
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
    let lomo_output = workspace.lomo_output_dir();
    let _cargo_locks = lock_cargo_profiles(target, &lomo_output)?;
    let removed_instrumented = clean_instrumented_target(workspace, target)?;
    let Some(cutoff) = SystemTime::now().checked_sub(STALE_ARTIFACT_AGE) else {
        bail!("system clock predates the stale-artifact cutoff");
    };
    let boltffi_target = target.join("boltffi-source-records");
    let boltffi_max_bytes = parse_byte_size(&sweep_size_limit(
        "LOMO_BOLTFFI_SWEEP_MAX_SIZE",
        BOLTFFI_TARGET_MAX_SIZE,
    )?)?;
    let boltffi_stats = if boltffi_target.try_exists()? {
        prune_cargo_artifacts(&boltffi_target, &[&lomo_output], cutoff, boltffi_max_bytes)?
    } else {
        CargoPruneStats::default()
    };
    let cargo_max_bytes = parse_byte_size(&sweep_size_limit(
        "LOMO_CARGO_SWEEP_MAX_SIZE",
        CARGO_TARGET_MAX_SIZE,
    )?)?;
    let main_budget = cargo_max_bytes.saturating_sub(boltffi_stats.remaining);
    let main_stats = prune_cargo_artifacts(
        target,
        &[&lomo_output, &boltffi_target],
        cutoff,
        main_budget,
    )?;
    let freed_age_bytes = main_stats
        .freed_by_age
        .saturating_add(boltffi_stats.freed_by_age);
    let freed_budget_bytes = main_stats
        .freed_by_budget
        .saturating_add(boltffi_stats.freed_by_budget);
    let freed_boltffi_bytes = boltffi_stats
        .freed_by_age
        .saturating_add(boltffi_stats.freed_by_budget);
    let scratch = lomo_output.join("tmp");
    let (removed, freed) = prune_stale_scratch(&scratch, cutoff)?;
    let reports_dir = workspace.reports_dir();
    let removed_verification_runs =
        crate::verification::prune_verification_reports(&reports_dir, None)?;
    let removed_detekt_symbol_dirs = prune_stale_detekt_symbols(&reports_dir, cutoff)?;
    let removed_kotlin_log_dirs = prune_stale_kotlin_logs(&workspace.kotlin_build)?;
    crate::util::emit_stderr(format_args!(
        "xtask: prune freed {freed_age_bytes} stale cargo bytes and {freed_budget_bytes} cargo budget bytes ({freed_boltffi_bytes} boltffi bytes), removed {removed} scratch files ({freed} bytes), {removed_verification_runs} old verification runs, {removed_detekt_symbol_dirs} stale detekt symbol dirs, and {removed_kotlin_log_dirs} old kotlin log dirs"
    ));
    Ok(json!({
        "target": target,
        "freed_cargo_age_bytes": freed_age_bytes,
        "freed_cargo_budget_bytes": freed_budget_bytes,
        "freed_boltffi_bytes": freed_boltffi_bytes,
        "scratch": scratch,
        "removed_scratch_files": removed,
        "freed_scratch_bytes": freed,
        "removed_instrumented_directory": removed_instrumented,
        "removed_verification_runs": removed_verification_runs,
        "removed_detekt_symbol_dirs": removed_detekt_symbol_dirs,
        "removed_kotlin_log_dirs": removed_kotlin_log_dirs,
    }))
}

/// Rotate Kotlin logs after verification. Only plans using Cargo can grow its build outputs.
pub fn prune_after_verification(workspace: &Workspace, plan: &VerificationPlan) {
    if let Err(error) = prune_stale_kotlin_logs(&workspace.kotlin_build) {
        crate::util::emit_stderr(format_args!(
            "xtask: skipped kotlin log rotation after verification: {error}"
        ));
    }
    if plan
        .tasks
        .iter()
        .any(|task| task.resources.contains(&Resource::Cargo))
        && let Err(error) = prune_oversize_targets(workspace)
    {
        crate::util::emit_stderr(format_args!(
            "xtask: deferred post-verification cache prune: {error}"
        ));
    }
}

fn prune_oversize_targets(workspace: &Workspace) -> Result<()> {
    if directory_exceeds_bytes(&workspace.rust_target, AUTO_PRUNE_CARGO_TRIGGER_BYTES)?
        || directory_exceeds_bytes(
            &workspace.rust_target.join("boltffi-source-records"),
            AUTO_PRUNE_BOLTFFI_TRIGGER_BYTES,
        )?
    {
        crate::util::emit_stderr(format_args!(
            "xtask: cargo target exceeded auto-prune threshold; running bounded cache prune"
        ));
        prune(workspace)?;
    }
    Ok(())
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

#[derive(Default)]
struct CargoPruneStats {
    freed_by_age: u64,
    freed_by_budget: u64,
    remaining: u64,
}

struct FingerprintBucket {
    latest: SystemTime,
    bytes: u64,
    paths: Vec<PathBuf>,
}

impl FingerprintBucket {
    /// A linked executable can be regenerated from its dependencies. Evicting those
    /// dependencies first can force every consumer to compile again on the next run.
    fn contains_executable(&self) -> bool {
        self.paths.iter().any(|path| {
            matches!(
                path.parent()
                    .and_then(Path::file_name)
                    .and_then(|name| name.to_str()),
                Some("deps" | "examples")
            ) && path.extension().is_none_or(|extension| extension == "exe")
        })
    }
}

/// Enforces both age-based expiry and a hard byte ceiling across every Cargo profile under `root`
/// in a single filesystem pass. Tracks fingerprint hashes per profile (plus orphaned hashed
/// artifacts and incremental caches) so fresh cross-target or `BoltFFI` artifacts are never
/// evicted by another profile's hash set.
fn prune_cargo_artifacts(
    root: &Path,
    excluded: &[&Path],
    stale_cutoff: SystemTime,
    max_bytes: u64,
) -> Result<CargoPruneStats> {
    if !root.try_exists()? {
        return Ok(CargoPruneStats::default());
    }
    let profiles = discover_cargo_profiles(root, excluded)?;
    let mut total_bytes = 0_u64;
    let mut buckets = Vec::new();
    for profile in profiles {
        let (profile_bytes, mut profile_buckets) = collect_profile_buckets(&profile)?;
        total_bytes = total_bytes.saturating_add(profile_bytes);
        buckets.append(&mut profile_buckets);
    }
    let mut freed_age_bytes = 0_u64;
    let mut retained = Vec::with_capacity(buckets.len());
    for bucket in buckets {
        if bucket.latest < stale_cutoff {
            remove_bucket_paths(&bucket.paths)?;
            freed_age_bytes = freed_age_bytes.saturating_add(bucket.bytes);
        } else {
            retained.push(bucket);
        }
    }
    let mut remaining_bytes = total_bytes.saturating_sub(freed_age_bytes);
    let mut freed_budget_bytes = 0_u64;
    if remaining_bytes > max_bytes {
        retained.sort_by_cached_key(|bucket| (!bucket.contains_executable(), bucket.latest));
        for bucket in retained {
            if remaining_bytes <= max_bytes {
                break;
            }
            remove_bucket_paths(&bucket.paths)?;
            freed_budget_bytes = freed_budget_bytes.saturating_add(bucket.bytes);
            remaining_bytes = remaining_bytes.saturating_sub(bucket.bytes);
        }
    }
    Ok(CargoPruneStats {
        freed_by_age: freed_age_bytes,
        freed_by_budget: freed_budget_bytes,
        remaining: remaining_bytes,
    })
}

fn discover_cargo_profiles(root: &Path, excluded: &[&Path]) -> Result<Vec<PathBuf>> {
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
            if metadata.is_dir() && path != llvm_cov && !excluded.contains(&path.as_path()) {
                pending.push(path);
            }
        }
    }
    Ok(profiles)
}

fn collect_profile_buckets(profile: &Path) -> Result<(u64, Vec<FingerprintBucket>)> {
    let mut by_hash: BTreeMap<String, FingerprintBucket> = BTreeMap::new();
    let mut orphans: BTreeMap<String, FingerprintBucket> = BTreeMap::new();
    let mut total_bytes = 0_u64;
    let fp_dir = profile.join(".fingerprint");
    for entry in fs::read_dir(&fp_dir).with_context(|| format!("read {}", fp_dir.display()))? {
        let path = entry?.path();
        let Some(hash) = extract_cargo_hash(&path) else {
            continue;
        };
        let (bytes, latest) = entry_size_and_latest(&path)?;
        total_bytes = total_bytes.saturating_add(bytes);
        insert_bucket_entry(&mut by_hash, hash, path, bytes, latest);
    }
    for subdir in ["deps", "examples", "build"] {
        total_bytes = total_bytes.saturating_add(attach_profile_artifacts(
            &profile.join(subdir),
            &mut by_hash,
            &mut orphans,
        )?);
    }
    let mut buckets: Vec<FingerprintBucket> =
        by_hash.into_values().chain(orphans.into_values()).collect();
    let (inc_bytes, mut inc_buckets) = collect_incremental_buckets(&profile.join("incremental"))?;
    total_bytes = total_bytes.saturating_add(inc_bytes);
    buckets.append(&mut inc_buckets);
    Ok((total_bytes, buckets))
}

fn insert_bucket_entry(
    map: &mut BTreeMap<String, FingerprintBucket>,
    hash: String,
    path: PathBuf,
    bytes: u64,
    latest: SystemTime,
) {
    let bucket = map.entry(hash).or_insert_with(|| FingerprintBucket {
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

fn attach_profile_artifacts(
    dir: &Path,
    by_hash: &mut BTreeMap<String, FingerprintBucket>,
    orphans: &mut BTreeMap<String, FingerprintBucket>,
) -> Result<u64> {
    let entries = match fs::read_dir(dir) {
        Ok(entries) => entries,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(0),
        Err(error) => return Err(error).with_context(|| format!("read {}", dir.display())),
    };
    let mut total_bytes = 0_u64;
    for entry in entries {
        let path = entry?.path();
        let (bytes, latest) = entry_size_and_latest(&path)?;
        total_bytes = total_bytes.saturating_add(bytes);
        if let Some(hash) = extract_cargo_hash(&path) {
            if let Some(bucket) = by_hash.get_mut(&hash) {
                if latest > bucket.latest {
                    bucket.latest = latest;
                }
                bucket.bytes = bucket.bytes.saturating_add(bytes);
                bucket.paths.push(path);
            } else {
                insert_bucket_entry(orphans, hash, path, bytes, latest);
            }
        }
    }
    Ok(total_bytes)
}

fn collect_incremental_buckets(dir: &Path) -> Result<(u64, Vec<FingerprintBucket>)> {
    let entries = match fs::read_dir(dir) {
        Ok(entries) => entries,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok((0, Vec::new())),
        Err(error) => return Err(error).with_context(|| format!("read {}", dir.display())),
    };
    let mut total_bytes = 0_u64;
    let mut buckets = Vec::new();
    for entry in entries {
        let path = entry?.path();
        let (bytes, latest) = entry_size_and_latest(&path)?;
        total_bytes = total_bytes.saturating_add(bytes);
        buckets.push(FingerprintBucket {
            latest,
            bytes,
            paths: vec![path],
        });
    }
    Ok((total_bytes, buckets))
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
    let dir_latest = newest_timestamp(&metadata);
    if metadata.is_file() {
        return Ok((metadata.len(), dir_latest));
    }
    if !metadata.is_dir() {
        return Ok((0, dir_latest));
    }
    let mut total = 0_u64;
    let mut file_latest: Option<SystemTime> = None;
    let mut pending = vec![path.to_path_buf()];
    while let Some(directory) = pending.pop() {
        for entry in
            fs::read_dir(&directory).with_context(|| format!("read {}", directory.display()))?
        {
            let child = entry?.path();
            let child_meta = fs::symlink_metadata(&child)
                .with_context(|| format!("stat {}", child.display()))?;
            if child_meta.is_dir() {
                pending.push(child);
            } else if child_meta.is_file() {
                let child_ts = newest_timestamp(&child_meta);
                file_latest = Some(file_latest.map_or(child_ts, |prev| prev.max(child_ts)));
                total = total.saturating_add(child_meta.len());
            }
        }
    }
    Ok((total, file_latest.unwrap_or(dir_latest)))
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

fn prune_stale_detekt_symbols(reports_dir: &Path, cutoff: SystemTime) -> Result<u64> {
    let symbols_dir = reports_dir.join("detekt/symbols");
    let entries = match fs::read_dir(&symbols_dir) {
        Ok(entries) => entries,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(0),
        Err(error) => {
            return Err(error).with_context(|| format!("failed to read {}", symbols_dir.display()));
        }
    };
    // Published snapshots are files. A directory can be an in-flight analysis
    // even while an older snapshot is visible for the same module.
    let mut removed = 0;
    for entry in entries {
        let entry = entry?;
        let metadata = match entry.metadata() {
            Ok(metadata) => metadata,
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => continue,
            Err(error) => return Err(error.into()),
        };
        if metadata.is_dir() && metadata.modified()? < cutoff {
            let path = entry.path();
            fs::remove_dir_all(&path)
                .with_context(|| format!("failed to remove {}", path.display()))?;
            removed += 1;
        }
    }
    Ok(removed)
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
