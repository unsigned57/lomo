//! Nearby sharing drives the same two Android installations for the duration of the scenario.

use anyhow::Result;
use cucumber::{then, when};

use crate::{
    driver::{MobileInteraction, NearbyExchange},
    world::BddWorld,
};

fn exchange(world: &mut BddWorld, action: NearbyExchange<'_>) -> Result<()> {
    world
        .driver_mut()?
        .mobile_interaction(MobileInteraction::Nearby(action))
}

#[when(expr = "I open nearby sharing for {string} opposite a second device sharing {string}")]
fn open_both(world: &mut BddWorld, photo: String, reply: String) -> Result<()> {
    exchange(
        world,
        NearbyExchange::Open {
            photo: &photo,
            reply: &reply,
        },
    )
}

#[then("both devices discover the other by name without listing themselves")]
fn discover(world: &mut BddWorld) -> Result<()> {
    exchange(world, NearbyExchange::Discover)
}

#[when("I request pairing with the second device")]
fn pair(world: &mut BddWorld) -> Result<()> {
    exchange(world, NearbyExchange::RequestPairing)
}

#[then("both pairing dialogs identify the named peer and show the same six-digit code")]
fn compare(world: &mut BddWorld) -> Result<()> {
    exchange(world, NearbyExchange::CompareCodes)
}

#[when("both users confirm the matching code")]
fn confirm(world: &mut BddWorld) -> Result<()> {
    exchange(world, NearbyExchange::Confirm)
}

#[when("I offer my photo note and the second user declines")]
fn reject(world: &mut BddWorld) -> Result<()> {
    exchange(world, NearbyExchange::Decline)
}

#[then("I see the rejection and the other workspace contains neither my note nor its photos")]
fn rejected(world: &mut BddWorld) -> Result<()> {
    exchange(world, NearbyExchange::VerifyRejection)
}

#[when("I offer my photo note again and the second user accepts")]
fn send(world: &mut BddWorld) -> Result<()> {
    exchange(world, NearbyExchange::AcceptPhotos)
}

#[then("the second user can find one copy with both original photos")]
fn received(world: &mut BddWorld) -> Result<()> {
    exchange(world, NearbyExchange::FindPhotos)
}

#[when("the second user sends the reply back and I accept it")]
fn reply(world: &mut BddWorld) -> Result<()> {
    exchange(world, NearbyExchange::AcceptReply)
}

#[then("I can find one copy of the reply")]
fn check_reply(world: &mut BddWorld) -> Result<()> {
    exchange(world, NearbyExchange::FindReply)
}

#[when("both users restart the app")]
fn restart(world: &mut BddWorld) -> Result<()> {
    exchange(world, NearbyExchange::Restart)
}

#[then("both can still find the exchanged notes with intact attachments")]
fn verify_both(world: &mut BddWorld) -> Result<()> {
    exchange(world, NearbyExchange::VerifyBoth)
}
