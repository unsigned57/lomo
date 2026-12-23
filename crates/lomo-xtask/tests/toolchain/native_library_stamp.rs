#[cfg(test)]
mod tests {
    use std::{fs, process::Command};

    use anyhow::{Context, Result, ensure};
    use lomo_xtask::{
        Abi, NativeProfile, Workspace, android_libraries_reusable, write_android_libraries_stamp,
    };

    /// Minimal repository shaped like the real tree: `lomo-native` path-depends on
    /// `lomo-store`, so a source edit in the dependency must invalidate the artifact.
    /// Every input the digest contract reads exists; nothing else in the fake root does.
    fn fixture() -> Result<(tempfile::TempDir, Workspace)> {
        let temporary = tempfile::tempdir().context("tempdir")?;
        let root = temporary.path().to_path_buf();
        let write = |relative: &str, body: &str| -> Result<()> {
            let path = root.join(relative);
            if let Some(parent) = path.parent() {
                fs::create_dir_all(parent)
                    .with_context(|| format!("create {}", parent.display()))?;
            }
            fs::write(&path, body).with_context(|| format!("write {}", path.display()))
        };
        write(
            "crates/lomo-native/Cargo.toml",
            "[package]\nname = \"lomo-native\"\n\n[dependencies]\nlomo-store = { path = \"../lomo-store\" }\n",
        )?;
        write(
            "crates/lomo-native/src/lib.rs",
            "pub fn native_entry() -> u32 { 1 }\n",
        )?;
        write(
            "crates/lomo-native/boltffi.toml",
            "[package]\nname = \"lomo-native\"\n",
        )?;
        write(
            "crates/lomo-store/Cargo.toml",
            "[package]\nname = \"lomo-store\"\n",
        )?;
        write(
            "crates/lomo-store/src/lib.rs",
            "pub fn store_entry() -> u32 { 2 }\n",
        )?;
        write("Cargo.toml", "[workspace]\nmembers = [\"crates/*\"]\n")?;
        write(
            "crates/lomo-xtask/Cargo.toml",
            "[package]\nname = \"lomo-xtask\"\n",
        )?;
        write("crates/lomo-xtask/src/lib.rs", "mod native;\n")?;
        write("Cargo.lock", "version = 4\n")?;
        write("quality/tools.toml", "[boltffi]\nrev = \"pinned\"\n")?;
        write(
            "rust-toolchain.toml",
            include_str!("../../../../rust-toolchain.toml"),
        )?;
        write(
            "crates/lomo-xtask/src/native.rs",
            "// build-flag owner stub\n",
        )?;

        let workspace = Workspace {
            root: root.clone(),
            rust: root.clone(),
            cargo_home: root.join("cargo-home"),
            rust_target: root.join("target/cargo"),
            lomo_output: root.join("target/lomo"),
            tool_root: root.join("tools"),
            android_sdk: root.join("sdk"),
            kotlin_home: root.join("kotlin-home"),
            kotlin_cache: root.join("kotlin-cache"),
            kotlin_data: root.join("kotlin-data"),
            kotlin_config: root.join("kotlin-config"),
            android_home: root.join("android-home"),
            kotlin_cli_cache: root.join("kotlin-cli-cache"),
            gradle_home: root.join("gradle-home"),
            kotlin_build: root.join("kotlin-build"),
            reports_dir: root.join("reports"),
        };
        Ok((temporary, workspace))
    }

    fn plant_library(workspace: &Workspace, abi: Abi, bytes: &[u8]) -> Result<()> {
        let dir = workspace.jni_libs().join(abi.android_name());
        fs::create_dir_all(&dir).with_context(|| format!("create {}", dir.display()))?;
        fs::write(dir.join(lomo_xtask::NATIVE_LIBRARY), bytes).context("plant .so")
    }

