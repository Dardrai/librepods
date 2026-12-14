/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

import me.kavishdevar.librepods.BuildConfig
import org.junit.Assert.*
import org.junit.Test

class NativeGameTransportSecurityTest {
    private val rules = NativeGameTransportRules
    private val process = "11111111-1111-4111-8111-111111111111"
    private val client = "22222222-2222-4222-8222-222222222222"
    private val other = "33333333-3333-4333-8333-333333333333"
    private val peer = byteArrayOf(1, 2, 3, 4, 5, 6)

    @Test fun hearingBenchOnlyAcceptsItsPeerAndFixedTrialNumbers() {
        val op = rules.HEARING_BENCH
        assertEquals(11, op)
        // Trial 0 stops the current check. It requires the same well-formed peer as the starts.
        for (trial in 0..6) assertTrue(rules.validPayload(op, peer, 0, 0, interval = trial))
        for (trial in listOf(Int.MIN_VALUE, -1, 7, 9, 11, Int.MAX_VALUE))
            assertFalse(rules.validPayload(op, peer, 0, 0, interval = trial))
        for (bad in listOf(null, ByteArray(6), ByteArray(6) { -1 }, peer.copyOf(5), peer.copyOf(7)))
            for (trial in listOf(0, 1)) assertFalse(rules.validPayload(op, bad, 0, 0, interval = trial))
    }

    @Test fun exactVolumeAcceptsOnlyKnownActionsAndOnlyStartTakesATarget() {
        fun allowed(n: Int, action: Int = 1, operation: Int = rules.EXACT_VOLUME) =
            rules.validPayload(operation, peer, 0, 0, interval = action, volumeTarget = n)
        assertTrue(allowed(1) && allowed(79) && allowed(126))
        assertFalse(allowed(0) || allowed(-1) || allowed(127) || allowed(128))
        assertFalse(allowed(79, 0) || allowed(79, 2) || allowed(79, 1, rules.HEARING_BENCH))
        assertEquals(3, rules.VOLUME_SNAPSHOT)
        for (target in 1..126) assertFalse(allowed(target, rules.VOLUME_SNAPSHOT))
        val op = rules.EXACT_VOLUME
        assertEquals(12, op)
        for (action in 0..rules.VOLUME_SNAPSHOT) {
            assertTrue(rules.validPayload(op, peer, 0, 0, interval = action))
            for (bad in listOf(null, ByteArray(6), ByteArray(6) { -1 }, peer.copyOf(5), peer.copyOf(7)))
                assertFalse(rules.validPayload(op, bad, 0, 0, interval = action))
        }
        // A wire volume, UI index or hearing encoder trial cannot become a raw volume write.
        for (action in listOf(Int.MIN_VALUE, -1, 4, 6, 16, 81, 103, 127, 128, Int.MAX_VALUE))
            assertFalse(rules.validPayload(op, peer, 0, 0, interval = action))
    }

    @Test fun snapshotRequiresTheExpectedServerAndAValidObserverReplyInAPrivateBuild() {
        val fields = longArrayOf(7, 42, 1100, 80, 80, 80, 15, 0)
        val reply = NativeGameTransportClient.Reply(rules.OK, fields, process)
        val expected = VolumeProof(7, 42, 1100, 80, 80, 80, 15, false)
        assertEquals(if (BuildConfig.HEARING_BENCH) expected else null, reply.volumeProof(process))
        assertNull(reply.volumeProof(other))
        assertNull(reply.copy(server = null).volumeProof(process))
        assertNull(reply.copy(status = rules.UNAVAILABLE).volumeProof(process))
        // A missing or ambiguous control channel has generation zero.
        assertNull(reply.copy(values = fields.copyOf().apply { this[0] = 0 }).volumeProof(process))
        assertNull(reply.copy(values = fields.copyOf().apply { this[3] = 128 }).volumeProof(process))
        assertNull(reply.copy(values = longArrayOf()).volumeProof(process))
        assertNull(reply.copy(values = longArrayOf(5, 81, 80, 80, 81)).volumeProof(process))
    }

