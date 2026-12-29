#[cfg(test)]
mod tests {
    use std::fs;
    use std::path::Path;
    use std::process::Command;

    use serde_json::{Value, json};

    use crate::policy::{self, Violation};

    fn checked<T>(result: Result<T, String>) -> T {
        result.unwrap_or_else(|error| panic!("invalid fixture or policy failure: {error}"))
    }

    fn rejected<T>(result: Result<T, String>) -> String {
        match result {
            Err(error) => error,
            Ok(_) => panic!("invalid policy input was accepted"),
        }
    }

    fn fixture_capabilities() -> policy::DependencyCapabilities {
        checked(policy::DependencyCapabilities::parse(
            r#"schema_version = 1
[cargo]
next-codec = ["portable"]
rusqlite = ["database"]
[maven]
"org.jetbrains.kotlinx:kotlinx-coroutines-core" = ["portable"]
"io.insert-koin:koin-core" = ["dependency-injection"]
"org.example:immutable-model" = ["portable"]
"org.example:sql-driver" = ["database"]
"org.example:network-codec" = ["portable", "network"]
"org.example:screen" = ["ui"]
"org.example:bridge" = ["ffi"]
"#,
        ))
    }

    fn rust_rules(root: &Path, input: &Value) -> Result<Vec<Violation>, String> {
        policy::rust_dependency_violations(root, input, &fixture_capabilities())
    }

    fn module_rules(module: &str, yaml: &str) -> Vec<Violation> {
        checked(policy::kotlin_dependency_violations(
            module,
            yaml,
            &fixture_capabilities(),
        ))
    }

    #[test]
    fn kotlin_runtime_composition_cannot_become_a_compile_dependency() {
        for yaml in [
            "dependencies:\n  - //data\n",
            "dependencies: ['//data']",
            "dependencies@android: [{\"//data\": compile-only}]",
            "test-dependencies: [{\"//data\": exported}]",
        ] {
            let violations = module_rules("apps/android/app", yaml);
            assert_eq!(violations.len(), 1, "{yaml}");
            assert_eq!(
                violations.first().map(|violation| violation.rule),
                Some("kotlin-owner-dependency")
            );
        }
        assert_eq!(
            module_rules(
                "apps/android/app",
                "dependencies: [{\"//data\": runtime-only}, //domain, //ui-components]"
            ),
            []
        );
    }

    #[test]
    fn binding_capability_cannot_escape_through_an_exported_dependency() {
        assert_eq!(
            module_rules("apps/android/data", "dependencies: [//native-bindings]"),
            []
        );
        for (module, yaml) in [
            (
                "apps/android/data",
                "dependencies: [{\"//native-bindings\": exported}]",
            ),
            ("apps/android/app", "dependencies: [//native-bindings]"),
            ("apps/android/domain", "dependencies: [//data]"),
            ("apps/android/ui-components", "dependencies: [//app]"),
        ] {
            assert_eq!(module_rules(module, yaml).len(), 1, "{module}: {yaml}");
        }
    }

    #[test]
    fn aliases_and_platform_sections_do_not_hide_module_edges() {
        let yaml = "shared: &edge ['//data']\ndependencies@jvmAndAndroid: *edge\n";
        assert_eq!(module_rules("apps/android/domain", yaml).len(), 1);
        let dependencies = checked(policy::internal_module_dependencies(yaml));
        assert_eq!(
            dependencies
                .first()
                .map(|dependency| dependency.name.as_str()),
            Some("data")
        );
        assert_eq!(
            dependencies
                .first()
                .map(|dependency| dependency.section.as_str()),
            Some("dependencies@jvmAndAndroid")
        );
    }

    #[test]
    fn malformed_ambiguous_and_duplicate_yaml_is_rejected() {
        for yaml in [
            "dependencies: [",
            "dependencies: []\ndependencies: [//data]",
            "dependencies: [{\"//data\": {scope: runtime-only}}]",
            "dependencies: [{\"//data\": invented}]",
            "defaults: &defaults {dependencies: [//data]}\n<<: *defaults",
            "dependencies: []\n---\ndependencies: [//data]",
        ] {
            assert!(
                policy::internal_module_dependencies(yaml).is_err(),
                "ambiguous input admitted: {yaml}"
            );
        }
    }

    #[test]
    fn documentation_cannot_invent_an_internal_dependency() {
        let yaml =
            "description: |\n  - //data\n# dependencies: [//data]\ndependencies: [//domain]\n";
        let dependencies = checked(policy::internal_module_dependencies(yaml));
        assert_eq!(
            dependencies
                .iter()
                .map(|dependency| dependency.name.as_str())
                .collect::<Vec<_>>(),
            ["domain"]
        );
    }

    #[test]
    fn domain_external_capabilities_are_admitted_by_identity() {
        assert_eq!(
            module_rules(
                "apps/android/domain",
                "dependencies: [org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0]"
            ),
            []
        );
        assert_eq!(
            module_rules(
                "apps/android/domain",
                "dependencies@jvm: [io.insert-koin:koin-core:4.0.0]"
            )
            .len(),
            1
        );
    }