    #[test]
    fn only_linked_sources_and_build_settings_invalidate_the_native_library() -> Result<()> {
        let (_temporary, workspace) = fixture()?;
        let current = || android_libraries_reusable(&workspace, NativeProfile::Dev, &[Abi::X86_64]);
        let stamp =
            || write_android_libraries_stamp(&workspace, NativeProfile::Dev, &[Abi::X86_64]);
        plant_library(&workspace, Abi::X86_64, b"dev-jni-bytes")?;
        stamp()?;
        fs::write(
            workspace.root.join("crates/lomo-xtask/src/verification.rs"),
            "pub fn check() {}\n",
        )?;
        ensure!(current()?, "an unrelated check forced a native rebuild");
        fs::write(
            workspace.root.join("crates/lomo-xtask/src/native.rs"),
            "// changed packaging flags\n",
        )?;
        ensure!(
            !current()?,
            "a different build recipe reused the old binary"
        );

        let codec = workspace.root.join("crates/codec");
        fs::create_dir_all(codec.join("src"))?;
        fs::write(codec.join("Cargo.toml"), "[package]\nname = \"codec\"\n")?;
        fs::write(codec.join("src/lib.rs"), "pub fn version() -> u8 { 1 }\n")?;
        let manifest = workspace.root.join("crates/lomo-store/Cargo.toml");
        fs::write(
            manifest,
            "[package]\nname = \"lomo-store\"\n[target.'cfg(target_os = \"android\")'.dependencies]\ncodec = { path = \"../codec\", optional = true }\n",
        )?;
        stamp()?;
        ensure!(current()?);
        fs::write(codec.join("src/lib.rs"), "pub fn version() -> u8 { 2 }\n")?;
        ensure!(!current()?, "transitive Android source changes were missed");
        Ok(())
    }

    #[test]
    fn stamped_tree_reuses_and_source_or_artifact_mutation_denies() -> Result<()> {
        let (_temporary, workspace) = fixture()?;
        plant_library(&workspace, Abi::X86_64, b"dev-jni-bytes")?;
        write_android_libraries_stamp(&workspace, NativeProfile::Dev, &[Abi::X86_64])?;

        ensure!(
            android_libraries_reusable(&workspace, NativeProfile::Dev, &[Abi::X86_64])?,
            "unchanged stamped tree must reuse"
        );

        // Source mutation in a linked path dependency ⇒ the artifact can no longer be
        // attributed to the current sources — the core audit defect.
        fs::write(
            workspace.root.join("crates/lomo-store/src/lib.rs"),
            "pub fn store_entry() -> u32 { 3 } // changed\n",
        )?;
        ensure!(
            !android_libraries_reusable(&workspace, NativeProfile::Dev, &[Abi::X86_64])?,
            "a source change must deny reuse"
        );
        Ok(())
    }

    #[test]
    fn artifact_or_stamp_integrity_failures_deny_reuse() -> Result<()> {
        let (_temporary, workspace) = fixture()?;
        plant_library(&workspace, Abi::X86_64, b"dev-jni-bytes")?;
        write_android_libraries_stamp(&workspace, NativeProfile::Dev, &[Abi::X86_64])?;

        // Bytes swapped after stamping ⇒ stamped output digest mismatches.
        plant_library(&workspace, Abi::X86_64, b"swapped-jni-bytes")?;
        ensure!(
            !android_libraries_reusable(&workspace, NativeProfile::Dev, &[Abi::X86_64])?,
            "tampered .so bytes must deny reuse"
        );

        // A profile change must deny reuse without any readelf probe — the stamp slot is
        // the identity, and a Dev-stamped artifact can never serve a Release pack.
        plant_library(&workspace, Abi::X86_64, b"dev-jni-bytes")?;
        write_android_libraries_stamp(&workspace, NativeProfile::Dev, &[Abi::X86_64])?;
        ensure!(
            !android_libraries_reusable(&workspace, NativeProfile::Release, &[Abi::X86_64])?,
            "profile change must deny reuse"
        );
        ensure!(
            android_libraries_reusable(&workspace, NativeProfile::Dev, &[Abi::X86_64])?,
            "the same profile must still reuse"
        );

        // Unstamped / corrupt-stamp provenance is always denied — never trust the tree.
        let stamp = workspace.build_state_dir().join("android-libraries.json");
        fs::remove_file(&stamp).context("remove stamp")?;
        ensure!(
            !android_libraries_reusable(&workspace, NativeProfile::Dev, &[Abi::X86_64])?,
            "missing stamp must deny reuse"
        );
        fs::create_dir_all(workspace.build_state_dir())?;
        fs::write(&stamp, b"{ not json")?;
        ensure!(
            !android_libraries_reusable(&workspace, NativeProfile::Dev, &[Abi::X86_64])?,
            "corrupt stamp must deny reuse"
        );
        Ok(())
    }

