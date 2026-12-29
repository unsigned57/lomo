//! Nearby sharing after the sender offers a batch.

use anyhow::{Context, Result, bail, ensure};
use cucumber::{given, then, when};

use crate::{driver::IncomingShare, world::BddWorld};

fn receive(world: &mut BddWorld, action: IncomingShare<'_>) -> Result<()> {
    world
        .driver_mut()?
        .workspace_operations()?
        .receive_share(action)
}

#[given(expr = "a nearby device offers the memo {string}")]
fn offer(world: &mut BddWorld, text: String) -> Result<()> {
    receive(world, IncomingShare::Offer(&text))
}

#[when("I approve the nearby share")]
fn approve(world: &mut BddWorld) -> Result<()> {
    receive(world, IncomingShare::Approve)
}

#[when("I decline the nearby share")]
fn decline(world: &mut BddWorld) -> Result<()> {
    receive(world, IncomingShare::Decline)
}

#[when("the shared memo is saved but the acknowledgement is interrupted")]
fn interrupt(world: &mut BddWorld) -> Result<()> {
    receive(world, IncomingShare::InterruptAfterSave)
}

#[when("I save the shared memo")]
fn save(world: &mut BddWorld) -> Result<()> {
    receive(world, IncomingShare::SaveAfterMinutes(1))
}

#[when(expr = "I try to save the shared memo after {int} minute(s)")]
fn try_save(world: &mut BddWorld, minutes: u32) -> Result<()> {
    let error = receive(world, IncomingShare::SaveAfterMinutes(minutes))
        .err()
        .context("unexpectedly authorized a nearby share")?;
    world.record_error(error);
    Ok(())
}

#[then(expr = "the share is refused because {string}")]
fn refused(world: &mut BddWorld, reason: String) -> Result<()> {
    let error = world
        .take_error()?
        .downcast::<lomo_application::LomoError>()?;
    let code = match reason.as_str() {
        "no approval was granted" => "lan_batch_not_approved",
        "approval expired" => "lan_approval_expired",
        "the workspace changed" => "lan_workspace_generation_changed",
        _ => bail!("unknown share refusal: {reason}"),
    };
    ensure!(error.code() == code, "expected {reason}, observed {error}");
    Ok(())
}
