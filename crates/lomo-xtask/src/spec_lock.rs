//! AST-based Spec-Lock for `specs/**/*.feature`.
//!
//! New `.feature` files and new `Scenario` / `Scenario Outline` entries are allowed freely.
//! Modifying or deleting any existing locked scenario fails closed unless explicitly unlocked via
//! `--allow-spec-change` or `LOMO_ALLOW_SPEC_CHANGE=1` after explicit user authorization.

use std::{
    collections::{BTreeMap, BTreeSet},
    fs,
    path::{Path, PathBuf},
    process::Command,
};

use anyhow::{Context, Result, bail, ensure};
use gherkin::{Examples, Feature, GherkinEnv, Scenario, Step};
use serde::Serialize;
use serde_json::Value;

/// Canonical directory containing all Gherkin behavior specifications.
pub const SPECS_DIR: &str = "specs";

/// Environment variable that explicitly unlocks modifying/deleting existing scenarios.
pub const ALLOW_SPEC_CHANGE_ENV: &str = "LOMO_ALLOW_SPEC_CHANGE";

#[derive(Clone, Debug, Eq, PartialEq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum SpecViolationKind {
    Deleted,
    Modified,
}

#[derive(Clone, Debug, Eq, PartialEq, Serialize)]
pub struct SpecLockViolation {
    pub kind: SpecViolationKind,
    pub path: String,
    pub scenario: String,
    pub detail: String,
}

#[derive(Clone, Debug, Eq, PartialEq, Serialize)]
pub struct SpecLockReport {
    pub base_ref: String,
    pub locked_scenarios: usize,
    pub current_scenarios: usize,
    pub added_scenarios: Vec<String>,
    pub violations: Vec<SpecLockViolation>,
    pub unlocked: bool,
}

#[derive(Clone, Debug, Eq, Ord, PartialEq, PartialOrd)]
struct ScenarioKey {
    path: String,
    rule: Option<String>,
    name: String,
}

impl ScenarioKey {
    fn display_label(&self) -> String {
        self.rule.as_ref().map_or_else(
            || format!("{} :: {}", self.path, self.name),
            |rule| format!("{} :: {rule} :: {}", self.path, self.name),
        )
    }
}

#[derive(Clone, Debug, Eq, PartialEq)]
struct CanonicalStep {
    keyword: String,
    ty: gherkin::StepType,
    value: String,
    docstring: Option<String>,
    table: Option<Vec<Vec<String>>>,
}

#[derive(Clone, Debug, Eq, PartialEq)]
struct CanonicalExamples {
    tags: BTreeSet<String>,
    rows: Vec<Vec<String>>,
}

#[derive(Clone, Debug, Eq, PartialEq)]
struct CanonicalScenario {
    tags: BTreeSet<String>,
    background: Vec<CanonicalStep>,
    steps: Vec<CanonicalStep>,
    examples: Vec<CanonicalExamples>,
}

/// Returns whether the environment explicitly opts in to spec changes.
#[must_use]
pub fn env_allows_spec_change() -> bool {
    std::env::var(ALLOW_SPEC_CHANGE_ENV).is_ok_and(|value| value == "1")
}

/// Verifies `specs/**/*.feature` in the live workspace against `base_ref` (typically `HEAD`).
///
/// # Errors
/// Fails closed if any `.feature` fails to parse or if any existing locked scenario was modified
/// or deleted without `allow_spec_change`.
pub fn check_workspace(
    root: &Path,
    base_ref: &str,
    allow_spec_change: bool,
) -> Result<SpecLockReport> {
    let base_files = load_git_specs(root, base_ref)?;
    let current_files = load_disk_specs(root)?;
    compare(
        root,
        base_ref,
        &base_files,
        &current_files,
        None,
        allow_spec_change,
    )
}

/// Check the actual commit being pushed. Unstaged repairs must not mask changes in that commit.
///
/// # Errors
/// Returns an error for a missing Git object, an unreadable spec or a weakened contract.
pub fn check_commit(
    root: &Path,
    base_ref: &str,
    head: &str,
    allow_spec_change: bool,
) -> Result<SpecLockReport> {
    let base_files = load_git_specs(root, base_ref)?;
    let current_files = load_git_specs(root, head)?;
    compare(
        root,
        base_ref,
        &base_files,
        &current_files,
        Some(head),
        allow_spec_change,
    )
}

