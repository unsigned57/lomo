use std::{
    collections::{BTreeMap, BTreeSet},
    fs,
    path::{Path, PathBuf},
    process::Command,
    time::{Duration, Instant},
};

use anyhow::{Context, Result, bail, ensure};
use serde_json::Value;

use crate::{
    bdd,
    native::{self, Abi, NativeProfile},
    util::{find_files, kotlin, output, run, text_output},
    workspace::Workspace,
};

/// Android compile API identity, including its independently versioned minor API surface.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct CompileSdk {
    api_level: u32,
    minor_api_level: u32,
}

impl CompileSdk {
    pub fn from_yaml(value: &yaml_rust2::Yaml) -> Result<Self> {
        let fields = value
            .as_hash()
            .context("compileSdk must declare apiLevel and minorApiLevel")?;
        ensure!(
            fields.len() == 2,
            "compileSdk requires exactly apiLevel and minorApiLevel"
        );
        let api_level = value["apiLevel"]
            .as_i64()
            .context("compileSdk.apiLevel must be an integer")?;
        let minor_api_level = value["minorApiLevel"]
            .as_i64()
            .context("compileSdk.minorApiLevel must be an integer")?;
        ensure!(api_level > 0, "compileSdk.apiLevel must be positive");
        Ok(Self {
            api_level: u32::try_from(api_level).context("compileSdk.apiLevel is out of range")?,
            minor_api_level: u32::try_from(minor_api_level)
                .context("compileSdk.minorApiLevel must be nonnegative and in range")?,
        })
    }
}

impl std::fmt::Display for CompileSdk {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        if self.minor_api_level == 0 {
            write!(formatter, "{}", self.api_level)
        } else {
            write!(formatter, "{}.{}", self.api_level, self.minor_api_level)
        }
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum AndroidVariant {
    Debug,
    Release,
}

impl AndroidVariant {
    const fn name(self) -> &'static str {
        match self {
            Self::Debug => "debug",
            Self::Release => "release",
        }
    }
}

const APP_APK_TASK_PREFIX: &str = "_app_buildAndroid";
const RELEASE_APK_GRADLE: &str = r#"import com.android.build.api.variant.ApplicationAndroidComponentsExtension

plugins.withId("com.android.application") {
    extensions.configure<ApplicationAndroidComponentsExtension> {
        finalizeDsl {
            it.defaultConfig.ndk.abiFilters.addAll(listOf(LOMO_APK_ABIS))
        }
        onVariants(selector().withBuildType("release")) {
            it.packaging.jniLibs.useLegacyPackaging.set(true)
        }
    }
}
"#;

pub fn abi_tag_name(abis: &[Abi]) -> String {
    if abis.len() == Abi::ALL.len() && Abi::ALL.iter().all(|abi| abis.contains(abi)) {
        "all".to_owned()
    } else if let [abi] = abis {
        abi.android_name().to_owned()
    } else {
        let mut names: Vec<_> = abis.iter().map(|abi| abi.android_name()).collect();
        names.sort_unstable();
        names.join("-")
    }
}

pub fn build(workspace: &Workspace, variant: AndroidVariant, abis: &[Abi]) -> Result<PathBuf> {
    if variant == AndroidVariant::Release {
        validate_baseline_sources(workspace)?;
    }
    // Prepare and validate inputs before cache maintenance or native compilation starts.
    let command = android_apk_command(workspace, variant)?;
    crate::cache::prune(workspace)?;
    let profile = match variant {
        AndroidVariant::Debug => NativeProfile::Dev,
        AndroidVariant::Release => NativeProfile::Release,
    };
    native::ensure_android_libraries(workspace, profile, abis)?;
    package_apk(workspace, variant, abis, command)
}

pub fn build_release_apks(workspace: &Workspace, native_artifacts: &Path) -> Result<Vec<PathBuf>> {
    let artifacts = native::ReleaseNativeArtifacts::read(workspace, native_artifacts)?;
    validate_baseline_sources(workspace)?;
    validate_signing_config(workspace)?;
    crate::tools::install_ndk(workspace)?;
    artifacts.stage(workspace)?;
    native::verify_native_tree(workspace, &Abi::ALL, NativeProfile::Release)?;
    native::generate_bindings(workspace)?;

    let variant = AndroidVariant::Release;
    std::iter::once(Abi::ALL.as_slice())
        .chain(Abi::ALL.iter().map(std::slice::from_ref))
        .map(|abis| {
            package_apk(
                workspace,
                variant,
                abis,
                android_apk_command(workspace, variant)?,
            )
        })
        .collect()
}

fn package_apk(
    workspace: &Workspace,
    variant: AndroidVariant,
    abis: &[Abi],
    mut command: Command,
) -> Result<PathBuf> {
    let abi_tag = abi_tag_name(abis);
    let build_dir = workspace.kotlin_build.clone();
    let release = variant == AndroidVariant::Release;
    if release {
        configure_release_apk_packaging(&build_dir, abis)?;
    }

    let _stash_guard = native::AbiStashGuard::stash_unselected(workspace, abis)?;

    run(&mut command)?;
    let apk = validate_built_apk(workspace, &build_dir, release, abis)?;
    if release {
        verify_signature(workspace, &apk)?;
    }
    publish_apk(workspace, &apk, variant.name(), &abi_tag)
}

/// Prepares the canonical Kotlin command for one Android APK variant.
///
/// # Errors
/// Rejects incomplete release signing input before preparing resource/build state; also returns
/// errors invalidating resource merge state, preparing shared directories or locating the wrapper.
pub fn android_apk_command(workspace: &Workspace, variant: AndroidVariant) -> Result<Command> {
    if variant == AndroidVariant::Release {
        validate_signing_config(workspace)?;
    }
    invalidate_java_resource_merge_state(workspace, variant)?;
    let build_dir = &workspace.kotlin_build;
    let mut command = kotlin(workspace)?;
    command.args([
        "build",
        "--module",
        "app",
        "--platform",
        "android",
        "--variant",
        variant.name(),
        "--build-dir",
        build_dir.to_string_lossy().as_ref(),
    ]);
    Ok(command)
}

fn apk_gradle_project(build_dir: &Path, variant: AndroidVariant) -> PathBuf {
    let suffix = match variant {
        AndroidVariant::Debug => "Debug",
        AndroidVariant::Release => "Release",
    };
    build_dir
        .join("tasks")
        .join(format!("{APP_APK_TASK_PREFIX}{suffix}"))
        .join("gradle-project")
}

fn configure_release_apk_packaging(build_dir: &Path, abis: &[Abi]) -> Result<()> {
    let project = apk_gradle_project(build_dir, AndroidVariant::Release);
    fs::create_dir_all(&project)?;
    let script = project.join("build.gradle.kts");
    let abi_names = abis
        .iter()
        .map(|abi| format!("\"{}\"", abi.android_name()))
        .collect::<Vec<_>>()
        .join(", ");
    let configuration = RELEASE_APK_GRADLE.replace("LOMO_APK_ABIS", &abi_names);
    match fs::read_to_string(&script) {
        Ok(previous) if previous == configuration => return Ok(()),
        Ok(_) => {}
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
        Err(error) => return Err(error).with_context(|| format!("read {}", script.display())),
    }
    // The Kotlin Toolchain preserves this generated project's build script. AGP applies the
    // same variant option to the merged manifest and APK before signing.
    let staged = script.with_extension("partial");
    fs::write(&staged, configuration)?;
    fs::rename(&staged, &script)
        .with_context(|| format!("configure release APK packaging in {}", script.display()))?;
    Ok(())
}

pub fn invalidate_java_resource_merge_state(
    workspace: &Workspace,
    variant: AndroidVariant,
) -> Result<()> {
    let intermediates =
        apk_gradle_project(&workspace.kotlin_build, variant).join("build/_app/intermediates");
    // Amper rewrites module archives in place. AGP's retained Java-resource zip index
    // can then refer to entries no longer present in those archives ("Unknown file").
    // Rebuild this opaque merger state and its derived archives before every consumer,
    // including same-ABI builds where native packaging invalidation never runs.
    for directory in [
        intermediates.join(format!("incremental/{}-mergeJavaRes", variant.name())),
        intermediates.join("merged_java_res").join(variant.name()),
    ] {
        match fs::remove_dir_all(&directory) {
            Ok(()) => crate::util::emit_stderr(format_args!(
                "xtask: invalidated Java resource merge state {}",
                directory.display()
            )),
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
            Err(error) => {
                return Err(error).with_context(|| {
                    format!(
                        "failed to invalidate Java resource merge state {}",
                        directory.display()
                    )
                });
            }
        }
    }
    Ok(())
}

/// Publishes a validated APK in the canonical artifact directory.
///
/// Universal releases use `lomo-v<versionName>-vc<versionCode>.apk`, as required by installed
/// updaters. Split/debug packages use `<app-name>-<versionName>-<abi>.apk`.
///
/// # Errors
///
/// Returns an error when app metadata cannot be read or the package cannot be copied.
pub fn publish_apk(
    workspace: &Workspace,
    source: &Path,
    variant: &str,
    abi_tag: &str,
) -> Result<PathBuf> {
    let output = publish_path(workspace, variant, abi_tag)?;
    if let Some(parent) = output.parent() {
        fs::create_dir_all(parent)?;
    }
    fs::copy(source, &output).with_context(|| {
        format!(
            "failed to copy {variant} APK {} -> {}",
            source.display(),
            output.display()
        )
    })?;
    crate::util::emit_stderr(format_args!("xtask: {variant} APK at {}", output.display()));
    Ok(output)
}

fn publish_path(workspace: &Workspace, variant: &str, abi_tag: &str) -> Result<PathBuf> {
    let metadata = AppMetadata::load(workspace)?;
    let name = if variant == "release" && abi_tag == "all" {
        format!("lomo-v{}-vc{}.apk", metadata.version, metadata.version_code)
    } else {
        format!("{}-{}-{abi_tag}.apk", metadata.name, metadata.version)
    };
    Ok(workspace.apk_output_dir(variant).join(name))
}

pub fn validate_built_apk(
    workspace: &Workspace,
    build_dir: impl AsRef<Path>,
    release: bool,
    expected_abis: &[Abi],
) -> Result<PathBuf> {
    let build_dir = workspace.root.join(build_dir.as_ref());
    let apk = find_apk(&build_dir, release)?;
    let entries = apk_entries(&apk)?;
    for &abi in expected_abis {
        let expected = format!("lib/{}/{}", abi.android_name(), native::NATIVE_LIBRARY);
        if !entries.iter().any(|entry| entry == &expected) {
            bail!("{} is missing {expected}", apk.display());
        }
        validate_apk_elf(workspace, &apk, &expected, abi)?;
        if release {
            validate_apk_native_compression(&apk, &expected)?;
        }
        for forbidden in [
            format!("lib/{}/libjnidispatch.so", abi.android_name()),
            format!("lib/{}/liblomo_native.so", abi.android_name()),
        ] {
            if entries.iter().any(|entry| entry == &forbidden) {
                bail!(
                    "{} retains forbidden legacy library {forbidden}",
                    apk.display()
                );
            }
        }
    }
    for abi in Abi::ALL {
        if !expected_abis.contains(&abi) {
            let abi_dir = format!("lib/{}/", abi.android_name());
            let app_library = format!("{abi_dir}{}", native::NATIVE_LIBRARY);
            let forbidden = entries.iter().find(|entry| {
                if release {
                    entry.starts_with(&abi_dir)
                        && Path::new(entry)
                            .extension()
                            .is_some_and(|extension| extension.eq_ignore_ascii_case("so"))
                } else {
                    *entry == &app_library
                }
            });
            if let Some(forbidden) = forbidden {
                bail!(
                    "{} contains unselected ABI native library {forbidden}",
                    apk.display()
                );
            }
        }
    }
    if entries.iter().any(|entry| {
        let extension = Path::new(entry).extension();
        entry.starts_with("com/sun/jna/")
            && (entry.contains("jnidispatch")
                || extension.is_some_and(|value| value.eq_ignore_ascii_case("dll"))
                || extension.is_some_and(|value| value.eq_ignore_ascii_case("dylib")))
    }) {
        bail!("{} retains desktop JNA native resources", apk.display());
    }
    if entries
        .iter()
        .any(|entry| entry.contains("jnidispatch") || entry.contains("com/sun/jna/"))
    {
        bail!(
            "{} still packages JNA classes or jnidispatch assets",
            apk.display()
        );
    }
    if release {
        let debuggable = text_output(
            Command::new(
                workspace
                    .android_sdk
                    .join("cmdline-tools/latest/bin/apkanalyzer"),
            )
            .args(["manifest", "debuggable"])
            .arg(&apk),
        )?;
        ensure!(
            debuggable.trim() == "false",
            "release APK is debuggable: {}",
            apk.display()
        );
        for baseline in [
            "assets/dexopt/baseline.prof",
            "assets/dexopt/baseline.profm",
        ] {
            if !entries.iter().any(|entry| entry == baseline) {
                bail!("release APK is missing {baseline}: {}", apk.display());
            }
        }
    }
    crate::util::emit_stderr(format_args!("xtask: validated {}", apk.display()));
    Ok(apk)
}

fn validate_apk_elf(workspace: &Workspace, apk: &Path, entry: &str, abi: Abi) -> Result<()> {
    let temporary = workspace.temp_dir("apk-elf")?;
    let target = temporary.join(entry.replace('/', "_"));
    let mut unzip = Command::new("unzip");
    unzip.args(["-p", apk.to_string_lossy().as_ref(), entry]);
    let bytes = output(&mut unzip)?.stdout;
    if bytes.is_empty() {
        bail!("failed to extract {entry} from {}", apk.display());
    }
    fs::write(&target, bytes)?;
    let readelf = native::ndk_tool(workspace, "llvm-readelf")?;
    let mut header = Command::new(readelf);
    header.args(["--file-header", target.to_string_lossy().as_ref()]);
    let header = text_output(&mut header)?;
    let expected_machine = match abi {
        Abi::Arm64 => "AArch64",
        Abi::Arm => "ARM",
        Abi::X86_64 => "Advanced Micro Devices X86-64",
        Abi::X86 => "Intel 80386",
    };
    if !header.contains(expected_machine) {
        bail!(
            "{entry} has the wrong ELF architecture for {}",
            abi.android_name()
        );
    }
    Ok(())
}

pub struct AppMetadata {
    pub(crate) name: String,
    pub(crate) version: String,
    pub(crate) version_code: i64,
    pub(crate) min_sdk: i64,
    pub(crate) target_sdk: i64,
    pub(crate) compile_sdk: CompileSdk,
}

impl AppMetadata {
    pub fn load(workspace: &Workspace) -> Result<Self> {
        Self::load_from_root(&workspace.root)
    }

    pub fn load_from_root(root: &Path) -> Result<Self> {
        let module = root.join("apps/android/app/module.yaml");
        let module_yaml = fs::read_to_string(&module)
            .with_context(|| format!("failed to read {}", module.display()))?;
        Ok(Self {
            name: read_app_name(root)?,
            version: read_version_name(&module_yaml)?,
            version_code: read_module_scalar(&module_yaml, "versionCode")?,
            min_sdk: read_module_scalar(&module_yaml, "minSdk")?,
            target_sdk: read_module_scalar(&module_yaml, "targetSdk")?,
            compile_sdk: CompileSdk::from_yaml(
                &crate::util::load_yaml_document(&module)?["settings"]["android"]["compileSdk"],
            )?,
        })
    }
}

