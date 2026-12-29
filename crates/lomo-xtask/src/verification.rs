//! Change inventory, owner graph and the shared development/handoff verification plan.

mod graph;
mod runner;

use std::{
    collections::{BTreeMap, BTreeSet},
    path::{Path, PathBuf},
    process::Command,
};

use anyhow::{Context, Result, ensure};
use serde::{Deserialize, Serialize};

pub use graph::{ImpactGraph, Owner, OwnerKind};
pub use runner::{
    CommandRunner, TaskOutcome, TaskReport, TaskStatus, execute, parse_test_count,
    prune_verification_reports,
};

use crate::{util, workspace::Workspace};

const ARCHITECTURE_PACKAGE: &str = "lomo-architecture-tests";

#[derive(Clone, Debug, Eq, PartialEq)]
pub enum ChangeSource {
    Worktree,
    Push { remote: String },
    All,
}

#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct ChangeInventory {
    pub paths: BTreeSet<PathBuf>,
    /// Paths that the change set removes, including the source endpoint of a rename. Ownership
    /// rules about "new" modules must not be applied to these: a manifest that is gone cannot be
    /// an unowned new module.
    #[serde(default)]
    pub removed: BTreeSet<PathBuf>,
    pub complete: bool,
}

impl ChangeInventory {
    /// Reads both rename endpoints and deletions, without Git's quoted-path text protocol.
    ///
    /// # Errors
    /// Returns an error for invalid Git output or an unreadable repository.
    pub fn read(root: &Path, source: &ChangeSource) -> Result<Self> {
        let mut paths = BTreeSet::new();
        let mut removed = BTreeSet::new();
        match source {
            ChangeSource::All => {
                return Ok(Self {
                    paths,
                    removed,
                    complete: true,
                });
            }
            ChangeSource::Worktree => {
                paths.extend(git_paths(root, &WORKTREE_DIFF)?);
                removed.extend(git_paths(root, &deleted_only(&WORKTREE_DIFF))?);
                paths.extend(git_paths(
                    root,
                    &["ls-files", "--others", "--exclude-standard", "-z"],
                )?);
            }
            ChangeSource::Push { remote } => {
                let Some(base) = push_base(root, remote)? else {
                    return Ok(Self {
                        paths,
                        removed,
                        complete: true,
                    });
                };
                let range = format!("{base}...HEAD");
                let diff = [
                    "diff",
                    "--name-only",
                    "--no-renames",
                    "-z",
                    range.as_str(),
                    "--",
                ];
                paths.extend(git_paths(root, &diff)?);
                removed.extend(git_paths(root, &deleted_only(&diff))?);
            }
        }
        Ok(Self {
            paths,
            removed,
            complete: false,
        })
    }
}

/// Resolves the push comparison base (`refs/remotes/<remote>/HEAD`, then `.../main`).
///
/// # Errors
/// Returns an error for an invalid remote name or an unreadable repository.
pub(crate) fn push_base(root: &Path, remote: &str) -> Result<Option<String>> {
    ensure!(
        !remote.starts_with('-') && !remote.contains(char::is_whitespace),
        "invalid remote name"
    );
    for reference in [
        format!("refs/remotes/{remote}/HEAD"),
        format!("refs/remotes/{remote}/main"),
    ] {
        let output = Command::new("git")
            .current_dir(root)
            .args(["rev-parse", "--verify", &reference])
            .output()?;
        if output.status.success() {
            return Ok(Some(reference));
        }
    }
    Ok(None)
}

/// Unstaged worktree inventory against `HEAD`, emitted as NUL-terminated paths.
const WORKTREE_DIFF: [&str; 6] = ["diff", "--name-only", "--no-renames", "-z", "HEAD", "--"];

/// Narrows one inventory diff to deleted paths, which is what survives of a rename's source.
///
/// `--diff-filter=D` has to precede the trailing pathspec separator.
fn deleted_only<'a>(arguments: &[&'a str]) -> Vec<&'a str> {
    let mut narrowed = arguments.to_vec();
    let separator = narrowed
        .iter()
        .position(|argument| *argument == "--")
        .unwrap_or(narrowed.len());
    narrowed.insert(separator, "--diff-filter=D");
    narrowed
}

