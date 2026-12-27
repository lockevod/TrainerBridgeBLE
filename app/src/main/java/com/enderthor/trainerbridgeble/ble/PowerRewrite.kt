package com.enderthor.trainerbridgeble.ble

import com.enderthor.trainerbridgeble.correction.PowerCorrection

/**
 * Pure helpers: correct the power field in BLE power notifications, and inverse-correct an ERG target in
 * a Control Point write. Only power changes; every other byte is preserved verbatim.
 */
object PowerRewrite {

    /** Cycling Power Measurement (0x2A63): flags uint16 LE at 0-1, Instantaneous Power sint16 LE at 2-3. */
    fun correctCyclingPower(value: ByteArray, c: PowerCorrection): ByteArray {
        if (value.size < 4) return value
        val raw = le16signed(value, 2)
        return value.copyOf().also { putLe16(it, 2, c.correct(raw)) }
    }

    /** Indoor Bike Data (0x2AD2): flags uint16 LE at 0-1; fields follow per flag bits. Instantaneous Power
     *  (sint16) is present when bit6 set; its offset depends on the earlier optional fields. */
    fun correctIndoorBikeData(value: ByteArray, c: PowerCorrection): ByteArray {
        if (value.size < 2) return value
        val flags = le16(value, 0)
        var off = 2
        if (flags and (1 shl 0) == 0) off += 2          // bit0 == 0 → Instantaneous Speed present
        if (flags and (1 shl 1) != 0) off += 2          // Average Speed
        if (flags and (1 shl 2) != 0) off += 2          // Instantaneous Cadence
        if (flags and (1 shl 3) != 0) off += 2          // Average Cadence
        if (flags and (1 shl 4) != 0) off += 3          // Total Distance (uint24)
        if (flags and (1 shl 5) != 0) off += 2          // Resistance Level
        if (flags and (1 shl 6) != 0) {                 // Instantaneous Power (sint16) — the field to correct
            if (off + 2 > value.size) return value
            val raw = le16signed(value, off)
            return value.copyOf().also { putLe16(it, off, c.correct(raw)) }
        }
        return value
    }

    /** Indoor Bike Data's Resistance Level (sint16), or null if absent. Same field walk as [correctIndoorBikeData]. */
    fun indoorBikeResistance(value: ByteArray): Int? {
        if (value.size < 2) return null
        val flags = le16(value, 0)
        if (flags and (1 shl 5) == 0) return null
        var off = 2
        if (flags and (1 shl 0) == 0) off += 2
        if (flags and (1 shl 1) != 0) off += 2
        if (flags and (1 shl 2) != 0) off += 2
        if (flags and (1 shl 3) != 0) off += 2
        if (flags and (1 shl 4) != 0) off += 3
        return if (off + 2 > value.size) null else le16signed(value, off)
    }

    /** FTMS Machine Status (0x2ADA) op 0x08 "Target Power Changed" echoes the watts the trainer was
     *  commanded — which we inverse-corrected. Correct it forward so the app reads back the wattage it will
     *  actually SEE. Below the ERG floor that is not the target it asked for: the floor lifts the command,
     *  deliberately, and this echo tells the truth about it. */
    fun correctMachineStatusTargetPower(value: ByteArray, c: PowerCorrection): ByteArray {
        if (value.size < 3 || (value[0].toInt() and 0xFF) != 0x08) return value
        val commanded = le16signed(value, 1)
        return value.copyOf().also { putLe16(it, 1, c.correctCommanded(commanded)) }
    }