fn compare(
    root: &Path,
    base_ref: &str,
    base_files: &BTreeMap<String, String>,
    current_files: &BTreeMap<String, String>,
    head: Option<&str>,
    allow_spec_change: bool,
) -> Result<SpecLockReport> {
    let mut report = check_spec_trees(base_files, current_files, allow_spec_change)?;
    base_ref.clone_into(&mut report.base_ref);
    check_ratchet(root, base_ref, head)?;
    Ok(report)
}

const RATCHET_PATH: &str = "fixtures/baselines/legacy-test-ratchet.v1.json";

fn check_ratchet(root: &Path, base_ref: &str, head: Option<&str>) -> Result<()> {
    let list = Command::new("git")
        .current_dir(root)
        .args(["ls-tree", "--name-only", base_ref, "--", RATCHET_PATH])
        .output()?;
    ensure!(
        list.status.success(),
        "cannot inspect legacy test baseline at {base_ref}"
    );
    if list.stdout.is_empty() {
        // The first introduction of the baseline has no predecessor.
        return Ok(());
    }
    let read = |revision: &str| -> Result<Value> {
        let raw = Command::new("git")
            .current_dir(root)
            .args(["show", &format!("{revision}:{RATCHET_PATH}")])
            .output()?;
        ensure!(raw.status.success(), "missing {RATCHET_PATH} at {revision}");
        serde_json::from_slice(&raw.stdout).context("parse committed legacy test baseline")
    };
    let base = read(base_ref)?;
    let current = match head {
        Some(revision) => read(revision)?,
        None => serde_json::from_slice(
            &fs::read(root.join(RATCHET_PATH)).context("missing legacy test baseline")?,
        )?,
    };
    for section in ["directories", "pub_mod_ceilings"] {
        let Some(previous) = base.get(section).and_then(Value::as_array) else {
            continue;
        };
        let entries = current
            .get(section)
            .and_then(Value::as_array)
            .with_context(|| format!("missing ratchet {section}"))?;
        for row in previous {
            let path = row
                .get("path")
                .and_then(Value::as_str)
                .context("ratchet path")?;
            let mut matches = entries
                .iter()
                .filter(|entry| entry.get("path").and_then(Value::as_str) == Some(path));
            let updated = matches
                .next()
                .with_context(|| format!("removed legacy ratchet for {path}"))?;
            ensure!(matches.next().is_none(), "duplicate ratchet for {path}");
            ensure!(
                row.get("extension") == updated.get("extension"),
                "changed legacy ratchet extension at {path}"
            );
            check_ceilings(path, row, updated)?;
        }
    }
    if let Some(previous) = base.get("kotlin_test_doubles") {
        let updated = current
            .get("kotlin_test_doubles")
            .context("missing Kotlin test double ratchet")?;
        check_ceilings("Kotlin test doubles", previous, updated)?;
        for root in previous
            .get("roots")
            .and_then(Value::as_array)
            .context("ratchet Kotlin roots")?
        {
            ensure!(
                updated
                    .get("roots")
                    .and_then(Value::as_array)
                    .is_some_and(|roots| roots.contains(root)),
                "removed Kotlin test double ratchet for {root}"
            );
        }
    }
    Ok(())
}

fn check_ceilings(path: &str, previous: &Value, updated: &Value) -> Result<()> {
    for (name, old) in previous.as_object().context("ratchet entry")? {
        if name.starts_with("max_") {
            let limit = old.as_u64().context("invalid ratchet ceiling")?;
            ensure!(
                updated
                    .get(name)
                    .and_then(Value::as_u64)
                    .is_some_and(|n| n <= limit),
                "legacy test ratchet {path} {name} cannot exceed {limit}"
            );
        }
    }
    Ok(())
}

