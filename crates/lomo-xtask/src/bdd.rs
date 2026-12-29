//! Black-box BDD runner orchestration (`just bdd`).

use std::{
    fs,
    path::{Path, PathBuf},
    process::Command,
};

use anyhow::{Context, Result, bail, ensure};
use serde_json::{Value, json};

use crate::{
    android::{self, AndroidVariant, DeviceBoot},
    spec_lock,
    tui::{self, TuiProfile},
    util::{cargo, emit_stderr, file_sha256, run},
    workspace::Workspace,
};

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum BddTarget {
    Core,
    Tui,
    Android,
    All,
}

impl BddTarget {
    /// Parses a `--target` selector.
    ///
    /// # Errors
    /// Rejects unknown target names.
    pub fn parse(value: &str) -> Result<Self> {
        match value {
            "core" => Ok(Self::Core),
            "tui" => Ok(Self::Tui),
            "android" => Ok(Self::Android),
            "all" => Ok(Self::All),
            _ => bail!("unknown BDD target `{value}`; expected core, tui, android, or all"),
        }
    }
}

#[derive(Clone, Debug)]
pub struct BddOptions {
    pub target: BddTarget,
    pub tags: Option<String>,
    pub feature: Option<PathBuf>,
    pub boot: Option<DeviceBoot>,
    pub peer: Option<String>,
    pub skip_build: bool,
    pub no_install: bool,
    pub allow_spec_change: bool,
}

impl Default for BddOptions {
    fn default() -> Self {
        Self {
            target: BddTarget::Core,
            tags: None,
            feature: None,
            boot: None,
            peer: None,
            skip_build: false,
            no_install: false,
            allow_spec_change: false,
        }
    }
}

struct UiAutomator2Pin {
    version: String,
    tarball_url: String,
    tarball_sha256: String,
    server_apk: String,
    server_apk_sha256: String,
    test_apk: String,
    test_apk_sha256: String,
}

/// Runs Spec-Lock and executes the requested black-box BDD target.
///
/// # Errors
/// Fails closed on unauthorized spec modifications, missing feature paths, device/server setup
/// errors, or any failing Gherkin scenario.
pub fn run_bdd(workspace: &Workspace, options: &BddOptions) -> Result<Value> {
    let allow_spec_change = options.allow_spec_change || spec_lock::env_allows_spec_change();
    let lock_report = spec_lock::check_workspace(&workspace.root, "HEAD", allow_spec_change)?;

    if let Some(expr) = &options.tags {
        expr.parse::<gherkin::tagexpr::TagOperation>()
            .with_context(|| format!("invalid BDD tag expression `{expr}`"))?;
    }
    if let Some(feature) = &options.feature {
        let resolved = workspace
            .root
            .join(feature)
            .canonicalize()
            .with_context(|| format!("cannot resolve BDD feature path: {}", feature.display()))?;
        ensure!(
            resolved.starts_with(workspace.root.join(spec_lock::SPECS_DIR))
                && (resolved.is_dir()
                    || (resolved.is_file() && spec_lock::is_feature_path(&resolved))),
            "expected a .feature file or directory under specs/: {}",
            feature.display()
        );
    }

    match options.target {
        BddTarget::Core => run_core_bdd(workspace, options, &lock_report),
        BddTarget::Tui => run_tui_bdd(workspace, options, &lock_report),
        BddTarget::Android => run_android_bdd(workspace, options, &lock_report),
        BddTarget::All => {
            let core = run_core_bdd(workspace, options, &lock_report)?;
            let tui = run_tui_bdd(workspace, options, &lock_report)?;
            let android = run_android_bdd(workspace, options, &lock_report)?;
            Ok(json!({
                "target": "all",
                "spec_lock": lock_report,
                "runs": {
                    "core": core,
                    "tui": tui,
                    "android": android,
                },
            }))
        }
    }
}

pub fn test_command(
    workspace: &Workspace,
    target: &str,
    tags: &str,
    feature: Option<&Path>,
) -> Command {
    let mut command = cargo(workspace);
    command.args(["test", "-p", "lomo-bdd", "--locked", "--test", "bdd"]);
    configure_test(workspace, &mut command, target, tags, feature);
    command
}

