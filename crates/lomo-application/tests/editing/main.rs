#[path = "../support/mod.rs"]
mod support;

mod cross_seam;
mod document_plan;
mod edit_batch;
mod external_document_deletion;
mod history;
mod operation_witness;
mod rapid_delete;
mod session_command_validation;

/// Materialize a same-day memo before testing subsequent edits or external changes.
fn create<E>(
    workspace: &support::TestWorkspace<E>,
    name: &str,
) -> Result<lomo_application::CreateMemoResult, Box<dyn std::error::Error>> {
    let committed = workspace.session.create_memo(create_request(name)?)?;
    workspace.session.settle_workspace()?;
    Ok(committed)
}

trait TestResult<T> {
    fn value(self) -> T;
}

impl<T, E: std::fmt::Debug> TestResult<T> for Result<T, E> {
    fn value(self) -> T {
        match self {
            Ok(value) => value,
            Err(error) => panic!("unexpected failure: {error:?}"),
        }
    }
}

fn create_request(name: &str) -> Result<lomo_application::CreateMemoRequest, lomo_core::LomoError> {
    use lomo_application::CreateMemoRequest;
    use lomo_core::{OperationId, RelativeWorkspacePath};

    Ok(CreateMemoRequest {
        operation_id: OperationId::parse(name)?,
        relative_path: Some(RelativeWorkspacePath::parse("2026_11_04.md")?),
        time_token: Some("10:00:00".to_owned()),
        content: name.to_owned(),
        expected_document_fingerprint: None,
        pinned: false,
        pending_promotes: Vec::new(),
        chronology_epoch_ms: None,
        date_format: None,
        timestamp_format: None,
    })
}
