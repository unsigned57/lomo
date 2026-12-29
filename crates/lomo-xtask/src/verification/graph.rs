use std::{
    collections::{BTreeMap, BTreeSet},
    path::{Path, PathBuf},
    process::Command,
};

use anyhow::{Context, Result, bail, ensure};
use serde::{Deserialize, Serialize};
use yaml_rust2::Yaml;

use super::{ChangeInventory, TaskAction};
use crate::util::load_yaml_document;

#[derive(Clone, Copy, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub enum OwnerKind {
    Rust,
    Kotlin,
}

#[derive(Clone, Copy, Eq, PartialEq)]
enum DependencyUse {
    Verification,
    Runtime,
}

#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct Owner {
    pub name: String,
    pub path: PathBuf,
    pub kind: OwnerKind,
    pub dependencies: BTreeSet<String>,
}

#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct ImpactGraph {
    pub owners: BTreeMap<String, Owner>,
}

impl ImpactGraph {
    fn cargo(root: &Path) -> Result<Self> {
        let output = Command::new("cargo")
            .current_dir(root)
            .args(["metadata", "--no-deps", "--format-version", "1", "--locked"])
            .output()?;
        ensure!(
            output.status.success(),
            "Cargo metadata failed: {}",
            String::from_utf8_lossy(&output.stderr)
        );
        let metadata: serde_json::Value = serde_json::from_slice(&output.stdout)?;
        let packages = metadata
            .get("packages")
            .and_then(serde_json::Value::as_array)
            .context("Cargo packages missing")?;
        let names: BTreeSet<_> = packages
            .iter()
            .map(|package| package["name"].as_str().context("package name"))
            .collect::<Result<_>>()?;
        let mut owners = BTreeMap::new();
        for package in packages {
            let name = package["name"].as_str().context("package name")?.to_owned();
            let manifest = Path::new(package["manifest_path"].as_str().context("manifest path")?);
            let path = manifest
                .parent()
                .context("manifest parent")?
                .strip_prefix(root)?
                .to_owned();
            let declared = package["dependencies"]
                .as_array()
                .context("declared dependencies")?;
            for dependency in declared.iter().filter(|dep| dep["path"].is_string()) {
                ensure!(
                    names.contains(
                        dependency["name"]
                            .as_str()
                            .context("path dependency name")?
                    ),
                    "{name} has a path dependency outside the workspace: {}",
                    dependency["path"]
                );
            }
            let dependencies = declared
                .iter()
                .filter_map(|dependency| dependency["name"].as_str())
                .filter(|name| names.contains(name))
                .map(str::to_owned)
                .collect();
            owners.insert(
                name.clone(),
                Owner {
                    name,
                    path,
                    kind: OwnerKind::Rust,
                    dependencies,
                },
            );
        }
        Ok(Self { owners })
    }

    /// Loads declared Cargo edges (including optional/target edges) and Amper module scopes.
    ///
    /// # Errors
    /// Missing, malformed or unowned modules and unresolved project edges fail closed.
    pub fn load(root: &Path) -> Result<Self> {
        let mut owners = Self::cargo(root)?.owners;
        let project = load_yaml_document(&root.join("apps/android/project.yaml"))?;
        let modules = project["modules"]
            .as_vec()
            .context("Amper modules must be a list")?;
        for module in modules {
            let relative = module
                .as_str()
                .context("Amper module path must be a string")?;
            let path = Path::new("apps/android").join(relative);
            ensure!(
                !Path::new(relative).is_absolute()
                    && !Path::new(relative)
                        .components()
                        .any(|part| part == std::path::Component::ParentDir),
                "Amper module escapes its project"
            );
            let name = path
                .file_name()
                .and_then(|part| part.to_str())
                .context("module name")?
                .to_owned();
            let manifest = load_yaml_document(&root.join(&path).join("module.yaml"))?;
            let dependencies = kotlin_dependencies(&manifest, DependencyUse::Verification)?;
            ensure!(
                owners
                    .insert(
                        name.clone(),
                        Owner {
                            name,
                            path,
                            kind: OwnerKind::Kotlin,
                            dependencies
                        }
                    )
                    .is_none(),
                "duplicate owner name"
            );
        }
        for owner in owners.values() {
            for dependency in &owner.dependencies {
                ensure!(
                    owners.contains_key(dependency),
                    "{} depends on unknown owner {dependency}",
                    owner.name
                );
            }
        }
        Ok(Self { owners })
    }

