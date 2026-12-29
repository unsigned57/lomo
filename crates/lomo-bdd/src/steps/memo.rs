//! Memo lifecycle, search, task, and trash Gherkin steps.

use std::collections::BTreeMap;

use anyhow::{Context, Result, bail, ensure};
use cucumber::{gherkin::Step, given, then, when};

use crate::world::BddWorld;

mod interactions;
mod nearby;
mod review;

#[given("an empty workspace")]
fn given_empty_workspace(world: &mut BddWorld) -> Result<()> {
    world.open_empty_workspace()
}

#[given("a workspace containing memos:")]
fn given_workspace_with_memos(world: &mut BddWorld, step: &Step) -> Result<()> {
    let memos = memo_column(step)?;
    world.open_empty_workspace()?;
    for content in memos {
        world.driver_mut()?.create_memo(content)?;
    }
    Ok(())
}

fn memo_column(step: &Step) -> Result<Vec<&str>> {
    let rows = &step
        .table
        .as_ref()
        .context("a memo table is required")?
        .rows;
    ensure!(
        !rows.is_empty(),
        "a memo table must contain at least one row"
    );
    rows.iter()
        .map(|row| {
            let [cell] = row.as_slice() else {
                bail!("expected one memo per row, got {row:?}")
            };
            // The parser has already removed table padding. Keep literal content intact.
            ensure!(!cell.trim().is_empty(), "empty memo in table");
            Ok(cell.as_str())
        })
        .collect()
}

#[when(expr = "I create a memo {string}")]
fn when_create_memo(world: &mut BddWorld, content: String) -> Result<()> {
    world.set_search_results(None);
    world.driver_mut()?.create_memo(&content)
}

#[when("I create a multiline memo:")]
fn when_create_multiline_memo(world: &mut BddWorld, step: &Step) -> Result<()> {
    let Some(body) = step.docstring.as_deref() else {
        bail!("step `I create a multiline memo:` requires a Gherkin docstring");
    };
    world.set_search_results(None);
    world.driver_mut()?.create_memo(body.trim())
}

#[when(expr = "I edit the memo {string} to {string}")]
fn when_edit_memo(world: &mut BddWorld, original: String, updated: String) -> Result<()> {
    world.set_search_results(None);
    world.driver_mut()?.edit_memo(&original, &updated)
}

#[when(expr = "I label the memo {string} with {int} numbered tags starting with {string}")]
fn label_memo(world: &mut BddWorld, text: String, count: usize, prefix: String) -> Result<()> {
    use std::fmt::Write as _;
    let mut body = text.clone();
    for number in 1..=count {
        write!(body, " #{prefix}{number}")?;
    }
    world.set_search_results(None);
    world.driver_mut()?.edit_memo(&text, &body)
}

#[when(expr = "I pin the memo {string}")]
fn when_pin_memo(world: &mut BddWorld, snippet: String) -> Result<()> {
    world.driver_mut()?.pin_memo(&snippet, true)
}

#[when(expr = "I unpin the memo {string}")]
fn when_unpin_memo(world: &mut BddWorld, snippet: String) -> Result<()> {
    world.driver_mut()?.pin_memo(&snippet, false)
}

#[when(expr = "I delete the memo {string}")]
fn when_delete_memo(world: &mut BddWorld, snippet: String) -> Result<()> {
    world.set_search_results(None);
    world.driver_mut()?.delete_memo(&snippet)
}

#[when(expr = "I restore the memo {string} from trash")]
fn when_restore_memo(world: &mut BddWorld, snippet: String) -> Result<()> {
    world.set_search_results(None);
    world.driver_mut()?.restore_memo_from_trash(&snippet)
}

#[when("I empty the trash")]
fn when_empty_trash(world: &mut BddWorld) -> Result<()> {
    let _removed = world.driver_mut()?.empty_trash()?;
    Ok(())
}

#[when(expr = "I search for {string}")]
fn when_search_memos(world: &mut BddWorld, query: String) -> Result<()> {
    let results = world.driver_mut()?.search_memos(&query)?;
    world.set_search_results(Some(results));
    Ok(())
}

