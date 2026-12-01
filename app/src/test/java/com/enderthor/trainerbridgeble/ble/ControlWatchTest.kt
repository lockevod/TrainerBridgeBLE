package com.enderthor.trainerbridgeble.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlWatchTest {
    private val a = "7B:F4:F4:9D:EF:D0"

    @Test fun steadyWriterGoingQuietIsSilentOnceThenResumes() {
        val w = ControlWatch()
        for (t in 0L..3000L step 1000) w.onControl(a, 200, t)
        assertTrue(w.check(7000).isEmpty())                       // 4 s quiet: not yet
        assertEquals(1, w.check(8000).size)                       // 5 s: SILENT
        assertTrue(w.check(9000).isEmpty())                       // once
        assertTrue(w.onControl(a, 200, 12000).single().contains("resumed after 9s"))
    }

    @Test fun anAppThatWritesRarelyIsNeverSilent() {
        val w = ControlWatch()
        w.onControl(a, 200, 0); w.onControl(a, 210, 30_000)       // Bestcycling-style re-send every 30 s
        assertTrue(w.check(60_000).isEmpty())
    }

    @Test fun aFirstWriteOrAHandshakeBurstIsNotSteady() {
        val w = ControlWatch()
        w.onControl(a, 200, 0)
        assertTrue(w.check(5000).isEmpty())                       // one write: no cadence yet (both reviews, 1-dec)
        w.onControl(a, null, 6000); w.onControl(a, null, 6100); w.onControl(a, null, 6200)   // 0x00 0x01 0x07
        w.onControl(a, 210, 6300); w.onControl(a, 220, 36_000)    // then a re-send every ~30 s
        assertTrue(w.check(41_000).isEmpty())
    }

    @Test fun targetWobblingWithinTheBandForAMinuteIsHeldOnce() {
        val w = ControlWatch()
        val lines = (0L..66_000L step 1000).flatMap { t -> w.onControl(a, if (t % 2000 == 0L) 301 else 298, t) }
        assertEquals(listOf("app EF:D0 target held 60s at ~301W"), lines)
    }

    @Test fun aStepRestartsTheHold() {
        val w = ControlWatch()
        val lines = (0L..50_000L step 1000).flatMap { w.onControl(a, 300, it) } +
            (51_000L..100_000L step 1000).flatMap { w.onControl(a, 200, it) }
        assertTrue(lines.isEmpty())
    }
}
