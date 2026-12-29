//! Local calendar groups are observable. A seed determines order within a group.
use anyhow::{Context, Result, bail, ensure};
use cucumber::{gherkin::Step, given, then};

use crate::world::BddWorld;

#[given("these memos were written at the following UTC times:")]
fn create_dated(world: &mut BddWorld, step: &Step) -> Result<()> {
    let rows = &step.table.as_ref().context("missing dated notes")?.rows;
    ensure!(!rows.is_empty(), "expected dated notes");
    for row in rows {
        let [date, time, body] = row.as_slice() else {
            bail!("expected date, time and note")
        };
        world
            .driver_mut()?
            .workspace_operations()?
            .create_dated_memo(date, time, body)?;
    }
    Ok(())
}

#[then(expr = "reviewing {string} first in {string} shows these monthly groups in order:")]
fn review_months(world: &mut BddWorld, order: String, zone: String, step: &Step) -> Result<()> {
    let recent = match order.as_str() {
        "past" => false,
        "recent" => true,
        _ => bail!("unknown review order {order}"),
    };
    let notes = world
        .driver_mut()?
        .workspace_operations()?
        .monthly_review(recent, &zone)?;
    let mut remaining = notes.iter().map(String::as_str);
    for group in super::memo_column(step)? {
        let mut expected: Vec<_> = group.split(',').map(str::trim).collect();
        let mut observed: Vec<_> = remaining.by_ref().take(expected.len()).collect();
        expected.sort_unstable();
        observed.sort_unstable();
        ensure!(
            expected == observed,
            "expected {expected:?}, got {observed:?}, full review {notes:?}"
        );
    }
    ensure!(
        remaining.next().is_none(),
        "extra notes in review {notes:?}"
    );
    Ok(())
}
