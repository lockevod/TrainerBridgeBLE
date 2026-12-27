package com.enderthor.trainerbridgeble.metrics

import kotlin.math.exp
import kotlin.math.roundToInt

/**
 * Live session metrics from the bridge's CORRECTED power, one [onSecond] per second.
 *
 * W' balance: Skiba's differential form. Above CP the excess drains W' 1:1 (J per W·s); below it W' refills
 * towards full, faster the further under CP. Not clamped at 0: a negative % says the rider's W' or FTP
 * setting is too low. Starts when CP is known ([setCp]); seconds before that do not count.
 *
 * Decoupling (Pw:HR): Friel's halves over the valid seconds so far (power > 0 and HR known):
 * (EF1 - EF2) / EF1 × 100 with EF = Σpower / ΣHR of each half. Average power, not normalized.
 * Prefix sums, so any split is O(1); 4 h is ~14 400 entries per array.
 *
 * Coupling: KDouble's (karoo-dual docs/coupling.md, same constants): HR against the HR expected at the
 * effective power (power of 3 s ago, smoothed 60 s up / 120 s down), in % over (+) or under (-), mean of the
 * last 120 steady samples. Steady = 3 min in, pedalling, effective power >= 40 % FTP, 60 s after coasting
 * > 30 s, 20 s after 10 s over 120 % FTP.
 * shortcut: only KDouble's "calibrating" line (from FTP + HR profile), no learning across rides, so it is
 * the rider against a typical rider, not against themself; port CouplingModel/Store if that matters.
 */
class SessionMetrics(private val wPrimeJ: Int) {
    private var cp: Int? = null
    private var wBal = wPrimeJ.toDouble()
    private var sumP = LongArray(4096)    // sumP[i] = Σ power of the first i valid seconds
    private var sumHr = LongArray(4096)
    private var n = 0

    fun setCp(cpW: Int) { if (cp == null && cpW > 0) cp = cpW }

    private var maxHr = 0; private var thrHr = 0.0
    private val dead = IntArray(DEAD_S); private val hard = IntArray(HARD_WINDOW); private var hardSum = 0
    private var t = 0; private var pEff = 0.0; private var idleS = 0; private var blockedUntil = 0
    private val ring = DoubleArray(SMOOTH_S); private var ringN = 0; private var lastSampleT = 0

    /** Max HR and the top of zone 4 of 5 (null if the profile has other zones) from the Karoo profile. */
    fun setHrProfile(maxHrBpm: Int, zone4TopBpm: Int?) {
        if (maxHrBpm <= 0) return
        maxHr = maxHrBpm
        thrHr = zone4TopBpm?.toDouble()?.coerceIn(0.80 * maxHr, 0.95 * maxHr) ?: (0.92 * maxHr)
    }

    val couplingPercent: Double? get() =
        if (ringN < MIN_WINDOW_SAMPLES || t - lastSampleT > RETAIN_S) null
        else ring.take(minOf(ringN, SMOOTH_S)).average() * 100

    private fun coupling(powerW: Int?, hrBpm: Int?) {
        val p = powerW ?: 0
        val x = dead[t % DEAD_S]; dead[t % DEAD_S] = p
        pEff += (x - pEff) / if (x > pEff) 60.0 else 120.0
        hardSum += p - hard[t % HARD_WINDOW]; hard[t % HARD_WINDOW] = p
        t++
        if (p >= 1) { if (idleS > 30) blockedUntil = maxOf(blockedUntil, t + 60); idleS = 0 } else idleS++
        val c = cp ?: return
        if (hardSum > 1.20 * c * HARD_WINDOW) blockedUntil = maxOf(blockedUntil, t + 20)
        if (maxHr == 0 || hrBpm == null || hrBpm !in 40..maxHr + 5 || p < 1 || t < WARMUP_S || t < blockedUntil ||
            pEff < 0.40 * c) return
        val base = 0.55 * thrHr
        val expected = base + (maxHr - base) / (1.35 * 0.75 * c) * (pEff - 0.25 * c)
        ring[ringN++ % SMOOTH_S] = hrBpm / expected - 1; lastSampleT = t
    }

    fun onSecond(powerW: Int?, hrBpm: Int?) {
        coupling(powerW, hrBpm)
        if (powerW == null) return   // no fresh power: neither drains nor refills, nor counts
        cp?.let { c ->
            wBal = if (powerW > c) wBal - (powerW - c)
            else wBal + (wPrimeJ - wBal) * (1 - exp(-(c - powerW).toDouble() / wPrimeJ))
        }
        if (powerW > 0 && hrBpm != null && hrBpm > 0) append(powerW, hrBpm)
    }

    val wBalPercent: Int? get() = if (cp == null) null else (wBal / wPrimeJ * 100).roundToInt()

    val decouplingPercent: Double? get() {
        if (n < MIN_VALID_S) return null
        val m = n / 2
        val ef1 = sumP[m].toDouble() / sumHr[m]
        val ef2 = (sumP[n] - sumP[m]).toDouble() / (sumHr[n] - sumHr[m])
        return (ef1 - ef2) / ef1 * 100
    }

    private fun append(p: Int, hr: Int) {
        if (n + 1 >= sumP.size) { sumP = sumP.copyOf(sumP.size * 2); sumHr = sumHr.copyOf(sumHr.size * 2) }
        sumP[n + 1] = sumP[n] + p; sumHr[n + 1] = sumHr[n] + hr; n++
    }

    private companion object { const val MIN_VALID_S = 120
        const val DEAD_S = 3; const val HARD_WINDOW = 10; const val SMOOTH_S = 120
        const val MIN_WINDOW_SAMPLES = 30; const val WARMUP_S = 180; const val RETAIN_S = 180
    }
}
