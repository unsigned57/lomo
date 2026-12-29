//! Resolve authored Wiki targets from the same snapshot as visible notes. Only an unambiguous
//! address creates a backlink. Nothing depends on the order of notes in a daily file.
use crate::{StoreReader, error::from_sqlite};
use lomo_core::LomoError;
use lomo_workspace::MemoReference;
use rusqlite::{Connection, params};

pub const DDL: &str = "
CREATE TABLE memo_wiki_name (
 memo_id TEXT NOT NULL REFERENCES memo(memo_id) ON DELETE CASCADE,
 note TEXT NOT NULL,
 PRIMARY KEY(memo_id, note)
) WITHOUT ROWID;
CREATE INDEX idx_reference_address ON memo_wiki_name(note, memo_id);
CREATE TABLE memo_reference (
 source_id TEXT NOT NULL REFERENCES memo(memo_id) ON DELETE CASCADE,
 target TEXT NOT NULL, note TEXT NOT NULL, time_part TEXT,
 PRIMARY KEY(source_id, target)
) WITHOUT ROWID;
CREATE INDEX idx_reference_target ON memo_reference(note, time_part, source_id);
";

pub struct MemoReferencePage {
    pub total: u32,
    pub ids: Vec<String>,
}

// Keep the addressed memo and link keys ahead of the source and ambiguity lookups.
// Without statistics SQLite can scan the entire active source set for each card,
// even on a new projection with no links. CROSS JOIN fixes only the loop order.
const TARGETS: &str = "
    SELECT t.memo_id, t.created_at_ms
    FROM memo_reference r
    CROSS JOIN memo s ON s.memo_id = r.source_id
    CROSS JOIN memo_wiki_name a ON a.note = r.note
    CROSS JOIN memo t ON t.memo_id = a.memo_id
    WHERE s.memo_id = ?1 AND r.target = ?3
      AND (r.time_part IS NULL OR t.time_part = r.time_part)
      AND s.is_trashed = 0 AND s.pending_operation_id IS NULL
      AND t.is_trashed = 0 AND t.pending_operation_id IS NULL";

// Both the count on a page of cards and opening the backlinks use this predicate.
pub const BACKLINKS: &str = "
    FROM memo t
    CROSS JOIN memo_wiki_name a ON a.memo_id = t.memo_id
    CROSS JOIN memo_reference r ON r.note = a.note
    CROSS JOIN memo s ON s.memo_id = r.source_id
    WHERE (r.time_part IS NULL OR r.time_part = t.time_part)
      AND s.memo_id <> t.memo_id
      AND s.is_trashed = 0 AND s.pending_operation_id IS NULL
      AND t.is_trashed = 0 AND t.pending_operation_id IS NULL
      AND NOT EXISTS (
          SELECT 1 FROM memo_wiki_name n CROSS JOIN memo other ON other.memo_id = n.memo_id
          WHERE n.note = a.note AND other.memo_id <> t.memo_id
            AND (r.time_part IS NULL OR other.time_part = r.time_part)
            AND other.is_trashed = 0 AND other.pending_operation_id IS NULL
      )";

impl StoreReader {
    /// Reads one page of incoming sources, or the possible targets of an authored link.
    /// # Errors
    /// Propagates projection and snapshot errors.
    pub fn memo_references(
        &self,
        memo_id: &str,
        target: Option<&str>,
        offset: u32,
    ) -> Result<MemoReferencePage, LomoError> {
        self.snapshot(|db, _| {
            let query = match target {
                Some(_) => TARGETS.to_owned(),
                None => format!(
                    "SELECT DISTINCT s.memo_id, s.created_at_ms {BACKLINKS} AND t.memo_id = ?1"
                ),
            };
            let sql = format!(
                "SELECT memo_id, count(*) OVER() FROM ({query})
                 ORDER BY created_at_ms DESC, memo_id LIMIT 32 OFFSET ?2"
            );
            let mut statement = db.prepare_cached(&sql).map_err(|e| from_sqlite(&e))?;
            let mut rows = match target {
                Some(name) => statement.query(params![memo_id, offset, name]),
                None => statement.query(params![memo_id, offset]),
            }
            .map_err(|e| from_sqlite(&e))?;
            let mut page = MemoReferencePage {
                total: 0,
                ids: Vec::new(),
            };
            while let Some(row) = rows.next().map_err(|e| from_sqlite(&e))? {
                page.ids.push(row.get(0).map_err(|e| from_sqlite(&e))?);
                page.total = row.get(1).map_err(|e| from_sqlite(&e))?;
            }
            Ok(page)
        })
    }
}

pub fn replace(
    db: &Connection,
    id: &str,
    source: &str,
    links: &[MemoReference],
) -> Result<(), LomoError> {
    for sql in [
        "DELETE FROM memo_wiki_name WHERE memo_id=?1",
        "DELETE FROM memo_reference WHERE source_id=?1",
    ] {
        db.prepare_cached(sql)
            .and_then(|mut stmt| stmt.execute([id]))
            .map_err(|e| from_sqlite(&e))?;
    }
    if let Some((name, path)) = MemoReference::names(source) {
        let mut insert = db
            .prepare_cached("INSERT INTO memo_wiki_name(memo_id,note) VALUES(?1,?2)")
            .map_err(|e| from_sqlite(&e))?;
        for key in std::iter::once(name).chain(path) {
            insert
                .execute(params![id, key])
                .map_err(|e| from_sqlite(&e))?;
        }
    }
    if !links.is_empty() {
        let mut insert = db
            .prepare_cached(
                "INSERT INTO memo_reference(source_id,target,note,time_part)
             VALUES(?1,?2,?3,?4) ON CONFLICT(source_id,target) DO NOTHING",
            )
            .map_err(|e| from_sqlite(&e))?;
        for link in links {
            insert
                .execute(params![id, link.target, link.note.as_str(), link.time])
                .map_err(|e| from_sqlite(&e))?;
        }
    }
    Ok(())
}

pub fn migrate(db: &Connection) -> Result<(), LomoError> {
    // Only the disposable link projection changes. Keep complete authored bodies intact.
    db.execute_batch(
        "DROP TABLE IF EXISTS memo_reference;
                      DROP INDEX IF EXISTS idx_reference_address;
                      DROP TABLE IF EXISTS memo_wiki_name;",
    )
    .map_err(|e| from_sqlite(&e))?;
    db.execute_batch(DDL).map_err(|e| from_sqlite(&e))?;
    let mut stmt = db
        .prepare("SELECT memo_id,source_path,lomo_read_body(body) FROM memo WHERE body IS NOT NULL")
        .map_err(|e| from_sqlite(&e))?;
    let mut rows = stmt.query([]).map_err(|e| from_sqlite(&e))?;
    while let Some(row) = rows.next().map_err(|e| from_sqlite(&e))? {
        let body: String = row.get(2).map_err(|e| from_sqlite(&e))?;
        let links = if body.contains("[[") {
            crate::content_facts::project_content_facts(&body)?.references
        } else {
            Vec::new()
        };
        replace(
            db,
            &row.get::<_, String>(0).map_err(|e| from_sqlite(&e))?,
            &row.get::<_, String>(1).map_err(|e| from_sqlite(&e))?,
            &links,
        )?;
    }
    Ok(())
}
