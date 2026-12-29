//! Synchronization and archive backup/restore Gherkin steps.

use anyhow::{Context, Result, ensure};
use cucumber::{given, then, when};

use crate::world::BddWorld;

mod nearby;

#[given("a configured local remote sync server")]
fn given_remote_sync(world: &mut BddWorld) -> Result<()> {
    world
        .driver_mut()?
        .workspace_operations()?
        .configure_remote_sync("WebDAV")
}

#[given(expr = "a configured local {string} sync server")]
fn given_provider(world: &mut BddWorld, provider: String) -> Result<()> {
    world
        .driver_mut()?
        .workspace_operations()?
        .configure_remote_sync(&provider)
}

#[then("the sync schedules one incoming document")]
fn incoming_document(world: &mut BddWorld) -> Result<()> {
    let outcome = world.last_sync().context("sync has not completed")?;
    ensure!(
        outcome.pull_present_count == 1,
        "expected one pending pull, observed {outcome:?}"
    );
    Ok(())
}

#[then(expr = "{string} is absent from the durable sync baseline")]
fn no_baseline_for(world: &mut BddWorld, path: String) -> Result<()> {
    ensure!(
        !world
            .driver_mut()?
            .workspace_operations()?
            .baseline_contains(&path)?,
        "unlanded document `{path}` was marked synchronized"
    );
    Ok(())
}

#[then("the conflict is still open")]
fn persisted_conflict(world: &mut BddWorld) -> Result<()> {
    ensure!(
        world
            .driver_mut()?
            .workspace_operations()?
            .has_open_conflict()?,
        "expected a durable open conflict after reopening"
    );
    Ok(())
}

#[given(expr = "the remote server has document {string} with content {string}")]
#[when(expr = "the remote server updates document {string} to {string}")]
fn remote_write_document(world: &mut BddWorld, path: String, content: String) -> Result<()> {
    world
        .driver_mut()?
        .workspace_operations()?
        .write_remote_document(&path, &content)
}

#[when(expr = "the remote server overwrites the synced document with {string}")]
fn when_remote_overwrites_synced_document(world: &mut BddWorld, content: String) -> Result<()> {
    world
        .driver_mut()?
        .workspace_operations()?
        .overwrite_first_synced_remote_document(&content)
}

#[when("I sync with the remote server")]
fn when_sync_with_remote(world: &mut BddWorld) -> Result<()> {
    let outcome = world
        .driver_mut()?
        .workspace_operations()?
        .sync_with_remote()?;
    world.set_last_sync(outcome);
    Ok(())
}

#[when("I export a full archive backup and restore it into a fresh workspace")]
fn when_export_and_restore_archive(world: &mut BddWorld) -> Result<()> {
    world.set_search_results(None);
    world
        .driver_mut()?
        .workspace_operations()?
        .export_and_restore_archive()
}

#[then("the remote server contains the synced workspace markdown")]
fn then_remote_contains_synced_markdown(world: &mut BddWorld) -> Result<()> {
    world
        .driver_mut()?
        .workspace_operations()?
        .verify_published_markdown()
}

#[then(expr = "the remote document {string} contains {string}")]
fn then_remote_document_contains(
    world: &mut BddWorld,
    path: String,
    expected: String,
) -> Result<()> {
    let body = world
        .driver_mut()?
        .workspace_operations()?
        .read_remote_document(&path)?
        .with_context(|| format!("remote document `{path}` is missing"))?;
    ensure!(
        body.contains(&expected),
        "expected remote `{path}` to contain `{expected}`, observed:\n{body}"
    );
    Ok(())
}

#[then("the sync reports an open conflict")]
fn then_sync_reports_open_conflict(world: &mut BddWorld) -> Result<()> {
    let outcome = world
        .last_sync()
        .context("expected a completed sync outcome before asserting conflict state")?;
    ensure!(
        outcome.open_conflict_count > 0 || outcome.open_conflict_paths > 0,
        "expected an open sync conflict, observed: {outcome:?}"
    );
    Ok(())
}

