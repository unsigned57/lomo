#[cfg(test)]
mod tests {
    use anyhow::{Context, Result, ensure};
    use lomo_xtask::verification::{
        ArchitectureScope, Artifact, ChangeInventory, ChangeSource, CommandRunner, ImpactGraph,
        PlanMode, RequiredTool, Resource, Task, TaskAction, TaskOutcome, TaskStatus,
        VerificationPlan, execute,
    };
    use std::{
        collections::{BTreeMap, BTreeSet},
        path::{Path, PathBuf},
        process::Command,
        sync::{Condvar, Mutex},
        time::Duration,
    };

    fn graph() -> Result<ImpactGraph> {
        ImpactGraph::load(&lomo_xtask::repository_root()?)
    }

    #[test]
    fn runtime_profile_closure_includes_runtime_modules_and_excludes_test_edges() -> Result<()> {
        let graph = graph()?;
        let root = tempfile::tempdir()?;
        for (module, manifest) in [
            (
                "app",
                "dependencies:\n  - //data: runtime-only\n  - //ui-components: compile-only\ntest-dependencies:\n  - //ui-components\n",
            ),
            ("data", "dependencies:\n  - //domain\n"),
            ("domain", "dependencies: []\n"),
        ] {
            let owner = graph.owners.get(module).context("module owner")?;
            let directory = root.path().join(&owner.path);
            std::fs::create_dir_all(&directory)?;
            std::fs::write(directory.join("module.yaml"), manifest)?;
        }
        ensure!(
            graph.kotlin_runtime_closure(root.path(), "app")?
                == ["app", "data", "domain"]
                    .map(str::to_owned)
                    .into_iter()
                    .collect()
        );
        ensure!(
            graph
                .kotlin_runtime_closure(root.path(), "unknown")
                .is_err()
        );
        Ok(())
    }

    fn plan(paths: &[&str]) -> Result<VerificationPlan> {
        plan_with_removed(paths, &[])
    }

    fn plan_with_removed(paths: &[&str], removed: &[&str]) -> Result<VerificationPlan> {
        VerificationPlan::build(
            &graph()?,
            &ChangeInventory {
                paths: paths.iter().map(PathBuf::from).collect(),
                removed: removed.iter().map(PathBuf::from).collect(),
                complete: false,
            },
            None,
            PlanMode::Dev,
        )
    }

    fn check_plan(paths: &[&str]) -> Result<VerificationPlan> {
        VerificationPlan::build(
            &graph()?,
            &ChangeInventory {
                paths: paths.iter().map(PathBuf::from).collect(),
                removed: BTreeSet::new(),
                complete: false,
            },
            None,
            PlanMode::Check,
        )
    }

    fn ids(plan: &VerificationPlan) -> BTreeSet<&str> {
        plan.tasks.iter().map(|task| task.id.as_str()).collect()
    }

    #[test]
    fn architecture_package_tests_have_one_owner_in_each_plan() -> Result<()> {
        let graph = graph()?;
        let changed = ChangeInventory {
            paths: [PathBuf::from(
                "crates/lomo-architecture-tests/tests/architecture.rs",
            )]
            .into(),
            removed: BTreeSet::new(),
            complete: false,
        };
        for mode in [PlanMode::Dev, PlanMode::Check] {
            let plan = VerificationPlan::build(&graph, &changed, None, mode)?;
            ensure!(plan.tasks.iter().any(|task| matches!(
                task.action,
                TaskAction::Architecture {
                    scope: ArchitectureScope::Package
                }
            )));
            ensure!(
                !ids(&plan).contains("rust-tests:lomo-architecture-tests"),
                "the architecture task already owns this package's tests"
            );
            ensure!(ids(&plan).contains("rust-clippy:lomo-architecture-tests"));
        }
        let tests_only = VerificationPlan::build(&graph, &changed, None, PlanMode::Tests)?;
        ensure!(ids(&tests_only).contains("rust-tests:lomo-architecture-tests"));
        ensure!(!ids(&tests_only).contains("architecture"));
        let scoped = VerificationPlan::build(&graph, &changed, Some("lomo-tui"), PlanMode::Dev)?;
        ensure!(scoped.tasks.iter().any(|task| matches!(
            task.action,
            TaskAction::Architecture {
                scope: ArchitectureScope::Repository
            }
        )));
        Ok(())
    }

