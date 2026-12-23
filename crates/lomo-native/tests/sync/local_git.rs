use crate::result_success::ResultTestExt;
use git2::{Repository, RepositoryInitOptions};
use lomo_native::SyncBackendConfigDto;
use std::path::Path;

pub struct LocalGit {
    pub repository: Repository,
    pub config: SyncBackendConfigDto,
    _directory: tempfile::TempDir,
}

impl LocalGit {
    pub fn new(dataset: &str) -> Self {
        let directory = tempfile::tempdir().test_ok("temporary Git directory");
        let path = directory.path().join("remote.git");
        let mut options = RepositoryInitOptions::new();
        options
            .bare(true)
            .initial_head("main")
            .test_ok("initial branch");
        let repository = Repository::init_opts(&path, &options).test_ok("open bare repository");
        let config = SyncBackendConfigDto {
            backend_kind: "git".to_owned(),
            endpoint_url: path.display().to_string(),
            git_branch: "main".to_owned(),
            git_author_name: "Lomo".to_owned(),
            git_author_email: "git@lomo.local".to_owned(),
            remote_dataset_id: dataset.to_owned(),
            ..SyncBackendConfigDto::default()
        };
        Self {
            repository,
            config,
            _directory: directory,
        }
    }

    pub fn file(&self, path: &str) -> Vec<u8> {
        let tree = self
            .repository
            .head()
            .test_ok("remote head")
            .peel_to_tree()
            .test_ok("published tree");
        let entry = tree.get_path(Path::new(path)).test_ok("remote file");
        self.repository
            .find_blob(entry.id())
            .test_ok("remote content")
            .content()
            .to_vec()
    }
}
