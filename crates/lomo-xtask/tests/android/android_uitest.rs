#[cfg(test)]
mod tests {
    use std::{fs, path::Path, process::Command};

    use anyhow::{Context, Result, ensure};
    use lomo_xtask::{repository_root, uitest_flow_files};

    const FLOW_DIR: &str = "apps/android/uitest/flows";
    /// Generated anchor families: `BenchmarkAnchorContract` produces these ids per
    /// runtime value (tag path, memo id, revision id), so a flow token is valid when
    /// the contract file pins the family prefix inside its generator literal.
    const GENERATED_ANCHOR_PREFIXES: &[&str] = &[
        "benchmark_drawer_tag_",
        "benchmark_memo_card_",
        "benchmark_memo_menu_",
        "benchmark_version_history_card_",
        "benchmark_version_history_restore_",
    ];

    fn read(path: &Path) -> Result<String> {
        fs::read_to_string(path).with_context(|| format!("read {}", path.display()))
    }

    #[test]
    fn discovery_includes_new_top_level_flows_in_order_and_rejects_an_empty_suite() -> Result<()> {
        let root = tempfile::tempdir()?;
        let dir = root.path().join(FLOW_DIR);
        fs::create_dir_all(dir.join("tablet"))?;
        fs::write(dir.join("tablet/wide.yaml"), "appId: com.lomo.app")?;
        fs::write(dir.join("notes.md"), "not a flow")?;
        ensure!(uitest_flow_files(root.path(), &[]).is_err());
        let first = dir.join("alpha.yaml");
        let last = dir.join("zulu.yaml");
        fs::write(&last, "appId: com.lomo.app")?;
        fs::write(&first, "appId: com.lomo.app")?;
        ensure!(uitest_flow_files(root.path(), &[])? == [first, last]);
        Ok(())
    }

    #[test]
    fn selectors_resolve_names_files_and_explicit_nested_paths() -> Result<()> {
        let root = tempfile::tempdir()?;
        let dir = root.path().join(FLOW_DIR);
        fs::create_dir_all(dir.join("tablet"))?;
        let nested = dir.join("tablet/wide.yaml");
        fs::write(&nested, "appId: com.lomo.app")?;
        let absolute = nested.to_string_lossy();
        for selector in [
            "tablet/wide",
            "tablet/wide.yaml",
            "apps/android/uitest/flows/tablet/wide",
            "apps/android/uitest/flows/tablet/wide.yaml",
            &absolute,
        ] {
            let resolved = uitest_flow_files(root.path(), &[selector.to_owned()])?;
            ensure!(
                resolved.as_slice() == std::slice::from_ref(&nested),
                "{selector}"
            );
        }
        Ok(())
    }

    #[test]
    fn invalid_arguments_fail_before_device_work() -> Result<()> {
        for argument in ["--bogus-flag", "--avd", "bogus-flow"] {
            let output = Command::new(env!("CARGO_BIN_EXE_lomo-xtask"))
                .args(["uitest", argument])
                .output()?;
            ensure!(!output.status.success());
            ensure!(String::from_utf8(output.stderr)?.contains(argument));
        }
        Ok(())
    }

    #[test]
    fn committed_flow_selectors_match_anchor_contract_and_runflow_targets() -> Result<()> {
        let root = repository_root()?;
        let anchors =
            read(&root.join("apps/android/app/src/benchmark/BenchmarkAnchorContract.kt"))?;
        for flow in uitest_flow_files(&root, &[])? {
            let text = read(&flow)?;
            let stem = flow
                .file_stem()
                .and_then(|stem| stem.to_str())
                .context("flow file name must be UTF-8")?;
            ensure!(
                text.contains("appId: com.lomo.app"),
                "{stem} must target com.lomo.app"
            );
            for token in text
                .split(|c: char| !(c.is_ascii_alphanumeric() || c == '_'))
                .filter(|token| token.starts_with("benchmark_"))
            {
                if anchors.contains(&format!("\"{token}\"")) {
                    continue;
                }
                let generated = GENERATED_ANCHOR_PREFIXES.iter().find(|prefix| {
                    token.starts_with(**prefix) && anchors.contains(&format!("\"{prefix}"))
                });
                ensure!(
                    generated.is_some(),
                    "{stem} selects {token} but BenchmarkAnchorContract.kt neither defines \
                     it literally nor pins a generated family prefix for it"
                );
            }
            for (index, line) in text.lines().enumerate() {
                let Some(target) = line.trim().strip_prefix("- runFlow:") else {
                    continue;
                };
                let target = target.trim();
                if target.is_empty() {
                    // Guarded/inline block form: `when:`/`commands:`/`file:` must follow.
                    ensure!(
                        text.contains("when:")
                            || text.contains("commands:")
                            || text.contains("file:"),
                        "{stem}:{} bare runFlow must carry when/commands/file",
                        index + 1
                    );
                    continue;
                }
                if let Some(inline) = target.strip_prefix('{') {
                    ensure!(
                        inline.contains("file:"),
                        "{stem}:{} inline runFlow must carry file:",
                        index + 1
                    );
                    continue;
                }
                let target_path = flow
                    .parent()
                    .context("flow must live in a directory")?
                    .join(target);
                ensure!(
                    target_path.is_file(),
                    "{stem}:{} runFlow target {target} does not exist",
                    index + 1
                );
            }
        }
        Ok(())
    }

