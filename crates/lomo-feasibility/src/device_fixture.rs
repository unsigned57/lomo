//! Bare Git remote for on-device sync performance sweeps.

use lomo_sync_fixture::SyncFixtureError;
use std::{collections::BTreeMap, path::Path, sync::Arc};

/// Branch the device git leg reads/publishes on — carried by the `git_branch` extra.
pub const GIT_BRANCH: &str = "main";

/// Files actually present on the device remote after publication.
pub struct DeviceGitPublication {
    pub head: String,
    pub files: BTreeMap<String, Arc<[u8]>>,
}

/// Read the staged object database without checking out any device-provided paths.
/// The test corpus and the seeded document both live at the repository root.
///
/// # Errors
/// Rejects a missing, unchanged or unrelated head and unreadable tree entries.
pub fn read_device_git_publication(
    root: &Path,
    seeded_head: &str,
) -> Result<DeviceGitPublication, SyncFixtureError> {
    let git_error = |error: git2::Error| SyncFixtureError::Fixture {
        detail: error.to_string(),
    };
    let repo = git2::Repository::open_bare(root).map_err(git_error)?;
    let commit = repo
        .find_reference(&format!("refs/heads/{GIT_BRANCH}"))
        .and_then(|reference| reference.peel_to_commit())
        .map_err(git_error)?;
    let seed = git2::Oid::from_str(seeded_head).map_err(git_error)?;
    if !repo
        .graph_descendant_of(commit.id(), seed)
        .map_err(git_error)?
    {
        return Err(SyncFixtureError::Fixture {
            detail: "device Git remote did not advance from its seeded revision".to_owned(),
        });
    }
    let tree = commit.tree().map_err(git_error)?;
    let mut files = BTreeMap::new();
    for entry in &tree {
        if entry.kind() == Some(git2::ObjectType::Tree) {
            continue;
        }
        let name = entry.name().map_err(git_error)?;
        let blob = repo.find_blob(entry.id()).map_err(git_error)?;
        files.insert(name.to_owned(), Arc::from(blob.content()));
    }
    Ok(DeviceGitPublication {
        head: commit.id().to_string(),
        files,
    })
}

/// Seeds a real bare `file://` remote with committed content.
///
/// `seed` becomes a working clone whose commits (one per `(path, bytes)` entry, authored by
/// the fixture signature) are pushed to `bare`'s `refs/heads/main`. The pushed tree lands in
/// the app-private files root via `adb push` + `run-as`, and `lomo-git`'s `file` endpoint
/// reads/publishes against it. Returns the pushed head commit id — report evidence that the
/// remote carries real history, not an empty init.
///
/// # Errors
/// Returns [`SyncFixtureError`] when init/commit/push fails or `files` is empty.
pub fn seed_device_git_remote(
    bare: &Path,
    seed: &Path,
    files: &[(&str, &[u8])],
) -> Result<String, SyncFixtureError> {
    use git2::{Repository, RepositoryInitOptions, Signature};

    let err = |detail: String| SyncFixtureError::Fixture { detail };
    if files.is_empty() {
        return Err(err("git remote seed requires at least one file".to_owned()));
    }
    std::fs::create_dir_all(bare).map_err(|error| err(format!("bare parent: {error}")))?;
    let mut bare_opts = RepositoryInitOptions::new();
    bare_opts
        .bare(true)
        .initial_head(GIT_BRANCH)
        .map_err(|error| err(format!("initial branch: {error}")))?;
    Repository::init_opts(bare, &bare_opts).map_err(|error| err(format!("bare init: {error}")))?;
    std::fs::create_dir_all(seed).map_err(|error| err(format!("seed dir: {error}")))?;
    let mut work_opts = RepositoryInitOptions::new();
    work_opts
        .initial_head(GIT_BRANCH)
        .map_err(|error| err(format!("initial branch: {error}")))?;
    let work = Repository::init_opts(seed, &work_opts)
        .map_err(|error| err(format!("seed init: {error}")))?;
    let signature = Signature::now("lomo-perf-fixture", "perf@lomo.fixture")
        .map_err(|error| err(format!("signature: {error}")))?;
    for (index, (relative, bytes)) in files.iter().enumerate() {
        let path = work
            .workdir()
            .ok_or_else(|| err("seed workdir missing".to_owned()))?
            .join(relative);
        if let Some(parent) = path.parent() {
            std::fs::create_dir_all(parent).map_err(|error| err(format!("seed dir: {error}")))?;
        }
        std::fs::write(&path, bytes).map_err(|error| err(format!("seed write: {error}")))?;
        let mut git_index = work
            .index()
            .map_err(|error| err(format!("index: {error}")))?;
        git_index
            .add_path(Path::new(relative))
            .map_err(|error| err(format!("index add: {error}")))?;
        git_index
            .write()
            .map_err(|error| err(format!("index write: {error}")))?;
        let tree_id = git_index
            .write_tree()
            .map_err(|error| err(format!("tree: {error}")))?;
        let tree = work
            .find_tree(tree_id)
            .map_err(|error| err(format!("find tree: {error}")))?;
        let parents = match work.head() {
            Ok(head) => vec![
                head.peel_to_commit()
                    .map_err(|error| err(format!("head peel: {error}")))?,
            ],
            Err(error) if index == 0 && error.code() == git2::ErrorCode::UnbornBranch => Vec::new(),
            Err(error) => return Err(err(format!("read seed history: {error}"))),
        };
        let parent_refs: Vec<&git2::Commit<'_>> = parents.iter().collect();
        work.commit(
            Some("HEAD"),
            &signature,
            &signature,
            &format!("fixture seed {index}"),
            &tree,
            &parent_refs,
        )
        .map_err(|error| err(format!("commit: {error}")))?;
    }
    let head = work
        .head()
        .and_then(|head| head.peel_to_commit())
        .map(|commit| commit.id().to_string())
        .map_err(|error| err(format!("head: {error}")))?;
    let url = bare
        .to_str()
        .ok_or_else(|| err("bare path utf8".to_owned()))?;
    let mut remote = work
        .remote("origin", url)
        .map_err(|error| err(format!("remote: {error}")))?;
    remote
        .push(
            &[format!("refs/heads/{GIT_BRANCH}:refs/heads/{GIT_BRANCH}")],
            None,
        )
        .map_err(|error| err(format!("push: {error}")))?;
    Ok(head)
}