    /// Kotlin product modules reachable from `module` through declared Amper edges. Generated
    /// bindings and the rule JAR are not product sources and are excluded.
    ///
    /// # Errors
    /// Rejects unknown or non-Kotlin owners instead of shrinking the closure.
    pub fn kotlin_product_closure(&self, module: &str) -> Result<BTreeSet<String>> {
        let mut modules = self.kotlin_closure(&BTreeSet::from([module.to_owned()]))?;
        modules.retain(|name| !matches!(name.as_str(), "native-bindings" | "detekt-rules"));
        Ok(modules)
    }

    pub(super) fn kotlin_closure(&self, selected: &BTreeSet<String>) -> Result<BTreeSet<String>> {
        self.closure(selected, OwnerKind::Kotlin)
    }

    pub(crate) fn cargo_package_directories(root: &Path, package: &str) -> Result<Vec<PathBuf>> {
        let graph = Self::cargo(root)?;
        let included = graph.closure(&BTreeSet::from([package.to_owned()]), OwnerKind::Rust)?;
        Ok(graph
            .owners
            .into_values()
            .filter(|owner| included.contains(&owner.name))
            .map(|owner| root.join(owner.path))
            .collect())
    }

    fn closure(&self, selected: &BTreeSet<String>, kind: OwnerKind) -> Result<BTreeSet<String>> {
        let mut pending: Vec<_> = selected.iter().cloned().collect();
        let mut modules = BTreeSet::new();
        while let Some(name) = pending.pop() {
            let owner = self
                .owners
                .get(&name)
                .with_context(|| format!("unknown {kind:?} product owner: {name}"))?;
            ensure!(owner.kind == kind, "non-{kind:?} product owner: {name}");
            if modules.insert(name) {
                pending.extend(owner.dependencies.iter().cloned());
            }
        }
        Ok(modules)
    }

    /// Resolves production Kotlin module dependencies, including runtime-only edges.
    ///
    /// # Errors
    /// Rejects unknown/non-Kotlin owners and malformed or missing manifests.
    pub fn kotlin_runtime_closure(&self, root: &Path, module: &str) -> Result<BTreeSet<String>> {
        let mut pending = vec![module.to_owned()];
        let mut modules = BTreeSet::new();
        while let Some(name) = pending.pop() {
            if !modules.insert(name.clone()) {
                continue;
            }
            let owner = self
                .owners
                .get(&name)
                .with_context(|| format!("unknown Kotlin runtime owner: {name}"))?;
            ensure!(
                owner.kind == OwnerKind::Kotlin,
                "non-Kotlin runtime owner: {name}"
            );
            let manifest = load_yaml_document(&root.join(&owner.path).join("module.yaml"))?;
            pending.extend(kotlin_dependencies(&manifest, DependencyUse::Runtime)?);
        }
        Ok(modules)
    }