pub fn configure_test(
    workspace: &Workspace,
    command: &mut Command,
    target: &str,
    tags: &str,
    feature: Option<&Path>,
) {
    command
        .env("LOMO_BDD_TARGET", target)
        .env("LOMO_BDD_TAGS", tags)
        .env("LOMO_REPORTS_DIR", workspace.reports_dir())
        .env_remove("LOMO_BDD_SUMMARY")
        .env_remove("LOMO_BDD_TUI_BINARY")
        .env_remove("LOMO_BDD_ANDROID_PEER")
        .env_remove("LOMO_BDD_FEATURE");
    if let Some(feature) = feature {
        command.env("LOMO_BDD_FEATURE", feature);
    }
}

#[derive(serde::Deserialize, serde::Serialize)]
pub struct ExecutionSummary {
    target: String,
    pub passed_scenarios: u64,
    pub passed_steps: u64,
    failed: bool,
}

pub fn execute(
    workspace: &Workspace,
    target: &str,
    command: &mut Command,
) -> Result<ExecutionSummary> {
    let dir = workspace
        .reports_dir()
        .join("bdd")
        .join(target)
        .join("runs");
    fs::create_dir_all(&dir)?;
    let started = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)?
        .as_nanos();
    let summary = dir.join(format!("{started}-{}.json", std::process::id()));
    run(command.env("LOMO_BDD_SUMMARY", &summary))?;
    read_summary(&summary, target)
}

/// Both standalone and graph runs require a fresh, nonempty, successful target summary.
pub fn read_summary(summary: &Path, target: &str) -> Result<ExecutionSummary> {
    let execution: ExecutionSummary = serde_json::from_slice(
        &fs::read(summary).with_context(|| format!("missing BDD summary {}", summary.display()))?,
    )?;
    ensure!(
        execution.target == target
            && !execution.failed
            && execution.passed_scenarios > 0
            && execution.passed_steps > 0,
        "invalid BDD run summary at {}",
        summary.display()
    );
    Ok(execution)
}

fn run_core_bdd(
    workspace: &Workspace,
    options: &BddOptions,
    lock_report: &spec_lock::SpecLockReport,
) -> Result<Value> {
    let effective_tags = effective_tag_expr("@core", options.tags.as_deref());
    let mut command = test_command(
        workspace,
        "core",
        &effective_tags,
        options.feature.as_deref(),
    );
    let execution = execute(workspace, "core", &mut command)?;
    Ok(json!({
        "target": "core",
        "execution": execution,
        "tags": effective_tags,
        "feature": options.feature,
        "spec_lock": lock_report,
        "reports_dir": workspace.reports_dir().join("bdd").join("core"),
    }))
}

fn run_tui_bdd(
    workspace: &Workspace,
    options: &BddOptions,
    lock_report: &spec_lock::SpecLockReport,
) -> Result<Value> {
    let binary = if options.skip_build {
        let candidate = workspace
            .tui_output_dir("debug")
            .join(format!("lomo{}", std::env::consts::EXE_SUFFIX));
        ensure!(
            candidate.is_file(),
            "--skip-build requires an existing TUI binary at {}",
            candidate.display()
        );
        candidate
    } else {
        tui::build(workspace, TuiProfile::Debug)?
    };
    let effective_tags = effective_tag_expr("@tui", options.tags.as_deref());
    let mut command = test_command(
        workspace,
        "tui",
        &effective_tags,
        options.feature.as_deref(),
    );
    command.env("LOMO_BDD_TUI_BINARY", &binary);
    let execution = execute(workspace, "tui", &mut command)?;
    Ok(json!({
        "target": "tui",
        "execution": execution,
        "binary": binary,
        "tags": effective_tags,
        "feature": options.feature,
        "spec_lock": lock_report,
        "reports_dir": workspace.reports_dir().join("bdd").join("tui"),
    }))
}

