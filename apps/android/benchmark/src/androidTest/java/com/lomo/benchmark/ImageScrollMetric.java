package com.lomo.benchmark;

import androidx.benchmark.macro.Metric;
import androidx.benchmark.macro.TraceMetric;
import androidx.benchmark.traceprocessor.Row;
import androidx.benchmark.traceprocessor.TraceProcessor;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/** Match the opening action and every ordered swipe with input received on the app main thread. */
final class ImageScrollMetric extends TraceMetric {
    static final String GALLERY_OPEN = "lomoGalleryFirstImage";
    static final String GALLERY_SCROLL = "lomoGalleryScroll";
    static final String GALLERY_FORWARD = "lomoGalleryForward";
    static final String GALLERY_BACK = "lomoGalleryBack";
    static final String FEED_OPEN = "lomoFeedFirstImage";
    static final String FEED_SCROLL = "lomoFeedScroll";
    static final String FEED_FORWARD = "lomoFeedForward";
    static final String FEED_BACK = "lomoFeedBack";

    enum Entry { GALLERY, FEED_LAUNCH, FEED_RETURN }

    private final Entry entry;

    ImageScrollMetric(Entry entry) {
        this.entry = entry;
    }

    @Override
    public List<Metric.Measurement> getMeasurements$benchmark_macro(
            Metric.CaptureInfo info, TraceProcessor.Session trace) {
        return getMeasurements(info, trace);
    }

    @Override
    public List<Metric.Measurement> getMeasurements(
            Metric.CaptureInfo info, TraceProcessor.Session trace) {
        boolean gallery = entry == Entry.GALLERY;
        String open = gallery ? GALLERY_OPEN : FEED_OPEN;
        String scroll = gallery ? GALLERY_SCROLL : FEED_SCROLL;
        String forward = gallery ? GALLERY_FORWARD : FEED_FORWARD;
        String back = gallery ? GALLERY_BACK : FEED_BACK;
        String prefix = gallery ? "gallery" : "feed";
        String query = String.format(Locale.ROOT, """
                WITH spans AS (
                    SELECT s.ts, s.ts+s.dur AS finish, s.name, p.name AS process_name, t.tid=p.pid AS is_main
                    FROM slice s JOIN thread_track tt ON tt.id=s.track_id
                    JOIN thread t USING(utid) JOIN process p USING(upid)
                    WHERE s.dur>0 AND (s.name IN ('%1$s','%2$s','%3$s','%4$s')
                        OR s.name GLOB 'dispatchInputEvent MotionEvent ACTION_*')
                )
                SELECT g.name, g.ts, g.finish,
                       sum(m.name GLOB '*ACTION_DOWN*') AS downs, sum(m.name GLOB '*ACTION_UP*') AS ups,
                       sum(m.name GLOB '*ACTION_MOVE*') AS moves, count(m.name) AS events,
                       min(m.ts) AS start_input, max(m.ts) AS end_input,
                       min(CASE WHEN m.name GLOB '*ACTION_DOWN*' THEN m.ts END) AS pressed,
                       min(CASE WHEN m.name GLOB '*ACTION_UP*' THEN m.ts END) AS released
                FROM spans g LEFT JOIN spans m ON m.ts>=g.ts AND m.ts<g.finish
                  AND m.process_name='com.lomo.app' AND m.is_main
                  AND m.name GLOB 'dispatchInputEvent MotionEvent ACTION_*'
                WHERE g.process_name='com.lomo.benchmark.test'
                  AND (g.name='%1$s' OR (g.name IN ('%2$s','%3$s') AND EXISTS (
                      SELECT 1 FROM spans f WHERE f.process_name=g.process_name
                        AND f.name='%4$s' AND g.ts>=f.ts AND g.finish<=f.finish)))
                GROUP BY g.ts,g.finish,g.name ORDER BY g.ts
                """, open, forward, back, scroll);
        Iterator<Row> gestures = trace.query(query).iterator();
        if (!gestures.hasNext()) throw new IllegalStateException("Missing image entry interval");
        Row first = gestures.next();
        if (!open.equals(first.get("name"))) throw new IllegalStateException("Missing " + open);
        List<Metric.Measurement> result = new ArrayList<>();
        if (entry == Entry.FEED_LAUNCH) {
            if (number(first, "events") != 0) throw new IllegalStateException("Input during cold feed launch");
        } else {
            requireGesture(first, false);
            long release = number(first, "released");
            result.add(new Metric.Measurement(prefix + "TapDeliveryMs", (release - number(first, "ts")) / 1_000_000.0));
            result.add(new Metric.Measurement(prefix + "ReleaseToImageMs", (number(first, "finish") - release) / 1_000_000.0));
        }
        List<String> sequence = gallery ? List.of(forward, forward, forward, back, back)
                : List.of(forward, forward, back, back);
        long previous = number(first, "finish");
        for (String expected : sequence) {
            if (!gestures.hasNext()) throw new IllegalStateException("Swipe missing: " + expected);
            Row row = gestures.next();
            if (!expected.equals(row.get("name")) || number(row, "ts") < previous) {
                throw new IllegalStateException("Unexpected gesture order for " + expected);
            }
            requireGesture(row, true);
            previous = number(row, "finish");
        }
        if (gestures.hasNext()) throw new IllegalStateException("Unexpected extra image gestures");
        result.add(new Metric.Measurement(prefix + "ScrollDoFrameMs", scrollCallbacks(trace, scroll)));
        return result;
    }

    private static void requireGesture(Row row, boolean swipe) {
        if (number(row, "events") < 2 || number(row, "downs") != 1 || number(row, "ups") != 1
                || number(row, "events") != number(row, "moves") + 2
                || (swipe && number(row, "moves") == 0) || number(row, "pressed") >= number(row, "released")
                || number(row, "pressed") != number(row, "start_input")
                || number(row, "released") != number(row, "end_input")) {
            throw new IllegalStateException("Expected a single complete gesture during " + row.get("name"));
        }
    }

    private static long number(Row row, String field) {
        return ((Number) row.get(field)).longValue();
    }

    private static List<Double> scrollCallbacks(TraceProcessor.Session trace, String section) {
        String query = String.format(Locale.ROOT, """
                SELECT f.dur AS ns FROM slice f
                JOIN thread_track tt ON tt.id = f.track_id
                JOIN thread t USING (utid) JOIN process p USING (upid)
                WHERE p.name='com.lomo.app' AND t.tid=p.pid
                  AND f.name GLOB 'Choreographer#doFrame*' AND f.depth=0 AND f.dur>0
                  AND EXISTS (
                      SELECT 1 FROM slice s JOIN thread_track track ON track.id=s.track_id
                      JOIN thread worker USING(utid) JOIN process runner USING(upid)
                      WHERE runner.name='com.lomo.benchmark.test' AND s.name='%s'
                        AND f.ts>=s.ts AND f.ts<s.ts+s.dur)
                ORDER BY f.ts
                """, section);
        Iterator<Row> frames = trace.query(query).iterator();
        List<Double> samples = new ArrayList<>();
        while (frames.hasNext()) samples.add(number(frames.next(), "ns") / 1_000_000.0);
        if (samples.isEmpty()) throw new IllegalStateException("No frames during " + section);
        return samples;
    }
}