    @Test fun privateChecksRejectGameModeFieldsAndCannotRestoreAnUnrelatedHold() {
        for ((op, last) in listOf(rules.HEARING_BENCH to 6, rules.EXACT_VOLUME to rules.VOLUME_SNAPSHOT)) {
            for (trial in 0..last) rejectGameModeFields(op, trial)
            assertEquals(0L, rules.timeoutRestoreSerial(op, 17, 18))
        }
    }

    private fun rejectGameModeFields(op: Int, trial: Int) {
        assertFalse(rules.validPayload(op, peer, 1, 0, interval = trial))
        assertFalse(rules.validPayload(op, peer, 0, 1, interval = trial))
        assertFalse(rules.validPayload(op, peer, 0, 0, encoderGeneration = 1, interval = trial))
        assertFalse(rules.validPayload(op, peer, 0, 0, aclHandle = 1, interval = trial))
        assertFalse(rules.validPayload(op, peer, 0, 0, holdSerial = 1, interval = trial))
        assertFalse(rules.validPayload(op, peer, 0, 0, interval = trial, drift = 1))
    }

    @Test fun privateChecksNeedTheCurrentQueriedSessionAndAUniqueRequest() {
        for (op in listOf(rules.HEARING_BENCH, rules.EXACT_VOLUME)) requireCurrentSession(op)
    }

    private fun requireCurrentSession(op: Int) {
        val session = NativeGameSession(process)
        val token = Any()
        assertEquals(rules.STALE, session.accept(token, client, 1, op, process))
        assertEquals(rules.OK, session.accept(token, client, 1, rules.QUERY, null))
        assertEquals(rules.STALE, session.accept(token, client, 2, op, null))
        assertEquals(rules.STALE, session.accept(token, client, 2, op, other))
        assertEquals(rules.BUSY, session.accept(Any(), client, 2, op, process))
        assertEquals(rules.OK, session.accept(token, client, 2, op, process))
        assertEquals(rules.STALE, session.accept(token, client, 2, op, process))
        assertTrue(session.release(token))
        assertEquals(rules.STALE, session.accept(token, client, 3, op, process))
        val restarted = NativeGameSession(other)
        assertEquals(rules.OK, restarted.accept(token, client, 4, rules.QUERY, null))
        assertEquals(rules.STALE, restarted.accept(token, client, 5, op, process))
        assertEquals(rules.OK, restarted.accept(token, client, 5, op, other))
    }

    @Test fun ordinaryServerBuildExcludesPrivateHearingAndVolumeCalls() {
        // Inspect the actual compiled server without loading Bluetooth or invoking JNI.
        val server = javaClass.getResourceAsStream("NativeGameTransportServer.class")
            ?.use { it.readBytes().toString(Charsets.ISO_8859_1) } ?: error("Missing transport server")
        assertEquals(BuildConfig.HEARING_BENCH, server.contains("hearingBench"))
        assertEquals(BuildConfig.HEARING_BENCH, server.contains("ExactVolumeSession"))
        assertEquals(BuildConfig.HEARING_BENCH, server.contains("volumeProof"))
    }

    @Test fun signaturePermissionDoesNotReplaceUidAndPackageChecks() {
        assertTrue(rules.requestSender(10345, rules.APP, 10345))
        for (uid in listOf(-1, 0, 1000, 1002, 2000, 10346))
            assertFalse(rules.requestSender(uid, rules.APP, 10345))
        assertFalse(rules.requestSender(10345, "another.signed.app", 10345))
        assertFalse(rules.requestSender(1002, rules.APP, 1002))
        assertFalse(rules.requestSender(10345, null, 10345))
        for (bluetooth in rules.BLUETOOTH_PACKAGES) {
            assertTrue(rules.replySender(1002, bluetooth, bluetooth))
            assertFalse(rules.replySender(-1, bluetooth, bluetooth))
            assertFalse(rules.replySender(0, bluetooth, bluetooth))
            assertFalse(rules.replySender(1002, rules.APP, bluetooth))
            assertFalse(rules.replySender(1002, bluetooth, "unknown.bluetooth"))
            assertFalse(rules.replySender(1002, rules.BLUETOOTH_PACKAGES.first { it != bluetooth }, bluetooth))
        }
    }

