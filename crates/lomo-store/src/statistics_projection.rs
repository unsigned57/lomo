//! Transactional time and tag aggregates over the memo projection.

pub const STATISTICS_PROJECTION_DDL: &str = r"
CREATE TABLE IF NOT EXISTS daily_stats (
    hour_start_ms INTEGER PRIMARY KEY,
    memo_count INTEGER NOT NULL CHECK(memo_count >= 0),
    word_count INTEGER NOT NULL,
    char_count INTEGER NOT NULL
) STRICT;

CREATE TABLE IF NOT EXISTS tag_stats (
    tag_id INTEGER PRIMARY KEY REFERENCES tag(id) ON DELETE CASCADE,
    active_count INTEGER NOT NULL CHECK(active_count >= 0),
    trashed_count INTEGER NOT NULL CHECK(trashed_count >= 0)
) STRICT;

CREATE INDEX IF NOT EXISTS idx_memo_stats_active_time
    ON memo(created_at_ms) WHERE is_trashed = 0;

-- Floor division also covers documents dated before the Unix epoch.
DELETE FROM daily_stats;
INSERT INTO daily_stats
SELECT created_at_ms - ((created_at_ms % 3600000 + 3600000) % 3600000),
       COUNT(*), SUM(word_count), SUM(char_count)
FROM memo WHERE is_trashed = 0 GROUP BY 1;

DELETE FROM tag_stats;
INSERT INTO tag_stats
SELECT mt.tag_id, SUM(m.is_trashed = 0), SUM(m.is_trashed = 1)
FROM memo_tag mt JOIN memo m USING(memo_id) GROUP BY mt.tag_id;

CREATE TRIGGER IF NOT EXISTS daily_stats_insert AFTER INSERT ON memo WHEN NEW.is_trashed = 0 BEGIN
    INSERT INTO daily_stats
    VALUES(NEW.created_at_ms - ((NEW.created_at_ms % 3600000 + 3600000) % 3600000),
           1, NEW.word_count, NEW.char_count)
    ON CONFLICT(hour_start_ms) DO UPDATE SET
        memo_count = memo_count + 1,
        word_count = word_count + excluded.word_count,
        char_count = char_count + excluded.char_count;
END;

CREATE TRIGGER IF NOT EXISTS daily_stats_delete AFTER DELETE ON memo WHEN OLD.is_trashed = 0 BEGIN
    UPDATE daily_stats
    SET memo_count = memo_count - 1, word_count = word_count - OLD.word_count,
        char_count = char_count - OLD.char_count
    WHERE hour_start_ms = OLD.created_at_ms - ((OLD.created_at_ms % 3600000 + 3600000) % 3600000);
    DELETE FROM daily_stats
    WHERE hour_start_ms = OLD.created_at_ms - ((OLD.created_at_ms % 3600000 + 3600000) % 3600000)
      AND memo_count = 0;
END;

CREATE TRIGGER IF NOT EXISTS daily_stats_update AFTER UPDATE OF
    is_trashed, created_at_ms, word_count, char_count ON memo
WHEN (OLD.is_trashed, OLD.created_at_ms, OLD.word_count, OLD.char_count)
  <> (NEW.is_trashed, NEW.created_at_ms, NEW.word_count, NEW.char_count)
BEGIN
    UPDATE daily_stats
    SET memo_count = memo_count - 1, word_count = word_count - OLD.word_count,
        char_count = char_count - OLD.char_count
    WHERE OLD.is_trashed = 0
      AND hour_start_ms = OLD.created_at_ms - ((OLD.created_at_ms % 3600000 + 3600000) % 3600000);
    DELETE FROM daily_stats
    WHERE hour_start_ms = OLD.created_at_ms - ((OLD.created_at_ms % 3600000 + 3600000) % 3600000)
      AND memo_count = 0;
    INSERT INTO daily_stats
    SELECT NEW.created_at_ms - ((NEW.created_at_ms % 3600000 + 3600000) % 3600000),
           1, NEW.word_count, NEW.char_count
    WHERE NEW.is_trashed = 0
    ON CONFLICT(hour_start_ms) DO UPDATE SET
        memo_count = memo_count + 1,
        word_count = word_count + excluded.word_count,
        char_count = char_count + excluded.char_count;
END;

