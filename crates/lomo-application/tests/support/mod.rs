use std::{
    error::Error,
    fs,
    path::{Path, PathBuf},
    sync::Arc,
};

use lomo_application::{WorkspaceSession, WorkspaceSessionConfig};
use lomo_core::{CapabilityToken, PlatformActionExecutor};
use lomo_platform_fs::FsPlatformActionExecutor;
use lomo_workspace::{WorkspaceGenerationId, WorkspaceRootId};
use tempfile::TempDir;

/// A fresh direct workspace with durable state outside the user-visible notes directory.
/// The session drops first so pending writes finish before directory cleanup.
pub struct TestWorkspace<E = FsPlatformActionExecutor> {
    pub session: WorkspaceSession,
    pub executor: Arc<E>,
    pub config: WorkspaceSessionConfig,
    pub workspace_path: PathBuf,
    _sandbox: TempDir,
}

impl TestWorkspace {
    pub fn open(token: &str) -> Result<Self, Box<dyn Error>> {
        Self::with_executor(token, |executor, _| executor)
    }

    pub fn with_executor<E: PlatformActionExecutor + 'static>(
        token: &str,
        wrap: impl FnOnce(FsPlatformActionExecutor, &Path) -> E,
    ) -> Result<TestWorkspace<E>, Box<dyn Error>> {
        let sandbox = tempfile::tempdir()?;
        let directory = |name: &str| -> std::io::Result<PathBuf> {
            let path = sandbox.path().join(name);
            fs::create_dir(&path)?;
            Ok(path)
        };
        let workspace_path = directory("notes")?;
        let exchange_dir = directory("exchange")?;
        let files = FsPlatformActionExecutor::new(&exchange_dir)?;
        let capability = CapabilityToken::parse(token)?;
        files.bind_root(capability.clone(), &workspace_path)?;
        let executor = Arc::new(wrap(files, &workspace_path));
        let config = WorkspaceSessionConfig {
            capability,
            root_id: WorkspaceRootId::Notes,
            workspace_generation: WorkspaceGenerationId::mint()?,
            time_zone: "UTC".to_owned(),
            date_format: lomo_application::calendar::DateFormat::default(),
            state_dir: directory("state")?,
            cache_dir: directory("cache")?,
            runtime_dir: directory("runtime")?,
            media_stage_root: exchange_dir.join("media-stage"),
            exchange_dir,
        };
        let session = WorkspaceSession::open(config.clone(), Arc::<E>::clone(&executor))?;
        Ok(TestWorkspace {
            session,
            executor,
            config,
            workspace_path,
            _sandbox: sandbox,
        })
    }
}