    /**
     * Zycle's proprietary telemetry (20 bytes): speed at 4..5, cadence at 7..8, Instantaneous Power
     * (uint16 LE) at 9..10, and the machine's own 0-50 level at 12.
     *
     * The power field carries the SAME watts as Indoor Bike Data — verified against a captured ride: it is
     * byte-identical to the 0x2AD2 field in 72% of samples and 0.3 W away in the rest, which is the gap
     * between the two notifications, not a different quantity. Correct it for that reason alone: an app
     * subscribed to both (Bestcycling is) must not be handed two different numbers for the same instant.
     *
     * The level byte is NOT watts — it is the machine's own scale (seen 0..90, not the 0-50 the panel shows)
     * — and it is the one field an app must not see follow the trainer: Bestcycling re-derives its ERG
     * target from it and rewrites the target ~60 ms after every change (118 of 125 level steps in a 60 min
     * ride did exactly that), including the changes the trainer's own servo makes settling on a target WE
     * commanded. [showLevel] is the level the mirror decided to report — see [LevelAttribution].
     *
     * Note the FTMS frame (0x2AD2) carries the machine's resistance level too, and that copy is relayed
     * untouched — it is a different scale (identical to this byte in only 37-74% of samples, mean +4 to +8)
     * so the same number cannot just be stamped on it, and Bestcycling demonstrably does not act on it: the
     * ride where this byte was frozen and that field still moved through 93 values had no target wander.
     */
    fun correctZycleTelemetry(value: ByteArray, c: PowerCorrection, showLevel: Int? = null): ByteArray {
        if (value.size < ZYCLE_TELEMETRY_LEN) return value   // an unexpected layout is passed through, not guessed at
        val raw = le16signed(value, ZYCLE_POWER_OFFSET)
        return value.copyOf().also {
            putLe16(it, ZYCLE_POWER_OFFSET, c.correct(raw))
            // One octet. [LevelAttribution] already saturates inside it; this guards any other caller.
            if (showLevel != null) it[ZYCLE_LEVEL_OFFSET] = showLevel.coerceIn(0, 255).toByte()
        }
    }

    /** [GattUuids.ZYCLE_POWER_STATUS]: power uint16 LE at 0..1, the rest passed verbatim. */
    fun correctZyclePowerStatus(value: ByteArray, c: PowerCorrection): ByteArray {
        if (value.size < 2) return value
        return value.copyOf().also { putLe16(it, 0, c.correct(le16signed(value, 0))) }
    }

    /**
     * Who moved the trainer's level: the RIDER pressing the bike's own +/- buttons (a real intensity change —
     * the app nudges its target for each step) or the SERVO settling on a target the app commanded (must stay
     * invisible, or the app reads it as presses and rewrites its target and its %).
     *
     * The bike says which: every press sends a button notification ([zycleButtonLevel]) carrying the level
     * it set, and the servo never does. 4-oct ride: 176 single steps came with one, ~10-100 ms from the level
     * frame and in either order; none of the 821 levels the servo moved did. Nor is the servo one step per
     * write, which the budget this replaced assumed: re-sending the SAME target re-derives the level from
     * scratch (33 -> 24 after the rider's nine presses), and an interval change jumps it 40+ — all of which
     * leaked to the app as presses -, dragging its target and % down and the reported level below 0, where
     * the clamped byte hid every later press.
     *
     * One notification is ONE press, whatever the step it lands next to: a press and a servo jump can share
     * a telemetry frame (7 -> 25 with the button naming 25, 15 ms after a target write), and crediting the
     * whole step handed the app 17 phantom presses. Any remainder stays claimable by a second notification.
     *
     * Synchronized: live notifications arrive on the GATT binder thread, the mirror's start-up seed on main.
     *
     * ponytail: a press whose notification never comes (~6% of them, 4-oct) is absorbed as servo. The
     * notification's counter would recover most; add that if lost presses are felt.
     * One notification per press is measured, not assumed: the 4-oct ride has 177 page-0x31 frames, no two
     * consecutive ones naming the same level, and bursts down to 13 ms apart — hence several early presses.
     */
    class LevelAttribution(private val windowMs: Long = 500, private val holdMs: Long = 2_500, private val log: (String) -> Unit = {}) {
        var shown: Int? = null; private set          // what the app sees
        var lastRaw: Int? = null; private set        // what the trainer last reported
        private var unclaimed = 0; private var unclaimedAt = 0L   // the last step, until presses claim it
        private var stepFrom = 0                                  // ...and where it started
        /** Levels of the last step still unclaimed, for the per-step log line. */
        val unclaimedNow: Int @Synchronized get() = unclaimed
        // Presses that beat their level frame. Several, not one: two quick presses can both land before
        // the frame that carries them (31 then 32, then 30 -> 32), and keeping only the newest lost one.
        private val early = ArrayList<Pair<Int, Long>>()
        // A press naming the level one short of where the last step ended. That is ALSO exactly where a press
        // the other way from the step's end lands: servo 20 -> 30, rider presses - to 29, button first. Claimed
        // at once it sent the app a + for a -. The bike's button frame does not say which way (its low bits
        // 0..16 split the same for + and -, 4-oct), so such a press is HELD as an early press with a longer
        // life: a frame back over it within [holdMs] — wider than the ~2 s between quiet frames — proves the
        // reverse press; a press further along the step proves a burst through it (31 then 32 for 30 -> 32).
        // Nothing else decides it, and then it is DROPPED: a guessed direction costs two steps when wrong, a
        // dropped press one. Each further reverse press (28 after 29) is held the same way.
        // ponytail: - then + within 500 ms of a servo jump reads as a + burst (+2 for a net 0). Not separable
        // without frames, which do not come for presses that cancel; never seen in any recorded ride.
        private val held = HashSet<Pair<Int, Long>>()
        private var lastHeld: Pair<Int, Long>? = null
        private var heldAt = 0   // the level the held presses would step back from
        private var heldSign = 0
        private var shownAt = 0L   // when the app last saw the level change: it reads a press differently after a pause
        /** The last 0x2AD2 Resistance Level relayed to the app. Logged only: the app does NOT read presses
         *  against it (29-nov), but keep measuring in case a Bestcycling update starts to. */
        @Volatile var resistance: Int? = null
        private var appTargetW: Int? = null; private var appTargetAt = 0L