    /// Resolves source, removed files, golden vectors and configuration to verification owners.
    ///
    /// # Errors
    /// A new module/manifest outside the loaded ownership graph is rejected explicitly. A removed
    /// one is not new: a rename reports both of its endpoints, and only the surviving path can
    /// introduce an unowned module.
    pub fn affected(&self, changes: &ChangeInventory) -> Result<BTreeSet<String>> {
        if changes.complete {
            return Ok(self.owners.keys().cloned().collect());
        }
        let mut affected = BTreeSet::new();
        for path in &changes.paths {
            if path.starts_with("specs") {
                if self.owners.contains_key("lomo-bdd") {
                    affected.insert("lomo-bdd".to_owned());
                }
                continue;
            }
            if path.starts_with("fixtures") {
                affected.extend(
                    self.owners
                        .values()
                        .filter(|owner| owner.kind == OwnerKind::Rust)
                        .map(|owner| owner.name.clone()),
                );
                continue;
            }
            if let Some(owner) = self.owner_of(path) {
                affected.insert(owner.name.clone());
                let relative = path.strip_prefix(&owner.path)?;
                let api_change = relative.file_name().is_some_and(|name| {
                    name == "module.yaml"
                        || name == "Cargo.toml"
                        || name == "lib.rs"
                        || name == "mod.rs"
                }) || (owner.kind == OwnerKind::Kotlin
                    && owner.name == "domain"
                    && relative.starts_with("src"));
                if api_change {
                    self.reverse_closure(&mut affected);
                }
                if Self::binding_input(path) {
                    affected.extend(["native-bindings".to_owned(), "data".to_owned()]);
                    self.reverse_closure(&mut affected);
                }
                continue;
            }
            if path
                .file_name()
                .is_some_and(|name| name == "module.yaml" || name == "Cargo.toml")
                && path.components().count() > 1
                && !changes.removed.contains(path)
            {
                bail!("unowned executable manifest: {}", path.display());
            }
            if path
                .extension()
                .is_some_and(|extension| extension.eq_ignore_ascii_case("md"))
                || path == Path::new("LICENSE")
            {
                continue;
            }
            // Unknown executable/configuration paths conservatively select all owners. There is
            // no catch-all docs category for fixtures, source deletions or new build input.
            affected.extend(self.owners.keys().cloned());
        }
        Ok(affected)
    }

    fn reverse_closure(&self, affected: &mut BTreeSet<String>) {
        loop {
            let previous = affected.len();
            for owner in self.owners.values() {
                if !owner.dependencies.is_disjoint(affected) {
                    affected.insert(owner.name.clone());
                }
            }
            if affected.len() == previous {
                break;
            }
        }
    }

    pub(super) fn owner_of(&self, path: &Path) -> Option<&Owner> {
        self.owners
            .values()
            .find(|owner| path.starts_with(&owner.path))
    }

    pub(super) fn kotlin_tests_only(&self, changes: &ChangeInventory) -> bool {
        !changes.complete
            && !changes.paths.is_empty()
            && changes.paths.iter().all(|path| {
                self.owner_of(path).is_some_and(|owner| {
                    owner.kind == OwnerKind::Kotlin
                        && path.strip_prefix(&owner.path).is_ok_and(|relative| {
                            relative.starts_with("test") || relative.starts_with("test@android")
                        })
                })
            })
    }

    pub(super) fn binding_input(path: &Path) -> bool {
        path.starts_with("crates/lomo-native/src")
            || path.starts_with("crates/boltffi-facade")
            || path.starts_with("apps/android/native-bindings")
            || path == Path::new("crates/lomo-xtask/src/native.rs")
            || path == Path::new("quality/tools.toml")
            || path == Path::new("crates/lomo-native/boltffi.toml")
    }

    pub(super) fn depends_on_any(&self, root: &str, selected: &BTreeSet<String>) -> bool {
        let mut affected = selected.clone();
        self.reverse_closure(&mut affected);
        affected.contains(root)
    }