    #[test]
    fn module_ownership_is_an_exact_path_not_a_leaf_directory_name() {
        assert!(policy::owned_kotlin_module("apps/android/data/module.yaml"));
        for path in [
            "apps/android/rogue/data/module.yaml",
            "apps/android/extra/module.yaml",
        ] {
            assert!(!policy::owned_kotlin_module(path), "{path}");
        }
        assert!(
            rejected(policy::kotlin_dependency_violations(
                "apps/android/extra",
                "dependencies: []",
                &fixture_capabilities()
            ))
            .contains("unowned Kotlin module")
        );
    }

    fn metadata(owner: &str, path: &str, dependencies: &[Value]) -> Value {
        json!({"workspace_members": ["subject"], "packages": [{
            "id": "subject", "name": owner, "manifest_path": format!("/repo/{path}/Cargo.toml"),
            "dependencies": dependencies,
        }]})
    }

    #[test]
    fn new_dependency_portable_cargo_utility_does_not_need_an_owner_library_allowlist() {
        let input = metadata(
            "lomo-core",
            "crates/lomo-core",
            &[json!({"name": "next-codec", "kind": null})],
        );
        let violations = checked(rust_rules(Path::new("/repo"), &input));
        assert_eq!(violations, [], "{violations:#?}");
    }

    #[test]
    fn new_dependency_portable_kotlin_utility_is_independent_of_library_and_version() {
        for version in ["1.0.0", "2.0.0-alpha01"] {
            let yaml = format!("dependencies: [org.example:immutable-model:{version}]");
            let violations = module_rules("apps/android/domain", &yaml);
            assert_eq!(violations, [], "{violations:#?}");
        }
    }

    #[test]
    fn dependency_capability_changes_are_evaluated_without_an_owner_library_inventory() {
        let input = metadata(
            "lomo-core",
            "crates/lomo-core",
            &[json!({"name": "future-library", "kind": null, "req": "^3.0"})],
        );
        for (capabilities, allowed) in [
            ("\"portable\"", true),
            ("\"portable\", \"network\"", false),
            ("\"database\"", false),
            ("\"ui\"", false),
            ("\"ffi\"", false),
        ] {
            let catalogue = checked(policy::DependencyCapabilities::parse(&format!(
                "schema_version = 1\n[cargo]\nfuture-library = [{capabilities}]\n[maven]\n"
            )));
            let violations = checked(policy::rust_dependency_violations(
                Path::new("/repo"),
                &input,
                &catalogue,
            ));
            assert_eq!(
                violations.is_empty(),
                allowed,
                "{capabilities}: {violations:?}"
            );
        }
    }

    #[test]
    fn kotlin_capabilities_preserve_domain_and_shell_boundaries() {
        for artifact in ["sql-driver", "network-codec", "screen", "bridge"] {
            let yaml = format!("dependencies@jvm: [org.example:{artifact}:1.0.0]");
            assert_eq!(
                module_rules("apps/android/domain", &yaml).len(),
                1,
                "{artifact}"
            );
        }
        let network = "dependencies: [org.example:network-codec:1.0.0]";
        assert_eq!(module_rules("apps/android/data", network), []);
        let ui = "dependencies: [org.example:screen:1.0.0]";
        assert_eq!(module_rules("apps/android/app", ui), []);
        assert_eq!(module_rules("apps/android/data", ui).len(), 1);
        let ffi = "dependencies: [org.example:bridge:1.0.0]";
        assert_eq!(module_rules("apps/android/native-bindings", ffi), []);
        assert_eq!(module_rules("apps/android/app", ffi).len(), 1);
    }

    #[test]
    fn unclassified_external_dependencies_are_not_assumed_portable() {
        let input = metadata(
            "lomo-core",
            "crates/lomo-core",
            &[json!({"name": "unclassified-driver", "kind": null})],
        );
        let violations = checked(rust_rules(Path::new("/repo"), &input));
        assert_eq!(violations.len(), 1);
        assert_eq!(
            violations.first().map(|v| v.rule),
            Some("rust-unclassified-dependency")
        );
        let error = rejected(policy::kotlin_dependency_violations(
            "apps/android/domain",
            "dependencies: [org.example:unclassified:1.0.0]",
            &fixture_capabilities(),
        ));
        assert!(
            error.contains("classify org.example:unclassified"),
            "{error}"
        );
    }

    #[test]
    fn dependency_catalogue_rejects_ambiguous_or_untyped_capabilities() {
        for source in [
            "",
            "schema_version = 2\n[cargo]\n[maven]",
            "schema_version = 1\n[cargo]",
            "schema_version = 1\n[cargo]\ncodec=[]\n[maven]",
            "schema_version = 1\n[cargo]\ncodec=[42]\n[maven]",
            "schema_version = 1\n[cargo]\ncodec=[\"anything\"]\n[maven]",
            "schema_version = 1\n[cargo]\ncodec=[\"portable\",\"portable\"]\n[maven]",
            "schema_version = 1\n[cargo]\ncodec=[\"portable\"]\ncodec=[\"network\"]\n[maven]",
            "schema_version = 1\n[cargo]\n\"codec@2\"=[\"portable\"]\n[maven]",
            "schema_version = 1\n[cargo]\n[maven]\n\"org.example:codec:2.0\"=[\"portable\"]",
            "schema_version = 1\n[cargo]\n[maven]\n[override]",
        ] {
            assert!(
                policy::DependencyCapabilities::parse(source).is_err(),
                "{source}"
            );
        }
        let empty = checked(policy::DependencyCapabilities::parse(
            "schema_version = 1\n[cargo]\n[maven]",
        ));
        let no_dependencies = metadata("lomo-core", "crates/lomo-core", &[]);
        assert_eq!(
            checked(policy::rust_dependency_violations(
                Path::new("/repo"),
                &no_dependencies,
                &empty
            )),
            []
        );
    }

