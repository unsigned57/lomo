use crate::policy::ffi::{Export, exports};
use sha2::{Digest as _, Sha256};
use std::{
    collections::BTreeSet,
    fs,
    path::{Path, PathBuf},
    process::Command,
};
use tempfile::TempDir;

pub fn surface(source: &str) -> BTreeSet<Export> {
    exports(source).expect("fixture parses")
}

pub fn dead_export_surface() -> (BTreeSet<Export>, BTreeSet<String>) {
    (
        surface("#[export] pub fn dead_export() {}"),
        BTreeSet::from(["com.lomo.nativebridge.deadExport".to_owned()]),
    )
}

pub fn git_init(root: &Path) {
    let output = Command::new("git")
        .args(["init", "-q"])
        .current_dir(root)
        .output()
        .expect("git init");
    assert!(output.status.success(), "git init must succeed");
}

pub fn write(root: &Path, relative: &str, content: &str) -> PathBuf {
    let path = root.join(relative);
    fs::create_dir_all(path.parent().expect("fixture parent")).expect("fixture mkdir");
    fs::write(&path, content).expect("fixture file");
    path
}

pub fn write_facts(root: &Path, facts_root: &Path) {
    let sha = |path: &Path| -> String {
        lomo_core::hex_encode(&Sha256::digest(fs::read(path).expect("fixture read")))
    };
    let bridge = root.join("apps/android/native-bindings/src/LomoNativeBridge.kt");
    let generated = serde_json::json!({
        "schema_version": 4, "path": bridge, "source_digest": sha(&bridge),
        "declarations": ["com.lomo.nativebridge.deadExport"]
    });
    for module in ["app", "data", "domain", "ui-components"] {
        let mut facts = vec![generated.clone()];
        if module == "app" {
            for (file, name, method) in [
                ("LomoApplication.kt", "LomoApplication", "onCreate"),
                ("Zombie.kt", "ZombieActivity", "leak"),
            ] {
                let source = root.join("apps/android/app/src").join(file);
                let class = format!("com.lomo.app.{name}");
                let member = format!("{class}.{method}");
                let mut edges = vec![(&class, member.as_str())];
                if name == "ZombieActivity" {
                    edges.push((&member, "com.lomo.nativebridge.deadExport"));
                }
                facts.push(serde_json::json!({
                    "schema_version": 4, "path": source, "source_digest": sha(&source),
                    "declarations": [class, member], "classes": [class], "roots": [class],
                    "edges": edges, "references": [], "arguments": [], "invoked_parameters": []
                }));
            }
        }
        fs::write(
            facts_root.join(format!("index-{module}.json")),
            serde_json::to_vec(&facts).expect("symbol facts"),
        )
        .expect("write module snapshot");
    }
}

pub fn ffi_fixture(manifest_inner: &str) -> (TempDir, PathBuf) {
    let dir = tempfile::tempdir().expect("fixture");
    let root = dir.path();
    write(
        root,
        "apps/android/app/module.yaml",
        "product: android/app\nsettings:\n  android:\n    namespace: com.lomo.app\n",
    );
    write(
        root,
        "apps/android/app/src/AndroidManifest.xml",
        manifest_inner,
    );
    write(
        root,
        "apps/android/app/src/LomoApplication.kt",
        "package com.lomo.app\nclass LomoApplication {\n  fun onCreate() {\n    \
         Class.forName(\"com.lomo.data.di.DataModulesKt\").getMethod(\"getDataModules\")\n  }\n}\n",
    );
    write(
        root,
        "apps/android/app/src/Zombie.kt",
        "package com.lomo.app\nclass ZombieActivity { fun leak() = Unit }\n",
    );
    write(
        root,
        "apps/android/native-bindings/src/LomoNativeBridge.kt",
        "package com.lomo.nativebridge\nfun deadExport() = Unit\n",
    );
    git_init(root);
    let facts_root = root.join("facts");
    fs::create_dir_all(&facts_root).expect("facts root");
    (dir, facts_root)
}

#[cfg(test)]
mod tests {
    use crate::policy::ffi::{
        APP_RUNTIME_DATA_KOIN_INSTALLED, APP_RUNTIME_DATA_KOIN_INSTALLER, ResolvedGraph,
        contract_violations, exports, install_app_data_koin_runtime_edge,
    };
    use std::collections::BTreeSet;

    use super::surface;

