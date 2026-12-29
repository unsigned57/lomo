use std::{fs, path::Path};

use serde::Deserialize;
use syn::visit::Visit;

use super::{Violation, authority::strip_kotlin_noise, source_files};

const BASELINE_PATH: &str = "fixtures/baselines/legacy-test-ratchet.v1.json";

#[derive(Debug, Deserialize)]
struct LegacyRatchetBaseline {
    schema_version: u32,
    directories: Vec<DirectoryCeiling>,
    #[serde(default)]
    pub_mod_ceilings: Vec<PubModCeiling>,
    #[serde(default)]
    kotlin_test_doubles: Option<KotlinTestDoubleCeiling>,
}

#[derive(Debug, Deserialize)]
struct DirectoryCeiling {
    path: String,
    extension: String,
    max_files: usize,
    max_cases: usize,
}

#[derive(Debug, Deserialize)]
struct PubModCeiling {
    path: String,
    max_pub_mods: usize,
}

#[derive(Debug, Deserialize)]
struct KotlinTestDoubleCeiling {
    roots: Vec<String>,
    max_fake_files: usize,
    max_mockk_files: usize,
}

/// Verifies legacy white-box test directories, `pub mod` exports, and Kotlin `Fake*`/`mockk`
/// test doubles never grow beyond their frozen baseline ceilings.
///
/// Retiring coupled unit tests, privatizing leaked `pub mod`s, removing `Fake*`/`mockk` doubles,
/// and lowering the baseline is encouraged; growing past any ceiling fails closed so new behavior
/// goes into `specs/**/*.feature` and `crates/lomo-bdd`.
///
/// # Errors
/// Returns an error if the baseline JSON or any scanned source file cannot be read or parsed.
pub fn legacy_whitebox_ratchet_violations(root: &Path) -> Result<Vec<Violation>, String> {
    let baseline_file = root.join(BASELINE_PATH);
    let raw =
        fs::read_to_string(&baseline_file).map_err(|error| format!("{BASELINE_PATH}: {error}"))?;
    legacy_whitebox_ratchet_violations_with_baseline(root, &raw)
}

/// Evaluates the ratchet against an explicit baseline JSON payload (used by policy contracts).
///
/// # Errors
/// Returns an error for malformed baseline JSON, unsupported schema versions, or unreadable files.
pub fn legacy_whitebox_ratchet_violations_with_baseline(
    root: &Path,
    baseline_json: &str,
) -> Result<Vec<Violation>, String> {
    let baseline: LegacyRatchetBaseline = serde_json::from_str(baseline_json)
        .map_err(|error| format!("ratchet baseline: {error}"))?;
    if baseline.schema_version != 1 {
        return Err(format!(
            "unsupported legacy ratchet schema_version: {}",
            baseline.schema_version
        ));
    }
    if baseline.directories.is_empty() {
        return Err("legacy ratchet baseline must declare at least one directory".to_owned());
    }

    let mut violations = Vec::new();
    check_directory_ceilings(root, &baseline.directories, &mut violations)?;
    check_pub_mod_ceilings(root, &baseline.pub_mod_ceilings, &mut violations)?;
    if let Some(doubles) = &baseline.kotlin_test_doubles {
        check_kotlin_test_doubles(root, doubles, &mut violations)?;
    }
    Ok(violations)
}

fn check_directory_ceilings(
    root: &Path,
    directories: &[DirectoryCeiling],
    violations: &mut Vec<Violation>,
) -> Result<(), String> {
    for entry in directories {
        let dir = root.join(&entry.path);
        if !dir.is_dir() {
            return Err(format!("legacy ratchet directory missing: {}", entry.path));
        }
        let ext = entry.extension.trim_start_matches('.');
        if !matches!(ext, "rs" | "kt") {
            return Err(format!("invalid legacy ratchet extension: {ext}"));
        }
        let mut file_count = 0_usize;
        let mut case_count = 0_usize;
        for file in source_files(root, &entry.path)? {
            if file.extension().and_then(|value| value.to_str()) != Some(ext) {
                continue;
            }
            file_count += 1;
            let source = fs::read_to_string(&file)
                .map_err(|error| format!("{}: {error}", file.display()))?;
            case_count += if ext == "rs" {
                parse_rust_counts(&source, &file)?.test_cases
            } else {
                count_kotlin_test_cases(&source)
            };
        }
        if file_count > entry.max_files {
            violations.push(Violation::new(
                "legacy-whitebox-ratchet-files",
                &entry.path,
                format!(
                    "file count {file_count} exceeds frozen ceiling {}; add behavior tests in specs/**/*.feature + crates/lomo-bdd instead",
                    entry.max_files
                ),
            ));
        }
        if case_count > entry.max_cases {
            violations.push(Violation::new(
                "legacy-whitebox-ratchet-cases",
                &entry.path,
                format!(
                    "test case count {case_count} exceeds frozen ceiling {}; add behavior tests in specs/**/*.feature + crates/lomo-bdd instead",
                    entry.max_cases
                ),
            ));
        }
    }
    Ok(())
}

