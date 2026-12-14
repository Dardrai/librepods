/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AudioSource
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AudioSourceType
import me.kavishdevar.librepods.core.devices.AppleState
import org.junit.Assert.*
import org.junit.Test

class MticPlaybackTest {
    private val source = AppleState(controlSession = 7, budRoleRaw = listOf(2, 0, 1, 0))
    private val archive = MticDiagnosticsArchive()
    private val asset = MticDiagnosticTestData.complete()

    @Test fun exactObservedEdgesUseOfferTimeAndRequireTheCurrentSessionAndCapture() {
        archive.setEnabled(true)
        archive.observePlayback(source, false, 90)
        archive.observePlayback(source, true, 100)
        assertNull(archive.playback.interval(7, asset))
        archive.observePlayback(source, false, 1_000)
        val pair = MticPlaybackInterval(7, 2, 100, 1_000)
        assertEquals(pair, archive.playback.interval(7, asset))
        assertEquals(pair, archive.playback.interval(7, asset.copy(offeredAtMillis = 2_000, completedAtMillis = 5_000)))
        assertNull(archive.playback.interval(7, asset.copy(offeredAtMillis = 999)))
        assertNull(archive.playback.interval(7, asset.copy(offeredAtMillis = 2_001)))
        assertNull(archive.playback.interval(7, asset.copy(captureToken = 2)))
        assertNull(archive.playback.interval(8, asset))
        archive.observePlayback(source, true, 1_100)
        assertNull(archive.playback.interval(7, asset))
    }

    @Test fun retainedReportsOnlyMatchOneRootAudioRowWithComparableDurationAndAnObservedStop() {
        archive.setEnabled(true)
        archive.observePlayback(source, true, 1_000)
        archive.observePlayback(source, false, 6_000)
        val offered = asset.copy(offeredAtMillis = 6_080, completedAtMillis = 9_000)
        assertTrue(archive.retain(7, offered))
        assertEquals(MticPlaybackInterval(7, 2, 1_000, 6_000), archive.state.value.reports.single().nearbyPlayback)
        assertTrue(archive.retain(7, offered.copy(sequence = 2, endpointId = 2)))
        assertNull(archive.state.value.reports.last().nearbyPlayback)
        val data = MticDiagnosticTestData
        val ambiguous = data.complete(listOf(data.audio(), data.audio()), sequence = 3)
        assertTrue(archive.retain(7, ambiguous.copy(offeredAtMillis = 6_080, completedAtMillis = 9_000)))
        assertTrue(archive.state.value.reports.takeLast(2).all { it.nearbyPlayback == null })
        val invalid = data.audio().copy(payload = ByteArray(450))
        val partial = data.complete(listOf(data.audio(), invalid), sequence = 5)
        assertTrue(archive.retain(7, partial.copy(offeredAtMillis = 6_080, completedAtMillis = 9_000)))
        assertNull(archive.state.value.reports.last().nearbyPlayback)
        archive.observePlayback(source, true, 10_000)
        archive.observePlayback(source, false, 40_000)
        assertTrue(archive.retain(7, asset.copy(sequence = 4, offeredAtMillis = 40_080, completedAtMillis = 43_000)))
        assertNull(archive.state.value.reports.last().nearbyPlayback)
    }

    @Test fun aFullBatchWithMultipleAudioRowsDoesNotClaimOneObservedInterval() {
        archive.setEnabled(true)
        archive.observePlayback(source, true, 1_000)
        archive.observePlayback(source, false, 6_000)
        val data = MticDiagnosticTestData
        val batch = data.complete(List(MticDiagnosticLimits.MAX_ROWS) { data.audio() })
        assertTrue(archive.retain(7, batch.copy(offeredAtMillis = 6_100, completedAtMillis = 6_800)))
        assertEquals(MticDiagnosticLimits.MAX_ROWS, archive.state.value.audioRecordCount)
        assertTrue(archive.state.value.reports.all { it.nearbyPlayback == null })
    }

    @Test fun aDelayedStartCannotRestoreARetiredSessionOrReplaceANewerOne() {
        archive.setEnabled(true)
        archive.retireSession(7)
        archive.observePlayback(source, true, 100)
        assertNull(archive.listening.value)
        val replacement = source.copy(controlSession = 8)
        archive.observePlayback(replacement, true, 200)
        val session = checkNotNull(archive.listening.value)
        archive.observePlayback(source, false, 300)
        archive.retireSession(7)
        assertEquals(session, archive.listening.value)
    }

    @Test fun partialDuplicateReversedOrChangedOwnerEdgesNeverProduceAnInterval() {
        archive.setEnabled(true)
        val call = AudioSource(MacAddress("01:02:03:04:05:06"), AudioSourceType.CALL)
        for (invalid in listOf(source.copy(controlSession = 0), source.copy(controlSession = 8),
            source.copy(budRoleRaw = listOf(1, 0, 1, 0)), source.copy(budRoleRaw = emptyList()),
            source.copy(budRoleRaw = listOf(0, 0, 1, 0)), source.copy(audioSource = call))) {
            archive.observePlayback(source, true, 100)
            archive.observePlayback(invalid, false, 200)
            assertNull(archive.playback.interval(7, asset))
        }
        archive.observePlayback(source, true, 100)
        archive.observePlayback(source, true, 110)
        archive.observePlayback(source, false, 200)
        assertNull(archive.playback.interval(7, asset))
        archive.observePlayback(source, true, 200)
        archive.observePlayback(source, false, 199)
        assertNull(archive.playback.interval(7, asset))
        archive.observePlayback(source, true, 100)
        archive.observePlayback(source, null, 150)
        archive.observePlayback(source, false, 200)
        assertNull(archive.playback.interval(7, asset))
    }

    @Test fun repeatedStartsCannotRecreateAnAmbiguousRunUntilStopOrRouteChange() {
        archive.setEnabled(true)
        archive.observePlayback(source, true, 100)
        val first = checkNotNull(archive.listening.value)
        for (time in 110L..140L step 10) {
            archive.observePlayback(source, true, time)
            assertNull(archive.listening.value)
        }
        assertFalse(archive.markListening(first.id, ListeningKind.HITCH, 150, 150))
        archive.observePlayback(source, false, 200)
        assertNull(archive.playback.interval(7, asset))

        archive.observePlayback(source, true, 300)
        archive.observePlayback(source, false, 900)
        assertEquals(MticPlaybackInterval(7, 2, 300, 900), archive.playback.interval(7, asset))
        archive.observePlayback(source, true, 1100)
        archive.observePlayback(source, true, 1200)
        archive.routeChanged()
        archive.observePlayback(source.copy(controlSession = 8), true, 1300)
        assertEquals(8L, archive.listening.value?.connectionGeneration)
    }

    @Test fun optInCannotRecoverOldEdgesAndClearRetirementOrOptOutDiscardCompletedPairs() {
        archive.observePlayback(source, true, 100)
        archive.setEnabled(true)
        archive.observePlayback(source, false, 900)
        assertNull(archive.playback.interval(7, asset))
        for (invalidate in listOf<() -> Unit>({ archive.clear() }, { archive.setEnabled(false) },
            { archive.retireSession(7) })) {
            archive.setEnabled(true)
            val current = asset.copy(captureToken = checkNotNull(archive.captureToken))
            archive.observePlayback(source, true, 100)
            archive.observePlayback(source, false, 900)
            assertNotNull(archive.playback.interval(7, current))
            invalidate()
            assertNull(archive.playback.interval(7, current))
        }
    }
}