    pub(super) fn task_inputs(&self, action: &TaskAction) -> BTreeSet<PathBuf> {
        let owners: BTreeSet<String> = match action {
            TaskAction::RustClippy { package } | TaskAction::RustTests { package } => {
                BTreeSet::from([package.clone()])
            }
            TaskAction::KotlinTests { module } => BTreeSet::from([module.clone()]),
            TaskAction::KotlinRules => BTreeSet::from(["detekt-rules".to_owned()]),
            TaskAction::KotlinFormat { .. } => self
                .owners
                .values()
                .filter(|owner| owner.kind == OwnerKind::Kotlin)
                .map(|owner| owner.name.clone())
                .collect(),
            TaskAction::KotlinTestStyle { modules } => {
                let mut owners = modules.clone();
                owners.insert("detekt-rules".to_owned());
                owners
            }
            TaskAction::BaselineProfile => BTreeSet::from(["app".to_owned()]),
            TaskAction::KotlinLight { modules }
            | TaskAction::KotlinFull { modules }
            | TaskAction::AnalysisInput { modules } => modules.clone(),
            TaskAction::BddCore => BTreeSet::from(["lomo-bdd".to_owned()]),
            TaskAction::BddTui => BTreeSet::from(["lomo-bdd".to_owned(), "lomo-tui".to_owned()]),
            TaskAction::SpecLock => BTreeSet::new(),
            TaskAction::Architecture { .. }
            | TaskAction::FfiContract
            | TaskAction::RustFmt
            | TaskAction::RustDocs
            | TaskAction::Machete
            | TaskAction::Bindings
            | TaskAction::AndroidLint
            | TaskAction::ShellContracts
            | TaskAction::QuickContracts
            | TaskAction::KotlinToolchainCheck => self.owners.keys().cloned().collect(),
        };
        let mut closure = owners;
        loop {
            let previous = closure.len();
            for name in closure.clone() {
                if let Some(owner) = self.owners.get(&name) {
                    closure.extend(owner.dependencies.iter().cloned());
                }
            }
            if closure.len() == previous {
                break;
            }
        }
        let mut inputs: BTreeSet<_> = closure
            .iter()
            .filter_map(|name| self.owners.get(name).map(|owner| owner.path.clone()))
            .collect();
        inputs.extend(
            [
                "Cargo.toml",
                "Cargo.lock",
                "rust-toolchain.toml",
                "quality/tools.toml",
                ".cargo/config.toml",
                ".cargo/local.toml",
                ".editorconfig",
                ".clippy.toml",
                ".rustfmt.toml",
                ".config/nextest.toml",
                "kotlin",
                "apps/android/kotlin",
                "apps/android/project.yaml",
                "quality",
                "fixtures",
                "specs",
                "crates/lomo-xtask",
            ]
            .map(PathBuf::from),
        );
        if matches!(action, TaskAction::KotlinToolchainCheck) {
            // The parity check reads the workflow `java-version` literals too.
            inputs.insert(PathBuf::from(".github"));
        }
        inputs
    }
}

fn kotlin_dependencies(manifest: &Yaml, dependency_use: DependencyUse) -> Result<BTreeSet<String>> {
    let mut dependencies = BTreeSet::new();
    let sections: &[&str] = match dependency_use {
        DependencyUse::Verification => &["dependencies", "test-dependencies"],
        DependencyUse::Runtime => &["dependencies"],
    };
    for (key, value) in manifest.as_hash().context("Amper module mapping")? {
        let key = key.as_str().context("Amper mapping key")?;
        if !sections
            .iter()
            .any(|section| key == *section || key.starts_with(&format!("{section}@")))
        {
            continue;
        }
        for dependency in value.as_vec().context("Amper dependency list")? {
            let coordinate = dependency_coordinate(dependency)?;
            let compile_only = dependency
                .as_hash()
                .and_then(|mapping| mapping.iter().next())
                .is_some_and(|(_, scope)| scope.as_str() == Some("compile-only"));
            if dependency_use == DependencyUse::Runtime && compile_only {
                continue;
            }
            if let Some(target) = coordinate.strip_prefix("//") {
                dependencies.insert(target.to_owned());
            }
        }
    }
    Ok(dependencies)
}

fn dependency_coordinate(dependency: &Yaml) -> Result<&str> {
    if let Some(coordinate) = dependency.as_str() {
        return Ok(coordinate);
    }
    let mapping = dependency
        .as_hash()
        .context("unsupported dependency shape")?;
    ensure!(
        mapping.len() == 1,
        "dependency mapping must have one coordinate"
    );
    mapping
        .iter()
        .next()
        .context("dependency entry")?
        .0
        .as_str()
        .context("dependency coordinate")
}
