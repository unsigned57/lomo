package com.lomo.benchmark;

import static com.lomo.benchmark.LomoMacrobenchmark.TARGET_PACKAGE;
import static com.lomo.benchmark.LomoMacrobenchmark.runAsTarget;

import android.os.SystemClock;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import org.json.JSONException;
import org.json.JSONObject;

/** One same-UID request, with an atomic, invocation-specific result from the debug receiver. */
final class DeviceProbe {
    private final String operation;
    private final String run = "scroll-" + UUID.randomUUID();
    private final FutureTask<String> broadcast;

    DeviceProbe(String operation, Function<String, String> extras) {
        this.operation = operation;
        String command = "/system/bin/am broadcast --async --user 0 -p " + TARGET_PACKAGE
                + " -a " + TARGET_PACKAGE + ".PERF_PROBE --es op " + operation
                + " --es run " + run + extras.apply(run);
        // A fast sweep can complete during am's exit. Allow gestures to begin immediately.
        broadcast = new FutureTask<>(() -> runAsTarget(command));
        new Thread(broadcast, "lomo-probe-broadcast").start();
    }

    JSONObject await() {
        try {
            broadcast.get(15, TimeUnit.SECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("probe dispatch interrupted", error);
        } catch (ExecutionException | TimeoutException error) {
            throw new IllegalStateException("probe dispatch failed", error);
        }
        String result = "files/perf-probe/" + run + ".json";
        long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(90);
        do {
            String report = runAsTarget("if [ -s " + result + " ]; then cat " + result + "; fi");
            if (!report.isEmpty()) {
                JSONObject probe = decode(report);
                runAsTarget("rm " + result);
                return probe;
            }
            SystemClock.sleep(100);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new IllegalStateException(operation + " never published its result");
    }

    private JSONObject decode(String report) {
        try {
            JSONObject probe = new JSONObject(report);
            if (!"ok".equals(probe.getString("status"))
                    || !"lomo.perf-probe.v1".equals(probe.getString("schema"))
                    || !run.equals(probe.getString("run"))
                    || !operation.equals(probe.getString("op"))) {
                throw new IllegalStateException(operation + " probe failed: " + report);
            }
            return probe;
        } catch (JSONException error) {
            throw new IllegalStateException("bad " + operation + " probe: " + report, error);
        }
    }
}
