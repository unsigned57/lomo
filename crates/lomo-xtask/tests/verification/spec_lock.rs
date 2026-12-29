#[cfg(test)]
mod tests {
    use std::collections::BTreeMap;

    use anyhow::{Context, Result, ensure};
    use lomo_xtask::spec_lock::{SpecViolationKind, check_spec_trees};

    const BASE_FEATURE: &str = "\
@core @memo
Feature: Memo lifecycle

  Background:
    Given an empty workspace

  Scenario: Create and persist a memo
    When I create a memo \"hello lomo\"
    And I reopen the workspace
    Then the memo list shows:
      | hello lomo |
";

    fn tree(entries: &[(&str, &str)]) -> BTreeMap<String, String> {
        entries
            .iter()
            .map(|(path, source)| ((*path).to_owned(), (*source).to_owned()))
            .collect()
    }

    #[test]
    fn adding_new_scenarios_and_formatting_comments_are_allowed() -> Result<()> {
        let base = tree(&[("specs/memo/lifecycle.feature", BASE_FEATURE)]);
        let current = tree(&[
            (
                "specs/memo/lifecycle.feature",
                "\
# Added explanatory comment
@memo @core
Feature: Memo lifecycle

  Background:
    Given an empty workspace

  Scenario: Create and persist a memo
    When I create a memo \"hello lomo\"
    And I reopen the workspace
    Then the memo list shows:
      | hello lomo |

  Scenario: Pin a memo
    When I create a memo \"pinned\"
    And I pin the memo \"pinned\"
    Then the memo \"pinned\" is pinned
",
            ),
            (
                "specs/memo/search.feature",
                "\
@core
Feature: Search
  Scenario: Find matching memo
    Given an empty workspace
    When I create a memo \"rust bdd\"
    And I search for \"bdd\"
    Then the memo \"rust bdd\" is visible
",
            ),
        ]);

        let report = check_spec_trees(&base, &current, false)?;
        ensure!(report.locked_scenarios == 1);
        ensure!(report.current_scenarios == 3);
        ensure!(report.violations.is_empty());
        ensure!(report.added_scenarios.len() == 2);
        ensure!(!report.unlocked);
        Ok(())
    }

    #[test]
    fn modifying_existing_scenario_fails_closed_unless_unlocked() -> Result<()> {
        let base = tree(&[("specs/memo/lifecycle.feature", BASE_FEATURE)]);
        let weakened = tree(&[(
            "specs/memo/lifecycle.feature",
            "\
@core @memo
Feature: Memo lifecycle

  Background:
    Given an empty workspace

  Scenario: Create and persist a memo
    When I create a memo \"hello lomo\"
    Then the memo \"hello lomo\" is visible
",
        )]);

        let err = check_spec_trees(&base, &weakened, false);
        ensure!(err.is_err(), "modifying a locked scenario must fail closed");

        let unlocked = check_spec_trees(&base, &weakened, true)?;
        ensure!(unlocked.unlocked);
        ensure!(unlocked.violations.len() == 1);
        ensure!(
            unlocked
                .violations
                .first()
                .is_some_and(|v| v.kind == SpecViolationKind::Modified)
        );
        Ok(())
    }

    #[test]
    fn deleting_existing_scenario_or_modifying_background_fails_closed() -> Result<()> {
        let base = tree(&[("specs/memo/lifecycle.feature", BASE_FEATURE)]);

        // Deleted scenario.
        let empty = BTreeMap::new();
        let deleted_err = check_spec_trees(&base, &empty, false);
        ensure!(
            deleted_err.is_err(),
            "deleting locked spec must fail closed"
        );
        let deleted_unlocked = check_spec_trees(&base, &empty, true)?;
        ensure!(
            deleted_unlocked
                .violations
                .first()
                .is_some_and(|v| v.kind == SpecViolationKind::Deleted)
        );

        // Modified background weakens every existing scenario under the feature.
        let changed_bg = tree(&[(
            "specs/memo/lifecycle.feature",
            &BASE_FEATURE.replace("Given an empty workspace", "Given a different precondition"),
        )]);
        ensure!(
            check_spec_trees(&base, &changed_bg, false).is_err(),
            "modifying a locked background must fail closed"
        );
        Ok(())
    }