    #[test]
    fn external_classification_cannot_authorize_an_internal_authority_edge() {
        let catalogue = checked(policy::DependencyCapabilities::parse(
            "schema_version = 1\n[cargo]\nlomo-store=[\"portable\"]\n[maven]",
        ));
        let input = metadata(
            "lomo-core",
            "crates/lomo-core",
            &[json!({"name": "lomo-store", "kind": null, "path": "/repo/crates/lomo-store"})],
        );
        let violations = checked(policy::rust_dependency_violations(
            Path::new("/repo"),
            &input,
            &catalogue,
        ));
        assert_eq!(violations.len(), 1);
        assert_eq!(
            violations.first().map(|v| v.rule),
            Some("rust-owner-dependency")
        );
    }

    #[test]
    fn cargo_aliases_optional_edges_and_non_host_targets_cannot_admit_storage_to_core() {
        for kind in [Value::Null, json!("build")] {
            let input = metadata(
                "lomo-core",
                "crates/lomo-core",
                &[json!({
                    "name": "rusqlite", "rename": "innocent", "kind": kind,
                    "optional": true, "target": "cfg(target_os = \"android\")",
                })],
            );
            let violations = checked(rust_rules(Path::new("/repo"), &input));
            assert_eq!(violations.len(), 1);
            assert_eq!(
                violations.first().map(|violation| violation.rule),
                Some("rust-owner-dependency")
            );
            assert!(
                violations
                    .iter()
                    .any(|violation| violation.detail.contains("rusqlite"))
            );
        }
    }

    #[test]
    fn driver_owners_and_test_only_support_keep_their_legal_edges() {
        for (owner, path, kind) in [
            ("lomo-store", "crates/lomo-store", Value::Null),
            ("lomo-core", "crates/lomo-core", json!("dev")),
        ] {
            let input = metadata(owner, path, &[json!({"name": "rusqlite", "kind": kind})]);
            assert_eq!(checked(rust_rules(Path::new("/repo"), &input)), []);
        }
    }

    #[test]
    fn a_new_owner_or_a_spoofed_local_package_path_is_rejected() {
        let new_owner = metadata("lomo-rogue", "crates/lomo-rogue", &[]);
        let unknown = checked(rust_rules(Path::new("/repo"), &new_owner));
        assert_eq!(
            unknown.first().map(|violation| violation.rule),
            Some("rust-unowned-package")
        );
        let renamed = metadata("lomo-core", "crates/pretend-core", &[]);
        assert_eq!(checked(rust_rules(Path::new("/repo"), &renamed)).len(), 1);
        let spoofed = metadata(
            "lomo-workspace",
            "crates/lomo-workspace",
            &[json!({
                "name": "lomo-core", "kind": null, "path": "/repo/crates/unreviewed-core"
            })],
        );
        let violations = checked(rust_rules(Path::new("/repo"), &spoofed));
        assert_eq!(
            violations.first().map(|violation| violation.rule),
            Some("rust-owner-path")
        );
    }

    #[test]
    fn an_incomplete_cargo_inventory_is_an_error_not_an_empty_graph() {
        for input in [
            json!({}),
            json!({"packages": [], "workspace_members": []}),
            json!({"packages": [], "workspace_members": ["absent"]}),
        ] {
            assert_ne!(rejected(rust_rules(Path::new("/repo"), &input)), "");
        }
    }

    #[test]
    fn a_manifest_comment_cannot_replace_workspace_lint_inheritance() {
        let valid = "[package]\nname = 'fixture'\n[lints]\nworkspace = true";
        assert_eq!(
            checked(policy::rust_manifest_violations("Cargo.toml", valid)),
            []
        );
        for source in [
            "# [lints]\n# workspace = true\n[package]\nname = 'fixture'",
            "[lints]\nworkspace = false",
            "[lints]\nworkspace = true\n[lints.rust]\nunsafe_code = 'allow'",
        ] {
            assert_eq!(
                checked(policy::rust_manifest_violations("Cargo.toml", source)).len(),
                1
            );
        }
    }

    fn boltffi_tools_fixture(git: &str, rev: &str) -> String {
        format!(
            "[ffi.boltffi_cli]\npackage = \"boltffi_cli\"\nbinary = \"boltffi\"\ngit = \"{git}\"\nrev = \"{rev}\"\n"
        )
    }

    fn boltffi_manifest_fixture(git: &str, rev: &str) -> String {
        format!(
            "[workspace.dependencies]\nboltffi_core = {{ package = \"boltffi_core\", git = \"{git}\", rev = \"{rev}\", default-features = false }}\n"
        )
    }

    const BOLTFFI_GIT: &str = "https://github.com/boltffi/boltffi";

