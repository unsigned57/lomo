use std::{
    collections::BTreeMap,
    fs,
    path::{Path, PathBuf},
    process::Command,
    time::Instant,
};

use anyhow::{Context, Result, bail, ensure};
use serde::{Deserialize, Serialize};

use crate::{
    tools,
    util::{remove_if_exists, repository_command, run, text_output},
    verification::ImpactGraph,
    workspace::Workspace,
};

/// Final Android library stem produced by `BoltFFI` packaging for this repository.
pub const NATIVE_LIBRARY: &str = "liblomo_native_jni.so";
const GENERATED_OWNER: &str = "LomoNativeBridge.kt";
const GENERATED_PACKAGE_DIR: &str = "com/lomo/nativebridge";
const ANDROID_LIBRARIES_STAMP: &str = "android-libraries.json";

#[derive(Clone, Copy, Debug, Deserialize, Eq, PartialEq, Serialize)]
pub enum NativeProfile {
    Dev,
    /// Fat-LTO shipping profile used by local `just ci` and release builds.
    Release,
    /// Thin-LTO PR/CI verification profile for four-ABI load/ELF contracts.
    ReleaseCi,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Abi {
    Arm64,
    Arm,
    X86_64,
    X86,
}

impl Abi {
    pub const ALL: [Self; 4] = [Self::Arm64, Self::Arm, Self::X86_64, Self::X86];

    /// Parses one supported Android ABI name.
    ///
    /// # Errors
    /// Rejects unknown ABI names.
    pub fn parse(value: &str) -> Result<Self> {
        match value {
            "arm64-v8a" | "arm64" => Ok(Self::Arm64),
            "armeabi-v7a" | "arm" => Ok(Self::Arm),
            "x86_64" => Ok(Self::X86_64),
            "x86" => Ok(Self::X86),
            _ => bail!("unsupported Android ABI: {value}"),
        }
    }

    /// Resolves a supported single-ABI or universal selector.
    ///
    /// # Errors
    /// Rejects unknown selectors.
    pub fn parse_selector(value: &str) -> Result<Vec<Self>> {
        match value {
            "all" | "universal" => Ok(Self::ALL.to_vec()),
            "arm64-v8a" | "arm64" => Ok(vec![Self::Arm64]),
            "armeabi-v7a" | "arm" => Ok(vec![Self::Arm]),
            "x86_64" => Ok(vec![Self::X86_64]),
            "x86" => Ok(vec![Self::X86]),
            _ => bail!("unsupported Android ABI selector: {value}"),
        }
    }

    #[must_use]
    pub const fn android_name(self) -> &'static str {
        match self {
            Self::Arm64 => "arm64-v8a",
            Self::Arm => "armeabi-v7a",
            Self::X86_64 => "x86_64",
            Self::X86 => "x86",
        }
    }

    const fn machine(self) -> &'static str {
        match self {
            Self::Arm64 => "AArch64",
            Self::Arm => "ARM",
            Self::X86_64 => "Advanced Micro Devices X86-64",
            Self::X86 => "Intel 80386",
        }
    }

    /// `BoltFFI` `targets.android.architectures` name.
    const fn boltffi_arch(self) -> &'static str {
        match self {
            Self::Arm64 => "arm64",
            Self::Arm => "armv7",
            Self::X86_64 => "x86_64",
            Self::X86 => "x86",
        }
    }
}

pub fn generate_all(workspace: &Workspace, profile: NativeProfile) -> Result<()> {
    tools::ensure_quality(workspace)?;
    tools::ensure_boltffi(workspace)?;
    ensure_generated_not_tracked(workspace)?;
    generate_bindings(workspace)?;
    generate_android(workspace, profile, &Abi::ALL)
}

pub fn generate_selected(
    workspace: &Workspace,
    profile: NativeProfile,
    abis: &[Abi],
) -> Result<()> {
    tools::ensure_quality(workspace)?;
    tools::ensure_boltffi(workspace)?;
    ensure_generated_not_tracked(workspace)?;
    generate_bindings(workspace)?;
    generate_android(workspace, profile, abis)
}

pub fn generate_bindings(workspace: &Workspace) -> Result<()> {
    tools::ensure_boltffi(workspace)?;
    ensure_generated_not_tracked(workspace)?;
    let input_digest = binding_inputs_digest(workspace)?;
    let target = workspace.generated_bindings().join(GENERATED_OWNER);
    let glue = workspace.build_state_dir().join("jni");
    let stamp_path = workspace.build_state_dir().join("bindings.json");
    if stamp_path.is_file() && target.is_file() {
        let stamp: serde_json::Value = serde_json::from_slice(&fs::read(&stamp_path)?)?;
        let previous_input = stamp
            .get("inputs")
            .and_then(serde_json::Value::as_str)
            .context("binding stamp has no input digest")?;
        let previous_output = stamp
            .get("output")
            .and_then(serde_json::Value::as_str)
            .context("binding stamp has no output digest")?;
        if previous_input == input_digest
            && previous_output == binding_digest(&fs::read(&target)?)
            && glue.join("jni_glue.c").is_file()
            && glue.join("lomo-native.h").is_file()
            && stamp.get("jni").and_then(serde_json::Value::as_str)
                == Some(glue_digest(&glue)?.as_str())
        {
            crate::util::emit_stderr(format_args!(
                "xtask: bindings reused; inputs={input_digest}"
            ));
            return Ok(());
        }
    }
    let temporary = workspace.temp_dir("boltffi-bindings")?;
    let kotlin_out = temporary.join("kotlin");
    let started = Instant::now();
    run_boltffi_generate_kotlin(workspace, &kotlin_out)?;
    let elapsed_ms = started.elapsed().as_millis();

    let generated = locate_generated_kotlin(&kotlin_out)?;
    let text = fs::read_to_string(&generated)
        .with_context(|| format!("BoltFFI did not produce {}", generated.display()))?;
    let canonical = canonicalize_binding(&text)?;
    fs::create_dir_all(workspace.generated_bindings())?;
    if !target.is_file() || fs::read(&target)? != canonical.as_bytes() {
        fs::write(&target, &canonical)
            .with_context(|| format!("failed to write {}", target.display()))?;
    }
    fs::create_dir_all(workspace.build_state_dir())?;
    fs::create_dir_all(&glue)?;
    for name in ["jni_glue.c", "lomo-native.h"] {
        fs::copy(kotlin_out.join("jni").join(name), glue.join(name))?;
    }
    let temporary_stamp = stamp_path.with_extension("partial");
    fs::write(
        &temporary_stamp,
        serde_json::to_vec(
            &serde_json::json!({"schema_version": 1, "inputs": input_digest, "output": binding_digest(canonical.as_bytes()), "jni": glue_digest(&glue)?}),
        )?,
    )?;
    fs::rename(temporary_stamp, stamp_path)?;
    crate::util::emit_stderr(format_args!(
        "xtask: generated {} ({} bytes, {} lines, warm generate {} ms)",
        target.display(),
        canonical.len(),
        canonical.lines().count(),
        elapsed_ms
    ));
    Ok(())
}