pub(super) fn git_paths(root: &Path, arguments: &[&str]) -> Result<BTreeSet<PathBuf>> {
    let output = Command::new("git")
        .current_dir(root)
        .args(arguments)
        .output()?;
    ensure!(
        output.status.success(),
        "git inventory failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );
    let text = String::from_utf8(output.stdout).context("Git inventory paths must be UTF-8")?;
    ensure!(
        text.is_empty() || text.ends_with('\0'),
        "Git inventory is not NUL terminated"
    );
    text.split_terminator('\0')
        .map(|path| {
            let path = PathBuf::from(path);
            ensure!(
                !path.is_absolute()
                    && !path
                        .components()
                        .any(|part| part == std::path::Component::ParentDir),
                "path escapes repository"
            );
            Ok(path)
        })
        .collect()
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum PlanMode {
    Dev,
    Check,
    Tests,
    Preflight,
}

#[derive(Clone, Debug, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
pub enum RequiredTool {
    Rust,
    Nextest,
    Kotlin,
    Java,
    Python,
    BoltFfi,
    AndroidSdk,
    Machete,
}

#[derive(Clone, Debug, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
pub enum Resource {
    Cargo,
    KotlinBuild,
    AndroidLintInputs,
    Bindings,
    Reports,
}

#[derive(Clone, Debug, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
pub enum Artifact {
    NativeBindings,
    DetektRules,
    AnalysisInput { module: String },
    BaselineProfile,
}

#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub enum ArchitectureScope {
    Repository,
    Package,
}

#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "kebab-case")]
pub enum TaskAction {
    Architecture {
        scope: ArchitectureScope,
    },
    FfiContract,
    RustFmt,
    RustClippy {
        package: String,
    },
    RustTests {
        package: String,
    },
    BddCore,
    BddTui,
    RustDocs,
    Machete,
    Bindings,
    KotlinRules,
    KotlinFormat {
        /// Omitted for a full scan of the Kotlin roots.
        #[serde(skip_serializing_if = "Option::is_none")]
        files: Option<BTreeSet<PathBuf>>,
    },
    KotlinTestStyle {
        modules: BTreeSet<String>,
    },
    KotlinLight {
        modules: BTreeSet<String>,
    },
    AnalysisInput {
        modules: BTreeSet<String>,
    },
    KotlinFull {
        modules: BTreeSet<String>,
    },
    KotlinTests {
        module: String,
    },
    AndroidLint,
    ShellContracts,
    QuickContracts,
    SpecLock,
    KotlinToolchainCheck,
    BaselineProfile,
}

#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct Task {
    pub id: String,
    pub action: TaskAction,
    pub dependencies: BTreeSet<String>,
    pub inputs: BTreeSet<PathBuf>,
    pub outputs: BTreeSet<Artifact>,
    pub tools: BTreeSet<RequiredTool>,
    pub resources: BTreeSet<Resource>,
    pub reason: String,
}

impl Task {
    fn new(id: impl Into<String>, action: TaskAction, reason: &str) -> Self {
        Self {
            id: id.into(),
            action,
            dependencies: BTreeSet::new(),
            inputs: BTreeSet::new(),
            outputs: BTreeSet::new(),
            tools: BTreeSet::new(),
            resources: BTreeSet::new(),
            reason: reason.to_owned(),
        }
    }

    fn after(mut self, dependency: &str) -> Self {
        self.dependencies.insert(dependency.to_owned());
        self
    }

    // Android Lint and full Detekt each read a stable compiler model. Any Amper
    // invocation can refresh the outputs under them, so it excludes both readers.
    fn compiles_kotlin(mut self) -> Self {
        self.resources.insert(Resource::AndroidLintInputs);
        self.using(RequiredTool::Kotlin, Resource::KotlinBuild)
    }

    fn requiring(mut self, tool: RequiredTool) -> Self {
        self.tools.insert(tool);
        self
    }

    fn using(mut self, tool: RequiredTool, resource: Resource) -> Self {
        self.resources.insert(resource);
        self.requiring(tool)
    }
}

#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct VerificationPlan {
    pub scope: Option<String>,
    pub complete_worktree: bool,
    pub excluded_owners: BTreeSet<String>,
    pub tasks: Vec<Task>,
}

