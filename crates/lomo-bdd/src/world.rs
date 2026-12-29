//! Cucumber `World` state shared across all domain step definitions.

use std::path::Path;

use anyhow::{Context, Result};
use cucumber::World;

use crate::driver::{
    ObservedMemo, SyncOutcome, SystemDriver, TargetKind, android::AndroidDriver, core::CoreDriver,
    tui::TuiDriver,
};

/// Shared black-box scenario state. Holds only the active `SystemDriver` and observable outputs.
#[derive(Debug, World)]
#[world(init = Self::init_from_env)]
pub struct BddWorld {
    target: TargetKind,
    driver: Option<Box<dyn SystemDriver>>,
    search_results: Option<Vec<ObservedMemo>>,
    last_sync: Option<SyncOutcome>,
    last_error: Option<anyhow::Error>,
}

impl BddWorld {
    /// Initializes a scenario world from `LOMO_BDD_TARGET`.
    ///
    /// # Errors
    /// Rejects invalid `LOMO_BDD_TARGET` values.
    pub fn init_from_env() -> Result<Self> {
        let target = TargetKind::from_env()?;
        Ok(Self {
            target,
            driver: None,
            search_results: None,
            last_sync: None,
            last_error: None,
        })
    }

    /// Starts a fresh isolated workspace on the selected target driver.
    ///
    /// # Errors
    /// Fails if the target driver cannot start or is not yet implemented.
    pub fn open_empty_workspace(&mut self) -> Result<()> {
        let driver: Box<dyn SystemDriver> = match self.target {
            TargetKind::Core => Box::new(CoreDriver::open_empty()?),
            TargetKind::Tui => Box::new(TuiDriver::open_empty()?),
            TargetKind::Android => {
                let mut android = AndroidDriver::connect()?;
                // Retain a failed session for the after hook, including onboarding failures.
                if let Err(error) = android.reset_and_launch_empty_workspace() {
                    self.driver = Some(Box::new(android));
                    return Err(error);
                }
                Box::new(android)
            }
        };
        self.driver = Some(driver);
        self.search_results = None;
        self.last_sync = None;
        self.last_error = None;
        Ok(())
    }

    /// Returns a shared reference to the initialized driver.
    ///
    /// # Errors
    /// Fails closed if no workspace has been initialized in `Given`.
    pub fn driver(&self) -> Result<&dyn SystemDriver> {
        self.driver
            .as_deref()
            .context("scenario must initialize a workspace before executing steps")
    }

    /// Returns a mutable reference to the initialized driver.
    ///
    /// # Errors
    /// Fails closed if no workspace has been initialized in `Given`.
    pub fn driver_mut(&mut self) -> Result<&mut (dyn SystemDriver + 'static)> {
        self.driver
            .as_mut()
            .map(Box::as_mut)
            .context("scenario must initialize a workspace before executing steps")
    }

    /// Adds target evidence to the failure record if setup reached a driver.
    ///
    /// # Errors
    /// Propagates failures while capturing an initialized session.
    pub fn dump_diagnostics(&mut self, dir: &Path) -> Result<()> {
        if let Some(driver) = self.driver.as_mut() {
            driver.dump_diagnostics(dir)?;
        }
        Ok(())
    }

    pub fn set_search_results(&mut self, results: Option<Vec<ObservedMemo>>) {
        self.search_results = results;
    }

    #[must_use]
    pub fn active_search_results(&self) -> Option<&[ObservedMemo]> {
        self.search_results.as_deref()
    }

    pub const fn set_last_sync(&mut self, outcome: SyncOutcome) {
        self.last_sync = Some(outcome);
    }

    #[must_use]
    pub const fn last_sync(&self) -> Option<&SyncOutcome> {
        self.last_sync.as_ref()
    }

    pub(crate) fn record_error(&mut self, error: anyhow::Error) {
        self.last_sync = None;
        self.last_error = Some(error);
    }

    pub(crate) fn take_error(&mut self) -> Result<anyhow::Error> {
        self.last_error.take().context("no observed failure")
    }

    #[must_use]
    pub const fn target(&self) -> TargetKind {
        self.target
    }
}
