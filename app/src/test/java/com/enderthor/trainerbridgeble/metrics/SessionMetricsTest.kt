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