        /** The app's own ERG target (its watts, before the inverse correction), or null once ERG ended. Only a
         *  CHANGE is stamped: the app re-sends the same target every second, and that is no answer to a press.
         *  Its 10 W anti-stall write never comes here (the target it will return to stays; it ignores presses then). */
        @Synchronized fun onAppTarget(watts: Int?, nowMs: Long) {
            if (watts == appTargetW) return
            appTargetW = watts; appTargetAt = nowMs
        }

        /** A telemetry frame: RIDER/SERVO for a step (SERVO may still be claimed by [onButton]), null if none. */
        @Synchronized fun onLevel(raw: Int, nowMs: Long): String? {
            val last = lastRaw
            lastRaw = raw
            // Anchored off the floor, not at the idle 0 the ride starts from: the app reads the level relatively,
            // and from 0 the rider's first presses - could not show at all.
            val s = shown ?: return null.also {
                shown = maxOf(raw, ANCHOR_LEVEL); shownAt = nowMs; log("level ANCHOR raw=$raw shown=$shown")
            }
            if (last == null) return null
            early.removeAll { e ->
                val ambiguous = e in held
                (nowMs - e.second >= if (ambiguous) holdMs else windowMs).also {
                    if (it) { held.remove(e); log("level btn=${e.first} EXPIRED ${if (ambiguous) "(direction unknown, dropped)" else "unclaimed"} raw=$raw") }
                }
            }
            if (held.isEmpty()) lastHeld = null
            if (raw == last) return null
            val step = Integer.signum(raw - last)
            // Held presses are credited only by the frame that IS them: back from where they were held, and at
            // most one level bigger than they explain (one more press in the same frame, whose button is still to
            // come). A servo pull-back 30 -> 24 also crosses a held 29; crediting it there turned a + press into
            // a - (11-oct fuzz). Exact size alone dropped the held press of every two-press frame.
            // Early presses (not held) it crosses explain levels too: three presses in one frame (seed 7127).
            val crossed = held.filter { within(it.first, last, raw) }
            val explained = early.count { within(it.first, last, raw) }
            val heldCount = if (step == -heldSign && last == heldAt && crossed.isNotEmpty() &&
                Math.abs(raw - last) <= explained + 1) crossed.size else 0
            var credited = 0
            val it = early.iterator()
            while (it.hasNext() && credited < Math.abs(raw - last)) {
                val e = it.next()
                if (!within(e.first, last, raw) || (e in held && heldCount == 0)) continue
                it.remove(); held.remove(e); credited++
            }
            if (credited > 0) shown = press(s, step * credited, raw, nowMs)
            unclaimed = raw - last - step * credited; unclaimedAt = nowMs; stepFrom = last
            return if (credited > 0) "RIDER" else "SERVO"
        }

