package com.enderthor.trainerbridgeble.ble

import kotlin.math.abs

/**
 * Log markers for an app that stops acting like a live controller. 1-dec: Bestcycling froze inside, kept
 * re-sending ~301 W for over a minute instead of stepping down, and nothing in the log said so.
 * - SILENT: an app that sent [STEADY_GAPS] Set Target Power writes in a row each within [STEADY_MS] of the
 *   last (Bestcycling in ERG: one a second) goes quiet for [SILENT_MS]. Any other op ends the streak — a
 *   handshake burst or a rare re-send never qualifies.
 * - HELD: the app's ERG target stays within ±[HOLD_BAND_W] of one value for [HOLD_MS]. A long steady
 *   interval trips it too — it is a marker to look at, not an error.
 * Returns the lines to log; pure, so it is JVM-tested. Not thread-safe: callers synchronize on it.
 */
class ControlWatch {
    private class App(var lastMs: Long, var lastTargetMs: Long? = null, var shortGaps: Int = 0, var silent: Boolean = false,
                      var holdW: Int? = null, var holdSinceMs: Long = 0L, var held: Boolean = false)
    private val apps = HashMap<String, App>()

    /** Every control-point write; [targetW] for a Set Target Power, else null. */
    fun onControl(addr: String, targetW: Int?, nowMs: Long): List<String> {
        val out = ArrayList<String>(1)
        val a = apps.getOrPut(addr) { App(nowMs) }
        if (a.silent) out += "app ${addr.takeLast(5)} control resumed after ${(nowMs - a.lastMs) / 1000}s"
        a.silent = false; a.lastMs = nowMs
        val prev = a.lastTargetMs
        if (targetW == null) a.shortGaps = 0
        else { a.shortGaps = if (prev != null && nowMs - prev <= STEADY_MS) a.shortGaps + 1 else 0; a.lastTargetMs = nowMs }
        val hold = a.holdW
        if (targetW == null) a.holdW = null
        else if (hold == null || abs(targetW - hold) > HOLD_BAND_W) { a.holdW = targetW; a.holdSinceMs = nowMs; a.held = false }
        else if (!a.held && nowMs - a.holdSinceMs >= HOLD_MS) {
            a.held = true
            out += "app ${addr.takeLast(5)} target held ${(nowMs - a.holdSinceMs) / 1000}s at ~${hold}W"
        }
        return out
    }

    /** Call regularly (each trainer frame). */
    fun check(nowMs: Long): List<String> = apps.mapNotNull { (addr, a) ->
        if (a.shortGaps < STEADY_GAPS || a.silent || nowMs - a.lastMs < SILENT_MS) null
        else { a.silent = true; "app ${addr.takeLast(5)} control SILENT ${(nowMs - a.lastMs) / 1000}s (was writing every second)" }
    }

    fun forget(addr: String) { apps.remove(addr) }
    fun clear() = apps.clear()

    companion object {
        const val STEADY_MS = 2_000L
        const val STEADY_GAPS = 3
        const val SILENT_MS = 5_000L
        const val HOLD_MS = 60_000L
        const val HOLD_BAND_W = 10   // Bestcycling wobbles a held target 295-303 W
    }
}