    #[test]
    fn android_lint_plans_analysis_inputs_for_every_packaged_product_module() -> Result<()> {
        let plan = plan(&["apps/android/app/res/values/strings.xml"])?;
        ensure!(ids(&plan).contains("android-lint"));
        let analysis = plan
            .tasks
            .iter()
            .find_map(|task| {
                if let TaskAction::AnalysisInput { modules } = &task.action {
                    Some(modules)
                } else {
                    None
                }
            })
            .context("analysis input task")?;
        for module in ["app", "data", "domain", "ui-components"] {
            ensure!(
                analysis.contains(module),
                "lint analysis inputs miss {module}: {analysis:?}"
            );
        }
        ensure!(!analysis.contains("native-bindings") && !analysis.contains("detekt-rules"));
        Ok(())
    }

    #[test]
    fn tui_and_app_iterations_do_not_schedule_native_packaging() -> Result<()> {
        let tui = plan(&["apps/tui/src/view.rs"])?;
        ensure!(ids(&tui).contains("rust-tests:lomo-tui"));
        ensure!(
            !ids(&tui)
                .iter()
                .any(|id| id.starts_with("kotlin") || *id == "bindings")
        );
        let app = plan(&["apps/android/app/src/feature/main/MainViewModel.kt"])?;
        for required in ["kotlin-light", "kotlin-full", "kotlin-tests:app"] {
            ensure!(ids(&app).contains(required));
        }
        ensure!(
            !ids(&app)
                .iter()
                .any(|id| id.starts_with("rust-tests") || id.starts_with("native-pack"))
        );
        Ok(())
    }

    #[test]
    fn a_test_edit_runs_the_owning_suite_without_analyzing_unchanged_product_sources() -> Result<()>
    {
        let test = "apps/android/domain/test/usecase/Search Test.kt";
        let dev = plan(&[test])?;
        let tasks = ids(&dev);
        for required in ["kotlin-tests:domain", "kotlin-test-style", "kotlin-format"] {
            ensure!(tasks.contains(required), "missing {required}");
        }
        for unnecessary in [
            "kotlin-full",
            "kotlin-light",
            "kotlin-analysis-input",
            "bindings",
        ] {
            ensure!(!tasks.contains(unnecessary), "unexpected {unnecessary}");
        }
        for with_source in [
            plan(&[test, "apps/android/domain/src/model/Memo.kt"])?,
            plan(&[test, "quality/detekt/config/domain.yml"])?,
            check_plan(&[test])?,
        ] {
            ensure!(ids(&with_source).contains("kotlin-full"));
        }
        Ok(())
    }

    #[test]
    fn dev_formats_live_changed_kotlin_files_but_policy_changes_and_check_cover_all_roots()
    -> Result<()> {
        let old = "apps/android/app/src/Old.kt";
        let new = "apps/android/app/src/笔记 列表.kt";
        let test = "apps/android/app/test/ListTest.kt";
        let formatting = |plan: &VerificationPlan| -> Result<serde_json::Value> {
            let task = plan
                .tasks
                .iter()
                .find(|task| task.id == "kotlin-format")
                .context("format task")?;
            Ok(serde_json::to_value(&task.action)?)
        };
        let rename = plan_with_removed(&[old, new, test], &[old])?;
        ensure!(formatting(&rename)?.get("files") == Some(&serde_json::json!([new, test])));
        for all in [plan(&[new, ".editorconfig"])?, check_plan(&[new])?] {
            ensure!(formatting(&all)?.get("files").is_none());
        }
        Ok(())
    }

    #[test]
    fn host_tests_require_bindings_only_through_the_declared_dependency_graph() -> Result<()> {
        let graph = graph()?;
        let changes = ChangeInventory {
            paths: BTreeSet::new(),
            removed: BTreeSet::new(),
            complete: true,
        };
        for module in ["domain", "ui-components", "app", "data"] {
            let scoped = VerificationPlan::build(&graph, &changes, Some(module), PlanMode::Tests)?;
            ensure!(ids(&scoped).contains(format!("kotlin-tests:{module}").as_str()));
            ensure!(
                ids(&scoped).contains("bindings") == matches!(module, "data" | "app"),
                "{module}"
            );
        }
        Ok(())
    }