fn binding_digest(bytes: &[u8]) -> String {
    use sha2::Digest as _;
    lomo_core::hex_encode(&sha2::Sha256::digest(bytes))
}

fn glue_digest(directory: &Path) -> Result<String> {
    let source = crate::util::file_sha256(&directory.join("jni_glue.c"))?;
    let header = crate::util::file_sha256(&directory.join("lomo-native.h"))?;
    Ok(format!("{source}:{header}"))
}

/// Link the same generated JNI entry points to the host build of the workspace engine.
/// Only JVM tests use this library. Android packaging always selects its NDK-built ABIs.
///
/// # Errors
/// Reports missing toolchains, generation failures and invalid cache entries.
pub fn jvm_test_library(workspace: &Workspace) -> Result<PathBuf> {
    use std::env::{self, consts};
    let jdk = PathBuf::from(env::var_os("JAVA_HOME").context("JVM tests need JAVA_HOME")?);
    let include = jdk.join("include");
    let platform = match consts::OS {
        "linux" => "linux",
        "macos" => "darwin",
        other => bail!("unsupported JNI test host: {other}"),
    };
    let directory = workspace.build_state_dir().join("jni");
    let library = directory.join(format!("liblomo_test.{}", consts::DLL_EXTENSION));
    let stamp = directory.join("host.json");
    let inputs = serde_json::json!({
        "native": native_library_inputs_digest(workspace)?,
        "jni": glue_digest(&directory)?,
        "arch": consts::ARCH,
        "os": consts::OS,
        "jdk": jdk,
        "rustflags": env::var_os("RUSTFLAGS"),
    });
    if library.is_file() && stamp.is_file() {
        let previous: serde_json::Value = serde_json::from_slice(&fs::read(&stamp)?)?;
        if previous.get("inputs") == Some(&inputs)
            && previous.get("output").and_then(serde_json::Value::as_str)
                == Some(crate::util::file_sha256(&library)?.as_str())
        {
            return Ok(library);
        }
    }
    let links = host_static_libs(workspace)?;
    let temporary = directory.join(format!("host-{}.partial", std::process::id()));
    let mut cc = repository_command(workspace, "cc");
    cc.arg("-fPIC")
        .arg("-I")
        .arg(&include)
        .arg("-I")
        .arg(include.join(platform));
    if platform == "linux" {
        cc.args([
            "-shared",
            "-Wl,--exclude-libs,ALL",
            "-Wl,--gc-sections",
            "-Wl,-z,defs",
            "-s",
        ]);
    } else {
        cc.args(["-dynamiclib", "-Wl,-dead_strip"]);
    }
    cc.arg(directory.join("jni_glue.c"))
        .arg(workspace.rust_target().join("debug/liblomo_native.a"))
        .args(links.split_whitespace())
        .arg("-o")
        .arg(&temporary);
    run(&mut cc)?;
    let output = crate::util::file_sha256(&temporary)?;
    fs::rename(temporary, &library)?;
    let pending = stamp.with_extension("partial");
    fs::write(
        &pending,
        serde_json::to_vec(&serde_json::json!({"inputs": inputs, "output": output}))?,
    )?;
    fs::rename(pending, stamp)?;
    Ok(library)
}

// Ask rustc for this target's actual system libraries (including Apple frameworks).
fn host_static_libs(workspace: &Workspace) -> Result<String> {
    let messages = text_output(crate::util::cargo(workspace).args([
        "rustc",
        "--locked",
        "-p",
        "lomo-native",
        "--lib",
        "--message-format=json",
        "--",
        "--print",
        "native-static-libs",
    ]))?;
    for line in messages.lines().rev() {
        let event: serde_json::Value = serde_json::from_str(line)?;
        if let Some(flags) = event
            .pointer("/message/message")
            .and_then(serde_json::Value::as_str)
            .and_then(|message| message.strip_prefix("native-static-libs: "))
        {
            return Ok(flags.to_owned());
        }
    }
    bail!("rustc did not report the native libraries for the JVM test engine")
}

fn binding_inputs_digest(workspace: &Workspace) -> Result<String> {
    use sha2::Digest as _;
    let mut digest = sha2::Sha256::new();
    let mut paths = crate::util::find_files(&workspace.root.join("crates/lomo-native/src"), "rs")?;
    paths.extend(crate::util::find_files(
        &workspace.root.join("crates/boltffi-facade"),
        "rs",
    )?);
    paths.extend(
        [
            "Cargo.toml",
            "Cargo.lock",
            "quality/tools.toml",
            "rust-toolchain.toml",
            "crates/lomo-native/Cargo.toml",
            "crates/lomo-native/boltffi.toml",
            "crates/lomo-xtask/src/native.rs",
        ]
        .map(|path| workspace.root.join(path)),
    );
    paths.sort();
    for path in paths {
        digest.update(path.as_os_str().as_encoded_bytes());
        digest.update([0]);
        digest
            .update(fs::read(&path).with_context(|| format!("binding input {}", path.display()))?);
    }
    Ok(lomo_core::hex_encode(&digest.finalize()))
}

