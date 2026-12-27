package com.enderthor.trainerbridgeble.metrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionMetricsTest {
    private fun ride(m: SessionMetrics, seconds: Int, powerW: Int?, hr: Int? = null) =
        repeat(seconds) { m.onSecond(powerW, hr) }

    /** FTP 200, max 180, threshold 92 % = 165.6: line through (50 W, 91.08) with slope 88.92 / 202.5. */
    @Test fun couplingIsHrOverTheProfileLineAtTheEffectivePower() {
        val m = SessionMetrics(20_000); m.setCp(200); m.setHrProfile(180, null)
        repeat(170) { m.onSecond(150, 135) }
        assertEquals(null, m.couplingPercent)                    // 3 min warm-up, then 30 samples
        repeat(1500) { m.onSecond(150, 135) }                    // effective power settled at 150 W -> 134.99 bpm
        assertEquals(0.0, m.couplingPercent!!, 0.2)
        repeat(200) { m.onSecond(150, 142) }
        assertEquals(5.2, m.couplingPercent!!, 0.2)
        repeat(30) { m.onSecond(300, 142) }                      // hard effort: no samples once 10 s average over 120 %
        assertEquals(5.2, m.couplingPercent!!, 0.2)
        repeat(200) { m.onSecond(0, 120) }                       // coasting: the value goes after 3 min without samples
        assertEquals(null, m.couplingPercent)
    }

    /** Two earlier sessions on hr = 60 + 0.5 W make the line the rider's own; a third value is read against it. */
    @Test fun couplingLearnsTheRidersLineFromEarlierSessions() {
        fun ride(end: Long) = SummaryAccumulator().apply { repeat(1000) { val p = if (it % 2 == 0) 100.0 else 200.0; add(p, 70 + 0.5 * p) } }.toSummary(200, end)
        val (line, personal) = buildModel(listOf(ride(2000), ride(1000)), 200, 180, 50, prior(200, 165.6, 180), 3000)
        assertEquals(true, personal); assertEquals(70.0, line.a, 0.01); assertEquals(0.5, line.b, 0.001)
        assertEquals(false, buildModel(listOf(ride(2000)), 200, 180, 50, prior(200, 165.6, 180), 3000).second)   // one ride: not yet

        val m = SessionMetrics(20_000); m.setCp(200); m.setHrProfile(180, null, 50)
        m.setCouplingHistory(listOf(ride(2000), ride(1000)), 3000)
        repeat(400) { m.onSecond(150, 142) }
        assertEquals(null, m.rideSummary(9000))                  // under 5 min of samples: not a ride to learn from
        repeat(1300) { m.onSecond(150, 142) }                    // own line: 145 bpm at 150 W (the typical rider's: 135)
        assertEquals(true, m.couplingPersonal)
        assertEquals(-2.1, m.couplingPercent!!, 0.2)
        assertEquals(1500.0, m.rideSummary(9000)!!.n, 30.0)      // the steady seconds, for the next session
    }

    /** After > 2 min without pedalling the filter restarts from the 30 s average instead of climbing from where it waited. */
    @Test fun couplingRestartsTheFilterAfterALongStop() {
        val m = SessionMetrics(20_000); m.setCp(200); m.setHrProfile(180, null)
        repeat(1700) { m.onSecond(150, 135) }
        repeat(400) { m.onSecond(0, 90) }
        assertEquals(null, m.couplingPercent)
        repeat(30 + 90 + 20) { m.onSecond(100, 113) }            // 30 s average, 90 s blocked: nothing yet
        assertEquals(null, m.couplingPercent)
        repeat(60) { m.onSecond(100, 113) }                      // 100 W -> 113.03 bpm on the profile line
        assertEquals(0.0, m.couplingPercent!!, 0.2)
    }

    @Test fun couplingStoreKeepsTenRidesAndFoldsInASessionThatNeverClosed() {
        val dir = java.nio.file.Files.createTempDirectory("cpl").toFile()
        val store = CouplingStore(dir)
        val day = 86_400_000L
        fun ride(end: Long) = RideSummary(600.0, 150.5, 135.25, 1e6, 5e5, 2.5e5, 200, end)
        assertEquals(emptyList<RideSummary>(), store.history())
        repeat(12) { store.close(ride(it * day)) }
        store.close(null)                                        // too short: nothing added
        assertEquals((11L downTo 2L).map { it * day }, store.history().map { it.endEpochMs })
        store.checkpoint(ride(50 * day)); store.checkpoint(ride(60 * day))   // Karoo switched off mid-session
        assertEquals(ride(60 * day), CouplingStore(dir).history().first())
        assertEquals(1, CouplingStore(dir).history().count { it.endEpochMs == 60 * day })   // ...and folded in once only
        java.io.File(dir, "coupling_history.txt").appendText("\ngarbage;1\n-5.0;1.0;1.0;1.0;1.0;1.0;200;1")
        assertEquals(10, CouplingStore(dir).history().size)
        // the same ride split by a restart an hour later is ONE ride: pooled, not a second entry
        store.close(RideSummary(200.0, 100.0, 120.0, 0.0, 0.0, 0.0, 200, 60 * day + 3_600_000))
        val merged = store.history().first()
        assertEquals(800.0, merged.n, 1e-9); assertEquals(137.875, merged.xMean, 1e-9); assertEquals(131.4375, merged.yMean, 1e-9)
        assertEquals(1e6 + 150.0 * 50.5 * 50.5, merged.sxx, 1e-6)
        assertEquals(1, store.history().count { it.endEpochMs >= 60 * day })
        // killed between close()'s history write and its delete: the checkpoint left behind is not counted again
        java.io.File(dir, "coupling_current.txt").writeText(merged.encode())
        assertEquals(merged, CouplingStore(dir).history().first())
        assertEquals(false, java.io.File(dir, "coupling_current.txt").exists())
        // before history() nothing is written: a checkpoint would replace a session not yet folded in
        java.io.File(dir, "coupling_current.txt").writeText(ride(90 * day).encode())
        CouplingStore(dir).apply { checkpoint(ride(91 * day)); close(ride(92 * day)) }
        assertEquals(90 * day, CouplingStore(dir).history().first().endEpochMs)
        dir.deleteRecursively()
    }

    @Test fun couplingNeedsTheHrProfile() {
        val m = SessionMetrics(20_000); m.setCp(200)
        repeat(600) { m.onSecond(150, 135) }
        assertEquals(null, m.couplingPercent)
    }

    @Test fun belowCpStaysFull() {
        val m = SessionMetrics(20_000); m.setCp(250)
        ride(m, 600, 200)
        assertEquals(100, m.wBalPercent)
    }

    @Test fun hundredSecondsHundredWattsOverCpHalvesTwentyKj() {
        val m = SessionMetrics(20_000); m.setCp(250)
        ride(m, 100, 350)                                   // 100 s × 100 W = 10 kJ of 20
        assertEquals(50, m.wBalPercent)
    }

    @Test fun goesNegativeWhenOverspent() {
        val m = SessionMetrics(20_000); m.setCp(250)
        ride(m, 300, 350)                                   // 30 kJ spent of 20
        assertEquals(-50, m.wBalPercent)
    }

    @Test fun recoversTowardsFullAndNeverPastIt() {
        val m = SessionMetrics(20_000); m.setCp(250)
        ride(m, 100, 350)                                   // 50 %
        ride(m, 600, 150)                                   // deficit 10 kJ × e^(-600·100/20000) ≈ 0.5 kJ
        assertEquals(98, m.wBalPercent)
        ride(m, 3600, 0)
        assertTrue(m.wBalPercent!! <= 100)
        assertEquals(100, m.wBalPercent)
    }

    @Test fun atCpNothingChanges() {
        val m = SessionMetrics(20_000); m.setCp(250)
        ride(m, 100, 350); ride(m, 300, 250)
        assertEquals(50, m.wBalPercent)
    }

    @Test fun noFreshPowerChangesNothing() {
        val m = SessionMetrics(20_000); m.setCp(250)
        ride(m, 100, 350); ride(m, 600, null, 150)
        assertEquals(50, m.wBalPercent)
        assertNull(m.decouplingPercent)
    }

    @Test fun cpUnknownGivesNullAndAccountingStartsWhenKnown() {
        val m = SessionMetrics(20_000)
        ride(m, 100, 350)
        assertNull(m.wBalPercent)
        m.setCp(250); m.setCp(100)                          // first wins
        assertEquals(100, m.wBalPercent)                    // the seconds before CP did not count
        ride(m, 100, 350)
        assertEquals(50, m.wBalPercent)
    }

    @Test fun decouplingFromHalves() {
        val m = SessionMetrics(20_000)
        ride(m, 150, 200, 140); ride(m, 150, 200, 147)
        assertEquals(4.76, m.decouplingPercent!!, 0.01)     // (1 - 140/147) × 100
    }

    @Test fun decouplingNeedsTwoMinutesOfValidSeconds() {
        val m = SessionMetrics(20_000)
        ride(m, 119, 200, 140)
        assertNull(m.decouplingPercent)
        ride(m, 1, 200, 140)
        assertEquals(0.0, m.decouplingPercent!!, 1e-9)
    }

    @Test fun zeroPowerAndMissingHrDoNotCountForDecoupling() {
        val m = SessionMetrics(20_000)
        ride(m, 300, 0, 120)                                // coasting: excluded
        ride(m, 300, 200, null)                             // no HR: excluded
        ride(m, 300, 200, 0)                                // invalid HR: excluded
        assertNull(m.decouplingPercent)
        ride(m, 150, 200, 140); ride(m, 150, 200, 147)
        assertEquals(4.76, m.decouplingPercent!!, 0.01)     // only the valid seconds split in halves
    }

    @Test fun longSessionGrowsStorage() {
        val m = SessionMetrics(20_000)
        ride(m, 7200, 200, 140); ride(m, 7200, 200, 147)    // 4 h
        assertEquals(4.76, m.decouplingPercent!!, 0.01)
    }
}