impl VerificationPlan {
    /// Builds a conservative graph from real manifest ownership and dependency edges.
    ///
    /// # Errors
    /// Rejects unknown owners and malformed executable inputs instead of returning an empty pass.
    pub fn build(
        graph: &ImpactGraph,
        changes: &ChangeInventory,
        scope: Option<&str>,
        mode: PlanMode,
    ) -> Result<Self> {
        let impacted = graph.affected(changes)?;
        let mut selected = if let Some(scope) = scope {
            ensure!(
                graph.owners.contains_key(scope),
                "unknown verification owner `{scope}`"
            );
            BTreeSet::from([scope.to_owned()])
        } else {
            impacted.clone()
        };
        let ffi_changed = changes.complete
            || changes
                .paths
                .iter()
                .any(|path| ImpactGraph::binding_input(path));
        if selected.contains("lomo-native") && ffi_changed {
            selected.extend(
                ["native-bindings", "domain", "data", "app", "ui-components"].map(str::to_owned),
            );
        }
        let excluded_owners = impacted
            .difference(&selected)
            .cloned()
            .collect::<BTreeSet<_>>();
        let mut plan = Self {
            scope: scope.map(str::to_owned),
            complete_worktree: excluded_owners.is_empty(),
            excluded_owners,
            tasks: Vec::new(),
        };
        let owners = |kind| {
            graph
                .owners
                .values()
                .filter(|owner| owner.kind == kind && selected.contains(&owner.name))
                .map(|owner| owner.name.clone())
                .collect::<BTreeSet<_>>()
        };
        let rust = owners(OwnerKind::Rust);
        let kotlin = owners(OwnerKind::Kotlin);
        if mode != PlanMode::Tests {
            plan.add_policy_tasks(graph, changes, mode, &rust, &kotlin);
        }
        if mode == PlanMode::Preflight {
            plan.finish(graph)?;
            return Ok(plan);
        }
        if mode != PlanMode::Tests {
            let scope = if rust.contains(ARCHITECTURE_PACKAGE) {
                ArchitectureScope::Package
            } else {
                ArchitectureScope::Repository
            };
            plan.tasks.push(
                Task::new(
                    "architecture",
                    TaskAction::Architecture { scope },
                    "repository ownership and source contracts",
                )
                .using(RequiredTool::Rust, Resource::Cargo),
            );
        }
        let mut analysis = BTreeSet::new();
        if mode != PlanMode::Tests {
            let products: BTreeSet<_> = kotlin
                .iter()
                .filter(|module| !matches!(module.as_str(), "native-bindings" | "detekt-rules"))
                .cloned()
                .collect();
            if !products.is_empty() {
                plan.add_kotlin_test_style(products.clone());
                if mode == PlanMode::Check || !graph.kotlin_tests_only(changes) {
                    analysis = products;
                }
            }
        }
        plan.add_kotlin_tasks(graph, &kotlin, &analysis, changes, ffi_changed, mode)?;
        // Bindings need Cargo and unblock the Kotlin build. Queue them before independent
        // package checks so slow native tests cannot keep the entire Android suite idle.
        plan.add_bdd_tasks(graph, &rust, mode);
        plan.add_rust_tasks(rust, mode);
        // The toolchain parity check reads module.yaml manifests (Kotlin owners), the xtask
        // workspace.rs pins, and workflow files — schedule it exactly when one of its inputs
        // can be in scope. A workflow change selects every owner, so it is covered too.
        let toolchain_scope = !kotlin.is_empty() || selected.contains("lomo-xtask");
        plan.add_evidence_tasks(&analysis, toolchain_scope, mode);
        plan.finish(graph)?;
        Ok(plan)
    }

