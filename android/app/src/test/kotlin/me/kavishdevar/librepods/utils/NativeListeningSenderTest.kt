/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

import me.kavishdevar.librepods.core.bluetooth.aacp.ListeningSession
import org.junit.Assert.*
import org.junit.Test

class NativeListeningSenderTest {
    private val peer = listOf(1, 2, 3, 4, 5, 6)
    private val owner = GameControlOwner(peer, 4, Any())
    private val session = ListeningSession(10, 4, 1, 50_000, 900)
    private val host = NativeGameModePolicy.Host(peer, 7, 800, 1, 900, 1500,
        true, true, true, true, true, false)
    private val receipt = GameNativeReceipt(host, supported = true, encoderGeneration = 9, acl = 64,
        mediaCid = 65, server = "A", startedNs = 800_000_000, routeValid = true, observedMs = 990,
        senderGapEndUs = 980_000, senderGapUs = 20_000, expiredSourceUnits = 6)

    @Test fun retainedMediaChannelStillChangesIdentityOnNewStartOrEncoder() {
        fun sample(value: GameNativeReceipt) = checkNotNull(value.listeningSample(session, owner, owner, 1000))
        val baseline = sample(receipt)
        assertEquals(980_000L, baseline.gapEndUs)
        assertEquals(20_000L, baseline.gapUs)
        assertEquals(6L, baseline.expiredUnits)
        assertEquals(baseline.stream, sample(receipt.copy(observedMs = 998, expiredSourceUnits = 8)).stream)
        for (other in listOf(receipt.copy(server = "B"), receipt.copy(startedNs = receipt.startedNs + 1),
            receipt.copy(encoderGeneration = 10), receipt.copy(acl = 65), receipt.copy(mediaCid = 66),
            receipt.copy(scoResumes = 1),
            receipt.copy(host = host.copy(mediaGeneration = 8)))) {
            assertNotEquals(baseline.stream, sample(other).stream)
        }
        val returned = owner.copy(remoteMediaGeneration = 1)
        assertNotEquals(baseline.stream, receipt.listeningSample(session, returned, returned, 1000)?.stream)
    }

    @Test fun changedControlDuringRequestOrAlreadyStoppedListeningIsRejected() {
        for (changed in listOf(null, owner.copy(socket = Any()), owner.copy(session = 5),
            owner.copy(remoteMediaGeneration = 1), owner.copy(peer = peer.reversed()))) {
            assertNull(receipt.listeningSample(session, owner, changed, 1000))
        }
        assertNull(receipt.listeningSample(session.copy(connectionGeneration = 5), owner, owner, 1000))
        assertNull(receipt.listeningSample(session.copy(stoppedAtMillis = 51_000), owner, owner, 1000))
    }

    @Test fun staleOffRouteCallAndMissingMeasurementsCannotSupplyEvidence() {
        for (invalid in listOf(receipt.copy(server = null), receipt.copy(routeValid = false),
            receipt.copy(host = host.copy(peer = peer.reversed())), receipt.copy(host = host.copy(streaming = false)),
            receipt.copy(host = host.copy(encoderReady = false)), receipt.copy(host = host.copy(scoOrMicrophone = true)),
            receipt.copy(startedNs = 0), receipt.copy(observedMs = 899), receipt.copy(observedMs = 1001),
            receipt.copy(senderGapEndUs = null, expiredSourceUnits = null))) {
            assertNull(invalid.listeningSample(session, owner, owner, 1000))
        }
        assertNull(receipt.listeningSample(session, owner, owner, 1241))
    }
}