/// Compares two in-memory maps of `<relative-path> -> <feature-source>`.
///
/// # Errors
/// Fails closed on malformed Gherkin syntax, duplicate scenario keys within a file, or modified
/// / deleted locked scenarios when `allow_spec_change` is false.
pub fn check_spec_trees(
    base_files: &BTreeMap<String, String>,
    current_files: &BTreeMap<String, String>,
    allow_spec_change: bool,
) -> Result<SpecLockReport> {
    let base_scenarios = parse_tree(base_files, "base")?;
    let current_scenarios = parse_tree(current_files, "current")?;

    let mut added_scenarios = Vec::new();
    for key in current_scenarios.keys() {
        if !base_scenarios.contains_key(key) {
            added_scenarios.push(key.display_label());
        }
    }

    let mut violations = Vec::new();
    for (key, expected) in &base_scenarios {
        match current_scenarios.get(key) {
            None => violations.push(SpecLockViolation {
                kind: SpecViolationKind::Deleted,
                path: key.path.clone(),
                scenario: key.display_label(),
                detail: "existing locked scenario was deleted or renamed".to_owned(),
            }),
            Some(actual) if actual != expected => {
                let mut reasons = Vec::new();
                if actual.tags != expected.tags {
                    reasons.push("tags changed");
                }
                if actual.background != expected.background || actual.steps != expected.steps {
                    reasons.push("steps or background changed");
                }
                if actual.examples != expected.examples {
                    reasons.push("examples table changed");
                }
                violations.push(SpecLockViolation {
                    kind: SpecViolationKind::Modified,
                    path: key.path.clone(),
                    scenario: key.display_label(),
                    detail: format!("existing locked scenario modified ({})", reasons.join(", ")),
                });
            }
            Some(_) => {}
        }
    }

    let unlocked = allow_spec_change && !violations.is_empty();
    let report = SpecLockReport {
        base_ref: "in-memory".to_owned(),
        locked_scenarios: base_scenarios.len(),
        current_scenarios: current_scenarios.len(),
        added_scenarios,
        violations,
        unlocked,
    };

    if !report.violations.is_empty() && !allow_spec_change {
        let summary = report
            .violations
            .iter()
            .map(|v| format!("  - [{:?}] {}: {}", v.kind, v.scenario, v.detail))
            .collect::<Vec<_>>()
            .join("\n");
        bail!(
            "Spec-Lock rejected unauthorized changes to existing behavior specs:\n{summary}\n\
             Existing scenarios under `{SPECS_DIR}/` are immutable during refactors. \
             Only pass `--allow-spec-change` (or `{ALLOW_SPEC_CHANGE_ENV}=1`) after explicit user approval."
        );
    }

    Ok(report)
}

fn parse_tree(
    files: &BTreeMap<String, String>,
    label: &str,
) -> Result<BTreeMap<ScenarioKey, CanonicalScenario>> {
    let mut scenarios = BTreeMap::new();
    for (path, source) in files {
        let feature = Feature::parse(source, GherkinEnv::default())
            .with_context(|| format!("failed to parse {label} Gherkin spec `{path}`"))?;
        check_table_widths(path, source, &feature)?;
        let previous_count = scenarios.len();
        collect_feature_scenarios(path, &feature, &mut scenarios)?;
        ensure!(
            scenarios.len() > previous_count,
            "spec `{path}` contains no scenarios"
        );
    }
    Ok(scenarios)
}

// The parser truncates wider rows to the first row's width. Compare only parsed table
// spans, counting both cell boundaries and literal pipes retained after unescaping.
fn check_table_widths(path: &str, source: &str, feature: &Feature) -> Result<()> {
    let backgrounds = feature.background.iter().chain(
        feature
            .rules
            .iter()
            .filter_map(|rule| rule.background.as_ref()),
    );
    let scenarios = feature
        .scenarios
        .iter()
        .chain(feature.rules.iter().flat_map(|rule| &rule.scenarios));
    let steps = backgrounds
        .flat_map(|bg| &bg.steps)
        .chain(scenarios.clone().flat_map(|scenario| &scenario.steps));
    let examples = scenarios
        .flat_map(|scenario| &scenario.examples)
        .filter_map(|example| example.table.as_ref());
    for table in steps.filter_map(Step::table).chain(examples) {
        // Feature::parse adds a missing final newline.
        let span = source
            .get(table.span.start..table.span.end.min(source.len()))
            .context("invalid table span")?;
        let mut lines = span
            .lines()
            .filter(|line| line.trim_start().starts_with('|'));
        for row in &table.rows {
            let line = lines.next().context("missing source table row")?;
            let literals = row
                .iter()
                .map(|cell| cell.matches('|').count())
                .sum::<usize>();
            ensure!(
                line.matches('|').count() == row.len() + 1 + literals,
                "unexpected extra cells in `{path}` table at line {}",
                table.position.line
            );
        }
        ensure!(lines.next().is_none(), "unparsed table row in `{path}`");
    }
    Ok(())
}