    // the CLI install pin and the runtime dependency pin are two
    // writes of one (git, rev) commit (R-05); equal pairs pass, any one-sided drift
    // is a violation, and a manifest that cannot prove its pin fails closed.
    #[test]
    fn boltffi_pin_parity_holds_both_writes_to_one_commit() {
        let tools = boltffi_tools_fixture(BOLTFFI_GIT, "aaa111");
        let manifest = boltffi_manifest_fixture(BOLTFFI_GIT, "aaa111");
        let violations = checked(policy::boltffi_pin_violations(&tools, &manifest));
        assert_eq!(violations, [], "{violations:#?}");

        for drifted in [
            // A rev bump on either side alone is an ABI split.
            boltffi_manifest_fixture(BOLTFFI_GIT, "bbb222"),
            // An identical rev under a different remote is still a split.
            boltffi_manifest_fixture("https://example.com/fork/boltffi", "aaa111"),
        ] {
            let violations = checked(policy::boltffi_pin_violations(&tools, &drifted));
            assert_eq!(violations.len(), 1, "{drifted}");
            assert_eq!(
                violations.first().map(|violation| violation.rule),
                Some("boltffi-pin-parity")
            );
        }
        let drifted_tools = boltffi_tools_fixture(BOLTFFI_GIT, "ccc333");
        let violations = checked(policy::boltffi_pin_violations(&drifted_tools, &manifest));
        assert_eq!(violations.len(), 1);
    }

    #[test]
    fn boltffi_pin_parity_fails_closed_when_a_pin_cannot_be_proven() {
        let tools = boltffi_tools_fixture(BOLTFFI_GIT, "aaa111");
        let manifest = boltffi_manifest_fixture(BOLTFFI_GIT, "aaa111");
        for (tools_source, manifest_source) in [
            ("[ffi.boltffi_cli\n", manifest.as_str()),
            ("[quality]\ncargo-deny = \"1\"\n", manifest.as_str()),
            (
                "[ffi.boltffi_cli]\ngit = \"https://github.com/boltffi/boltffi\"\n",
                manifest.as_str(),
            ),
            (tools.as_str(), "[workspace.dependencies]\n"),
            (
                tools.as_str(),
                "[workspace.dependencies]\nboltffi_core = \"0.30.1\"\n",
            ),
            (
                tools.as_str(),
                "[workspace.dependencies]\nboltffi_core = { git = \"https://github.com/boltffi/boltffi\" }\n",
            ),
            (
                tools.as_str(),
                "[workspace.dependencies]\nboltffi_core = { rev = \"aaa111\" }\n",
            ),
        ] {
            assert_ne!(
                rejected(policy::boltffi_pin_violations(
                    tools_source,
                    manifest_source
                )),
                "",
                "{tools_source} | {manifest_source}"
            );
        }
    }

    fn source_rules(source: &str) -> Vec<Violation> {
        checked(policy::rust_source_violations(
            "crates/lomo-core/src/fixture.rs",
            source,
        ))
    }

    #[test]
    fn conditional_attributes_and_macro_templates_cannot_weaken_lints() {
        for source in [
            "#[cfg_attr(target_os = \"android\", allow(unsafe_code))] fn f() {}",
            "#[expect(unsafe_code, reason = \"generated\")] fn f() {}",
            "#[expect(clippy::all, reason = \"convenience\")] fn f() {}",
            "macro_rules! escape { () => { #[allow(unsafe_code)] fn f() {} }; }",
        ] {
            assert_ne!(source_rules(source), [], "{source}");
        }
    }

    #[test]
    fn first_party_unsafe_is_rejected_even_in_inactive_target_source() {
        for source in [
            "#[cfg(target_os = \"android\")] unsafe fn f() {}",
            "fn f() { unsafe { std::ptr::read(std::ptr::null::<u8>()); } }",
            "unsafe trait Driver {}",
            "unsafe impl Send for Driver {}",
            "unsafe extern \"C\" { fn boundary(); }",
            "macro_rules! escape { () => { unsafe fn boundary() {} }; }",
        ] {
            let violations = source_rules(source);
            assert!(
                violations
                    .iter()
                    .any(|violation| violation.rule == "rust-first-party-unsafe"),
                "{source}"
            );
        }
    }

    #[test]
    fn ordinary_comments_and_literals_are_not_policy_attributes() {
        let source = r##"
            // #[allow(unsafe_code)] and #[cfg(test)] are examples, not source attributes.
            const EXAMPLE: &str = r#"unsafe { } #[allow(unsafe_code)]"#;
            fn safe() { println!("unsafe #[allow(unsafe_code)]"); }
        "##;
        assert_eq!(source_rules(source), []);
        assert_eq!(
            source_rules(
                "#[expect(clippy::too_many_lines, reason = \"one bounded protocol table\")] fn f() {}"
            ),
            []
        );
    }

    #[test]
    fn test_code_in_production_and_reasonless_expectations_are_reported() {
        for source in [
            "#[cfg(test)] mod tests { #[test] fn f() {} }",
            "#[cfg(any(test, feature = \"escape\"))] mod tests {}",
            "#[test] fn f() {}",
        ] {
            assert!(
                source_rules(source)
                    .iter()
                    .any(|violation| violation.rule == "rust-tests-in-production")
            );
        }
        assert!(
            source_rules("#[expect(clippy::too_many_lines, reason = \" \" )] fn f() {}")
                .iter()
                .any(|violation| violation.rule == "rust-expect-reason")
        );
        assert!(
            rejected(policy::rust_source_violations("fixture.rs", "fn broken("))
                .contains("invalid Rust syntax")
        );
    }

