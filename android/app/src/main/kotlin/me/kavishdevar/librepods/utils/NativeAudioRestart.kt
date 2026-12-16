/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import me.kavishdevar.librepods.utils.NativeGameModeController.AudioRecoveryResult

/** Verify Stop and Start on the same channel in the same Bluetooth process. */
internal suspend fun restartVerifiedAudio(
    peer: ByteArray,
    preflightNs: Long,
    query: suspend () -> NativeGameTransportClient.Reply,
    ownsServer: (String?) -> Boolean,
    restartPlayback: suspend (() -> Boolean, suspend () -> Unit) -> Boolean,
    preflight: suspend (NativeGameSnapshot, String) -> Boolean = { _, _ -> true },
    routeCurrent: () -> Boolean,
): AudioRecoveryResult {
    val lost = AtomicBoolean()
    var server: String? = null
    fun current(): Boolean {
        if (lost.get()) return false
        if (!routeCurrent() || (server != null && !ownsServer(server))) lost.set(true)
        return !lost.get()
    }

    suspend fun waitForHost(timeout: Long, accept: (NativeGameSnapshot) -> Boolean): NativeGameSnapshot? =
        withTimeoutOrNull(timeout) {
            while (current()) {
                val reply = query()
                // A query can span a route change, including the final Start confirmation.
                if (!current()) break
                if (reply.successful) {
                    if (reply.server == null || !ownsServer(reply.server) ||
                        (server != null && server != reply.server)) {
                        lost.set(true)
                        break
                    }
                    server = reply.server
                    val sample = NativeGameSnapshot.parse(reply.values)
                    if (sample != null && accept(sample)) return@withTimeoutOrNull sample
                }
                delay(50)
            }
            null
        }

    val before = waitForHost(1200) {
        it.observedNs >= preflightNs && it.supported && !it.busy && !it.clockPending && it.clockSettled &&
            !it.nativeSco && it.sameHost(peer) && it.encoderReady && it.streaming && it.startedNs > 0
    } ?: return AudioRecoveryResult.NOT_AVAILABLE
    // The host query can cross a new receiver write or Start since the engine's last poll.
    if (!preflight(before, checkNotNull(server)) || !current()) return AudioRecoveryResult.NOT_AVAILABLE
    fun observeCycle(sample: NativeGameSnapshot): Boolean {
        if (sample.observedNs < before.observedNs) return false
        if (sample.nativeSco || sample.scoResumes != before.scoResumes || !sample.sameMediaChannel(before)) lost.set(true)
        return !lost.get()
    }

    var stopped: NativeGameSnapshot? = null
    val resumed = restartPlayback(::current) {
        // Allow Android's A2DP standby delay before resuming the exact player.
        // Invalidating a route can clear streaming without a new host observation.
        stopped = waitForHost(5000) {
            observeCycle(it) && it.observedNs > before.observedNs && !it.streaming && it.startedNs == 0L
        }
    }
    val stop = stopped ?: return AudioRecoveryResult.UNCONFIRMED
    if (!resumed) return AudioRecoveryResult.UNCONFIRMED
    val started = waitForHost(2500) {
        observeCycle(it) && it.isFreshStartAfter(before) && it.startedNs > stop.observedNs
    }
    return if (started != null && current()) AudioRecoveryResult.RESTARTED else AudioRecoveryResult.UNCONFIRMED
}
