/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import me.kavishdevar.librepods.core.devices.AppleState
import kotlin.math.abs

/** Android A2DP playing-state broadcast receipt times, not packet or acoustic timestamps. */
@Serializable
data class MticPlaybackInterval(
    val connectionGeneration: Long,
    val primary: Int,
    val startedAtMillis: Long,
    val stoppedAtMillis: Long,
    val listeningId: Long? = null,
)

enum class ListeningKind { HITCH, DISTORTION, SILENCE, CLEAN }

@Serializable
data class ListeningMark(
    val listeningId: Long,
    val kind: ListeningKind,
    val atMillis: Long,
    val elapsedMs: Long,
    val offsetMs: Long,
    val sender: ListeningSenderEvidence?,
)

data class ListeningSession(
    val id: Long,
    val connectionGeneration: Long,
    val primary: Int,
    val startedAtMillis: Long,
    val startedElapsedMs: Long,
    val stoppedAtMillis: Long? = null,
) {
    // Wall time ties us to MTIC offers. Elapsed time ties us to the native sender.
    internal fun coherent(at: Long, elapsed: Long): Boolean {
        if (at < startedAtMillis || elapsed < startedElapsedMs) return false
        return abs((at - startedAtMillis) - (elapsed - startedElapsedMs)) <= 250
    }
}

/** Only an uninterrupted Start/Stop can provide a hint. Invalidation never moves a tap to another stream. */
internal class MticPlayback {
    private val current = MutableStateFlow<ListeningSession?>(null)
    val state = current.asStateFlow()
    private val sender = ListeningSenderWindow()
    private var nextId = 0L
    private var capture = 0L
    private var lastTap: ListeningMark? = null
    private var ambiguousStart = false

    @Synchronized fun clear() {
        current.value = null
        lastTap = null
        ambiguousStart = false
        sender.clear()
    }

    @Synchronized fun observe(token: Long, state: AppleState, playing: Boolean?, atMillis: Long, elapsedMs: Long) {
        val primary = state.budRoleRaw.takeIf { it.size == 4 }?.firstOrNull()
        val session = state.controlSession
        if (playing == null || session <= 0 || !state.localControlPermitted) return clear()
        if (primary == null || primary !in 1..2 || atMillis <= 0) return clear()
        if (playing) {
            // After a duplicate Start, no further Start can identify this run until Stop or route invalidation.
            if (ambiguousStart) return
            val duplicate = current.value?.let { it.stoppedAtMillis == null } == true
            clear()
            if (duplicate || elapsedMs < 0) {
                ambiguousStart = true
                return
            }
            capture = token
            current.value = ListeningSession(++nextId, session, primary, atMillis, elapsedMs)
            return
        }
        ambiguousStart = false
        stop(token, session, primary, atMillis, elapsedMs)
    }

    private fun stop(token: Long, session: Long, primary: Int, at: Long, elapsed: Long) {
        val from = current.value ?: return
        if (capture != token || from.connectionGeneration != session || from.primary != primary) return clear()
        if (from.stoppedAtMillis != null || at <= from.startedAtMillis || !from.coherent(at, elapsed)) return clear()
        if (outOfOrder(at, elapsed)) return clear()
        sender.clear()
        current.value = from.copy(stoppedAtMillis = at)
    }

    private fun outOfOrder(at: Long, elapsed: Long) =
        lastTap?.let { at < it.atMillis || elapsed < it.elapsedMs } == true

    private fun active(id: Long) = current.value?.takeIf { it.id == id && it.stoppedAtMillis == null }

    @Synchronized fun observeSender(id: Long, sample: ListeningSenderSample?) {
        if (active(id) != null) sender.observe(sample)
    }

    @Synchronized fun mark(id: Long, kind: ListeningKind, at: Long, elapsed: Long): ListeningMark? {
        val from = active(id) ?: return null
        if (!from.coherent(at, elapsed) || outOfOrder(at, elapsed)) return null
        if (lastTap != null && kind == ListeningKind.CLEAN) return null
        return ListeningMark(id, kind, at, elapsed, elapsed - from.startedElapsedMs, sender.at(elapsed))
            .also { lastTap = it }
    }

    @Synchronized fun interval(connectionGeneration: Long, asset: MticDiagnosticAsset): MticPlaybackInterval? {
        val from = current.value ?: return null
        val stop = from.stoppedAtMillis ?: return null
        if (capture != asset.captureToken || from.connectionGeneration != connectionGeneration) return null
        if (asset.offeredAtMillis < stop || asset.offeredAtMillis - stop > 1_000) return null
        return MticPlaybackInterval(connectionGeneration, from.primary, from.startedAtMillis, stop, lastTap?.listeningId)
    }
}