    #[test]
    fn current_detekt_configs_cannot_disable_or_exclude_the_hard_boundaries() {
        let source = include_str!("../../../quality/detekt/config/app.yml");
        assert_eq!(checked(policy::detekt_config_violations("app", source)), []);
        for modified in [
            source.replace(
                "NoUnreferencedTopLevelDeclaration:\n    active: true",
                "NoUnreferencedTopLevelDeclaration:\n    active: true\n    includes: ['**/unused/**']",
            ),
            source.replace(
                "NoCrossFileDuplicateTopLevel:\n    active: true",
                "NoCrossFileDuplicateTopLevel:\n    active: true\n    excludes: ['**/feature/**']",
            ),
            source.replace("ResolvedCallGraph:\n    active: true", "ResolvedCallGraph:\n    active: false"),
            source.replace("lomo-architecture:\n  active: true", "lomo-architecture:\n  active: true\n  severity: warning"),
            source.replace("  NoHardcodedVisibleText:\n    active: true\n", ""),
            source.replace(
                "NoHandwrittenNativeDeclaration:\n    active: true",
                "NoHandwrittenNativeDeclaration:\n    active: false",
            ),
            source.replace(
                "NoSourceSuppressions:\n    active: true",
                "NoSourceSuppressions:\n    active: true\n    excludes: ['**/*.kt']",
            ),
            source.replace(
                "NoSourceSuppressions:\n    active: true",
                "NoSourceSuppressions:\n    active: true\n    severity: warning",
            ),
        ] {
            assert_ne!(
                checked(policy::detekt_config_violations("app", &modified)),
                []
            );
        }
    }

    #[test]
    fn unstaged_unicode_paths_are_checked_and_generated_ignored_files_are_excluded() {
        let directory = tempfile::tempdir().unwrap_or_else(|error| panic!("tempdir: {error}"));
        let root = directory.path();
        let status = Command::new("git")
            .args(["init", "--quiet"])
            .current_dir(root)
            .status()
            .unwrap_or_else(|error| panic!("git: {error}"));
        assert!(status.success());
        let source = root.join("crates/unknown/src/含 空格.rs");
        fs::create_dir_all(source.parent().unwrap_or_else(|| panic!("fixture parent")))
            .unwrap_or_else(|error| panic!("mkdir: {error}"));
        fs::write(&source, "fn f() {}\n").unwrap_or_else(|error| panic!("source: {error}"));
        fs::write(root.join(".gitignore"), "generated.rs\n")
            .unwrap_or_else(|error| panic!("ignore: {error}"));
        fs::write(root.join("crates/unknown/src/generated.rs"), "ignored")
            .unwrap_or_else(|error| panic!("generated fixture: {error}"));
        assert_eq!(checked(policy::source_files(root, "crates")), vec![source]);
    }

    fn invariant_rules(path: &str, source: &str) -> Vec<Violation> {
        checked(policy::rust_invariant_violations(path, source))
    }

    fn has_rule(violations: &[Violation], rule: &str) -> bool {
        violations.iter().any(|violation| violation.rule == rule)
    }

    // a public wire-shaped type deriving Deserialize admits unchecked
    // construction unless it names a checked entry (audit I7).
    #[test]
    fn wire_types_must_enter_through_a_checked_constructor() {
        let app = "crates/lomo-application/src/fixture.rs";
        for source in [
            "#[derive(Deserialize)]\npub struct ToggleTaskRequest { pub memo_id: String }",
            "#[derive(Serialize, Deserialize)]\npub enum RemoteEnvelope { A }",
            "#[derive(Deserialize)]\n#[serde(deny_unknown_fields)]\npub struct DeleteIntent { pub id: String }",
        ] {
            assert!(
                has_rule(&invariant_rules(app, source), "rust-checked-wire"),
                "{source}"
            );
        }
        for source in [
            "#[derive(Deserialize)]\n#[serde(try_from = \"ToggleTaskRequestJson\")]\npub struct ToggleTaskRequest { pub memo_id: String }",
            "#[derive(Deserialize)]\n#[serde(from = \"WireEnvelope\")]\npub struct RemoteEnvelope { pub inner: String }",
            "#[derive(Clone, Debug)]\npub struct SessionToggleTaskRequest { pub memo_id: String }",
            "#[derive(Deserialize)]\npub struct PayloadRef { pub digest: String }",
            "#[derive(Deserialize)]\nstruct HiddenRequest { memo_id: String }",
        ] {
            assert_eq!(invariant_rules(app, source), [], "{source}");
        }
    }

    // identities, generations, fences and validators are owner-issued;
    // call-site literals, UUIDs, hashes and wall clocks are forgeries (audit I1).
    #[test]
    fn identity_fields_cannot_be_minted_at_call_sites() {
        let path = "crates/lomo-core/src/fixture.rs";
        for source in [
            "fn apply() { let operation_id = Uuid::new_v4().to_string(); }",
            "fn apply() { let engine_generation = 0; }",
            "fn apply() { Request { validator: Default::default() }; }",
            "fn apply() { Request { lease_id: String::new() }; }",
            "fn apply() { self.fence = 0; }",
            "fn apply() { let stamp = Utc::now(); }",
            "fn apply() { let session_id = sha256::digest(root); }",
            "fn apply() { let batch_id = fastrand::u64(..); }",
        ] {
            assert!(
                has_rule(&invariant_rules(path, source), "rust-identity-sentinel"),
                "{source}"
            );
        }
        for source in [
            "impl S { fn new() -> Self { Self { engine_generation: 0 } } }",
            "impl S { fn initial() -> Self { Self { epoch: 0 } } }",
            "impl Default for S { fn default() -> Self { Self { session_id: String::new() } } }",
            "fn apply() { let operation_id = owner.next_operation_id(); }",
            "fn apply() { Request { validator: observed.etag.clone() }; }",
            "fn apply() { let lease_id = lease.id.clone(); }",
            "fn apply() { let count = 0; }",
            "fn apply() { let line_index = 0; }",
            "fn apply() {\n    // behavior-contract: identity-mint-ok: conflict session id derives from the owner-issued parent session id\n    let session_id = format!(\"{}-conflict\", parent_id);\n}",
        ] {
            assert_eq!(invariant_rules(path, source), [], "{source}");
        }
    }

