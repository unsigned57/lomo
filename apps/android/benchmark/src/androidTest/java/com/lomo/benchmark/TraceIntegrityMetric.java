package com.lomo.benchmark;

import androidx.benchmark.macro.Metric;
import androidx.benchmark.macro.TraceMetric;
import androidx.benchmark.traceprocessor.Row;
import androidx.benchmark.traceprocessor.TraceProcessor;
import java.util.Iterator;
import java.util.List;

/** Reject a partial capture even when AndroidX could recover some of the expected frames. */
final class TraceIntegrityMetric extends TraceMetric {
    @Override
    public List<Metric.Measurement> getMeasurements$benchmark_macro(
            Metric.CaptureInfo info, TraceProcessor.Session trace) {
        return getMeasurements(info, trace);
    }

    @Override
    public List<Metric.Measurement> getMeasurements(
            Metric.CaptureInfo info, TraceProcessor.Session trace) {
        Iterator<Row> losses = trace.query(
                "SELECT name, value FROM stats WHERE severity='data_loss' AND value>0").iterator();
        if (losses.hasNext()) {
            Row lost = losses.next();
            throw new IllegalStateException("Incomplete Perfetto capture: " + lost.get("name")
                    + "=" + lost.get("value"));
        }
        return List.of();
    }
}