CREATE TRIGGER IF NOT EXISTS tag_stats_link_insert AFTER INSERT ON memo_tag BEGIN
    INSERT INTO tag_stats
    SELECT NEW.tag_id, is_trashed = 0, is_trashed = 1 FROM memo WHERE memo_id = NEW.memo_id
    ON CONFLICT(tag_id) DO UPDATE SET
        active_count = active_count + excluded.active_count,
        trashed_count = trashed_count + excluded.trashed_count;
END;

CREATE TRIGGER IF NOT EXISTS tag_stats_link_delete AFTER DELETE ON memo_tag
WHEN EXISTS(SELECT 1 FROM memo WHERE memo_id = OLD.memo_id)
BEGIN
    UPDATE tag_stats
    SET active_count = active_count - (SELECT is_trashed = 0 FROM memo WHERE memo_id = OLD.memo_id),
        trashed_count = trashed_count - (SELECT is_trashed = 1 FROM memo WHERE memo_id = OLD.memo_id)
    WHERE tag_id = OLD.tag_id;
END;

-- SQLite cascades child deletes after removing the parent row. Account for
-- those links here while the memo and its tags still exist.
CREATE TRIGGER IF NOT EXISTS tag_stats_memo_delete BEFORE DELETE ON memo BEGIN
    UPDATE tag_stats
    SET active_count = active_count - (OLD.is_trashed = 0),
        trashed_count = trashed_count - (OLD.is_trashed = 1)
    WHERE tag_id IN (SELECT tag_id FROM memo_tag WHERE memo_id = OLD.memo_id);
END;

CREATE TRIGGER IF NOT EXISTS tag_stats_memo_update AFTER UPDATE OF is_trashed ON memo
WHEN NEW.is_trashed <> OLD.is_trashed BEGIN
    UPDATE tag_stats
    SET active_count = active_count + OLD.is_trashed - NEW.is_trashed,
        trashed_count = trashed_count + NEW.is_trashed - OLD.is_trashed
    WHERE tag_id IN (SELECT tag_id FROM memo_tag WHERE memo_id = NEW.memo_id);
END;
";

use jiff::{Timestamp, tz::TimeZone};
use lomo_core::LomoError;
use rusqlite::{Connection, Row, params};

use crate::error::{from_sqlite, validation};

/// Aggregated memo facts within a single local calendar hour.
pub struct StatisticsBucket {
    pub first_ms: i64,
    pub last_ms: i64,
    pub memo_count: u64,
    pub word_count: u64,
    pub char_count: u64,
}

const HOUR_MS: i64 = 3_600_000;

fn load_exact_bounds_by_hour(
    conn: &Connection,
    exact_time_range: Option<(i64, i64)>,
) -> Result<std::collections::HashMap<i64, (i64, i64)>, LomoError> {
    let mut exact_bounds_by_hour = std::collections::HashMap::new();
    let (sql, bound_params): (&str, Vec<i64>) = if let Some((start_ms, end_ms)) = exact_time_range {
        (
            "SELECT created_at_ms - ((created_at_ms % 3600000 + 3600000) % 3600000) AS hour_bucket,
                    MIN(created_at_ms), MAX(created_at_ms)
             FROM memo INDEXED BY idx_memo_created
             WHERE is_trashed = 0 AND created_at_ms >= ?1 AND created_at_ms <= ?2
             GROUP BY hour_bucket",
            vec![
                start_ms.saturating_sub(HOUR_MS),
                end_ms.saturating_add(HOUR_MS),
            ],
        )
    } else {
        (
            "SELECT created_at_ms - ((created_at_ms % 3600000 + 3600000) % 3600000) AS hour_bucket,
                    MIN(created_at_ms), MAX(created_at_ms)
             FROM memo INDEXED BY idx_memo_created
             WHERE is_trashed = 0
             GROUP BY hour_bucket",
            Vec::new(),
        )
    };
    let mut stmt = conn.prepare(sql).map_err(|error| from_sqlite(&error))?;
    let mapped = stmt
        .query_map(rusqlite::params_from_iter(bound_params), |row| {
            Ok((
                row.get::<_, i64>(0)?,
                (row.get::<_, i64>(1)?, row.get::<_, i64>(2)?),
            ))
        })
        .map_err(|error| from_sqlite(&error))?;
    for entry in mapped {
        let (hour, minmax) = entry.map_err(|error| from_sqlite(&error))?;
        exact_bounds_by_hour.insert(hour, minmax);
    }
    Ok(exact_bounds_by_hour)
}