    // failure disposition stays typed; message text never enters
    // control flow (audit I2).
    #[test]
    fn error_disposition_cannot_be_decoded_from_message_text() {
        let path = "crates/lomo-sync/src/fixture.rs";
        for source in [
            "fn f(error: E) { if error.to_string().contains(\"conflict_session_missing\") {} }",
            "fn f(e: E) { let x = e.to_string() == \"locked\"; }",
            "fn f(failure: F) { match failure.to_string().as_str() { _ => {} } }",
            "fn code_from_message(msg: &str) -> bool { let _ = msg; true }",
            "fn f(e: E) { let bad = \"x\".starts_with(&e.to_string()); }",
        ] {
            assert!(
                has_rule(&invariant_rules(path, source), "rust-error-sniff"),
                "{source}"
            );
        }
        for source in [
            "fn f(e: E) { log(e.to_string()); }",
            "fn f(e: E) { if e.code() == Code::Locked {} }",
            "fn f(title: T) { if title.to_string().contains(\"x\") {} }",
            "fn from_message_body() {}",
        ] {
            assert_eq!(invariant_rules(path, source), [], "{source}");
        }
    }

    // boundary crates prove a byte budget before materializing bytes
    // (audit I5); the budget may be a `take` adapter, a `read_bounded` owner or a
    // declared `bounded-io-ok` contract.
    #[test]
    fn boundary_crates_must_prove_the_byte_budget() {
        let path = "crates/lomo-sync/src/s3/adapter.rs";
        for source in [
            "fn f() { let _bytes = std::fs::read(path).unwrap(); }",
            "fn f() { let _bytes = fs::read(&temp_path).unwrap(); }",
            "fn f() { file.read_to_end(&mut bytes).unwrap(); }",
            "fn f() { file.read_to_string(&mut text).unwrap(); }",
        ] {
            assert!(
                has_rule(&invariant_rules(path, source), "rust-bounded-io"),
                "{source}"
            );
        }
        for source in [
            "fn read_bounded() { file.read_to_end(&mut bytes).unwrap(); }",
            "fn f() { file.take(limit).read_to_end(&mut bytes).unwrap(); }",
            "fn f() {\n    // behavior-contract: bounded-io-ok: durable record <= 1MiB schema cap\n    let _b = fs::read(&path).unwrap();\n}",
        ] {
            assert_eq!(invariant_rules(path, source), [], "{source}");
        }
        // Non-boundary crates keep ordinary bounded-record reads.
        assert_eq!(
            invariant_rules(
                "crates/lomo-application/src/fixture.rs",
                "fn f() { let _b = fs::read(&path).unwrap(); }"
            ),
            []
        );
    }

    // remote transport calls stay out of loops and collection
    // iteration in the sync/git/lan boundary crates (audit I5, N+1 amplification).
    #[test]
    fn remote_transport_calls_cannot_hide_in_loops() {
        let path = "crates/lomo-git/src/endpoint.rs";
        for source in [
            "fn f() { for path in paths { transport.get_to_temp(&path).unwrap(); } }",
            "fn f() { paths.iter().map(|p| self.fetch_object(p)).collect::<Vec<_>>(); }",
            "fn f() { while has_more { self.load_object(key).unwrap(); } }",
            "fn f() { loop { self.put_object(k, v).unwrap(); } }",
        ] {
            assert!(
                has_rule(&invariant_rules(path, source), "rust-loop-boundary-io"),
                "{source}"
            );
        }
        for source in [
            "fn f() { for path in paths { let _ = fs::metadata(&path).unwrap(); } }",
            "fn f() { let _ = self.fetch_object(key).unwrap(); }",
            "fn f() {\n    for p in paths {\n        // behavior-contract: loop-io-ok: single resumable page\n        self.get_object(p).unwrap();\n    }\n}",
        ] {
            assert_eq!(invariant_rules(path, source), [], "{source}");
        }
        // The rule is scoped to remote boundary crates only.
        assert_eq!(
            invariant_rules(
                "crates/lomo-application/src/fixture.rs",
                "fn f() { for p in paths { self.load_object(p).unwrap(); } }"
            ),
            []
        );
    }