    #[test]
    fn domain_models_expand_reverse_dependencies_and_ffi_expands_consumers() -> Result<()> {
        let domain = plan(&["apps/android/domain/src/model/Memo.kt"])?;
        for required in [
            "kotlin-tests:domain",
            "kotlin-tests:data",
            "kotlin-tests:app",
            "kotlin-tests:ui-components",
        ] {
            ensure!(ids(&domain).contains(required), "missing {required}");
        }
        let native = plan(&["crates/lomo-native/src/session_ffi.rs"])?;
        for required in [
            "bindings",
            "rust-tests:lomo-native",
            "kotlin-tests:data",
            "kotlin-tests:app",
        ] {
            ensure!(ids(&native).contains(required), "missing {required}");
        }
        Ok(())
    }

    #[test]
    fn rust_changes_keep_standard_checks_without_mutation_tasks() -> Result<()> {
        for mode in [PlanMode::Dev, PlanMode::Tests, PlanMode::Check] {
            let planned = VerificationPlan::build(
                &graph()?,
                &ChangeInventory {
                    paths: [PathBuf::from("crates/lomo-store/src/cursor.rs")].into(),
                    removed: BTreeSet::new(),
                    complete: false,
                },
                None,
                mode,
            )?;
            ensure!(ids(&planned).contains("rust-tests:lomo-store"));
            if mode != PlanMode::Tests {
                ensure!(ids(&planned).contains("rust-clippy:lomo-store"));
            }
            ensure!(
                !planned.tasks.iter().any(|task| {
                    task.id.contains("mutants")
                        || task
                            .tools
                            .iter()
                            .any(|tool| format!("{tool:?}") == "Mutants")
                }),
                "standard verification must not require mutation tooling: {:?}",
                ids(&planned)
            );
        }
        Ok(())
    }

    #[test]
    fn golden_vectors_and_deleted_sources_never_become_docs_only() -> Result<()> {
        ensure!(ids(&plan(&["fixtures/sync/v1.json"])?).contains("rust-tests:lomo-sync"));
        ensure!(
            ids(&plan(&["crates/lomo-store/tests/deleted.rs"])?).contains("rust-tests:lomo-store")
        );
        let docs = plan(&["docs/explanation.md"])?;
        ensure!(!ids(&docs).iter().any(|id| *id == "bindings"
            || id.starts_with("kotlin-tests")
            || id.starts_with("rust-tests")));
        ensure!(plan(&["apps/android/new-owner/module.yaml"]).is_err());
        Ok(())
    }

    #[test]
    fn generated_prerequisites_declare_reviewable_outputs() -> Result<()> {
        let app = plan(&["apps/android/app/src/Screen.kt"])?;
        for id in ["bindings", "kotlin-rules", "kotlin-analysis-input"] {
            let task = app
                .tasks
                .iter()
                .find(|task| task.id == id)
                .context("generated task")?;
            ensure!(
                !task.outputs.is_empty(),
                "{id} must declare its generated output"
            );
        }
        Ok(())
    }

    #[test]
    fn the_check_gate_validates_measured_android_profiles() -> Result<()> {
        // The packaging gate validates the measured subset and its receipt after app tests.
        let app = check_plan(&["apps/android/app/src/feature/main/MainViewModel.kt"])?;
        let task = app
            .tasks
            .iter()
            .find(|task| task.id == "baseline-profile")
            .context("baseline profile task")?;
        ensure!(
            task.outputs.contains(&Artifact::BaselineProfile),
            "the measured profile must be a declared output"
        );
        ensure!(
            task.dependencies.contains("kotlin-tests:app"),
            "profile validation follows the app checks"
        );
        ensure!(
            task.inputs
                .iter()
                .any(|path| path == Path::new("apps/android/app")),
            "the measured profiles and receipt are task inputs"
        );
        ensure!(
            task.tools.contains(&RequiredTool::AndroidSdk),
            "profile grammar is owned by SDK profgen"
        );
        let tui = check_plan(&["apps/tui/src/view.rs"])?;
        ensure!(
            !ids(&tui).contains("baseline-profile"),
            "a host-only change must not regenerate the Android profile"
        );
        Ok(())
    }

