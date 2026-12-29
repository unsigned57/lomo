use anyhow::{Context, Result, bail};

use crate::{
    bdd,
    native::{self, NativeProfile},
    tools,
    util::{cargo, kotlin, policy_script, repository_command, run},
    workspace::Workspace,
};

const TEST_MODULES: [&str; 5] = ["app", "data", "detekt-rules", "domain", "ui-components"];
const RUST_COVERAGE_MINIMUM: u32 = 70;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum FormatMode {
    Staged,
    All,
    Check,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum CoverageMode {
    /// Run production tests without instrumented coverage collection.
    Off,
    /// Enforce Rust coverage and generate the diagnostic `JaCoCo` report.
    On,
}

/// Format staged source paths, or format/check both complete language trees.
///
/// # Errors
/// Returns Git inventory errors, invalid staged paths and formatter diagnostics.
pub fn format(workspace: &Workspace, mode: FormatMode) -> Result<()> {
    let mut kotlin_format = policy_script(workspace, "quality/scripts/kotlin_detekt_format.sh");
    if mode == FormatMode::Staged {
        let paths = crate::verification::git_paths(
            &workspace.root,
            &[
                "diff",
                "--cached",
                "--name-only",
                "--diff-filter=ACMR",
                "-z",
                "--",
                "*.rs",
                "*.kt",
                "*.kts",
            ],
        )?;
        for path in &paths {
            let source = workspace.root.join(path);
            anyhow::ensure!(
                source.is_file()
                    && !source.is_symlink()
                    && source.canonicalize()?.starts_with(&workspace.root),
                "invalid staged source: {}",
                path.display()
            );
        }
        let (rust, kotlin): (Vec<_>, Vec<_>) = paths
            .into_iter()
            .partition(|path| path.extension().is_some_and(|ext| ext == "rs"));
        if !rust.is_empty() {
            // Formatting a module root must not follow mod declarations into unstaged siblings.
            run(repository_command(workspace, "rustfmt")
                .args(["--config", "skip_children=true", "--"])
                .args(rust))?;
        }
        if !kotlin.is_empty() {
            run(kotlin_format.arg("files").args(kotlin))?;
        }
        return Ok(());
    }

    let mut rust = cargo(workspace);
    rust.args(["fmt", "--all"]);
    if mode == FormatMode::Check {
        rust.args(["--", "--check"]);
        kotlin_format.arg("check");
    } else {
        kotlin_format.arg("all");
    }
    run(&mut rust)?;
    run(&mut kotlin_format)
}

pub use crate::verification::ChangeSource;

pub fn preflight(workspace: &Workspace, source: &ChangeSource) -> Result<serde_json::Value> {
    let ChangeSource::Push { remote } = source else {
        bail!("preflight requires a push change source");
    };
    let base = crate::verification::push_base(&workspace.root, remote)?;
    let verification = crate::verification::run(
        workspace,
        source,
        None,
        crate::verification::PlanMode::Preflight,
        false,
    )?;
    Ok(serde_json::json!({"policy_only": true, "base": base, "verification": verification}))
}

pub fn check(workspace: &Workspace) -> Result<serde_json::Value> {
    crate::verification::run(
        workspace,
        &ChangeSource::All,
        None,
        crate::verification::PlanMode::Check,
        false,
    )
}

/// The merge/release gate: the complete `check` graph, then only the delivery evidence the
/// graph does not produce. Coverage reruns tests with instrumentation; static checks run once.
pub fn ci(workspace: &Workspace) -> Result<serde_json::Value> {
    tools::ensure_quality(workspace)?;
    let verification = check(workspace)?;
    rust_delivery_gate(workspace, CoverageMode::On)?;
    native::generate_all(workspace, NativeProfile::Release)?;
    kotlin_delivery_gate(workspace, CoverageMode::On)?;
    let apk = crate::android::validate_built_apk(
        workspace,
        &workspace.kotlin_build,
        false,
        &native::Abi::ALL,
    )?;
    let published = crate::android::publish_apk(workspace, &apk, "debug", "all")?;
    crate::util::emit_stderr(format_args!("xtask: ci complete"));
    Ok(serde_json::json!({"verification": verification, "apk": published}))
}

pub fn rust_ci(workspace: &Workspace, coverage: CoverageMode) -> Result<()> {
    tools::ensure_quality(workspace)?;
    rust_full_gate(workspace, coverage)
}

pub fn rust_delivery_ci(workspace: &Workspace) -> Result<()> {
    tools::ensure_quality(workspace)?;
    rust_delivery_gate(workspace, CoverageMode::On)
}

pub fn android_ci(workspace: &Workspace, coverage: CoverageMode) -> Result<()> {
    tools::install_ndk(workspace)?;
    native::generate_bindings(workspace)?;
    // android_ci consumes whatever is currently packaged; treat as shipping-class so size
    // honesty fails closed if Dev unstripped artifacts remain in app/jniLibs.
    native::verify_native_tree(workspace, &native::Abi::ALL, NativeProfile::Release)?;
    // Static Kotlin analysis, lint and shell contracts belong to the `check` graph, which CI
    // runs as its own job; this job owns only the packaged delivery evidence.
    kotlin_delivery_gate(workspace, coverage)?;
    let apk = crate::android::validate_built_apk(
        workspace,
        &workspace.kotlin_build,
        false,
        &native::Abi::ALL,
    )?;
    crate::android::publish_apk(workspace, &apk, "debug", "all")?;
    // CI-verifiable half of the benchmark gate: the instrumented-test harness must compile
    // and package. Scenario execution stays with `just build android benchmark` on a device.
    crate::android::benchmark_harness_assemble(workspace)?;
    Ok(())
}

/// Rust format, lint, documentation, tests and unused-dependency checks: the Rust half of the
/// `check` graph for jobs that do not run the graph.
fn rust_static_and_tests(workspace: &Workspace) -> Result<()> {
    let mut format = cargo(workspace);
    format.args(["fmt", "--all", "--", "--check"]);
    run(&mut format)?;
    let mut clippy = cargo(workspace);
    clippy.args([
        "clippy",
        "--workspace",
        "--all-targets",
        "--all-features",
        "--locked",
        "--",
        "-D",
        "warnings",
    ]);
    run(&mut clippy)?;
    // rustdoc::broken_intra_doc_links is denied at the workspace level; documentation links
    // must be resolvable or the gate fails.
    let mut docs = cargo(workspace);
    docs.args([
        "doc",
        "--workspace",
        "--no-deps",
        "--all-features",
        "--locked",
    ]);
    run(&mut docs)?;
    let mut nextest = cargo(workspace);
    nextest.args([
        "nextest",
        "run",
        "--workspace",
        "--all-features",
        "--locked",
    ]);
    run(&mut nextest)?;
    let mut machete = repository_command(workspace, workspace.tool_bin().join("cargo-machete"));
    machete.current_dir(&workspace.rust).arg(".");
    run(&mut machete)
}

fn workspace_property_fuzz(workspace: &Workspace) -> Result<()> {
    let mut fuzz = cargo(workspace);
    fuzz.args([
        "run",
        "--locked",
        "-p",
        "lomo-workspace",
        "--example",
        "workspace_property_fuzz",
        "--",
        "--seed",
        "20260720",
        "--cases",
        "10000",
    ]);
    run(&mut fuzz)
}

fn rust_full_gate(workspace: &Workspace, coverage: CoverageMode) -> Result<()> {
    rust_static_and_tests(workspace)?;
    rust_delivery_gate(workspace, coverage)
}

/// Delivery-only Rust evidence outside the `check` graph: doctests, the seeded workspace
/// property fuzz, cargo-deny and (when requested) the line-coverage floor.
fn rust_delivery_gate(workspace: &Workspace, coverage: CoverageMode) -> Result<()> {
    let mut doctests = cargo(workspace);
    doctests.args(["test", "--workspace", "--doc", "--all-features", "--locked"]);
    run(&mut doctests)?;
    workspace_property_fuzz(workspace)?;
    let mut deny = cargo(workspace);
    deny.args(["deny", "--config", "quality/rust/deny.toml", "check"]);
    run(&mut deny)?;

    if coverage == CoverageMode::Off {
        return Ok(());
    }

    rust_coverage(workspace)
}

fn rust_coverage(workspace: &Workspace) -> Result<()> {
    let directory = workspace.rust_target().join("llvm-cov-target");
    let llvm_cov = || {
        let mut command = cargo(workspace);
        command
            .env("CARGO_LLVM_COV_TARGET_DIR", &directory)
            .env_remove("CARGO_LLVM_COV_BUILD_DIR")
            .env_remove("LLVM_PROFILE_FILE_NAME")
            .arg("llvm-cov");
        command
    };
    // --no-report implies --no-clean. Start the two passes with fresh profiles.
    run(llvm_cov().args(["clean", "--workspace", "--locked"]))?;
    let scope = [
        "--workspace",
        "--all-features",
        "--locked",
        "--exclude",
        "lomo-xtask",
        "--exclude",
        "lomo-architecture-tests",
    ];
    let mut core = llvm_cov();
    core.args(scope).arg("--no-report");
    bdd::configure_test(workspace, &mut core, "core", "@core", None);
    bdd::execute(workspace, "core", &mut core)?;

    // The workspace integration tests build the instrumented TUI. Its PTY children
    // inherit LLVM_PROFILE_FILE from the BDD runner and contribute to the same report.
    let binary = directory
        .join("debug")
        .join(format!("lomo{}", std::env::consts::EXE_SUFFIX));
    let mut tui = llvm_cov();
    tui.args(scope).args([
        "--no-clean",
        "--test",
        "bdd",
        "--fail-under-lines",
        &RUST_COVERAGE_MINIMUM.to_string(),
    ]);
    bdd::configure_test(workspace, &mut tui, "tui", "@tui", None);
    tui.env("LOMO_BDD_TUI_BINARY", binary);
    bdd::execute(workspace, "tui", &mut tui)?;
    Ok(())
}

/// Prepares the full Kotlin workspace build used by CI.
///
/// # Errors
/// Returns errors invalidating debug resource merge state or preparing the Kotlin wrapper.
pub fn kotlin_build_command(workspace: &Workspace) -> Result<std::process::Command> {
    crate::android::invalidate_java_resource_merge_state(
        workspace,
        crate::android::AndroidVariant::Debug,
    )?;
    let mut build = kotlin(workspace)?;
    build
        .arg("build")
        .arg("--build-dir")
        .arg(&workspace.kotlin_build);
    Ok(build)
}

/// Delivery-only Kotlin evidence outside the `check` graph: the packaged workspace build and
/// host tests (instrumented when coverage is requested).
fn kotlin_delivery_gate(workspace: &Workspace, coverage: CoverageMode) -> Result<()> {
    kotlin_build(workspace)?;
    kotlin_delivery_checks(workspace, coverage)
}

fn kotlin_build(workspace: &Workspace) -> Result<()> {
    let mut model = kotlin(workspace)?;
    model.args(["show", "modules"]);
    run(&mut model)?;

    let mut build = kotlin_build_command(workspace)?;
    run(&mut build)
}

fn kotlin_delivery_checks(workspace: &Workspace, coverage: CoverageMode) -> Result<()> {
    if coverage == CoverageMode::On {
        run_policy(workspace, "quality/scripts/kotlin_coverage_check.sh")
    } else {
        kotlin_tests(workspace)
    }
}

fn kotlin_tests(workspace: &Workspace) -> Result<()> {
    if workspace.kotlin_build.as_os_str().is_empty() {
        bail!("Kotlin build directory must not be empty");
    }
    let mut command = kotlin(workspace)?;
    command.arg("test");
    for module in TEST_MODULES {
        command.arg(format!("--include-module={module}"));
    }
    command.arg("--build-dir").arg(&workspace.kotlin_build);
    run(&mut command)
}

fn run_policy(workspace: &Workspace, script: &str) -> Result<()> {
    let mut command = policy_script(workspace, script);
    command
        .env("LOMO_KOTLIN_BUILD_DIR", &workspace.kotlin_build)
        .env("LOMO_LINT_BUILD_DIR", &workspace.kotlin_build)
        .env("LOMO_COVERAGE_BUILD_DIR", &workspace.kotlin_build);
    run(&mut command)
}

/// Android Lint needs the app version facts; xtask reads them from `app/module.yaml` so the
/// script never carries a second copy of version/SDK numbers.
pub fn run_lint_policy(workspace: &Workspace) -> Result<()> {
    let metadata = crate::android::AppMetadata::load(workspace)?;
    let runtime_modules = crate::verification::ImpactGraph::load(&workspace.root)?
        .kotlin_runtime_closure(&workspace.root, "app")?;
    let mut command = policy_script(workspace, "quality/scripts/kotlin_android_lint_check.sh");
    command
        .env(
            "LOMO_ANDROID_RUNTIME_MODULES",
            serde_json::to_string(&runtime_modules)?,
        )
        .env("LOMO_KOTLIN_BUILD_DIR", &workspace.kotlin_build)
        .env("LOMO_LINT_BUILD_DIR", &workspace.kotlin_build)
        .env("LOMO_APP_VERSION_CODE", metadata.version_code.to_string())
        .env("LOMO_APP_VERSION_NAME", &metadata.version)
        .env("LOMO_APP_MIN_SDK", metadata.min_sdk.to_string())
        .env("LOMO_APP_TARGET_SDK", metadata.target_sdk.to_string())
        .env("LOMO_APP_COMPILE_SDK", metadata.compile_sdk.to_string());
    run(&mut command)
}

pub fn run_shell_contracts(workspace: &Workspace) -> Result<()> {
    for script in [
        "quality/scripts/test/android_runtime_input_contract_test.sh",
        "quality/scripts/test/android_runtime_dependency_boundary_contract_test.sh",
        "quality/scripts/test/kotlin_quality_check_contract_test.sh",
    ] {
        run_policy(workspace, script)
            .with_context(|| format!("shell contract failed: {script}"))?;
    }
    Ok(())
}

pub fn run_quick_contracts(workspace: &Workspace) -> Result<()> {
    for script in [
        "quality/scripts/test/check_string_resource_parity_smoke_test.sh",
        "quality/scripts/check_string_resource_parity.sh",
    ] {
        run_policy(workspace, script)
            .with_context(|| format!("quick contract failed: {script}"))?;
    }
    Ok(())
}