#[then("the sync emits no remote deletes")]
fn then_sync_emits_no_remote_deletes(world: &mut BddWorld) -> Result<()> {
    let outcome = world
        .last_sync()
        .context("expected a completed sync outcome before asserting delete safety")?;
    ensure!(
        outcome.ensure_absent_count == 0 && outcome.delete_requests == 0,
        "expected zero remote deletes, observed: {outcome:?}"
    );
    Ok(())
}

#[then("the sync advances the durable baseline")]
#[then("the sync baseline advances")]
fn then_sync_advances_baseline(world: &mut BddWorld) -> Result<()> {
    let outcome = world
        .last_sync()
        .context("expected a completed sync outcome before asserting baseline")?;
    ensure!(
        outcome.baseline_advanced,
        "expected sync baseline to advance, observed: {outcome:?}"
    );
    Ok(())
}

#[then("the sync opens no conflicts")]
fn then_sync_opens_no_conflicts(world: &mut BddWorld) -> Result<()> {
    let outcome = world
        .last_sync()
        .context("expected a completed sync outcome before asserting conflict-free state")?;
    ensure!(
        outcome.open_conflict_count == 0 && outcome.open_conflict_paths == 0,
        "expected zero open sync conflicts, observed: {outcome:?}"
    );
    Ok(())
}

#[then(expr = "the remote server contains the synced workspace document with {string}")]
fn then_remote_contains_synced_doc_with_snippet(
    world: &mut BddWorld,
    expected: String,
) -> Result<()> {
    let paths = world
        .driver_mut()?
        .workspace_operations()?
        .list_remote_documents()?;
    for path in &paths {
        if std::path::Path::new(path)
            .extension()
            .is_some_and(|ext| ext.eq_ignore_ascii_case("md"))
            && let Some(body) = world
                .driver_mut()?
                .workspace_operations()?
                .read_remote_document(path)?
            && body.contains(&expected)
        {
            return Ok(());
        }
    }
    anyhow::bail!(
        "no synced remote Markdown document contained `{expected}`; remote paths: {paths:?}"
    )
}

#[when("I restore the legacy v2 ZIP backup")]
fn restore_v2(world: &mut BddWorld) -> Result<()> {
    world.set_search_results(None);
    world
        .driver_mut()?
        .workspace_operations()?
        .restore_legacy_zip(false)
}

#[when("I try to restore a damaged backup")]
fn restore_damaged(world: &mut BddWorld) -> Result<()> {
    let error = world
        .driver_mut()?
        .workspace_operations()?
        .restore_legacy_zip(true)
        .err()
        .context("damaged backup was accepted")?;
    world.record_error(error);
    Ok(())
}

#[then("the backup is rejected as corrupt")]
fn backup_corrupt(world: &mut BddWorld) -> Result<()> {
    let error = world
        .take_error()?
        .downcast::<lomo_application::LomoError>()?;
    ensure!(
        error.category() == lomo_application::ErrorCategory::Corruption,
        "unexpected import error: {error}"
    );
    Ok(())
}

#[then(expr = "the restored attachment {string} matches the original")]
fn restored_attachment(world: &mut BddWorld, relative: String) -> Result<()> {
    world
        .driver_mut()?
        .workspace_operations()?
        .verify_restored_file(&relative)
}

#[when("the remote server becomes unavailable")]
fn disconnect(world: &mut BddWorld) -> Result<()> {
    world
        .driver_mut()?
        .workspace_operations()?
        .set_remote_available(false)
}

#[when("the remote server becomes available")]
fn reconnect(world: &mut BddWorld) -> Result<()> {
    world
        .driver_mut()?
        .workspace_operations()?
        .set_remote_available(true)
}

#[when("I try to sync with the remote server")]
fn try_sync(world: &mut BddWorld) -> Result<()> {
    let error = world
        .driver_mut()?
        .workspace_operations()?
        .sync_with_remote()
        .err()
        .context("sync unexpectedly succeeded while offline")?;
    world.record_error(error);
    Ok(())
}

#[then("the sync reports a connection failure")]
fn network_failure(world: &mut BddWorld) -> Result<()> {
    let error = world
        .take_error()?
        .downcast::<lomo_application::LomoError>()?;
    ensure!(
        error.category() == lomo_application::ErrorCategory::Network,
        "unexpected sync error: {error}"
    );
    Ok(())
}