fn read_module_scalar(module_yaml: &str, key: &str) -> Result<i64> {
    for line in module_yaml.lines() {
        if let Some(rest) = line.trim().strip_prefix(&format!("{key}:")) {
            let value = rest.trim();
            return value.parse::<i64>().with_context(|| {
                format!("{key} in apps/android/app/module.yaml is not an integer: {value}")
            });
        }
    }
    bail!("apps/android/app/module.yaml is missing {key}")
}

fn read_app_name(root: &Path) -> Result<String> {
    let strings = root.join("apps/android/app/res/values/strings.xml");
    let content = fs::read_to_string(&strings)
        .with_context(|| format!("failed to read {}", strings.display()))?;
    for line in content.lines() {
        if !line.contains("name=\"app_name\"") {
            continue;
        }
        let trimmed = line.trim();
        if let Some(name) = trimmed
            .strip_prefix("<string name=\"app_name\">")
            .and_then(|name| name.strip_suffix("</string>"))
        {
            let name = name.trim();
            if !name.is_empty() {
                return Ok(name.to_owned());
            }
            bail!("{} has an empty app_name resource", strings.display());
        }
    }
    bail!("{} is missing the app_name resource", strings.display())
}

fn read_version_name(module_yaml: &str) -> Result<String> {
    for line in module_yaml.lines() {
        if let Some(rest) = line.trim().strip_prefix("versionName:") {
            let version = rest.trim().trim_matches('"');
            if !version.is_empty() {
                return Ok(version.to_owned());
            }
            bail!("apps/android/app/module.yaml has an empty versionName");
        }
    }
    bail!("apps/android/app/module.yaml is missing versionName")
}

fn find_apk(build_dir: &Path, release: bool) -> Result<PathBuf> {
    let mut apks = find_files(build_dir, "apk")?;
    apks.retain(|path| {
        let value = path.to_string_lossy();
        let variant_matches = if release {
            // With `android.signing` enabled the toolchain emits the signed
            // `*-release.apk`; a stale `-unsigned.apk` from a pre-signing build is
            // never a release artifact candidate.
            value.contains("release") && !value.contains("unsigned")
        } else {
            value.contains("debug")
        };
        variant_matches
            && path.components().any(|component| {
                component
                    .as_os_str()
                    .to_string_lossy()
                    .starts_with(APP_APK_TASK_PREFIX)
            })
    });
    apks.sort_by_key(|path| path.components().count());
    apks.into_iter().next().with_context(|| {
        format!(
            "no {} APK found under {}",
            if release { "release" } else { "debug" },
            build_dir.display()
        )
    })
}

fn apk_entries(apk: &Path) -> Result<Vec<String>> {
    let mut command = Command::new("unzip");
    command.args(["-Z1", apk.to_string_lossy().as_ref()]);
    Ok(text_output(&mut command)?
        .lines()
        .map(str::to_owned)
        .collect())
}

fn validate_apk_native_compression(apk: &Path, entry: &str) -> Result<()> {
    let listing = text_output(
        Command::new("unzip")
            .env("LC_ALL", "C")
            .arg("-lv")
            .arg(apk)
            .arg(entry),
    )?;
    let compressed = listing.lines().any(|line| {
        let mut columns = line.split_whitespace();
        columns
            .nth(1)
            .is_some_and(|method| method.starts_with("Defl:"))
            && columns.last() == Some(entry)
    });
    ensure!(
        compressed,
        "{} must store {entry} with Deflate",
        apk.display()
    );
    Ok(())
}

fn validate_baseline_sources(workspace: &Workspace) -> Result<()> {
    crate::profiles::validate_measured_profiles(
        &workspace.root,
        &workspace
            .android_sdk
            .join("cmdline-tools/latest/bin/profgen"),
    )?;
    Ok(())
}

/// Release signing is owned by the toolchain: `settings.android.signing` in
/// `apps/android/app/module.yaml` makes the build emit an already-signed APK from
/// the module-local `keystore.properties`. This pre-build validation fails with a
/// readable error instead of the toolchain's generic "properties file not found".
fn validate_signing_config(workspace: &Workspace) -> Result<()> {
    let module_dir = workspace.root.join("apps/android/app");
    let properties = module_dir.join("keystore.properties");
    ensure!(
        properties.is_file(),
        "release signing requires {}; the toolchain `android.signing` contract reads \
         storeFile/storePassword/keyAlias/keyPassword from that file",
        properties.display()
    );
    let mut values = BTreeMap::new();
    for line in fs::read_to_string(&properties)?.lines() {
        let line = line.trim();
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        if let Some((key, value)) = line.split_once('=') {
            values.insert(key.trim().to_owned(), value.trim().to_owned());
        }
    }
    for key in ["storeFile", "storePassword", "keyAlias", "keyPassword"] {
        ensure!(
            values.get(key).is_some_and(|value| !value.is_empty()),
            "release signing requires a non-empty {key} in {}",
            properties.display()
        );
    }
    // Amper resolves a relative `storeFile` from the module directory.
    let store_file = values
        .get("storeFile")
        .map(|path| {
            let path = PathBuf::from(path);
            if path.is_absolute() {
                path
            } else {
                module_dir.join(path)
            }
        })
        .with_context(|| {
            format!(
                "release signing requires storeFile in {}",
                properties.display()
            )
        })?;
    ensure!(
        store_file.is_file(),
        "release keystore does not exist: {}",
        store_file.display()
    );
    Ok(())
}

/// Post-build edge: the toolchain-applied signature must verify. An unsigned or
/// badly-signed artifact fails here — before publish — rather than at upload.
fn verify_signature(workspace: &Workspace, apk: &Path) -> Result<()> {
    let apksigner = apksigner(workspace)?;
    let mut verify = Command::new(&apksigner);
    verify.args(["verify", "--verbose"]).arg(apk);
    run(&mut verify).with_context(|| {
        format!(
            "release APK {} failed `apksigner verify` — signing is owned by \
             settings.android.signing in apps/android/app/module.yaml; check \
             apps/android/app/keystore.properties",
            apk.display()
        )
    })
}

fn apksigner(workspace: &Workspace) -> Result<PathBuf> {
    let root = workspace.android_sdk.join("build-tools");
    let mut candidates = Vec::new();
    if root.is_dir() {
        for entry in fs::read_dir(&root)? {
            let candidate = entry?.path().join("apksigner");
            if candidate.is_file() {
                candidates.push(candidate);
            }
        }
    }
    candidates.sort();
    candidates
        .pop()
        .with_context(|| format!("apksigner is missing under {}", root.display()))
}

// ---- P-60 AndroidX Macrobenchmark harness ----

/// Instrumented benchmark scenarios; each maps to one `LomoMacrobenchmark` `JUnit` method in the
/// `apps/android/benchmark` harness module.
///
/// Every variant is one `public void <name>()` `@Test` method on `LomoMacrobenchmark`; the
/// `ALL` set stays the original seven so `just build android benchmark` keeps its sweep.
/// The `DEVICE_*` sets group the `just perf device` plane members — they are also real
/// instrumented methods and may be run individually through the scenario slot.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum BenchmarkScenario {
    Startup,
    Frame,
    Scroll,
    Create,
    Expand,
    Menu,
    Search,
    StartupWarm,
    StartupHot,
    StartupDirty,
    Drawer,
    FilterSort,
    ScrollTop,
    Tag,
    Trash,
    VersionHistory,
    Settings,
    SearchClear,
    MemoActions,
    // ---- §3-C device CUJ group — production anchors added alongside; media surfaces
    // require `--corpus device`; restricted members declare `limitations()`.
    EditorOpen,
    ReviewOpen,
    StatsOpen,
    GalleryScroll,
    ReelOpen,
    ImageViewerOpen,
    SyncCenterOpen,
    ShareCardRender,
    ConflictDialogShow,
    WidgetRefresh,
    LanShareOpen,
    /// A5 first-install onboarding: `pm clear` + `.lomo` wipe per iteration, then the
    /// production `DocumentsUI` grant → first reconcile → first card. Runner-appended to
    /// the startup plane under `--corpus device --backend saf`.
    StartupOnboarding,
    /// Five fresh SAF mounts, measuring grant confirmation through indexed first content.
    WorkspaceFirstIndex,
    /// Cold reopen through the first populated memo card, rather than the empty root shell.
    WorkspaceReopen,
    /// Measured baseline-profile collection journey (`BaselineProfileRule.collect`). Not a
    /// measurement scenario — it emits `*-baseline-prof.txt`/`-startup-prof.txt` artifacts
    /// instead of benchmark metrics and joins no sweep; `perf device profile` invokes it.
    ProfileGen,
    /// Long continuous fling crossing 3+ 30-item paging boundaries.
    ScrollLongPaging,
    /// Open a specific photo card after clearing thumbnail and process caches.
    FeedColdScroll,
    /// Return to that photo card after a minute away from the feed.
    FeedRevisit,
    /// Cold-cache gallery scroll without thumbnail warmup.
    GalleryColdScroll,
    /// Gallery revisit after a minute outside the measured interval.
    GalleryRevisit,
    /// Feed scroll concurrent with dirty-workspace reconcile work.
    ScrollUnderBackgroundLoad,
    /// Direct-only scroll with a fresh local S3 namespace per iteration.
    ScrollDuringSync,
    /// Direct-only scroll during a guarded move of a generated orphan into media trash.
    ScrollDuringMediaSweep,
    /// Character-by-character typing with newlines and draft autosave settle window.
    EditorTypingAutosave,
    /// Touch a visible AOSP `LatinIME` keyboard on the explicitly selected test device.
    EditorImeAutosave,
    /// Cold Tantivy search covering short prefixes, pinyin, and CJK queries.
    SearchPrefixFuzzy,
}

impl BenchmarkScenario {
    pub const ALL: [Self; 7] = [
        Self::Startup,
        Self::Frame,
        Self::Scroll,
        Self::Create,
        Self::Expand,
        Self::Menu,
        Self::Search,
    ];

    /// Startup plane for `perf device`: clean cold + warm + hot. `startupDirty` is appended
    /// by the runner only when an injected corpus exists to dirty — a dirty-start measurement
    /// on an empty workspace would fabricate a B1 claim.
    pub const DEVICE_STARTUP: [Self; 3] = [Self::Startup, Self::StartupWarm, Self::StartupHot];

    /// CUJ plane for `perf device`: the original zero-anchor-cost set plus the §3-C
    /// group whose anchors ship with this extension. Restricted members stay in the
    /// sweep — they measure their reachable sub-path and annotate the report.
    pub const DEVICE_CUJ: [Self; 26] = [
        Self::Drawer,
        Self::FilterSort,
        Self::ScrollTop,
        Self::Tag,
        Self::Trash,
        Self::VersionHistory,
        Self::Settings,
        Self::SearchClear,
        Self::MemoActions,
        Self::EditorOpen,
        Self::ReviewOpen,
        Self::StatsOpen,
        Self::GalleryScroll,
        Self::ReelOpen,
        Self::ImageViewerOpen,
        Self::SyncCenterOpen,
        Self::ShareCardRender,
        Self::ConflictDialogShow,
        Self::WidgetRefresh,
        Self::LanShareOpen,
        Self::ScrollLongPaging,
        Self::GalleryColdScroll,
        Self::GalleryRevisit,
        Self::ScrollUnderBackgroundLoad,
        Self::EditorTypingAutosave,
        Self::SearchPrefixFuzzy,
    ];

    /// Only run these as explicitly named journeys on an isolated Direct corpus.
    pub const DIRECT_CUJ: [Self; 2] = [Self::ScrollDuringSync, Self::ScrollDuringMediaSweep];

    /// Every scenario this enum can name — parse allowlist for the scenario slot.
    pub const NAMED: [Self; 45] = [
        Self::Startup,
        Self::Frame,
        Self::Scroll,
        Self::Create,
        Self::Expand,
        Self::Menu,
        Self::Search,
        Self::StartupWarm,
        Self::StartupHot,
        Self::StartupDirty,
        Self::StartupOnboarding,
        Self::WorkspaceFirstIndex,
        Self::WorkspaceReopen,
        Self::Drawer,
        Self::FilterSort,
        Self::ScrollTop,
        Self::Tag,
        Self::Trash,
        Self::VersionHistory,
        Self::Settings,
        Self::SearchClear,
        Self::MemoActions,
        Self::EditorOpen,
        Self::ReviewOpen,
        Self::StatsOpen,
        Self::GalleryScroll,
        Self::ReelOpen,
        Self::ImageViewerOpen,
        Self::SyncCenterOpen,
        Self::ShareCardRender,
        Self::ConflictDialogShow,
        Self::WidgetRefresh,
        Self::LanShareOpen,
        Self::ProfileGen,
        Self::EditorImeAutosave,
        Self::ScrollDuringSync,
        Self::ScrollDuringMediaSweep,
        Self::ScrollLongPaging,
        Self::FeedColdScroll,
        Self::FeedRevisit,
        Self::GalleryColdScroll,
        Self::GalleryRevisit,
        Self::ScrollUnderBackgroundLoad,
        Self::EditorTypingAutosave,
        Self::SearchPrefixFuzzy,
    ];