    @Test fun onlyAQueryCanEstablishANewLeaseAndEveryMutationUsesTheProcessNonce() {
        val session = NativeGameSession(process)
        val token = Any()
        assertEquals(rules.STALE, session.accept(token, client, 1, rules.PROBE_FLUSH, process))
        assertEquals(rules.OK, session.accept(token, client, 1, rules.QUERY, null))
        assertEquals(rules.STALE, session.accept(token, client, 2, rules.PROBE_FLUSH, other))
        assertEquals(rules.STALE, session.accept(token, client, 2, rules.PROBE_FLUSH, null))
        assertEquals(rules.OK, session.accept(token, client, 2, rules.PROBE_FLUSH, process))
    }

    @Test fun replayAndAnotherOwnerCannotConsumeOrStealTheLiveLease() {
        val session = NativeGameSession(process)
        val token = Any()
        val stranger = Any()
        assertEquals(rules.OK, session.accept(token, client, 10, rules.QUERY, null))
        assertEquals(rules.STALE, session.accept(token, client, 10, rules.PROBE_FLUSH, process))
        assertEquals(rules.STALE, session.accept(token, client, 9, rules.CANCEL, process))
        assertEquals(rules.BUSY, session.accept(stranger, other, Long.MAX_VALUE, rules.QUERY, null))
        assertEquals(rules.BUSY, session.accept(token, other, 11, rules.CANCEL, process))
        assertEquals(rules.OK, session.accept(token, client, 11, rules.POLL, process))
        assertFalse(session.release(stranger))
        assertEquals(rules.OK, session.accept(token, client, 12, rules.CANCEL, process))
    }

    @Test fun binderDeathReleasesOnlyItsOwnSessionAndOldProcessNoncesNeverAuthorizeWrites() {
        val old = NativeGameSession(process)
        val oldToken = Any()
        assertEquals(rules.OK, old.accept(oldToken, client, 1, rules.QUERY, null))
        assertTrue(old.release(oldToken))
        val newToken = Any()
        assertEquals(rules.OK, old.accept(newToken, other, 1, rules.QUERY, null))
        assertFalse(old.release(oldToken))
        assertEquals(rules.OK, old.accept(newToken, other, 2, rules.POLL, process))
        val restarted = NativeGameSession(other)
        assertEquals(rules.OK, restarted.accept(newToken, client, 50, rules.QUERY, process))
        assertEquals(rules.STALE, restarted.accept(newToken, client, 51, rules.PROBE_FLUSH, process))
        assertEquals(rules.OK, restarted.accept(newToken, client, 51, rules.PROBE_FLUSH, other))
    }

    @Test fun malformedNoncesAndNonpositiveRequestIdsNeverClaimALease() {
        for (nonce in listOf("", "x".repeat(36), "A" + client.drop(1), client.dropLast(1), "$client/")) {
            val session = NativeGameSession(process)
            assertEquals(rules.INVALID, session.accept(Any(), nonce, 1, rules.QUERY, null))
            assertEquals(rules.OK, session.accept(Any(), client, 1, rules.QUERY, null))
        }
        val session = NativeGameSession(process)
        assertEquals(rules.INVALID, session.accept(Any(), client, 0, rules.QUERY, null))
        assertEquals(rules.INVALID, session.accept(Any(), client, Long.MIN_VALUE, rules.QUERY, null))
    }

