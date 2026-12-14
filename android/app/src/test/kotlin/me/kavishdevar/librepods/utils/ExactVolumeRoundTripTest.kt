/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

import org.junit.Assert.*
import org.junit.Test

class ExactVolumeRoundTripTest {
    private val base = VolumeProof(7, 41, 500, 81, -1, -1, -1, false)
    private val sent = VolumeProof(7, 42, 500, 81, 80, -1, 15, true)
    private val lower = sent.copy(confirmedMs = 1100, level = 80, accepted = 80, pending = false)
    private val restored = VolumeProof(7, 43, 1600, 81, 81, 81, 0, false)
    private fun begin() = checkNotNull(ExactVolumeRoundTrip.begin(base, 80, 1000))

    @Test fun exactRepliesHoldThenRestoreOnceEvenWhenTheLabelWraps() {
        val check = begin()
        assertNull(check.observe(base, 1000, false))
        assertNull(check.observe(sent, 1050, false))
        assertNull(check.observe(lower, 1100, false))
        assertEquals(ExactVolumeRoundTrip.HOLDING, check.phase)
        assertNull(check.observe(lower, 1449, false))
        assertEquals(81, check.observe(lower, 1450, false))
        assertEquals(ExactVolumeRoundTrip.RESTORING, check.phase)
        assertNull(check.observe(lower, 1480, true))
        assertNull(check.observe(restored.copy(pending = true, accepted = -1), 1500, true))
        assertNull(check.observe(restored, 1600, false))
        assertArrayEquals(longArrayOf(5, 81, 80, 80, 81), check.result())
        assertFalse(check.active)
        assertNull(check.observe(restored, 5000, true))
        check.abandon()
        assertEquals(ExactVolumeRoundTrip.VERIFIED, check.phase)
    }

    @Test fun cancelWaitsForAWitnessedRequestAndSkipsTheHold() {
        val check = begin()
        assertNull(check.observe(base, 1010, true))
        assertNull(check.observe(sent, 1040, true))
        assertEquals(81, check.observe(lower, 1100, true))
        assertNull(check.observe(lower, 1110, true))
        assertNull(check.observe(restored, 1600, true))
        assertEquals(ExactVolumeRoundTrip.VERIFIED, check.phase)

        val held = begin()
        assertNull(held.observe(lower, 1100, false))
        assertEquals(81, held.observe(lower, 1101, true))
        assertNull(held.observe(lower, 1102, true))
    }

    @Test fun replacementLinkOrUnrelatedCommandNeverTriggersACompensatingWrite() {
        for (other in listOf(
            lower.copy(generation = 8), lower.copy(serial = 40), lower.copy(serial = 43),
            lower.copy(request = 79), lower.copy(label = -1), lower.copy(label = 16),
        )) {
            val check = begin()
            assertNull(check.observe(other, 1100, true))
            assertEquals(ExactVolumeRoundTrip.CHANGED, check.phase)
            assertNull(check.observe(lower, 1200, true))
        }
        val check = begin()
        assertNull(check.observe(lower, 1100, false))
        assertNull(check.observe(lower.copy(level = 72), 1500, true))
        assertEquals(ExactVolumeRoundTrip.CHANGED, check.phase)
        assertNull(check.observe(lower, 1550, true))
    }

    @Test fun routeChangeDuringRestoreCannotVerifyThroughTheReplacement() {
        val check = begin()
        assertEquals(81, check.observe(lower, 1100, true))
        assertNull(check.observe(restored.copy(generation = 8), 1600, false))
        assertEquals(ExactVolumeRoundTrip.CHANGED, check.phase)
        assertNull(check.observe(restored, 1700, false))
        assertArrayEquals(longArrayOf(7, 81, 80, 80, -1), check.result())
    }