fn collect_feature_scenarios(
    path: &str,
    feature: &Feature,
    out: &mut BTreeMap<ScenarioKey, CanonicalScenario>,
) -> Result<()> {
    let feature_tags: BTreeSet<String> = feature.tags.iter().cloned().collect();
    let feature_bg: Vec<CanonicalStep> = feature
        .background
        .as_ref()
        .map_or_else(Vec::new, |bg| bg.steps.iter().map(canonical_step).collect());

    for scenario in &feature.scenarios {
        insert_scenario(path, None, &feature_tags, &feature_bg, scenario, out)?;
    }
    for rule in &feature.rules {
        let mut rule_tags = feature_tags.clone();
        rule_tags.extend(rule.tags.iter().cloned());
        let mut combined_bg = feature_bg.clone();
        if let Some(bg) = &rule.background {
            combined_bg.extend(bg.steps.iter().map(canonical_step));
        }
        for scenario in &rule.scenarios {
            insert_scenario(
                path,
                Some(rule.name.trim().to_owned()),
                &rule_tags,
                &combined_bg,
                scenario,
                out,
            )?;
        }
    }
    Ok(())
}

fn insert_scenario(
    path: &str,
    rule: Option<String>,
    inherited_tags: &BTreeSet<String>,
    background_steps: &[CanonicalStep],
    scenario: &Scenario,
    out: &mut BTreeMap<ScenarioKey, CanonicalScenario>,
) -> Result<()> {
    let name = scenario.name.trim().to_owned();
    ensure!(
        !name.is_empty(),
        "spec `{path}` contains an unnamed Scenario"
    );
    let key = ScenarioKey {
        path: path.to_owned(),
        rule,
        name,
    };
    let mut tags = inherited_tags.clone();
    tags.extend(scenario.tags.iter().cloned());
    ensure!(
        !scenario.steps.is_empty(),
        "empty scenario `{}` in `{path}`",
        key.name
    );
    ensure!(
        tags.iter()
            .any(|tag| matches!(tag.as_str(), "core" | "tui" | "android"))
            || (!scenario.examples.is_empty()
                && scenario.examples.iter().all(|ex| ex
                    .tags
                    .iter()
                    .any(|tag| matches!(tag.as_str(), "core" | "tui" | "android")))),
        "scenario `{}` in `{path}` has no executable target tag",
        key.name
    );
    let outline = matches!(
        scenario.keyword.trim(),
        "Scenario Outline" | "Scenario Template"
    );
    ensure!(
        !outline || !scenario.examples.is_empty(),
        "outline `{}` in `{path}` needs examples",
        key.name
    );
    for examples in &scenario.examples {
        let table = examples.table.as_ref().with_context(|| {
            format!(
                "scenario `{}` in `{path}` has an empty examples block",
                key.name
            )
        })?;
        let [header, rows @ ..] = table.rows.as_slice() else {
            bail!("empty examples table in `{path}`");
        };
        let columns: BTreeSet<_> = header.iter().map(|cell| cell.trim()).collect();
        ensure!(
            !rows.is_empty()
                && !columns.is_empty()
                && !columns.contains("")
                && columns.len() == header.len()
                && rows.iter().all(|row| row.len() == header.len()),
            "scenario `{}` in `{path}` needs distinct named columns and complete examples",
            key.name
        );
    }
    // Cucumber expands Examples only in the scenario body, never in the background.
    let steps = scenario.steps.iter().map(canonical_step).collect();
    let examples = scenario.examples.iter().map(canonical_examples).collect();
    ensure!(
        out.insert(
            key.clone(),
            CanonicalScenario {
                tags,
                background: background_steps.to_vec(),
                steps,
                examples,
            }
        )
        .is_none(),
        "duplicate scenario `{}` in `{path}`",
        key.display_label()
    );
    Ok(())
}

fn canonical_step(step: &Step) -> CanonicalStep {
    CanonicalStep {
        keyword: step.keyword.clone(),
        ty: step.ty,
        value: step.value.clone(),
        docstring: step.docstring.clone(),
        // Gherkin already removes column padding. Escaped newlines and nonbreaking
        // spaces are significant in both data tables and example substitutions.
        table: step.table.as_ref().map(|table| table.rows.clone()),
    }
}