    #[test]
    fn an_analysis_snapshot_cannot_certify_a_different_source_set_or_revision() {
        use super::{ffi_fixture, write, write_facts};
        use crate::policy::ffi::load_graph;
        let (dir, facts) = ffi_fixture("<manifest><application /></manifest>");
        let root = dir.path();
        write_facts(root, &facts);
        load_graph(root, &facts).expect("matching sources");
        let extra = write(root, "apps/android/app/src/Extra.kt", "class Extra");
        assert!(
            load_graph(root, &facts).is_err(),
            "new file requires fresh analysis"
        );
        std::fs::remove_file(extra).expect("remove added file");
        write(root, "apps/android/app/src/Zombie.kt", "class Replacement");
        assert!(
            load_graph(root, &facts).is_err(),
            "edited source requires fresh analysis"
        );
    }

    #[test]
    fn internal_projection_methods_do_not_create_foreign_obligations() {
        assert_eq!(
            surface("impl Store { pub fn another_internal_projection(&self) {} }"),
            BTreeSet::new()
        );
    }

    #[test]
    fn exported_impls_functions_callbacks_and_nested_modules_are_collected() {
        let surface = surface(
            "#[boltffi::export] impl Engine { pub fn load_page(&self) {} pub fn open() -> Self { loop {} } } mod moved { #[export] pub fn decode() {} } #[export] pub trait Host { fn execute(&self); }",
        );
        let kotlin: BTreeSet<_> = surface
            .iter()
            .map(|export| export.kotlin.as_str())
            .collect();
        assert_eq!(
            kotlin,
            BTreeSet::from([
                "com.lomo.nativebridge.Engine.loadPage",
                "com.lomo.nativebridge.Engine.Companion.open",
                "com.lomo.nativebridge.decode",
                "com.lomo.nativebridge.Host.execute"
            ])
        );
    }

    #[test]
    fn dead_transitive_forwarders_and_missing_generated_symbols_are_rejected() {
        let surface = surface("#[export] pub fn load_page() {}");
        let generated = BTreeSet::from(["com.lomo.nativebridge.loadPage".to_owned()]);
        let mut graph = ResolvedGraph::default();
        graph.edges.extend([
            ("adapter".to_owned(), "middle".to_owned()),
            (
                "middle".to_owned(),
                "com.lomo.nativebridge.loadPage".to_owned(),
            ),
        ]);
        assert_eq!(contract_violations(&surface, &generated, &graph).len(), 1);
        graph.classes.insert("host".to_owned());
        graph.roots.insert("host".to_owned());
        // The platform can only instantiate a holder it knows: manifest registration.
        graph.manifest.insert("host".to_owned());
        graph
            .edges
            .insert(("host".to_owned(), "adapter".to_owned()));
        assert_eq!(contract_violations(&surface, &generated, &graph), []);
        assert_eq!(
            contract_violations(&surface, &BTreeSet::new(), &graph).len(),
            1
        );
    }

    // Behavior Contract: current scaffolding has no arguments or callable exports;
    // exported classes require both generation and a reachable method or constructor.
    // TDD proof: dependency-upgrade/ffi-new-surface-{red,green}.log.
    #[test]
    fn current_boltffi_scaffolding_and_classes_keep_explicit_obligations() {
        let surface = surface(
            "::boltffi::scaffolding!(); #[export] pub struct Engine; #[export] impl Engine { pub fn load(&self) {} }",
        );
        let names: BTreeSet<_> = surface
            .iter()
            .map(|export| export.kotlin.as_str())
            .collect();
        assert_eq!(
            names,
            BTreeSet::from([
                "com.lomo.nativebridge.Engine",
                "com.lomo.nativebridge.Engine.load",
            ])
        );
        let mut generated = BTreeSet::from(["com.lomo.nativebridge.Engine.load".to_owned()]);
        let mut graph = ResolvedGraph::default();
        graph.edges.insert((
            "adapter".to_owned(),
            "com.lomo.nativebridge.Engine.load".to_owned(),
        ));
        assert!(
            contract_violations(&surface, &generated, &graph)
                .iter()
                .any(|v| v.rule == "ffi-generated-declaration" && v.subject == "Engine")
        );
        generated.insert("com.lomo.nativebridge.Engine".to_owned());
        assert!(
            contract_violations(&surface, &generated, &graph)
                .iter()
                .any(|v| v.rule == "ffi-production-consumer" && v.subject == "Engine")
        );
        graph.roots.insert("host".to_owned());
        graph.classes.insert("host".to_owned());
        graph.manifest.insert("host".to_owned());
        graph
            .edges
            .insert(("host".to_owned(), "adapter".to_owned()));
        assert_eq!(contract_violations(&surface, &generated, &graph), []);
    }

    #[test]
    fn scaffolding_cannot_hide_arguments_shadowing_or_unmodeled_exports() {
        for source in [
            "boltffi::scaffolding!();",
            "scaffolding!();",
            "::evil::scaffolding!();",
            "::boltffi::scaffolding!(#[export] fn hidden() {});",
            "#[export] ::boltffi::scaffolding!();",
            "extern crate evil as boltffi; ::boltffi::scaffolding!();",
            "fn inner() { ::boltffi::scaffolding!(); }",
            "#[unsafe(no_mangle)] pub struct Engine;",
        ] {
            assert!(exports(source).is_err(), "must reject {source}");
        }
    }

