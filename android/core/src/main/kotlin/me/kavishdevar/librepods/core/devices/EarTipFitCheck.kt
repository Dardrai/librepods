/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.devices

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.kavishdevar.librepods.core.bluetooth.aacp.EarTipFit
import me.kavishdevar.librepods.core.bluetooth.aacp.MeterFeed
import me.kavishdevar.librepods.core.bluetooth.aacp.MeterSource
import kotlin.coroutines.coroutineContext

// Use the stricter wear policy without requesting any changes to the fitting.
fun AppleState.readyForHearingBench() = backupReady(writing = true) &&
    !microphoneState.isActive && !recordingState.isRecording

suspend fun AppleDevice.withHearingBench(
    session: Long, pair: String, run: suspend (owns: () -> Boolean) -> Boolean,
): Boolean = withHearingBackup(session, pair, false) { access ->
    fun allowed() = access.ownsRoute() && state.value.readyForHearingBench() &&
        state.value.hearingBackupPair(macAddress.value) == pair && !aacp.isMicrophoneRequested()
    allowed() && run(::allowed)
} ?: false

fun AppleState.wearingBothForFit(): Boolean = liveWearReport &&
    componentState.singleOrNull { it.component == DeviceComponent.LEFT }?.status == ComponentStatus.IN_EAR &&
    componentState.singleOrNull { it.component == DeviceComponent.RIGHT }?.status == ComponentStatus.IN_EAR

// An ordinary check has no player. Only the private comparison supplies one.
// Neither path reads or writes a fitting or switches hearing-test mode.
suspend fun AppleDevice.checkHostMeter(
    session: Long, pair: String, compare: (suspend (MeterFeed) -> Unit)? = null,
    source: MeterSource = MeterSource.BANDS, room: Boolean = false, eightKhz: Boolean = false,
): String =
    withHearingBackup(session, pair, false) { access ->
        val sensors = aacp.noiseSession(session) ?: return@withHearingBackup null
        if (state.value.hearingBackupPair(macAddress.value) != pair) return@withHearingBackup null
        if (eightKhz && !att.modeIsOff { access.ownsRoute() && idleForStemTest() })
            return@withHearingBackup "Couldn’t verify that hearing-test mode is off."
        sensors.checkHostMeter(compare, source, room, eightKhz = eightKhz) {
            access.ownsRoute() && state.value.wearingBothForFit() &&
                !state.value.microphoneState.isActive && !state.value.recordingState.isRecording &&
                !aacp.isMicrophoneRequested()
        }
    } ?: "Wear both AirPods, check the connection and pause audio."

/**
 * Reserve the same idle, direct control session as the hearing settings reader.
 * No fitting reads/writes or hearing-test mode. The player holds a verified silent
 * route until the buds accept Start, and stops when the exchange returns.
 */
suspend fun AppleDevice.checkEarTipFit(
    session: Long,
    pair: String,
    player: suspend (exchange: suspend (start: suspend () -> Unit) -> Unit) -> Unit,
): EarTipFit.Result? = withHearingBackup(session, pair, false) { access ->
    val address = macAddress.value
    if (state.value.hearingBackupPair(address) != pair) return@withHearingBackup null
    fun current(): Boolean {
        val live = state.value
        return access.ownsRoute() && live.wearingBothForFit() &&
            !live.microphoneState.isActive && !live.recordingState.isRecording && !aacp.isMicrophoneRequested()
    }
    guardedSealCheck(::current) {
        var result: EarTipFit.Result? = null
        var attempted = false
        player { start ->
            check(!attempted)
            attempted = true
            if (current()) {
                result = aacp.runEarTipFit(access.socket) {
                    if (!current()) throw FitInterrupted()
                    start()
                }
            }
        }
        result
    }
}

private class FitInterrupted : CancellationException("Seal check interrupted")

internal suspend fun <T> guardedSealCheck(current: () -> Boolean, test: suspend () -> T): T? {
    if (!current()) return null
    return try {
        withTimeoutOrNull(12_000) {
            coroutineScope {
                val owner = coroutineContext
                val monitor = launch {
                    while (true) {
                        delay(75)
                        if (!current()) {
                            owner.cancel(FitInterrupted())
                            break
                        }
                    }
                }
                try {
                    test().takeIf { current() }
                } finally {
                    monitor.cancel()
                }
            }
        }
    } catch (_: FitInterrupted) {
        coroutineContext.ensureActive()
        null
    }
}
