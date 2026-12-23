use std::{
    ffi::OsStr,
    fs,
    io::{self, Write},
    path::{Path, PathBuf},
    process::{Command, Output},
};

use anyhow::{Context, Result, bail, ensure};
use sha2::{Digest, Sha256};
use yaml_rust2::{Yaml, YamlLoader};

use crate::workspace::Workspace;

pub fn file_sha256(path: &Path) -> Result<String> {
    let mut file = fs::File::open(path).with_context(|| format!("hash {}", path.display()))?;
    let mut digest = Sha256::new();
    let mut buffer = [0u8; 16 * 1024];
    loop {
        let count = io::Read::read(&mut file, &mut buffer)?;
        if count == 0 {
            break;
        }
        digest.update(buffer.get(..count).context("hash buffer length")?);
    }
    Ok(lomo_core::hex_encode(&digest.finalize()))
}

/// Parses a single-document YAML mapping file; anything else fails closed.
///
/// # Errors
/// Returns an error when the file is unreadable, is not valid YAML, does not hold
/// exactly one document, or the document is not a mapping.
pub fn load_yaml_document(path: &Path) -> Result<Yaml> {
    let source = fs::read_to_string(path).with_context(|| format!("read {}", path.display()))?;
    let mut documents = YamlLoader::load_from_str(&source)
        .with_context(|| format!("{} must be valid YAML", path.display()))?;
    ensure!(
        documents.len() == 1,
        "{} must contain one YAML document",
        path.display()
    );
    let document = documents.pop().context("missing YAML document")?;
    ensure!(
        document.as_hash().is_some(),
        "{} must be a mapping",
        path.display()
    );
    Ok(document)
}

/// Parse `text` as a TOML document whose comments and formatting survive targeted
/// rewrites (`toml_edit::DocumentMut`).
///
/// # Errors
/// Returns an error naming `origin` when `text` is not valid TOML.
pub fn load_toml_document(text: &str, origin: &str) -> Result<toml_edit::DocumentMut> {
    text.parse::<toml_edit::DocumentMut>()
        .with_context(|| format!("{origin} must be valid TOML"))
}

/// Write one stderr status line for operator-facing xtask progress (CLI surface).
pub fn emit_stderr(args: std::fmt::Arguments<'_>) {
    match writeln!(io::stderr(), "{args}") {
        Ok(()) => {}
        Err(_write_error) => {}
    }
}

pub fn run(command: &mut Command) -> Result<()> {
    announce(command);
    let status = command
        .stdout(io::stderr())
        .stdin(std::process::Stdio::null())
        .status()
        .context("failed to start command")?;
    if !status.success() {
        bail!("command failed with {status}: {}", describe(command));
    }
    Ok(())
}

pub fn output(command: &mut Command) -> Result<Output> {
    announce(command);
    let output = command.output().context("failed to start command")?;
    if !output.status.success() {
        bail!(
            "command failed with {}: {}\n{}",
            output.status,
            describe(command),
            String::from_utf8_lossy(&output.stderr)
        );
    }
    Ok(output)
}

pub fn text_output(command: &mut Command) -> Result<String> {
    let output = output(command)?;
    String::from_utf8(output.stdout).context("command output is not UTF-8")
}

pub fn cargo(workspace: &Workspace) -> Command {
    let mut command = Command::new("cargo");
    command
        .current_dir(&workspace.root)
        .env_remove("CARGO")
        .env("CARGO_TARGET_DIR", workspace.rust_target());
    prepend_tool_path(workspace, &mut command);
    command
}

pub fn repository_command(workspace: &Workspace, program: impl AsRef<OsStr>) -> Command {
    let mut command = Command::new(program);
    command.current_dir(&workspace.root).env_remove("CARGO");
    prepend_tool_path(workspace, &mut command);
    command
}