    #[cfg(unix)]
    #[test]
    fn maestro_receives_the_selected_device_and_publishes_the_result_even_after_a_failure()
    -> Result<()> {
        use std::os::unix::fs::PermissionsExt as _;

        let root = tempfile::tempdir()?;
        let sdk = root.path().join("sdk");
        fs::create_dir_all(sdk.join("platform-tools"))?;
        let adb = sdk.join("platform-tools/adb");
        let maestro = root.path().join("maestro");
        fs::write(
            &adb,
            r#"#!/bin/sh
case "$*" in
  devices) echo 'fixture device'; echo 'unselected device' ;;
  *unselected*) touch "$LOMO_REPORTS_DIR/queried-unselected"; exit 1 ;;
  *ro.product.cpu.abilist) echo x86_64 ;;
  *ro.build.version.sdk) echo 36 ;;
  *'settings put secure stylus_handwriting_enabled 0') touch "$LOMO_REPORTS_DIR/stylus-disabled" ;;
  *'settings put '*) ;;
  *'getprop '*|*boot_id) echo fake ;;
  *) exit 1 ;;
esac
"#,
        )?;
        fs::write(
            &maestro,
            r#"#!/bin/sh
if [ "$1" = --version ]; then echo local-fixture; exit; fi
[ "$1" = test ] || exit 2
while [ "$#" -gt 0 ]; do
  case "$1" in
    --test-output-dir) shift; dir=$1 ;;
    --udid) shift; serial=$1 ;;
    *.yaml) flow=$1 ;;
  esac
  shift
done
[ "$serial" = fixture ] && mkdir -p "$dir" && touch "$dir/screen" || exit 3
case "$flow" in */fail.yaml) exit 1 ;; esac
"#,
        )?;
        for program in [adb, maestro.clone()] {
            fs::set_permissions(program, fs::Permissions::from_mode(0o755))?;
        }
        let failed = root.path().join("fail.yaml");
        let passed = root.path().join("pass.yaml");
        for file in [&failed, &passed] {
            fs::write(file, "appId: com.lomo.app")?;
        }
        let output = Command::new(env!("CARGO_BIN_EXE_lomo-xtask"))
            .args(["uitest", "--no-install"])
            .arg(failed)
            .arg(passed)
            .env("LOMO_KOTLIN_ANDROID_SDK", sdk)
            .env("ANDROID_SERIAL", "fixture")
            .env("MAESTRO", maestro)
            .env("LOMO_REPORTS_DIR", root.path())
            .output()?;
        ensure!(!output.status.success());
        ensure!(root.path().join("stylus-disabled").exists());
        ensure!(!root.path().join("queried-unselected").exists());
        let reports = root.path().join("android-uitest");
        let report: serde_json::Value =
            serde_json::from_str(&read(&reports.join("android-uitest.v1.json"))?)?;
        ensure!(
            report
                .pointer("/maestro/pinned")
                .and_then(serde_json::Value::as_str)
                == Some(lomo_xtask::MAESTRO_VERSION)
        );
        ensure!(report.pointer("/flows/0/status").context("failed result")? == "failed");
        ensure!(report.pointer("/flows/1/status").context("next result")? == "passed");
        ensure!(reports.join("pass/screen").is_file());
        Ok(())
    }
}