fn unavailable_android_tags(
    adb: &Path,
    serial: &str,
    api_level: &str,
    has_peer: bool,
) -> Result<Vec<&'static str>> {
    // On Android 15 redroid with Mesa/GBM, importing decoder YV12 into SurfaceFlinger
    // aborts the compositor and restarts Android. Keep picker and persistence checks enabled.
    let hardware = android::adb_getprop(adb, serial, "ro.hardware")?;
    let mut unavailable_tags = Vec::new();
    if !has_peer {
        emit_stderr(format_args!(
            "xtask: @lan_pair requires --peer <serial> --clear-data on dedicated devices"
        ));
        unavailable_tags.push("@lan_pair");
    }
    if api_level == "35"
        && hardware == "redroid"
        && android::adb_getprop(adb, serial, "ro.hardware.egl")? == "mesa"
        && android::adb_getprop(adb, serial, "ro.hardware.gralloc")? == "gbm"
    {
        emit_stderr(format_args!(
            "xtask: @video playback unavailable on redroid 15 Mesa/GBM (YV12 compositor abort). Use a device with video output for this tag."
        ));
        unavailable_tags.push("@video");
    }
    if !matches!(hardware.as_str(), "ranchu" | "goldfish") {
        emit_stderr(format_args!(
            "xtask: @emulator_gps requires the Android Emulator location console"
        ));
        unavailable_tags.push("@emulator_gps");
    }
    Ok(unavailable_tags)
}

fn run_android_bdd(
    workspace: &Workspace,
    options: &BddOptions,
    lock_report: &spec_lock::SpecLockReport,
) -> Result<Value> {
    let adb = android::adb_program(workspace)?;
    let serial = android::resolve_serial(&adb, options.boot, "bdd android")?;
    let device = android::device_facts(&adb, &serial)?;
    let peer_device = if let Some(peer) = &options.peer {
        lomo_webdriver::verify_device_pair(&adb, &serial, peer)?;
        Some((peer, android::device_facts(&adb, peer)?))
    } else {
        None
    };
    emit_stderr(format_args!(
        "xtask: android bdd on {serial} ({} api={} abi={})",
        device.model,
        device.api_level,
        device.abi.android_name()
    ));
    let unavailable_tags =
        unavailable_android_tags(&adb, &serial, &device.api_level, peer_device.is_some())?;
    android::prepare_device(&adb, &serial)?;
    if let Some((peer, _)) = peer_device.as_ref() {
        android::prepare_device(&adb, peer)?;
    }

    let apk = if options.no_install {
        None
    } else {
        let apk = if options.skip_build {
            android::published_debug_apk(workspace, device.abi)?
        } else {
            let mut abis = vec![device.abi];
            if let Some((_, other)) = &peer_device
                && other.abi != device.abi
            {
                abis.push(other.abi);
            }
            android::build(workspace, AndroidVariant::Debug, &abis)?
        };
        android::adb_install(&adb, &serial, &apk)?;
        Some(apk)
    };

    let uia2_version = ensure_uiautomator2_installed(workspace, &adb, &serial)?;
    let peer_report = if let Some((peer, other)) = &peer_device {
        if let Some(primary_apk) = &apk {
            let peer_apk = if options.skip_build && other.abi != device.abi {
                android::published_debug_apk(workspace, other.abi)?
            } else {
                primary_apk.clone()
            };
            android::adb_install(&adb, peer, &peer_apk)?;
        }
        ensure_uiautomator2_installed(workspace, &adb, peer)?;
        Some(
            json!({"serial": peer, "model": other.model, "api_level": other.api_level, "abilist": other.abilist}),
        )
    } else {
        None
    };

    let mut selector = String::from("@android");
    for tag in &unavailable_tags {
        selector.push_str(" and not ");
        selector.push_str(tag);
    }
    let effective_tags = effective_tag_expr(&selector, options.tags.as_deref());
    let mut command = test_command(
        workspace,
        "android",
        &effective_tags,
        options.feature.as_deref(),
    );
    command
        .env("LOMO_BDD_ANDROID_SERIAL", &serial)
        .env("LOMO_BDD_ADB", &adb);
    if let Some(peer) = &options.peer {
        command.env("LOMO_BDD_ANDROID_PEER", peer);
    }
    let execution = execute(workspace, "android", &mut command)?;
    Ok(json!({
        "target": "android",
        "execution": execution,
        "device": {
            "serial": serial,
            "model": device.model,
            "api_level": device.api_level,
            "abilist": device.abilist,
        },
        "apk": apk,
        "uiautomator2_version": uia2_version,
        "peer": peer_report,
        "unavailable_tags": unavailable_tags,
        "tags": effective_tags,
        "feature": options.feature,
        "spec_lock": lock_report,
        "reports_dir": workspace.reports_dir().join("bdd").join("android"),
    }))
}