pub fn kotlin(workspace: &Workspace) -> Result<Command> {
    workspace.prepare_kotlin_invocation()?;
    let wrapper = workspace.root.join("kotlin");
    if !wrapper.is_file() {
        bail!("Kotlin Toolchain wrapper is missing: {}", wrapper.display());
    }
    let mut command = Command::new(wrapper);
    command
        .current_dir(&workspace.root)
        .env("LOMO_XTASK", std::env::current_exe()?)
        .env("HOME", &workspace.kotlin_home)
        .env("XDG_CACHE_HOME", &workspace.kotlin_cache)
        .env("XDG_DATA_HOME", &workspace.kotlin_data)
        .env("XDG_CONFIG_HOME", &workspace.kotlin_config)
        .env("GRADLE_OPTS", gradle_options(workspace))
        .env("ANDROID_HOME", &workspace.android_sdk)
        .env("ANDROID_SDK_ROOT", &workspace.android_sdk)
        .env("ANDROID_USER_HOME", &workspace.android_home)
        .env(
            "KOTLIN_CLI_BOOTSTRAP_CACHE_DIR",
            &workspace.kotlin_cli_cache,
        )
        .env("KOTLIN_CLI_NO_WELCOME_BANNER", "1")
        .env("GRADLE_USER_HOME", &workspace.gradle_home)
        .arg("--log-level=warn");
    Ok(command)
}

pub fn policy_script(workspace: &Workspace, relative: &str) -> Command {
    let mut command = repository_command(workspace, workspace.root.join(relative));
    command
        .env("HOME", &workspace.kotlin_home)
        .env("XDG_CACHE_HOME", &workspace.kotlin_cache)
        .env("XDG_DATA_HOME", &workspace.kotlin_data)
        .env("XDG_CONFIG_HOME", &workspace.kotlin_config)
        .env("GRADLE_OPTS", gradle_options(workspace))
        .env("ANDROID_HOME", &workspace.android_sdk)
        .env("ANDROID_SDK_ROOT", &workspace.android_sdk)
        .env("ANDROID_USER_HOME", &workspace.android_home)
        .env(
            "KOTLIN_CLI_BOOTSTRAP_CACHE_DIR",
            &workspace.kotlin_cli_cache,
        )
        .env("GRADLE_USER_HOME", &workspace.gradle_home)
        .env("LOMO_KOTLIN_ANDROID_SDK", &workspace.android_sdk)
        .env("LOMO_KOTLIN_WRAPPER", workspace.root.join("kotlin"))
        .env("LOMO_GENERATED_ROOT", workspace.lomo_output_dir())
        .env("LOMO_REPORTS_DIR", workspace.reports_dir())
        .env(
            "LOMO_KOTLIN_TEST_MODULE_ARGS",
            "--include-module=app --include-module=data --include-module=detekt-rules --include-module=domain --include-module=ui-components",
        );
    command
}

pub fn find_files(root: &Path, extension: &str) -> Result<Vec<PathBuf>> {
    let mut matches = Vec::new();
    if !root.exists() {
        return Ok(matches);
    }
    let mut pending = vec![root.to_owned()];
    while let Some(directory) = pending.pop() {
        for entry in fs::read_dir(&directory)
            .with_context(|| format!("failed to read {}", directory.display()))?
        {
            let path = entry?.path();
            if path.is_dir() {
                pending.push(path);
            } else if path.extension().is_some_and(|value| value == extension) {
                matches.push(path);
            }
        }
    }
    matches.sort();
    Ok(matches)
}

pub fn remove_if_exists(path: &Path) -> Result<()> {
    if path.is_dir() {
        fs::remove_dir_all(path).with_context(|| format!("failed to remove {}", path.display()))?;
    } else if path.exists() {
        fs::remove_file(path).with_context(|| format!("failed to remove {}", path.display()))?;
    }
    Ok(())
}

fn prepend_tool_path(workspace: &Workspace, command: &mut Command) {
    let mut paths = vec![workspace.tool_bin()];
    if let Some(existing) = std::env::var_os("PATH") {
        paths.extend(std::env::split_paths(&existing));
    }
    if let Ok(joined) = std::env::join_paths(paths) {
        command.env("PATH", joined);
    }
}

fn gradle_options(workspace: &Workspace) -> String {
    format!("-Duser.home={}", workspace.kotlin_home.display())
}

fn announce(command: &Command) {
    emit_stderr(format_args!("xtask: {}", describe(command)));
}

fn describe(command: &Command) -> String {
    let mut parts = vec![command.get_program().to_string_lossy().into_owned()];
    parts.extend(
        command
            .get_args()
            .map(|arg| arg.to_string_lossy().into_owned()),
    );
    parts.join(" ")
}
