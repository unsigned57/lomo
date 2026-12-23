//! Incremental updates and reopening a workspace must agree with a fresh scan of its files.

#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "contract tests fail closed with panics on missing fixture facts"
)]
#[path = "reconcile/mod.rs"]
mod tests;