    #[test]
    fn git_inventory_includes_unstaged_untracked_deleted_and_rename_endpoints() -> Result<()> {
        let root = tempfile::tempdir()?;
        let git = |args: &[&str]| -> Result<()> {
            let output = Command::new("git")
                .current_dir(root.path())
                .args(args)
                .output()?;
            ensure!(
                output.status.success(),
                "{}",
                String::from_utf8_lossy(&output.stderr)
            );
            Ok(())
        };
        git(&["init", "-q"])?;
        let old = "旧 路径.kt";
        std::fs::write(root.path().join(old), "old")?;
        std::fs::write(root.path().join("removed.rs"), "remove")?;
        git(&["add", "."])?;
        git(&[
            "-c",
            "user.name=fixture",
            "-c",
            "user.email=fixture@example.invalid",
            "-c",
            "core.hooksPath=/dev/null",
            "commit",
            "-qm",
            "fixture",
        ])?;
        std::fs::rename(root.path().join(old), root.path().join("新\n路径.kt"))?;
        std::fs::remove_file(root.path().join("removed.rs"))?;
        std::fs::write(root.path().join("untracked.kt"), "new")?;
        let changes = ChangeInventory::read(root.path(), &ChangeSource::Worktree)?;
        for expected in [old, "新\n路径.kt", "removed.rs", "untracked.kt"] {
            ensure!(
                changes.paths.contains(&PathBuf::from(expected)),
                "missing {expected}"
            );
        }
        ensure!(
            changes.removed == BTreeSet::from([PathBuf::from(old), PathBuf::from("removed.rs")]),
            "removed must hold exactly the rename source and the deletion: {:?}",
            changes.removed
        );
        Ok(())
    }

    #[test]
    fn a_renamed_manifest_never_fails_closed_on_its_removed_endpoint() -> Result<()> {
        // A manifest rename reports both endpoints. The source endpoint no longer exists, so it
        // cannot be an unowned *new* module; only the surviving path may be rejected.
        let renamed = plan_with_removed(
            &["app/module.yaml", "apps/android/app/module.yaml"],
            &["app/module.yaml"],
        )?;
        ensure!(
            ids(&renamed).contains("kotlin-tests:app"),
            "the surviving manifest path must still schedule its owner"
        );
        ensure!(
            plan(&["app/module.yaml"]).is_err(),
            "an unowned manifest that still exists must fail closed"
        );
        Ok(())
    }

    struct FakeRunner {
        calls: Mutex<Vec<String>>,
        outcomes: BTreeMap<String, TaskOutcome>,
        missing_output: bool,
        change_inputs: bool,
    }

    impl CommandRunner for FakeRunner {
        fn input_digest(&self, _task: &Task) -> Result<String> {
            let changed = self.change_inputs
                && !self
                    .calls
                    .lock()
                    .map_err(|error| anyhow::anyhow!(error.to_string()))?
                    .is_empty();
            Ok(if changed { "changed" } else { "initial" }.to_owned())
        }
        fn run(&self, task: &Task) -> Result<TaskOutcome> {
            self.calls
                .lock()
                .map_err(|error| anyhow::anyhow!(error.to_string()))?
                .push(task.id.clone());
            Ok(self
                .outcomes
                .get(&task.id)
                .cloned()
                .unwrap_or(TaskOutcome::Success { tests: Some(1) }))
        }
        fn verify_outputs(&self, _task: &Task) -> Result<()> {
            ensure!(!self.missing_output, "declared output missing");
            Ok(())
        }
    }