    #[test]
    fn stash_resident_library_verifies_by_digest() -> Result<()> {
        let (_temporary, workspace) = fixture()?;
        // Stamped while resident, then moved to the ABI stash (the transient state
        // `AbiStashGuard` leaves behind when a build never restored it).
        plant_library(&workspace, Abi::X86_64, b"dev-jni-bytes")?;
        write_android_libraries_stamp(&workspace, NativeProfile::Dev, &[Abi::X86_64])?;
        let stash_dir = workspace
            .build_state_dir()
            .join("jni-stash")
            .join(Abi::X86_64.android_name());
        fs::create_dir_all(&stash_dir)?;
        fs::rename(
            workspace
                .jni_libs()
                .join(Abi::X86_64.android_name())
                .join(lomo_xtask::NATIVE_LIBRARY),
            stash_dir.join(lomo_xtask::NATIVE_LIBRARY),
        )?;
        ensure!(
            android_libraries_reusable(&workspace, NativeProfile::Dev, &[Abi::X86_64])?,
            "a stash-resident .so with a matching digest must still reuse"
        );
        Ok(())
    }

    #[test]
    fn partial_rebuild_cannot_certify_other_abi_artifacts() -> Result<()> {
        let (_temporary, workspace) = fixture()?;
        plant_library(&workspace, Abi::Arm64, b"arm-old")?;
        plant_library(&workspace, Abi::X86_64, b"x86-old")?;
        write_android_libraries_stamp(&workspace, NativeProfile::Dev, &[Abi::Arm64, Abi::X86_64])?;
        fs::write(
            workspace.root.join("crates/lomo-store/src/lib.rs"),
            "// new source\n",
        )?;
        plant_library(&workspace, Abi::X86_64, b"x86-new")?;
        write_android_libraries_stamp(&workspace, NativeProfile::Dev, &[Abi::X86_64])?;
        ensure!(android_libraries_reusable(
            &workspace,
            NativeProfile::Dev,
            &[Abi::X86_64]
        )?);
        ensure!(!android_libraries_reusable(
            &workspace,
            NativeProfile::Dev,
            &[Abi::Arm64]
        )?);
        ensure!(!android_libraries_reusable(
            &workspace,
            NativeProfile::Dev,
            &[Abi::Arm64, Abi::X86_64]
        )?);
        Ok(())
    }

    #[test]
    fn source_membership_and_configuration_control_provenance() -> Result<()> {
        let (_temporary, workspace) = fixture()?;
        plant_library(&workspace, Abi::X86_64, b"dev-jni-bytes")?;
        write_android_libraries_stamp(&workspace, NativeProfile::Dev, &[Abi::X86_64])?;
        let added = workspace.root.join("crates/lomo-store/src/new.rs");
        fs::write(&added, "// untracked production input\n")?;
        ensure!(!android_libraries_reusable(
            &workspace,
            NativeProfile::Dev,
            &[Abi::X86_64]
        )?);
        write_android_libraries_stamp(&workspace, NativeProfile::Dev, &[Abi::X86_64])?;
        fs::remove_file(&added)?;
        ensure!(!android_libraries_reusable(
            &workspace,
            NativeProfile::Dev,
            &[Abi::X86_64]
        )?);
        write_android_libraries_stamp(&workspace, NativeProfile::Dev, &[Abi::X86_64])?;
        let tests = workspace.root.join("crates/lomo-store/tests");
        fs::create_dir_all(&tests)?;
        fs::write(tests.join("evidence.rs"), "// test evidence\n")?;
        ensure!(android_libraries_reusable(
            &workspace,
            NativeProfile::Dev,
            &[Abi::X86_64]
        )?);
        fs::write(
            workspace.root.join("quality/tools.toml"),
            "[boltffi]\nrev = \"new\"\n",
        )?;
        ensure!(!android_libraries_reusable(
            &workspace,
            NativeProfile::Dev,
            &[Abi::X86_64]
        )?);
        Ok(())
    }

