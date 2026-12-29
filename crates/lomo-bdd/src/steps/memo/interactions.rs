//! Device steps describe user-facing controls. The driver owns all platform selectors.

use anyhow::{Context, Result};
use cucumber::{gherkin::Step, then, when};

use crate::{driver::MobileInteraction, world::BddWorld};

// Gherkin trims table padding. Quote each complete line to preserve blank lines,
// indentation and the space after a newly inserted marker.
fn draft_lines(step: &Step) -> Result<String> {
    let lines = super::memo_column(step)?
        .into_iter()
        .map(|cell| {
            cell.strip_prefix('"')
                .and_then(|line| line.strip_suffix('"'))
                .context("quote each draft line, including empty ones")
        })
        .collect::<Result<Vec<_>>>()?;
    Ok(lines.join("\n"))
}

#[when("I start a draft with these lines:")]
fn start_draft_lines(world: &mut BddWorld, step: &Step) -> Result<()> {
    let text = draft_lines(step)?;
    let driver = world.driver_mut()?;
    driver.mobile_interaction(MobileInteraction::StartDraft(&text))?;
    driver.mobile_interaction(MobileInteraction::CheckDraft(&text))
}

#[when(expr = "I press Enter at the end of draft line {int}")]
fn press_enter(world: &mut BddWorld, line: usize) -> Result<()> {
    world
        .driver_mut()?
        .mobile_interaction(MobileInteraction::EnterAfterLine(line))
}

#[then("the draft has exactly these lines:")]
fn check_draft_lines(world: &mut BddWorld, step: &Step) -> Result<()> {
    let expected = draft_lines(step)?;
    world
        .driver_mut()?
        .mobile_interaction(MobileInteraction::CheckDraft(&expected))
}

#[when(expr = "I start a draft {string}")]
fn start_draft(world: &mut BddWorld, value: String) -> Result<()> {
    world
        .driver_mut()?
        .mobile_interaction(MobileInteraction::StartDraft(&value))
}

#[when(expr = "I replace the draft with {string}")]
fn change_draft(world: &mut BddWorld, value: String) -> Result<()> {
    world
        .driver_mut()?
        .mobile_interaction(MobileInteraction::ChangeDraft(&value))
}

#[when(expr = "I type {string} at the cursor")]
fn type_at_cursor(world: &mut BddWorld, value: String) -> Result<()> {
    world
        .driver_mut()?
        .mobile_interaction(MobileInteraction::TypeAtCursor(&value))
}

#[then(expr = "the draft reads {string}")]
fn check_draft(world: &mut BddWorld, value: String) -> Result<()> {
    world
        .driver_mut()?
        .mobile_interaction(MobileInteraction::CheckDraft(&value))
}

#[when(expr = "I quote the memo {string}")]
fn quote(world: &mut BddWorld, value: String) -> Result<()> {
    world
        .driver_mut()?
        .mobile_interaction(MobileInteraction::Quote(&value))
}

#[when(expr = "I tap the text of the memo {string}")]
fn tap_memo_text(world: &mut BddWorld, snippet: String) -> Result<()> {
    world
        .driver_mut()?
        .mobile_interaction(MobileInteraction::TapMemoText(&snippet))
}

#[when(expr = "I choose {string}")]
fn choose(world: &mut BddWorld, value: String) -> Result<()> {
    world
        .driver_mut()?
        .mobile_interaction(MobileInteraction::Choose(&value))
}

#[when(expr = "I scroll to {string}")]
fn scroll_to(world: &mut BddWorld, value: String) -> Result<()> {
    world
        .driver_mut()?
        .mobile_interaction(MobileInteraction::ScrollTo(&value))
}

#[then(expr = "the screen shows {string}")]
fn visible(world: &mut BddWorld, value: String) -> Result<()> {
    world
        .driver_mut()?
        .mobile_interaction(MobileInteraction::Visible(&value))
}

#[then(expr = "the screen hides {string}")]
fn hidden(world: &mut BddWorld, value: String) -> Result<()> {
    world
        .driver_mut()?
        .mobile_interaction(MobileInteraction::Hidden(&value))
}

#[when("I go back")]
fn back(world: &mut BddWorld) -> Result<()> {
    world
        .driver_mut()?
        .mobile_interaction(MobileInteraction::Back)
}

#[when("I return to the feed")]
fn return_to_feed(world: &mut BddWorld) -> Result<()> {
    world
        .driver_mut()?
        .mobile_interaction(MobileInteraction::ReturnToFeed)
}

#[when("I open and close the navigation drawer twice")]
fn exercise_drawer(world: &mut BddWorld) -> Result<()> {
    world
        .driver_mut()?
        .mobile_interaction(MobileInteraction::ExerciseDrawer)
}

#[when("I hold the gesture preview")]
fn hold_preview(world: &mut BddWorld) -> Result<()> {
    world
        .driver_mut()?
        .mobile_interaction(MobileInteraction::HoldPreview)
}

#[when(expr = "I swipe {string} on the quick ball")]
fn swipe_ball(world: &mut BddWorld, value: String) -> Result<()> {
    world
        .driver_mut()?
        .mobile_interaction(MobileInteraction::SwipeBall(&value))
}

#[when(expr = "I use {string} for photo storage")]
fn photo_storage(world: &mut BddWorld, mode: String) -> Result<()> {
    world
        .driver_mut()?
        .mobile_interaction(MobileInteraction::PhotoStorage(&mode))
}

#[when("I use the memo directory for pictures and recordings")]
fn shared_media_folder(world: &mut BddWorld) -> Result<()> {
    world
        .driver_mut()?
        .mobile_interaction(MobileInteraction::SharedMediaFolder)
}

#[when(expr = "I set the {string} directory to {string}")]
fn select_media_folder(world: &mut BddWorld, kind: String, folder: String) -> Result<()> {
    world
        .driver_mut()?
        .mobile_interaction(MobileInteraction::SelectMediaFolder(&kind, &folder))
}

#[when(expr = "I attach {string} from the device")]
fn attach(world: &mut BddWorld, value: String) -> Result<()> {
    world
        .driver_mut()?
        .mobile_interaction(MobileInteraction::Attach(&value))
}

#[then(expr = "exactly one card shows {string}")]
fn one_card(world: &mut BddWorld, value: String) -> Result<()> {
    world
        .driver_mut()?
        .mobile_interaction(MobileInteraction::OneCard(&value))
}

#[when(expr = "I swipe {string} in the image viewer")]
fn swipe_image(world: &mut BddWorld, value: String) -> Result<()> {
    world
        .driver_mut()?
        .mobile_interaction(MobileInteraction::SwipeImage(&value))
}

#[when("I play the attached video and pause after it advances")]
fn pause_video(world: &mut BddWorld) -> Result<()> {
    world
        .driver_mut()?
        .mobile_interaction(MobileInteraction::PauseVideo)
}

#[then("the video is paused at the same position")]
fn check_video_position(world: &mut BddWorld) -> Result<()> {
    world
        .driver_mut()?
        .mobile_interaction(MobileInteraction::CheckVideoPosition)
}

#[when(expr = "I accept a location fix at {float} north and {float} east")]
fn location(world: &mut BddWorld, north: f64, east: f64) -> Result<()> {
    world
        .driver_mut()?
        .mobile_interaction(MobileInteraction::TestLocation { north, east })
}
