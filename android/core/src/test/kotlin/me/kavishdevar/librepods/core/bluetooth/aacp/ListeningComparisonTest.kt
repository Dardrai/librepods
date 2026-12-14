/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import me.kavishdevar.librepods.core.devices.AppleState
import org.junit.Assert.*
import org.junit.Test

class ListeningComparisonTest {
    private val source = AppleState(controlSession = 7, budRoleRaw = listOf(2, 0, 1, 0))
    private val archive = MticDiagnosticsArchive().apply { setEnabled(true) }
    private val session get() = checkNotNull(archive.listening.value)
    private fun start(at: Long = 1_000L) = archive.observePlayback(source, true, at, at + 10_000)
    private fun stop(at: Long) = archive.observePlayback(source, false, at, at + 10_000)
    private fun mark(kind: ListeningKind, at: Long) = archive.markListening(session.id, kind, at, at + 10_000)
    private fun offer(n: Long, at: Long) {
        val asset = MticDiagnosticTestData.complete(sequence = n).copy(offeredAtMillis = at + 250, completedAtMillis = at + 350)
        assertTrue(archive.retain(7, asset))
    }

    @Test fun anExplicitCleanMarkIsRequiredAndALaterFaultTakesPrecedence() {
        start()
        stop(6_000)
        offer(1, 6_000)
        assertNull(archive.state.value.listeningComparison())
        start(10_000)
        assertTrue(mark(ListeningKind.CLEAN, 11_000))
        assertTrue(mark(ListeningKind.HITCH, 12_000))
        assertFalse(mark(ListeningKind.CLEAN, 13_000))
        stop(15_000)
        assertFalse(mark(ListeningKind.DISTORTION, 15_010))
        offer(2, 15_000)
        val fault = checkNotNull(archive.state.value.listeningComparison())
        assertFalse(fault.latest.clean)
        assertNull(fault.reference)
        start(20_000)
        assertTrue(mark(ListeningKind.CLEAN, 24_500))
        assertNull(archive.state.value.listeningComparison())
        stop(25_000)
        offer(3, 25_000)
        val compared = checkNotNull(archive.state.value.listeningComparison())
        assertTrue(compared.latest.clean)
        assertEquals(fault.latest, compared.reference)
        assertEquals(9, compared.latest.audio.raw73.sum())
        offer(4, 25_000)
        assertNull(archive.state.value.listeningComparison())
    }

    @Test fun aDifferentSourceOrRetiredReportIsNeverAReference() {
        start()
        mark(ListeningKind.CLEAN, 5_900)
        stop(6_000)
        offer(1, 6_000)
        start(10_000)
        mark(ListeningKind.DISTORTION, 14_500)
        stop(15_000)
        offer(2, 15_000)
        val state = archive.state.value
        assertTrue(state.listeningComparison()?.reference?.clean == true)
        val old = state.reports.first()
        for (invalid in listOf(old.copy(sessionId = "other"), old.copy(retired = true),
            old.copy(nearbyPlayback = old.nearbyPlayback?.copy(primary = 1)),
            old.copy(connectionGeneration = 11), old.copy(routeGeneration = 20),
            old.copy(report = old.report.copy(side = 2)), old.copy(report = old.report.copy(role = 1)))) {
            val changed = state.copy(reports = listOf(invalid, state.reports.last()))
            assertNull(changed.listeningComparison()?.reference)
        }
        archive.retireSession(7)
        assertNull(archive.state.value.listeningComparison())
    }

    @Test fun conflictingOffersStayAmbiguousWhenTheFirstOneFallsOutOfHistory() {
        start()
        mark(ListeningKind.HITCH, 3_000)
        stop(6_000)
        offer(1, 6_000)
        offer(2, 6_000)
        assertNull(archive.state.value.listeningComparison())
        // Evict just the first of the two offers. The remaining duplicate is still ambiguous.
        val data = MticDiagnosticTestData
        val later = data.complete(List(63) { data.audio() }, sequence = 3)
        assertTrue(archive.retain(7, later.copy(offeredAtMillis = 8_000, completedAtMillis = 9_000)))
        assertEquals(2L, archive.state.value.reports.first().sequence)
        assertNull(archive.state.value.listeningComparison())
        offer(4, 6_000)
        assertNull(archive.state.value.listeningComparison())
    }

