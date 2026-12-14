/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import kotlinx.coroutines.delay
import me.kavishdevar.librepods.core.bluetooth.att.SilentModeResult

enum class NoisePhase { IDLE, CHECKING, STARTING, MEASURING, STOPPING, DONE, BUSY, NO_DATA, UNCONFIRMED }

data class NoiseCheck(
    val phase: NoisePhase = NoisePhase.IDLE,
    val seconds: Int = 0,
    val varied: Boolean = false,
    val profileMatches: Boolean? = null,
    val mode: SilentModeResult? = null,
    val finalRoom: RoomLevel? = null,
)

/** Only receive SPL0 input. Hearing-test mode supplies the DSP data on 9B47.
 * A heartbeat response proves mode status, never that the sensor has produced fresh data. */
internal class SplWindow(
    private val current: () -> SplNoise?,
    private val allowed: () -> Boolean,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val wait: suspend (Long) -> Unit = { delay(it) },
) {
    suspend fun measure(before: SplNoise, heartbeat: () -> Boolean, progress: (NoiseCheck) -> Unit): NoiseCheck {
        val start = now()
        var beat = start
        var state = NoiseCheck(NoisePhase.STARTING)
        var first: List<Double>? = null
        progress(state)
        while (now() - start < 20_000 && allowed()) {
            val sample = current() ?: break
            if (!sample.sameProvider(before)) break
            val elapsed = now() - start
            if (now() - beat >= 1_000) {
                beat = now()
                if (!heartbeat()) break
            }
            if (sample.received > before.received && sample.bandsDb.isNotEmpty()) {
                if (first == null) first = sample.bandsDb
                state = state.copy(phase = NoisePhase.MEASURING, varied = state.varied || first != sample.bandsDb)
            }
            state = state.copy(seconds = (elapsed / 1_000).toInt())
            progress(state)
            wait(100)
        }
        progress(state.copy(phase = NoisePhase.STOPPING))
        val lastRoom = if (now() - start >= 20_000 && state.varied && allowed())
            current()?.takeIf { it.sameProvider(before) && it.received > before.received }?.room else null
        return state.copy(phase = if (first == null) NoisePhase.NO_DATA else NoisePhase.DONE,
            finalRoom = lastRoom)
    }
}