fn canonical_examples(examples: &Examples) -> CanonicalExamples {
    CanonicalExamples {
        tags: examples.tags.iter().cloned().collect(),
        rows: examples
            .table
            .as_ref()
            .map_or_else(Vec::new, |table| table.rows.clone()),
    }
}

// Match Cucumber's case-insensitive *.feature glob on disk and in Git, including dotfiles.
pub(crate) fn is_feature_path(path: &Path) -> bool {
    path.extension()
        .is_some_and(|ext| ext.eq_ignore_ascii_case("feature"))
        || path
            .file_name()
            .is_some_and(|name| name.eq_ignore_ascii_case(".feature"))
}

fn load_git_specs(root: &Path, base_ref: &str) -> Result<BTreeMap<String, String>> {
    ensure!(
        !base_ref.is_empty() && !base_ref.starts_with('-'),
        "invalid Spec-Lock base"
    );
    let verify = Command::new("git")
        .current_dir(root)
        .args([
            "rev-parse",
            "--verify",
            "--end-of-options",
            &format!("{base_ref}^{{commit}}"),
        ])
        .output()
        .context("invoke git rev-parse for Spec-Lock")?;
    ensure!(
        verify.status.success(),
        "cannot resolve Spec-Lock base `{base_ref}`: {}",
        String::from_utf8_lossy(&verify.stderr)
    );
    let list = Command::new("git")
        .current_dir(root)
        .args([
            "ls-tree",
            "-r",
            "--name-only",
            "-z",
            base_ref,
            "--",
            SPECS_DIR,
        ])
        .output()
        .context("invoke git ls-tree for Spec-Lock")?;
    ensure!(
        list.status.success(),
        "git ls-tree failed for `{base_ref}`: {}",
        String::from_utf8_lossy(&list.stderr)
    );
    let raw = String::from_utf8(list.stdout).context("git ls-tree paths must be UTF-8")?;
    let mut files = BTreeMap::new();
    for path in raw.split_terminator('\0') {
        if !is_feature_path(Path::new(path)) {
            continue;
        }
        let spec_object = format!("{base_ref}:{path}");
        let show = Command::new("git")
            .current_dir(root)
            .args(["show", &spec_object])
            .output()
            .with_context(|| format!("invoke git show `{spec_object}`"))?;
        ensure!(
            show.status.success(),
            "git show `{spec_object}` failed: {}",
            String::from_utf8_lossy(&show.stderr)
        );
        let content = String::from_utf8(show.stdout)
            .with_context(|| format!("locked spec `{spec_object}` must be UTF-8"))?;
        files.insert(path.to_owned(), content);
    }
    Ok(files)
}

fn load_disk_specs(root: &Path) -> Result<BTreeMap<String, String>> {
    let specs_root = root.join(SPECS_DIR);
    if !specs_root.try_exists()? {
        return Ok(BTreeMap::new());
    }
    ensure!(!specs_root.is_symlink(), "spec root must not be a symlink");
    let mut files = BTreeMap::new();
    collect_disk_specs(root, &specs_root, &mut files)?;
    Ok(files)
}

fn collect_disk_specs(root: &Path, dir: &Path, out: &mut BTreeMap<String, String>) -> Result<()> {
    let mut entries: Vec<PathBuf> = fs::read_dir(dir)
        .with_context(|| format!("read spec directory {}", dir.display()))?
        .map(|entry| Ok(entry?.path()))
        .collect::<Result<_>>()?;
    entries.sort();
    for path in entries {
        let meta = fs::symlink_metadata(&path)
            .with_context(|| format!("stat spec path {}", path.display()))?;
        ensure!(
            !meta.file_type().is_symlink(),
            "spec path must not be a symlink: {}",
            path.display()
        );
        if meta.is_dir() {
            collect_disk_specs(root, &path, out)?;
        } else if meta.is_file() && is_feature_path(&path) {
            // Join actual path components in Git's spelling. On Unix '\' is a literal
            // character, so replacing every backslash can hide a changed nested feature.
            let relative = path
                .strip_prefix(root)
                .context("spec file outside repository")?
                .iter()
                .map(|part| part.to_str().context("spec paths must be UTF-8"))
                .collect::<Result<Vec<_>>>()?
                .join("/");
            let content =
                fs::read_to_string(&path).with_context(|| format!("read spec `{relative}`"))?;
            ensure!(
                out.insert(relative, content).is_none(),
                "duplicate spec path: {}",
                path.display()
            );
        }
    }
    Ok(())
}