pub fn ensure_android_libraries(
    workspace: &Workspace,
    profile: NativeProfile,
    abis: &[Abi],
) -> Result<()> {
    tools::ensure_quality(workspace)?;
    tools::ensure_boltffi(workspace)?;
    ensure_generated_not_tracked(workspace)?;
    generate_bindings(workspace)?;

    if android_libraries_reusable(workspace, profile, abis)? {
        crate::util::emit_stderr(format_args!(
            "xtask: native libraries for {} ABI(s) have matching source/profile/output digests; reusing {profile:?}",
            abis.len()
        ));
        return Ok(());
    }
    generate_android(workspace, profile, abis)
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct AndroidLibrariesStamp {
    schema_version: u32,
    libraries: BTreeMap<String, AndroidLibraryStamp>,
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct AndroidLibraryStamp {
    profile: NativeProfile,
    inputs: String,
    output: String,
}

fn read_android_libraries_stamp(workspace: &Workspace) -> Result<Option<AndroidLibrariesStamp>> {
    let path = workspace.build_state_dir().join(ANDROID_LIBRARIES_STAMP);
    let bytes = match fs::read(&path) {
        Ok(bytes) => bytes,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(None),
        Err(error) => return Err(error).with_context(|| format!("read {}", path.display())),
    };
    match serde_json::from_slice::<AndroidLibrariesStamp>(&bytes) {
        Ok(stamp) if stamp.schema_version == 1 => Ok(Some(stamp)),
        // A cache stamp is rebuildable provenance, never domain data. Unverifiable
        // provenance explicitly invalidates reuse; no library is trusted on this path.
        result => {
            crate::util::emit_stderr(format_args!(
                "xtask: invalid native library stamp {}; rebuilding ({})",
                path.display(),
                match result {
                    Ok(stamp) => format!("unsupported schema {}", stamp.schema_version),
                    Err(error) => error.to_string(),
                }
            ));
            Ok(None)
        }
    }
}

/// Include every local dependency (also optional, target and build dependencies),
/// the packaging logic and its configuration. A change to an unrelated command
/// or to an integration test does not change the engine used by Android or JVM.
fn native_library_inputs_digest(workspace: &Workspace) -> Result<String> {
    use sha2::Digest as _;
    let mut paths = Vec::new();
    for directory in ImpactGraph::cargo_package_directories(&workspace.root, "lomo-native")? {
        paths.extend(crate::util::find_files(&directory.join("src"), "rs")?);
        for file in ["Cargo.toml", "build.rs"] {
            let path = directory.join(file);
            if path.is_file() {
                paths.push(path);
            }
        }
    }
    paths.extend(
        [
            "Cargo.toml",
            "Cargo.lock",
            "quality/tools.toml",
            "rust-toolchain.toml",
            "crates/lomo-native/boltffi.toml",
            "crates/lomo-xtask/src/native.rs",
        ]
        .map(|path| workspace.root.join(path)),
    );
    for relative in [
        ".cargo/config.toml",
        ".cargo/local.toml",
        "crates/lomo-xtask/src/tools.rs",
        "crates/lomo-xtask/src/util.rs",
        "crates/lomo-xtask/src/workspace.rs",
    ] {
        let config = workspace.root.join(relative);
        if config.is_file() {
            paths.push(config);
        }
    }
    paths.sort();
    let mut digest = sha2::Sha256::new();
    for path in paths {
        let relative = path
            .strip_prefix(&workspace.root)?
            .as_os_str()
            .as_encoded_bytes();
        let bytes = fs::read(&path).with_context(|| format!("native input {}", path.display()))?;
        digest.update(relative.len().to_le_bytes());
        digest.update(relative);
        digest.update(bytes.len().to_le_bytes());
        digest.update(bytes);
    }
    Ok(lomo_core::hex_encode(&digest.finalize()))
}

fn android_library_path(workspace: &Workspace, abi: Abi) -> Option<PathBuf> {
    [
        workspace.jni_libs(),
        workspace.build_state_dir().join("jni-stash"),
    ]
    .into_iter()
    .map(|root| root.join(abi.android_name()).join(NATIVE_LIBRARY))
    .find(|path| path.is_file())
}

/// Checks source, exact profile and artifact digests before reusing any selected ABI.
/// Missing/corrupt provenance denies reuse, including stash-resident artifacts.
///
/// # Errors
/// Returns source/artifact/stamp I/O errors; unverifiable provenance is never a reuse grant.
pub fn android_libraries_reusable(
    workspace: &Workspace,
    profile: NativeProfile,
    abis: &[Abi],
) -> Result<bool> {
    ensure!(!abis.is_empty(), "native reuse requires at least one ABI");
    let Some(stamp) = read_android_libraries_stamp(workspace)? else {
        return Ok(false);
    };
    let inputs = native_library_inputs_digest(workspace)?;
    for &abi in abis {
        let Some(previous) = stamp.libraries.get(abi.android_name()) else {
            return Ok(false);
        };
        if previous.profile != profile || previous.inputs != inputs {
            return Ok(false);
        }
        let Some(path) = android_library_path(workspace, abi) else {
            return Ok(false);
        };
        if previous.output != binding_digest(&fs::read(&path)?) {
            return Ok(false);
        }
    }
    Ok(true)
}

/// Publishes source/profile/output provenance for successfully verified native libraries.
/// Unselected ABI stamps retain their original inputs; only selected artifacts are certified.
///
/// # Errors
/// Returns missing artifact, input or atomic stamp publication errors.
pub fn write_android_libraries_stamp(
    workspace: &Workspace,
    profile: NativeProfile,
    abis: &[Abi],
) -> Result<()> {
    ensure!(!abis.is_empty(), "native stamp requires at least one ABI");
    let inputs = native_library_inputs_digest(workspace)?;
    publish_android_libraries_stamp(workspace, profile, abis, &inputs)
}

fn publish_android_libraries_stamp(
    workspace: &Workspace,
    profile: NativeProfile,
    abis: &[Abi],
    inputs: &str,
) -> Result<()> {
    let mut stamp =
        read_android_libraries_stamp(workspace)?.unwrap_or_else(|| AndroidLibrariesStamp {
            schema_version: 1,
            libraries: BTreeMap::new(),
        });
    for &abi in abis {
        let path = android_library_path(workspace, abi)
            .with_context(|| format!("missing native library for {}", abi.android_name()))?;
        stamp.libraries.insert(
            abi.android_name().to_owned(),
            AndroidLibraryStamp {
                profile,
                inputs: inputs.to_owned(),
                output: binding_digest(&fs::read(path)?),
            },
        );
    }
    write_library_stamp(workspace, &stamp)
}

fn write_library_stamp(workspace: &Workspace, stamp: &AndroidLibrariesStamp) -> Result<()> {
    let path = workspace.build_state_dir().join(ANDROID_LIBRARIES_STAMP);
    let temporary = path.with_extension("partial");
    fs::create_dir_all(workspace.build_state_dir())?;
    fs::write(&temporary, serde_json::to_vec_pretty(stamp)?)?;
    fs::rename(&temporary, &path).with_context(|| format!("publish {}", path.display()))
}

pub struct ReleaseNativeArtifacts<'a> {
    directory: &'a Path,
    stamp: AndroidLibrariesStamp,
}

impl<'a> ReleaseNativeArtifacts<'a> {
    pub fn read(workspace: &Workspace, directory: &'a Path) -> Result<Self> {
        let inputs = native_library_inputs_digest(workspace)?;
        let mut libraries = BTreeMap::new();
        for abi in Abi::ALL {
            let name = abi.android_name();
            let bundle = directory.join(name);
            let stamp_path = bundle.join(ANDROID_LIBRARIES_STAMP);
            let mut stamp: AndroidLibrariesStamp = serde_json::from_slice(
                &fs::read(&stamp_path).with_context(|| format!("read {}", stamp_path.display()))?,
            )
            .with_context(|| format!("parse {}", stamp_path.display()))?;
            ensure!(
                stamp.schema_version == 1 && stamp.libraries.len() == 1,
                "invalid release native stamp for {name}"
            );
            let entry = stamp
                .libraries
                .remove(name)
                .with_context(|| format!("release native stamp does not describe {name}"))?;
            ensure!(
                entry.profile == NativeProfile::Release && entry.inputs == inputs,
                "release native source or profile mismatch for {name}"
            );
            let library = bundle.join(NATIVE_LIBRARY);
            let bytes =
                fs::read(&library).with_context(|| format!("read {}", library.display()))?;
            ensure!(
                entry.output == binding_digest(&bytes),
                "release native library digest mismatch for {name}"
            );
            libraries.insert(name.to_owned(), entry);
        }
        Ok(Self {
            directory,
            stamp: AndroidLibrariesStamp {
                schema_version: 1,
                libraries,
            },
        })
    }

    pub fn stage(self, workspace: &Workspace) -> Result<()> {
        publish_selected_abis(self.directory, &workspace.jni_libs(), &Abi::ALL)?;
        write_library_stamp(workspace, &self.stamp)
    }
}

fn has_debug_sections(readelf: &Path, path: &Path) -> Result<bool> {
    let mut sections = Command::new(readelf);
    sections.args(["-S", path.to_string_lossy().as_ref()]);
    let sections = text_output(&mut sections)?;
    Ok(sections.lines().any(|line| line.contains(".debug_")))
}

pub fn generate_android(workspace: &Workspace, profile: NativeProfile, abis: &[Abi]) -> Result<()> {
    ensure_ndk(workspace)?;
    tools::ensure_boltffi(workspace)?;
    let inputs = native_library_inputs_digest(workspace)?;
    remove_selected_abis(workspace, abis)?;

    let temporary = workspace.temp_dir("boltffi-android")?;
    let pack_root = temporary.join("pack");
    let started = Instant::now();
    run_boltffi_pack_android(workspace, profile, &pack_root, abis)?;
    let elapsed_ms = started.elapsed().as_millis();

    let jni_source = locate_jni_libs(&pack_root)?;
    let production_jni = workspace.jni_libs();
    publish_selected_abis(&jni_source, &production_jni, abis)?;
    verify_native_tree(workspace, abis, profile)?;
    ensure!(
        inputs == native_library_inputs_digest(workspace)?,
        "native inputs changed during pack; refusing to certify artifact"
    );
    publish_android_libraries_stamp(workspace, profile, abis, &inputs)?;
    crate::util::emit_stderr(format_args!(
        "xtask: packaged {NATIVE_LIBRARY} for {} ABI(s) in {elapsed_ms} ms",
        abis.len()
    ));
    Ok(())
}

fn run_boltffi_generate_kotlin(workspace: &Workspace, output: &Path) -> Result<()> {
    fs::create_dir_all(output)?;
    let boltffi = tools::boltffi_binary(workspace)?;
    let mut command = Command::new(boltffi);
    command
        .current_dir(workspace.root.join("crates/lomo-native"))
        // Absolute target: boltffi may spawn cargo from crates/lomo-native; a relative
        // CARGO_TARGET_DIR would nest under crates/lomo-native/target.
        .env("CARGO_TARGET_DIR", workspace.rust_target())
        .args(["generate", "kotlin", "--deny-skipped", "--output"])
        .arg(output);
    run(&mut command)
}

fn run_boltffi_pack_android(
    workspace: &Workspace,
    profile: NativeProfile,
    pack_root: &Path,
    abis: &[Abi],
) -> Result<()> {
    fs::create_dir_all(pack_root)?;
    let kotlin_out = pack_root.join("kotlin");
    let jni_out = pack_root.join("jniLibs");
    let header_out = pack_root.join("include");
    fs::create_dir_all(&kotlin_out)?;
    fs::create_dir_all(&jni_out)?;
    fs::create_dir_all(&header_out)?;

    let overlay = pack_root.join("boltffi.overlay.toml");
    write_android_pack_overlay(&overlay, &kotlin_out, &jni_out, &header_out, abis)?;

    let boltffi = tools::boltffi_binary(workspace)?;
    let mut command = Command::new(boltffi);
    let ndk = workspace.ndk_root()?;
    command
        .current_dir(workspace.root.join("crates/lomo-native"))
        .env("CARGO_TARGET_DIR", workspace.rust_target())
        .env("ANDROID_NDK_HOME", &ndk)
        .env("ANDROID_NDK_ROOT", &ndk)
        .env("ANDROID_HOME", &workspace.android_sdk)
        .env("ANDROID_SDK_ROOT", &workspace.android_sdk)
        .args(["--overlay"])
        .arg(&overlay)
        // BoltFFI only forwards Cargo diagnostics when verbose. Its default failure output
        // lists target names but discards the compiler/linker error, which makes CI unauditable.
        .args(["pack", "android", "--verbose"]);
    // BoltFFI exports the NDK compiler and archiver for each target, but no ranlib. `cc` then
    // probes the host PATH for `llvm-ranlib` and otherwise invents `<triple>-ranlib`, which the
    // NDK no longer ships: vendored C builds (OpenSSL) pass only on hosts with a system LLVM.
    // Every binutil comes from the pinned NDK, never from the host.
    let ranlib = ndk_tool(workspace, "llvm-ranlib")?;
    for triple in android_pack_target_triples() {
        command.env(format!("RANLIB_{}", triple.replace('-', "_")), &ranlib);
    }
    match profile {
        NativeProfile::Dev => {}
        NativeProfile::Release => {
            // Size-first Android shipping profile. Do not also pass boltffi
            // `--release`: Cargo rejects combining that with `--profile`.
            apply_android_release_size_env(&mut command);
            command.args(["--cargo-arg", "--profile", "--cargo-arg", "release-android"]);
        }
        NativeProfile::ReleaseCi => {
            // Thin LTO for PR speed with the same panic/unwind size policy so
            // ELF contracts stay close to shipping characteristics.
            apply_android_release_size_env(&mut command);
            command.args(["--cargo-arg", "--profile", "--cargo-arg", "release-ci"]);
        }
    }
    run(&mut command)?;
    if !matches!(profile, NativeProfile::Dev) {
        strip_packaged_native_libraries(workspace, &jni_out, abis)?;
    }
    crate::util::emit_stderr(format_args!(
        "xtask: boltffi pack android published into {}",
        jni_out.display()
    ));
    Ok(())
}

fn strip_packaged_native_libraries(
    workspace: &Workspace,
    jni_root: &Path,
    abis: &[Abi],
) -> Result<()> {
    let strip = workspace
        .ndk_root()?
        .join("toolchains/llvm/prebuilt")
        .join(ndk_host_tag()?)
        .join("bin")
        .join("llvm-strip");
    if !strip.is_file() {
        bail!("llvm-strip missing: {}", strip.display());
    }
    for &abi in abis {
        let library = jni_root.join(abi.android_name()).join(NATIVE_LIBRARY);
        if !library.is_file() {
            bail!("pack output missing {}", library.display());
        }
        let mut command = Command::new(&strip);
        command.args(["--strip-all"]).arg(&library);
        run(&mut command)?;
    }
    Ok(())
}

fn write_android_pack_overlay(
    overlay: &Path,
    kotlin_out: &Path,
    jni_out: &Path,
    header_out: &Path,
    abis: &[Abi],
) -> Result<()> {
    let architectures = abis
        .iter()
        .map(|abi| format!("\"{}\"", abi.boltffi_arch()))
        .collect::<Vec<_>>()
        .join(", ");
    let text = format!(
        r#"[targets.android]
architectures = [{architectures}]

[targets.android.kotlin]
output = "{kotlin}"

[targets.android.pack]
output = "{jni}"

[targets.android.header]
output = "{header}"
"#,
        kotlin = escape_toml_path(kotlin_out),
        jni = escape_toml_path(jni_out),
        header = escape_toml_path(header_out),
    );
    fs::write(overlay, text).with_context(|| format!("failed to write {}", overlay.display()))
}

fn escape_toml_path(path: &Path) -> String {
    path.display().to_string().replace('\\', "\\\\")
}

const fn android_release_rustflags() -> &'static str {
    // panic=abort shipping still pulls std backtrace/gimli into the final .so.
    // immediate-abort + build-std (see android_release_cargo_z_args) drops that
    // weight. force-unwind-tables=no removes leftover DWARF unwind tables.
    // Pack-path only: host tooling keeps ordinary panic=abort.
    "-C force-unwind-tables=no -Zunstable-options -Cpanic=immediate-abort"
}

