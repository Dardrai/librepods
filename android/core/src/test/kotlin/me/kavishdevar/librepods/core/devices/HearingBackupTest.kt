/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.devices

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AudioSourceType
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier.HEARING_AID_GENERIC
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier.HPS_GAIN_SWIPE
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier.OWNS_CONNECTION
import me.kavishdevar.librepods.core.bluetooth.att.ATTHandle
import me.kavishdevar.librepods.core.data.apple.BuddyState
import me.kavishdevar.librepods.core.devices.HearingChange.*
import me.kavishdevar.librepods.core.devices.HearingRestoreResult.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class HearingBackupTest {
    private val address = "02:00:00:00:00:31"
    private val info = AppleMetadata(model = AirPodsModel.AIRPODS_PRO_3, modelNumber = "A3063",
        serialNumber = "test-pair", leftSerialNumber = "test-left", rightSerialNumber = "test-right", version1 = "9B47")
    private val pair = requireNotNull(AppleState(controlSession = 1, liveFirmwareMetadata = info).hearingBackupPair(address))
    private fun flag(on: Boolean): Byte = if (on) 1 else 2
    private fun worn(left: ComponentStatus, right: ComponentStatus) = setOf(
        DeviceComponentState(DeviceComponent.LEFT, left), DeviceComponentState(DeviceComponent.RIGHT, right))

    // Distinct values for all eight thresholds per side and the independent adjustment words.
    private fun fitting(own: Float = .4f) = ByteBuffer.allocate(104).order(ByteOrder.LITTLE_ENDIAN).apply {
        put(byteArrayOf(2, 2, 0x60, 0))
        repeat(2) { side ->
            repeat(8) { putFloat(10f + side * 8 + it) }
            putFloat(.12f + side).putFloat(.35f - side).putFloat(1f).putFloat(.52f - .1f * side)
        }
        putFloat(own)
    }.array()

    private fun transparency(on: Boolean = false) = ByteBuffer.allocate(104).order(ByteOrder.LITTLE_ENDIAN)
        .putFloat(0, if (on) 1f else 0f).putFloat(4, -0.0f).putFloat(100, .75f).array()

    private fun state(
        active: Boolean = false, shared: Boolean = false, voice: Boolean = false, media: Boolean = false,
        curve: Float = 0f, enrollment: Byte = 0, gain: Byte = 1, support: ByteArray = byteArrayOf(1),
    ): AppleState {
        val pme = ByteBuffer.allocate(140).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(byteArrayOf(4, 0, 4, 0, 0x53, 0, 0x84.toByte(), 0, 2, enrollment, flag(voice), flag(media)))
            if (curve != 0f) repeat(32) { putFloat(curve + .125f * it) }
        }.array()
        val modes = HearingModes()
            .withReport(byteArrayOf(4, 0, 4, 0, 9, 0, 0x2c, 1, flag(active), 0, 0))
            .withReport(byteArrayOf(4, 0, 4, 0, 9, 0, 0x33, flag(shared), 0, 0, 0))
            .withReport(pme)
        return AppleState(controlSession = 7, liveWearReport = true, liveFirmwareMetadata = info, hearingModes = modes,
            componentState = worn(ComponentStatus.OUT_OF_EAR, ComponentStatus.OUT_OF_EAR),
            liveControlReports = setOf(HPS_GAIN_SWIPE, HEARING_AID_GENERIC),
            controlStates = mapOf(HPS_GAIN_SWIPE to byteArrayOf(gain), HEARING_AID_GENERIC to support))
    }

    private fun capture(live: AppleState = state(), profile: ByteArray = fitting(), ct: ByteArray = transparency()) =
        requireNotNull(HearingBackup.capture(pair, live, profile, ct))

    @Test fun reconnectUsesFreshIdentityAndReportsWithoutDependingOnPrimaryOrName() {
        val first = state()
        val second = first.copy(controlSession = 9, leftIsPrimary = false,
            liveFirmwareMetadata = info.copy(modelNumber = "A3064", name = "renamed"))
        assertEquals(pair, second.hearingBackupPair(address))
        val old = capture(first)
        val restored = requireNotNull(HearingBackup.decode(pair, old.encode()))
        assertTrue(restored.changesFrom(capture(second)).isEmpty())
        val refreshed = second.copy(hearingAidData = fitting(), transparencyData = transparency())
        assertTrue(restored.stillMatches(refreshed))
        assertFalse(restored.stillMatches(refreshed.copy(hearingAidData = fitting(.8f))))
        assertFalse(restored.stillMatches(refreshed.copy(controlSession = 0)))
        assertFalse(restored.stillMatches(refreshed.copy(hearingModes = HearingModes())))
        assertNull(first.copy(controlSession = 0).hearingBackupPair(address))
        assertNull(first.hearingBackupPair(""))
        assertNotEquals(pair, first.hearingBackupPair("02:00:00:00:00:32"))
        for (invalid in listOf(null, info.copy(model = AirPodsModel.UNKNOWN), info.copy(version1 = "9B48"),
            info.copy(leftSerialNumber = ""), info.copy(rightSerialNumber = "test-left"), info.copy(serialNumber = "a|b"))) {
            assertNull(second.copy(liveFirmwareMetadata = invalid).hearingBackupPair(address))
        }
        for (changed in listOf(info.copy(serialNumber = "other"), info.copy(leftSerialNumber = "other"),
            info.copy(rightSerialNumber = "other"))) {
            val replacement = requireNotNull(second.copy(liveFirmwareMetadata = changed).hearingBackupPair(address))
            assertNull(HearingBackup.decode(replacement, old.encode()))
        }
        val modes = second.hearingModes
        for (missing in listOf(modes.copy(hearingRevision = 0), modes.copy(assistRevision = 0),
            modes.copy(pmeRevision = 0), modes.copy(hearingReport = null), modes.copy(pmeReport = null))) {
            assertNull(HearingBackup.capture(pair, second.copy(hearingModes = missing), fitting(), transparency()))
        }
    }

    @Test fun oldWearAndIncompleteRestoreCannotAuthorizeAnotherWrite() {
        val original = state()
        val partial = original.copy(hearingRestoreUnconfirmed = true)
        assertFalse(partial.scopeAudioRoute(7).backupReady(true))
        val reconnect = partial.copy(controlSession = 9).scopeAudioRoute(7)
        assertFalse(reconnect.backupReady(true))
        assertFalse(original.scopeAudioRoute(null).backupReady(true))
        assertTrue(reconnect.copy(liveWearReport = true).backupReady(true))
    }

    @Test fun swipeTimeoutCannotPromoteOldReportToCurrentSetting() {
        val original = state()
        val previous = original.controlStates[HPS_GAIN_SWIPE]
        val pending = original.withControlRequest(HPS_GAIN_SWIPE, byteArrayOf(2), previous)
        val expired = pending.copy(requestedControls = emptyMap())
        assertTrue(expired.gainSwipeUnconfirmed)
        assertFalse(expired.backupReady(true))
        assertNull(HearingBackup.capture(pair, expired, fitting(), transparency()))
        assertTrue(expired.withControlReport(HPS_GAIN_SWIPE, byteArrayOf(4)).gainSwipeUnconfirmed)
        val confirmed = expired.withControlReport(HPS_GAIN_SWIPE, byteArrayOf(2, 0, 0, 0))
        assertTrue(confirmed.backupReady(true))
        assertEquals(setOf(GAIN_SWIPE), capture(original).changesFrom(capture(confirmed)))
        assertFalse(confirmed.withControlRequest(HPS_GAIN_SWIPE, byteArrayOf(2), previous).gainSwipeUnconfirmed)
        assertFalse(expired.copy(controlSession = 8).scopeAudioRoute(7).gainSwipeUnconfirmed)
    }

    @Test fun changingSourcesNeedsNewCurvesAlongsideTheNewFlag() {
        val old = state(curve = .5f).hearingModes
        val target = state(shared = true).hearingModes
        val command = requireNotNull(target.assistReport)
        val gateOnly = old.withReport(command)
        assertFalse(gateOnly.confirmsBackupSource(old, command))
        val both = gateOnly.withReport(requireNotNull(target.pmeReport))
        assertTrue(both.confirmsBackupSource(old, command))
        assertFalse(both.confirmsBackupSource(old, requireNotNull(old.assistReport)))
    }

    @Test fun readAllowsWearButRestoreRequiresBothOutAndUncontestedIdleControl() {
        val base = state()
        for (left in ComponentStatus.entries) for (right in ComponentStatus.entries) {
            val live = base.copy(componentState = worn(left, right))
            val readable = setOf(ComponentStatus.IN_EAR, ComponentStatus.OUT_OF_EAR)
            assertEquals(left in readable && right in readable, live.backupReady(false))
            assertEquals(left == ComponentStatus.OUT_OF_EAR && right == ComponentStatus.OUT_OF_EAR, live.backupReady(true))
        }
        val request = base.accommodationsRequest
        for (invalid in listOf(base.copy(componentState = emptySet()),
            base.copy(componentState = base.componentState + DeviceComponentState(DeviceComponent.LEFT, ComponentStatus.IN_EAR)),
            base.copy(owns = false, liveControlReports = setOf(OWNS_CONNECTION)),
            base.copy(audioSource = base.audioSource.copy(type = AudioSourceType.CALL)),
            base.copy(audioSource = base.audioSource.copy(type = AudioSourceType.MEDIA), remoteMediaSender = base.audioSource.mac),
            base.copy(hearingModes = base.hearingModes.copy(pending = HearingMode.MEDIA_ASSIST)),
            base.copy(hearingModes = base.hearingModes.copy(uncertain = HearingMode.HEARING_AID)),
            base.copy(accommodationsRequest = request.copy(pending = true)),
            base.copy(accommodationsRequest = request.copy(requested = AccommodationsSelection(true, false, null))),
            base.copy(accommodationsRequest = request.copy(result = AccommodationsResult.UNCONFIRMED)),
            base.copy(hrmState = BuddyState.WAITING), base.copy(headTrackingState = BuddyState.ACTIVE))) {
            assertFalse(invalid.backupReady(false))
            assertFalse(invalid.backupReady(true))
        }
    }

    @Test fun allRecordsAreCopiedAndOptionalReportsCannotComeFromCache() {
        val live = state(voice = true, curve = -4f, support = byteArrayOf(1, 0, 2))
        val profile = fitting()
        val ct = transparency()
        val saved = capture(live, profile, ct)
        val wire = saved.encode()
        profile.fill(0)
        ct.fill(0)
        live.hearingModes.pmeReport!!.fill(0)
        live.controlStates.getValue(HEARING_AID_GENERIC).fill(0)
        val decoded = requireNotNull(HearingBackup.decode(pair, wire))
        assertArrayEquals(wire, saved.encode())
        assertArrayEquals(wire, decoded.encode())
        assertArrayEquals(fitting(), decoded.fitting)
        assertArrayEquals(transparency(), decoded.transparency)
        assertArrayEquals(byteArrayOf(1, 0, 2, 0), decoded.support)
        val cached = capture(state().copy(liveControlReports = emptySet()))
        assertFalse(cached.hasGainSwipe)
        assertFalse(cached.hasSupport)
        assertNotNull(HearingBackup.decode(pair, cached.encode()))
        for (id in listOf(HEARING_AID_GENERIC, HPS_GAIN_SWIPE)) {
            val queued = state().copy(requestedControls = mapOf(id to byteArrayOf(2)))
            assertNull(HearingBackup.capture(pair, queued, fitting(), transparency()))
        }
    }

    @Test fun malformedOrUnfittedRecordsAreNeverRestoreCandidates() {
        val wire = capture().encode()
        assertNull(HearingBackup.decode(pair, wire.copyOf(wire.size - 1)))
        assertNull(HearingBackup.decode(pair, wire + byteArrayOf(0)))
        val version = wire.copyOf().also { it[0] = 0 }
        assertNull(HearingBackup.decode(pair, version))
        for (bytes in listOf(fitting().copyOf(100), fitting(Float.NaN), fitting().also { it[1] = 0 },
            fitting().also { it[2] = 0x61 }, fitting().also { it.fill(0, 92, 96) })) {
            assertNull(HearingBackup.capture(pair, state(), bytes, transparency()))
        }
        assertNull(HearingBackup.capture(pair, state(), fitting(), transparency().copyOf(100)))
        assertNull(HearingBackup.capture(pair, state(gain = 3), fitting(), transparency()))
        assertNull(HearingBackup.capture(pair, state(support = ByteArray(5)), fitting(), transparency()))
        val corrupt = wire.copyOf().also { it.fill(0, 33 + 44, 33 + 48) }
        assertNull(HearingBackup.decode(pair, corrupt))
    }

    private fun replay(saved: HearingBackup, vararg reads: HearingBackup?): List<HearingRestore.Step> {
        val steps = mutableListOf<HearingRestore.Step>()
        val queue = reads.iterator()
        val result = runBlocking {
            HearingRestore(saved, requireNotNull(reads.first())).run({ queue.next() }) { before, step ->
                assertSame(reads[steps.size], before)
                steps.add(step)
                true
            }
        }
        assertEquals(RESTORED, result)
        assertFalse(queue.hasNext())
        assertEquals(reads.size - 1, steps.size)
        return steps
    }

    @Test fun wholeAudiogramIsOneWriteEachWayAndPreservesTheOriginal() {
        val data = fitting()
        val numbers = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        numbers.putFloat(4, 0f).putFloat(8, .25f).putFloat(12, 1f).putFloat(52, 90f)
        val original = capture(profile = data)
        val disk = original.encode()
        val temporary = requireNotNull(original.trialTarget(original, true))
        val after = ByteBuffer.wrap(temporary.fitting).order(ByteOrder.LITTLE_ENDIAN)
        for (start in listOf(4, 52)) for (i in 0..7) {
            val n = start + i * 4
            assertEquals(1f, kotlin.math.abs(after.getFloat(n) - numbers.getFloat(n)), .00001f)
        }
        for (i in data.indices) if (i !in 4..35 && i !in 52..83) assertEquals(data[i], temporary.fitting[i])
        assertEquals(setOf(FITTING), original.changesFrom(temporary))
        assertEquals(ATTHandle.HEARING_AID, replay(temporary, original, temporary).single().handle)
        val reopened = requireNotNull(HearingBackup.decode(pair, disk))
        val newReading = capture(state().copy(controlSession = 10, leftIsPrimary = false),
            temporary.fitting.copyOf().apply { this[2] = 0x64 })
        val back = requireNotNull(reopened.trialTarget(newReading, false))
        assertEquals(ATTHandle.HEARING_AID, replay(back, newReading, original).single().handle)
        assertArrayEquals(disk, back.encode())
        assertArrayEquals(disk, original.encode())
    }

    @Test fun neverRestoreOverUnexpectedThresholdsOrOtherChangesDuringATrial() {
        val original = capture()
        val temporary = requireNotNull(original.temporaryAudiogram())
        assertNull(original.trialTarget(original, false))
        assertNull(original.trialTarget(temporary, true))
        for (i in listOf(4, 35, 36, 52, 83, 88, 100)) {
            val other = temporary.fitting.copyOf()
            other[i] = (other[i].toInt() xor 1).toByte()
            val changed = HearingBackup.capture(pair, state(), other, transparency()) ?: continue
            assertNull(original.trialTarget(changed, false))
        }
        assertNull(original.trialTarget(capture(state(gain = 2), temporary.fitting), false))
        assertNull(original.trialTarget(capture(state(gain = 2)), true))
    }

    @Test fun onlyCountMayNormalizeAndWriteChangesJustTheFitting() {
        val saved = capture()
        val write = fitting().also { it[2] = 0x64 }
        val fresh = capture(profile = write)
        assertTrue(saved.changesFrom(fresh).isEmpty())
        assertFalse(saved.restorableFrom(fresh))
        for (i in write.indices) {
            val altered = write.copyOf().also { it[i] = (it[i].toInt() xor 1).toByte() }
            assertFalse("different byte $i", HearingBackup.sameFitting(saved.fitting, altered))
        }
        val edited = capture(profile = fitting(.6f))
        assertTrue(saved.onlyOwnVoiceChangedInFitting(edited))
        val changedThreshold = fitting(.6f).also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putFloat(4, 17f) }
        assertFalse(saved.onlyOwnVoiceChangedInFitting(capture(profile = changedThreshold)))
        val step = replay(saved, edited, fresh).single()
        assertEquals(FITTING, step.field)
        assertEquals(ATTHandle.HEARING_AID, step.handle)
        assertArrayEquals(write, step.bytes)
        assertArrayEquals(fitting(), saved.fitting)
    }

    @Test fun legacyPreservesSplitDestinationsAndReportsEnrollmentZeroButSendsTwo() {
        for (voice in listOf(false, true)) {
            val saved = capture(state(voice = voice, media = !voice, curve = 2f))
            val current = capture(state(voice = !voice, media = voice, curve = 1f))
            assertEquals(false, saved.modes.mediaAssistEnabled)
            assertEquals(setOf(DESTINATIONS, CURVES), saved.changesFrom(current))
            val step = replay(saved, current, saved).single()
            assertEquals(DESTINATIONS, step.field)
            assertArrayEquals(saved.pme.copyOf().apply { this[9] = 2 }, step.bytes)
            assertEquals(0, saved.pme[9].toInt())
            val onlyCurve = capture(state(voice = voice, media = !voice, curve = 1f))
            assertArrayEquals(step.bytes, replay(saved, onlyCurve, saved).single().bytes)
        }
    }

    @Test fun clinicalSourceHidesLegacyCurvesBeforeEditingOnlyTheDestinationFlags() {
        val legacy = capture(state(voice = true, curve = -6f))
        val masked = capture(state(shared = true, voice = true))
        val target = capture(state(shared = true, media = true))
        val steps = replay(target, legacy, masked, target)
        assertEquals(listOf(SOURCE, DESTINATIONS), steps.map { it.field })
        assertArrayEquals(target.source, steps.first().bytes)
        assertArrayEquals(masked.pme.copyOf().apply { this[10] = 2; this[11] = 1 }, steps.last().bytes)
        // The inverse transition reveals the old curves with no need for a legacy write.
        assertArrayEquals(legacy.source, replay(legacy, masked, legacy).single().bytes)
    }

    @Test fun neverOverwriteJustRevealedCurvesWithoutReview() = runBlocking {
        val saved = capture()
        val masked = capture(state(shared = true))
        val reads = listOf(masked, capture(state(curve = 1f))).iterator()
        val sent = mutableListOf<HearingChange>()
        assertEquals(PARTIAL, HearingRestore(saved, masked).run({ reads.next() }) { _, step ->
            sent.add(step.field)
            true
        })
        assertEquals(listOf(SOURCE), sent)
    }

    @Test fun stopConflictingProcessorFirstAndGainSwipeLast() {
        val before = capture(state(gain = 2), fitting(.5f), transparency(true))
        val off = capture(state(gain = 2), fitting(.5f))
        val fitted = capture(state(gain = 2))
        val gate = capture(state(shared = true, gain = 2))
        val active = capture(state(shared = true, active = true, gain = 2))
        val target = capture(state(shared = true, active = true))
        val steps = replay(target, before, off, fitted, gate, active, target)
        assertEquals(listOf(TRANSPARENCY, FITTING, SOURCE, ACTIVATION, GAIN_SWIPE), steps.map { it.field })
        assertEquals(ATTHandle.TRANSPARENCY, steps.first().handle)
        assertArrayEquals(off.transparency, steps.first().bytes)
        assertArrayEquals(target.hearing, steps[3].bytes)
        assertArrayEquals(byteArrayOf(4, 0, 4, 0, 9, 0, 0x2f, 1, 0, 0, 0), steps.last().bytes)
        val custom = capture(state(gain = 2), ct = transparency(true))
        assertEquals(listOf(ACTIVATION, SOURCE, TRANSPARENCY),
            replay(custom, active, gate, fitted, custom).map { it.field })
    }

    @Test fun noOpUnsafeOrChangedSinceReviewNeverIssueAWireCommand() = runBlocking {
        val saved = capture()
        val edited = capture(profile = fitting(.7f))
        val noGain = capture(state().copy(liveControlReports = setOf(HEARING_AID_GENERIC)))
        val masked = capture(state(shared = true, voice = true))
        val unusual = capture(state(shared = true, voice = true, curve = 3f))
        val other = requireNotNull(HearingBackup.capture("fd".repeat(32), state(), fitting(), transparency()))
        for ((target, live) in listOf(saved to saved, saved to other, saved to noGain, noGain to saved,
            saved to capture(state(support = byteArrayOf(2))), saved to capture(state(enrollment = 2)),
            capture(state(enrollment = 1, curve = 2f)) to capture(state(enrollment = 1)),
            unusual to masked, masked to unusual)) {
            assertFalse(target.restorableFrom(live))
            assertEquals(RECHECK, HearingRestore(target, live).run({ live }) { _, _ -> throw AssertionError("unexpected write") })
        }
        for (changed in listOf(null, saved, capture(state(gain = 2), fitting(.7f)))) {
            assertEquals(RECHECK, HearingRestore(saved, edited).run({ changed }) { _, _ -> throw AssertionError("unreviewed") })
        }
    }

    @Test fun lostOwnerIgnoredWriteOrUnexpectedControlChangeStopsWithoutRetry() = runBlocking {
        val original = capture(profile = fitting(.8f))
        val saved = capture(state(gain = 2))
        for (after in listOf(null, original, capture(profile = fitting(.9f)), saved, capture(state(support = byteArrayOf(2))))) {
            var sends = 0
            val result = HearingRestore(saved, original).run({ if (sends == 0) original else after }) { _, step ->
                assertEquals(FITTING, step.field)
                sends++
                true
            }
            assertEquals(PARTIAL, result)
            assertEquals(1, sends)
        }
        val restore = HearingRestore(saved, original)
        assertEquals(RECHECK, restore.run({ throw java.io.IOException() }) { _, _ -> false })
        assertEquals(PARTIAL, restore.run({ original }) { _, _ -> false })
        assertEquals(PARTIAL, restore.run({ original }) { _, _ -> throw java.io.IOException() })
        try {
            restore.run({ original }) { _, _ -> throw CancellationException() }
            fail("Cancellation must escape the restore coordinator")
        } catch (_: CancellationException) {
            // Cancellation releases the outer session lock.
        }
    }
}