fn effective_tag_expr(base: &str, extra: Option<&str>) -> String {
    match extra {
        Some(expr) if !expr.trim().is_empty() => format!("{base} and ({expr})"),
        _ => base.to_owned(),
    }
}

/// Ensures the pinned `appium-uiautomator2-server` APKs are cached, verified, and installed.
///
/// # Errors
/// Fails on manifest/checksum/download/install errors.
pub fn ensure_uiautomator2_installed(
    workspace: &Workspace,
    adb: &Path,
    serial: &str,
) -> Result<String> {
    let (server_apk, test_apk, uia2_version) = ensure_uiautomator2_apks(workspace)?;
    install_apk_if_needed(adb, serial, "io.appium.uiautomator2.server", &server_apk)?;
    install_apk_if_needed(adb, serial, "io.appium.uiautomator2.server.test", &test_apk)?;
    Ok(uia2_version)
}

/// Captures the foreground hierarchy without starting or resetting Lomo.
///
/// # Errors
/// Fails if the verified driver, session or device source is unavailable.
pub fn capture_uiautomator2_hierarchy_xml(
    workspace: &Workspace,
    adb: &Path,
    serial: &str,
) -> Result<(String, String)> {
    let version = ensure_uiautomator2_installed(workspace, adb, serial)?;
    let session = lomo_webdriver::Session::start(adb, serial)?;
    let xml = session.source()?;
    session.close()?;
    Ok((xml, version))
}

fn installed_apk_matches(adb: &Path, serial: &str, package: &str, expected: &str) -> Result<bool> {
    let listing = lomo_webdriver::adb_checked(
        adb,
        serial,
        &["shell", "pm", "list", "packages", "-f", package],
    )?;
    let Some(apk) = listing.lines().find_map(|line| {
        let (path, name) = line.trim().strip_prefix("package:")?.rsplit_once('=')?;
        (name == package).then_some(path)
    }) else {
        return Ok(false);
    };
    ensure!(
        apk.starts_with('/')
            && apk
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || "/_-.=+~".contains(c)),
        "unexpected package path for {package}"
    );
    let actual = lomo_webdriver::adb_checked(adb, serial, &["shell", "sha256sum", apk])?;
    Ok(actual.split_whitespace().next() == Some(expected))
}

fn install_apk_if_needed(adb: &Path, serial: &str, package: &str, apk: &Path) -> Result<()> {
    let expected = file_sha256(apk)?;
    if installed_apk_matches(adb, serial, package, &expected)? {
        return Ok(());
    }
    emit_stderr(format_args!(
        "xtask: installing {} onto {serial}",
        apk.display()
    ));
    let mut install = Command::new(adb);
    install
        .args(["-s", serial, "install", "-r", "-g", "-t"])
        .arg(apk);
    run(&mut install).with_context(|| format!("adb install {} failed", apk.display()))?;
    ensure!(
        installed_apk_matches(adb, serial, package, &expected)?,
        "installed {package} does not match the verified APK"
    );
    Ok(())
}