    // single-exit authority rows fail closed — a missing owner is a
    // policy error, comments/strings cannot carry a call site, and only owner files may
    // perform the call (audit I3).
    #[test]
    fn authority_rows_are_enforced_and_fail_closed() {
        let directory = tempfile::tempdir().unwrap_or_else(|error| panic!("tempdir: {error}"));
        let foreign_root = directory.path();
        // A root without the owner files rejects the table instead of passing vacuously.
        assert!(
            rejected(policy::kotlin_authority_violations(foreign_root, &[]))
                .contains("owner does not exist")
        );

        let root = Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../..")
            .canonicalize()
            .unwrap_or_else(|error| panic!("root: {error}"));
        let violating = vec![(
            "apps/android/app/src/feature/memos/Rogue.kt".to_owned(),
            "package x\nclass R { fun f() { session.publishMount(state) } }".to_owned(),
        )];
        let violations = checked(policy::kotlin_authority_violations(&root, &violating));
        assert_eq!(violations.len(), 1);
        assert_eq!(
            violations.first().map(|v| v.rule),
            Some("kotlin-single-exit-authority")
        );

        for source in [
            // Owner file performing the call.
            (
                "apps/android/data/src/engine/ManagedEngineSession.kt",
                "class M { fun f() { publishMount(state) } }",
            ),
            // A comment or string literal cannot carry a call site.
            (
                "apps/android/app/src/feature/memos/Rogue.kt",
                "class R { // publishMount(state)\n val doc = \"invalidation.setSyncing(true)\" }",
            ),
            // Non-authority calls elsewhere are fine.
            (
                "apps/android/app/src/feature/memos/Rogue.kt",
                "class R { fun f() { repo.refresh() } }",
            ),
        ] {
            let files = vec![(source.0.to_owned(), source.1.to_owned())];
            assert_eq!(
                checked(policy::kotlin_authority_violations(&root, &files)),
                [],
                "{}",
                source.1
            );
        }
    }

    #[test]
    fn bdd_crate_cannot_bypass_black_box_boundary_even_via_dev_dependencies() {
        let root = Path::new("/repo");
        let manifest = "/repo/crates/lomo-bdd/Cargo.toml";
        let metadata = json!({
            "workspace_members": ["bdd-id"],
            "packages": [{
                "id": "bdd-id",
                "name": "lomo-bdd",
                "manifest_path": manifest,
                "dependencies": [
                    {
                        "name": "lomo-application",
                        "kind": null,
                        "path": "/repo/crates/lomo-application"
                    },
                    {
                        "name": "lomo-store",
                        "kind": "dev",
                        "path": "/repo/crates/lomo-store"
                    },
                    {
                        "name": "lomo-tui",
                        "kind": "dev",
                        "path": "/repo/apps/tui"
                    }
                ]
            }]
        });
        let violations = checked(rust_rules(root, &metadata));
        assert_eq!(violations.len(), 2, "{violations:#?}");
        assert!(violations.iter().all(|v| v.rule == "rust-owner-dependency"));
        assert!(violations.iter().any(|v| v.detail.contains("lomo-store")));
        assert!(violations.iter().any(|v| v.detail.contains("lomo-tui")));
    }

    #[test]
    fn legacy_whitebox_ratchet_blocks_growth_and_allows_shrinking() {
        let dir = tempfile::tempdir().unwrap_or_else(|error| panic!("tempdir: {error}"));
        let init = Command::new("git")
            .args(["init", "-q"])
            .current_dir(dir.path())
            .status()
            .unwrap_or_else(|error| panic!("git init: {error}"));
        assert!(init.success(), "git init must succeed");
        let legacy = dir.path().join("apps/tui/tests");
        fs::create_dir_all(&legacy).unwrap_or_else(|error| panic!("mkdir: {error}"));
        fs::write(
            legacy.join("alpha.rs"),
            "#[test]\nfn one() {}\n#[test]\nfn two() {}\n",
        )
        .unwrap_or_else(|error| panic!("write alpha: {error}"));

        let exact_baseline = json!({
            "schema_version": 1,
            "directories": [{
                "path": "apps/tui/tests",
                "extension": "rs",
                "max_files": 1,
                "max_cases": 2
            }]
        })
        .to_string();
        assert_eq!(
            checked(policy::legacy_whitebox_ratchet_violations_with_baseline(
                dir.path(),
                &exact_baseline
            )),
            []
        );

        // Adding a new test case or file exceeds the frozen ceiling.
        fs::write(legacy.join("beta.rs"), "#[test]\nfn three() {}\n")
            .unwrap_or_else(|error| panic!("write beta: {error}"));
        let violations = checked(policy::legacy_whitebox_ratchet_violations_with_baseline(
            dir.path(),
            &exact_baseline,
        ));
        assert_eq!(violations.len(), 2, "{violations:#?}");
        assert!(
            violations
                .iter()
                .any(|v| v.rule == "legacy-whitebox-ratchet-files")
        );
        assert!(
            violations
                .iter()
                .any(|v| v.rule == "legacy-whitebox-ratchet-cases")
        );

        // Retiring tests stays green.
        fs::remove_file(legacy.join("beta.rs")).unwrap_or_else(|error| panic!("rm: {error}"));
        fs::write(legacy.join("alpha.rs"), "#[test]\nfn one() {}\n")
            .unwrap_or_else(|error| panic!("rewrite alpha: {error}"));
        assert_eq!(
            checked(policy::legacy_whitebox_ratchet_violations_with_baseline(
                dir.path(),
                &exact_baseline
            )),
            []
        );
    }