    fn two_tasks() -> VerificationPlan {
        let task = |id: &str, dependencies: &[&str]| Task {
            id: id.to_owned(),
            action: TaskAction::RustTests {
                package: "fixture".to_owned(),
            },
            dependencies: dependencies
                .iter()
                .map(|value| (*value).to_owned())
                .collect(),
            inputs: BTreeSet::new(),
            outputs: BTreeSet::new(),
            tools: BTreeSet::new(),
            resources: BTreeSet::new(),
            reason: "fixture".to_owned(),
        };
        VerificationPlan {
            scope: None,
            complete_worktree: true,
            excluded_owners: BTreeSet::new(),
            tasks: vec![task("first", &[]), task("second", &["first"])],
        }
    }

    #[test]
    fn failure_cancellation_empty_tests_and_missing_outputs_cannot_pass() -> Result<()> {
        for (outcome, expected) in [
            (
                TaskOutcome::Failure("failed".to_owned()),
                TaskStatus::Failed,
            ),
            (
                TaskOutcome::Cancelled("terminated".to_owned()),
                TaskStatus::Cancelled,
            ),
            (TaskOutcome::Success { tests: Some(0) }, TaskStatus::Failed),
            (TaskOutcome::Success { tests: None }, TaskStatus::Failed),
        ] {
            let runner = FakeRunner {
                calls: Mutex::new(Vec::new()),
                outcomes: BTreeMap::from([("first".to_owned(), outcome)]),
                missing_output: false,
                change_inputs: false,
            };
            let reports = execute(&two_tasks(), &runner)?;
            ensure!(reports.first().context("first report")?.status == expected);
            ensure!(reports.last().context("dependent report")?.status == TaskStatus::NotScheduled);
        }
        let runner = FakeRunner {
            calls: Mutex::new(Vec::new()),
            outcomes: BTreeMap::new(),
            missing_output: true,
            change_inputs: false,
        };
        ensure!(
            execute(&two_tasks(), &runner)?
                .first()
                .context("report")?
                .status
                == TaskStatus::Failed
        );
        Ok(())
    }

    #[test]
    fn successful_prerequisites_run_once_in_order_and_source_changes_invalidate_evidence()
    -> Result<()> {
        let runner = FakeRunner {
            calls: Mutex::new(Vec::new()),
            outcomes: BTreeMap::new(),
            missing_output: false,
            change_inputs: false,
        };
        ensure!(
            execute(&two_tasks(), &runner)?
                .iter()
                .all(|report| report.status == TaskStatus::Passed)
        );
        ensure!(
            *runner
                .calls
                .lock()
                .map_err(|error| anyhow::anyhow!(error.to_string()))?
                == ["first", "second"]
        );
        let runner = FakeRunner {
            calls: Mutex::new(Vec::new()),
            outcomes: BTreeMap::new(),
            missing_output: false,
            change_inputs: true,
        };
        ensure!(
            execute(&two_tasks(), &runner)?
                .first()
                .context("report")?
                .status
                == TaskStatus::Failed
        );
        Ok(())
    }

    /// Both participants must be able to start before either returns.
    struct ParallelRunner {
        pair: [&'static str; 2],
        started: Mutex<BTreeSet<String>>,
        signal: Condvar,
        active: Mutex<BTreeSet<Resource>>,
    }

    impl ParallelRunner {
        fn lock<T>(mutex: &Mutex<T>) -> Result<std::sync::MutexGuard<'_, T>> {
            mutex
                .lock()
                .map_err(|error| anyhow::anyhow!(error.to_string()))
        }
    }

    impl CommandRunner for ParallelRunner {
        fn input_digest(&self, _task: &Task) -> Result<String> {
            Ok("initial".to_owned())
        }

        fn run(&self, task: &Task) -> Result<TaskOutcome> {
            {
                let mut active = Self::lock(&self.active)?;
                ensure!(
                    active.is_disjoint(&task.resources),
                    "shared resource in use by {}",
                    task.id
                );
                active.extend(task.resources.iter().cloned());
            }

            if self.pair.contains(&task.id.as_str()) {
                Self::lock(&self.started)?.insert(task.id.clone());
                self.signal.notify_all();
                let (both, _) = self
                    .signal
                    .wait_timeout_while(
                        Self::lock(&self.started)?,
                        Duration::from_secs(5),
                        |seen| seen.len() < self.pair.len(),
                    )
                    .map_err(|error| anyhow::anyhow!(error.to_string()))?;
                ensure!(
                    both.len() == self.pair.len(),
                    "independent tasks blocked each other: {:?}",
                    self.pair
                );
            }

            Self::lock(&self.active)?.retain(|resource| !task.resources.contains(resource));
            Ok(TaskOutcome::Success { tests: Some(1) })
        }

