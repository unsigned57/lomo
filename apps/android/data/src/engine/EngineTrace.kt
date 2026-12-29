package com.lomo.data.engine

import android.os.Build
import android.os.Trace

/** Synchronous engine work only. Setup, fixture I/O and result polling are outside the trace. */
internal inline fun <T> traceEngineWork(section: String, work: () -> T): T {
    // The host JVM can load the engine but has no Android runtime (SDK_INT is zero).
    // Before Q the platform filters disabled sections inside beginSection itself.
    val tracing = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Trace.isEnabled() else Build.VERSION.SDK_INT > 0
    if (tracing) Trace.beginSection(section)
    return try {
        work()
    } finally {
        if (tracing) Trace.endSection()
    }
}
