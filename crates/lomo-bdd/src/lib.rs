//! Black-box BDD acceptance runner and domain driver abstraction for `specs/**/*.feature`.
//!
//! This crate intentionally depends only on top-level public application/domain facades
//! (`lomo-application`, `lomo-sync`, `lomo-lan`, `lomo-platform-fs`) and never imports internal storage,
//! workspace, or UI crates.

#![deny(unsafe_code)]

pub mod driver;
pub mod steps;
pub mod world;
