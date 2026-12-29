//! Read server-owned bytes after the timed cycles. Planned uploads alone are not evidence.

use std::{
    collections::{BTreeMap, BTreeSet},
    path::Path,
    process::Command,
    sync::Arc,
};

use anyhow::{Context, Result, ensure};
use lomo_feasibility::{
    DAV_PASSWORD, DAV_USERNAME, GIT_BRANCH, HttpSyncFixture, S3_ACCESS_KEY_ID, S3_BUCKET,
    S3_REGION, S3_SECRET_ACCESS_KEY, read_device_git_publication,
};
use serde_json::{Value, json};
use sha2::{Digest as _, Sha256};

use super::{
    BENCHMARK_TARGET_PACKAGE, BenchmarkScenario, DeviceRun, GIT_SEED_BODY, GIT_SEED_DOC,
    corpus::CorpusRoot, direct_workspace_root, set_json_field,
};

impl DeviceRun<'_> {
    /// Exercise the production conflict picker with one divergent journal on first takeover.
    /// Keep the unresolved session in a separate grant so it cannot obscure later journeys.
    pub(super) fn measure_conflict_dialog(&mut self, fixture: &HttpSyncFixture) -> Result<Value> {
        let (manifest, _) = self.verified_manifest()?;
        let directory = self
            .corpus_manifest_path()?
            .parent()
            .context("missing corpus root")?;
        let mut expected: BTreeMap<_, _> = manifest
            .files
            .iter()
            .filter(|entry| is_journal(&entry.relative_path))
            .map(|entry| (entry.relative_path.clone(), entry.sha256.clone()))
            .collect();
        let (file, local_sha) = expected.pop_first().context("no dated journal")?;
        let original = std::fs::read_to_string(directory.join(&file))?;
        ensure!(
            lomo_core::hex_encode(&Sha256::digest(original.as_bytes())) == local_sha,
            "local conflict fixture differs from the corpus"
        );
        let local = original
            .lines()
            .nth(1)
            .filter(|line| !line.is_empty())
            .context("empty memo")?;
        let remote = format!("remote-conflict-{local_sha}");
        let changed = original.replacen(local, &remote, 1);
        let remote_sha = lomo_core::hex_encode(&Sha256::digest(changed.as_bytes()));
        let _etag = fixture.webdav_write(&file, changed.as_bytes());
        self.with_isolated_corpus(&CorpusRoot::Conflict, directory, &manifest, |root| {
            let before = self.run_probe(
                "seed_conflict",
                &[
                    ("workspace", root),
                    ("port", &fixture.port().to_string()),
                    ("identity", DAV_USERNAME),
                    ("secret", DAV_PASSWORD),
                ],
                "conflict-before",
            )?;
            let facts = before
                .pointer("/result/facts")
                .context("missing open conflict")?;
            ensure!(
                facts.get("path").and_then(Value::as_str) == Some(file.as_str())
                    && facts.get("localSha256").and_then(Value::as_str) == Some(local_sha.as_str())
                    && facts.get("remoteSha256").and_then(Value::as_str) == Some(&remote_sha)
                    && facts
                        .get("sessionId")
                        .and_then(Value::as_str)
                        .is_some_and(|s| !s.is_empty())
                    && facts
                        .get("conflictRevision")
                        .and_then(Value::as_u64)
                        .is_some(),
                "the open conflict does not match the two staged versions"
            );
            let mut summary = self.measure_method(
                BenchmarkScenario::ConflictDialogShow,
                &[
                    ("conflictFile", &file),
                    ("localWitness", local),
                    ("remoteWitness", &remote),
                ],
                self.report_dir,
            )?;
            let after =
                self.run_probe("inspect_conflict", &[("workspace", root)], "conflict-after")?;
            ensure!(
                after.pointer("/result/facts") == Some(facts),
                "dismissing the dialog changed the conflict"
            );
            fixture.check_health()?;
            let actual: BTreeMap<_, _> = fixture
                .webdav_files()
                .into_iter()
                .map(|(name, body)| (name, lomo_core::hex_encode(&Sha256::digest(body))))
                .collect();
            expected.insert(file, remote_sha);
            ensure!(
                actual == expected,
                "WebDAV documents changed outside the intended first upload"
            );
            set_json_field(
                &mut summary,
                "conflict_verification",
                json!({
                    "before": before, "after": after, "verified_remote_documents": actual.len()
                }),
            );
            Ok(summary)
        })
    }

    pub(super) fn measure_sync_scroll(&mut self, fixture: &HttpSyncFixture) -> Result<Value> {
        let mut summary = self.measure_method(
            BenchmarkScenario::ScrollDuringSync,
            &[
                ("workspaceRoot", &direct_workspace_root()),
                ("fixturePort", &fixture.port().to_string()),
                ("fixtureBucket", S3_BUCKET),
                ("fixtureRegion", S3_REGION),
                ("fixtureIdentity", S3_ACCESS_KEY_ID),
                ("fixtureSecret", S3_SECRET_ACCESS_KEY),
            ],
            self.report_dir,
        )?;
        fixture.check_health()?;
        let files = fixture.s3_files();
        let prefixes: BTreeSet<_> = files
            .keys()
            .filter_map(|path| {
                path.split_once('/')
                    .map(|(name, _)| name)
                    .filter(|name| name.starts_with("scroll-"))
            })
            .collect();
        let iterations = summary
            .get("repeat_iterations")
            .and_then(Value::as_u64)
            .context("missing iteration count for background sync")?;
        ensure!(
            u64::try_from(prefixes.len())? >= iterations,
            "missing per-iteration S3 publications"
        );
        // Include unmeasured compiler warmups. Each invocation must have its own complete tree.
        let mut published = BTreeMap::new();
        for prefix in prefixes {
            let evidence = self.verify_documents(&files, &format!("{prefix}/"))?;
            published.insert(prefix, evidence);
        }
        set_json_field(&mut summary, "remote_verification", json!(published));
        Ok(summary)
    }

    pub(super) fn verify_documents(
        &self,
        documents: &BTreeMap<String, Arc<[u8]>>,
        prefix: &str,
    ) -> Result<Value> {
        let (manifest, digest) = self.verified_manifest()?;
        let mut verified = 0_u64;
        for file in manifest
            .files
            .iter()
            .filter(|file| is_journal(&file.relative_path))
        {
            let path = format!("{prefix}{}", file.relative_path);
            let actual = documents
                .get(&path)
                .with_context(|| format!("missing remote document {path}"))?;
            ensure!(
                lomo_core::hex_encode(&Sha256::digest(actual)) == file.sha256,
                "remote document differs from injected corpus: {path}"
            );
            verified += 1;
        }
        ensure!(verified > 0, "no syncable documents in the corpus");
        Ok(json!({"verified_documents": verified, "corpus_digest": digest}))
    }

    pub(super) fn verify_git_publication(&self, remote: &str, seed: &str) -> Result<Value> {
        // Pull just the remote database and the branch ref. Keep the trusted host-side
        // config and hooks. Never check out remote file names on the host.
        let reference = format!("refs/heads/{GIT_BRANCH}");
        let output = Command::new(self.adb)
            .args([
                "-s",
                self.serial,
                "shell",
                "-T",
                "run-as",
                BENCHMARK_TARGET_PACKAGE,
                "tar",
                "cf",
                "-",
                "-C",
                remote,
                "objects",
                &reference,
            ])
            .output()
            .context("read device Git object database")?;
        ensure!(
            output.status.success(),
            "read device Git remote: {}",
            String::from_utf8_lossy(&output.stderr)
        );
        let bare = self.report_dir.join("sync/git/remote.git");
        import_git_objects(&bare, &reference, &output.stdout)?;
        let observed = read_device_git_publication(&bare, seed)?;
        ensure!(
            observed.files.get(GIT_SEED_DOC).map(AsRef::as_ref) == Some(GIT_SEED_BODY.as_bytes()),
            "device Git publication lost or changed the remote-only document"
        );
        let mut evidence = self.verify_documents(&observed.files, "")?;
        set_json_field(&mut evidence, "published_head", json!(observed.head));
        set_json_field(
            &mut evidence,
            "retained_remote_document",
            json!(GIT_SEED_DOC),
        );
        Ok(evidence)
    }
}

