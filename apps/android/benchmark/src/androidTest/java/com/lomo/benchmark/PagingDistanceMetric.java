package com.lomo.benchmark;

import androidx.benchmark.macro.Metric;
import androidx.benchmark.macro.TraceMetric;
import androidx.benchmark.traceprocessor.Row;
import androidx.benchmark.traceprocessor.TraceProcessor;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/** Require both visible progress and actual forward cursor reads before the return gesture. */
public final class PagingDistanceMetric extends TraceMetric {
    static final int MIN_ROWS = 90;
    static final int SWIPES_PER_BURST = 4;
    static final int MAX_BURSTS = 16;
    static final String FORWARD = "lomoPagingForwardSwipe";
    static final String BACK = "lomoPagingBackSwipe";
    static final String RETURN_PREFIX = "lomoPagingReturnAfter_";
    private static final String APPEND = "lomoMemoPageAppend";

    @Override
    public List<Metric.Measurement> getMeasurements$benchmark_macro(
            Metric.CaptureInfo info, TraceProcessor.Session trace) {
        return getMeasurements(info, trace);
    }

    @Override
    public List<Metric.Measurement> getMeasurements(
            Metric.CaptureInfo info, TraceProcessor.Session trace) {
        String sql = String.format(Locale.ROOT, """
                WITH spans AS (
                    SELECT s.name, s.ts, s.ts + s.dur AS finish, p.name AS process_name, t.tid = p.pid AS is_main
                    FROM slice s JOIN thread_track tt ON tt.id = s.track_id
                    JOIN thread t USING (utid) JOIN process p USING (upid)
                    WHERE s.dur > 0 AND (s.name IN ('%1$s', '%2$s', '%5$s') OR s.name GLOB '%3$s*'
                        OR s.name GLOB 'dispatchInputEvent MotionEvent ACTION_MOVE*')
                )
                SELECT g.name, g.ts, g.finish, g.is_main, EXISTS (
                    SELECT 1 FROM spans m WHERE m.process_name = '%4$s' AND m.is_main
                      AND m.name GLOB 'dispatchInputEvent MotionEvent ACTION_MOVE*'
                      AND m.ts >= g.ts AND m.ts < g.finish
                ) AS moved
                FROM spans g
                WHERE (g.process_name = 'com.lomo.benchmark.test'
                       AND (g.name IN ('%1$s', '%2$s') OR g.name GLOB '%3$s*'))
                   OR (g.process_name = '%4$s' AND g.name = '%5$s')
                ORDER BY g.ts
                """, FORWARD, BACK, RETURN_PREFIX, LomoMacrobenchmark.TARGET_PACKAGE, APPEND);
        Iterator<Row> gestures = trace.query(sql).iterator();
        int forward = 0;
        int back = 0;
        int distance = 0;
        List<Double> appends = new ArrayList<>();
        long lastAppendEnd = 0;
        while (gestures.hasNext()) {
            Row row = gestures.next();
            String name = (String) row.get("name");
            if (APPEND.equals(name)) {
                if (forward > 0 && distance == 0) {
                    if (((Number) row.get("is_main")).intValue() != 0) {
                        throw new IllegalStateException("Forward cursor read on the app main thread");
                    }
                    long finish = ((Number) row.get("finish")).longValue();
                    lastAppendEnd = Math.max(lastAppendEnd, finish);
                    appends.add((finish - ((Number) row.get("ts")).longValue()) / 1_000_000.0);
                }
                continue;
            }
            if (((Number) row.get("moved")).intValue() != 1) {
                throw new IllegalStateException("No app motion during " + name);
            }
            if (FORWARD.equals(name) && distance == 0) {
                forward++;
            } else if (name.startsWith(RETURN_PREFIX) && distance == 0) {
                if (appends.size() < 3 || lastAppendEnd > ((Number) row.get("ts")).longValue()) {
                    throw new IllegalStateException("Incomplete forward cursor reads before return: " + appends);
                }
                distance = Integer.parseInt(name.substring(RETURN_PREFIX.length()));
                if (distance < MIN_ROWS) throw new IllegalStateException("Invalid paging distance: " + distance);
            } else if (BACK.equals(name) && distance >= MIN_ROWS) {
                back++;
            } else {
                throw new IllegalStateException("Unexpected paging gesture: " + name);
            }
        }
        if (distance < MIN_ROWS || forward < SWIPES_PER_BURST || forward % SWIPES_PER_BURST != 0
                || forward > MAX_BURSTS * SWIPES_PER_BURST || back != SWIPES_PER_BURST) {
            throw new IllegalStateException("Invalid paging measurement. Distance " + distance
                    + ", forward swipes " + forward + ", return swipes " + back);
        }
        return List.of(new Metric.Measurement("pagingRowsAdvanced", (double) distance),
                new Metric.Measurement("pagingAppendNativeMs", appends));
    }
}
