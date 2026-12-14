/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

import me.kavishdevar.librepods.core.bluetooth.aacp.ListeningSenderSample
import me.kavishdevar.librepods.core.bluetooth.aacp.ListeningSession

// Equality only, never persisted. A new Start on a retained media channel needs its own baseline.
private data class SenderStream(
    val server: String,
    val media: Long,
    val encoder: Long,
    val startedNs: Long,
    val acl: Int,
    val cid: Int,
    val remoteGeneration: Long,
)

internal fun GameNativeReceipt.listeningSample(
    session: ListeningSession,
    before: GameControlOwner?,
    after: GameControlOwner?,
    elapsedMs: Long,
): ListeningSenderSample? {
    if (session.stoppedAtMillis != null || before == null || !sameGameControl(before, after)) return null
    if (before.session != session.connectionGeneration || host.peer != before.peer) return null
    if (!liveSender() || observedMs < session.startedElapsedMs || elapsedMs - observedMs !in 0..250L) return null
    val stream = SenderStream(server ?: return null, host.mediaGeneration, encoderGeneration,
        startedNs, acl, mediaCid, before.remoteMediaGeneration)
    return ListeningSenderSample(stream, elapsedMs, senderGapEndUs, senderGapUs, expiredSourceUnits)
}

private fun GameNativeReceipt.liveSender() = supported && routeValid && host.streaming && host.encoderReady &&
    !host.scoOrMicrophone && startedNs > 0 && startedNs / 1_000_000 <= observedMs &&
    host.mediaGeneration > 0 && encoderGeneration > 0 && acl in 0..0xeff && mediaCid in 64..65534 &&
    (senderGapEndUs != null || expiredSourceUnits != null)