    #[must_use]
    pub const fn name(self) -> &'static str {
        match self {
            Self::Startup => "startup",
            Self::Frame => "frame",
            Self::Scroll => "scroll",
            Self::Create => "create",
            Self::Expand => "expand",
            Self::Menu => "menu",
            Self::Search => "search",
            Self::StartupWarm => "startupWarm",
            Self::StartupHot => "startupHot",
            Self::StartupDirty => "startupDirty",
            Self::Drawer => "drawer",
            Self::FilterSort => "filterSort",
            Self::ScrollTop => "scrollTop",
            Self::Tag => "tag",
            Self::Trash => "trash",
            Self::VersionHistory => "versionHistory",
            Self::Settings => "settings",
            Self::SearchClear => "searchClear",
            Self::MemoActions => "memoActions",
            Self::EditorOpen => "editorOpen",
            Self::ReviewOpen => "reviewOpen",
            Self::StatsOpen => "statsOpen",
            Self::GalleryScroll => "galleryScroll",
            Self::ReelOpen => "reelOpen",
            Self::ImageViewerOpen => "imageViewerOpen",
            Self::SyncCenterOpen => "syncCenterOpen",
            Self::ShareCardRender => "shareCardRender",
            Self::ConflictDialogShow => "conflictDialogShow",
            Self::WidgetRefresh => "widgetRefresh",
            Self::LanShareOpen => "lanShareOpen",
            Self::StartupOnboarding => "startupOnboarding",
            Self::WorkspaceFirstIndex => "workspaceFirstIndex",
            Self::WorkspaceReopen => "workspaceReopen",
            Self::ProfileGen => "profileGen",
            Self::ScrollLongPaging => "scrollLongPaging",
            Self::FeedColdScroll => "feedColdScroll",
            Self::FeedRevisit => "feedRevisit",
            Self::GalleryColdScroll => "galleryColdScroll",
            Self::GalleryRevisit => "galleryRevisit",
            Self::ScrollUnderBackgroundLoad => "scrollUnderBackgroundLoad",
            Self::ScrollDuringSync => "scrollDuringSync",
            Self::ScrollDuringMediaSweep => "scrollDuringMediaSweep",
            Self::EditorTypingAutosave => "editorTypingAutosave",
            Self::EditorImeAutosave => "editorImeAutosave",
            Self::SearchPrefixFuzzy => "searchPrefixFuzzy",
        }
    }

    /// Evidence-scope caveats the device report must attach to a scenario's result block —
    /// never a success substitute: they keep emulator-visible restrictions on the measured
    /// numbers instead of silently scoping them.
    #[must_use]
    pub const fn limitations(self) -> &'static [&'static str] {
        match self {
            Self::LanShareOpen => &[
                "emulator_limited: single-device memo-menu to LAN-share page-open frames only. \
                 Two-device discovery and transfer are covered separately by @lan_pair.",
            ],
            Self::WidgetRefresh => &[
                "restricted: foreground frames around an explicit ping to LomoWidgetReceiver. \
                 widgetReceiverMs measures delivery on the widget main thread, which may be \
                 reused. No host binding, APPWIDGET_UPDATE or RemoteViews rendering.",
            ],
            Self::SyncCenterOpen => &[
                "Direct workspace, from settings to a loaded overview and the empty conflicts pane.",
            ],
            Self::ConflictDialogShow => &[
                "Direct workspace with one open Markdown conflict from a loopback WebDAV server. \
                 Cold launch to dialog and tap to visible diff are measured separately. \
                 The dialog is dismissed without applying a resolution.",
            ],
            Self::ShareCardRender => &[
                "scope: opens the Sharesheet and verifies a newly published PNG per attempt \
                 outside frame measurement. Excludes resolver frames, recipient selection \
                 and delivery. Requires a debuggable installation.",
            ],
            Self::ScrollUnderBackgroundLoad => &[
                "Foreground gestures overlap local reconciliation. Remote transfers and media \
                 deletion are outside this workload.",
            ],
            Self::ScrollDuringSync => &[
                "Direct corpus, document-only S3 cycles via adb reverse. The local fixture \
                 verifies all uploaded documents including any unmeasured warmup cycles.",
            ],
            Self::ScrollDuringMediaSweep => &[
                "Yearly Direct corpus, draft guards protect all seeded images. One disposable \
                 orphan moves to recoverable trash per sweep. No permanent deletion.",
            ],
            Self::EditorTypingAutosave => &[
                "Individual Android key events exercise text editing and newline handling. \
                 Draft visibility includes debounce and polling. IME composition is not timed.",
            ],
            Self::EditorImeAutosave => &[
                "AOSP LatinIME, US English portrait layout. Dispatch is the keyboard's touch down. \
                 Release to save includes input-method processing and app debounce. \
                 No candidate selection or other language layouts are measured.",
            ],
            Self::SearchPrefixFuzzy => &[
                "The index is cleared before launch. First-hit latency includes search debounce \
                 and result observation. Automatic warmup may start before the first keystroke.",
            ],
            Self::FeedColdScroll => &[
                "Process and derived caches are cold. feedFirstImageFirstMs spans launch through \
                 observation of the decoded photo. feedScrollDoFrameMs covers scrolling only.",
            ],
            Self::FeedRevisit => &[
                "After 61 seconds in settings, feedFirstImageFirstMs spans the return tap through \
                 observation of the same decoded photo. Elapsed time does not imply a cache miss.",
            ],
            Self::GalleryColdScroll | Self::GalleryRevisit => &[
                "Whole-journey timing includes navigation. galleryReleaseToImageMs starts at the \
                 app's receipt of the gallery tap release and includes accessibility observation. \
                 galleryScrollDoFrameMs covers only main-thread callbacks during scrolling.",
            ],
            // Exhaustive on purpose: a new scenario must decide its evidence caveats
            // instead of silently inheriting "none".
            Self::Startup
            | Self::Frame
            | Self::Scroll
            | Self::Create
            | Self::Expand
            | Self::Menu
            | Self::Search
            | Self::StartupWarm
            | Self::StartupHot
            | Self::StartupDirty
            | Self::Drawer
            | Self::FilterSort
            | Self::ScrollTop
            | Self::Tag
            | Self::Trash
            | Self::VersionHistory
            | Self::Settings
            | Self::SearchClear
            | Self::MemoActions
            | Self::EditorOpen
            | Self::ReviewOpen
            | Self::StatsOpen
            | Self::GalleryScroll
            | Self::ReelOpen
            | Self::ImageViewerOpen
            | Self::StartupOnboarding
            | Self::WorkspaceFirstIndex
            | Self::WorkspaceReopen
            | Self::ProfileGen
            | Self::ScrollLongPaging => &[],
        }
    }

    /// Whether the scenario's evidence is emulator-limited by construction — surfaced as a
    /// boolean on the result block so tooling can filter without parsing prose.
    #[must_use]
    pub const fn emulator_limited(self) -> bool {
        matches!(self, Self::LanShareOpen)
    }

    pub(super) const fn is_main_launch(self) -> bool {
        matches!(
            self,
            Self::Startup | Self::StartupWarm | Self::StartupHot | Self::StartupDirty
        )
    }

    pub(super) fn is_device_cuj(self) -> bool {
        Self::DEVICE_CUJ.contains(&self)
            || Self::DIRECT_CUJ.contains(&self)
            || self.needs_staged_input()
    }

    pub(super) const fn needs_staged_input(self) -> bool {
        matches!(
            self,
            Self::EditorImeAutosave | Self::FeedColdScroll | Self::FeedRevisit
        )
    }

    pub(super) const fn needs_sync_session(self) -> bool {
        matches!(self, Self::SyncCenterOpen | Self::ConflictDialogShow)
    }

    /// Resolves a scenario name to its variant; unknown names return `None` so callers can
    /// keep their own usage/error wording.
    #[must_use]
    pub fn parse(name: &str) -> Option<Self> {
        Self::NAMED
            .iter()
            .copied()
            .find(|scenario| scenario.name() == name)
    }
}

/// Parses the optional `[scenario]` slot of `android benchmark`.
///
/// The Justfile recipe always forwards its default ABI token in this position, so an ABI
/// selector also resolves to all scenarios — the instrumented test APK is universal and the
/// ABI slot is documented unused.
///
/// # Errors
/// Unknown scenario names fail closed.
pub fn benchmark_scenarios(argument: Option<&String>) -> Result<Vec<BenchmarkScenario>> {
    match argument.map(String::as_str) {
        None | Some("all") => Ok(BenchmarkScenario::ALL.to_vec()),
        Some(name) => match BenchmarkScenario::parse(name) {
            Some(scenario) if scenario.needs_staged_input() => {
                bail!("{name} requires just perf device cuj --corpus device --scenario {name}")
            }
            Some(scenario)
                if BenchmarkScenario::DIRECT_CUJ.contains(&scenario)
                    || scenario.needs_sync_session() =>
            {
                bail!(
                    "{name} requires just perf device cuj --corpus device --backend direct --scenario {name}"
                )
            }
            Some(scenario) => Ok(vec![scenario]),
            None if Abi::parse_selector(name).is_ok() => Ok(BenchmarkScenario::ALL.to_vec()),
            None => bail!("unknown android benchmark scenario: {name}"),
        },
    }
}

pub const BENCHMARK_MODULE: &str = "apps/android/benchmark";
pub const BENCHMARK_PACKAGE: &str = "com.lomo.benchmark";
pub const BENCHMARK_CLASS: &str = "com.lomo.benchmark.LomoMacrobenchmark";
pub const BENCHMARK_TARGET_PACKAGE: &str = "com.lomo.app";
pub const BENCHMARK_SUPPRESSED_ERRORS: [&str; 2] = ["EMULATOR", "DEBUGGABLE"];
/// AGP pinned by the standalone benchmark module, independent of the Kotlin bridge.
const BENCHMARK_AGP: &str = "9.5.1";

/// Redirected Gradle build directory of the benchmark module (`layout.buildDirectory` in its
/// `build.gradle.kts` resolves to `target/lomo/build/android-benchmark/gradle`).
pub fn benchmark_harness_build_dir(workspace: &Workspace) -> PathBuf {
    workspace
        .root
        .join(BENCHMARK_MODULE)
        .join("../../../target/lomo/build/android-benchmark/gradle")
}

/// Compiles the instrumented-test APK (`assembleDebugAndroidTest`) without a device — the
/// CI-verifiable half of the P-60 harness. Scenario execution still requires
/// `just build android benchmark` on an attached device; this only proves the harness itself
/// configures, compiles and packages.
///
/// # Errors
/// Missing `gradle`, a failing harness build, or an absent androidTest APK all fail closed.
pub fn benchmark_harness_assemble(workspace: &Workspace) -> Result<()> {
    let gradle = gradle_command(workspace)?;
    let mut command = Command::new(&gradle);
    command
        .current_dir(workspace.root.join(BENCHMARK_MODULE))
        .args(["assembleDebugAndroidTest", "--console=plain"]);
    run(&mut command).context("android benchmark harness assembleDebugAndroidTest failed")?;
    let outputs = benchmark_harness_build_dir(workspace).join("outputs/apk/androidTest");
    let apks = find_files(&outputs, "apk")?;
    ensure!(
        !apks.is_empty(),
        "benchmark harness assembled no androidTest APK under {}",
        outputs.display()
    );
    for apk in &apks {
        crate::util::emit_stderr(format_args!(
            "xtask: benchmark harness androidTest APK at {}",
            apk.display()
        ));
    }
    Ok(())
}

/// Runs the `AndroidX` Macrobenchmark harness on the attached device.
///
/// The flow is fail-closed: no attached device aborts before any metric exists unless
/// `boot` opts into provisioning the pinned redroid container; the debug APK
/// is rebuilt for the device's primary ABI so measured artifacts match current sources; the
/// Gradle harness runs each scenario as a separate instrumented test method; and the androidx
/// `*-benchmarkData.json` files are parsed into one `android-benchmark.v1.json` summary whose
/// `measurement` block permanently records the emulator/debuggable suppression.
///
/// # Errors
/// Missing adb/device, APK build/install failure, missing `gradle`, a failing instrumented
/// test, or absent benchmark output all propagate as errors — the command never reports a
/// scenario it did not execute.
pub fn benchmark(
    workspace: &Workspace,
    scenarios: &[BenchmarkScenario],
    boot: Option<DeviceBoot>,
) -> Result<Value> {
    ensure!(
        !scenarios.is_empty(),
        "android benchmark requires at least one scenario"
    );
    let adb = adb_program(workspace)?;
    let report_dir = workspace.reports_dir().join("android-benchmark");
    if report_dir.exists() {
        fs::remove_dir_all(&report_dir)
            .with_context(|| format!("failed to reset {}", report_dir.display()))?;
    }
    fs::create_dir_all(&report_dir)
        .with_context(|| format!("failed to create {}", report_dir.display()))?;

    let serial = resolve_serial(&adb, boot, "benchmark")?;
    let device = device_facts(&adb, &serial)?;
    crate::util::emit_stderr(format_args!(
        "xtask: android benchmark on {serial} ({} api={} abi={})",
        device.model,
        device.api_level,
        device.abi.android_name()
    ));
    let frame_timeline = frame_timeline_capable(&device.fingerprint, &device.hardware);
    // Measure the artifact built from current sources: rebuild the debug APK for the
    // device's primary ABI rather than trusting a previously published universal APK.
    let apk = build(workspace, AndroidVariant::Debug, &[device.abi])?;
    let apk_sha256 = crate::util::file_sha256(&apk)?;
    adb_install(&adb, &serial, &apk)?;

    let gradle = gradle_command(workspace)?;
    let module_root = workspace.root.join(BENCHMARK_MODULE);
    let harness_build = benchmark_harness_build_dir(workspace);

    let mut scenario_results = Vec::with_capacity(scenarios.len());
    for scenario in scenarios {
        let mut command = Command::new(&gradle);
        command
            .env("ANDROID_SERIAL", &serial)
            .current_dir(&module_root)
            .args(["connectedDebugAndroidTest", "--console=plain"])
            .arg(format!(
                "-Pandroid.testInstrumentationRunnerArguments.class={BENCHMARK_CLASS}#{}",
                scenario.name()
            ));
        configure_benchmark_measurement(&mut command, frame_timeline, None);
        let before = benchmark_artifact_snapshot(&harness_build)?;
        run(&mut command).with_context(|| {
            format!(
                "instrumented {} benchmark failed on {serial} (see {} for the Gradle log)",
                scenario.name(),
                harness_build.display()
            )
        })?;
        let raw =
            collect_benchmark_outputs(&harness_build, &report_dir, scenario.name(), true, &before)?;
        let summary = measured_benchmark(&adb, &serial, &raw, *scenario, frame_timeline)?;
        scenario_results.push(summary);
    }

    let report = serde_json::json!({
        "schema_version": 1,
        "kind": "androidx_macrobenchmark",
        "git_revision": git_revision(workspace)?,
        "measurement": {
            "target_package": BENCHMARK_TARGET_PACKAGE,
            "harness_package": BENCHMARK_PACKAGE,
            "harness_module": BENCHMARK_MODULE,
            "harness_build_dir": harness_build,
            "channel": benchmark_channel(frame_timeline),
            "compilation_mode": benchmark_compilation_mode(frame_timeline),
            "agp": BENCHMARK_AGP,
            "suppressed_errors": BENCHMARK_SUPPRESSED_ERRORS,
            "accuracy_note": "Compilation mode is the AndroidX request. The device may use a different ART compiler filter. See each scenario's dexopt_after. Debug emulator traces cannot establish physical display deadlines.",
        },
        "device": {
            "serial": serial,
            "model": device.model,
            "api_level": device.api_level.parse::<u32>().context("invalid device Android API level")?,
            "abilist": device.abilist,
        },
        "apk": apk,
        "apk_sha256": apk_sha256,
        "scenarios": scenario_results,
    });
    let report_path = report_dir.join("android-benchmark.v1.json");
    let pretty = serde_json::to_string_pretty(&report)
        .context("failed to serialize android benchmark report")?;
    fs::write(&report_path, format!("{pretty}\n"))
        .with_context(|| format!("failed to write {}", report_path.display()))?;
    crate::util::emit_stderr(format_args!("xtask: wrote {}", report_path.display()));
    Ok(report)
}

pub fn adb_program(workspace: &Workspace) -> Result<PathBuf> {
    let adb = workspace.android_sdk.join("platform-tools/adb");
    if adb.is_file() {
        return Ok(adb);
    }
    // Fall back to PATH so developer machines without the pinned SDK path still work.
    let probe = Command::new("adb").arg("version").output();
    match probe {
        Ok(output) if output.status.success() => Ok(PathBuf::from("adb")),
        _ => bail!("adb not found at {} or on PATH", adb.display()),
    }
}

