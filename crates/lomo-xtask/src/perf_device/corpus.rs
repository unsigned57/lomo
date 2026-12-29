//! Publish a complete, verified test corpus. Never reset the active root before a push succeeds.

use std::{
    fmt::Write as _,
    fs,
    path::{Path, PathBuf},
    process::Command,
};

use anyhow::{Context, Result, ensure};
use lomo_feasibility::{
    CorpusManifestV1, CorpusMode, GenerateRequest, generate_yearly_device_corpus,
};
use serde_json::{Value, json};

use super::{
    BenchmarkScenario, DEFAULT_WORKSPACE_NAME, DeviceBackend, DeviceRun, direct_workspace_root,
    set_json_field, workspace::ALTERNATE_NAME,
};
use crate::{android::BENCHMARK_TARGET_PACKAGE, util::run};

const SWEEP_WORKSPACE_NAME: &str = "lomo-perf-sweep";

pub(super) enum CorpusRoot {
    Primary,
    Alternate,
    YearlySweep,
    Conflict,
}

impl CorpusRoot {
    fn name(&self, backend: DeviceBackend) -> Result<&'static str> {
        Ok(match self {
            Self::Primary => match backend {
                DeviceBackend::Saf => DEFAULT_WORKSPACE_NAME,
                DeviceBackend::Direct => super::DIRECT_WORKSPACE_NAME,
            },
            Self::Alternate => ALTERNATE_NAME,
            Self::Conflict => {
                ensure!(
                    backend == DeviceBackend::Direct,
                    "conflicts require a private Direct fixture"
                );
                "lomo-perf-conflict"
            }
            Self::YearlySweep => {
                ensure!(
                    backend == DeviceBackend::Direct,
                    "sweep requires the private Direct fixture"
                );
                SWEEP_WORKSPACE_NAME
            }
        })
    }
}

