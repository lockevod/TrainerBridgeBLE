package com.enderthor.trainerbridgeble.ble

import com.enderthor.trainerbridgeble.correction.PowerCorrection
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerRewriteTest {
    private fun bytes(vararg v: Int) = v.map { it.toByte() }.toByteArray()
    private val c = PowerCorrection(1.06, 28.0)   // +6% / +28 W

    @Test fun cyclingPower_rewritesInstantaneousPower() {
        // 0x2A63: flags 0x0020 (instantaneous power present), power sint16 LE at 2-3.
        // raw 100 → round(1.06*100+28)=134 (0x0086)
        val v = bytes(0x20, 0x00, 0x64, 0x00)
        assertArrayEquals(bytes(0x20, 0x00, 0x86, 0x00), PowerRewrite.correctCyclingPower(v, c))
    }

    @Test fun cyclingPower_rawZeroStaysZero() {
        val v = bytes(0x20, 0x00, 0x00, 0x00)
        assertArrayEquals(bytes(0x20, 0x00, 0x00, 0x00), PowerRewrite.correctCyclingPower(v, c))
    }

    @Test fun indoorBikeData_rewritesPowerField() {
        // flags 0x0044 (inst speed present + inst cadence + inst power): speed(2) cadence(2) power(2)
        // raw power 100 (0x0064) → 134 (0x0086); speed/cadence untouched
        val v = bytes(0x44, 0x00, 0x2C, 0x01, 0xB4, 0x00, 0x64, 0x00)
        assertArrayEquals(bytes(0x44, 0x00, 0x2C, 0x01, 0xB4, 0x00, 0x86, 0x00), PowerRewrite.correctIndoorBikeData(v, c))
    }

    @Test fun indoorBikeData_rewritesPowerWithResistanceFieldPresent() {
        // flags 0x0064 (speed + cadence + RESISTANCE bit5 + power): speed(2) cadence(2) resistance(2) power(2)
        // power raw 100 (0x0064) at bytes 8-9 → 134 (0x0086); resistance (bytes 6-7) untouched
        val v = bytes(0x64, 0x00, 0x2C, 0x01, 0xB4, 0x00, 0x14, 0x00, 0x64, 0x00)
        assertArrayEquals(bytes(0x64, 0x00, 0x2C, 0x01, 0xB4, 0x00, 0x14, 0x00, 0x86, 0x00), PowerRewrite.correctIndoorBikeData(v, c))
    }

    @Test fun inverseTargetPower_invertsSetTargetPower() {
        // Set Target Power (0x05), 200 W (0x00C8) → invert = round((200-28)/1.06)=162 (0x00A2)
        assertArrayEquals(bytes(0x05, 0xA2, 0x00), PowerRewrite.inverseTargetPower(bytes(0x05, 0xC8, 0x00), c))
    }

    @Test fun softenStallDrop_holdsShareOfLastTarget() {
        val drop = bytes(0x05, 0x0A, 0x00)   // the app's 10 W anti-stall
        assertArrayEquals(bytes(0x05, 0x94, 0x00), PowerRewrite.softenStallDrop(drop, 296, 50))    // 148 W
        assertArrayEquals(bytes(0x05, 0x28, 0x01), PowerRewrite.softenStallDrop(drop, 296, 100))   // relief off
        assertArrayEquals(drop, PowerRewrite.softenStallDrop(drop, 296, 0))                        // app's own 10 W
        assertArrayEquals(drop, PowerRewrite.softenStallDrop(drop, 12, 50))                        // never below 10 W
        assertArrayEquals(drop, PowerRewrite.softenStallDrop(drop, null, 50))                      // no target yet
        val real = bytes(0x05, 0x28, 0x01)
        assertArrayEquals(real, PowerRewrite.softenStallDrop(real, 200, 50))                       // only the 10 W drop
    }

    @Test fun inverseTargetPower_passesOtherOpsThrough() {
        val reset = bytes(0x01)
        assertArrayEquals(reset, PowerRewrite.inverseTargetPower(reset, c))
    }

    /** A real frame off the trainer: 18 00 00 02 78 00 00 49 00 53 00 21 11 02 + zeros.
     *  Power (0x0053 = 83 W) sits at 9..10 and the 0x2AD2 frame from the same instant carried the same 83. */
    private fun realZycleFrame() = bytes(0x18, 0x00, 0x00, 0x02, 0x78, 0x00, 0x00, 0x49, 0x00,
        0x53, 0x00, 0x21, 0x11, 0x02, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00)

    @Test fun zycleTelemetry_correctsPowerAndNothingElse() {
        val original = realZycleFrame()
        val out = PowerRewrite.correctZycleTelemetry(original, c)
        assertEquals(20, out.size)
        assertEquals(116, (out[9].toInt() and 0xFF) or (out[10].toInt() shl 8))   // 1.06*83+28 = 116
        // every other byte verbatim — speed, cadence and the machine's own 0-50 level are not watts
        for (i in original.indices) if (i != 9 && i != 10) assertEquals("byte $i", original[i], out[i])
    }

    /** The whole point of the change: an app subscribed to both channels must see ONE number. Both frames
     *  below were captured at the same instant and both carried a raw 83 W. */
    @Test fun zycleTelemetry_agreesWithIndoorBikeData() {
        // flags 0x0874: speed, cadence, distance uint24, resistance, power at 11..12, elapsed time
        val ibd = bytes(0x74, 0x08, 0x60, 0x00, 0x90, 0x00, 0x3D, 0x06, 0x00, 0x16, 0x00, 0x53, 0x00, 0x5B, 0x02)
        val ftms = PowerRewrite.correctIndoorBikeData(ibd, c)
        val zycle = PowerRewrite.correctZycleTelemetry(realZycleFrame(), c)
        assertEquals((ftms[11].toInt() and 0xFF) or (ftms[12].toInt() shl 8),
            (zycle[9].toInt() and 0xFF) or (zycle[10].toInt() shl 8))
    }

    /** Bestcycling rewrites its ERG target ~60 ms after every level change, so the level the mirror reports
     *  is the one it decided on, not the trainer's. Power still gets corrected. */
    @Test fun zycleTelemetry_reportsTheLevelWeChose() {
        val moved = realZycleFrame().also { it[12] = 0x2C }        // the trainer's servo nudged the level
        val out = PowerRewrite.correctZycleTelemetry(moved, c, showLevel = 0x11)
        assertEquals(0x11.toByte(), out[12])
        assertEquals(116, (out[9].toInt() and 0xFF) or (out[10].toInt() shl 8))
    }

    /** Every frame carries a level, zero included — the machine reports 0 while idle and the step out of it
     *  must be differenced like any other, or leaving idle reaches the app as a jump nobody made. */
    /** 4-oct: f03ee006 `1F00CD0944` next to a 0x2AD2 whose power is 0x001F — same watts, so same correction. */
    @Test fun zyclePowerStatus_correctsPowerAndNothingElse() {
        val out = PowerRewrite.correctZyclePowerStatus(bytes(0x1F, 0x00, 0xCD, 0x09, 0x44), c)
        assertEquals(c.correct(31), (out[0].toInt() and 0xFF) or ((out[1].toInt() and 0xFF) shl 8))
        assertArrayEquals(bytes(0xCD, 0x09, 0x44), out.copyOfRange(2, 5))
    }

    @Test fun zycleLevel_readsTheByteIncludingZero() {
        assertEquals(0, PowerRewrite.zycleLevel(realZycleFrame().also { it[12] = 0 }))
        assertEquals(0x11, PowerRewrite.zycleLevel(realZycleFrame()))
        assertEquals(null, PowerRewrite.zycleLevel(bytes(0x18, 0x00)))
    }

    /** The bike's own button notification (f03ee002, page 0x31): 20 x the level the press set, plus 0-16. */
    private fun press(level: Int, extra: Int = 4) = (20 * level + extra).let {
        bytes(0x31, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, it and 0xFF, it shr 8)
    }

    @Test fun zycleButtonLevel_readsTheLevelThePressSet() {
        assertEquals(24, PowerRewrite.zycleButtonLevel(bytes(0x31, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xE4, 0x01)))
        assertEquals(51, PowerRewrite.zycleButtonLevel(press(51, 16)))
        // page 0x30 is not a press and its counter does not track the level
        assertEquals(null, PowerRewrite.zycleButtonLevel(bytes(0x30, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0x00)))
        assertEquals(null, PowerRewrite.zycleButtonLevel(bytes(0x31, 0xFF)))
    }

    /** 4-oct ride, 504-541 s: the app commands 173 W, the servo jumps 15 -> 23; the rider presses + nine times
     *  (23 -> 33, each with its button notification ~10 ms behind the level frame); the app re-sends 173 W
     *  and the servo drops 33 -> 24. The app must see the nine presses and NEITHER jump — the drop is what it
     *  read as the rider pressing - nine times, cutting its target and its %. */
    @Test fun levelAttribution_passesPressesAndAbsorbsTheServoWhateverItsSize() {
        val l = PowerRewrite.LevelAttribution()
        var t = 0L
        l.onLevel(15, t)
        assertEquals(40, l.shown)                          // anchored off the floor, so presses - are visible too
        assertEquals("SERVO", l.onLevel(23, t + 400))      // no press behind it
        assertEquals(40, l.shown)
        t = 10_000
        for (lvl in 24..33) {
            assertEquals("SERVO", l.onLevel(lvl, t))        // provisional until the button speaks
            assertEquals(true, l.onButton(PowerRewrite.zycleButtonLevel(press(lvl))!!, t + 10))
            t += 700
        }
        assertEquals(50, l.shown)                          // all ten presses through, none eaten
        assertEquals("SERVO", l.onLevel(24, t + 15_000))
        assertEquals(50, l.shown)                          // the -9 never reaches the app
        assertEquals(false, l.onButton(33, t + 15_010))    // a stale level is not a claim on the drop
        assertEquals(50, l.shown)
    }

    /** 8-29 nov, 53 of 53 presses after a pause: Bestcycling reads up when shown >= raw+6, down when
     *  shown <= raw+2, whatever the 0x2AD2 resistance (29-nov: res 89, raw 27, 44 -> 43 read as +). */
    @Test fun levelAttribution_aPressAfterAPauseIsShownOnItsSideOfRaw() {
        val down = PowerRewrite.LevelAttribution()
        down.onLevel(27, 0); down.onLevel(28, 1000)          // shown 40
        down.resistance = 89                                 // ignored
        down.onLevel(27, 9000); down.onButton(27, 9010)
        assertEquals(26, down.shown)                         // raw - 1, not 39
        down.onLevel(28, 9600); down.onButton(28, 9610)
        assertEquals(27, down.shown)                         // quick +: just the step, not raw+8

        val up = PowerRewrite.LevelAttribution()
        up.onLevel(26, 0); up.onLevel(26, 1000)              // shown 40
        up.onLevel(25, 1500); up.onButton(25, 1510)          // quick -: just the step, shown 39
        up.onLevel(26, 2000); up.onButton(26, 2010)          // shown 40
        up.onLevel(35, 6000)                                 // servo pulls raw up to 35: 40 is only raw+5
        up.onLevel(36, 9000); up.onButton(36, 9010)
        assertEquals(44, up.shown)                           // raw + 8, not 41

        // already well on its side: plain step (+ to 61 over raw 27; - to 20 under raw 27)
        val far = PowerRewrite.LevelAttribution()
        far.onLevel(27, 0); far.onLevel(27, 1000)            // shown 40
        far.onLevel(28, 9000); far.onButton(28, 9010)
        assertEquals(41, far.shown)

        // - already under raw after a pause: plain step (40 -> 39 under raw 49)
        val under = PowerRewrite.LevelAttribution()
        under.onLevel(10, 0); under.onLevel(10, 1000)        // shown 40
        under.onLevel(50, 2000)                              // servo
        under.onLevel(49, 9000); under.onButton(49, 9010)
        assertEquals(39, under.shown)

        // at the floor a - moves no frame (FLOOR): after a pause it lands on raw+2, leaving two more - to show
        val floor = PowerRewrite.LevelAttribution()
        floor.onLevel(0, 0); floor.onLevel(0, 1000)          // shown 40
        assertEquals(true, floor.onButton(0, 9000))
        assertEquals(2, floor.shown)                         // not 39, which reads as +
        assertEquals(-1, floor.lastPress?.first)
        floor.onButton(0, 9300); floor.onButton(0, 9600)
        assertEquals(0, floor.shown)
        floor.onButton(0, 9900)                              // nothing under 0: lost, and not a press the app saw
        assertEquals(0, floor.shown)
        assertEquals(9600L, floor.lastPress?.second)
    }

    /** 20-dic replay: in ERG the app reads a press after a pause against its own target / 5, not raw. */
    @Test fun levelAttribution_inErgAPressAfterAPauseIsShownOnItsSideOfTheAppTarget() {
        val up = PowerRewrite.LevelAttribution()
        up.onLevel(9, 0); up.onLevel(50, 1000)               // shown 40, servo to 50
        up.onAppTarget(303, 2000)                            // 60.6: raw+8 = 59 read as -
        up.onLevel(51, 9000); up.onButton(51, 9010)
        assertEquals(62, up.shown)
        up.onAppTarget(306, 9070)
        up.onLevel(50, 20_000); up.onButton(50, 20_010)      // 61.2 -> ceil 62 - 3
        assertEquals(59, up.shown)

        // the app ignored the last press (target unchanged): the next one, 1 s later, is read the same way
        val ignored = PowerRewrite.LevelAttribution()
        ignored.onLevel(12, 0); ignored.onLevel(12, 1000)    // shown 40
        ignored.onAppTarget(76, 2000)                        // 15.2
        ignored.onLevel(11, 9000); ignored.onButton(11, 9010)
        assertEquals(13, ignored.shown)                      // ceil 16 - 3
        ignored.onLevel(12, 10_000); ignored.onButton(12, 10_010)
        assertEquals(17, ignored.shown)                      // not 14, which read as - (20-dic 202 s)
        ignored.onAppTarget(78, 10_070)                      // answered: the next quick one is a plain step
        ignored.onLevel(11, 11_000); ignored.onButton(11, 11_010)
        assertEquals(16, ignored.shown)

        // a burst faster than the app can answer stays a run of plain steps
        val burst = PowerRewrite.LevelAttribution()
        burst.onLevel(12, 0); burst.onLevel(12, 1000); burst.onAppTarget(76, 2000)
        burst.onLevel(13, 9000); burst.onButton(13, 9010)    // 41: already over 17
        burst.onLevel(12, 9300); burst.onButton(12, 9310)
        assertEquals(40, burst.shown)

        // ERG ended (or the app left): back to the raw rule
        val ended = PowerRewrite.LevelAttribution()
        ended.onLevel(27, 0); ended.onLevel(28, 1000); ended.onAppTarget(250, 2000); ended.onAppTarget(null, 3000)
        ended.onLevel(27, 9000); ended.onButton(27, 9010)
        assertEquals(26, ended.shown)

        // the same target re-sent, or the workout changing it 1.5 s later, is not an answer to the press
        val resent = PowerRewrite.LevelAttribution()
        resent.onLevel(12, 0); resent.onLevel(12, 1000); resent.onAppTarget(76, 2000)
        resent.onLevel(11, 9000); resent.onButton(11, 9010)  // 13
        resent.onAppTarget(76, 9500); resent.onAppTarget(80, 10_600)
        resent.onLevel(12, 10_800); resent.onButton(12, 10_810)
        assertEquals(18, resent.shown)                       // 80 / 5 + 2, not 14
    }

    @Test fun indoorBikeResistance_readsTheField() {
        val f = "7408570082007C05002D008A001702".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertEquals(45, PowerRewrite.indoorBikeResistance(f))
    }

    /** The two notifications are on different characteristics; now and then the button one arrives first. */
    @Test fun levelAttribution_aPressMayArriveBeforeItsLevelFrame() {
        val l = PowerRewrite.LevelAttribution()
        l.onLevel(30, 0)
        assertEquals(false, l.onButton(29, 100))
        assertEquals("RIDER", l.onLevel(29, 150))
        assertEquals(39, l.shown)
    }

    /** 18-oct: at a low target the machine sits at level 0, and each press - there names 0 and moves nothing —
     *  no frame ever comes. 31 of them expired unclaimed: "pressing - did nothing". Only a - can land on 0. */
    @Test fun levelAttribution_aPressMinusAtTheFloorStillReachesTheApp() {
        val l = PowerRewrite.LevelAttribution()
        l.onLevel(1, 0)
        l.onLevel(0, 1000)
        assertEquals(true, l.onButton(0, 1010))             // the press that took it to 0
        assertEquals(39, l.shown)
        assertEquals(true, l.onButton(0, 2000))             // and the ones that could not go further
        assertEquals(true, l.onButton(0, 2300))
        assertEquals(37, l.shown)
        assertEquals(null, l.onLevel(0, 3000))
        assertEquals(37, l.shown)
        assertEquals(false, l.onButton(1, 4000))            // a + still waits for its frame
        assertEquals("RIDER", l.onLevel(1, 4050))
        assertEquals(38, l.shown)
    }

    /** A press is only evidence for a level change close to it: one seen later cannot claim an old jump. */
    @Test fun levelAttribution_aPressOutsideTheWindowClaimsNothing() {
        val l = PowerRewrite.LevelAttribution()
        l.onLevel(30, 0)
        l.onLevel(31, 1000)
        assertEquals(false, l.onButton(31, 2000))
        assertEquals(40, l.shown)
        l.onLevel(30, 5000)
        assertEquals("SERVO", l.onLevel(31, 5100))          // and that stale press does not claim a later step to 31
        assertEquals(40, l.shown)
    }

    /** csv.1, 1785081034847: a target write, the servo jumps 7 -> 25, and 15 ms later the bike's button names 25.
     *  One notification is one press: the other 17 levels are the servo's and must not reach the app. */
    @Test fun levelAttribution_aPressNeverClaimsMoreThanOneStep() {
        val l = PowerRewrite.LevelAttribution()
        l.onLevel(7, 0)
        l.onLevel(25, 1000)
        assertEquals(true, l.onButton(25, 1015))
        assertEquals(41, l.shown)
        // ...and the same when the button beats the frame
        assertEquals(false, l.onButton(10, 2000))
        assertEquals("RIDER", l.onLevel(10, 2010))
        assertEquals(40, l.shown)
    }

    /** Two presses inside one telemetry frame: each notification claims its own step, and only its own. */
    @Test fun levelAttribution_twoPressesInOneFrameNeedTwoNotifications() {
        val l = PowerRewrite.LevelAttribution()
        l.onLevel(30, 0)
        l.onLevel(32, 1000)
        assertEquals(false, l.onButton(31, 1010))          // 31 is also where a - from 32 lands: held back...
        assertEquals(true, l.onButton(32, 1020))           // ...until a press past it proves the step ran through it
        assertEquals(42, l.shown)
        assertEquals(false, l.onButton(31, 1030))           // nothing left to claim
        assertEquals(42, l.shown)
    }

    /** A real burst names each level it sets (31, then 32), and both may arrive on either side of the one
     *  frame that carries them. Keeping a single early press, or matching only the frame's level, lost one. */
    @Test fun levelAttribution_aBurstOfPressesIsCreditedInEitherOrder() {
        val early = PowerRewrite.LevelAttribution()
        early.onLevel(30, 0)
        assertEquals(false, early.onButton(31, 100))
        assertEquals(false, early.onButton(32, 200))
        assertEquals("RIDER", early.onLevel(32, 250))
        assertEquals(42, early.shown)

        val late = PowerRewrite.LevelAttribution()
        late.onLevel(30, 0)
        assertEquals("SERVO", late.onLevel(32, 100))
        assertEquals(false, late.onButton(31, 110))
        assertEquals(true, late.onButton(32, 120))
        assertEquals(42, late.shown)
    }

    /** The servo jumps 20 -> 30 and the rider presses - at once, the button (29) beating its frame. 29 lies
     *  inside the servo's jump, so claiming it there sent a + to the app for a press -. */
    @Test fun levelAttribution_aPressInsideAServoJumpKeepsItsOwnDirection() {
        val down = PowerRewrite.LevelAttribution()
        down.onLevel(20, 0)                                 // shown 40
        assertEquals("SERVO", down.onLevel(30, 100))
        assertEquals(false, down.onButton(29, 150))
        assertEquals(40, down.shown)                        // not credited as + meanwhile
        assertEquals("RIDER", down.onLevel(29, 200))
        assertEquals(39, down.shown)

        val up = PowerRewrite.LevelAttribution()
        up.onLevel(30, 0)
        assertEquals("SERVO", up.onLevel(20, 100))
        assertEquals(false, up.onButton(21, 150))
        assertEquals("RIDER", up.onLevel(21, 200))
        assertEquals(41, up.shown)
    }

    /** Codex, 11-oct: two quick presses - inside a servo jump. The second must not claim the jump as a +. */
    @Test fun levelAttribution_aReverseBurstInsideAServoJumpStaysReverse() {
        val l = PowerRewrite.LevelAttribution()
        l.onLevel(20, 0)
        l.onLevel(30, 100)
        assertEquals(false, l.onButton(29, 150))
        assertEquals(false, l.onButton(28, 160))
        assertEquals(40, l.shown)
        assertEquals("RIDER", l.onLevel(28, 200))
        assertEquals(38, l.shown)
    }

    /** Codex, 11-oct: the frame back over a held press can be ~2 s away when nothing else moves. */
    @Test fun levelAttribution_aSlowReverseFrameStillResolvesTheHeldPress() {
        val l = PowerRewrite.LevelAttribution()
        l.onLevel(20, 0)
        l.onLevel(30, 100)
        l.onButton(29, 150)
        assertEquals("RIDER", l.onLevel(29, 2_100))
        assertEquals(39, l.shown)
    }

    /** A held press that nothing resolves is dropped, not guessed: wrong, a guess costs two steps. */
    @Test fun levelAttribution_anUnresolvedHeldPressIsDropped() {
        val lines = ArrayList<String>()
        val quiet = PowerRewrite.LevelAttribution(log = { lines += it })
        quiet.onLevel(30, 0)
        quiet.onLevel(32, 100)
        assertEquals(false, quiet.onButton(31, 110))
        assertEquals(null, quiet.onLevel(32, 2_000))
        assertEquals(null, quiet.onLevel(32, 3_000))
        assertEquals(40, quiet.shown)
        assertTrue(lines.any { it.startsWith("level btn=31 EXPIRED (direction unknown, dropped)") })

        val moved = PowerRewrite.LevelAttribution()
        moved.onLevel(30, 0)
        moved.onLevel(32, 100)
        moved.onButton(31, 110)
        assertEquals("SERVO", moved.onLevel(35, 300))        // a servo step on decides nothing
        assertEquals(40, moved.shown)

        // a held press and then a separate press back, frame after both: one frame, one step, one credit
        val late = PowerRewrite.LevelAttribution()
        late.onLevel(20, 0)
        late.onLevel(30, 100)
        late.onButton(29, 150)
        late.onButton(29, 1_640)
        assertEquals("RIDER", late.onLevel(29, 1_650))
        assertEquals(39, late.shown)
    }

    /** 11-oct fuzz: a servo pull-back that merely CROSSES a held press is not that press. Crediting it there
     *  turned a + into a -; it is dropped instead. */
    @Test fun levelAttribution_aServoPullBackDoesNotResolveAHeldPress() {
        val l = PowerRewrite.LevelAttribution()
        l.onLevel(20, 0)
        l.onLevel(30, 100)
        l.onButton(29, 120)
        l.onLevel(30, 2_000)
        assertEquals("SERVO", l.onLevel(24, 2_300))
        assertEquals(40, l.shown)
    }

    /** 11-oct fuzz, seed 50160: two presses - in one frame, the first one held. Both count. */
    @Test fun levelAttribution_aHeldPressSharingItsFrameWithAnotherStillCounts() {
        val l = PowerRewrite.LevelAttribution()
        l.onLevel(26, 0)
        l.onLevel(35, 800)
        assertEquals(false, l.onButton(34, 845))
        assertEquals("RIDER", l.onLevel(33, 948))
        assertEquals(true, l.onButton(33, 960))
        assertEquals(38, l.shown)
    }

    /** Seed 7127: three presses - in one frame, the first held, the other two early. All three count. */
    @Test fun levelAttribution_aHeldPressInAThreePressFrameStillCounts() {
        val l = PowerRewrite.LevelAttribution()
        l.onLevel(28, 0)
        l.onLevel(38, 100)                                   // shown 40
        l.onButton(37, 150)                                  // held
        l.onButton(36, 700); l.onButton(35, 720)             // early: the step window is over
        assertEquals("RIDER", l.onLevel(35, 750))
        assertEquals(37, l.shown)
    }

    /** Every decision about a press leaves one log line, so a lost or reversed press is provable afterwards. */
    @Test fun levelAttribution_logsEveryPressDecision() {
        val lines = ArrayList<String>()
        val l = PowerRewrite.LevelAttribution(log = { lines += it })
        l.onLevel(30, 0)
        l.onLevel(32, 100)
        l.onButton(31, 110); l.onButton(32, 120)
        l.onButton(50, 2000); l.onLevel(32, 3000)
        assertTrue(lines.any { it.startsWith("level ANCHOR raw=30 shown=40") })
        assertTrue(lines.any { it.startsWith("level btn=31 HELD") })
        assertTrue(lines.any { it.startsWith("level btn=32 CLAIMED step=30->32") })
        assertTrue(lines.any { it.startsWith("level btn=50 EARLY") })
        assertTrue(lines.any { it.startsWith("level btn=50 EXPIRED") })
    }

    /** The level the app sees saturates at the byte's bounds: past 0, the first press back up shows at once. */
    @Test fun levelAttribution_reversesImmediatelyAfterSaturating() {
        val l = PowerRewrite.LevelAttribution()
        l.onLevel(0, 0)                                      // shown anchored at 40
        var raw = 0; var t = 1000L
        repeat(70) {                                         // 70 presses -, servo restoring headroom between
            l.onLevel(20, t); raw = 19
            l.onLevel(raw, t + 300); l.onButton(raw, t + 310)
            t += 1000
        }
        assertEquals(0, l.shown)
        l.onLevel(20, t); assertEquals(true, l.onButton(20, t + 10))
        // the presses lost at 0 never reached the app, so this + comes after a pause: raw+8, since 1 reads as -
        assertEquals(28, l.shown)
    }

    /** A high first level is adopted as is: the anchor only lifts a low one off the floor. */
    @Test fun levelAttribution_keepsAHighFirstLevel() {
        val l = PowerRewrite.LevelAttribution()
        l.onLevel(75, 0)
        assertEquals(75, l.shown)
        assertEquals(null, l.onLevel(75, 100))              // nothing moved, nothing to attribute
    }

    /** ...and the byte on the wire is what stays inside a byte. */
    @Test fun theWireByteIsClampedNotTheRunningTotal() {
        val c = PowerCorrection(1.0, 0.0)
        assertEquals(0, PowerRewrite.correctZycleTelemetry(realZycleFrame(), c, -28)[12].toInt() and 0xFF)
        assertEquals(255, PowerRewrite.correctZycleTelemetry(realZycleFrame(), c, 280)[12].toInt() and 0xFF)
    }

    @Test fun zycleTelemetry_passesAnUnexpectedLayoutThrough() {
        val short = bytes(0x18, 0x00, 0x00, 0x02, 0x78)   // never seen, but must not be rewritten blindly
        assertArrayEquals(short, PowerRewrite.correctZycleTelemetry(short, c))
    }
}