fn check_pub_mod_ceilings(
    root: &Path,
    ceilings: &[PubModCeiling],
    violations: &mut Vec<Violation>,
) -> Result<(), String> {
    for entry in ceilings {
        let file = root.join(&entry.path);
        let source =
            fs::read_to_string(&file).map_err(|error| format!("{}: {error}", entry.path))?;
        let pub_mods = parse_rust_counts(&source, &file)?.public_modules;
        if pub_mods > entry.max_pub_mods {
            violations.push(Violation::new(
                "legacy-pub-mod-ratchet",
                &entry.path,
                format!(
                    "pub mod count {pub_mods} exceeds frozen ceiling {}; keep internal modules private instead of widening visibility for white-box tests",
                    entry.max_pub_mods
                ),
            ));
        }
    }
    Ok(())
}

fn check_kotlin_test_doubles(
    root: &Path,
    ceiling: &KotlinTestDoubleCeiling,
    violations: &mut Vec<Violation>,
) -> Result<(), String> {
    let mut fake_files = 0_usize;
    let mut mockk_files = 0_usize;
    for dir in &ceiling.roots {
        if !root.join(dir).is_dir() {
            return Err(format!("kotlin test double ratchet root missing: {dir}"));
        }
        for file in source_files(root, dir)? {
            if file.extension().and_then(|value| value.to_str()) != Some("kt") {
                continue;
            }
            if file
                .file_name()
                .and_then(|name| name.to_str())
                .is_some_and(|name| name.starts_with("Fake"))
            {
                fake_files += 1;
            }
            let source = fs::read_to_string(&file)
                .map_err(|error| format!("{}: {error}", file.display()))?;
            if source.contains("io.mockk") || source.contains("mockk(") || source.contains("mockk<")
            {
                mockk_files += 1;
            }
        }
    }
    if fake_files > ceiling.max_fake_files {
        violations.push(Violation::new(
            "legacy-kotlin-fake-ratchet",
            "apps/android/*/test",
            format!(
                "Fake*.kt count {fake_files} exceeds frozen ceiling {}; prefer black-box specs/**/*.feature over new Fake repositories",
                ceiling.max_fake_files
            ),
        ));
    }
    if mockk_files > ceiling.max_mockk_files {
        violations.push(Violation::new(
            "legacy-kotlin-mockk-ratchet",
            "apps/android/*/test",
            format!(
                "mockk test file count {mockk_files} exceeds frozen ceiling {}; prefer black-box specs/**/*.feature over MockK interaction tests",
                ceiling.max_mockk_files
            ),
        ));
    }
    Ok(())
}

#[derive(Default)]
struct RustCounts {
    test_cases: usize,
    public_modules: usize,
}

impl<'ast> Visit<'ast> for RustCounts {
    fn visit_item_fn(&mut self, function: &'ast syn::ItemFn) {
        if function.attrs.iter().any(|attr| {
            attr.path()
                .segments
                .last()
                .is_some_and(|part| part.ident == "test")
        }) {
            self.test_cases += 1;
        }
        syn::visit::visit_item_fn(self, function);
    }

    fn visit_item_mod(&mut self, module: &'ast syn::ItemMod) {
        if matches!(module.vis, syn::Visibility::Public(_)) {
            self.public_modules += 1;
        }
        syn::visit::visit_item_mod(self, module);
    }
}

fn parse_rust_counts(source: &str, file: &Path) -> Result<RustCounts, String> {
    let syntax = syn::parse_file(source).map_err(|error| format!("{}: {error}", file.display()))?;
    let mut counts = RustCounts::default();
    counts.visit_file(&syntax);
    Ok(counts)
}

fn count_kotlin_test_cases(source: &str) -> usize {
    let code = strip_kotlin_noise(source);
    let annotations = code
        .split('@')
        .skip(1)
        .filter(|tail| {
            let name = tail
                .trim_start()
                .split(|c: char| !c.is_alphanumeric() && !matches!(c, '_' | '.'))
                .next();
            name.is_some_and(|name| name.rsplit('.').next() == Some("Test"))
        })
        .count();
    let declarations = ["test", "context"]
        .into_iter()
        .map(|keyword| {
            code.match_indices(keyword)
                .filter(|&(index, name)| {
                    let (before, call) = code.split_at(index);
                    let (_, after) = call.split_at(name.len());
                    !before.ends_with(|c: char| c.is_alphanumeric() || c == '_')
                        && !before.trim_end().ends_with('.')
                        && after.trim_start().starts_with('(')
                })
                .count()
        })
        .sum::<usize>();
    annotations + declarations
}
