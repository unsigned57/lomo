package com.lomo.benchmark;

import androidx.benchmark.macro.Metric;
import androidx.benchmark.macro.TraceMetric;
import androidx.benchmark.traceprocessor.Row;
import androidx.benchmark.traceprocessor.TraceProcessor;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/** Match a typing burst to the receiving main thread before measuring the final draft write. */
public final class DraftLatencyMetric extends TraceMetric {
    static final String TYPE_PREFIX = "lomoDraftTyping_";
    static final String PERSIST = "lomoDraftVisibleOnDisk";

    enum Source { APP_KEYS, IME_TOUCHES }
    private final Source source;

    DraftLatencyMetric(Source source) {
        this.source = source;
    }

    @Override
    public List<Metric.Measurement> getMeasurements$benchmark_macro(
            Metric.CaptureInfo info, TraceProcessor.Session trace) {
        return getMeasurements(info, trace);
    }

    @Override
    public List<Metric.Measurement> getMeasurements(
            Metric.CaptureInfo info, TraceProcessor.Session trace) {
        boolean ime = source == Source.IME_TOUCHES;
        String sql = String.format(Locale.ROOT, """
                WITH spans AS (
                    SELECT s.name, s.ts, s.ts+s.dur AS finish, p.name AS process_name, t.tid=p.pid AS is_main
                    FROM slice s JOIN thread_track tt ON tt.id=s.track_id
                    JOIN thread t USING(utid) JOIN process p USING(upid)
                    WHERE s.dur > 0 AND (s.name GLOB '%1$s*' OR s.name='%2$s'
                       OR s.name GLOB 'lomoDraftSaveRequest_*'
                       OR s.name GLOB 'dispatchInputEvent %3$s ACTION_DOWN*'
                       OR s.name GLOB 'dispatchInputEvent %3$s ACTION_UP*')
                ), burst AS (
                    SELECT CAST(substr(typing.name, length('%1$s') + 1) AS INT) AS expected,
                           typing.ts AS start, draft.ts AS last_key, draft.finish AS finish
                    FROM spans typing JOIN spans draft ON draft.ts >= typing.ts AND draft.finish <= typing.finish
                    WHERE typing.process_name='com.lomo.benchmark.test' AND typing.name GLOB '%1$s*'
                      AND draft.process_name=typing.process_name AND draft.name='%2$s'
                ), keys AS (
                    SELECT k.ts AS pressed, k.name, row_number() OVER (ORDER BY k.ts) AS ordinal
                    FROM spans k JOIN burst b ON k.ts >= b.start AND k.finish <= b.finish
                    WHERE k.process_name='%4$s' AND k.is_main
                      AND k.name GLOB 'dispatchInputEvent %3$s *'
                ), presses AS (
                    SELECT d.pressed, u.pressed AS released, d.pressed - lag(d.pressed) OVER (ORDER BY d.pressed) AS interval_ns
                    FROM keys d JOIN keys u ON u.ordinal=d.ordinal+1
                    WHERE d.ordinal %% 2=1 AND d.name GLOB 'dispatchInputEvent %3$s ACTION_DOWN*'
                      AND u.name GLOB 'dispatchInputEvent %3$s ACTION_UP*'
                ), requests AS (
                    SELECT b.*, r.ts AS requested
                    FROM burst b JOIN spans r ON r.ts >= b.last_key AND r.ts < b.finish
                    WHERE r.process_name='com.lomo.app' AND r.is_main
                      AND r.name=('lomoDraftSaveRequest_' || b.expected)
                )
                SELECT expected, count(*) AS delivered, (SELECT count(*) FROM keys) AS events,
                       sum(pressed >= last_key) AS final_presses,
                       finish-last_key AS total, max(pressed)-last_key AS delivery,
                       max(released)-max(pressed) AS held, requested-max(released) AS after_release,
                       requested-max(pressed) AS to_request, finish-requested AS after_request,
                       finish-max(pressed) AS persisted,
                       avg(interval_ns) AS average_ns, max(interval_ns) AS maximum_ns
                FROM requests CROSS JOIN presses GROUP BY start, last_key, requested, finish, expected
                """, TYPE_PREFIX, PERSIST, ime ? "MotionEvent" : "KeyEvent",
                ime ? LatinImeKeyboard.PACKAGE : LomoMacrobenchmark.TARGET_PACKAGE);
        Iterator<Row> rows = trace.query(sql).iterator();
        if (!rows.hasNext()) throw new IllegalStateException("Missing input pairs or draft save request");
        Row row = rows.next();
        int delivered = ((Number) row.get("delivered")).intValue();
        if (rows.hasNext() || delivered < 2 || delivered != ((Number) row.get("expected")).intValue()
                || delivered * 2 != ((Number) row.get("events")).intValue()
                || ((Number) row.get("to_request")).longValue() <= 0
                || ((Number) row.get("final_presses")).intValue() != 1) {
            throw new IllegalStateException("Draft keystroke count or final key does not match the typing interval");
        }
        List<Metric.Measurement> result = new ArrayList<>(List.of(
                new Metric.Measurement("draftTypedCharacters", (double) delivered),
                duration(row, "average_ns", "draftMeanKeyIntervalMs"),
                duration(row, "maximum_ns", "draftMaxKeyIntervalMs"),
                duration(row, "total", "draftVisibleOnDiskFirstMs"),
                duration(row, "delivery", "draftKeyDispatchMs"),
                duration(row, "to_request", "draftDispatchToRequestMs"),
                duration(row, "after_request", "draftRequestToDiskMs"),
                duration(row, "persisted", "draftDispatchToDiskMs")));
        if (ime) {
            if (((Number) row.get("held")).longValue() <= 0 || ((Number) row.get("after_release")).longValue() <= 0) {
                throw new IllegalStateException("Final IME touch did not finish before the draft save");
            }
            result.add(duration(row, "held", "draftImeTouchDurationMs"));
            result.add(duration(row, "after_release", "draftImeReleaseToRequestMs"));
        }
        return result;
    }

    private static Metric.Measurement duration(Row row, String column, String name) {
        return new Metric.Measurement(name, ((Number) row.get(column)).doubleValue() / 1_000_000.0);
    }
}