    #[test]
    fn locked_rules_preserve_docstrings_tags_examples_and_only_accept_runnable_scenarios()
    -> Result<()> {
        let path = "specs/restore.feature";
        let source = r#"@core
Feature: Restore
  @memo
  Rule: Drafts
    Background:
      Given an empty workspace
    Scenario Outline: Restore a note
      When I create a multiline memo:
        """
        <body>
        """
      Then the memo "<body>" is visible
      Examples:
        | body |
        | kiwi |
"#;
        let base = tree(&[(path, source)]);
        check_spec_trees(&base, &base, false)?;
        for (before, after) in [
            ("@memo", "@archive"),
            ("kiwi", "kilo"),
            ("        <body>", "        changed <body>"),
            ("an empty workspace", "a populated workspace"),
        ] {
            let current = tree(&[(path, &source.replace(before, after))]);
            ensure!(
                check_spec_trees(&base, &current, false).is_err(),
                "missed {before}"
            );
        }
        let untagged = tree(&[(path, &source.replace("@core", "@other"))]);
        ensure!(check_spec_trees(&BTreeMap::new(), &untagged, false).is_err());
        Ok(())
    }

    #[test]
    fn locked_table_values_retain_escaped_newlines_and_unicode_spaces() -> Result<()> {
        let path = "specs/notes.feature";
        let source = r#"@core
Feature: Notes
  Scenario Outline: Preserve inserted literal characters
    Given an empty workspace
    When I create a memo "start<fragment>end"
    Then the memo list shows:
      | startoneend |
    Examples:
      | fragment |
      | one |
"#;
        let base = tree(&[(path, source)]);
        let padded = source.replace("| one |", "|\tone   |");
        check_spec_trees(&base, &tree(&[(path, &padded)]), false)?;
        for value in ["one\\n", "one\u{a0}", "\\none", "\u{a0}one"] {
            let current = source.replace("| one |", &format!("| {value} |"));
            ensure!(check_spec_trees(&base, &tree(&[(path, &current)]), false).is_err());
            let step = source.replace("| startoneend |", &format!("| {value} |"));
            let step_base = source.replace("startoneend", "one");
            ensure!(
                check_spec_trees(&tree(&[(path, &step_base)]), &tree(&[(path, &step)]), false)
                    .is_err()
            );
        }
        // Cucumber expands placeholders in scenario steps, but leaves the background literal.
        let title = "  Scenario Outline: Preserve inserted literal characters";
        let moved = source
            .replace(title, "  Background:")
            .replace("    Then", &format!("{title}\n    Then"));
        ensure!(check_spec_trees(&base, &tree(&[(path, &moved)]), false).is_err());
        Ok(())
    }

    #[test]
    fn extra_cells_must_not_be_discarded_by_the_parser() -> Result<()> {
        let path = "specs/notes.feature";
        let source = r#"@core
Feature: Text
  Rule: Multiline notes
    Background:
      Given a workspace containing memos:
        | first |
        | hello\|world |
    Scenario Outline: Create a note
      When I create a memo "<text>"
      Then the memo list shows:
        | <text> |
        | last\\ |
      Examples:
        | text |
        # A comment | with pipes |
        | second |"#;
        let base = tree(&[(path, source)]);
        check_spec_trees(&base, &base, false)?;
        for cell in [r"hello\|world", r"last\\", "second"] {
            let extra = source.replace(&format!("{cell} |"), &format!("{cell} | forgotten |"));
            let err = check_spec_trees(&BTreeMap::new(), &tree(&[(path, &extra)]), false)
                .err()
                .context("accepted discarded table cell")?;
            ensure!(err.to_string().contains("table"), "{err:#}");
        }
        Ok(())
    }

