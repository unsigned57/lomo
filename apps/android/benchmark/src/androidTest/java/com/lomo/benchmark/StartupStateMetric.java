package com.lomo.benchmark;

import androidx.benchmark.macro.Metric;
import androidx.benchmark.macro.StartupMode;
import androidx.benchmark.macro.TraceMetric;
import androidx.benchmark.traceprocessor.Row;
import androidx.benchmark.traceprocessor.TraceProcessor;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** Use the platform launch, not the requested mode, to identify the measured activity. */
final class StartupStateMetric extends TraceMetric {
    enum Content { MAIN, INDEXED, ONBOARDING }
    private final Content content;

    StartupStateMetric(Content content) {
        this.content = content;
    }

    @Override
    public List<Metric.Measurement> getMeasurements$benchmark_macro(
            Metric.CaptureInfo info, TraceProcessor.Session trace) {
        return getMeasurements(info, trace);
    }

    @Override
    public List<Metric.Measurement> getMeasurements(
            Metric.CaptureInfo info, TraceProcessor.Session trace) {
        // An in-process trace can contain older activity events. Onboarding can also
        // resume the activity again later, after the system document picker returns.
        String sql = """
                INCLUDE PERFETTO MODULE android.startup.startups;
                WITH launch AS (
                    SELECT startup_type, ts FROM android_startups
                    WHERE package='com.lomo.app' ORDER BY ts LIMIT 1
                ), events AS (
                    SELECT s.name, s.ts, s.dur, t.tid=p.pid AS is_main, p.upid
                    FROM slice s JOIN thread_track tt ON tt.id=s.track_id
                    JOIN thread t USING(utid) JOIN process p USING(upid)
                    WHERE p.name='com.lomo.app' AND s.dur > 0 AND s.name IN (
                        'activityResume', 'lomoMemoPageInitial', 'reportFullyDrawn() for ComponentActivity')
                ), resumed AS (
                    SELECT e.upid, e.ts, l.startup_type, l.ts AS origin
                    FROM launch l JOIN events e ON e.ts > l.ts
                    WHERE e.name='activityResume' AND e.is_main ORDER BY e.ts LIMIT 1
                )
                SELECT r.startup_type, r.ts-r.origin AS resume,
                       sum(e.name='reportFullyDrawn() for ComponentActivity' AND e.is_main) AS reports,
                       min(CASE WHEN e.name='reportFullyDrawn() for ComponentActivity' AND e.is_main THEN e.ts END)
                         - min(CASE WHEN e.name='lomoMemoPageInitial' THEN e.ts+e.dur END) AS after_page
                FROM resumed r JOIN events e ON e.upid=r.upid AND e.ts >= r.origin
                GROUP BY r.startup_type, r.ts, r.origin
                """;
        Iterator<Row> rows = trace.query(sql).iterator();
        if (!rows.hasNext()) throw new IllegalStateException("No platform launch and app resume");
        Row row = rows.next();
        StartupMode mode = Objects.requireNonNull(info.getStartupMode());
        String expected = mode.name().toLowerCase(Locale.ROOT);
        if (!expected.equals(row.get("startup_type"))) {
            throw new IllegalStateException("Expected " + expected + " launch, observed " + row.get("startup_type"));
        }
        Iterator<Row> activities = trace.query("SELECT DISTINCT package FROM android_startups").iterator();
        while (activities.hasNext()) {
            Object app = activities.next().get("package");
            if (!info.getTargetPackageName().equals(app)
                    && !(content == Content.ONBOARDING && LomoMacrobenchmark.DOCUMENTS_UI.equals(app))) {
                throw new IllegalStateException("Another activity interrupted startup: " + app);
            }
        }
        int reports = ((Number) row.get("reports")).intValue();
        if (reports != (mode == StartupMode.HOT ? 0 : 1)) {
            throw new IllegalStateException("Unexpected fully drawn reports for " + mode + ": " + reports);
        }
        Metric.Measurement resume = new Metric.Measurement(expected + "StartToResumeMs",
                ((Number) row.get("resume")).doubleValue() / 1_000_000.0);
        if (mode != StartupMode.COLD || content != Content.INDEXED) return List.of(resume);
        if (!(row.get("after_page") instanceof Number afterPage) || afterPage.longValue() <= 0) {
            throw new IllegalStateException("Indexed cold start needs one fully drawn report after the first page");
        }
        return List.of(resume, new Metric.Measurement("initialPageToReportMs", afterPage.doubleValue() / 1_000_000.0));
    }
}