/// Extra Cargo `-Z` args required for the shipping Android size profile.
const fn android_release_build_std_args() -> &'static [&'static str] {
    // Requires `rust-src` on the pin (see rust-toolchain.toml) and RUSTC_BOOTSTRAP=1
    // so stable 1.96 accepts -Z. panic_abort is the std panic runtime companion for
    // immediate-abort; build-std rebuilds core/std without backtrace symbolization.
    &["-Z", "build-std=std,panic_abort"]
}

/// Target triples built by `boltffi pack android` for this repository.
const fn android_pack_target_triples() -> &'static [&'static str] {
    &[
        "aarch64-linux-android",
        "armv7-linux-androideabi",
        "i686-linux-android",
        "x86_64-linux-android",
    ]
}

fn apply_android_release_size_env(command: &mut Command) {
    // RUSTC_BOOTSTRAP unlocks -Z on the pin; do not set global RUSTFLAGS — that
    // would force immediate-abort onto host build-scripts/proc-macros and fail.
    command.env("RUSTC_BOOTSTRAP", "1");
    let rustflags = android_release_rustflags();
    for triple in android_pack_target_triples() {
        let key = format!(
            "CARGO_TARGET_{}_RUSTFLAGS",
            triple.replace('-', "_").to_ascii_uppercase()
        );
        command.env(key, rustflags);
    }
    for arg in android_release_build_std_args() {
        command.args(["--cargo-arg", arg]);
    }
}