        /** A button notification for [level]. @return true if it changed [shown] (a claim on the step just
         *  absorbed). Any level the step passed through counts: a burst names 31 and 32 for one 30 -> 32 frame. */
        @Synchronized fun onButton(level: Int, nowMs: Long): Boolean {
            val s = shown; val raw = lastRaw
            if (s != null && raw != null && unclaimed != 0 && nowMs - unclaimedAt < windowMs &&
                within(level, stepFrom, raw)) {
                val step = Integer.signum(unclaimed)
                if (level == (lastHeld?.takeIf { heldSign == step }?.first ?: raw) - step) {
                    val h = level to nowMs
                    heldSign = step; heldAt = raw; lastHeld = h; held.add(h); early.add(h)
                    log("level btn=$level HELD step=$stepFrom->$raw (or a press back from $raw)")
                    return false
                }
                val before = shown
                shown = press(s, step, raw, nowMs); unclaimed -= step
                log("level btn=$level CLAIMED step=$stepFrom->$raw shown=$before->$shown unclaimed=$unclaimed")
                // A press further along the step than a held one: the step ran through it, a burst.
                for (h in held.filter { heldSign == step && it.first != level && within(it.first, stepFrom, level) }) {
                    if (Integer.signum(unclaimed) != step) break
                    held.remove(h); early.remove(h)
                    val b = shown ?: break
                    shown = press(b, step, raw, nowMs); unclaimed -= step
                    log("level btn=${h.first} CLAIMED (held, burst) shown=$b->$shown unclaimed=$unclaimed")
                }
                return true
            }
            // At the floor a press - names 0 and moves nothing, so no frame will ever claim it (18-oct: 31 such
            // presses, every one lost — "pressing - did nothing" at low targets). Only a - can name 0 from 0.
            // ponytail: the same dead end exists at the machine's top level; unknown (seen 49 and 90), add if hit.
            if (s != null && level == 0 && raw == 0) {
                shown = press(s, -1, 0, nowMs)
                log("level btn=0 FLOOR shown=$s->$shown")
                return true
            }
            early.add(level to nowMs)
            if (early.size > MAX_EARLY_PRESSES) early.removeAt(0).also { held.remove(it); log("level btn=${it.first} DROPPED (burst)") }
            log("level btn=$level EARLY raw=$raw")
            return false
        }