    fn add_policy_tasks(
        &mut self,
        graph: &ImpactGraph,
        changes: &ChangeInventory,
        mode: PlanMode,
        rust: &BTreeSet<String>,
        kotlin: &BTreeSet<String>,
    ) {
        self.tasks.push(Task::new(
            "quick-contracts",
            TaskAction::QuickContracts,
            "compiler-free policy self-tests and resource parity",
        ));
        self.tasks.push(Task::new(
            "spec-lock",
            TaskAction::SpecLock,
            "locked Gherkin scenarios under specs/ cannot be modified or deleted without authorization",
        ));
        if !rust.is_empty() {
            self.tasks.push(
                Task::new("rust-fmt", TaskAction::RustFmt, "Rust source formatting")
                    .using(RequiredTool::Rust, Resource::Cargo),
            );
        }
        if kotlin.is_empty() {
            return;
        }
        let full = mode != PlanMode::Dev
            || changes.complete
            || changes.paths.iter().any(|path| {
                path.ends_with(".editorconfig")
                    || path.starts_with("quality/detekt")
                    || path.starts_with("quality/scripts")
            });
        let files = if full {
            None
        } else {
            let files: BTreeSet<_> = changes
                .paths
                .difference(&changes.removed)
                .filter(|path| {
                    matches!(
                        path.extension().and_then(|ext| ext.to_str()),
                        Some("kt" | "kts")
                    )
                })
                .filter(|path| {
                    graph
                        .owner_of(path)
                        .is_some_and(|owner| kotlin.contains(&owner.name))
                })
                .cloned()
                .collect();
            if files.is_empty() {
                return;
            }
            Some(files)
        };
        self.tasks.push(
            Task::new(
                "kotlin-format",
                TaskAction::KotlinFormat { files },
                if full {
                    "ktlint layout of all Kotlin roots"
                } else {
                    "ktlint layout of changed Kotlin files"
                },
            )
            .requiring(RequiredTool::Java),
        );
    }

    fn finish(&mut self, graph: &ImpactGraph) -> Result<()> {
        if self.tasks.iter().any(|task| task.id == "quick-contracts") {
            for task in &mut self.tasks {
                if task.id != "quick-contracts" {
                    task.dependencies.insert("quick-contracts".to_owned());
                    if task.id != "spec-lock" {
                        task.dependencies.insert("spec-lock".to_owned());
                    }
                }
            }
        }
        self.assign_artifacts(graph);
        self.validate()
    }

    fn add_kotlin_tasks(
        &mut self,
        graph: &ImpactGraph,
        kotlin: &BTreeSet<String>,
        product_modules: &BTreeSet<String>,
        changes: &ChangeInventory,
        ffi_changed: bool,
        mode: PlanMode,
    ) -> Result<()> {
        if kotlin.is_empty() {
            return Ok(());
        }
        // Generation is incremental and validates its input/output digest; native packaging is
        // never a prerequisite for host Kotlin compilation.
        let bindings = !product_modules.is_empty()
            || graph.kotlin_closure(kotlin)?.contains("native-bindings");
        if bindings {
            self.tasks.push(
                Task::new(
                    "bindings",
                    TaskAction::Bindings,
                    if ffi_changed {
                        "FFI/schema inputs changed"
                    } else {
                        "validate generated Kotlin prerequisite"
                    },
                )
                .using(RequiredTool::BoltFfi, Resource::Bindings)
                .using(RequiredTool::Rust, Resource::Cargo),
            );
        }
        let resource_change = changes.complete
            || changes.paths.iter().any(|path| {
                path.components()
                    .any(|component| component.as_os_str() == "res")
                    || path
                        .file_name()
                        .is_some_and(|name| name == "AndroidManifest.xml" || name == "module.yaml")
            });
        let android_lint =
            !product_modules.is_empty() && (resource_change || mode == PlanMode::Check);
        if !product_modules.is_empty() {
            // Lint analyzes every packaged product module's sources, so its compile models must
            // be current even when the selected scope is narrower than the packaged closure.
            let mut analysis_inputs = product_modules.clone();
            if android_lint {
                analysis_inputs.extend(graph.kotlin_product_closure("app")?);
            }
            self.add_kotlin_analysis_tasks(product_modules, analysis_inputs);
        }
        self.add_kotlin_test_tasks(kotlin, bindings);
        if !product_modules.is_empty() {
            self.tasks.push(
                Task::new(
                    "kotlin-full",
                    TaskAction::KotlinFull {
                        modules: product_modules.clone(),
                    },
                    "type-resolved module checks",
                )
                .after("kotlin-light")
                .after("kotlin-analysis-input")
                .using(RequiredTool::Java, Resource::Reports),
            );
        }
        if android_lint {
            self.tasks.push(
                Task::new(
                    "android-lint",
                    TaskAction::AndroidLint,
                    "Android sources, resources and manifests of the packaged module closure",
                )
                .after("kotlin-analysis-input")
                .using(RequiredTool::AndroidSdk, Resource::AndroidLintInputs),
            );
        }
        // Device-collected profiles are packaging inputs. Validate their receipt and official
        // HRF syntax after the app checks, without replacing measured hotness with class enumeration.
        if mode == PlanMode::Check && product_modules.contains("app") {
            self.tasks.push(
                Task::new(
                    "baseline-profile",
                    TaskAction::BaselineProfile,
                    "validate measured Android profiles with the SDK parser and collection receipt",
                )
                .after("kotlin-tests:app")
                .using(RequiredTool::AndroidSdk, Resource::KotlinBuild),
            );
        }
        Ok(())
    }