    #[test]
    fn an_empty_feature_or_outline_cannot_silently_skip_all_its_examples() {
        let path = "specs/notes.feature";
        let header = "@core\nFeature: Notes\n";
        let outline = "  Scenario Outline: Add a note\n    When I create a memo \"<body>\"\n";
        for source in [
            header.to_owned(),
            format!("{header}{outline}"),
            format!("{header}{outline}    Examples:\n      | body |\n"),
            format!("{header}{outline}    Examples:\n      | body | body |\n      | one | two |\n"),
        ] {
            let incoming = tree(&[(path, &source)]);
            assert!(
                check_spec_trees(&BTreeMap::new(), &incoming, false).is_err(),
                "accepted {source}"
            );
        }
    }

    #[test]
    fn comparison_uses_the_pushed_tree_and_rejects_missing_bases_and_ratchet_relaxation()
    -> Result<()> {
        use lomo_xtask::spec_lock::{check_commit, check_workspace};
        use std::{fs, process::Command};

        let dir = tempfile::tempdir()?;
        let root = dir.path();
        let git = |args: &[&str]| -> Result<()> {
            let output = Command::new("git")
                .current_dir(root)
                .args([
                    "-c",
                    "user.email=tests@example.invalid",
                    "-c",
                    "user.name=Test",
                    "-c",
                    "commit.gpgsign=false",
                ])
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
        fs::create_dir_all(root.join("specs"))?;
        fs::create_dir_all(root.join("fixtures/baselines"))?;
        fs::create_dir(root.join("specs/memo"))?;
        let feature = root.join("specs/memo/notes.feature");
        let ceiling = root.join("fixtures/baselines/legacy-test-ratchet.v1.json");
        let initial = r#"{"schema_version":1,"directories":[{"path":"apps/tui/tests","extension":"rs","max_files":3,"max_cases":7}]}"#;
        fs::write(&feature, BASE_FEATURE)?;
        // Cucumber accepts case variants and hidden filenames when scanning a directory.
        let variants = ["mixed.Feature", "capital.FEATURE", ".feature"]
            .map(|name| root.join("specs").join(name));
        for spec in &variants {
            fs::write(spec, BASE_FEATURE)?;
        }
        fs::write(&ceiling, initial)?;
        git(&["add", "."])?;
        git(&["commit", "-qm", "base"])?;
        ensure!(check_workspace(root, "missing-ref", false).is_err());
        let initial_lock = check_workspace(root, "HEAD", false)?;
        ensure!(initial_lock.locked_scenarios == 4 && initial_lock.current_scenarios == 4);
        for spec in &variants {
            fs::write(spec, BASE_FEATURE.replace("hello lomo", "modified"))?;
            ensure!(check_workspace(root, "HEAD", false).is_err());
            fs::write(spec, BASE_FEATURE)?;
        }
        fs::write(&ceiling, initial.replace(":7", ":8"))?;
        ensure!(check_workspace(root, "HEAD", false).is_err());
        fs::write(&ceiling, initial.replace(":7", ":6"))?;
        check_workspace(root, "HEAD", false)?;
        fs::write(&feature, BASE_FEATURE.replace("hello lomo", "changed"))?;
        #[cfg(unix)]
        {
            // A second filename containing a literal backslash must not mask the nested spec.
            let other = root.join(r"specs/memo\notes.feature");
            fs::write(&other, BASE_FEATURE)?;
            ensure!(check_workspace(root, "HEAD", false).is_err());
            fs::remove_file(other)?;
        }
        git(&["commit", "-qam", "weakened"])?;
        fs::write(&feature, BASE_FEATURE)?;
        check_workspace(root, "HEAD^", false)?;
        let rejection = check_commit(root, "HEAD^", "HEAD", false)
            .err()
            .ok_or_else(|| anyhow::anyhow!("accepted a modified committed step"))?;
        ensure!(rejection.to_string().contains("Create and persist a memo"));
        Ok(())
    }
}