    #[test]
    fn callback_requires_a_real_reachable_override() {
        let surface = surface("#[export] pub trait Host { fn execute(&self); }");
        let generated = BTreeSet::from(["com.lomo.nativebridge.Host.execute".to_owned()]);
        let mut graph = ResolvedGraph::default();
        // The implementation holder is a manifest-registered entry point, but without
        // the `base → impl` override edge the callback is still not wired to the
        // generated API.
        graph.classes.insert("platformHost".to_owned());
        graph.roots.insert("platformHost".to_owned());
        graph.manifest.insert("platformHost".to_owned());
        graph
            .edges
            .insert(("platformHost".to_owned(), "platformHost.execute".to_owned()));
        assert_eq!(contract_violations(&surface, &generated, &graph).len(), 1);
        graph.edges.insert((
            "com.lomo.nativebridge.Host.execute".to_owned(),
            "platformHost.execute".to_owned(),
        ));
        assert_eq!(contract_violations(&surface, &generated, &graph), []);
    }

    #[test]
    fn only_live_consumers_can_anchor_a_domain_use_case_cycle() {
        let host = "com.lomo.app.LomoApplication";
        let first = "com.lomo.domain.feature.ReadUseCase";
        let second = "com.lomo.domain.feature.ResolveUseCase";
        let mut graph = ResolvedGraph::default();
        graph
            .classes
            .extend([host, first, second].map(str::to_owned));
        graph.roots.insert(host.to_owned());
        graph.manifest.insert(host.to_owned());
        graph.edges.extend([
            (host.to_owned(), "com.lomo.app.di.module".to_owned()),
            ("com.lomo.app.di.module".to_owned(), first.to_owned()),
            (host.to_owned(), "other.ReadUseCase.invoke".to_owned()),
            ("unreachable".to_owned(), format!("{first}.invoke")),
            (first.to_owned(), format!("{first}.invoke")),
            (format!("{first}.invoke"), format!("{second}.load")),
            (second.to_owned(), format!("{second}.load")),
            (format!("{second}.load"), format!("{first}.invoke")),
        ]);
        graph.references.insert((host.to_owned(), first.to_owned()));
        let missing = |graph: &ResolvedGraph| {
            contract_violations(&BTreeSet::new(), &BTreeSet::new(), graph)
                .into_iter()
                .map(|violation| violation.subject)
                .collect::<BTreeSet<_>>()
        };
        assert_eq!(missing(&graph), [first, second].map(str::to_owned).into());
        let call = (host.to_owned(), format!("{first}.invoke"));
        graph.edges.insert(call.clone());
        assert!(missing(&graph).is_empty());
        graph.edges.remove(&call);
        graph.references.insert(call);
        assert!(missing(&graph).is_empty());
    }

    #[test]
    fn app_runtime_koin_install_edge_makes_data_export_reachable() {
        let surface = surface("#[export] pub fn session_get_memo() {}");
        let generated = BTreeSet::from(["com.lomo.nativebridge.sessionGetMemo".to_owned()]);
        let mut graph = ResolvedGraph::default();
        // The manifest-declared Application holder is the entry point; its
        // `onCreate` member is reached through the holder containment edge.
        graph
            .classes
            .insert("com.lomo.app.LomoApplication".to_owned());
        graph
            .roots
            .insert("com.lomo.app.LomoApplication".to_owned());
        graph
            .manifest
            .insert("com.lomo.app.LomoApplication".to_owned());
        graph.edges.insert((
            "com.lomo.app.LomoApplication".to_owned(),
            APP_RUNTIME_DATA_KOIN_INSTALLER.to_owned(),
        ));
        graph.edges.insert((
            APP_RUNTIME_DATA_KOIN_INSTALLED.to_owned(),
            "com.lomo.data.engine.BoltFfiNativeEnginePort.sessionGetMemo".to_owned(),
        ));
        graph.edges.insert((
            "com.lomo.data.engine.BoltFfiNativeEnginePort.sessionGetMemo".to_owned(),
            "com.lomo.nativebridge.sessionGetMemo".to_owned(),
        ));
        assert_eq!(contract_violations(&surface, &generated, &graph).len(), 1);
        let root = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../..");
        install_app_data_koin_runtime_edge(&root, &mut graph)
            .unwrap_or_else(|error| panic!("live installer source must back the edge: {error}"));
        assert_eq!(contract_violations(&surface, &generated, &graph), []);
    }
}
