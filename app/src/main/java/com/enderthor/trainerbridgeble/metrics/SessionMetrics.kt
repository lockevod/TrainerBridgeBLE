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
 */
class SessionMetrics(private val wPrimeJ: Int) {
    private var cp: Int? = null
    private var wBal = wPrimeJ.toDouble()
    private var sumP = LongArray(4096)    // sumP[i] = Σ power of the first i valid seconds
    private var sumHr = LongArray(4096)
    private var n = 0

    fun setCp(cpW: Int) { if (cp == null && cpW > 0) cp = cpW }

    fun onSecond(powerW: Int?, hrBpm: Int?) {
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

    private companion object { const val MIN_VALID_S = 120 }
}
