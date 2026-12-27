package com.enderthor.trainerbridgeble.metrics

import java.io.File
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * The learning half of KDouble's Coupling (karoo-dual `datatype/coupling/CouplingModel.kt`, docs/coupling.md),
 * same constants: the rider's own HR line, from the summaries of their last [HISTORY] sessions on this bridge.
 * It learns apart from KDouble (other app, other files), and every session here is indoor.
 */
data class RideSummary(
    val n: Double, val xMean: Double, val yMean: Double,
    val sxx: Double, val sxy: Double, val syy: Double, val ftp: Int, val endEpochMs: Long,
) {
    fun varOk() = n > 0 && sqrt(sxx / n) >= 0.10 * ftp
    /** One ride never counts for more than an hour of samples. */
    fun capped(): RideSummary = if (n <= N_CAP) this else (N_CAP / n).let { k -> copy(n = n * k, sxx = sxx * k, sxy = sxy * k, syy = syy * k) }
    /** Both as one ride (pooled moments): the two halves of a session split by a master off/on or a restart. */
    operator fun plus(o: RideSummary): RideSummary {
        val m = n + o.n; val dx = o.xMean - xMean; val dy = o.yMean - yMean; val k = n * o.n / m
        return RideSummary(m, xMean + dx * o.n / m, yMean + dy * o.n / m, sxx + o.sxx + k * dx * dx, sxy + o.sxy + k * dx * dy,
            syy + o.syy + k * dy * dy, o.ftp, maxOf(endEpochMs, o.endEpochMs))
    }
    fun encode() = listOf(n, xMean, yMean, sxx, sxy, syy, ftp, endEpochMs).joinToString(";")

    companion object {
        const val N_CAP = 3600.0
        fun decode(line: String): RideSummary? = runCatching {
            val f = line.trim().split(";")
            RideSummary(f[0].toDouble(), f[1].toDouble(), f[2].toDouble(), f[3].toDouble(), f[4].toDouble(), f[5].toDouble(), f[6].toInt(), f[7].toLong())
                .takeIf { f.size == 8 && listOf(it.n, it.xMean, it.yMean, it.sxx, it.sxy, it.syy).all(Double::isFinite) &&
                    it.n > 0 && it.sxx >= 0 && it.syy >= 0 && it.ftp in 50..600 }
        }.getOrNull()
    }
}

/** Welford running means and co-moments of (effective power, HR). */
class SummaryAccumulator {
    var n = 0; private set
    private var xMean = 0.0; private var yMean = 0.0
    private var sxx = 0.0; private var sxy = 0.0; private var syy = 0.0

    fun add(x: Double, y: Double) {
        n++
        val dx = x - xMean; xMean += dx / n
        val dy = y - yMean; yMean += dy / n
        sxx += dx * (x - xMean); syy += dy * (y - yMean); sxy += dx * (y - yMean)
    }

    fun toSummary(ftp: Int, endEpochMs: Long) = RideSummary(n.toDouble(), xMean, yMean, sxx, sxy, syy, ftp, endEpochMs)
}

data class Line(val a: Double, val b: Double) { fun hrAt(p: Double) = a + b * p }

fun profileValid(ftp: Int, maxHr: Int) = ftp in 50..600 && maxHr in 100..230

/** The line of a typical rider with this FTP and HR profile: through (25 % FTP, 55 % threshold HR). */
fun prior(ftp: Int, hrThreshold: Double, maxHr: Int): Line {
    val y = 0.25 * ftp; val z = 0.55 * hrThreshold
    val b = (maxHr - z) / (1.35 * (ftp - y))
    return Line(z - b * y, b)
}

/** The rider's line and whether it is personal ([history] newest first). Not personal = [prior]: too few
 *  rides (2 and 30 min, aged), or a learned line that is not believable. */
fun buildModel(history: List<RideSummary>, ftp: Int, maxHr: Int, restingHr: Int, prior: Line, nowEpochMs: Long): Pair<Line, Boolean> {
    val age = history.map { exp(-maxOf(0.0, (nowEpochMs - it.endEpochMs) / 86_400_000.0) / 90.0) }
    val w = history.indices.map { 0.8.pow(it) * age[it] }
    val ok = history.indices.filter { history[it].varOk() }
    var b = prior.b
    if (ok.size >= 2) {
        val cand = ok.sumOf { w[it] * history[it].sxy } / ok.sumOf { w[it] * history[it].sxx }
        if (cand * ftp in 35.0..140.0) b = cand
    }
    if (history.size < 2 || history.indices.sumOf { age[it] * history[it].n } / 60.0 < 30.0) return prior to false
    val wn = history.indices.sumOf { w[it] * history[it].n }
    val line = Line(history.indices.sumOf { w[it] * history[it].n * (history[it].yMean - b * history[it].xMean) } / wn, b)
    val low = line.hrAt(0.5 * ftp); val high = line.hrAt(ftp.toDouble())
    val believable = low >= (if (restingHr > 0) restingHr else 40) + 5 && high > low && high <= maxHr + 5
    return if (believable) line to true else prior to false
}

/**
 * The rides the line is learned from, one [RideSummary] per line, newest first. The session in progress is
 * checkpointed apart: the Karoo is usually switched off without stopping the bridge, and that ride must count.
 * A history that cannot be READ is never written over (an IOException leaves it for the next session).
 */
class CouplingStore(dir: File) {
    private val hist = File(dir, "coupling_history.txt")
    private val cur = File(dir, "coupling_current.txt")

    // Until history() has read both files, nothing is written: a checkpoint over a session not yet folded in
    // would lose it, and a history that could not be read must not be replaced.
    private var ready = false

    /** Folds in a session that never closed, then the history. */
    @Synchronized fun history(): List<RideSummary> {
        val left = read(cur).firstOrNull(); val old = read(hist)
        ready = true
        // Already in the history: the process died between close()'s history write and its delete.
        if (left != null && left.endEpochMs == old.firstOrNull()?.endEpochMs) cur.delete() else close(left)
        return read(hist)
    }

    @Synchronized fun checkpoint(s: RideSummary) { if (ready) write(cur, listOf(s)) }

    /** The session ended: [s] (null if too short to learn from) joins the history — as part of the newest ride
     *  if that ended under [SAME_RIDE_MS] before: "2 rides" must be two rides, not one with a restart in it.
     *  The checkpoint is brought up to [s] first, so a kill before the delete is recognised by [history]. */
    @Synchronized fun close(s: RideSummary?) {
        if (!ready) return
        if (s != null) {
            write(cur, listOf(s))
            val old = read(hist)
            val same = old.firstOrNull()?.takeIf { Math.abs(s.endEpochMs - it.endEpochMs) < SAME_RIDE_MS }
            write(hist, (if (same != null) listOf((same + s).capped()) + old.drop(1) else listOf(s) + old).take(HISTORY))
        }
        cur.delete()
    }

    private fun read(f: File) = if (f.exists()) f.readLines().mapNotNull(RideSummary::decode) else emptyList()

    private fun write(f: File, rides: List<RideSummary>) {
        val tmp = File(f.path + ".tmp")
        // Synced before the rename: the Karoo is switched off right after a session, and an empty history reads as "none".
        java.io.FileOutputStream(tmp).use { it.write(rides.joinToString("\n") { r -> r.encode() }.toByteArray()); it.fd.sync() }
        if (!tmp.renameTo(f)) throw java.io.IOException("rename ${tmp.name} failed")
    }

    private companion object { const val HISTORY = 10; const val SAME_RIDE_MS = 6 * 3_600_000L }
}