/// Every serial in `adb devices` state `device`. A serial is a *transport*, not a
/// device identity — redroid's adbd registers twice (emulator transport `emulator-<n>`
/// plus the published TCP `host:port`), so the list feeds [`device_identities`].
fn adb_device_serials(adb: &Path) -> Result<Vec<String>> {
    let mut command = Command::new(adb);
    command.arg("devices");
    let devices = text_output(&mut command).context("adb devices failed")?;
    Ok(devices
        .lines()
        .filter_map(|line| {
            let mut parts = line.split_whitespace();
            match (parts.next(), parts.next()) {
                (Some(serial), Some("device")) if !serial.is_empty() && serial != "List" => {
                    Some(serial.to_owned())
                }
                _ => None,
            }
        })
        .collect())
}

/// Kernel boot identity of a device: `/proc/sys/kernel/random/boot_id` changes on
/// every boot and differs across machines, so serials reporting the same value are
/// transports into one OS instance. A serial that cannot answer is its own identity —
/// a flapping device must surface in ambiguity errors, never vanish silently.
fn device_boot_id(adb: &Path, serial: &str) -> String {
    adb_shell_text(adb, serial, &["cat", "/proc/sys/kernel/random/boot_id"]).map_or_else(
        |_| format!("unreachable:{serial}"),
        |value| value.trim().to_owned(),
    )
}

/// Groups `(serial, boot_id)` pairs by machine identity and picks each group's
/// canonical serial: the `host:port` transport when present, else the first seen.
///
/// redroid's dual registration (`emulator-5554` + `127.0.0.1:5555`) collapses into a
/// single entry; the `host:port` form wins inside a group because it is the published,
/// stable transport the documentation and `wait_booted` polling standardize on.
#[must_use]
pub fn deduplicate_device_serials(
    serials: impl IntoIterator<Item = (String, String)>,
) -> Vec<String> {
    // (boot_id, fallback serial, preferred `host:port` serial)
    let mut by_boot: Vec<(String, String, Option<String>)> = Vec::new();
    for (serial, boot_id) in serials {
        if let Some((_, _, tcp)) = by_boot.iter_mut().find(|(id, _, _)| id == &boot_id) {
            if serial.contains(':') {
                *tcp = Some(serial);
            }
        } else {
            let tcp = serial.contains(':').then(|| serial.clone());
            by_boot.push((boot_id, serial, tcp));
        }
    }
    by_boot
        .into_iter()
        .map(|(_, fallback, tcp)| tcp.unwrap_or(fallback))
        .collect()
}

/// Attached devices deduplicated to one canonical serial per machine.
fn attached_device_serials(adb: &Path) -> Result<Vec<String>> {
    let pairs = adb_device_serials(adb)?
        .into_iter()
        .map(|serial| (serial.clone(), device_boot_id(adb, &serial)))
        .collect::<Vec<_>>();
    Ok(deduplicate_device_serials(pairs))
}

pub fn adb_getprop(adb: &Path, serial: &str, key: &str) -> Result<String> {
    let mut command = Command::new(adb);
    command.args(["-s", serial, "shell", "getprop", key]);
    text_output(&mut command)
        .map(|value| value.trim().to_owned())
        .with_context(|| format!("adb getprop {key} failed on {serial}"))
}

/// `adb -s <serial> shell <args>` returning stdout; callers compose their own shell string
/// when they need quoting (`sh -c '...'` counts as one argv element).
pub fn adb_shell_text(adb: &Path, serial: &str, args: &[&str]) -> Result<String> {
    let mut command = Command::new(adb);
    command.arg("-s").arg(serial).arg("shell").args(args);
    text_output(&mut command).with_context(|| format!("adb shell {args:?} failed on {serial}"))
}

/// Installs the application and verifies its user-0 storage was actually prepared.
///
/// # Errors
///
/// Rejects installation failure or unavailable CE/DE app data directories, including an
/// installer reporting success while its data-preparation service is frozen.
pub fn adb_install(adb: &Path, serial: &str, apk: &Path) -> Result<()> {
    let mut command = Command::new(adb);
    command
        .args(["-s", serial, "install", "-r"])
        .arg(apk.as_os_str());
    run(&mut command)
        .with_context(|| format!("failed to install {} on {serial}", apk.display()))?;
    // An ordinary adb shell cannot stat private app directories on Android. For
    // a debuggable app run the same CE/DE checks as the installed application.
    let root = adb_shell_text(adb, serial, &["id", "-u"])?.trim() == "0";
    for storage in ["user", "user_de"] {
        let directory = format!("/data/{storage}/0/{BENCHMARK_TARGET_PACKAGE}");
        let probe: &[&str] = if root {
            &["test", "-d", &directory]
        } else {
            &["run-as", BENCHMARK_TARGET_PACKAGE, "test", "-d", &directory]
        };
        adb_shell_text(adb, serial, probe).with_context(|| {
            format!("install reported success but app data directory is unavailable: {directory} on {serial}")
        })?;
    }
    Ok(())
}

pub fn gradle_command(workspace: &Workspace) -> Result<PathBuf> {
    let probe = Command::new("gradle").arg("--version").output();
    match probe {
        Ok(output) if output.status.success() => Ok(PathBuf::from("gradle")),
        _ => bail!(
            "android benchmark requires a `gradle` binary on PATH (the instrumented-test harness lives in {} and is not part of the Kotlin toolchain project)",
            workspace.root.join(BENCHMARK_MODULE).display()
        ),
    }
}

/// Capture host-side evidence before starting one instrumented method. The same device
/// and scenario can reuse a pathname across runs, including different compilation modes.
///
/// # Errors
/// Propagates directory traversal, metadata and hashing failures.
pub fn benchmark_artifact_snapshot(
    harness_build: &Path,
) -> Result<BTreeMap<PathBuf, AndroidArtifactStamp>> {
    artifact_snapshot(harness_build, |path| {
        path.file_name()
            .and_then(|name| name.to_str())
            .is_some_and(|name| {
                [
                    "-benchmarkData.json",
                    ".perfetto-trace",
                    "-gfxinfo.txt",
                    "-framestats.txt",
                    "-meminfo.txt",
                ]
                .iter()
                .any(|suffix| name.ends_with(suffix))
            })
    })
}

/// Copy only fresh artifacts carrying this scenario and benchmark class.
///
/// # Errors
/// Rejects skipped runs, stale reports, duplicate results, incomplete traces and I/O errors.
pub fn collect_benchmark_outputs(
    harness_build: &Path,
    report_dir: &Path,
    scenario: &str,
    retain_traces: bool,
    before: &BTreeMap<PathBuf, AndroidArtifactStamp>,
) -> Result<Vec<PathBuf>> {
    let mut fresh = benchmark_artifact_snapshot(harness_build)?;
    // Touching or recopying the old result under the same name cannot establish a new run.
    fresh.retain(|path, stamp| {
        before
            .get(path)
            .is_none_or(|old| old.digest != stamp.digest)
    });
    let mut collected = Vec::new();
    for path in fresh.keys() {
        let Some(filename) = path
            .file_name()
            .and_then(|name| name.to_str())
            .filter(|name| name.ends_with("-benchmarkData.json"))
        else {
            continue;
        };
        let document: Value = serde_json::from_slice(&fs::read(path)?)
            .with_context(|| format!("{} is not valid benchmark JSON", path.display()))?;
        let benchmarks = document
            .get("benchmarks")
            .and_then(Value::as_array)
            .context("missing benchmarks array")?;
        if !benchmarks
            .iter()
            .any(|row| matches_benchmark(row, scenario))
        {
            continue;
        }
        ensure!(
            collected.is_empty(),
            "ambiguous benchmark outputs for {scenario}"
        );
        fs::create_dir_all(report_dir)?;
        if retain_traces {
            archive_profiler_traces(benchmarks, path, report_dir, scenario, &fresh)?;
        }
        let target = report_dir.join(format!("{scenario}-{filename}"));
        fs::copy(path, &target).with_context(|| {
            format!("failed to copy {} -> {}", path.display(), target.display())
        })?;
        for kind in ["gfxinfo", "framestats", "meminfo"] {
            let snapshot_name = format!("{scenario}-{kind}.txt");
            let source = path
                .parent()
                .context("benchmark output has no parent")?
                .join(&snapshot_name);
            if fresh.contains_key(&source) {
                let directory = report_dir.join("system");
                fs::create_dir_all(&directory)?;
                fs::copy(&source, directory.join(snapshot_name))?;
            }
        }
        collected.push(target);
    }
    ensure!(
        !collected.is_empty(),
        "no fresh benchmark output for {scenario}"
    );
    Ok(collected)
}

fn matches_benchmark(row: &Value, scenario: &str) -> bool {
    row.get("name").and_then(Value::as_str) == Some(scenario)
        && row.get("className").and_then(Value::as_str) == Some(BENCHMARK_CLASS)
}

/// `AndroidX` owns capture and lists each binary trace beside its benchmark JSON.
fn archive_profiler_traces(
    benchmarks: &[Value],
    source: &Path,
    report: &Path,
    scenario: &str,
    fresh: &BTreeMap<PathBuf, AndroidArtifactStamp>,
) -> Result<()> {
    for benchmark in benchmarks
        .iter()
        .filter(|row| matches_benchmark(row, scenario))
    {
        let repeats = benchmark
            .get("repeatIterations")
            .and_then(Value::as_u64)
            .filter(|&n| n > 0)
            .context("missing trace iteration count")?;
        let outputs = benchmark
            .get("profilerOutputs")
            .context("requested traces have no profilerOutputs")?;
        let mut traces = BTreeSet::new();
        for output in outputs
            .as_array()
            .context("profilerOutputs must be an array")?
        {
            if output.get("type").and_then(Value::as_str) != Some("PerfettoTrace") {
                continue;
            }
            let filename = output
                .get("filename")
                .and_then(Value::as_str)
                .context("PerfettoTrace has no filename")?;
            let relative = Path::new(filename);
            ensure!(
                !filename.is_empty()
                    && relative.components().count() == 1
                    && matches!(
                        relative.components().next(),
                        Some(std::path::Component::Normal(_))
                    ),
                "invalid profiler artifact filename {filename:?}"
            );
            let origin = source
                .parent()
                .context("benchmark artifact has no parent")?
                .join(relative);
            ensure!(
                filename.ends_with(".perfetto-trace")
                    && fresh.contains_key(&origin)
                    && fs::metadata(&origin)?.len() > 0,
                "missing, stale or empty trace {}",
                origin.display()
            );
            let stamp = fresh.get(&origin).context("missing trace digest")?;
            ensure!(
                traces.insert(&stamp.digest),
                "repeated trace for {scenario}: {filename}"
            );
            let directory = report.join("traces");
            fs::create_dir_all(&directory)?;
            fs::copy(&origin, directory.join(relative))
                .with_context(|| format!("failed to archive trace {}", origin.display()))?;
        }
        ensure!(
            u64::try_from(traces.len())? == repeats,
            "expected {repeats} independent traces for {scenario}, found {}",
            traces.len()
        );
    }
    Ok(())
}

/// Names a `BaselineProfileRule`-emitted artifact: aggregated `*-baseline-prof.txt` /
/// `*-startup-prof.txt`, their per-iteration `*-<label>.txt` variants and the profman dump
/// `*-primary.prof.txt`.
fn is_profile_artifact(path: &Path) -> bool {
    let is_txt = path
        .extension()
        .is_some_and(|extension| extension.eq_ignore_ascii_case("txt"));
    is_txt
        && path
            .file_name()
            .and_then(|name| name.to_str())
            .is_some_and(|name| {
                name.contains("-baseline-prof")
                    || name.contains("-startup-prof")
                    || name.contains("-primary.prof")
            })
}

/// Content and metadata from a single Android test output.
#[derive(Debug, Eq, PartialEq)]
pub struct AndroidArtifactStamp {
    modified: std::time::SystemTime,
    digest: String,
}

/// Captures content and modification evidence for profile artifacts.
///
/// Profile collections can rewrite a canonical name with identical rules.
///
/// # Errors
/// Propagates directory traversal failures.
pub fn profile_artifact_snapshot(
    harness_build: &Path,
) -> Result<BTreeMap<PathBuf, AndroidArtifactStamp>> {
    artifact_snapshot(harness_build, is_profile_artifact)
}

fn artifact_snapshot(
    harness_build: &Path,
    include: impl Fn(&Path) -> bool,
) -> Result<BTreeMap<PathBuf, AndroidArtifactStamp>> {
    let output_root = harness_build.join("outputs/connected_android_test_additional_output");
    let mut paths = BTreeMap::new();
    if !output_root.try_exists()? {
        return Ok(paths);
    }
    ensure!(
        fs::symlink_metadata(&output_root)?.is_dir(),
        "invalid test output root"
    );
    let mut pending = vec![output_root];
    while let Some(directory) = pending.pop() {
        for entry in fs::read_dir(&directory)
            .with_context(|| format!("failed to read {}", directory.display()))?
        {
            let entry = entry?;
            let path = entry.path();
            let kind = entry.file_type()?;
            ensure!(
                !kind.is_symlink(),
                "symlink in test output: {}",
                path.display()
            );
            if kind.is_dir() {
                pending.push(path);
            } else if kind.is_file() && include(&path) {
                let stamp = AndroidArtifactStamp {
                    modified: entry.metadata()?.modified()?,
                    digest: crate::util::file_sha256(&path)?,
                };
                paths.insert(path, stamp);
            }
        }
    }
    Ok(paths)
}

/// Copies new and overwritten profile artifacts from this collection into `report_dir`.
/// An unchanged artifact from the pre-run snapshot remains excluded.
///
/// # Errors
/// Propagates traversal/read/copy failures.
pub fn collect_profile_outputs(
    harness_build: &Path,
    report_dir: &Path,
    before: &BTreeMap<PathBuf, AndroidArtifactStamp>,
) -> Result<Vec<PathBuf>> {
    fs::create_dir_all(report_dir)
        .with_context(|| format!("failed to create {}", report_dir.display()))?;
    let mut collected = Vec::new();
    for (path, stamp) in profile_artifact_snapshot(harness_build)? {
        if before.get(&path) == Some(&stamp) {
            continue;
        }
        let file_name = path
            .file_name()
            .with_context(|| format!("{} has no file name", path.display()))?;
        let target = report_dir.join(file_name);
        fs::copy(&path, &target).with_context(|| {
            format!("failed to copy {} -> {}", path.display(), target.display())
        })?;
        collected.push(target);
    }
    collected.sort();
    Ok(collected)
}