pub fn visit_statistics_buckets(
    conn: &Connection,
    zone: &TimeZone,
    exact_time_range: Option<(i64, i64)>,
    mut visit: impl FnMut(StatisticsBucket) -> Result<(), LomoError>,
) -> Result<(), LomoError> {
    let mut buckets = conn
        .prepare(
            "SELECT hour_start_ms, memo_count, word_count, char_count
             FROM daily_stats ORDER BY hour_start_ms",
        )
        .map_err(|error| from_sqlite(&error))?;
    // Compute per-hour min/max bounds in one grouped pass over idx_memo_created instead of
    // executing two correlated subqueries per hour bucket.
    let exact_bounds_by_hour = load_exact_bounds_by_hour(conn, exact_time_range)?;
    let mut split = conn
        .prepare(
            "SELECT created_at_ms, created_at_ms, 1, word_count, char_count FROM memo INDEXED BY idx_memo_created
             WHERE is_trashed = 0 AND created_at_ms >= ?1 AND created_at_ms < ?1 + 3600000",
        )
        .map_err(|error| from_sqlite(&error))?;
    let mut rows = buckets.query([]).map_err(|error| from_sqlite(&error))?;
    while let Some(row) = rows.next().map_err(|error| from_sqlite(&error))? {
        let hour_start_ms: i64 = row.get(0).map_err(|error| from_sqlite(&error))?;
        let memo_count = read_count(row, 1)?;
        let word_count = read_count(row, 2)?;
        let char_count = read_count(row, 3)?;
        let hour_end_ms = hour_start_ms.saturating_add(HOUR_MS - 1);
        let needs_exact_times = exact_time_range
            .is_none_or(|(start_ms, end_ms)| hour_end_ms >= start_ms && hour_start_ms <= end_ms);
        if !needs_exact_times && local_hour_is_constant_span(hour_start_ms, hour_end_ms, zone)? {
            visit(StatisticsBucket {
                first_ms: hour_start_ms,
                last_ms: hour_end_ms,
                memo_count,
                word_count,
                char_count,
            })?;
            continue;
        }
        let (first_ms, last_ms) = exact_bounds_by_hour
            .get(&hour_start_ms)
            .copied()
            .unwrap_or((hour_start_ms, hour_end_ms));
        let bucket = StatisticsBucket {
            first_ms,
            last_ms,
            memo_count,
            word_count,
            char_count,
        };
        if local_hour_is_constant_span(bucket.first_ms, bucket.last_ms, zone)? {
            visit(bucket)?;
        } else {
            let mut split_rows = split
                .query(params![hour_start_ms])
                .map_err(|error| from_sqlite(&error))?;
            while let Some(memo) = split_rows.next().map_err(|error| from_sqlite(&error))? {
                visit(read_bucket(memo)?)?;
            }
        }
    }
    Ok(())
}

fn read_count(row: &Row<'_>, index: usize) -> Result<u64, LomoError> {
    let value = row
        .get::<_, i64>(index)
        .map_err(|error| from_sqlite(&error))?;
    u64::try_from(value).map_err(|error| validation("invalid_statistics_count", &error.to_string()))
}

fn read_bucket(row: &Row<'_>) -> Result<StatisticsBucket, LomoError> {
    Ok(StatisticsBucket {
        first_ms: row.get(0).map_err(|error| from_sqlite(&error))?,
        last_ms: row.get(1).map_err(|error| from_sqlite(&error))?,
        memo_count: read_count(row, 2)?,
        word_count: read_count(row, 3)?,
        char_count: read_count(row, 4)?,
    })
}

fn local_hour_is_constant_span(
    first_ms: i64,
    last_ms: i64,
    zone: &TimeZone,
) -> Result<bool, LomoError> {
    let parse = |ms| {
        Timestamp::from_millisecond(ms)
            .map_err(|error| validation("invalid_statistics_timestamp", &error.to_string()))
    };
    let first = parse(first_ms)?;
    let last = parse(last_ms)?;
    let first_local = zone.to_datetime(first);
    let last_local = zone.to_datetime(last);
    Ok(first_local.date() == last_local.date()
        && first_local.hour() == last_local.hour()
        && zone
            .following(first)
            .next()
            .is_none_or(|transition| transition.timestamp() > last))
}
