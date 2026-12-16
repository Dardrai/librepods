/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils
import org.junit.Assert.*
import org.junit.Test

class EldFailurePolicyTest {
    private val peer = listOf(1, 2, 3, 4, 5, 6)
    private var health: EldEncoderHealth? = null
    private val policy = EldFailurePolicy { health }
    private fun select() {
        policy.connected(peer); policy.selected(peer, "target"); policy.codec(peer, EldCodecIdentity.MODULE_CODEC_ID)
    }

    @Test fun halFailureBeforeAudioStartedCanBeDiscoveredFromTheOwnedPendingCandidate() {
        select()
        assertNotNull(policy.candidate()); assertNull(policy.owner)
        health = EldEncoderHealth(peer, 1, true); policy.changed()
        val owner = checkNotNull(policy.owner)
        assertEquals(owner, policy.poll(checkNotNull(policy.candidate()))); assertTrue(policy.current(owner))
        policy.changed()
        assertNull(policy.owner); assertNull(policy.candidate())
    }
    @Test fun unknownPeerAndZeroGenerationCannotProduceAFallback() {
        health = EldEncoderHealth(List(6) { 0 }, 0, true); select()
        assertNull(policy.owner)
        health = EldEncoderHealth(peer.reversed(), 2, true); policy.changed()
        assertNull(policy.owner)
        policy.retire(checkNotNull(policy.candidate()))
        assertNull(policy.candidate())
    }
    @Test fun staleOwnerCannotAffectAReplacementPeerOrStockCodec() {
        health = EldEncoderHealth(peer, 1, true); select()
        val old = checkNotNull(policy.owner)
        val candidate = checkNotNull(policy.candidate())
        policy.selected(peer.reversed(), "new target")
        assertNull(policy.poll(candidate)); assertFalse(policy.current(old))
        policy.selected(peer, "target"); policy.codec(peer, 1)
        assertNull(policy.candidate()); assertNull(policy.owner)
    }
    @Test fun healthyPauseHasNoFallbackAndEachFailedGenerationHasAtMostOneAttempt() {
        health = EldEncoderHealth(peer, 1, false); select()
        val candidate = checkNotNull(policy.candidate())
        assertNull(policy.poll(candidate)); assertEquals(candidate, policy.candidate())
        health = health!!.copy(failed = true)
        assertNotNull(policy.poll(candidate))
        policy.changed(); assertNull(policy.owner)
        health = EldEncoderHealth(peer, 2, true); policy.changed()
        assertNotNull(policy.poll(checkNotNull(policy.candidate())))
    }
    @Test fun disconnectAndCleanupRetireBothPendingAndVerifiedTargets() {
        health = EldEncoderHealth(peer, 1, true); select()
        val owner = checkNotNull(policy.owner)
        val candidate = checkNotNull(policy.candidate())
        policy.disconnected(peer)
        assertNull(policy.candidate()); assertFalse(policy.current(owner)); assertNull(policy.poll(candidate))
        select(); policy.clear(); assertNull(policy.candidate()); assertNull(policy.owner)
    }
    @Test fun overrideProtectionRequiresTheCurrentSelectedConnectedHealthyPeerAndFreshGeneration() {
        select()
        assertFalse(policy.protectsHealthyEld(peer, "target"))
        health = EldEncoderHealth(peer, 0, false)
        assertFalse(policy.protectsHealthyEld(peer, "target"))
        health = EldEncoderHealth(peer, 3, false)
        assertTrue(policy.protectsHealthyEld(peer, "target"))
        assertFalse(policy.protectsHealthyEld(peer.reversed(), "target"))
        assertFalse(policy.protectsHealthyEld(peer, "old target"))
        health = health!!.copy(generation = 2)
        assertFalse(policy.protectsHealthyEld(peer, "target"))
        health = health!!.copy(generation = 4, failed = true)
        assertFalse(policy.protectsHealthyEld(peer, "target"))
        health = health!!.copy(failed = false)
        assertTrue(policy.protectsHealthyEld(peer, "target"))
        policy.codec(peer, 1)
        assertFalse(policy.protectsHealthyEld(peer, "target"))
        select(); policy.disconnected(peer)
        assertFalse(policy.protectsHealthyEld(peer, "target"))
        select(); policy.clear()
        assertFalse(policy.protectsHealthyEld(peer, "target"))
    }
    @Test fun nativeFailureStillAllowsTheExistingWatchdogFallbackAndRetiredGenerationCannotBeProtected() {
        health = EldEncoderHealth(peer, 1, true); select()
        assertFalse(policy.protectsHealthyEld(peer, "target"))
        val owner = checkNotNull(policy.owner)
        assertEquals(owner, policy.poll(checkNotNull(policy.candidate())))
        health = health!!.copy(failed = false)
        assertFalse(policy.protectsHealthyEld(peer, "target"))
        health = health!!.copy(generation = 2)
        assertTrue(policy.protectsHealthyEld(peer, "target"))
    }

    @Test fun nativeSnapshotIncludesTheWholeGenerationAndUnsignedAddressOrIsIgnored() {
        val values = longArrayOf(0x100000001L, 1, 1, 2, 3, 4, 128, 255)
        assertEquals(EldEncoderHealth(listOf(1, 2, 3, 4, 128, 255), values[0], true), EldEncoderHealth.fromNative(values))
        assertNull(EldEncoderHealth.fromNative(null))
        assertNull(EldEncoderHealth.fromNative(values.copyOf(7)))
        for ((index, bad) in listOf(0 to 0L, 1 to 2L, 2 to -1L, 7 to 256L)) {
            assertNull(EldEncoderHealth.fromNative(values.copyOf().apply { this[index] = bad }))
        }
        assertNull(EldEncoderHealth.fromNative(longArrayOf(1, 0, 0, 0, 0, 0, 0, 0)))
    }

    @Test fun failedGenerationMustStillMatchAtDispatchAndMissingConfirmationDoesNotSpendTheAttempt() {
        val failed = EldEncoderHealth(peer, 5, true)
        var reads = 0
        val monitor = EldFailurePolicy { if (++reads == 2) null else failed }
        monitor.connected(peer)
        monitor.selected(peer, "target")
        monitor.codec(peer, EldCodecIdentity.MODULE_CODEC_ID)
        val candidate = checkNotNull(monitor.candidate())
        reads = 0
        assertNull(monitor.poll(candidate))
        assertEquals(5L, monitor.poll(candidate)?.generation)
        assertNull(monitor.poll(candidate))
    }
}
