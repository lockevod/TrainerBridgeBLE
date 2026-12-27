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
 * Coupling: KDouble's (karoo-dual docs/coupling.md, same constants): HR against the HR the rider's own line
 * (see [buildModel]; a typical rider's until it has learned) gives at the effective power — the power of 3 s
 * ago, smoothed 60 s up / 120 s down — in % over (+) or under (-), mean of the steady seconds of the last 120.
 * Steady = 3 min in, pedalling, effective power >= 40 % FTP, 60 s after coasting > 30 s, 20 s after 10 s over
 * 120 % FTP, 90 s after the filter restarts (30 s average) from > 2 min without pedalling or > 30 s without power.
 * shortcut: no FTP warnings, bands or per-profile split (all indoor here); port KDouble's if wanted.
 */
class SessionMetrics(private val wPrimeJ: Int) {
    private var cp: Int? = null
    private var wBal = wPrimeJ.toDouble()
    private var sumP = LongArray(4096)    // sumP[i] = Σ power of the first i valid seconds
    private var sumHr = LongArray(4096)
    private var n = 0

    fun setCp(cpW: Int) { if (cp == null && cpW > 0) cp = cpW }

    private var maxHr = 0; private var thrHr = 0.0; private var restHr = 0
    private var history = emptyList<RideSummary>(); private var historyAtMs = 0L
    private var line: Line? = null
    /** The line is the rider's own, learned from earlier sessions; false while it is a typical rider's. */
    var couplingPersonal = false; private set
    private val acc = SummaryAccumulator()
    private val dead = DoubleArray(DEAD_S); private var head = 0; private var pEff = 0.0
    private var resetN = -1; private var resetSum = 0.0          // >= 0: averaging to restart the filter
    private val hard = DoubleArray(HARD_WINDOW); private var hardSum = 0.0
    private var t = 0; private var coastRun = 0; private var absentRun = 0; private var blockedUntil = 0
    private val win = DoubleArray(SMOOTH_S) { Double.NaN }
    private var lastValidT = -RETAIN_S; private var lastCurrentT = -RETAIN_S; private var lastValue: Double? = null

    /** Max / resting HR and the top of zone 4 of 5 (null if the profile has other zones) from the Karoo profile. */
    fun setHrProfile(maxHrBpm: Int, zone4TopBpm: Int?, restingHrBpm: Int = 0) {
        if (maxHrBpm <= 0 || line != null) return
        maxHr = maxHrBpm; restHr = restingHrBpm
        thrHr = zone4TopBpm?.toDouble()?.coerceIn(0.80 * maxHr, 0.95 * maxHr) ?: (0.92 * maxHr)
    }

    /** Earlier sessions, newest first, to learn the rider's line from. Before the first [onSecond] with a profile. */
    fun setCouplingHistory(rides: List<RideSummary>, nowEpochMs: Long) { history = rides; historyAtMs = nowEpochMs }

    /** The last current value, kept up to 3 min after it stopped being current. */
    val couplingPercent: Double? get() = lastValue?.takeIf { t - lastCurrentT <= RETAIN_S }

    /** This session for the history, or null under 5 min of samples. */
    fun rideSummary(nowEpochMs: Long): RideSummary? =
        cp?.takeIf { acc.n >= MIN_SAVE_N }?.let { acc.toSummary(it, nowEpochMs).capped() }

    // Not before the warm-up ends: no sample needs it sooner, and the history is read off the main thread.
    private fun lineFor(c: Int): Line? = line ?: if (t < WARMUP_S || !profileValid(c, maxHr)) null else
        buildModel(history, c, maxHr, restHr, prior(c, thrHr, maxHr), historyAtMs).let { (l, personal) ->
            couplingPersonal = personal; line = l; l
        }

    private fun pushHard(w: Double) { hardSum += w - hard[t % HARD_WINDOW]; hard[t % HARD_WINDOW] = w }

    private fun coupling(powerW: Int?, hrBpm: Int?) {
        t++
        val c = cp
        var data = false
        when {
            powerW == null -> absentRun++
            // Coasting: the filter waits (falling with 0 W read +13..17 % for 2 min after each stop, KDouble).
            powerW < 1 -> { coastRun++; if (absentRun <= GAP_RESET_S) absentRun = 0; pushHard(0.0) }
            else -> {
                val w = powerW.toDouble()
                if (absentRun > GAP_RESET_S || coastRun > PAUSE_RESET_S || (coastRun > GAP_RESET_S && resetN >= 0)) {
                    resetN = 0; resetSum = 0.0; hard.fill(0.0); hardSum = 0.0
                } else if (coastRun > GAP_RESET_S) blockedUntil = maxOf(blockedUntil, t + 60)
                absentRun = 0; coastRun = 0
                if (resetN >= 0) {
                    resetSum += w
                    if (++resetN == RESET_AVG_S) { pEff = resetSum / resetN; dead.fill(pEff); resetN = -1; blockedUntil = maxOf(blockedUntil, t + 90) }
                } else {
                    val x = dead[head]; dead[head] = w; head = (head + 1) % DEAD_S
                    pEff += (x - pEff) / if (x > pEff) 60.0 else 120.0
                }
                pushHard(w); data = true
            }
        }
        if (c != null && hardSum > 1.20 * c * HARD_WINDOW) blockedUntil = maxOf(blockedUntil, t + 20)
        var d = Double.NaN
        val l = c?.let { lineFor(it) }
        if (l != null && data && resetN < 0 && hrBpm != null && hrBpm in 40..maxHr + 5 && t >= WARMUP_S && t >= blockedUntil) {
            if (pEff >= 0.30 * c) acc.add(pEff, hrBpm.toDouble())
            if (pEff >= 0.40 * c) { d = hrBpm / l.hrAt(pEff) - 1; lastValidT = t }
        }
        win[t % SMOOTH_S] = d
        val valid = win.filter { !it.isNaN() }
        if (valid.size >= MIN_WINDOW_SAMPLES && t - lastValidT <= HOLD_S) { lastValue = valid.average() * 100; lastCurrentT = t }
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
        const val HOLD_S = 5; const val GAP_RESET_S = 30; const val PAUSE_RESET_S = 120; const val RESET_AVG_S = 30
        const val MIN_SAVE_N = 300
    }
}
