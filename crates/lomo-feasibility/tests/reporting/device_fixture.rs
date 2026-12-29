//! Read the real bare remote after a push, independently of the sync plan.

#[cfg(test)]
mod tests {
    use anyhow::{Result, ensure};
    use lomo_feasibility::{GIT_BRANCH, read_device_git_publication, seed_device_git_remote};

    #[test]
    fn git_remote_seed_pushes_real_history() -> Result<()> {
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)?
            .as_nanos();
        let root = std::env::temp_dir().join(format!("lomo-git-seed-{nanos}"));
        std::fs::create_dir(&root)?;
        let bare = root.join("remote.git");
        let seed = root.join("seed");
        let head = seed_device_git_remote(
            &bare,
            &seed,
            &[
                ("9000_01_01.md", b"seed\n"),
                ("2026_01_01.md", b"uploaded\n"),
            ],
        )?;
        ensure!(!head.is_empty(), "pushed head id returned");
        let repo = git2::Repository::open(&bare)?;
        let reference = repo.find_reference(&format!("refs/heads/{GIT_BRANCH}"))?;
        ensure!(
            reference.target().map(|oid| oid.to_string()).as_deref() == Some(head.as_str()),
            "bare remote head matches the seeded history"
        );
        let parent = reference.peel_to_commit()?.parent_id(0)?;
        let published = read_device_git_publication(&bare, &parent.to_string())?;
        ensure!(published.head == head);
        ensure!(
            published.files.get("2026_01_01.md").map(AsRef::as_ref)
                == Some(b"uploaded\n".as_slice())
        );
        ensure!(
            read_device_git_publication(&bare, &head).is_err(),
            "unchanged remote accepted"
        );
        drop(reference);
        drop(repo);
        std::fs::remove_dir_all(root)?;
        Ok(())
    }
}
