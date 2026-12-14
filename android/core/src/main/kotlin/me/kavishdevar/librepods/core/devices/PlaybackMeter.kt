/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.devices

import kotlinx.coroutines.*
import me.kavishdevar.librepods.core.bluetooth.aacp.MeterFeed
import me.kavishdevar.librepods.core.bluetooth.aacp.SplNoise
import me.kavishdevar.librepods.core.bluetooth.att.ATTHandle
import me.kavishdevar.librepods.core.bluetooth.att.SilentModeResult
import java.util.concurrent.atomic.AtomicBoolean

/** Single private comparison. Only the player that owns this run can enter mode.
 * Keep ATT transactions off the PCM pump and expire its proof on stale telemetry. */
class PlaybackMeterMode internal constructor(
    private val current: () -> Boolean,
    private val spl: () -> SplNoise?,
    private val switch: suspend (() -> Boolean, suspend (() -> Boolean) -> Unit) -> SilentModeResult,
    private val readOff: suspend (() -> Boolean) -> Boolean,
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val available = AtomicBoolean(true)
    private val ordinaryAvailable = AtomicBoolean(true)
    @Volatile private var ordinaryOff = true
    private var result: SilentModeResult? = null
    private var attempted = false
    private var beats = 0
    private var reports = 0L
    @Volatile private var lastProof: Long? = null
    val canRestoreVolume get() = ordinaryOff && (!attempted || result == SilentModeResult.RESTORED ||
        result == SilentModeResult.ENABLE_FAILED)

    /** Recheck the ordinary half on the same connection, in either trial order.
     * An inconclusive read must never trigger a mode write or a volume increase. */
    suspend fun verifyOff(ownsPlayback: () -> Boolean): Boolean {
        fun permitted() = current() && ownsPlayback()
        if (!ordinaryAvailable.compareAndSet(true, false) || !canRestoreVolume) return false
        ordinaryOff = false
        ordinaryOff = permitted() && readOff(::permitted) && permitted()
        return ordinaryOff
    }

    internal fun close() {
        ordinaryAvailable.set(false)
        available.set(false)
    }
    internal fun report(timer: String, stopped: Boolean, sameProfile: Boolean?): PlaybackMeterReport {
        val profile = when (sameProfile) {
            true -> "Profile unchanged."
            false -> "Profile differs."
            null -> "Profile comparison unavailable."
        }
        val off = ordinaryOff && result == SilentModeResult.RESTORED && beats > 0 && reports > 0
        val cleanup = listOf(
            if (canRestoreVolume) "Mode inactive." else "Mode off unverified. Keep playback paused.",
            profile,
            if (stopped) "Timer stop acknowledged." else "Timer stop unverified.",
        ).joinToString("\n")
        return PlaybackMeterReport("${summary()}\n$profile\n$timer", cleanup, off && stopped && sameProfile == true)
    }

    internal fun summary() = when {
        !ordinaryOff -> "Mode off unverified. Keep playback paused."
        !attempted -> "Hearing-test mode untouched."
        canRestoreVolume -> "Mode off verified · $beats live confirmations · $reports SPL0 reports."
        else -> "Mode off unverified. Keep playback paused."
    }

    suspend fun run(
        ownsPlayback: () -> Boolean, stop: () -> Unit,
        measure: suspend (fresh: () -> Boolean) -> Unit,
    ) {
        fun permitted() = current() && ownsPlayback()
        check(available.compareAndSet(true, false) && ordinaryOff && permitted())
        val baseline = checkNotNull(spl())
        attempted = true
        var failure: Exception? = null
        result = switch(::permitted) { heartbeat ->
            try {
                coroutineScope {
                    val guard = launch(Dispatchers.IO) {
                        while (isActive) {
                            delay(850)
                            check(permitted() && heartbeat())
                            beats++
                            val live = checkNotNull(spl())
                            check(live.sameProvider(baseline))
                            val count = live.received - baseline.received
                            if (count > reports && live.bandsDb.isNotEmpty() &&
                                live.ageMs?.let { it in 0..500 } == true) {
                                reports = count
                                lastProof = now()
                            }
                        }
                    }
                    try {
                        measure { lastProof?.let { now() - it in 0L..1_750L } == true }
                    } finally {
                        guard.cancel()
                    }
                }
            } catch (e: Exception) {
                // Let the ATT owner verify Off before the player considers a volume restore.
                failure = e
            } finally {
                lastProof = null
                stop()
            }
        }
        failure?.let { throw it }
        check(result == SilentModeResult.RESTORED && beats > 0 && reports > 0)
    }
}

class PlaybackMeterReport internal constructor(
    val summary: String, val cleanup: String = summary, val verified: Boolean = false,
)

suspend fun AppleDevice.checkPlaybackMeter(
    session: Long, pair: String, expected: SplNoise,
    compare: suspend (MeterFeed, PlaybackMeterMode) -> Unit,
): PlaybackMeterReport {
    val blocked = PlaybackMeterReport("Wear both buds, pause playback and check that both sensors are available.")
    return withHearingBackup(session, pair, false) { access ->
        val sensors = aacp.noiseSession(session) ?: return@withHearingBackup blocked
        fun route() = access.ownsRoute() && state.value.wearingBothForFit() &&
            !state.value.microphoneState.isActive && !state.value.recordingState.isRecording &&
            !aacp.isMicrophoneRequested() && aacp.noiseSession(session) === sensors
        fun idle() = route() && idleForStemTest()
        if (!idle() || state.value.hearingBackupPair(macAddress.value) != pair || !sensors.noiseReady(expected))
            return@withHearingBackup blocked
        val before = att.readCharacteristic(ATTHandle.HEARING_AID, ::idle) ?: return@withHearingBackup blocked
        val owner = att.sessionToken() ?: return@withHearingBackup blocked
        fun canCompare() = att.ownsSession(owner) && idle()
        if (!att.modeIsOff(::canCompare)) return@withHearingBackup PlaybackMeterReport("Couldn’t verify that test mode is off.")
        fun current() = att.ownsSession(owner) && route() && sensors.noiseReady(expected, ownPlayback = true)
        val mode = PlaybackMeterMode(::current, { synchronized(sensors) { sensors.currentSplNoise() } },
            { permitted, watch -> att.withSilentMode(permitted, watch) }, att::modeIsOff)
        var stopped = false
        val timer = sensors.checkHostMeter(modePlayback = true, allowed = ::current,
            onConfirmedStop = { stopped = true }, compare = { feed ->
                try { compare(feed, mode) } finally { mode.close() }
            })
        val after = if (canCompare() && mode.canRestoreVolume)
            att.readCharacteristic(ATTHandle.HEARING_AID, ::canCompare) else null
        mode.report(timer, stopped, if (after != null && canCompare()) before.contentEquals(after) else null)
    } ?: blocked
}