impl DeviceRun<'_> {
    pub(super) fn corpus_manifest_path(&self) -> Result<&Path> {
        self.corpus
            .as_ref()
            .and_then(|c| c.get("manifest"))
            .and_then(Value::as_str)
            .map(Path::new)
            .context("missing injected corpus manifest")
    }

    pub(super) fn verified_manifest(&self) -> Result<(CorpusManifestV1, String)> {
        let corpus = self.corpus.as_ref().context("missing injected corpus")?;
        let path = self.corpus_manifest_path()?;
        let manifest: CorpusManifestV1 = serde_json::from_slice(&fs::read(path)?)?;
        manifest.validate()?;
        let digest = manifest.canonical_digest()?;
        ensure!(
            corpus.get("digest").and_then(Value::as_str) == Some(&digest),
            "injected corpus changed during the measurement"
        );
        Ok((manifest, digest))
    }

    fn corpus_checks(&self, manifest: &CorpusManifestV1) -> Result<PathBuf> {
        let mut sums = String::new();
        for file in &manifest.files {
            ensure!(
                !file.relative_path.contains(['\r', '\n'])
                    && file
                        .relative_path
                        .split('/')
                        .all(|part| !matches!(part, "" | "." | "..")),
                "invalid benchmark file path"
            );
            writeln!(sums, "{}  {}", file.sha256, file.relative_path)?;
        }
        let checks = self.workspace.temp_dir("perf-corpus")?.join("files.sha256");
        fs::write(&checks, sums)?;
        Ok(checks)
    }

    /// Android's flat notes grant deliberately excludes media/. Only a real year-bound
    /// workspace admits a sweep. Keep it separate from document-only sync, even on failure.
    pub(super) fn measure_sweep_scroll(&self) -> Result<Value> {
        let (original, _) = self.verified_manifest()?;
        let directory = self.workspace.corpora_dir().join("device-perf-yearly");
        if directory.exists() {
            fs::remove_dir_all(&directory)?;
        }
        let manifest = generate_yearly_device_corpus(&GenerateRequest {
            seed: original.seed,
            mode: CorpusMode::Device,
            output_dir: directory.clone(),
            fixture_root: self.workspace.root.join("fixtures"),
        })?;
        ensure!(
            manifest.files.len() == original.files.len(),
            "yearly fixture lost files"
        );
        self.with_isolated_corpus(&CorpusRoot::YearlySweep, &directory, &manifest, |root| {
            self.measure_method(
                BenchmarkScenario::ScrollDuringMediaSweep,
                &[("workspaceRoot", root)],
                self.report_dir,
            )
        })
    }

    /// Measure only a declared fixture. Verify its original files and restore the primary
    /// workspace even if activation, the instrumented test or evidence collection fails.
    pub(super) fn with_isolated_corpus(
        &self,
        target: &CorpusRoot,
        directory: &Path,
        manifest: &CorpusManifestV1,
        measure: impl FnOnce(&str) -> Result<Value>,
    ) -> Result<Value> {
        let (label, layout) = match target {
            CorpusRoot::YearlySweep => ("sweep", "yearly"),
            CorpusRoot::Conflict => ("conflict", "flat"),
            CorpusRoot::Alternate | CorpusRoot::Primary => {
                anyhow::bail!("expected an isolated corpus")
            }
        };
        let name = target.name(self.options.backend)?;
        let root = format!("/data/user/0/{BENCHMARK_TARGET_PACKAGE}/files/{name}");
        self.push_corpus(directory, target)?;
        let result = self
            .run_probe(
                "configure",
                &[("location", &root)],
                &format!("{label}-configure"),
            )
            .and_then(|_| measure(&root))
            .and_then(|mut summary| {
                let evidence = self.verify_isolated_files(directory, manifest, &root, layout)?;
                set_json_field(&mut summary, "corpus_verification", evidence);
                Ok(summary)
            });
        let restore = self
            .run_probe(
                "configure",
                &[("location", &direct_workspace_root())],
                &format!("{label}-restore"),
            )
            .and_then(|receipt| {
                // The document-only conflict cycle clears the primary image grant.
                if matches!(target, CorpusRoot::Conflict) {
                    self.bind_corpus_images("conflict-restore-images")?;
                }
                Ok(receipt)
            })
            .with_context(|| format!("restore primary Direct corpus after {label}"));
        match (result, restore) {
            (Ok(mut summary), Ok(_)) => {
                set_json_field(&mut summary, "primary_restored", json!(true));
                Ok(summary)
            }
            (Err(error), Ok(_)) | (Ok(_), Err(error)) => Err(error),
            (Err(error), Err(restore)) => {
                Err(error.context(format!("also failed to restore: {restore:#}")))
            }
        }
    }

    fn verify_isolated_files(
        &self,
        directory: &Path,
        manifest: &CorpusManifestV1,
        root: &str,
        layout: &str,
    ) -> Result<Value> {
        let checks = self.corpus_checks(manifest)?;
        self.with_uploaded_fixture(&checks, "files.sha256", |stage| {
            self.shell(&["chmod", "-R", "a+rX", stage])?;
            self.run_as_script(&format!(
                "cd '{root}' && sha256sum -cs '{stage}/files.sha256'"
            ))
        })
        .context("a measurement changed the injected corpus")?;
        Ok(json!({
            "layout": layout,
            "verified_files": manifest.files.len(),
            "corpus_digest": manifest.canonical_digest()?,
            "manifest": directory.join("corpus-manifest.v1.json"),
            "device_root": root,
        }))
    }

    /// Only allow known fixture roots. Neither CLI nor device text can select a destination.
    pub(super) fn push_corpus(&self, corpus: &Path, target: &CorpusRoot) -> Result<()> {
        let name = target.name(self.options.backend)?;
        let manifest: CorpusManifestV1 =
            serde_json::from_slice(&fs::read(corpus.join("corpus-manifest.v1.json"))?)?;
        manifest.validate()?;
        let checks = self.corpus_checks(&manifest)?;
        self.with_uploaded_fixture(corpus, "payload", |stage| {
            self.push_path(&checks, &format!("{stage}/files.sha256"))?;
            self.shell_script(&format!(
                "chmod -R a+rX '{stage}' && rm '{stage}/payload/corpus-manifest.v1.json'"
            ))?;
            let count = manifest.files.len();
            let publish = |root: &str| {
                format!(
                    r#"set -eu
root='{root}'
test ! -L "$root"
if [ -e "$root" ]; then
  marker="$root/.lomo-benchmark"
  test -d "$root" && test -f "$marker" && test ! -L "$marker" && test "$(cat "$marker")" = lomo-benchmark-v1 || {{
    echo "Refusing to replace an unowned directory: $root" >&2
    exit 1
  }}
fi
work=$(mktemp -d "$(dirname "$root")/.lomo-benchmark.XXXXXX")
cleanup() {{
  if [ -d "$work/previous" ] && [ ! -e "$root" ]; then
    mv -T "$work/previous" "$root" || exit 1
  fi
  rm -rf "$work/next"
  rmdir "$work"
}}
trap cleanup EXIT
cp -R '{stage}/payload' "$work/next"
(
  cd "$work/next"
  test "$(find . -type f | wc -l)" -eq {count}
  sha256sum -cs '{stage}/files.sha256'
  echo lomo-benchmark-v1 > .lomo-benchmark
)
if [ -d "$root" ]; then mv -T "$root" "$work/previous"; fi
mv -T "$work/next" "$root"
rm -rf "$work/previous"
"#
                )
            };
            match self.options.backend {
                DeviceBackend::Saf => {
                    self.shell(&["mkdir", "-p", "/sdcard/Documents"])?;
                    self.shell_script(&publish(&format!("/sdcard/Documents/{name}")))?;
                }
                DeviceBackend::Direct => {
                    self.run_as_script(&publish(&format!(
                        "/data/user/0/{BENCHMARK_TARGET_PACKAGE}/files/{name}"
                    )))?;
                }
            }
            Ok(())
        })
    }

    fn push_path(&self, source: &Path, destination: &str) -> Result<()> {
        let mut push = Command::new(self.adb);
        push.args(["-s", self.serial, "push"])
            .arg(source)
            .arg(destination);
        run(&mut push).with_context(|| format!("push {} to {destination}", source.display()))
    }

    pub(super) fn with_uploaded_fixture<T>(
        &self,
        source: &Path,
        name: &str,
        use_fixture: impl FnOnce(&str) -> Result<T>,
    ) -> Result<T> {
        const PREFIX: &str = "/data/local/tmp/lomo-benchmark.";
        let output = self.shell(&["mktemp", "-d", &format!("{PREFIX}XXXXXX")])?;
        let stage = output.trim();
        ensure!(
            stage.strip_prefix(PREFIX).is_some_and(
                |suffix| suffix.len() == 6 && suffix.bytes().all(|c| c.is_ascii_alphanumeric())
            ),
            "invalid temporary fixture path {stage:?}"
        );
        let result = self
            .push_path(source, &format!("{stage}/{name}"))
            .and_then(|()| use_fixture(stage));
        let cleanup = self.shell(&["rm", "-rf", stage]);
        match (result, cleanup) {
            (Err(error), Err(cleanup)) => {
                Err(error.context(format!("also failed to remove {stage}: {cleanup:#}")))
            }
            (result, Ok(_)) => result,
            (Ok(_), Err(error)) => Err(error.context("remove temporary device fixture")),
        }
    }
}