fn locate_generated_kotlin(root: &Path) -> Result<PathBuf> {
    let preferred = root.join(GENERATED_PACKAGE_DIR).join(GENERATED_OWNER);
    if preferred.is_file() {
        return Ok(preferred);
    }
    // BoltFFI may emit multiple files; accept any single owner under the package path.
    let package_dir = root.join(GENERATED_PACKAGE_DIR);
    if package_dir.is_dir() {
        let mut kotlin_files = Vec::new();
        collect_kotlin_files(&package_dir, &mut kotlin_files)?;
        if kotlin_files.len() == 1 {
            return Ok(kotlin_files.remove(0));
        }
        if let Some(owner) = kotlin_files
            .iter()
            .find(|path| path.file_name().is_some_and(|name| name == GENERATED_OWNER))
        {
            return Ok(owner.clone());
        }
        // Multi-file package: concatenate is not allowed. Prefer the largest file as owner probe.
        if let Some(path) = kotlin_files
            .into_iter()
            .max_by_key(|path| fs::metadata(path).map_or(0, |meta| meta.len()))
        {
            return Ok(path);
        }
    }
    // Recursive search as last resort for layout drift (still fails if package identity wrong later).
    let mut found = Vec::new();
    collect_kotlin_files(root, &mut found)?;
    found
        .into_iter()
        .find(|path| {
            path.components()
                .any(|component| component.as_os_str() == "nativebridge")
        })
        .with_context(|| {
            format!(
                "BoltFFI Kotlin output missing under {} (expected package com.lomo.nativebridge)",
                root.display()
            )
        })
}

fn collect_kotlin_files(root: &Path, out: &mut Vec<PathBuf>) -> Result<()> {
    if !root.exists() {
        return Ok(());
    }
    for entry in fs::read_dir(root).with_context(|| format!("read {}", root.display()))? {
        let entry = entry?;
        let path = entry.path();
        if path.is_dir() {
            collect_kotlin_files(&path, out)?;
        } else if path.extension().is_some_and(|ext| ext == "kt") {
            out.push(path);
        }
    }
    Ok(())
}

