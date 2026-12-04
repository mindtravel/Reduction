package com.mindtravel.reduction.platform.android.app

import android.os.SystemClock
import android.os.Trace
import android.util.Log

/** Cold-start timings also work while the diagnostic store itself is opening. */
internal inline fun <T> startupPhase(name: String, work: () -> T): T {
    val start = SystemClock.elapsedRealtime()
    Trace.beginSection("Reduction.$name")
    return try { work() } finally {
        Trace.endSection()
        Log.i("ReductionStartup", "$name ms=${SystemClock.elapsedRealtime() - start}")
    }
}