    @Test fun duplicateReportsCannotMakeAnOldFaultTheCleanRunsReference() {
        start()
        mark(ListeningKind.SILENCE, 3_000)
        stop(6_000)
        offer(1, 6_000)
        offer(2, 6_000)
        start(10_000)
        mark(ListeningKind.CLEAN, 13_000)
        stop(15_000)
        offer(3, 15_000)
        val run = checkNotNull(archive.state.value.listeningComparison())
        assertNull(run.reference)
        assertTrue(run.latest.clean)
    }

    @Test fun aRouteResetRetainsHistoryButRetiresPendingOffersAndTheCurrentComparison() {
        start()
        mark(ListeningKind.HITCH, 2_500)
        stop(6_000)
        offer(1, 6_000)
        val oldToken = archive.captureToken
        assertNotNull(archive.state.value.listeningComparison())
        archive.routeChanged()
        assertTrue(archive.state.value.reports.single().previousRoute)
        assertFalse(archive.state.value.reports.single().retired)
        assertNull(archive.state.value.listeningComparison())
        assertNull(archive.listening.value)
        assertFalse(archive.retain(7, MticDiagnosticTestData.complete(sequence = 2)))
        archive.observePlayback(source, true, 10_000, 20_000, oldToken)
        assertNull(archive.listening.value)
        start(10_000)
        mark(ListeningKind.CLEAN, 13_000)
        stop(15_000)
        val next = MticDiagnosticTestData.complete(token = checkNotNull(archive.captureToken), sequence = 3)
        assertTrue(archive.retain(7, next.copy(offeredAtMillis = 15_200, completedAtMillis = 15_400)))
        val comparison = checkNotNull(archive.state.value.listeningComparison())
        assertTrue(comparison.latest.clean)
        assertNull(comparison.reference)
    }

    @Test fun staleTapsAndClocksCannotMigrateToAnotherRun() {
        start()
        val id = session.id
        assertFalse(archive.markListening(id, ListeningKind.HITCH, 3_000, 18_000))
        assertTrue(mark(ListeningKind.SILENCE, 3_000))
        assertFalse(mark(ListeningKind.HITCH, 2_000))
        archive.observePlayback(source, false, 6_000, 17_000)
        assertNull(archive.listening.value)
        offer(1, 6_000)
        assertNull(archive.state.value.reports.single().nearbyPlayback)
        start(10_000)
        assertFalse(archive.markListening(id, ListeningKind.HITCH, 12_000, 22_000))
        val nextId = session.id
        archive.clear()
        assertTrue(archive.state.value.marks.isEmpty())
        start(10_000)
        assertFalse(archive.markListening(nextId, ListeningKind.HITCH, 12_000, 22_000))
        archive.setEnabled(false)
        assertNull(archive.listening.value)
        assertFalse(archive.markListening(nextId, ListeningKind.HITCH, 12_000, 22_000))
    }

    @Test fun senderDataHasSeparateClocksAndIsNeverCarriedAcrossAPause() {
        start()
        val id = session.id
        val owner = Any()
        archive.observeSender(id, ListeningSenderSample(owner, 11_100, expiredUnits = 1))
        archive.observeSender(id, ListeningSenderSample(owner, 11_400, 11_300_000, 31_000, 3))
        assertTrue(mark(ListeningKind.HITCH, 1_500))
        val tap = archive.state.value.marks.single()
        assertEquals(500L, tap.offsetMs)
        assertEquals(11_500L, tap.elapsedMs)
        assertEquals(1_500L, tap.atMillis)
        assertEquals(ListeningSenderEvidence(31_000, 200, 2, 300), tap.sender)
        stop(1_550)
        start(1_600)
        archive.observeSender(id, ListeningSenderSample(owner, 11_650, expiredUnits = 6))
        assertTrue(mark(ListeningKind.HITCH, 1_700))
        assertNull(archive.state.value.marks.last().sender)
        val json = Json.parseToJsonElement(archive.exportJson()).jsonObject
        assertEquals(2, json.getValue("marks").jsonArray.size)
        assertFalse(json.toString().contains(owner.toString()))
    }

    @Test fun unpairedMarksAreBoundedAndOptOutClearsThemWithoutReceiverTraffic() {
        start()
        repeat(70) { assertTrue(mark(ListeningKind.SILENCE, 1_000L + it)) }
        assertEquals(64, archive.state.value.marks.size)
        assertEquals(6L, archive.state.value.marks.first().offsetMs)
        archive.retireSession(7)
        assertEquals(64, archive.state.value.marks.size)
        assertNull(archive.listening.value)
        archive.setEnabled(false)
        assertTrue(archive.state.value.marks.isEmpty())
    }
}