fn locate_jni_libs(pack_root: &Path) -> Result<PathBuf> {
    let direct = pack_root.join("jniLibs");
    if direct.is_dir() {
        return Ok(direct);
    }
    // Some BoltFFI versions nest under dist/android/jniLibs even with overlay.
    let nested = pack_root.join("android/jniLibs");
    if nested.is_dir() {
        return Ok(nested);
    }
    bail!(
        "BoltFFI pack did not produce jniLibs under {}",
        pack_root.display()
    )
}

fn publish_selected_abis(source_root: &Path, destination_root: &Path, abis: &[Abi]) -> Result<()> {
    fs::create_dir_all(destination_root)?;
    for &abi in abis {
        let source_dir = source_root.join(abi.android_name());
        let source_lib = find_native_library(&source_dir)?;
        let destination_dir = destination_root.join(abi.android_name());
        remove_if_exists(&destination_dir)?;
        fs::create_dir_all(&destination_dir)?;
        let destination_lib = destination_dir.join(NATIVE_LIBRARY);
        if fs::hard_link(&source_lib, &destination_lib).is_err() {
            fs::copy(&source_lib, &destination_lib).with_context(|| {
                format!(
                    "failed to publish {} -> {}",
                    source_lib.display(),
                    destination_lib.display()
                )
            })?;
        }
        // Reject any residual dispatcher libraries if BoltFFI or older trees left them behind.
        for forbidden in ["libjnidispatch.so", "liblomo_native.so"] {
            let leftover = destination_dir.join(forbidden);
            if leftover.exists() {
                bail!(
                    "forbidden native library present after BoltFFI publish: {}",
                    leftover.display()
                );
            }
        }
    }
    Ok(())
}

fn find_native_library(abi_dir: &Path) -> Result<PathBuf> {
    let preferred = abi_dir.join(NATIVE_LIBRARY);
    if preferred.is_file() {
        return Ok(preferred);
    }
    // Accept BoltFFI default name and rename on publish.
    if !abi_dir.is_dir() {
        bail!("missing ABI pack directory {}", abi_dir.display());
    }
    let mut candidates = Vec::new();
    for entry in fs::read_dir(abi_dir).with_context(|| format!("read {}", abi_dir.display()))? {
        let path = entry?.path();
        if path.extension().is_some_and(|ext| ext == "so") {
            candidates.push(path);
        }
    }
    match candidates.as_slice() {
        [only] => Ok(only.clone()),
        [] => bail!("no .so in {}", abi_dir.display()),
        _ => bail!(
            "ambiguous native libraries in {}: {:?}",
            abi_dir.display(),
            candidates
        ),
    }
}

pub fn verify_native_tree(
    workspace: &Workspace,
    abis: &[Abi],
    profile: NativeProfile,
) -> Result<()> {
    let readelf = ndk_tool(workspace, "llvm-readelf")?;
    let mut total_bytes = 0u64;
    // Shipping honesty: release-class packs must never contain unstripped Dev libraries.
    let shipping = matches!(profile, NativeProfile::Release | NativeProfile::ReleaseCi);
    for &abi in abis {
        let path = workspace
            .jni_libs()
            .join(abi.android_name())
            .join(NATIVE_LIBRARY);
        verify_one_library(&readelf, abi, &path, shipping)?;
        // Production tree must not contain UniFFI/JNA leftovers.
        let dir = workspace.jni_libs().join(abi.android_name());
        for forbidden in ["libjnidispatch.so", "liblomo_native.so"] {
            let leftover = dir.join(forbidden);
            if leftover.exists() {
                bail!(
                    "forbidden legacy native library remains: {}",
                    leftover.display()
                );
            }
        }
        let bytes = fs::metadata(&path)
            .with_context(|| format!("stat {}", path.display()))?
            .len();
        total_bytes = total_bytes.saturating_add(bytes);
        crate::util::emit_stderr(format_args!(
            "xtask: verify {} {} bytes profile={profile:?} ({})",
            abi.android_name(),
            bytes,
            path.display()
        ));
    }
    // Shipping honesty only for release-class packs. Dev packs intentionally leave unstripped
    // libraries for faster host iteration and must not be cited as shipping GREEN.
    if !shipping {
        crate::util::emit_stderr(format_args!(
            "xtask: development pack native total={total_bytes}; shipping size is diagnosed separately"
        ));
    }
    Ok(())
}

fn verify_one_library(readelf: &Path, abi: Abi, path: &Path, shipping: bool) -> Result<()> {
    if !path.is_file() {
        bail!("native library is missing: {}", path.display());
    }
    let mut header = Command::new(readelf);
    header.args(["--file-header", path.to_string_lossy().as_ref()]);
    let header = text_output(&mut header)?;
    if !header.contains(abi.machine()) {
        bail!(
            "{} has wrong ELF architecture for {}",
            path.display(),
            abi.android_name()
        );
    }

    let mut dynamic = Command::new(readelf);
    dynamic.args(["--dynamic", path.to_string_lossy().as_ref()]);
    let dynamic = text_output(&mut dynamic)?;
    if dynamic.contains("libstdc++") || dynamic.contains("lomo_sync_ffi") {
        bail!("{} has a forbidden native dependency", path.display());
    }

    let mut exports = Command::new(readelf);
    exports.args(["--dyn-syms", path.to_string_lossy().as_ref()]);
    let exports = text_output(&mut exports)?;
    if !exports.contains("JNI_OnLoad") {
        bail!("{} is missing JNI_OnLoad", path.display());
    }
    for forbidden in ["uniffi_", "libjnidispatch", "Java_com_sun_jna"] {
        if exports.contains(forbidden) {
            bail!(
                "{} still exports forbidden legacy symbol substring {forbidden}",
                path.display()
            );
        }
    }
    // libgit2 needs zlib. Android system libz is the approved resolution path (libz-sys does not
    // vendor on Android). If zlib entry points remain undefined, DT_NEEDED must include libz.so —
    // otherwise device dlopen fails with UnsatisfiedLinkError (crc32/deflate).
    let needs_zlib = [" crc32", " deflate", " inflate"].iter().any(|symbol| {
        exports
            .lines()
            .any(|line| line.contains("UND") && line.contains(symbol))
    });
    if needs_zlib && !dynamic.contains("libz.so") {
        bail!(
            "{} has undefined zlib symbols without DT_NEEDED libz.so; force -lz on the final shared link",
            path.display()
        );
    }
    if shipping && has_debug_sections(readelf, path)? {
        bail!(
            "{} carries debug sections; unstripped Dev library must not ship as {}",
            path.display(),
            abi.android_name()
        );
    }
    if !shipping && !has_debug_sections(readelf, path)? {
        bail!(
            "{} lacks debug sections; a stripped library must not ship as a diagnosable Dev build",
            path.display()
        );
    }
    Ok(())
}

