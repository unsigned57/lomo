package com.lomo.benchmark;

import static com.lomo.benchmark.LomoMacrobenchmark.TARGET_PACKAGE;
import static com.lomo.benchmark.LomoMacrobenchmark.arg;

import android.graphics.Rect;
import android.os.Trace;
import androidx.benchmark.macro.Metric;
import androidx.benchmark.macro.TraceMetric;
import androidx.benchmark.traceprocessor.Row;
import androidx.benchmark.traceprocessor.TraceProcessor;
import androidx.test.uiautomator.UiDevice;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import org.json.JSONException;
import org.json.JSONObject;

/** One independent, verified background workload per foreground scroll. */
enum BackgroundProbe {
    RECONCILE("rebuild", 32, "reconcile_ms", "lomoProbeRebuild", "reconcileOverlapMs"),
    SYNC("sync_cycle", 2, "cycle_ms", "lomoProbeSync", "syncOverlapMs"),
    SWEEP("media_sweep", 1, "sweep_ms", "lomoProbeMediaSweep", "mediaSweepOverlapMs");

    private static final int SWIPES = 8;
    private final String operation;
    private final int samples;
    private final String timings;
    private final String workSection;
    private final String overlapMetric;

    BackgroundProbe(String operation, int samples, String timings, String workSection, String overlapMetric) {
        this.operation = operation;
        this.samples = samples;
        this.timings = timings;
        this.workSection = workSection;
        this.overlapMetric = overlapMetric;
    }

    void scroll(UiDevice device, Rect bounds) {
        DeviceProbe probe = new DeviceProbe(operation, run -> " --es samples " + samples + extras(run));
        int x = bounds.centerX();
        int inset = bounds.height() / 6;
        // Use the same number of gestures irrespective of how long the worker runs.
        for (int i = 0; i < SWIPES; i++) {
            Trace.beginSection("lomoForegroundScroll");
            try {
                if (!device.swipe(x, bounds.bottom - inset, x, bounds.top + inset, 40)) {
                    throw new IllegalStateException("failed to inject feed gesture");
                }
            } finally {
                Trace.endSection();
            }
        }
        verifyResult(probe.await());
    }

    private String extras(String run) {
        if (this == RECONCILE) return "";
        String directory = this == SWEEP ? "lomo-perf-sweep" : "lomo-perf-direct";
        String root = "/data/user/0/" + TARGET_PACKAGE + "/files/" + directory;
        if (!root.equals(arg("workspaceRoot", null))) {
            throw new IllegalArgumentException(operation + " requires the private Direct corpus");
        }
        String workspace = " --es workspace " + root;
        if (this == SWEEP) return workspace;
        int port = Integer.parseInt(fixtureValue("fixturePort"));
        if (port < 1 || port > 65535) throw new IllegalArgumentException("invalid fixture port");
        return workspace + " --es backend s3 --es endpoint http://127.0.0.1:" + port + "/"
                + " --es bucket " + fixtureValue("fixtureBucket")
                + " --es region " + fixtureValue("fixtureRegion")
                + " --es identity " + fixtureValue("fixtureIdentity")
                + " --es secret " + fixtureValue("fixtureSecret")
                + " --es dataset lomo-perf-dataset --es prefix " + run + "/";
    }

    private static String fixtureValue(String name) {
        String value = arg(name, "");
        if (!value.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
            throw new IllegalArgumentException("invalid fixture argument " + name);
        }
        return value;
    }

    private void verifyResult(JSONObject probe) {
        try {
            if (probe.getJSONObject("metrics").getJSONArray(timings).length() != samples) {
                throw new IllegalStateException(operation + " has incomplete samples: " + probe);
            }
            JSONObject facts = probe.getJSONObject("facts");
            if (this == SYNC && (!"s3".equals(facts.getString("backend"))
                    || facts.getJSONObject("cycleStatus").getInt("localEntryCount") != 24)) {
                throw new IllegalStateException("Unexpected sync inventory: " + facts);
            }
            if (this == SWEEP && (facts.getInt("protected") != 96 || facts.getInt("moved") != 1)) {
                throw new IllegalStateException("Unexpected sweep result: " + facts);
            }
        } catch (JSONException error) {
            throw new IllegalStateException("bad " + operation + " probe: " + probe, error);
        }
    }

