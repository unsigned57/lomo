use crate::result_success::ResultTestExt;
use lomo_core::{CapabilityToken, PlatformActionExecutor};
use lomo_native::{
    EngineConfig, EngineError, LomoEngine, PlatformActionBatch, PlatformBatchHost,
    PlatformBatchResult, WorkspaceDescriptor,
};
use lomo_platform_fs::FsPlatformActionExecutor;
use std::{fs, path::PathBuf};
use tempfile::tempdir;

pub struct PosixBatchHost {
    pub executor: FsPlatformActionExecutor,
}

impl PlatformBatchHost for PosixBatchHost {
    fn refresh_workspace_root(&self, capability: String, root: String) -> Result<(), EngineError> {
        let token = CapabilityToken::parse(&capability).map_err(EngineError::from)?;
        self.executor
            .refresh_workspace_root(&token, std::path::Path::new(&root))
            .map_err(EngineError::from)
    }

    fn execute(&self, batch: PlatformActionBatch) -> Result<PlatformBatchResult, EngineError> {
        let core_batch = lomo_native::batch_from_ffi(batch)?;
        let result = self
            .executor
            .execute(&core_batch)
            .map_err(EngineError::from)?;
        Ok(lomo_native::result_to_ffi(&result))
    }
}

pub struct DirectSession {
    pub workspace: PathBuf,
    pub exchange: PathBuf,
    pub engine: LomoEngine,
    _temporary: tempfile::TempDir,
}

pub fn open_direct_engine() -> DirectSession {
    let temporary = tempdir().test_ok("temp");
    let control = temporary.path().join("control");
    let exchange = temporary.path().join("exchange");
    let workspace = temporary.path().join("workspace");
    fs::create_dir_all(&control).test_ok("control");
    fs::create_dir_all(&exchange).test_ok("exchange");
    fs::create_dir_all(&workspace).test_ok("workspace");
    let engine = LomoEngine::open(EngineConfig {
        control_root: control.display().to_string(),
        exchange_root: exchange.display().to_string(),
        workspace: Some(WorkspaceDescriptor::Direct {
            root_path: workspace.display().to_string(),
            capability_token: "notes-root".to_owned(),
        }),
        bootstrap_deadline_millis: 30_000,
    })
    .test_ok("direct engine");
    DirectSession {
        _temporary: temporary,
        workspace,
        exchange,
        engine,
    }
}

pub fn attach_posix_session(session: &DirectSession) {
    let executor = FsPlatformActionExecutor::new(&session.exchange).test_ok("posix executor");
    let capability = CapabilityToken::parse("notes-root").test_ok("direct capability");
    executor
        .bind_root(capability, &session.workspace)
        .test_ok("bind workspace");
    session
        .engine
        .open_workspace_session(
            Box::new(PosixBatchHost { executor }),
            "UTC".to_owned(),
            "yyyy_MM_dd".to_owned(),
            session.workspace.to_string_lossy().into_owned(),
        )
        .test_ok("open session");
}