pub fn ndk_tool(workspace: &Workspace, name: &str) -> Result<PathBuf> {
    let tool = workspace
        .ndk_root()?
        .join("toolchains/llvm/prebuilt")
        .join(ndk_host_tag()?)
        .join("bin")
        .join(name);
    if !tool.is_file() {
        bail!(
            "NDK tool is missing: {}; run `just bootstrap`",
            tool.display()
        );
    }
    Ok(tool)
}

fn ensure_generated_not_tracked(workspace: &Workspace) -> Result<()> {
    let mut command = repository_command(workspace, "git");
    command.args([
        "ls-files",
        "--",
        "apps/android/native-bindings/src",
        "apps/android/app/jniLibs",
    ]);
    let tracked = text_output(&mut command)?;
    if !tracked.trim().is_empty() {
        bail!("generated bindings/native libraries are tracked by Git:\n{tracked}");
    }
    Ok(())
}

fn ensure_ndk(workspace: &Workspace) -> Result<()> {
    let ndk = workspace.ndk_root()?;
    if !ndk.join("toolchains/llvm/prebuilt").is_dir() {
        bail!(
            "Android NDK {} is missing at {}; run `just bootstrap`",
            crate::workspace::NDK_VERSION,
            ndk.display()
        );
    }
    Ok(())
}

fn remove_selected_abis(workspace: &Workspace, abis: &[Abi]) -> Result<()> {
    fs::create_dir_all(workspace.jni_libs())?;
    for abi in abis {
        remove_if_exists(&workspace.jni_libs().join(abi.android_name()))?;
    }
    Ok(())
}

/// Normalize generated Kotlin: drop suppressions, reject unchecked helper leakage, enforce package.
///
/// # Errors
///
/// Returns an error when the package line is missing or not `com.lomo.nativebridge`,
/// suppression annotations remain, or an unchecked cast helper is still referenced.
pub fn canonicalize_binding(text: &str) -> Result<String> {
    let package = text
        .lines()
        .position(|line| line.starts_with("package "))
        .context("generated binding has no package declaration")?;
    let package_line = text
        .lines()
        .nth(package)
        .context("generated binding package line disappeared")?;
    if package_line.trim() != "package com.lomo.nativebridge" {
        bail!("generated package must be com.lomo.nativebridge, found {package_line}");
    }

    let mut canonical = String::from(
        "// Generated from crates/lomo-native by lomo-xtask + BoltFFI.\n// Do not edit manually.\n\n",
    );
    // Keep required file-level opt-ins that appear before the package declaration.
    for line in text.lines().take(package) {
        let trimmed = line.trim_start();
        if trimmed.starts_with("@file:OptIn") {
            canonical.push_str(line.trim_start());
            canonical.push('\n');
        }
    }
    if canonical.contains("@file:OptIn") {
        canonical.push('\n');
    }
    for line in text.lines().skip(package) {
        let trimmed = line.trim_start();
        if trimmed.starts_with("@Suppress")
            || trimmed.starts_with("@file:Suppress")
            || trimmed.starts_with("@SuppressLint")
            || trimmed.starts_with("@SuppressWarnings")
        {
            continue;
        }
        canonical.push_str(line);
        canonical.push('\n');
    }
    // BoltFFI emits redundant `.toInt()` on parenthesized already-Int wire-size expressions under
    // Kotlin 2.x (nested records, UTF-8 string sequences, and closed enum sequences).
    canonical = canonical.replace(")).toInt()", "))");
    canonical = canonical.replace("(4).toInt()", "4");
    canonical = repair_native_loader_block(&canonical)?;

    if canonical.contains("@Suppress")
        || canonical.contains("@file:Suppress")
        || canonical.contains("@SuppressLint")
        || canonical.contains("@SuppressWarnings")
    {
        bail!("canonical BoltFFI Kotlin still contains suppression annotations");
    }

    // Drop unused unchecked cast helper when it is never referenced beyond its declaration.
    if let Some(helper_name) = find_unsafe_cast_helper(&canonical) {
        let references = canonical.matches(&helper_name).count();
        if references == 1 {
            canonical = strip_helper_function(&canonical, &helper_name);
        } else if references > 1 {
            bail!(
                "generated Kotlin still references unchecked cast helper {helper_name}; refusing publish"
            );
        }
    }

    if canonical.contains("as ")
        && canonical.contains("Unchecked")
        && canonical.to_lowercase().contains("unsafe")
    {
        // Keep this soft: only the named helper is a hard fail above.
    }

    Ok(canonical)
}

/// `BoltFFI` `desktop_loader = "none"` currently emits a truncated `Native` init (missing `}` for
/// the Android-only load branch / init / object). Repair that known shape before publish.
fn repair_native_loader_block(text: &str) -> Result<String> {
    let broken = "if (isAndroidRuntime) {\n            System.loadLibrary(androidLibrary)\n    }\n    @JvmStatic external fun";
    if !text.contains(broken) {
        // Already balanced or different generator shape.
        if text.contains("private object Native") {
            let opens = text.matches('{').count();
            let closes = text.matches('}').count();
            if opens != closes {
                bail!(
                    "generated Kotlin has unbalanced braces ({opens} open / {closes} close) and no known Native-loader repair pattern"
                );
            }
        }
        return Ok(text.to_owned());
    }
    let fixed = "if (isAndroidRuntime) {\n            System.loadLibrary(androidLibrary)\n        }\n    }\n\n    @JvmStatic external fun";
    Ok(text.replacen(broken, fixed, 1))
}

fn find_unsafe_cast_helper(text: &str) -> Option<String> {
    for name in ["boltffiUnsafeCast", "unsafeCast", "uncheckedCast"] {
        if text.contains(name) {
            return Some(name.to_owned());
        }
    }
    None
}