fn ensure_uiautomator2_apks(workspace: &Workspace) -> Result<(PathBuf, PathBuf, String)> {
    let pin = load_uiautomator2_pin(&workspace.root)?;
    let cache_root = uiautomator2_cache_dir(&pin.version)?;
    fs::create_dir_all(&cache_root)
        .with_context(|| format!("create UiAutomator2 cache dir {}", cache_root.display()))?;
    let server_dest = cache_root.join(&pin.server_apk);
    let test_dest = cache_root.join(&pin.test_apk);
    if server_dest.is_file()
        && test_dest.is_file()
        && file_sha256(&server_dest)? == pin.server_apk_sha256
        && file_sha256(&test_dest)? == pin.test_apk_sha256
    {
        return Ok((server_dest, test_dest, pin.version));
    }

    let tmp_dir = workspace.temp_dir("uiautomator2")?;
    let tarball = tmp_dir.join(format!("appium-uiautomator2-server-{}.tgz", pin.version));
    emit_stderr(format_args!(
        "xtask: downloading appium-uiautomator2-server {} ({})",
        pin.version, pin.tarball_url
    ));
    let mut curl = Command::new("curl");
    curl.args(["-fsSL", "-o"])
        .arg(&tarball)
        .arg(&pin.tarball_url);
    run(&mut curl).context("download appium-uiautomator2-server tarball")?;

    let actual_tgz_sha = file_sha256(&tarball)?;
    ensure!(
        actual_tgz_sha == pin.tarball_sha256,
        "appium-uiautomator2-server tarball SHA-256 mismatch: expected {}, got {actual_tgz_sha}",
        pin.tarball_sha256
    );

    let extract_dir = tmp_dir.join("extracted");
    fs::create_dir_all(&extract_dir)?;
    let mut tar = Command::new("tar");
    tar.args(["-xzf"]).arg(&tarball).arg("-C").arg(&extract_dir);
    run(&mut tar).context("extract appium-uiautomator2-server tarball")?;

    let extracted_server = extract_dir.join("package/apks").join(&pin.server_apk);
    let extracted_test = extract_dir.join("package/apks").join(&pin.test_apk);
    ensure!(
        extracted_server.is_file() && extracted_test.is_file(),
        "extracted tarball missing expected APKs under package/apks/"
    );
    let server_sha = file_sha256(&extracted_server)?;
    let test_sha = file_sha256(&extracted_test)?;
    ensure!(
        server_sha == pin.server_apk_sha256,
        "UiAutomator2 server APK SHA-256 mismatch: expected {}, got {server_sha}",
        pin.server_apk_sha256
    );
    ensure!(
        test_sha == pin.test_apk_sha256,
        "UiAutomator2 test APK SHA-256 mismatch: expected {}, got {test_sha}",
        pin.test_apk_sha256
    );

    fs::copy(&extracted_server, &server_dest)
        .with_context(|| format!("cache {}", server_dest.display()))?;
    fs::copy(&extracted_test, &test_dest)
        .with_context(|| format!("cache {}", test_dest.display()))?;
    Ok((server_dest, test_dest, pin.version))
}

fn load_uiautomator2_pin(root: &Path) -> Result<UiAutomator2Pin> {
    let tools_path = root.join("quality/tools.toml");
    let raw = fs::read_to_string(&tools_path)
        .with_context(|| format!("read {}", tools_path.display()))?;
    let doc = raw
        .parse::<toml_edit::DocumentMut>()
        .context("parse quality/tools.toml")?;
    let table = doc
        .get("android")
        .and_then(toml_edit::Item::as_table)
        .and_then(|android| android.get("uiautomator2"))
        .and_then(toml_edit::Item::as_table)
        .context("quality/tools.toml missing [android.uiautomator2]")?;
    let field = |name: &str| -> Result<String> {
        table
            .get(name)
            .and_then(toml_edit::Item::as_str)
            .map(str::to_owned)
            .with_context(|| format!("quality/tools.toml [android.uiautomator2] missing `{name}`"))
    };
    Ok(UiAutomator2Pin {
        version: field("version")?,
        tarball_url: field("tarball_url")?,
        tarball_sha256: field("tarball_sha256")?,
        server_apk: field("server_apk")?,
        server_apk_sha256: field("server_apk_sha256")?,
        test_apk: field("test_apk")?,
        test_apk_sha256: field("test_apk_sha256")?,
    })
}

fn uiautomator2_cache_dir(version: &str) -> Result<PathBuf> {
    if let Some(explicit) = std::env::var_os("LOMO_UIAUTOMATOR2_CACHE_DIR")
        && !explicit.is_empty()
    {
        return Ok(PathBuf::from(explicit).join(version));
    }
    let cache_base = std::env::var_os("XDG_CACHE_HOME")
        .filter(|value| !value.is_empty())
        .map(PathBuf::from)
        .or_else(|| {
            std::env::var_os("HOME")
                .filter(|value| !value.is_empty())
                .map(|home| PathBuf::from(home).join(".cache"))
        })
        .context("neither XDG_CACHE_HOME nor HOME is set")?;
    Ok(cache_base.join("lomo").join("uiautomator2").join(version))
}