/// Summarizes scalar and sampled measurements for a single benchmark scenario.
///
/// Preserves each metric's median, minimum, maximum and actual sample count.
///
/// # Errors
///
/// Rejects unreadable/malformed artifacts, missing metrics, invalid iteration counts and
/// partial samples; incomplete evidence cannot masquerade as a completed suite.
pub fn summarize_benchmark_files(paths: &[PathBuf], scenario: &str) -> Result<Value> {
    let mut metrics = serde_json::Map::new();
    let mut sampled_metrics = serde_json::Map::new();
    let mut files = Vec::with_capacity(paths.len());
    let mut iterations = None;
    for path in paths {
        let text = fs::read_to_string(path)
            .with_context(|| format!("failed to read {}", path.display()))?;
        let document: Value = serde_json::from_str(&text)
            .with_context(|| format!("{} is not valid benchmark JSON", path.display()))?;
        let benchmarks = document
            .get("benchmarks")
            .and_then(Value::as_array)
            .with_context(|| format!("{} carries no benchmarks array", path.display()))?;
        for benchmark in benchmarks {
            if benchmark.get("name").and_then(Value::as_str) != Some(scenario)
                || benchmark
                    .get("className")
                    .is_some_and(|class| class.as_str() != Some(BENCHMARK_CLASS))
            {
                continue;
            }
            ensure!(
                iterations.is_none(),
                "duplicate measurement for scenario {scenario}"
            );
            files.push(path.clone());
            let expected = benchmark
                .get("repeatIterations")
                .and_then(Value::as_u64)
                .filter(|count| *count > 0)
                .context("benchmark repeatIterations must be positive")?;
            iterations = Some(expected);
            metrics = read_metrics(benchmark, scenario, expected, false)?;
            sampled_metrics = read_metrics(benchmark, scenario, expected, true)?;
            validate_frame_counts(&document, benchmark)?;
            if scenario == BenchmarkScenario::ScrollLongPaging.name() {
                validate_paging_appends(benchmark)?;
            }
            if let Some(
                input @ (BenchmarkScenario::SearchPrefixFuzzy
                | BenchmarkScenario::FeedRevisit
                | BenchmarkScenario::GalleryColdScroll
                | BenchmarkScenario::GalleryRevisit
                | BenchmarkScenario::EditorTypingAutosave
                | BenchmarkScenario::EditorImeAutosave),
            ) = BenchmarkScenario::parse(scenario)
            {
                validate_input_intervals(input, benchmark, expected)?;
            }
        }
    }
    ensure!(
        !metrics.is_empty() || !sampled_metrics.is_empty(),
        "scenario {scenario} produced no benchmark metrics under {}",
        paths
            .first()
            .and_then(|path| path.parent())
            .map_or_else(|| "<none>".to_owned(), |dir| dir.display().to_string())
    );
    let mut summary = serde_json::json!({
        "name": scenario,
        "repeat_iterations": iterations,
        "metrics": metrics,
        "artifacts": files,
    });
    if !sampled_metrics.is_empty()
        && let Some(obj) = summary.as_object_mut()
    {
        obj.insert("sampled_metrics".to_owned(), Value::Object(sampled_metrics));
    }
    if let Some(benchmark) = BenchmarkScenario::parse(scenario) {
        validate_journey_evidence(benchmark, &summary)?;
    }
    Ok(summary)
}

// AndroidX derives the count and both timings from the same frames. Pooled
// percentiles cannot detect observations moved between measured iterations.
fn validate_frame_counts(document: &Value, benchmark: &Value) -> Result<()> {
    let counts = benchmark
        .pointer("/metrics/frameCount/runs")
        .and_then(Value::as_array);
    let samples = |name| {
        benchmark
            .pointer(&format!("/sampledMetrics/{name}/runs"))
            .and_then(Value::as_array)
    };
    let cpu = samples("frameDurationCpuMs");
    let overruns = samples("frameOverrunMs");
    if counts.is_none() && cpu.is_none() && overruns.is_none() {
        return Ok(());
    }
    let sdk = document
        .pointer("/context/build/version/sdk")
        .and_then(Value::as_u64)
        .filter(|level| *level > 0)
        .context("missing device SDK for frame timings")?;
    let counts = counts.context("missing frameCount measurements")?;
    let cpu = cpu.context("missing frameDurationCpuMs measurements")?;
    ensure!(
        overruns.is_some() == (sdk >= 31),
        "frameOverrunMs availability does not match API {sdk}"
    );
    for (index, count) in counts.iter().enumerate() {
        let recorded = count.as_f64().context("invalid frameCount")?;
        let frames = cpu
            .get(index)
            .and_then(Value::as_array)
            .context("missing frame timings")?;
        let expected = f64::from(u32::try_from(frames.len())?);
        ensure!(
            recorded.total_cmp(&expected).is_eq(),
            "frameCount in iteration {index} was {recorded}, found {expected} CPU timings"
        );
        ensure!(
            frames.iter().all(|ms| ms.as_f64().is_some_and(|v| v > 0.0)),
            "nonpositive frame duration in iteration {index}"
        );
        if let Some(runs) = overruns {
            ensure!(
                runs.get(index)
                    .and_then(Value::as_array)
                    .is_some_and(|run| run.len() == frames.len()),
                "frameOverrunMs count mismatch in iteration {index}"
            );
        }
    }
    Ok(())
}

fn validate_paging_appends(benchmark: &Value) -> Result<()> {
    let runs = benchmark
        .pointer("/sampledMetrics/pagingAppendNativeMs/runs")
        .and_then(Value::as_array)
        .context("missing forward append timings")?;
    for (index, run) in runs.iter().enumerate() {
        let times = run.as_array().context("invalid append timings")?;
        ensure!(
            times.len() >= 3
                && times
                    .iter()
                    .all(|time| time.as_f64().is_some_and(|ms| ms > 0.0)),
            "paging iteration {index} requires at least three timed appends"
        );
    }
    Ok(())
}

// A plausible aggregate can still pair input with a different iteration's rendering or engine call.
fn validate_input_intervals(
    scenario: BenchmarkScenario,
    raw: &Value,
    repetitions: u64,
) -> Result<()> {
    for iteration in 0..repetitions {
        let sample = |name: &str| {
            raw.pointer(&format!("/metrics/{name}/runs/{iteration}"))
                .and_then(Value::as_f64)
                .with_context(|| {
                    format!(
                        "missing {name} in {} iteration {iteration}",
                        scenario.name()
                    )
                })
        };
        let total = |name: &str, elapsed: f64| -> Result<()> {
            let observed = sample(name)?;
            ensure!(
                (elapsed - observed).abs() < 1e-6,
                "{name} iteration {iteration} intervals total {elapsed} ms, observed {observed} ms"
            );
            Ok(())
        };
        if matches!(
            scenario,
            BenchmarkScenario::GalleryColdScroll
                | BenchmarkScenario::GalleryRevisit
                | BenchmarkScenario::FeedRevisit
        ) {
            let prefix = if scenario == BenchmarkScenario::FeedRevisit {
                "feed"
            } else {
                "gallery"
            };
            total(
                &format!("{prefix}FirstImageFirstMs"),
                sample(&format!("{prefix}TapDeliveryMs"))?
                    + sample(&format!("{prefix}ReleaseToImageMs"))?,
            )?;
            continue;
        }
        if matches!(
            scenario,
            BenchmarkScenario::EditorTypingAutosave | BenchmarkScenario::EditorImeAutosave
        ) {
            if scenario == BenchmarkScenario::EditorImeAutosave {
                let touch = sample("draftImeTouchDurationMs")?;
                let release = sample("draftImeReleaseToRequestMs")?;
                ensure!(
                    touch > 0.0 && release > 0.0,
                    "missing IME touch or release in iteration {iteration}"
                );
                total("draftDispatchToRequestMs", touch + release)?;
            } else {
                ensure!(
                    raw.pointer("/metrics/draftImeTouchDurationMs").is_none()
                        && raw.pointer("/metrics/draftImeReleaseToRequestMs").is_none(),
                    "IME observations cannot stand in for an app key event"
                );
            }
            total(
                "draftVisibleOnDiskFirstMs",
                sample("draftKeyDispatchMs")? + sample("draftDispatchToDiskMs")?,
            )?;
            total(
                "draftDispatchToDiskMs",
                sample("draftDispatchToRequestMs")? + sample("draftRequestToDiskMs")?,
            )?;
            let keys = sample("draftTypedCharacters")?;
            ensure!(
                keys >= 2.0
                    && keys.fract() == 0.0
                    && raw
                        .pointer("/metrics/draftTypedCharacters/minimum")
                        .and_then(Value::as_f64)
                        == Some(keys)
                    && sample("draftMeanKeyIntervalMs")? <= sample("draftMaxKeyIntervalMs")?,
                "invalid typing burst for draft iteration {iteration}"
            );
        } else {
            total(
                "firstFuzzyToQueryMs",
                sample("firstFuzzyKeyDispatchMs")? + sample("firstFuzzyDispatchToQueryMs")?,
            )?;
            let page = sample("firstFuzzyNativePageMs")?;
            total(
                "firstFuzzyHitFirstMs",
                sample("firstFuzzyToQueryMs")?
                    + page
                    + sample("firstFuzzyQueryToDrawMs")?
                    + sample("firstFuzzyDrawToObserverMs")?,
            )?;
            // Warmup can finish before the first key. Its overlap belongs inside the native page.
            let overlap = sample("firstFuzzyWarmupOverlapMs")?;
            ensure!(
                (0.0..=page.min(sample("searchWarmupFirstMs")?)).contains(&overlap),
                "invalid search warmup overlap in iteration {iteration}"
            );
        }
    }
    Ok(())
}

const fn journey_requirements(
    scenario: BenchmarkScenario,
) -> Option<(u64, &'static [&'static str])> {
    use BenchmarkScenario as S;

    Some(match scenario {
        S::ScrollLongPaging => (5, &["pagingRowsAdvanced"]),
        S::FeedColdScroll => (3, &["coldCacheClearFirstMs", "feedFirstImageFirstMs"]),
        S::FeedRevisit => (
            3,
            &[
                "feedFirstImageFirstMs",
                "feedTapDeliveryMs",
                "feedReleaseToImageMs",
            ],
        ),
        S::GalleryColdScroll => (
            3,
            &[
                "coldCacheClearFirstMs",
                "galleryLaunchToFeedFirstMs",
                "galleryFirstImageFirstMs",
                "galleryTapDeliveryMs",
                "galleryReleaseToImageMs",
            ],
        ),
        S::GalleryRevisit => (
            3,
            &[
                "galleryFirstImageFirstMs",
                "galleryTapDeliveryMs",
                "galleryReleaseToImageMs",
            ],
        ),
        S::ScrollUnderBackgroundLoad => (3, &["reconcileOverlapMs"]),
        S::ScrollDuringSync => (3, &["syncOverlapMs"]),
        S::ScrollDuringMediaSweep => (3, &["mediaSweepOverlapMs"]),
        S::EditorTypingAutosave | S::EditorImeAutosave => (
            5,
            &[
                "draftVisibleOnDiskFirstMs",
                "draftKeyDispatchMs",
                "draftDispatchToDiskMs",
                "draftDispatchToRequestMs",
                "draftRequestToDiskMs",
                "draftTypedCharacters",
                "draftMeanKeyIntervalMs",
                "draftMaxKeyIntervalMs",
            ],
        ),
        S::SearchPrefixFuzzy => (
            3,
            &[
                "coldCacheClearFirstMs",
                "firstFuzzyHitFirstMs",
                "firstFuzzyToQueryMs",
                "firstFuzzyKeyDispatchMs",
                "firstFuzzyDispatchToQueryMs",
                "firstFuzzyNativePageMs",
                "firstFuzzyQueryToDrawMs",
                "firstFuzzyDrawToObserverMs",
                "searchWarmupFirstMs",
            ],
        ),
        S::Menu | S::FilterSort => (5, &["firstOpenFirstMs", "repeatOpenFirstMs"]),
        S::WidgetRefresh => (5, &["widgetReceiverMs"]),
        S::ShareCardRender => (5, &["shareMenuToChooserFirstMs"]),
        S::SyncCenterOpen => (5, &["conflictsTabToPaneFirstMs"]),
        S::ConflictDialogShow => (
            5,
            &[
                "conflictLaunchToDialogFirstMs",
                "conflictExpandToDiffFirstMs",
            ],
        ),
        S::Frame
        | S::Scroll
        | S::Create
        | S::Expand
        | S::Search
        | S::Drawer
        | S::ScrollTop
        | S::Tag
        | S::Trash
        | S::VersionHistory
        | S::Settings
        | S::SearchClear
        | S::MemoActions
        | S::EditorOpen
        | S::ReviewOpen
        | S::StatsOpen
        | S::GalleryScroll
        | S::ReelOpen
        | S::ImageViewerOpen
        | S::LanShareOpen => (5, &[]),
        S::Startup
        | S::StartupWarm
        | S::StartupHot
        | S::StartupDirty
        | S::StartupOnboarding
        | S::WorkspaceFirstIndex
        | S::WorkspaceReopen
        | S::ProfileGen => return None,
    })
}

fn validate_startup_evidence(scenario: BenchmarkScenario, summary: &Value) -> Result<()> {
    use BenchmarkScenario as S;

    let name = scenario.name();
    let count = if matches!(scenario, S::StartupDirty | S::StartupOnboarding) {
        3
    } else {
        5
    };
    ensure!(
        summary.get("repeat_iterations").and_then(Value::as_u64) == Some(count),
        "{name} requires {count} measured iterations"
    );
    let has = |key: &str| summary.pointer(&format!("/metrics/{key}")).is_some();
    let require = |key: &str| {
        ensure!(
            summary
                .pointer(&format!("/metrics/{key}/minimum"))
                .and_then(Value::as_f64)
                .is_some_and(|ms| ms > 0.0),
            "missing or nonpositive {name} measurement: {key}"
        );
        Ok(())
    };
    if scenario == S::WorkspaceFirstIndex {
        return require("workspaceFirstIndexFirstMs");
    }
    if scenario == S::WorkspaceReopen {
        return require("workspaceReopenFirstMs");
    }
    let card = "launchToFirstCardFirstMs";
    if has(card) {
        require(card)?;
    }
    if scenario == S::StartupOnboarding {
        require("onboardingToMainFirstMs")?;
    }
    let displayed = has("timeToInitialDisplayMs");
    ensure!(
        displayed != has("launchToReadyFirstMs"),
        "ambiguous {name} launch channel"
    );
    let cold = "coldStartToResumeMs";
    let warm = "warmStartToResumeMs";
    let hot = "hotStartToResumeMs";
    let modes = [cold, warm, hot].into_iter().filter(|key| has(key)).count();
    ensure!(
        modes == usize::from(displayed),
        "unexpected {name} launch modes"
    );
    if !displayed {
        ensure!(
            !has("timeToFullDisplayMs"),
            "unexpected display metric on the {name} application trace channel"
        );
        require("launchToReadyFirstMs")?;
        return Ok(());
    }
    require("timeToInitialDisplayMs")?;
    if scenario == S::StartupHot {
        ensure!(
            !has("timeToFullDisplayMs"),
            "hot launch recreated its activity"
        );
        require(hot)?;
        return Ok(());
    }
    require("timeToFullDisplayMs")?;
    if scenario == S::StartupWarm {
        require(warm)
    } else {
        require(cold)?;
        if has(card) {
            require("initialPageToReportMs")?;
        }
        Ok(())
    }
}