    #[test]
    fn legacy_ratchet_counts_declarations_across_lines_and_ignores_sample_text() {
        let dir = tempfile::tempdir().unwrap_or_else(|error| panic!("tempdir: {error}"));
        let root = dir.path();
        assert!(
            Command::new("git")
                .args(["init", "-q"])
                .current_dir(root)
                .status()
                .unwrap_or_else(|error| panic!("git init: {error}"))
                .success()
        );
        for path in ["apps/tui/tests", "apps/android/app/test"] {
            fs::create_dir_all(root.join(path)).unwrap_or_else(|error| panic!("mkdir: {error}"));
        }
        let baseline = json!({
            "schema_version": 1,
            "directories": [
                {"path":"apps/tui/tests", "extension":"rs", "max_files":1, "max_cases":1},
                {"path":"apps/android/app/test", "extension":"kt", "max_files":1, "max_cases":1}
            ]
        })
        .to_string();
        let rust = root.join("apps/tui/tests/old.rs");
        let kotlin = root.join("apps/android/app/test/Old.kt");
        fs::write(
            &rust,
            r##"#[test] fn old() { let example = "#[test]"; }
            /* #[test] fn example() {} */"##,
        )
        .unwrap_or_else(|error| panic!("write: {error}"));
        fs::write(
            &kotlin,
            "test(\"test(\") {}\n/* sample\ntest(\"sample\") {}\n*/",
        )
        .unwrap_or_else(|error| panic!("write: {error}"));
        assert_eq!(
            checked(policy::legacy_whitebox_ratchet_violations_with_baseline(
                root, &baseline
            )),
            []
        );
        fs::write(
            &rust,
            "# [test] fn old() {} #[tokio::test] async fn added() {}",
        )
        .unwrap_or_else(|error| panic!("write: {error}"));
        fs::write(
            &kotlin,
            "class Legacy { init { test(\"old\") {} ; test\n (\"added\") {} } }",
        )
        .unwrap_or_else(|error| panic!("write: {error}"));
        let failures = checked(policy::legacy_whitebox_ratchet_violations_with_baseline(
            root, &baseline,
        ));
        assert_eq!(failures.len(), 2, "{failures:#?}");
        assert!(
            failures
                .iter()
                .all(|v| v.rule == "legacy-whitebox-ratchet-cases")
        );
    }

    #[test]
    fn structural_ratchets_block_pub_mod_and_kotlin_test_double_growth() {
        let dir = tempfile::tempdir().unwrap_or_else(|error| panic!("tempdir: {error}"));
        let init = Command::new("git")
            .args(["init", "-q"])
            .current_dir(dir.path())
            .status()
            .unwrap_or_else(|error| panic!("git init: {error}"));
        assert!(init.success(), "git init must succeed");

        let tui_src = dir.path().join("apps/tui/src");
        let tui_tests = dir.path().join("apps/tui/tests");
        let kt_tests = dir.path().join("apps/android/app/test");
        fs::create_dir_all(&tui_src).unwrap_or_else(|error| panic!("mkdir: {error}"));
        fs::create_dir_all(&tui_tests).unwrap_or_else(|error| panic!("mkdir: {error}"));
        fs::create_dir_all(&kt_tests).unwrap_or_else(|error| panic!("mkdir: {error}"));

        fs::write(tui_src.join("lib.rs"), "pub mod alpha;\nmod beta;\n")
            .unwrap_or_else(|error| panic!("write lib: {error}"));
        fs::write(tui_tests.join("smoke.rs"), "#[test]\nfn ok() {}\n")
            .unwrap_or_else(|error| panic!("write smoke: {error}"));
        fs::write(kt_tests.join("FakeStore.kt"), "class FakeStore\n")
            .unwrap_or_else(|error| panic!("write fake: {error}"));
        fs::write(
            kt_tests.join("SampleTest.kt"),
            "import io.mockk.mockk\nclass SampleTest\n",
        )
        .unwrap_or_else(|error| panic!("write mockk: {error}"));

        let baseline = json!({
            "schema_version": 1,
            "directories": [{
                "path": "apps/tui/tests",
                "extension": "rs",
                "max_files": 1,
                "max_cases": 1
            }],
            "pub_mod_ceilings": [{
                "path": "apps/tui/src/lib.rs",
                "max_pub_mods": 1
            }],
            "kotlin_test_doubles": {
                "roots": ["apps/android/app/test"],
                "max_fake_files": 1,
                "max_mockk_files": 1
            }
        })
        .to_string();

        assert_eq!(
            checked(policy::legacy_whitebox_ratchet_violations_with_baseline(
                dir.path(),
                &baseline
            )),
            []
        );

        // Widening a module to `pub mod` and adding a Fake + mockk file must fail closed.
        fs::write(tui_src.join("lib.rs"), "pub mod alpha;\npub mod beta;\n")
            .unwrap_or_else(|error| panic!("rewrite lib: {error}"));
        fs::write(
            kt_tests.join("FakeSecond.kt"),
            "import io.mockk.mockk\nclass FakeSecond\n",
        )
        .unwrap_or_else(|error| panic!("write fake2: {error}"));

        let violations = checked(policy::legacy_whitebox_ratchet_violations_with_baseline(
            dir.path(),
            &baseline,
        ));
        assert_eq!(violations.len(), 3, "{violations:#?}");
        assert!(
            violations
                .iter()
                .any(|v| v.rule == "legacy-pub-mod-ratchet")
        );
        assert!(
            violations
                .iter()
                .any(|v| v.rule == "legacy-kotlin-fake-ratchet")
        );
        assert!(
            violations
                .iter()
                .any(|v| v.rule == "legacy-kotlin-mockk-ratchet")
        );
    }
}