fn is_journal(path: &str) -> bool {
    Path::new(path)
        .extension()
        .is_some_and(|extension| extension.eq_ignore_ascii_case("md"))
}

fn import_git_objects(bare: &Path, reference: &str, bytes: &[u8]) -> Result<()> {
    let mut archive = tar::Archive::new(bytes);
    let mut found = false;
    for entry in archive.entries()? {
        let mut entry = entry?;
        let kind = entry.header().entry_type();
        if kind.is_dir() {
            continue;
        }
        let path = entry.path()?;
        let name = path.to_str().context("non-UTF8 Git object path")?;
        ensure!(
            kind.is_file(),
            "unexpected entry type in device Git remote: {name}"
        );
        if name == reference {
            ensure!(!found, "duplicate Git branch in device remote");
            found = true;
        } else {
            ensure!(git_object_path(name), "unexpected device Git path {name}");
        }
        ensure!(
            entry.unpack_in(bare)?,
            "Git entry escaped the fixture directory"
        );
    }
    ensure!(found, "missing branch {reference} in device Git remote");
    Ok(())
}

// Exclude alternate object stores, symbolic references and repository configuration.
fn git_object_path(name: &str) -> bool {
    let hex =
        |text: &str, size: usize| text.len() == size && text.bytes().all(|c| c.is_ascii_hexdigit());
    match name.split('/').collect::<Vec<_>>().as_slice() {
        ["objects", "pack", file] => file
            .strip_prefix("pack-")
            .and_then(|stem| stem.rsplit_once('.'))
            .is_some_and(|(id, ext)| hex(id, 40) && matches!(ext, "pack" | "idx")),
        ["objects", fanout, rest] => hex(fanout, 2) && hex(rest, 38),
        _ => false,
    }
}
