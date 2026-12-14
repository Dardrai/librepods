/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.devices

import kotlinx.coroutines.delay
import me.kavishdevar.librepods.core.bluetooth.aacp.MeterFeed
import me.kavishdevar.librepods.core.bluetooth.aacp.MeterReading
import me.kavishdevar.librepods.core.bluetooth.aacp.SplNoise
import me.kavishdevar.librepods.core.bluetooth.att.ATTHandle
import me.kavishdevar.librepods.core.bluetooth.att.SilentModeResult

data class SilentMeterResult(val summary: String, val csv: String? = null)

/** A private, silent transport check. The timer and the mode have independent cleanup. */
suspend fun AppleDevice.checkSilentMeter(
    session: Long, pair: String, expected: SplNoise, cue: (String) -> Unit,
): SilentMeterResult {
    val blocked = SilentMeterResult("Check both buds are in, playback is paused and both sensors are available.")
    return withHearingBackup(session, pair, false) { access ->
        val sensors = aacp.noiseSession(session) ?: return@withHearingBackup blocked
        fun route() = access.ownsRoute() && state.value.wearingBothForFit() &&
            !state.value.microphoneState.isActive && !state.value.recordingState.isRecording &&
            !aacp.isMicrophoneRequested() && aacp.noiseSession(session) === sensors
        fun idle() = route() && idleForStemTest()
        if (!idle() || state.value.hearingBackupPair(macAddress.value) != pair || !sensors.noiseReady(expected))
            return@withHearingBackup blocked
        // Compare in memory. Never log, export or publish the fitting.
        val before = att.readCharacteristic(ATTHandle.HEARING_AID, ::idle) ?: return@withHearingBackup blocked
        val owner = att.sessionToken() ?: return@withHearingBackup blocked
        fun current() = att.ownsSession(owner) && route() && sensors.noiseReady(expected)
        fun permitted() = current() && idleForStemTest()
        if (!permitted()) return@withHearingBackup blocked
        val trace = SilentMeter()
        val timer = sensors.checkHostMeter(room = true, silentMode = true, allowed = ::current, compare = { feed ->
            trace.run(feed, ::permitted, { synchronized(sensors) { sensors.currentSplNoise() } },
                { watch -> att.withSilentMode(::permitted, watch) }, cue)
            cue("Stopping the sensor timer…")
        })
        fun canCompare() = att.ownsSession(owner) && idle()
        val after = if (canCompare()) att.readCharacteristic(ATTHandle.HEARING_AID, ::canCompare) else null
        val profile = when {
            after == null || !canCompare() -> "Profile comparison unavailable."
            before.contentEquals(after) -> "Profile unchanged."
            else -> "Profile differs."
        }
        SilentMeterResult("${trace.summary()}\n$profile\n$timer", trace.csv())
    } ?: blocked
}

/** Use arrival times, not polling times. Exclude both ATT transactions from the windows. */
internal class SilentMeter(
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
    private val wait: suspend (Long) -> Unit = { delay(it) },
) {
    private val rows = StringBuilder("phase,ms,byte6,h60,h61,flags,smoothing,processed,weighted,transfer," +
        (1..8).joinToString(",") { "a$it" } + "," + (1..8).joinToString(",") { "b$it" })
    private val count = IntArray(3)
    private var start = 0L
    private var on = 0L
    private var lastBeat = 0L
    private var off = 0L
    private var beats = 0
    private var first: SplNoise? = null
    private var received = 0L
    private var varied = false
    private var mode: SilentModeResult? = null
    private var complete = false

    suspend fun run(
        feed: MeterFeed, allowed: () -> Boolean, spl: () -> SplNoise?,
        switch: suspend (suspend (() -> Boolean) -> Unit) -> SilentModeResult, cue: (String) -> Unit,
    ) {
        suspend fun collect(phase: Int, duration: Long, heartbeat: (() -> Boolean)? = null): Boolean {
            val begin = now()
            val baseline = spl() ?: return false
            var beatAt = begin
            while (allowed()) {
                val batch = feed.drain() ?: return false
                for (r in batch) if (r.atMs - begin in 0 until duration) {
                    if (count[phase] >= 100) return false
                    append(phase, r)
                }
                val live = spl()?.takeIf { it.sameProvider(baseline) } ?: return false
                val elapsed = now() - begin
                if (heartbeat != null) {
                    received = live.received - baseline.received
                    if (received > 0 && live.bandsDb.isNotEmpty() && live.ageMs?.let { it in 0..500 } == true) {
                        if (first == null) first = live else if (first?.bandsDb != live.bandsDb) varied = true
                    }
                    if (now() - beatAt >= 1_000) {
                        beatAt = now()
                        if (!heartbeat()) return false
                        beats++
                        lastBeat = now() - start
                    }
                }
                if (elapsed >= duration) return count[phase] >= 2
                wait(100)
            }
            return false
        }
        cue("Measuring with the mode off…")
        start = now()
        if (!collect(0, 4_000)) return
        cue("Checking hearing-test mode…")
        var during = false
        mode = switch { heartbeat ->
            on = now() - start
            cue("Hearing-test mode is on. No sound will play.")
            during = collect(1, 10_000, heartbeat)
            cue("Switching hearing-test mode off…")
        }
        if (mode != SilentModeResult.RESTORED) return
        off = now() - start
        cue("Mode off. Measuring the return…")
        complete = collect(2, 4_000) && during
    }

    private fun append(phase: Int, r: MeterReading) {
        count[phase]++
        val e = r.extra
        rows.append("\n$phase,${r.atMs - start},${e[1]},${r.history60},${r.history61},")
            .append("${e[4]},${e[5]},${e[0]},${e[2]},${e[3]},").append(r.codes.joinToString(","))
    }
    fun csv() = rows.toString().takeIf { count.sum() > 0 }
    fun summary(): String {
        val state = when (mode) {
            SilentModeResult.RESTORED -> "Hearing-test mode verified off."
            SilentModeResult.ENABLE_FAILED -> "Could not enter mode. Verified off."
            SilentModeResult.UNCONFIRMED -> "Mode exit unconfirmed. Keep playback paused."
            else -> "Mode check unavailable."
        }
        val coverage = if (complete) "Full windows" else "Incomplete windows"
        return "$state\n$coverage · before / during / after ${count.joinToString(" / ")}" +
            "\nOn $on ms · last check $lastBeat ms · off $off ms · $beats heartbeats" +
            "\nSPL0 $received reports · varied $varied"
    }
}