    fn add_kotlin_test_style(&mut self, modules: BTreeSet<String>) {
        self.tasks.push(
            Task::new(
                "kotlin-rules",
                TaskAction::KotlinRules,
                "compile the current rule JAR",
            )
            .compiles_kotlin(),
        );
        self.tasks.push(
            Task::new(
                "kotlin-test-style",
                TaskAction::KotlinTestStyle { modules },
                "test-source style rules shared with the CI Kotlin gate",
            )
            .after("kotlin-rules")
            .using(RequiredTool::Java, Resource::Reports),
        );
    }

    fn add_kotlin_analysis_tasks(
        &mut self,
        product_modules: &BTreeSet<String>,
        analysis_inputs: BTreeSet<String>,
    ) {
        self.tasks.push(
            Task::new(
                "kotlin-light",
                TaskAction::KotlinLight {
                    modules: product_modules.clone(),
                },
                "early syntax and authority constraints",
            )
            .after("kotlin-rules")
            .using(RequiredTool::Java, Resource::Reports),
        );
        self.tasks.push(
            Task::new(
                "kotlin-analysis-input",
                TaskAction::AnalysisInput {
                    modules: analysis_inputs,
                },
                "exact compile context for selected modules",
            )
            .after("bindings")
            .compiles_kotlin(),
        );
    }

    fn add_kotlin_test_tasks(&mut self, kotlin: &BTreeSet<String>, bindings: bool) {
        for module in kotlin {
            if module == "native-bindings" {
                continue;
            }
            let mut task = Task::new(
                format!("kotlin-tests:{module}"),
                TaskAction::KotlinTests {
                    module: module.clone(),
                },
                "selected module host specifications",
            )
            .compiles_kotlin();
            if bindings && module != "detekt-rules" {
                task = task.after("bindings");
            }
            self.tasks.push(task);
        }
    }

    fn add_evidence_tasks(
        &mut self,
        product_modules: &BTreeSet<String>,
        toolchain_scope: bool,
        mode: PlanMode,
    ) {
        if mode == PlanMode::Check {
            self.tasks.push(
                Task::new(
                    "rust-docs",
                    TaskAction::RustDocs,
                    "workspace documentation links",
                )
                .using(RequiredTool::Rust, Resource::Cargo),
            );
            self.tasks.push(
                Task::new(
                    "rust-machete",
                    TaskAction::Machete,
                    "unused direct dependencies",
                )
                .using(RequiredTool::Machete, Resource::Cargo),
            );
        }
        if ["app", "domain", "data", "ui-components"]
            .iter()
            .all(|module| product_modules.contains(*module))
        {
            self.tasks.push(
                Task::new(
                    "ffi-contract",
                    TaskAction::FfiContract,
                    "resolved production consumers of domain use cases and native exports",
                )
                .after("kotlin-full")
                .using(RequiredTool::Rust, Resource::Cargo),
            );
        }
        if mode != PlanMode::Tests {
            self.tasks.push(
                Task::new(
                    "shell-contracts",
                    TaskAction::ShellContracts,
                    "quality wiring and Android runtime input contracts",
                )
                .using(RequiredTool::Rust, Resource::Reports),
            );
        }
        if mode != PlanMode::Tests && toolchain_scope {
            self.tasks.push(
                Task::new(
                    "kotlin-toolchain-check",
                    TaskAction::KotlinToolchainCheck,
                    "every JDK/SDK/NDK/serialization pin copy must equal its declaration site",
                )
                .using(RequiredTool::Rust, Resource::Reports),
            );
        }
    }

