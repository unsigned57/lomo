//! Reuse matching observations only within the same open SQLite connections.

use std::{cell::RefCell, sync::Arc};

use lomo_core::LomoError;
use rusqlite::Connection;

use crate::{
    ControlStore, RebuildResult, ScannedMemoProjection, Store, error::from_sqlite, rebuild,
};

#[derive(Clone, Copy, PartialEq, Eq)]
pub struct Changes {
    local: u64,
    external: i64,
}

impl Changes {
    pub(crate) fn read(connection: &Connection) -> Result<Self, LomoError> {
        Ok(Self {
            local: connection.total_changes(),
            external: connection
                .query_row("PRAGMA main.data_version", [], |row| row.get(0))
                .map_err(|error| from_sqlite(&error))?,
        })
    }
}

struct ControlMatch {
    handle: Arc<()>,
    control: Changes,
    projection: Changes,
}

#[derive(Default)]
pub struct ReconcileCache {
    digest: RefCell<Option<(Changes, RebuildResult)>>,
    matched: RefCell<Option<ControlMatch>>,
}

impl Store {
    /// Checks a freshly parsed document against its complete live projection without
    /// fetching staged bodies. A changed binding, time zone or trash claim requires replay.
    ///
    /// # Errors
    /// Returns storage errors if the projection cannot be inspected.
    pub fn matches_active_document(
        &self,
        path: &str,
        memos: &[ScannedMemoProjection],
    ) -> Result<bool, LomoError> {
        let by_id: std::collections::BTreeMap<_, _> = memos
            .iter()
            .map(|memo| (memo.memo_id.as_str(), memo))
            .collect();
        if by_id.len() != memos.len() {
            return Ok(false);
        }
        let mut statement = self
            .opened
            .connection
            .prepare(
                "SELECT memo_id, file_fingerprint, time_part, created_at_ms, body, is_trashed
             FROM memo WHERE source_path=?1 AND pending_operation_id IS NULL",
            )
            .map_err(|error| from_sqlite(&error))?;
        let rows = statement
            .query_map([path], |row| {
                let id: String = row.get(0)?;
                let Some(memo) = by_id.get(id.as_str()) else {
                    return Ok(false);
                };
                Ok(row.get::<_, String>(1)? == memo.file_fingerprint
                    && row.get::<_, String>(2)? == memo.time_part
                    && row.get::<_, i64>(3)? == memo.chronology_epoch_ms
                    && row.get::<_, Vec<u8>>(4)? == blake3::hash(memo.body.as_bytes()).as_bytes()
                    && !row.get::<_, bool>(5)?)
            })
            .map_err(|error| from_sqlite(&error))?;
        let mut count = 0;
        for matches in rows {
            if !matches.map_err(|error| from_sqlite(&error))? {
                return Ok(false);
            }
            count += 1;
        }
        Ok(count == memos.len())
    }

    /// Compares attested pins and purges. SQLite data versions are connection-local, so
    /// reopening or restoring the control store always requires fresh validation.
    ///
    /// # Errors
    /// Returns SQLite failures and malformed control facts.
    pub fn control_state_diverged(&self, control: &ControlStore) -> Result<bool, LomoError> {
        let projection = Changes::read(&self.opened.connection)?;
        let (handle, version) = control.observation()?;
        if self
            .reconcile
            .matched
            .borrow()
            .as_ref()
            .is_some_and(|previous| {
                Arc::ptr_eq(&previous.handle, handle)
                    && previous.control == version
                    && previous.projection == projection
            })
        {
            return Ok(false);
        }

        let purges_match = control.list_purged_ids()? == self.purged_memo_ids()?;
        let pins = self.pinned_memo_timestamps()?;
        let mut differs = !purges_match;
        control.visit_pin_states(|id, expected| {
            if pins.get(&id).copied() != expected
                && (expected.is_none() || self.memo_source_path(&id)?.is_some())
            {
                differs = true;
            }
            Ok(())
        })?;
        if !differs {
            self.reconcile.matched.replace(Some(ControlMatch {
                handle: Arc::clone(handle),
                control: version,
                projection,
            }));
        }
        Ok(differs)
    }

    /// Returns the canonical fingerprint of the live projection. This never certifies
    /// the external file listing or bypasses the caller's control-state checks.
    ///
    /// # Errors
    /// Returns SQLite failures or invalid projection evidence.
    pub fn reconciled_live_result(&self) -> Result<RebuildResult, LomoError> {
        let connection = &self.opened.connection;
        let changes = Changes::read(connection)?;
        if let Some((previous, result)) = self.reconcile.digest.borrow().as_ref()
            && *previous == changes
            && result.high_water_revision == self.clock.core_revision
        {
            return Ok(result.clone());
        }
        let result = rebuild::live_reconciled_result(connection, self.clock.core_revision)?;
        self.reconcile
            .digest
            .replace(Some((changes, result.clone())));
        Ok(result)
    }
}