fn validate_journey_evidence(scenario: BenchmarkScenario, summary: &Value) -> Result<()> {
    use BenchmarkScenario as S;

    if scenario.is_main_launch()
        || matches!(
            scenario,
            S::StartupOnboarding | S::WorkspaceFirstIndex | S::WorkspaceReopen
        )
    {
        return validate_startup_evidence(scenario, summary);
    }
    let Some((repetitions, required)) = journey_requirements(scenario) else {
        return Ok(());
    };
    let name = scenario.name();
    ensure!(
        summary.get("repeat_iterations").and_then(Value::as_u64) == Some(repetitions),
        "{name} requires {repetitions} measured iterations"
    );
    let display = summary.pointer("/sampled_metrics/frameDurationCpuMs/samples");
    let application = summary.pointer("/metrics/appDoFrameSumMs/minimum");
    ensure!(
        display.is_some() != application.is_some(),
        "{name} requires frame evidence from exactly one measurement channel"
    );
    if let Some(minimum) = application {
        ensure!(
            minimum.as_f64().is_some_and(|ms| ms > 0.0),
            "{name} did not record application frames in every iteration"
        );
    }
    for metric in required {
        let minimum = summary
            .pointer(&format!("/metrics/{metric}/minimum"))
            .and_then(Value::as_f64)
            .with_context(|| format!("missing {name} evidence: {metric}"))?;
        ensure!(
            minimum > 0.0,
            "{name} has a nonpositive {metric} observation"
        );
        if scenario == S::ScrollLongPaging {
            ensure!(
                minimum >= 90.0,
                "{name} did not cross three 30-row page boundaries"
            );
        }
    }
    let frame_metric = if matches!(
        scenario,
        S::ScrollUnderBackgroundLoad | S::ScrollDuringSync | S::ScrollDuringMediaSweep
    ) {
        "underLoadDoFrameMs"
    } else if matches!(scenario, S::GalleryColdScroll | S::GalleryRevisit) {
        "galleryScrollDoFrameMs"
    } else if matches!(scenario, S::FeedColdScroll | S::FeedRevisit) {
        "feedScrollDoFrameMs"
    } else {
        return Ok(());
    };
    ensure!(
        summary
            .pointer(&format!("/sampled_metrics/{frame_metric}/samples"))
            .is_some(),
        "no {frame_metric} samples for {name}"
    );
    Ok(())
}

fn read_metrics(
    benchmark: &Value,
    scenario: &str,
    expected: u64,
    sampled: bool,
) -> Result<serde_json::Map<String, Value>> {
    let mut result = serde_json::Map::new();
    let group = if sampled { "sampledMetrics" } else { "metrics" };
    let Some(record) = benchmark.get(group) else {
        return Ok(result);
    };
    let metrics = record
        .as_object()
        .with_context(|| format!("invalid {group} for {scenario}"))?;
    for (name, metric) in metrics {
        let runs = metric
            .get("runs")
            .and_then(Value::as_array)
            .with_context(|| format!("scenario {scenario} metric {name} has no samples"))?;
        ensure!(
            u64::try_from(runs.len())? == expected,
            "scenario {scenario} metric {name} has incomplete samples: {}/{expected}",
            runs.len()
        );
        let mut observations = Vec::new();
        for run in runs {
            let values = if sampled {
                run.as_array()
                    .context("sampled run must be a list")?
                    .as_slice()
            } else {
                std::slice::from_ref(run)
            };
            ensure!(
                !values.is_empty(),
                "scenario {scenario} metric {name} has empty samples"
            );
            for raw in values {
                let sample = raw.as_f64().with_context(|| {
                    format!("scenario {scenario} metric {name} has a non-numeric sample")
                })?;
                if sampled && name.ends_with("DoFrameMs") {
                    ensure!(sample > 0.0, "invalid {name} frame duration for {scenario}");
                }
                observations.push(sample);
            }
        }
        observations.sort_unstable_by(f64::total_cmp);
        let fields: &[(&str, usize)] = if sampled {
            &[("P50", 50), ("P90", 90), ("P95", 95), ("P99", 99)]
        } else {
            &[("minimum", 0), ("median", 50), ("maximum", 100)]
        };
        let mut entry = serde_json::Map::new();
        let mut previous = f64::NEG_INFINITY;
        for &(field, percentile) in fields {
            let value = metric
                .get(field)
                .with_context(|| format!("missing {name} {field}"))?;
            let number = value
                .as_f64()
                .with_context(|| format!("non-numeric {name} {field}"))?;
            ensure!(number >= previous, "unordered {name} values at {field}");
            let observed = interpolated_percentile(&observations, percentile)?;
            ensure!(
                (number - observed).abs() <= observed.abs().max(1.0) * 1e-9,
                "{scenario} {name} {field} was {number}, raw samples give {observed}"
            );
            previous = number;
            entry.insert(field.to_ascii_lowercase(), value.clone());
        }
        entry.insert("runs".to_owned(), Value::from(runs.len()));
        entry.insert("samples".to_owned(), Value::from(observations.len()));
        result.insert(name.clone(), Value::Object(entry));
    }
    Ok(result)
}

// AndroidX reports linear interpolation over the pooled, sorted frame observations.
// Check the original samples, including fractional positions between adjacent frames.
fn interpolated_percentile(sorted: &[f64], percent: usize) -> Result<f64> {
    let scaled = sorted
        .len()
        .checked_sub(1)
        .and_then(|last| last.checked_mul(percent))
        .context("invalid benchmark sample count")?;
    let index = scaled / 100;
    let low = *sorted.get(index).context("percentile outside samples")?;
    let remainder = scaled % 100;
    if remainder == 0 {
        return Ok(low);
    }
    let high = *sorted
        .get(index + 1)
        .context("missing upper percentile sample")?;
    let fraction = f64::from(u8::try_from(remainder)?) / 100.0;
    Ok((high - low).mul_add(fraction, low))
}

pub fn measured_benchmark(
    adb: &Path,
    serial: &str,
    files: &[PathBuf],
    scenario: BenchmarkScenario,
    frame_timeline: bool,
) -> Result<Value> {
    let mut summary = summarize_benchmark_files(files, scenario.name())?;
    if scenario.is_main_launch() || scenario == BenchmarkScenario::StartupOnboarding {
        ensure!(
            summary.pointer("/metrics/timeToInitialDisplayMs").is_some() == frame_timeline,
            "{} launch measurements do not match the selected channel",
            scenario.name()
        );
    }
    if journey_requirements(scenario).is_some() || scenario == BenchmarkScenario::StartupOnboarding
    {
        ensure!(
            summary
                .pointer("/sampled_metrics/frameDurationCpuMs/p99")
                .is_some()
                == frame_timeline,
            "{} frame measurements do not match the selected channel",
            scenario.name()
        );
    }
    // Android can downgrade speed-profile to verify for debuggable packages. Sample after
    // each scenario, while its APK is still installed, outside every measurement interval.
    let dump = adb_shell_text(
        adb,
        serial,
        &["dumpsys", "package", BENCHMARK_TARGET_PACKAGE],
    )?;
    summary
        .as_object_mut()
        .context("invalid benchmark summary")?
        .insert("dexopt_after".to_owned(), base_apk_dexopt(&dump));
    Ok(summary)
}

fn base_apk_dexopt(dump: &str) -> Value {
    let package = format!("[{BENCHMARK_TARGET_PACKAGE}]");
    let mut lines = dump.lines().map(str::trim);
    let mut statuses = Vec::new();
    if lines.any(|line| line == "Dexopt state:")
        && lines.any(|line| line == package)
        && lines
            .find(|line| line.starts_with("path: "))
            .is_some_and(|path| path.ends_with("/base.apk"))
    {
        // Retain the ABI, filter and reason verbatim, without the installation path.
        for line in lines.take_while(|line| !line.is_empty() && !line.starts_with("path: ")) {
            if line.contains(": [status=") {
                statuses.push(line);
            }
        }
    }
    if statuses.is_empty() {
        serde_json::json!({"unavailable": "No base APK dexopt status in package dump"})
    } else {
        serde_json::json!({"abis": statuses})
    }
}

#[must_use]
pub const fn benchmark_compilation_mode(frame_timeline: bool) -> &'static str {
    if frame_timeline {
        "partialWarmup"
    } else {
        "none"
    }
}

pub fn configure_benchmark_measurement(
    command: &mut Command,
    frame_timeline: bool,
    explicit_mode: Option<&str>,
) {
    let mode = explicit_mode.unwrap_or_else(|| benchmark_compilation_mode(frame_timeline));
    command
        .arg(format!(
            "-Pandroid.testInstrumentationRunnerArguments.measurementChannel={}",
            benchmark_channel(frame_timeline)
        ))
        .arg(format!(
            "-Pandroid.testInstrumentationRunnerArguments.compilationMode={mode}"
        ));
    // Reel paging uses one single-image and one two-image memo. Give both
    // benchmark entry points the actual paths generated for the flat grant.
    for (index, path) in lomo_feasibility::device_image_paths().take(3).enumerate() {
        command.arg(format!(
            "-Pandroid.testInstrumentationRunnerArguments.deviceImage{index}={path}"
        ));
    }
}

pub fn git_revision(workspace: &Workspace) -> Result<String> {
    let mut command = Command::new("git");
    command
        .args(["rev-parse", "HEAD"])
        .current_dir(&workspace.root);
    let value = text_output(&mut command)?.trim().to_owned();
    if value.is_empty() {
        bail!("git revision is empty");
    }
    let mut status = Command::new("git");
    status
        .args(["status", "--porcelain"])
        .current_dir(&workspace.root);
    let porcelain = text_output(&mut status)?;
    if porcelain.trim().is_empty() {
        Ok(value)
    } else {
        Ok(format!("{value}-dirty"))
    }
}

// ---- Android UI interaction flows (UiAutomator2 BDD) ----

const DEVICE_BOOT_TIMEOUT: Duration = Duration::from_secs(180);

/// The pinned redroid image — a dated tag rather than `-latest`, so every provision
/// resolves the same AOSP build. Fully qualified: podman refuses unqualified short
/// names without a registries alias. Android 15 on purpose — the `16.0.0` image
/// crash-loops surfaceflinger under `SwiftShader` (redroid-doc#934) and its
/// `SystemServer` still hard-opens `/dev/ashmem`, absent on modern kernels.
const REDROID_IMAGE: &str = "docker.io/redroid/redroid:15.0.0_64only-250627";
/// The canonical container name; reused while running, recreated cold otherwise.
const REDROID_CONTAINER: &str = "lomo-redroid";
/// redroid publishes adbd over TCP; with `-p 5555:5555` its adb serial is this host:port.
/// Numeric IPv4 on purpose: `adb connect localhost` resolves `::1` first and fails
/// outright on IPv6-disabled hosts, and the serial adb records is the literal string.
const REDROID_SERIAL: &str = "127.0.0.1:5555";
/// Host property, not a code constant: `host` renders on the real GPU (faster,
/// verified on this setup); GPU-less hosts need `guest` (`SwiftShader`). The env
/// var carries the per-machine choice so the kernel arg never has to be edited.
const REDROID_GPU_MODE_ENV: &str = "LOMO_REDROID_GPU_MODE";

/// Device identity every report records identically across the device commands.
pub struct DeviceFacts {
    pub model: String,
    pub api_level: String,
    pub abilist: String,
    pub abi: Abi,
    /// `ro.build.fingerprint` — one half of the frame-timeline capability check.
    fingerprint: String,
    /// `ro.hardware` — `redroid` marks the container image.
    hardware: String,
}

pub fn device_facts(adb: &Path, serial: &str) -> Result<DeviceFacts> {
    let model = adb_getprop(adb, serial, "ro.product.model")?;
    let api_level = adb_getprop(adb, serial, "ro.build.version.sdk")?;
    let abilist = adb_getprop(adb, serial, "ro.product.cpu.abilist")?;
    let fingerprint = adb_getprop(adb, serial, "ro.build.fingerprint")?;
    let hardware = adb_getprop(adb, serial, "ro.hardware")?;
    let primary = abilist
        .split(',')
        .next()
        .filter(|value| !value.trim().is_empty())
        .with_context(|| format!("device {serial} reports empty ro.product.cpu.abilist"))?;
    let abi = Abi::parse(primary.trim())?;
    Ok(DeviceFacts {
        model,
        api_level,
        abilist,
        abi,
        fingerprint,
        hardware,
    })
}

/// Whether the image supplies the display frame timeline consumed by `AndroidX` frame metrics.
/// Redroid uses the same journeys with application trace metrics instead.
#[must_use]
pub fn frame_timeline_capable(fingerprint: &str, hardware: &str) -> bool {
    !(fingerprint.starts_with("redroid/") || hardware.trim() == "redroid")
}

/// Names the metric channel recorded in reports and passed to the shared `AndroidX` harness.
#[must_use]
pub const fn benchmark_channel(frame_timeline: bool) -> &'static str {
    if frame_timeline {
        "display_frames"
    } else {
        "application_trace"
    }
}

/// Locates the published debug APK for `abi` under `target/lomo/artifacts/android/debug` using the
/// canonical `<app>-<version>-<abi>` naming contract — the `--skip-build` input.
pub fn published_debug_apk(workspace: &Workspace, abi: Abi) -> Result<PathBuf> {
    let metadata = AppMetadata::load(workspace)?;
    let apk = workspace.apk_output_dir("debug").join(format!(
        "{}-{}-{}.apk",
        metadata.name,
        metadata.version,
        abi.android_name()
    ));
    ensure!(
        apk.is_file(),
        "--skip-build requires an existing debug APK at {}; run without it to rebuild",
        apk.display()
    );
    Ok(apk)
}

/// Waits for `wait-for-device` then `sys.boot_completed=1` on a serial already visible to
/// adb, bounded by `deadline`.
fn wait_booted(adb: &Path, serial: &str, deadline: Instant) -> Result<String> {
    let mut wait = Command::new(adb);
    wait.args(["-s", serial, "wait-for-device"]);
    run(&mut wait).context("adb wait-for-device failed")?;
    while Instant::now() < deadline {
        if adb_getprop(adb, serial, "sys.boot_completed").is_ok_and(|value| value == "1") {
            return Ok(serial.to_owned());
        }
        std::thread::sleep(Duration::from_secs(3));
    }
    bail!("device {serial} did not finish booting within {DEVICE_BOOT_TIMEOUT:?}")
}

/// The device-provisioning selection for a run: reuse an attached device, or provision
/// the one supported backend when the caller opted in.
#[derive(Clone, Copy, Debug)]
pub enum DeviceBoot {
    /// Provision the pinned redroid container and attach its adb-over-TCP serial.
    Redroid,
}

impl DeviceBoot {
    /// Stable evidence label for report options (`redroid`).
    #[must_use]
    pub const fn label(&self) -> &'static str {
        match self {
            Self::Redroid => "redroid",
        }
    }
}