#[when(expr = "I fuzzy search for {string}")]
fn when_fuzzy_search_memos(world: &mut BddWorld, query: String) -> Result<()> {
    let results = world.driver_mut()?.fuzzy_search_memos(&query)?;
    world.set_search_results(Some(results));
    Ok(())
}

#[when(expr = "I visit the {string} screen and return to the feed")]
fn when_visit_surface(world: &mut BddWorld, surface: String) -> Result<()> {
    world.set_search_results(None);
    world.driver_mut()?.visit_surface_and_return(&surface)
}

#[when("I clear the search")]
fn when_clear_search(world: &mut BddWorld) -> Result<()> {
    world.driver_mut()?.clear_search()?;
    world.set_search_results(None);
    Ok(())
}

#[when(expr = "I filter memos by tag {string}")]
fn when_filter_by_tag(world: &mut BddWorld, tag: String) -> Result<()> {
    let results = world.driver_mut()?.filter_by_tag(&tag)?;
    world.set_search_results(Some(results));
    Ok(())
}

#[when("I clear the tag filter")]
fn when_clear_tag_filter(world: &mut BddWorld) -> Result<()> {
    world.driver_mut()?.clear_tag_filter()?;
    world.set_search_results(None);
    Ok(())
}

#[when(expr = "I restore the previous revision of memo {string}")]
fn when_restore_previous_revision(world: &mut BddWorld, snippet: String) -> Result<()> {
    world.set_search_results(None);
    world.driver_mut()?.restore_previous_revision(&snippet)
}

#[when("I visit settings and return to the feed")]
fn when_visit_settings(world: &mut BddWorld) -> Result<()> {
    world.set_search_results(None);
    world.driver_mut()?.visit_settings_and_return()
}

#[when(expr = "I open search for {string} and leave with system back")]
fn when_open_search_system_back(world: &mut BddWorld, query: String) -> Result<()> {
    world.set_search_results(None);
    world
        .driver_mut()?
        .open_search_and_leave_with_back(&query, false)
}

#[when(expr = "I open search for {string} and leave with toolbar back")]
fn when_open_search_toolbar_back(world: &mut BddWorld, query: String) -> Result<()> {
    world.set_search_results(None);
    world
        .driver_mut()?
        .open_search_and_leave_with_back(&query, true)
}

#[when(expr = "I toggle the task {string}")]
fn when_toggle_task(world: &mut BddWorld, task_text: String) -> Result<()> {
    world.driver_mut()?.toggle_task(&task_text)
}

#[when("I reopen the workspace")]
fn when_reopen_workspace(world: &mut BddWorld) -> Result<()> {
    world.set_search_results(None);
    world.driver_mut()?.reopen()
}

#[then(expr = "the memo {string} is visible")]
fn then_memo_visible(world: &mut BddWorld, expected: String) -> Result<()> {
    let memos = current_visible_memos(world)?;
    ensure!(
        memos.iter().any(|memo| memo.content.contains(&expected)),
        "expected memo containing `{expected}`, observed: {memos:?}"
    );
    Ok(())
}

#[then(expr = "the memo {string} is not visible")]
fn then_memo_not_visible(world: &mut BddWorld, forbidden: String) -> Result<()> {
    let memos = current_visible_memos(world)?;
    ensure!(
        memos.iter().all(|memo| !memo.content.contains(&forbidden)),
        "expected memo `{forbidden}` to be hidden, observed: {memos:?}"
    );
    Ok(())
}

#[then(expr = "the memo {string} is pinned")]
fn then_memo_pinned(world: &mut BddWorld, snippet: String) -> Result<()> {
    assert_pin(world, &snippet, true)
}

#[then(expr = "the memo {string} is not pinned")]
fn then_memo_not_pinned(world: &mut BddWorld, snippet: String) -> Result<()> {
    assert_pin(world, &snippet, false)
}

fn assert_pin(world: &mut BddWorld, snippet: &str, pinned: bool) -> Result<()> {
    let memos = current_visible_memos(world)?;
    let mut matches = memos.iter().filter(|memo| memo.content.contains(snippet));
    let found = matches
        .next()
        .with_context(|| format!("memo `{snippet}` not found; observed {memos:?}"))?;
    ensure!(matches.next().is_none(), "ambiguous memo: {snippet}");
    ensure!(
        found.pinned == pinned,
        "expected {snippet} pinned={pinned}, observed {found:?}"
    );
    Ok(())
}