        /**
         * The level a press moves the app's [s] to. Bestcycling reads a level change two ways: < 2 s after the
         * previous change it follows the step (8-nov: all 29 that tell the rules apart, up to 1.91 s); after that,
         * by where the shown level sits against the machine's own (raw): 8-29 nov, 53 of 53 such presses read +
         * at shown >= raw+6 and - at shown <= raw+2, whatever the step. Since shown runs 11-33 over raw, almost
         * every - after a pause read as + ("al bajar, primero sube"). Neither earlier rule held: raw+1 (9-nov) is
         * in the - band, and the 0x2AD2 resistance (11-nov) ran 60 over raw on 29-nov (44 -> 43 under res 89: +).
         * So after a pause a press on the wrong side is shown at raw-1 (-) or raw+[PAUSE_UP] (+): one notch in
         * the app however far it jumps (46 multi-level jumps after a pause, 8-nov, all one notch).
         * ponytail: 2.0-2.2 s is left alone (a jump read as a step would be many notches); +3..+5 never observed.
         * shortcut: a - after a pause lands no lower than [PAUSE_FLOOR], so near raw 0 two more - presses show and the
         * rest are lost at 0 (as are + past raw 247 at 255); no FLOOR line in any ride log 8-29 nov.
         *
         * 20-dic: raw was only a correlate too. In ERG the app reads against ITS OWN target / 5 (the level a Zycle
         * holds for that power): 8-nov..20-dic, 75 of 75 answered presses after a pause read + at shown > target/5
         * and - under it; raw+8 failed once the corrected target ran 50 W over the trainer's (303 W: raw 51, shown
         * 59 < 60.6 read as -). So with a known target the side is target/5 +2 / -3 (+ seen from +0.4, - from -1.6).
         * And a press the app did not answer leaves it reading the next one the same absolute way, however soon
         * (20-dic 201 s; 4 of 4 since 8-nov), so that one is placed as after a pause too.
         */
        private fun press(s: Int, delta: Int, raw: Int, nowMs: Long): Int {
            val step = Integer.signum(delta)
            val gap = nowMs - shownAt
            val next = s + delta
            // Near the floor raw-1 would leave nothing under it for the next -: raw+2 still reads - (6 of 6).
            val erg = appTargetW?.takeIf { it > 0 }
            val target = when {
                erg == null -> if (step > 0) raw + PAUSE_UP else maxOf(raw - PAUSE_DOWN, PAUSE_FLOOR)
                step > 0 -> erg / 5 + ERG_UP
                else -> maxOf((erg + 4) / 5 - ERG_DOWN, PAUSE_FLOOR)
            }
            // An answer is a target change soon after the press, not the workout's own change a while later.
            val unanswered = erg != null && gap >= ANSWER_MS && appTargetAt - shownAt !in 0..ANSWER_MS
            val paused = gap >= PAUSE_MS || unanswered
            val shownNow = if (!paused || (next - target) * step >= 0) clampLevel(next) else clampLevel(target)
            if (shownNow == s) return s.also { log("level PRESS ${if (step > 0) "+" else "-"} LOST at the clamp shown=$s raw=$raw") }
            shownAt = nowMs
            lastPress = step to nowMs
            // One line per press, so a ride log answers "which way did the app read it" with a grep (APP lines).
            log("level PRESS ${if (step > 0) "+" else "-"} gap=${gap}ms shown=$s->$shownNow raw=$raw res=$resistance" +
                if (shownNow != clampLevel(next)) " PAUSE (moved to its side of ${if (erg != null) "target $erg W" else "raw"})" else "")
            return shownNow
        }

        /** The last press shown to the app: (direction, elapsedRealtime ms), to check how the app read it. */
        @Volatile var lastPress: Pair<Int, Long>? = null; private set

        /** The trainer link dropped: whatever it moved through meanwhile is nobody's press. */
        @Synchronized fun rebase(raw: Int) { lastRaw = raw; unclaimed = 0; early.clear(); held.clear(); lastHeld = null }

        /** The levels a step from [from] to [to] moved INTO: (from, to] going up, [to, from) going down. */
        private fun within(level: Int, from: Int, to: Int) =
            if (to > from) level in (from + 1)..to else level in to until from

        /** Saturate at what one byte can carry. Past it a press changed nothing the app could see, and kept
         *  in the total it left a dead zone: 10 presses beyond 0 meant the next 10 presses + showed nothing. */
        private fun clampLevel(level: Int) = level.coerceIn(0, 255)
    }

    /** Page 0x31 of the Zycle's button characteristic: uint16 LE at 6..7 is 20 x level + 0..16 (371 of 371
     *  frames), so it names the level the press set. Page 0x30 does not track the level and is ignored. */
    fun zycleButtonLevel(value: ByteArray): Int? =
        if (value.size != 8 || (value[0].toInt() and 0xFF) != 0x31) null else le16(value, 6) / 20