        fn verify_outputs(&self, _task: &Task) -> Result<()> {
            Ok(())
        }
    }

    fn verify_parallel(plan: &VerificationPlan, pair: [&'static str; 2]) -> Result<()> {
        let runner = ParallelRunner {
            pair,
            started: Mutex::new(BTreeSet::new()),
            signal: Condvar::new(),
            active: Mutex::new(BTreeSet::new()),
        };
        let reports = execute(plan, &runner)?;
        let failures: Vec<_> = reports
            .iter()
            .filter(|report| report.status != TaskStatus::Passed)
            .collect();
        ensure!(failures.is_empty(), "verification stalled: {failures:?}");
        ensure!(
            ParallelRunner::lock(&runner.started)?.len() == pair.len(),
            "expected both {pair:?}"
        );
        Ok(())
    }

    #[test]
    fn tui_frame_budgets_run_after_jvm_work_in_mixed_plans() -> Result<()> {
        let changes = [
            "apps/tui/src/app.rs",
            "apps/android/app/src/MainActivity.kt",
        ];
        for plan in [plan(&changes)?, check_plan(&changes)?] {
            let tests = plan
                .tasks
                .iter()
                .find(|task| task.id == "rust-tests:lomo-tui")
                .context("missing TUI test suite")?;
            for id in [
                "kotlin-full",
                "android-lint",
                "kotlin-format",
                "kotlin-tests:app",
            ] {
                if ids(&plan).contains(id) {
                    ensure!(
                        tests.dependencies.contains(id),
                        "TUI timings can overlap {id}"
                    );
                }
            }
        }
        Ok(())
    }

    #[test]
    fn app_tests_can_finish_while_native_tests_hold_cargo() -> Result<()> {
        verify_parallel(
            &plan(&["crates/lomo-native/src/session_ffi.rs"])?,
            ["rust-tests:lomo-native", "kotlin-tests:app"],
        )
    }

    #[test]
    fn read_only_formatting_does_not_block_test_policy() -> Result<()> {
        let plan = check_plan(&["apps/android/app/src/feature/search/SearchViewModel.kt"])?;
        verify_parallel(&plan, ["kotlin-format", "kotlin-test-style"])
    }

    #[test]
    fn android_lint_and_full_detekt_can_both_read_the_compiled_model() -> Result<()> {
        let plan = check_plan(&["apps/android/app/src/feature/search/SearchViewModel.kt"])?;
        verify_parallel(&plan, ["android-lint", "kotlin-full"])
    }

    #[test]
    fn bdd_runs_on_unexported_storage_changes_and_tui_changes_without_android_setup() -> Result<()>
    {
        for changed in [
            "crates/lomo-store/src/query.rs",
            "apps/tui/src/app.rs",
            "specs/memo/new.feature",
        ] {
            let plan = plan(&[changed])?;
            for id in ["bdd-core", "bdd-tui"] {
                let task = plan
                    .tasks
                    .iter()
                    .find(|t| t.id == id)
                    .context("missing BDD suite")?;
                ensure!(task.dependencies.contains("spec-lock"));
                ensure!(task.inputs.contains(Path::new("specs")));
                ensure!(task.inputs.contains(Path::new("crates/lomo-bdd")));
                ensure!(task.inputs.contains(Path::new("crates/lomo-store")));
                if id == "bdd-tui" {
                    ensure!(task.inputs.contains(Path::new("apps/tui")));
                }
            }
            ensure!(!ids(&plan).contains("rust-tests:lomo-bdd"));
        }
        let app = plan(&["apps/android/app/src/MainActivity.kt"])?;
        ensure!(ids(&app).contains("bdd-core") && !ids(&app).contains("bdd-tui"));
        Ok(())
    }
}