#[then(expr = "the statistics view reports {int} active memos")]
fn then_statistics_reports_active_memos(world: &mut BddWorld, expected: usize) -> Result<()> {
    let observed = world.driver_mut()?.statistics_active_memo_count()?;
    ensure!(
        observed == expected,
        "expected statistics view to report {expected} active memos, observed {observed}"
    );
    Ok(())
}

#[then(expr = "the memo {string} is in trash")]
fn then_memo_in_trash(world: &mut BddWorld, expected: String) -> Result<()> {
    let trash = world.driver_mut()?.list_trash_memos()?;
    ensure!(
        trash.iter().any(|memo| memo.content.contains(&expected)),
        "expected memo `{expected}` in trash, observed: {trash:?}"
    );
    Ok(())
}

#[then("the trash is empty")]
fn then_trash_is_empty(world: &mut BddWorld) -> Result<()> {
    let trash = world.driver_mut()?.list_trash_memos()?;
    ensure!(
        trash.is_empty(),
        "expected empty trash, observed: {trash:?}"
    );
    Ok(())
}

#[then("the memo list is empty")]
fn then_memo_list_is_empty(world: &mut BddWorld) -> Result<()> {
    let observed = current_visible_memos(world)?;
    ensure!(
        observed.is_empty(),
        "expected empty memo list, observed: {observed:?}"
    );
    Ok(())
}

#[then("the memo list shows:")]
fn then_memo_list_shows(world: &mut BddWorld, step: &Step) -> Result<()> {
    let expected = memo_column(step)?;
    let observed = current_visible_memos(world)?;
    ensure!(
        observed.len() == expected.len(),
        "expected {} visible memos ({expected:?}), observed {} ({observed:?})",
        expected.len(),
        observed.len()
    );
    // Count repeated rows, and never allow the same note to account for two different rows.
    let mut counts = BTreeMap::new();
    for needle in &expected {
        *counts.entry(*needle).or_insert(0_usize) += 1;
    }
    for memo in &observed {
        let mut matches = counts
            .iter_mut()
            .filter(|(needle, _)| memo.content.contains(**needle));
        let (needle, count) = matches
            .next()
            .with_context(|| format!("unexpected memo {memo:?}, expected {expected:?}"))?;
        ensure!(
            matches.next().is_none(),
            "ambiguous memo table selectors for {memo:?}"
        );
        *count = count
            .checked_sub(1)
            .with_context(|| format!("duplicate memo: {needle}"))?;
    }
    Ok(())
}

#[then(expr = "the task {string} is completed")]
fn then_task_completed(world: &mut BddWorld, task_text: String) -> Result<()> {
    assert_task_state(world, &task_text, true)
}

#[then(expr = "the task {string} is open")]
fn then_task_open(world: &mut BddWorld, task_text: String) -> Result<()> {
    assert_task_state(world, &task_text, false)
}

#[then(expr = "the workspace markdown contains {string}")]
fn then_workspace_markdown_contains(world: &mut BddWorld, snippet: String) -> Result<()> {
    let markdown = world.driver()?.workspace_markdown_concat()?;
    ensure!(
        markdown.contains(&snippet),
        "expected persisted workspace markdown to contain `{snippet}`, observed:\n{markdown}"
    );
    Ok(())
}

fn current_visible_memos(world: &mut BddWorld) -> Result<Vec<crate::driver::ObservedMemo>> {
    if let Some(results) = world.active_search_results() {
        Ok(results.to_vec())
    } else {
        world.driver_mut()?.list_visible_memos()
    }
}

fn assert_task_state(world: &mut BddWorld, task_text: &str, expected_done: bool) -> Result<()> {
    let tasks = world.driver_mut()?.list_tasks()?;
    let mut matches = tasks.iter().filter(|task| task.text.contains(task_text));
    let target = matches
        .next()
        .with_context(|| format!("task `{task_text}` not found; observed: {tasks:?}"))?;
    ensure!(matches.next().is_none(), "ambiguous task: {task_text}");
    ensure!(
        target.done == expected_done,
        "expected task `{task_text}` done={expected_done}, observed: {target:?}"
    );
    Ok(())
}
