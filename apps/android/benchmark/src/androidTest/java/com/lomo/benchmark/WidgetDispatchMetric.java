package com.lomo.benchmark;

import androidx.benchmark.macro.Metric;
import androidx.benchmark.macro.TraceMetric;
import androidx.benchmark.traceprocessor.Row;
import androidx.benchmark.traceprocessor.TraceProcessor;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/** A live widget process can outlast the previous iteration. Require this broadcast to reach it. */
final class WidgetDispatchMetric extends TraceMetric {
    static final String SECTION = "lomoWidgetBroadcast";

    @Override
    public List<Metric.Measurement> getMeasurements$benchmark_macro(
            Metric.CaptureInfo info, TraceProcessor.Session trace) {
        return getMeasurements(info, trace);
    }

    @Override
    public List<Metric.Measurement> getMeasurements(
            Metric.CaptureInfo info, TraceProcessor.Session trace) {
        String sql = String.format(Locale.ROOT, """
                WITH events AS (
                    SELECT s.name, s.ts, s.dur, p.name AS process_name, t.tid=p.pid AS is_main
                    FROM slice s JOIN thread_track tt ON tt.id=s.track_id
                    JOIN thread t USING(utid) JOIN process p USING(upid)
                    WHERE s.dur>0 AND s.name IN ('%s', 'broadcastReceiveComp: %s')
                )
                SELECT receiver.dur AS elapsed
                FROM events sender JOIN events receiver ON receiver.ts>=sender.ts
                  AND receiver.ts+receiver.dur<=sender.ts+sender.dur
                WHERE sender.process_name='com.lomo.benchmark.test' AND sender.name='%s'
                  AND receiver.process_name='com.lomo.app:widget' AND receiver.is_main
                  AND receiver.name='broadcastReceiveComp: %s'
                """, SECTION, LomoMacrobenchmark.WIDGET_PING_ACTION,
                SECTION, LomoMacrobenchmark.WIDGET_PING_ACTION);
        Iterator<Row> rows = trace.query(sql).iterator();
        if (!rows.hasNext()) throw new IllegalStateException("Widget broadcast was not received");
        long elapsed = ((Number) rows.next().get("elapsed")).longValue();
        if (rows.hasNext()) throw new IllegalStateException("Ambiguous widget broadcast delivery");
        return List.of(new Metric.Measurement("widgetReceiverMs", elapsed / 1_000_000.0));
    }
}