    Metric metric() {
        return new TraceMetric() {
            @Override
            public List<Metric.Measurement> getMeasurements$benchmark_macro(
                    Metric.CaptureInfo captureInfo, TraceProcessor.Session traceSession) {
                return getMeasurements(captureInfo, traceSession);
            }

            @Override
            public List<Metric.Measurement> getMeasurements(
                    Metric.CaptureInfo captureInfo, TraceProcessor.Session traceSession) {
                Iterator<Row> rows = traceSession.query(overlapQuery()).iterator();
                List<Double> frames = new ArrayList<>();
                double overlap = 0;
                while (rows.hasNext()) {
                    Row row = rows.next();
                    Number ns = (Number) row.get("duration_ns");
                    if (ns == null || ns.longValue() <= 0) {
                        throw new IllegalStateException(operation + " did not overlap a foreground swipe");
                    }
                    double millis = ns.doubleValue() / 1_000_000.0;
                    if (((Number) row.get("kind")).intValue() == 0) overlap = millis;
                    else frames.add(millis);
                }
                if (overlap <= 0 || frames.isEmpty()) {
                    throw new IllegalStateException("Missing workload, swipe, app motion or frame evidence for "
                            + operation);
                }
                return List.of(new Metric.Measurement(overlapMetric, overlap),
                        new Metric.Measurement("underLoadDoFrameMs", frames));
            }
        };
    }

    // Count a complete main-thread callback once if it intersects any actual gesture/work
    // intersection. A single callback can span several rebuilds or swipe boundaries.
    private String overlapQuery() {
        return String.format(Locale.ROOT, """
                WITH spans AS (
                    SELECT s.id, s.name, s.ts, s.ts + s.dur AS finish,
                           t.tid = p.pid AS is_main, p.name AS process_name
                    FROM slice s JOIN thread_track tt ON tt.id = s.track_id
                    JOIN thread t USING (utid) JOIN process p USING (upid)
                    WHERE s.dur > 0 AND (s.name IN ('%1$s', 'lomoForegroundScroll')
                        OR s.name GLOB 'dispatchInputEvent MotionEvent ACTION_MOVE*'
                        OR (s.depth = 0 AND s.name GLOB 'Choreographer#doFrame*'))
                ), work AS (
                    SELECT * FROM spans WHERE name = '%1$s' AND process_name = '%2$s'
                ), scroll AS (
                    SELECT * FROM spans WHERE name = 'lomoForegroundScroll'
                        AND process_name = 'com.lomo.benchmark.test'
                ), intervals AS (
                    SELECT MAX(work.ts, scroll.ts) AS lo, MIN(work.finish, scroll.finish) AS hi
                    FROM work JOIN scroll
                        ON work.ts < scroll.finish AND scroll.ts < work.finish
                ), frames AS (
                    SELECT DISTINCT f.id, f.finish - f.ts AS elapsed
                    FROM intervals i JOIN spans f ON f.ts < i.hi AND f.finish > i.lo
                    WHERE f.is_main AND f.process_name = '%2$s' AND f.name GLOB 'Choreographer#doFrame*'
                )
                SELECT 0 AS kind, SUM(hi - lo) AS duration_ns FROM intervals
                HAVING (SELECT count(*) FROM work) = %3$d AND (SELECT count(*) FROM scroll) = %4$d
                  AND EXISTS (
                    SELECT 1 FROM intervals i JOIN spans m ON m.ts >= i.lo AND m.ts < i.hi
                    WHERE m.is_main AND m.process_name = '%2$s'
                      AND m.name GLOB 'dispatchInputEvent MotionEvent ACTION_MOVE*'
                  )
                UNION ALL SELECT 1, elapsed FROM frames
                """, workSection, TARGET_PACKAGE, samples, SWIPES);
    }
}
