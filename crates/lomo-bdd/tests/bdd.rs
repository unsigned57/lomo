#![deny(unsafe_code)]

#[cfg(test)]
mod tests {
    use std::{
        fs,
        io::Write as _,
        path::{Path, PathBuf},
        thread,
    };

    use anyhow::{Context, Result, ensure};
    use cucumber::{
        World as _,
        cli::{Empty, Opts},
        event::ScenarioFinished,
        gherkin::{Feature, Rule, Scenario, tagexpr::TagOperation},
        writer::Stats as _,
    };
    use lomo_bdd::{
        driver::{SystemDriver, TargetKind},
        world::BddWorld,
    };

    #[derive(Default)]
    struct Execution {
        scenarios: usize,
        steps: usize,
        failed: bool,
    }

    impl Execution {
        fn merge(&mut self, other: &Self) {
            self.scenarios += other.scenarios;
            self.steps += other.steps;
            self.failed |= other.failed;
        }
    }

    #[test]
    fn bdd_scenarios_pass() -> Result<()> {
        let specs_path = resolve_specs_path();
        let target = TargetKind::from_env()?;
        let raw = match std::env::var("LOMO_BDD_TAGS") {
            Ok(value) => value,
            Err(std::env::VarError::NotPresent) => format!("@{}", target.as_str()),
            Err(error) => return Err(error.into()),
        };
        let tags = raw
            .parse::<TagOperation>()
            .with_context(|| format!("invalid tag filter `{raw}`"))?;
        let result = run_scenarios(&specs_path, target, &tags);
        let cleanup = lomo_bdd::driver::android::shutdown_shared_server();
        let execution = match (result, cleanup) {
            (Err(error), Err(cleanup)) => {
                return Err(error.context(format!("Android cleanup failed: {cleanup:#}")));
            }
            (outcome, Ok(())) => outcome?,
            (Ok(_), Err(error)) => return Err(error),
        };
        if let Some(output) = std::env::var_os("LOMO_BDD_SUMMARY") {
            let summary = serde_json::json!({
                "target": target.as_str(),
                "passed_scenarios": execution.scenarios,
                "passed_steps": execution.steps,
                "failed": execution.failed || execution.scenarios == 0 || execution.steps == 0,
            });
            let mut file = fs::File::create_new(output)?;
            serde_json::to_writer_pretty(&mut file, &summary)?;
            writeln!(file)?;
        }
        ensure!(
            !execution.failed,
            "one or more BDD scenarios failed (passed steps: {})",
            execution.steps
        );
        ensure!(
            execution.steps > 0 && execution.scenarios > 0,
            "zero BDD steps executed for specs `{}` and tags `{raw}`",
            specs_path.display()
        );
        Ok(())
    }

    fn run_scenarios(root: &Path, target: TargetKind, tags: &TagOperation) -> Result<Execution> {
        if root.is_file() {
            return run_feature_path(root, target, tags);
        }
        let mut files = Vec::new();
        collect_feature_files(root, &mut files)?;
        files.sort();
        // Use the same checked file walk for all targets. A device can run one scenario at a time.
        let limit = if target == TargetKind::Android { 1 } else { 4 };
        let workers = thread::available_parallelism()?
            .get()
            .min(limit)
            .min(files.len());
        thread::scope(|scope| {
            let mut handles = Vec::with_capacity(workers);
            for worker in 0..workers {
                let paths = files.iter().skip(worker).step_by(workers);
                handles.push(scope.spawn(move || {
                    let mut total = Execution::default();
                    for path in paths {
                        total.merge(&run_feature_path(path, target, tags)?);
                    }
                    Ok::<_, anyhow::Error>(total)
                }));
            }
            let mut total = Execution::default();
            for handle in handles {
                let result = handle
                    .join()
                    .map_err(|_panic| anyhow::anyhow!("BDD feature worker panicked"))??;
                total.merge(&result);
            }
            Ok(total)
        })
    }

    fn run_feature_path(path: &Path, target: TargetKind, tags: &TagOperation) -> Result<Execution> {
        let runtime = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()?;
        runtime.block_on(async move {
            let runner = BddWorld::cucumber()
                .with_cli(Opts::<_, _, _, Empty> {
                    tags_filter: Some(tags.clone()),
                    ..Opts::default()
                })
                .max_concurrent_scenarios(1)
                .fail_on_skipped()
                .after(move |feature, rule, scenario, event, world| {
                    Box::pin(async move {
                        finish_scenario(target, feature, rule, scenario, event, world);
                    })
                });
            let stats = runner.run(path).await;
            Ok(Execution {
                scenarios: stats.inner_writer().scenarios_stats().passed,
                steps: stats.passed_steps(),
                failed: stats.execution_has_failed() || stats.skipped_steps() > 0,
            })
        })
    }