/// Resolves the single device this run drives.
///
/// Selection order: an explicit `ANDROID_SERIAL` (must name an attached device — a
/// typo'd serial fails rather than silently provisioning or hitting another device),
/// then the deduplicated attached set, then `--redroid` provisioning. More than one
/// unique attached device without `ANDROID_SERIAL` fails closed: picking by `adb
/// devices` row order would make the target a coin toss.
pub fn resolve_serial(adb: &Path, boot: Option<DeviceBoot>, what: &str) -> Result<String> {
    if let Ok(selected) = std::env::var("ANDROID_SERIAL")
        && !selected.is_empty()
    {
        let serials = adb_device_serials(adb)?;
        ensure!(
            serials.contains(&selected),
            "ANDROID_SERIAL={selected} is not an attached device (attached: {})",
            serials.join(", ")
        );
        return Ok(selected);
    }
    let serials = attached_device_serials(adb)?;
    match serials.as_slice() {
        [serial] => return Ok(serial.clone()),
        [] => {}
        _ => bail!(
            "android {what} found multiple attached devices: {} — set ANDROID_SERIAL to \
             select one",
            serials.join(", ")
        ),
    }
    let Some(boot) = boot else {
        bail!(
            "android {what} requires an attached device (`adb devices` lists none); pass \
             --redroid to provision the pinned redroid container"
        );
    };
    match boot {
        DeviceBoot::Redroid => boot_redroid(adb),
    }
}

/// Provisions the pinned redroid container and waits for its adb serial. A running
/// container is reused as-is; a stopped one restarts cold (`--rm` + tmpfs `/data` keep
/// every start state-free, the container equivalent of `-no-snapshot-load`). Provisioning
/// needs a rootful engine — docker's daemon socket or rootful podman — so when the engine
/// accepts the run but init dies (rootless cannot run redroid), the error names the exact
/// sudo command instead of hanging on the boot wait.
fn boot_redroid(adb: &Path) -> Result<String> {
    let deadline = Instant::now() + DEVICE_BOOT_TIMEOUT;
    // A rootful container is invisible to a rootless engine's inspect but still answers
    // adb — attach before touching the engine so reuse never depends on privileges.
    Command::new(adb)
        .args(["connect", REDROID_SERIAL])
        .output()?;
    if let Some(serial) = adb_devices_matching(adb, REDROID_SERIAL)? {
        return wait_booted(adb, &serial, deadline);
    }
    let engine = redroid_engine()?;
    let gpu_mode = redroid_gpu_mode()?;
    let mut managed = redroid_running(engine)?;
    if !managed {
        managed = redroid_exists(engine)?;
        let mut provision = Command::new(engine);
        if managed {
            provision.args(["start", REDROID_CONTAINER]);
        } else {
            provision.args([
                "run",
                "-d",
                "--rm",
                "--privileged",
                "--name",
                REDROID_CONTAINER,
                "--tmpfs",
                "/data:rw,exec,size=2G",
                "-p",
                "5555:5555",
                REDROID_IMAGE,
                "androidboot.use_memfd=1",
            ]);
            // `host` renders on the real GPU (`--privileged` exposes /dev/dri);
            // GPU-less hosts set LOMO_REDROID_GPU_MODE=guest for SwiftShader.
            provision.arg(format!("androidboot.redroid_gpu_mode={gpu_mode}"));
            provision.args([
                "androidboot.redroid_width=1080",
                "androidboot.redroid_height=2400",
                "androidboot.redroid_dpi=420",
            ]);
        }
        run(&mut provision).with_context(|| {
            format!(
                "redroid provisioning via {engine} failed; {}",
                redroid_manual_command(engine, &gpu_mode)
            )
        })?;
        managed = true;
    }
    // `managed` = the engine can observe this container's lifecycle; a rootful container
    // predating this run is invisible to a rootless engine and was handled by the adb
    // attach above.
    crate::util::emit_stderr(format_args!(
        "xtask: waiting for {REDROID_CONTAINER} on {REDROID_SERIAL}"
    ));
    let serial = loop {
        // adbd inside the container opens 5555 once it is up; connect retries are cheap.
        // A refused port exits non-zero but is not a spawn failure — the serial poll
        // is the authority.
        Command::new(adb)
            .args(["connect", REDROID_SERIAL])
            .output()?;
        if let Some(serial) = adb_devices_matching(adb, REDROID_SERIAL)? {
            break serial;
        }
        // Only a container this engine itself launched can be observed dying through
        // its inspect — a rootful container predates the check above and never reaches
        // here.
        if managed {
            ensure!(
                redroid_running(engine)?,
                "redroid container exited during boot (see `{engine} logs {REDROID_CONTAINER}`); {}",
                redroid_manual_command(engine, &gpu_mode)
            );
        }
        ensure!(
            Instant::now() < deadline,
            "redroid {REDROID_SERIAL} never registered with adb within {DEVICE_BOOT_TIMEOUT:?}"
        );
        std::thread::sleep(Duration::from_secs(3));
    };
    wait_booted(adb, &serial, deadline)
}

/// Resolves the engine that provisions redroid: docker first (a running dockerd is rootful
/// and answers without sudo), then podman (rootless cannot run redroid — the boot wait
/// fails fast with the rootful command instead).
fn redroid_engine() -> Result<&'static str> {
    for engine in ["docker", "podman"] {
        if Command::new(engine)
            .arg("info")
            .output()
            .is_ok_and(|output| output.status.success())
        {
            return Ok(engine);
        }
    }
    bail!("no container engine on PATH for --redroid (install podman or docker)")
}

/// Whether `mode` is a well-formed `androidboot.redroid_gpu_mode` token.
///
/// The kernel cmdline takes a single lowercase word (`host`, `guest`, `angle`, …);
/// anything else would silently corrupt provisioning.
#[must_use]
pub fn valid_redroid_gpu_mode(mode: &str) -> bool {
    !mode.is_empty() && mode.chars().all(|c| c.is_ascii_lowercase() || c == '_')
}

/// The GPU rendering mode passed as `androidboot.redroid_gpu_mode`. `host` is the
/// default; `guest` is the documented fallback for GPU-less hosts. Free-form other
/// redroid modes (e.g. `angle`) stay reachable — only the token shape is gated.
fn redroid_gpu_mode() -> Result<String> {
    match std::env::var(REDROID_GPU_MODE_ENV) {
        Err(_) => Ok("host".to_owned()),
        Ok(mode) => {
            ensure!(
                valid_redroid_gpu_mode(&mode),
                "{REDROID_GPU_MODE_ENV}={mode} is not a valid redroid gpu mode \
                 (expected e.g. `host` or `guest`)"
            );
            Ok(mode)
        }
    }
}

/// The exact command that provisions `REDROID_CONTAINER` rootfully when the engine's
/// unprivileged path cannot.
fn redroid_manual_command(engine: &str, gpu_mode: &str) -> String {
    format!(
        "provision rootful once: sudo {engine} run -d --privileged --name {REDROID_CONTAINER} \
         --tmpfs /data:rw,exec,size=2G -p 5555:5555 {REDROID_IMAGE} \
         androidboot.use_memfd=1 androidboot.redroid_gpu_mode={gpu_mode}"
    )
}

fn redroid_exists(engine: &str) -> Result<bool> {
    Ok(Command::new(engine)
        .args(["inspect", REDROID_CONTAINER])
        .output()?
        .status
        .success())
}

fn redroid_running(engine: &str) -> Result<bool> {
    let output = Command::new(engine)
        .args(["inspect", "-f", "{{.State.Running}}", REDROID_CONTAINER])
        .output()?;
    Ok(output.status.success() && String::from_utf8_lossy(&output.stdout).trim() == "true")
}

/// Whether the pinned image is already pulled for `engine` (bootstrap prefetch state).
fn redroid_image_present(engine: &str) -> Result<bool> {
    Ok(Command::new(engine)
        .args(["image", "exists", REDROID_IMAGE])
        .output()?
        .status
        .success())
}

/// Best-effort prefetch of the pinned redroid image during `just bootstrap`, so the
/// first `--redroid` run does not stall inside `engine run` on a multi-GB pull.
///
/// Only engines that can actually boot redroid pull: docker's daemon is rootful, and
/// podman reports `Host.Security.Rootless` — a rootless podman pull would land in user
/// storage where redroid still cannot run (no binderfs), so it is skipped, not wasted.
/// A missing engine or failed pull warns and continues: `--redroid` is opt-in
/// diagnostic infrastructure, and a prefetch hiccup must not redact the pinned
/// toolchain bootstrap.
pub fn prefetch_redroid_image() {
    let Ok(engine) = redroid_engine() else {
        return;
    };
    if engine == "podman" {
        let rootless = Command::new(engine)
            .args(["info", "--format", "{{.Host.Security.Rootless}}"])
            .output()
            .is_ok_and(|output| String::from_utf8_lossy(&output.stdout).trim() == "true");
        if rootless {
            crate::util::emit_stderr(format_args!(
                "xtask: skipping redroid image prefetch — rootless podman cannot run \
                 {REDROID_CONTAINER} (provision rootful once: sudo podman pull {REDROID_IMAGE})"
            ));
            return;
        }
    }
    if matches!(redroid_image_present(engine), Ok(true)) {
        return;
    }
    crate::util::emit_stderr(format_args!("xtask: prefetching {REDROID_IMAGE}"));
    let status = Command::new(engine).args(["pull", REDROID_IMAGE]).status();
    match status {
        Ok(exit) if exit.success() => {
            crate::util::emit_stderr(format_args!("xtask: {REDROID_IMAGE} prefetched"));
        }
        _ => crate::util::emit_stderr(format_args!(
            "xtask: redroid image prefetch failed; the first `--redroid` run pulls on demand"
        )),
    }
}

/// `just redroid <up|down|status>` — explicit lifecycle for the pinned container
/// backend. `--redroid` on uitest/uishot/benchmark/perf provisions implicitly for one
/// run; this command owns the standing state: bring it up, read its evidence-level
/// status, or stop it again. `down`/`status` never provision.
pub fn redroid(workspace: &Workspace, arguments: &[String]) -> Result<Value> {
    let [action] = arguments else {
        bail!("usage: just redroid <up|down|status>");
    };
    let adb = adb_program(workspace)?;
    match action.as_str() {
        "up" => {
            // `up` owns the redroid backend specifically — unlike `--redroid` on the
            // run commands, an unrelated attached device is not a reason to skip
            // bringing the pinned container up.
            let serial = boot_redroid(&adb)?;
            let device = device_facts(&adb, &serial)?;
            Ok(serde_json::json!({
                "serial": serial,
                "model": device.model,
                "api_level": device.api_level,
                "abilist": device.abilist,
            }))
        }
        "status" => redroid_status(&adb),
        "down" => redroid_down(&adb),
        _ => bail!("unknown redroid action `{action}`; usage: just redroid <up|down|status>"),
    }
}

/// Readout of the redroid backend: adb-visible serials (grouped to unique devices),
/// the engine-visible container state, and whether the pinned image is pulled. All
/// fields are facts; nothing is provisioned.
fn redroid_status(adb: &Path) -> Result<Value> {
    let serials = adb_device_serials(adb)?;
    let devices = attached_device_serials(adb)?;
    let (engine, container_exists, container_running, image_present) = match redroid_engine() {
        Ok(engine) => (
            Some(engine),
            redroid_exists(engine)?,
            redroid_running(engine)?,
            redroid_image_present(engine)?,
        ),
        Err(_) => (None, false, false, false),
    };
    Ok(serde_json::json!({
        "adb_serials": serials,
        "devices": devices,
        "container": {
            "name": REDROID_CONTAINER,
            "exists": container_exists,
            "running": container_running,
            // A rootful container (e.g. the documented Quadlet) is invisible to a
            // rootless engine; when adb serials answer but inspect does not, that is
            // the state being reported.
            "engine": engine,
        },
        "image": {"name": REDROID_IMAGE, "pulled": image_present},
        "gpu_mode": redroid_gpu_mode()?,
    }))
}

/// Stops the pinned container. With `--rm` + tmpfs `/data` a stop is a full cold-state
/// reset — the next `--redroid` run boots fresh by construction.
fn redroid_down(adb: &Path) -> Result<Value> {
    let Ok(engine) = redroid_engine() else {
        bail!("no container engine on PATH (install podman or docker)");
    };
    if !redroid_exists(engine)? {
        if adb_devices_matching(adb, REDROID_SERIAL)?.is_none() {
            crate::util::emit_stderr(format_args!("xtask: {REDROID_CONTAINER} is not running"));
            return Ok(serde_json::json!({"stopped": false, "reason": "not_running"}));
        }
        bail!(
            "{REDROID_CONTAINER} is answering adb but not visible to `{engine}` — it is \
             running under a rootful context; stop it with: sudo {engine} stop {REDROID_CONTAINER}"
        );
    }
    if redroid_running(engine)? {
        let mut stop = Command::new(engine);
        stop.args(["stop", REDROID_CONTAINER]);
        run(&mut stop).with_context(|| format!("failed to stop {REDROID_CONTAINER}"))?;
    } else {
        // Stopped-but-present container: remove it so the next up is the same
        // `run` path rather than a stale `start`.
        let mut remove = Command::new(engine);
        remove.args(["rm", "-f", REDROID_CONTAINER]);
        run(&mut remove).with_context(|| format!("failed to remove {REDROID_CONTAINER}"))?;
    }
    // Disconnect the published TCP serial so `adb devices` does not keep a stale
    // transport; the `emulator-<n>` twin disappears with the container itself.
    drop(
        Command::new(adb)
            .args(["disconnect", REDROID_SERIAL])
            .output(),
    );
    crate::util::emit_stderr(format_args!("xtask: {REDROID_CONTAINER} stopped"));
    Ok(serde_json::json!({"stopped": true, "container": REDROID_CONTAINER}))
}

pub fn adb_devices_matching(adb: &Path, prefix: &str) -> Result<Option<String>> {
    let mut command = Command::new(adb);
    command.arg("devices");
    let devices = text_output(&mut command).context("adb devices failed")?;
    Ok(devices.lines().find_map(|line| {
        let mut parts = line.split_whitespace();
        match (parts.next(), parts.next()) {
            (Some(serial), Some("device")) if serial.starts_with(prefix) => Some(serial.to_owned()),
            _ => None,
        }
    }))
}

/// Deterministic input surface for scripted interaction: software keyboard stays off the
/// stylus-handwriting onboarding and animations no longer gate tap/assert timing.
pub fn prepare_device(adb: &Path, serial: &str) -> Result<()> {
    for (namespace, key, value) in [
        ("secure", "stylus_handwriting_enabled", "0"),
        ("global", "window_animation_scale", "0"),
        ("global", "transition_animation_scale", "0"),
        ("global", "animator_duration_scale", "0"),
    ] {
        let mut command = Command::new(adb);
        command.args([
            "-s", serial, "shell", "settings", "put", namespace, key, value,
        ]);
        run(&mut command)
            .with_context(|| format!("failed to set {namespace}.{key} on {serial}"))?;
    }
    Ok(())
}

const UISHOT_REPORT_DIR: &str = "android-uisnap";
const UISHOT_PNG_MAGIC: &[u8; 8] = b"\x89PNG\r\n\x1a\n";
/// A rendered 1080x2400 frame compresses below this only when the captured surface is
/// still blank/black (mid-transition or pre-layout) — worth one settle retry.
const UISHOT_SUSPICIOUS_PNG_BYTES: usize = 32 * 1024;
const UISHOT_SETTLE_RETRY: Duration = Duration::from_millis(800);
/// Timestamped snapshots are unbounded by nature; every successful run keeps the
/// newest this many `YYYY-MM-DD_hhmmss` directories and removes older ones. Named
/// snapshots are never pruned — they are stable paths callers may reference.
const UISHOT_RETAINED_SNAPSHOTS: usize = 20;

