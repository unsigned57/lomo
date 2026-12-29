//! Canonical, reusable domain DSL step definitions.
//!
//! Keep this vocabulary small, domain-centric, and target-agnostic so new scenarios compose
//! existing steps rather than introducing bespoke implementation-coupled glue.

#[expect(
    clippy::disallowed_methods,
    clippy::needless_pass_by_ref_mut,
    clippy::needless_pass_by_value,
    reason = "cucumber-codegen step macros expand to owned FromStr parameters, &mut World, and Option::unwrap_or_default"
)]
pub mod memo;
#[expect(
    clippy::disallowed_methods,
    clippy::needless_pass_by_ref_mut,
    clippy::needless_pass_by_value,
    reason = "cucumber-codegen step macros expand to owned FromStr parameters, &mut World, and Option::unwrap_or_default"
)]
pub mod sync_archive;