    fn assign_artifacts(&mut self, graph: &ImpactGraph) {
        for task in &mut self.tasks {
            task.inputs = graph.task_inputs(&task.action);
            match &task.action {
                TaskAction::Bindings => {
                    task.outputs.insert(Artifact::NativeBindings);
                }
                TaskAction::KotlinRules => {
                    task.outputs.insert(Artifact::DetektRules);
                }
                TaskAction::AnalysisInput { modules } => {
                    task.outputs
                        .extend(modules.iter().map(|module| Artifact::AnalysisInput {
                            module: module.clone(),
                        }));
                }
                TaskAction::KotlinFull { .. } => {
                    task.resources.insert(Resource::KotlinBuild);
                }
                TaskAction::BaselineProfile => {
                    task.outputs.insert(Artifact::BaselineProfile);
                }
                TaskAction::Architecture { .. }
                | TaskAction::FfiContract
                | TaskAction::RustFmt
                | TaskAction::RustClippy { .. }
                | TaskAction::RustTests { .. }
                | TaskAction::BddCore
                | TaskAction::BddTui
                | TaskAction::RustDocs
                | TaskAction::Machete
                | TaskAction::KotlinFormat { .. }
                | TaskAction::KotlinTestStyle { .. }
                | TaskAction::KotlinLight { .. }
                | TaskAction::KotlinTests { .. }
                | TaskAction::AndroidLint
                | TaskAction::ShellContracts
                | TaskAction::QuickContracts
                | TaskAction::SpecLock
                | TaskAction::KotlinToolchainCheck => {}
            }
        }
    }

    fn add_bdd_tasks(&mut self, graph: &ImpactGraph, rust: &BTreeSet<String>, mode: PlanMode) {
        if !graph.owners.contains_key("lomo-bdd") {
            return;
        }
        let tui = rust.contains("lomo-bdd")
            || rust.contains("lomo-pty-harness")
            || graph.depends_on_any("lomo-tui", rust);
        let core = (self.scope.is_none() && mode != PlanMode::Tests)
            || graph.depends_on_any("lomo-bdd", rust);
        for (required, id, action, reason) in [
            (
                core,
                "bdd-core",
                TaskAction::BddCore,
                "workspace behavior through public Rust facades",
            ),
            (
                tui,
                "bdd-tui",
                TaskAction::BddTui,
                "real terminal binary and isolated PTY scenarios",
            ),
        ] {
            if required {
                let mut task =
                    Task::new(id, action, reason).using(RequiredTool::Rust, Resource::Cargo);
                if mode != PlanMode::Tests {
                    task = task.after("architecture");
                }
                self.tasks.push(task);
            }
        }
    }

    fn add_rust_tasks(&mut self, rust: BTreeSet<String>, mode: PlanMode) {
        for package in rust {
            if mode != PlanMode::Tests {
                self.tasks.push(
                    Task::new(
                        format!("rust-clippy:{package}"),
                        TaskAction::RustClippy {
                            package: package.clone(),
                        },
                        "changed owner or reverse dependency",
                    )
                    .after("architecture")
                    .using(RequiredTool::Rust, Resource::Cargo),
                );
                if package == ARCHITECTURE_PACKAGE {
                    continue;
                }
            }
            if package == "lomo-bdd" {
                // The target-specific tasks above run this package's scenario suite.
                continue;
            }
            let mut tests = Task::new(
                format!("rust-tests:{package}"),
                TaskAction::RustTests {
                    package: package.clone(),
                },
                "observable owner behavior",
            )
            .using(RequiredTool::Nextest, Resource::Cargo);
            if mode != PlanMode::Tests {
                tests = tests.after(&format!("rust-clippy:{package}"));
            }
            if package == "lomo-tui" {
                // Nextest isolates the frame budgets from sibling Rust tests only. Finish
                // the selected JVM workloads first, while other packages can still run.
                let jvm = BTreeSet::from([
                    RequiredTool::Java,
                    RequiredTool::Kotlin,
                    RequiredTool::AndroidSdk,
                ]);
                tests.dependencies.extend(
                    self.tasks
                        .iter()
                        .filter(|task| !task.tools.is_disjoint(&jvm))
                        .map(|task| task.id.clone()),
                );
            }
            self.tasks.push(tests);
        }
    }