    #[test]
    fn local_cargo_settings_are_part_of_native_provenance() -> Result<()> {
        let (_temporary, workspace) = fixture()?;
        plant_library(&workspace, Abi::X86_64, b"dev-jni-bytes")?;
        write_android_libraries_stamp(&workspace, NativeProfile::Dev, &[Abi::X86_64])?;
        fs::create_dir_all(workspace.root.join(".cargo"))?;
        fs::write(
            workspace.root.join(".cargo/local.toml"),
            "[build]\nrustflags = [\"-Copt-level=1\"]\n",
        )?;
        ensure!(
            !android_libraries_reusable(&workspace, NativeProfile::Dev, &[Abi::X86_64])?,
            "changed local compiler settings must invalidate native provenance"
        );
        Ok(())
    }

    #[test]
    fn release_and_release_ci_have_distinct_provenance() -> Result<()> {
        let (_temporary, workspace) = fixture()?;
        plant_library(&workspace, Abi::X86_64, b"shipping-bytes")?;
        write_android_libraries_stamp(&workspace, NativeProfile::ReleaseCi, &[Abi::X86_64])?;
        ensure!(android_libraries_reusable(
            &workspace,
            NativeProfile::ReleaseCi,
            &[Abi::X86_64]
        )?);
        ensure!(!android_libraries_reusable(
            &workspace,
            NativeProfile::Release,
            &[Abi::X86_64]
        )?);
        Ok(())
    }

    #[test]
    fn release_packaging_rejects_missing_or_invalid_matrix_artifacts_before_signing() -> Result<()>
    {
        let directory = tempfile::tempdir()?;
        let artifacts = directory.path().join("artifacts");
        let bundle = artifacts.join(Abi::Arm64.android_name());
        let consumer = directory.path().join("consumer");
        let run = |expected: &str| -> Result<()> {
            let output = Command::new(env!("CARGO_BIN_EXE_lomo-xtask"))
                .args(["build", "android", "release", "--native-artifacts"])
                .arg(&artifacts)
                .env("LOMO_GENERATED_ROOT", &consumer)
                .env("LOMO_REPORTS_DIR", directory.path().join("reports"))
                .env_remove("LOMO_KOTLIN_BUILD_DIR")
                .env("CARGO_TARGET_DIR", directory.path().join("cargo"))
                .output()?;
            let error = String::from_utf8(output.stderr)?;
            ensure!(
                !output.status.success() && error.contains(expected),
                "{error}"
            );
            ensure!(!consumer.exists(), "invalid artifacts reached build state");
            Ok(())
        };
        run("arm64-v8a/android-libraries.json")?;

        fs::create_dir_all(&bundle)?;
        let mut producer = Workspace::discover()?;
        producer.lomo_output = directory.path().join("producer");
        let stash = producer
            .build_state_dir()
            .join("jni-stash")
            .join(Abi::Arm64.android_name());
        fs::create_dir_all(&stash)?;
        fs::write(stash.join(lomo_xtask::NATIVE_LIBRARY), b"built library")?;

        for (profile, expected) in [
            (
                NativeProfile::ReleaseCi,
                "source or profile mismatch for arm64-v8a",
            ),
            (
                NativeProfile::Release,
                "library digest mismatch for arm64-v8a",
            ),
        ] {
            write_android_libraries_stamp(&producer, profile, &[Abi::Arm64])?;
            fs::copy(
                producer.build_state_dir().join("android-libraries.json"),
                bundle.join("android-libraries.json"),
            )?;
            fs::write(bundle.join(lomo_xtask::NATIVE_LIBRARY), b"replaced library")?;
            run(expected)?;
        }
        Ok(())
    }
}