    /** The level this frame reports, or null if the frame is too short to hold one. Zero is a real level
     *  (the machine reports it while idle) and must be tracked like any other, or the step back out of it
     *  reaches the app as a jump the rider never made. */
    fun zycleLevel(value: ByteArray): Int? =
        if (value.size < ZYCLE_TELEMETRY_LEN) null else value[ZYCLE_LEVEL_OFFSET].toInt() and 0xFF

    private const val ZYCLE_TELEMETRY_LEN = 20
    private const val ZYCLE_POWER_OFFSET = 9
    private const val ZYCLE_LEVEL_OFFSET = 12
    // Room for 40 net presses - and 215 +. Lopsided on purpose: the servo keeps pulling the level down and
    // the rider presses it back up, so presses are overwhelmingly + (4-oct, 84 min: 154 + to 21 -, net +168
    // and never once below the start). Bestcycling takes this byte past 90 — it commanded 162 itself (30-jul).
    // ponytail: a ride past ~100 min of that pace reaches 255 and its further + presses stop showing; re-anchor
    // on each app (re)connect if rides get that long.
    private const val ANCHOR_LEVEL = 40
    private const val PAUSE_UP = 8     // + read at >= raw+6 (53/53, 8-29 nov): 2 of margin
    private const val PAUSE_DOWN = 1   // - read at <= raw+2: 3 of margin
    private const val PAUSE_FLOOR = 2  // ...but never under this: raw+1 and raw+2 read - too (8-29 nov)
    private const val PAUSE_MS = 2_200L   // Bestcycling's switch is ~2 s (1.91 s step, 2.11 s sign); margin for jitter
    private const val ERG_UP = 2       // + read from target/5 +0.4 up: floor + 2 is >= +1.2
    private const val ERG_DOWN = 3     // - read from target/5 -1.6 down (-0.6 read as nothing): ceil - 3 is <= -2.2
    private const val ANSWER_MS = 800L // the app answers in ~60 ms (max seen 635); bursts run down to 17 ms apart
    private const val MAX_EARLY_PRESSES = 8   // a burst is a handful; the window expires the rest anyway

    /** FTMS Control Point Set Target Power (0x05, uint16 W LE) → inverse-correct the watts. Other ops pass. */
    fun inverseTargetPower(write: ByteArray, c: PowerCorrection): ByteArray {
        if (write.size < 3 || (write[0].toInt() and 0xFF) != 0x05) return write
        val watts = le16signed(write, 1)   // FTMS: the Set Target Power parameter is sint16
        return write.copyOf().also { putLe16(it, 1, c.invert(watts)) }
    }

    /** The watts of an FTMS Set Target Power write, null for any other op. */
    fun targetPowerW(write: ByteArray): Int? =
        if (write.size < 3 || (write[0].toInt() and 0xFF) != 0x05) null else le16signed(write, 1)

    /**
     * Bestcycling's anti-stall: when the rider bogs down at a hard ERG target it writes 10 W, then re-sends
     * the real target ~6 s later (22-oct: 15 times, at 47-52 rpm under 257-296 W). 10 W is a free spin; hold
     * [percent] of [lastTargetW] instead. 0 = pass the app's 10 W, 100 = no relief at all. Never below 10 W.
     */
    fun softenStallDrop(write: ByteArray, lastTargetW: Int?, percent: Int): ByteArray {
        if (percent <= 0 || lastTargetW == null || lastTargetW <= STALL_DROP_W || targetPowerW(write) != STALL_DROP_W) return write
        val held = maxOf(STALL_DROP_W, lastTargetW * percent.coerceAtMost(100) / 100)
        return write.copyOf().also { putLe16(it, 1, held) }
    }

    const val STALL_DROP_W = 10

    private fun le16(b: ByteArray, i: Int) = (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)
    private fun le16signed(b: ByteArray, i: Int) = le16(b, i).toShort().toInt()
    private fun putLe16(b: ByteArray, i: Int, v: Int) { b[i] = (v and 0xFF).toByte(); b[i + 1] = ((v shr 8) and 0xFF).toByte() }
}
