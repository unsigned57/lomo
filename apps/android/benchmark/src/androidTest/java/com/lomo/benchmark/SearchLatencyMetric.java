package com.lomo.benchmark;

import androidx.benchmark.macro.Metric;
import androidx.benchmark.macro.TraceMetric;
import androidx.benchmark.traceprocessor.Row;
import androidx.benchmark.traceprocessor.TraceProcessor;
import java.util.Iterator;
import java.util.List;

/** Split the first observed fuzzy hit without counting input, debounce or polling as query time. */
public final class SearchLatencyMetric extends TraceMetric {
    @Override
    public List<Metric.Measurement> getMeasurements$benchmark_macro(
            Metric.CaptureInfo info, TraceProcessor.Session trace) {
        return getMeasurements(info, trace);
    }

    @Override
    public List<Metric.Measurement> getMeasurements(
            Metric.CaptureInfo info, TraceProcessor.Session trace) {
        String sql = """
                WITH spans AS (
                    SELECT s.name, s.ts, s.ts+s.dur AS finish, s.dur, p.name AS process_name,
                           t.tid=p.pid AS is_main
                    FROM slice s JOIN thread_track tt ON tt.id=s.track_id
                    JOIN thread t USING(utid) JOIN process p USING(upid)
                    WHERE s.dur > 0
                      AND (s.name IN ('lomoFirstFuzzyHit', 'lomoSearchPage', 'lomoFuzzyResultDraw', 'lomoSearchWarmup')
                           OR s.name GLOB 'dispatchInputEvent KeyEvent ACTION_DOWN*')
                )
                SELECT hit.dur AS total, page.ts-hit.ts AS before_query, page.dur AS native_page,
                       keypress.ts-hit.ts AS delivery, page.ts-keypress.ts AS dispatch_query,
                       max(0,min(page.finish,warm.finish)-max(page.ts,warm.ts)) AS overlap,
                       draw.finish-page.finish AS to_draw, hit.finish-draw.finish AS to_observer
                FROM spans hit JOIN spans page ON page.ts >= hit.ts AND page.finish <= hit.finish
                JOIN spans keypress ON keypress.ts >= hit.ts AND keypress.ts <= page.ts
                JOIN spans draw ON draw.ts >= page.finish AND draw.finish <= hit.finish
                JOIN spans warm ON warm.process_name=page.process_name AND warm.name='lomoSearchWarmup'
                WHERE hit.process_name='com.lomo.benchmark.test' AND hit.name='lomoFirstFuzzyHit'
                  AND page.process_name='com.lomo.app' AND page.name='lomoSearchPage'
                  AND keypress.process_name='com.lomo.app' AND keypress.is_main
                  AND keypress.name GLOB 'dispatchInputEvent KeyEvent ACTION_DOWN*'
                  AND draw.process_name='com.lomo.app' AND draw.is_main AND draw.name='lomoFuzzyResultDraw'
                ORDER BY page.ts, draw.ts, warm.ts, keypress.ts LIMIT 1
                """;
        Iterator<Row> rows = trace.query(sql).iterator();
        if (!rows.hasNext()) {
            throw new IllegalStateException("Missing ordered query and first-result draw inside the input interval");
        }
        Row row = rows.next();
        return List.of(
                duration(row, "total", "firstFuzzyHitFirstMs"),
                duration(row, "before_query", "firstFuzzyToQueryMs"),
                duration(row, "delivery", "firstFuzzyKeyDispatchMs"),
                duration(row, "dispatch_query", "firstFuzzyDispatchToQueryMs"),
                duration(row, "native_page", "firstFuzzyNativePageMs"),
                duration(row, "overlap", "firstFuzzyWarmupOverlapMs"),
                duration(row, "to_draw", "firstFuzzyQueryToDrawMs"),
                duration(row, "to_observer", "firstFuzzyDrawToObserverMs"));
    }

    private static Metric.Measurement duration(Row row, String column, String name) {
        return new Metric.Measurement(name, ((Number) row.get(column)).doubleValue() / 1_000_000.0);
    }
}