    /// Validates graph identity and ordering before any command can execute.
    ///
    /// # Errors
    /// Rejects duplicate tasks, missing prerequisites and cycles.
    pub fn validate(&self) -> Result<()> {
        ensure!(
            !self.tasks.is_empty(),
            "verification plan contains no tasks"
        );
        let by_id: BTreeMap<_, _> = self.tasks.iter().map(|task| (&task.id, task)).collect();
        ensure!(
            by_id.len() == self.tasks.len(),
            "duplicate verification task"
        );
        let mut remaining: BTreeSet<_> = by_id.keys().copied().collect();
        while !remaining.is_empty() {
            let ready: Vec<_> = remaining
                .iter()
                .filter(|id| {
                    by_id.get(**id).is_some_and(|task| {
                        task.dependencies
                            .iter()
                            .all(|dep| by_id.contains_key(dep) && !remaining.contains(dep))
                    })
                })
                .copied()
                .collect();
            ensure!(
                !ready.is_empty(),
                "cyclic or missing verification prerequisite: {remaining:?}"
            );
            for id in ready {
                remaining.remove(id);
            }
        }
        Ok(())
    }
}

pub(crate) fn run(
    workspace: &Workspace,
    source: &ChangeSource,
    scope: Option<&str>,
    mode: PlanMode,
    print_only: bool,
) -> Result<serde_json::Value> {
    run_with_spec_lock(
        workspace,
        source,
        scope,
        mode,
        print_only,
        crate::spec_lock::env_allows_spec_change(),
    )
}

pub(crate) fn run_with_spec_lock(
    workspace: &Workspace,
    source: &ChangeSource,
    scope: Option<&str>,
    mode: PlanMode,
    print_only: bool,
    allow_spec_change: bool,
) -> Result<serde_json::Value> {
    let graph = ImpactGraph::load(&workspace.root)?;
    let inventory = ChangeInventory::read(&workspace.root, source)?;
    let plan = VerificationPlan::build(&graph, &inventory, scope, mode)?;
    if print_only {
        return Ok(serde_json::to_value(&plan)?);
    }
    util::emit_stderr(format_args!(
        "xtask: {} tasks; complete_worktree={}; excluded={:?}",
        plan.tasks.len(),
        plan.complete_worktree,
        plan.excluded_owners
    ));
    let spec_base = match source {
        ChangeSource::Worktree => "HEAD".to_owned(),
        ChangeSource::Push { remote } => push_base(&workspace.root, remote)?
            .with_context(|| format!("cannot resolve Spec-Lock base for remote `{remote}`"))?,
        ChangeSource::All => match std::env::var("LOMO_CI_SPEC_BASE") {
            Ok(reference) => reference,
            Err(std::env::VarError::NotPresent) => push_base(&workspace.root, "origin")?
                .context("cannot resolve origin's default branch for Spec-Lock")?,
            Err(error) => return Err(error.into()),
        },
    };
    let runner = runner::RepositoryRunner::new(
        workspace,
        spec_base,
        allow_spec_change,
        mode == PlanMode::Preflight,
    )?;
    let results = execute(&plan, &runner)?;
    let evidence = runner.write_report(&plan, &results)?;
    if mode != PlanMode::Preflight {
        crate::cache::prune_after_verification(workspace, &plan);
    }
    if let Some(failed) = results
        .iter()
        .find(|result| matches!(result.status, TaskStatus::Failed | TaskStatus::Cancelled))
        .or_else(|| {
            results
                .iter()
                .find(|result| result.status == TaskStatus::NotScheduled)
        })
    {
        return Err(crate::protocol::EvidenceError {
            message: format!(
                "verification remains open: {} {:?}: {}",
                failed.id, failed.status, failed.detail
            ),
            evidence,
        }
        .into());
    }
    util::emit_stderr(format_args!(
        "xtask: verification passed; complete_worktree={}",
        plan.complete_worktree
    ));
    Ok(evidence)
}