    @Test fun fixedOperationsRequireTheEntireLiveOwnerAndRejectExtraPayloads() {
        assertTrue(rules.validPayload(rules.QUERY, null, 0, 0))
        assertTrue(rules.validPayload(rules.POLL, null, 0, 1))
        assertTrue(rules.validPayload(rules.PROBE_FLUSH, peer, 7, 0, 8, 64))
        assertTrue(rules.validPayload(rules.READ_FLUSH, peer, 7, 0, 8, 64))
        assertFalse(rules.validPayload(999, peer, 7, 0, 8, 64))
        assertFalse(rules.validPayload(rules.PROBE_FLUSH, ByteArray(6), 7, 0, 8, 64))
        assertFalse(rules.validPayload(rules.PROBE_FLUSH, ByteArray(6) { -1 }, 7, 0, 8, 64))
        assertFalse(rules.validPayload(rules.PROBE_FLUSH, peer.copyOf(7), 7, 0, 8, 64))
        assertFalse(rules.validPayload(rules.PROBE_FLUSH, peer, 0, 0, 8, 64))
        assertFalse(rules.validPayload(rules.PROBE_FLUSH, peer, 7, 0, 0, 64))
        assertFalse(rules.validPayload(rules.PROBE_FLUSH, peer, 7, 0, 8, 0xf00))
        assertFalse(rules.validPayload(rules.PROBE_FLUSH, peer, 7, 1, 8, 64))
        assertFalse(rules.validPayload(rules.POLL, null, 0, 0))
        assertFalse(rules.validPayload(rules.CANCEL, peer, 0, 0))
        assertFalse(rules.validPayload(rules.QUERY, null, 0, 0, 1, 64))
    }

    @Test fun productionClockAndRestorationNeverInferAuthorityFromTheSharedAppLease() {
        assertTrue(rules.validPayload(rules.PREPARE, peer, 7, 0, 8, 64))
        assertTrue(rules.validPayload(rules.RESTORE, null, 0, 0, holdSerial = 10))
        assertTrue(rules.validPayload(rules.BEGIN_CLOCK, peer, 7, 0, 8, 64, 10, 9, 22))
        assertFalse(rules.validPayload(rules.BEGIN_CLOCK, peer, 7, 0, 8, 64, 0, 9, 22))
        assertFalse(rules.validPayload(rules.BEGIN_CLOCK, peer, 7, 0, 8, 64, 10, 10, 0))
        assertFalse(rules.validPayload(rules.BEGIN_CLOCK, peer, 7, 0, 8, 64, 10, 11, 501))
        assertTrue(rules.validPayload(rules.BEGIN_PACED_DRAIN, peer, 7, 0, 8, 64, 10, 11, 111))
        assertFalse(rules.validPayload(rules.BEGIN_PACED_DRAIN, peer, 7, 0, 8, 64, 10, 11, 112))
        assertFalse(rules.validPayload(rules.BEGIN_PACED_DRAIN, peer, 7, 0, 8, 64, 10, 9, 50))
        assertFalse(rules.validPayload(rules.RESTORE, null, 0, 0, holdSerial = 0))
        assertEquals(0, rules.timeoutRestoreSerial(rules.PREPARE, 0, 0).toInt())
        assertEquals(0, rules.timeoutRestoreSerial(rules.QUERY, 99, 99).toInt())
        assertEquals(10, rules.timeoutRestoreSerial(rules.POLL, 10, 0).toInt())
        assertEquals(11, rules.timeoutRestoreSerial(rules.BEGIN_CLOCK, 0, 11).toInt())
        assertEquals(11, rules.timeoutRestoreSerial(rules.BEGIN_PACED_DRAIN, 0, 11).toInt())
        // A different controller's unknown operation cannot authorize a broad owner cancellation.
        assertEquals(0, rules.timeoutRestoreSerial(rules.PROBE_FLUSH, 0, 0).toInt())
    }
}