fn strip_helper_function(text: &str, helper_name: &str) -> String {
    let marker = format!("fun {helper_name}");
    let Some(start) = text.find(&marker) else {
        return text.to_owned();
    };
    // Walk backwards to include any KDoc/annotations immediately above the helper.
    let prefix = text.get(..start).unwrap_or("");
    let line_start = prefix.rfind('\n').map_or(0, |index| index + 1);
    let rest = text.get(start..).unwrap_or("");
    // Nursery `option_if_let_else` would force a less readable map_or_else over brace matching.
    #[expect(
        clippy::option_if_let_else,
        reason = "brace-depth scan is clearer than map_or_else nesting"
    )]
    let end = if let Some(brace) = rest.find('{') {
        // Block body: match braces.
        let mut depth = 0i32;
        let mut cursor = start + brace;
        let bytes = text.as_bytes();
        while cursor < bytes.len() {
            match bytes.get(cursor).copied() {
                Some(b'{') => depth += 1,
                Some(b'}') => {
                    depth -= 1;
                    if depth == 0 {
                        cursor += 1;
                        cursor += usize::from(bytes.get(cursor) == Some(&b'\n'));
                        break;
                    }
                }
                _ => {}
            }
            cursor += 1;
        }
        cursor
    } else if let Some(newline) = rest.find('\n') {
        // Expression body on one line: `fun name(...) = expr`.
        start + newline + 1
    } else {
        text.len()
    };
    let mut out = String::new();
    out.push_str(text.get(..line_start).unwrap_or(""));
    out.push_str(text.get(end..).unwrap_or(""));
    out
}

fn ndk_host_tag() -> Result<&'static str> {
    match (std::env::consts::OS, std::env::consts::ARCH) {
        ("linux", "x86_64") => Ok("linux-x86_64"),
        ("macos", "x86_64" | "aarch64") => Ok("darwin-x86_64"),
        (os, architecture) => bail!("unsupported NDK host: {os}-{architecture}"),
    }
}

pub struct AbiStashGuard {
    stashed: Vec<(PathBuf, PathBuf)>,
    kotlin_build: PathBuf,
}

impl AbiStashGuard {
    pub fn stash_unselected(workspace: &Workspace, selected_abis: &[Abi]) -> Result<Self> {
        let jni_libs = workspace.jni_libs();
        let stash_dir = workspace.build_state_dir().join("jni-stash");
        fs::create_dir_all(&stash_dir)?;
        let stashed = stash_unselected_in_dir(&jni_libs, &stash_dir, selected_abis)?;

        if !stashed.is_empty() {
            crate::util::emit_stderr(format_args!(
                "xtask: stashed {} unselected ABI directory(ies) for packaging isolation",
                stashed.len()
            ));
            invalidate_derived_packaging(&workspace.kotlin_build)?;
        }

        Ok(Self {
            stashed,
            kotlin_build: workspace.kotlin_build.clone(),
        })
    }
}

/// Gradle's up-to-date tracking does not reliably observe the rename-based jniLibs stash, so
/// merge/package tasks can stay "up-to-date" against a tree that no longer matches — in either
/// direction (subset stash or full restore). Once the jniLibs tree changed, every artifact
/// derived from it is provably stale: merged native-lib intermediates, their incremental
/// snapshots, and packaged APKs all must be rebuilt against the current selection.
fn invalidate_derived_packaging(kotlin_build: &Path) -> Result<()> {
    let tasks = kotlin_build.join("tasks");
    if !tasks.is_dir() {
        return Ok(());
    }
    for entry in fs::read_dir(&tasks)? {
        let app_build = entry?.path().join("gradle-project").join("build");
        if !app_build.is_dir() {
            continue;
        }
        for relative in [
            "_app/intermediates/merged_jni_libs",
            "_app/intermediates/merged_native_libs",
            "_app/intermediates/merged_test_only_native_libs",
            "_app/intermediates/stripped_native_libs",
            "_app/outputs",
        ] {
            remove_if_exists(&app_build.join(relative))?;
        }
        let incremental = app_build.join("_app/intermediates/incremental");
        if incremental.is_dir() {
            for sub in fs::read_dir(&incremental)? {
                let name = sub?.file_name().to_string_lossy().into_owned();
                if name.contains("JniLibFolders") || name.starts_with("package") {
                    remove_if_exists(&incremental.join(&name))?;
                }
            }
        }
    }
    for apk in crate::util::find_files(&tasks, "apk")? {
        fs::remove_file(&apk)
            .with_context(|| format!("failed to remove stale APK {}", apk.display()))?;
        crate::util::emit_stderr(format_args!(
            "xtask: invalidated stale APK {} (jniLibs ABI selection changed)",
            apk.display()
        ));
    }
    Ok(())
}

fn stash_unselected_in_dir(
    jni_libs: &Path,
    stash_dir: &Path,
    selected_abis: &[Abi],
) -> Result<Vec<(PathBuf, PathBuf)>> {
    let mut stashed = Vec::new();
    if jni_libs.is_dir() {
        for entry in fs::read_dir(jni_libs)? {
            let entry = entry?;
            let path = entry.path();
            if path.is_dir() {
                let folder_name = entry.file_name();
                let name_str = folder_name.to_string_lossy();
                let is_selected = selected_abis
                    .iter()
                    .any(|abi| abi.android_name() == name_str);
                if is_selected {
                    continue;
                }
                let target = stash_dir.join(&folder_name);
                remove_if_exists(&target)?;
                fs::rename(&path, &target).with_context(|| {
                    format!("failed to stash {} -> {}", path.display(), target.display())
                })?;
                stashed.push((target, path));
            }
        }
    }
    Ok(stashed)
}

impl Drop for AbiStashGuard {
    fn drop(&mut self) {
        let changed_tree = !self.stashed.is_empty();
        for (stashed_path, original_path) in self.stashed.drain(..) {
            if stashed_path.exists() {
                if let Some(parent) = original_path.parent()
                    && let Err(err) = fs::create_dir_all(parent)
                {
                    crate::util::emit_stderr(format_args!(
                        "xtask: warning: failed to prepare ABI restore directory {}: {err}",
                        parent.display()
                    ));
                    continue;
                }
                if let Err(err) = remove_if_exists(&original_path) {
                    crate::util::emit_stderr(format_args!(
                        "xtask: warning: failed to clear ABI restore target {}: {err}",
                        original_path.display()
                    ));
                    continue;
                }
                if let Err(err) = fs::rename(&stashed_path, &original_path) {
                    crate::util::emit_stderr(format_args!(
                        "xtask: warning: failed to restore stashed ABI {} -> {}: {err}",
                        stashed_path.display(),
                        original_path.display()
                    ));
                }
            }
        }
        if changed_tree && let Err(err) = invalidate_derived_packaging(&self.kotlin_build) {
            crate::util::emit_stderr(format_args!(
                "xtask: warning: failed to invalidate derived packaging after ABI restore: {err}"
            ));
        }
    }
}