    fn finish_scenario(
        target: TargetKind,
        feature: &Feature,
        rule: Option<&Rule>,
        scenario: &Scenario,
        event: &ScenarioFinished,
        mut world: Option<&mut BddWorld>,
    ) {
        let reason = match event {
            ScenarioFinished::StepPassed => match world
                .as_deref_mut()
                .context("scenario finished without a world")
                .and_then(BddWorld::driver_mut)
                .and_then(SystemDriver::finish_scenario)
            {
                Ok(()) => return,
                Err(error) => format!("scenario shutdown failed: {error:#}"),
            },
            ScenarioFinished::BeforeHookFailed(_) => "before hook failed".to_owned(),
            ScenarioFinished::StepSkipped => "step skipped".to_owned(),
            ScenarioFinished::StepFailed(_, _, error) => error.to_string(),
        };
        if let Err(error) = capture_failure(target, feature, rule, scenario, &reason, world) {
            let _written: std::io::Result<()> = writeln!(
                std::io::stderr(),
                "lomo-bdd: failed to write diagnostics for `{}`: {error:#}",
                scenario.name
            );
        }
        // Cucumber catches panics from its unit-returning after hook and fails the scenario.
        if matches!(event, ScenarioFinished::StepPassed) {
            panic!("{reason}");
        }
    }

    // Expanded examples can have identical titles. Keep separate evidence even
    // for a failed first step, before a workspace or a world was available.
    fn capture_failure(
        target: TargetKind,
        feature: &Feature,
        rule: Option<&Rule>,
        scenario: &Scenario,
        reason: &str,
        world: Option<&mut BddWorld>,
    ) -> Result<()> {
        let root = std::env::var_os("LOMO_REPORTS_DIR")
            .map_or_else(
                || Path::new(env!("CARGO_MANIFEST_DIR")).join("../../reports"),
                PathBuf::from,
            )
            .join("bdd")
            .join(target.as_str());
        fs::create_dir_all(&root)
            .with_context(|| format!("create BDD diagnostics root {}", root.display()))?;
        let slug: String = scenario
            .name
            .chars()
            .take(48)
            .map(|ch| {
                if ch.is_alphanumeric() {
                    ch.to_ascii_lowercase()
                } else {
                    '_'
                }
            })
            .collect();
        let prefix = format!(
            "case-{}-L{}-{}-",
            std::process::id(),
            scenario.position.line,
            slug.trim_matches('_')
        );
        let dir = tempfile::Builder::new()
            .prefix(&prefix)
            .tempdir_in(&root)?
            .keep();
        let record = serde_json::json!({
            "target": target.as_str(),
            "feature": feature.name,
            "path": feature.path,
            "rule": rule.map(|r| &r.name),
            "scenario": scenario.name,
            "line": scenario.position.line,
            "reason": reason,
        });
        fs::write(
            dir.join("failure.json"),
            serde_json::to_vec_pretty(&record)?,
        )?;
        writeln!(
            std::io::stderr(),
            "lomo-bdd: failure evidence in {}",
            dir.display()
        )?;
        if let Some(world) = world {
            world.dump_diagnostics(&dir)?;
        }
        Ok(())
    }

    fn collect_feature_files(dir: &Path, out: &mut Vec<PathBuf>) -> Result<()> {
        for entry in fs::read_dir(dir)? {
            let entry = entry?;
            let kind = entry.file_type()?;
            let path = entry.path();
            ensure!(
                !kind.is_symlink(),
                "unexpected symlink in specs: {}",
                path.display()
            );
            if kind.is_dir() {
                collect_feature_files(&path, out)?;
            } else if kind.is_file()
                && (path
                    .extension()
                    .is_some_and(|ext| ext.eq_ignore_ascii_case("feature"))
                    || entry.file_name().eq_ignore_ascii_case(".feature"))
            {
                out.push(path);
            }
        }
        Ok(())
    }

    fn resolve_specs_path() -> PathBuf {
        let repo_root = Path::new(env!("CARGO_MANIFEST_DIR")).join("../..");
        match std::env::var_os("LOMO_BDD_FEATURE") {
            Some(custom) if !custom.is_empty() => repo_root.join(custom),
            _ => repo_root.join("specs"),
        }
    }
}