    @Test fun roundedLowerReplyCanOnlyProveRestoration() {
        val check = begin()
        assertEquals(81, check.observe(lower.copy(level = 79, accepted = 79), 1100, false))
        assertNull(check.observe(restored, 1600, false))
        assertArrayEquals(longArrayOf(9, 81, 80, 79, 81), check.result())
    }

    @Test fun unwitnessedSetCannotAuthorizeAnyRestore() {
        val check = begin()
        assertNull(check.observe(base, 2399, true))
        assertNull(check.observe(base, 2400, true))
        assertEquals(ExactVolumeRoundTrip.UNKNOWN, check.phase)
        assertNull(check.observe(lower, 2450, true))
    }

    @Test fun witnessedSetWithoutAcknowledgementRestoresOnceAtDeadline() {
        val check = begin()
        assertNull(check.observe(sent, 2399, false))
        assertEquals(81, check.observe(sent, 2400, false))
        assertNull(check.observe(sent, 2500, true))
        assertNull(check.observe(restored.copy(confirmedMs = 2600), 2600, false))
        assertArrayEquals(longArrayOf(9, 81, 80, -1, 81), check.result())
    }

    @Test fun staleFutureOrLateSetReplyCannotVerifyTheTrial() {
        for ((stamp, now) in listOf(999L to 1100L, 1101L to 1100L, 2401L to 2401L)) {
            val check = begin()
            assertEquals(81, check.observe(lower.copy(confirmedMs = stamp), now, false))
            assertNull(check.observe(restored.copy(confirmedMs = now + 100), now + 100, false))
            assertArrayEquals(longArrayOf(9, 81, 80, -1, 81), check.result())
        }
    }

    @Test fun missingRoundedOrLateRestoreRemainsUnconfirmedAndNeverRetries() {
        for (proof in listOf(
            lower, restored.copy(pending = true), restored.copy(confirmedMs = 2501),
            restored.copy(confirmedMs = 1099), restored.copy(accepted = -1),
            restored.copy(level = 82, accepted = 82), restored.copy(level = 79),
        )) {
            val check = begin()
            assertEquals(81, check.observe(lower, 1100, true))
            assertNull(check.observe(proof, 2501, true))
            assertEquals(ExactVolumeRoundTrip.UNKNOWN, check.phase)
            assertNull(check.observe(restored, 2600, false))
            assertEquals(ExactVolumeRoundTrip.UNKNOWN, check.phase)
        }
    }

    @Test fun onlyASettledRecentLevelCanAuthorizeALowerNonzeroTarget() {
        for (invalid in listOf(
            base.copy(generation = 0), base.copy(serial = 0), base.copy(confirmedMs = 0),
            base.copy(confirmedMs = 751), base.copy(confirmedMs = 1001), base.copy(pending = true),
            base.copy(level = 0), base.copy(level = 1), base.copy(level = 128),
        )) assertNull(ExactVolumeRoundTrip.begin(invalid, 80, 1000))
        for (target in listOf(-1, 0, 81, 82, 128)) {
            assertNull(ExactVolumeRoundTrip.begin(base, target, 1000))
        }
        assertNull(ExactVolumeRoundTrip.begin(base, 80, 300501))
        assertNotNull(ExactVolumeRoundTrip.begin(base, 80, 300500))
        assertNotNull(ExactVolumeRoundTrip.begin(base, 80, 750))
    }

    @Test fun parseRejectsMalformedTransportSnapshots() {
        val valid = longArrayOf(7, 42, 1100, 80, 80, 80, 15, 0)
        assertEquals(lower, VolumeProof.parse(valid))
        assertNull(VolumeProof.parse(null))
        assertNull(VolumeProof.parse(valid.copyOf(7)))
        assertNull(VolumeProof.parse(valid + 0L))
        for ((index, value) in listOf(0 to 0L, 1 to -1L, 2 to -1L, 3 to 128L, 4 to -2L,
            5 to 128L, 6 to 16L, 7 to 2L)) {
            assertNull(VolumeProof.parse(valid.copyOf().apply { this[index] = value }))
        }
    }
}