/** The trainer's real Indoor Bike Data layout (flags 0x0874: speed, cadence, distance uint24, resistance,
 *  power, elapsed) — the simulator emits the same one. Power sits at offset 11, and a parser that skipped
 *  the uint24 distance would silently correct the wrong two bytes. */
class IndoorBikeDataLayoutTest {

    private fun realLayoutPacket(power: Int) = byteArrayOf(
        0x74, 0x08,                     // flags
        0x10, 0x0E,                     // inst speed  36.00 km/h
        0x2E, 0x01,                     // inst cadence 151 → 0x012E = 302 half-rpm
        0x40, 0x1F, 0x00,               // total distance uint24 = 8000 m
        0x05, 0x00,                     // resistance level 5
        (power and 0xFF).toByte(), ((power shr 8) and 0xFF).toByte(),
        0x2C, 0x01,                     // elapsed time 300 s
    )

    @Test fun correctsPowerPastTheUint24Distance() {
        val corrected = PowerRewrite.correctIndoorBikeData(realLayoutPacket(200), PowerCorrection(1.0, 50.0))
        assertEquals(15, corrected.size)
        assertEquals(250, (corrected[11].toInt() and 0xFF) or ((corrected[12].toInt() and 0xFF) shl 8))
        // every other byte untouched — a wrong offset would show up here
        val original = realLayoutPacket(200)
        for (i in original.indices) if (i != 11 && i != 12) assertEquals("byte $i", original[i], corrected[i])
    }
}

/** CPS event time must be the time of the revolution, not one tick per revolution: a consumer computes
 *  cadence as Δrevs / Δtime, so sampling a free-running clock is the difference between 87 and 240 rpm. */
class CpsEventClockTest {

    @Test fun cadenceFromEventClockMatchesTheSimulatedCadence() {
        val tickMs = 250; val cadenceRpm = 87.0
        var turns = 0.0; var revs = 0; var clock1024 = 0; var evt = 0
        var firstEvt = -1; var firstRev = 0
        repeat(240) {                                    // 60 s at 4 Hz
            turns += cadenceRpm / 60.0 * (tickMs / 1000.0)
            clock1024 += tickMs * 1024 / 1000
            if (turns.toInt() != revs) {
                revs = turns.toInt(); evt = clock1024 and 0xFFFF
                if (firstEvt < 0) { firstEvt = evt; firstRev = revs }
            }
        }
        val rpm = (revs - firstRev) * 60.0 / ((evt - firstEvt) / 1024.0)
        assertEquals(cadenceRpm, rpm, 1.0)
    }
}