/// Options for `just uishot`; every flag is an explicit opt-in, never a default.
#[derive(Clone, Debug, Default)]
pub struct UishotOptions {
    /// Device backend to provision when `adb devices` reports nothing (`--redroid`).
    pub boot: Option<DeviceBoot>,
    /// Output directory slug under `android-uisnap/`; defaults to a UTC timestamp.
    pub name: Option<String>,
}

/// Captures an atomic snapshot of whatever the attached device currently displays:
/// one `exec-out screencap` PNG (single adb call — no /sdcard intermediate file that can
/// go missing), the `UiAutomator2` semantic hierarchy, a flattened `components.json` index, the
/// focused window, and a schema-versioned manifest. The manifest is also the command's
/// stdout JSON payload, so callers can read artifact paths directly.
///
/// Fail-closed: no adb/device, a non-PNG capture, or an unreadable hierarchy all
/// abort rather than emit partial evidence claimed as complete.
///
/// # Errors
/// Missing adb, a device that never finishes booting, an unreadable
/// screenshot or hierarchy, or any artifact-write failure propagates.
pub fn uishot(workspace: &Workspace, options: &UishotOptions) -> Result<Value> {
    let slug = uishot_slug(options.name.as_deref())?;
    let adb = adb_program(workspace)?;
    let report_root = workspace.reports_dir().join(UISHOT_REPORT_DIR);
    let report_dir = report_root.join(&slug);
    if report_dir.exists() {
        fs::remove_dir_all(&report_dir)
            .with_context(|| format!("failed to reset {}", report_dir.display()))?;
    }
    fs::create_dir_all(&report_dir)
        .with_context(|| format!("failed to create {}", report_dir.display()))?;

    let serial = resolve_serial(&adb, options.boot, "uishot")?;
    let device = device_facts(&adb, &serial)?;
    crate::util::emit_stderr(format_args!(
        "xtask: android uishot on {serial} ({} api={}) -> {}",
        device.model,
        device.api_level,
        report_dir.display()
    ));
    prepare_device(&adb, &serial)?;

    let (png, retried) = uishot_capture_screenshot(&adb, &serial)?;
    ensure!(
        uishot_screenshot_is_png(&png),
        "screencap on {serial} did not return a PNG even after settle retry ({} bytes)",
        png.len()
    );
    let screenshot_path = report_dir.join("screenshot.png");
    fs::write(&screenshot_path, &png)
        .with_context(|| format!("failed to write {}", screenshot_path.display()))?;
    let screenshot_suspicious = uishot_screenshot_is_suspicious(&png);
    if screenshot_suspicious {
        crate::util::emit_stderr(format_args!(
            "xtask: screenshot is only {} bytes — surface may still be blank; see {}",
            png.len(),
            screenshot_path.display()
        ));
    }

    let semantic = uishot_semantic_artifacts(workspace, &adb, &serial, &report_dir)?;

    let pruned = uishot_prune_snapshots(&report_root, UISHOT_RETAINED_SNAPSHOTS)?;
    if pruned > 0 {
        crate::util::emit_stderr(format_args!(
            "xtask: pruned {pruned} timestamped snapshot(s), keeping newest {UISHOT_RETAINED_SNAPSHOTS}"
        ));
    }

    let report = serde_json::json!({
        "schema_version": 1,
        "kind": "android_uisnap",
        "git_revision": git_revision(workspace)?,
        "device": {
            "serial": serial,
            "model": device.model,
            "api_level": device.api_level.parse::<u32>().context("invalid device Android API level")?,
            "abilist": device.abilist,
        },
        "driver": {
            "kind": "uiautomator2",
            "version": semantic.uiautomator2_version,
        },
        "focus": semantic.focus,
        "snapshot_dir": report_dir,
        "artifacts": {
            "screenshot": screenshot_path,
            "hierarchy": semantic.hierarchy_path,
            "components": semantic.components_path,
            "window": semantic.window_path,
        },
        "screenshot": {
            "bytes": png.len(),
            "retried": retried,
            "suspiciously_small": screenshot_suspicious,
        },
        "retention": {
            "timestamped_keep": UISHOT_RETAINED_SNAPSHOTS,
            "pruned": pruned,
        },
        "component_count": semantic.component_count,
    });
    let report_path = report_dir.join("uisnap.v1.json");
    let pretty = serde_json::to_string_pretty(&report)
        .context("failed to serialize android uisnap report")?;
    fs::write(&report_path, format!("{pretty}\n"))
        .with_context(|| format!("failed to write {}", report_path.display()))?;
    crate::util::emit_stderr(format_args!("xtask: wrote {}", report_path.display()));
    Ok(report)
}

/// Semantic-capture outputs of one `uishot` — every field lands in the report verbatim.
struct UishotSemanticArtifacts {
    uiautomator2_version: String,
    focus: String,
    hierarchy_path: PathBuf,
    components_path: PathBuf,
    window_path: PathBuf,
    component_count: usize,
}

/// Captures the semantic side of a snapshot: `UiAutomator2` XML hierarchy → `hierarchy.json` →
/// flattened `components.json` → focused window `window.txt`.
///
/// # Errors
/// A failed `UiAutomator2` capture, malformed XML payload, or any artifact-write failure
/// propagates.
fn uishot_semantic_artifacts(
    workspace: &Workspace,
    adb: &Path,
    serial: &str,
    report_dir: &Path,
) -> Result<UishotSemanticArtifacts> {
    let (hierarchy_xml, uiautomator2_version) =
        bdd::capture_uiautomator2_hierarchy_xml(workspace, adb, serial)?;
    let hierarchy = uishot_xml_to_hierarchy_json(&hierarchy_xml)?;
    let hierarchy_path = report_dir.join("hierarchy.json");
    fs::write(
        &hierarchy_path,
        format!("{}\n", serde_json::to_string_pretty(&hierarchy)?),
    )
    .with_context(|| format!("failed to write {}", hierarchy_path.display()))?;
    let components = uishot_flatten_hierarchy(&hierarchy);
    let components_path = report_dir.join("components.json");
    fs::write(
        &components_path,
        format!("{}\n", serde_json::to_string_pretty(&components)?),
    )
    .with_context(|| format!("failed to write {}", components_path.display()))?;

    let focus = adb_shell_text(
        adb,
        serial,
        &["dumpsys window | grep -E 'mCurrentFocus|mFocusedApp|mInputMethodTarget'"],
    )?;
    let focus = focus.trim().to_owned();
    let window_path = report_dir.join("window.txt");
    fs::write(&window_path, format!("{focus}\n"))
        .with_context(|| format!("failed to write {}", window_path.display()))?;

    Ok(UishotSemanticArtifacts {
        uiautomator2_version,
        focus,
        hierarchy_path,
        components_path,
        window_path,
        component_count: components.len(),
    })
}

/// Converts an Android `UiAutomator2` XML hierarchy dump into the `{attributes, children}` JSON
/// schema consumed by [`uishot_flatten_hierarchy`].
///
/// # Errors
/// Fails if `xml` contains no root element.
pub fn uishot_xml_to_hierarchy_json(xml: &str) -> Result<Value> {
    fn into_value(mut node: lomo_webdriver::Element) -> Value {
        if let Some(description) = node.attributes.remove("content-desc") {
            node.attributes
                .insert("accessibilityText".to_owned(), description);
        }
        let children = node
            .children
            .into_iter()
            .map(into_value)
            .collect::<Vec<_>>();
        serde_json::json!({"attributes": node.attributes, "children": children})
    }
    let hierarchy = lomo_webdriver::parse_hierarchy(xml)?;
    Ok(serde_json::json!({"attributes": {}, "children": [into_value(hierarchy)]}))
}

/// Directory slug for one snapshot: an explicit `--name` (limited to path-safe
/// characters) or a UTC timestamp so unnamed captures never overwrite each other.
///
/// # Errors
/// An invalid `--name` (empty, longer than 64 chars, or containing characters outside
/// `[A-Za-z0-9._-]`) is rejected — a path-unsafe slug can never become a report dir.
pub fn uishot_slug(name: Option<&str>) -> Result<String> {
    match name {
        Some(name) => {
            ensure!(
                !matches!(name, "" | "." | "..")
                    && name.len() <= 64
                    && name
                        .chars()
                        .all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '_' | '-')),
                "invalid --name `{name}`: use 1-64 characters from [A-Za-z0-9._-]"
            );
            Ok(name.to_owned())
        }
        None => Ok(uishot_utc_stamp(
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map_or(0, |stamp| stamp.as_secs()),
        )),
    }
}

/// `YYYY-MM-DD_hhmmss` in UTC from epoch seconds — civil-from-days arithmetic, no
/// calendar dependency in the toolchain crate.
fn uishot_utc_stamp(epoch_secs: u64) -> String {
    // u64 epoch days (≈2e14 max) always fit i64 — the cast is deliberate, never a wrap.
    let days = (epoch_secs / 86_400).cast_signed();
    let secs_of_day = epoch_secs % 86_400;
    let (hour, minute, second) = (secs_of_day / 3600, secs_of_day / 60 % 60, secs_of_day % 60);
    // Howard Hinnant's civil_from_days.
    let z = days + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let year = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let (day, month) = (
        doy - (153 * mp + 2) / 5 + 1,
        if mp < 10 { mp + 3 } else { mp - 9 },
    );
    let year = if month <= 2 { year + 1 } else { year };
    format!("{year:04}-{month:02}-{day:02}_{hour:02}{minute:02}{second:02}")
}

/// True when a directory name is exactly the auto-generated timestamp layout.
///
/// Timestamped names are the only ones retention is allowed to collect; a user-named
/// snapshot matching the layout is treated as timestamped by design.
#[must_use]
pub fn uishot_slug_is_timestamp(name: &str) -> bool {
    let bytes = name.as_bytes();
    bytes.len() == 17
        && matches!(
            (bytes.get(4), bytes.get(7), bytes.get(10)),
            (Some(&b'-'), Some(&b'-'), Some(&b'_'))
        )
        && bytes
            .iter()
            .enumerate()
            .all(|(index, byte)| matches!(index, 4 | 7 | 10) || byte.is_ascii_digit())
}

/// Removes all but the newest `keep` timestamped snapshot directories under `report_root`.
///
/// Lexicographic order equals chronological for the zero-padded layout. Returns how many
/// directories were removed; named snapshots and non-directory entries stay untouched.
///
/// # Errors
/// Listing `report_root` or removing a stale snapshot propagates the IO failure.
pub fn uishot_prune_snapshots(report_root: &Path, keep: usize) -> Result<usize> {
    let mut stamped = Vec::new();
    for entry in fs::read_dir(report_root)
        .with_context(|| format!("failed to list {}", report_root.display()))?
    {
        let entry = entry?;
        if entry.file_type()?.is_dir()
            && uishot_slug_is_timestamp(&entry.file_name().to_string_lossy())
        {
            stamped.push(entry.path());
        }
    }
    stamped.sort();
    let excess = stamped.len().saturating_sub(keep);
    for path in stamped.iter().take(excess) {
        fs::remove_dir_all(path).with_context(|| format!("failed to prune {}", path.display()))?;
    }
    Ok(excess)
}

/// `adb -s <serial> exec-out <args>` returning raw stdout bytes — required for binary
/// payloads (PNG) that `shell` would mangle.
fn adb_exec_out(adb: &Path, serial: &str, args: &[&str]) -> Result<Vec<u8>> {
    let mut command = Command::new(adb);
    command.arg("-s").arg(serial).arg("exec-out").args(args);
    let output = command
        .output()
        .with_context(|| format!("adb exec-out {args:?} failed to start on {serial}"))?;
    ensure!(
        output.status.success(),
        "adb exec-out {args:?} exited {} on {serial}: {}",
        output.status,
        String::from_utf8_lossy(&output.stderr)
    );
    Ok(output.stdout)
}

/// True when the payload has the PNG signature — the only hard acceptance check.
#[must_use]
pub fn uishot_screenshot_is_png(bytes: &[u8]) -> bool {
    bytes.starts_with(UISHOT_PNG_MAGIC)
}

/// Heuristic for a not-yet-rendered frame: a real 1080x2400 screenshot never compresses
/// under 32 KiB; a black mid-transition frame does.
#[must_use]
pub const fn uishot_screenshot_is_suspicious(bytes: &[u8]) -> bool {
    bytes.len() < UISHOT_SUSPICIOUS_PNG_BYTES
}

fn uishot_capture_screenshot(adb: &Path, serial: &str) -> Result<(Vec<u8>, bool)> {
    let first = adb_exec_out(adb, serial, &["screencap", "-p"])?;
    if uishot_screenshot_is_png(&first) && !uishot_screenshot_is_suspicious(&first) {
        return Ok((first, false));
    }
    std::thread::sleep(UISHOT_SETTLE_RETRY);
    let second = adb_exec_out(adb, serial, &["screencap", "-p"])?;
    let better = if second.len() >= first.len() {
        second
    } else {
        first
    };
    Ok((better, true))
}

/// Flattens the `{attributes, children}` hierarchy tree into a one-indexed component list.
///
/// Only nodes that identify themselves — an id, text, accessibility text, or an
/// interactive flag — are kept. `resource-id` entries expose every `benchmark_*` anchor,
/// so a component maps back to source via `rg benchmarkAnchor`.
#[must_use]
pub fn uishot_flatten_hierarchy(root: &Value) -> Vec<Value> {
    let mut components = Vec::new();
    uishot_flatten_node(root, 0, &mut components);
    components
}

fn uishot_flatten_node(node: &Value, depth: usize, components: &mut Vec<Value>) {
    if let Some(attributes) = node.get("attributes") {
        // A missing attribute is semantically the empty string — absent attributes
        // mean "no id/text", never an error worth dropping the node over.
        let text_of = |key: &str| attributes.get(key).and_then(Value::as_str).unwrap_or("");
        let flag_of = |key: &str| text_of(key) == "true";
        let (id, text, accessibility_text, class) = (
            text_of("resource-id"),
            text_of("text"),
            text_of("accessibilityText"),
            text_of("class"),
        );
        let (clickable, scrollable, focused) = (
            flag_of("clickable"),
            flag_of("scrollable"),
            flag_of("focused"),
        );
        if !id.is_empty()
            || !text.is_empty()
            || !accessibility_text.is_empty()
            || clickable
            || scrollable
            || focused
        {
            components.push(serde_json::json!({
                "idx": components.len(),
                "depth": depth,
                "id": id,
                "text": text,
                "accessibility_text": accessibility_text,
                "class": class,
                "bounds": text_of("bounds"),
                "clickable": clickable,
                "scrollable": scrollable,
                "focused": focused,
            }));
        }
    }
    if let Some(children) = node.get("children").and_then(Value::as_array) {
        for child in children {
            uishot_flatten_node(child, depth + 1, components);
        }
    }
}
