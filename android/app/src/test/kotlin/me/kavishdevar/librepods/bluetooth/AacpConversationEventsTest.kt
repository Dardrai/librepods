package me.kavishdevar.librepods.bluetooth

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.kavishdevar.librepods.core.bluetooth.aacp.AACPManager
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AppleEvent
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.database.app.AppSettingsEntity
import me.kavishdevar.librepods.database.app.AppStateEntity
import me.kavishdevar.librepods.presentation.viewmodel.AppleViewModel
import me.kavishdevar.librepods.repository.AppDataRepository
import me.kavishdevar.librepods.repository.HeartRateRepository
import me.kavishdevar.librepods.repository.RecordingRepository
import kotlinx.coroutines.flow.MutableStateFlow
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = Application::class, shadows = [ProtocolReportSocketShadow::class])
class AacpConversationEventsTest {
    @Test fun eqDiscoverySurvivesHistoryRolloverButEndsWithTheConnection() = withTransport { device, socket ->
        assertFalse(device.state.value.customEqReported)
        device.aacp.processPacket(byteArrayOf(4, 0, 4, 0, 0x63, 0, 5, 0, 1, 2, 70, 50, 50), socket)
        assertTrue(device.state.value.customEqReported)
        repeat(256) { device.aacp.processPacket(modeReport(2 + it % 2), socket) }
        assertTrue(device.state.value.aacpPackets.none {
            it is me.kavishdevar.librepods.core.bluetooth.aacp.packet.CustomEqPacket
        })
        assertTrue(device.state.value.customEqReported)
        device.aacp.disconnect()
        assertFalse(device.state.value.customEqReported)
    }

    @Test fun repeatedCurveDuringEqWriteRemainsAuthoritative() = withTransport { device, socket ->
        val report = byteArrayOf(4, 0, 4, 0, 0x63, 0, 5, 0, 1, 2, 70, 50, 50)
        device.aacp.processPacket(report, socket)
        val original = device.state.value.customEq
        val output = Shadow.extract<ProtocolReportSocketShadow>(socket).output
        output.beforeWrite = { device.aacp.processPacket(report.copyOf(), socket) }
        assertTrue(device.aacp.setCustomEq(original.copy(low = 60), socket))
        assertEquals(original, device.state.value.customEq)
        assertNull(device.state.value.requestedCustomEq)
    }

    @Test fun uiWritesNeverBlockMainAndAdaptiveBurstKeepsFinalValue() = withTransport { device, socket ->
        val app = mock(AppDataRepository::class.java)
        `when`(app.state).thenReturn(MutableStateFlow(AppStateEntity()))
        `when`(app.settings).thenReturn(MutableStateFlow(AppSettingsEntity()))
        val viewModel = AppleViewModel(device, app, mock(RecordingRepository::class.java), mock(HeartRateRepository::class.java))
        val mode = ControlCommandIdentifier.LISTENING_MODE
        val strength = ControlCommandIdentifier.AUTO_ANC_STRENGTH
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writtenOnMain = AtomicBoolean()
        val output = Shadow.extract<ProtocolReportSocketShadow>(socket).output
        output.beforeWrite = {
            writtenOnMain.set(Looper.myLooper() === Looper.getMainLooper())
            entered.countDown()
            release.await(3, TimeUnit.SECONDS)
        }
        try {
            assertTrue(viewModel.setListeningModeFromUi(4))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertFalse(writtenOnMain.get())
            for (value in 51..95) assertTrue(viewModel.setControlCommand(strength, value))
            assertEquals(0, output.bytes.size())
        } finally { release.countDown() }
        runBlocking { withTimeout(3_000) {
            while (output.bytes.size() < 22) kotlinx.coroutines.delay(10)
        } }
        assertEquals(listOf(mode.value to 4, strength.value to 95),
            output.bytes.toByteArray().toList().chunked(11).map { it[6] to it[7].toInt() })
    }

    @Test fun queuedOffSelectionIsCancelledWhenAllowOffIsWithdrawn() = withTransport { device, socket ->
        device.loadInitialState(device.state.value, device.settings.value, device.metadata.value.copy(
            model = AirPodsModel.AIRPODS_PRO_3, modelNumber = "A3063", version1 = "9B47"))
        val output = Shadow.extract<ProtocolReportSocketShadow>(socket).output
        val next = ControlCommandIdentifier.ADAPTIVE_VOLUME_CONFIG
        fun allowOff(value: Byte) = byteArrayOf(4, 0, 4, 0, 9, 0,
            ControlCommandIdentifier.ALLOW_OFF_OPTION.value, value, 0, 0, 0)
        device.aacp.processPacket(allowOff(1), socket)
        synchronized(socket) {
            assertTrue(device.aacp.queueUiControl(ControlCommandIdentifier.LISTENING_MODE, byteArrayOf(1)))
            device.aacp.processPacket(allowOff(2), socket)
            assertTrue(device.aacp.queueUiControl(next, byteArrayOf(1)))
        }
        runBlocking { withTimeout(3_000) {
            while (output.bytes.size() < 11) kotlinx.coroutines.delay(10)
        } }
        assertEquals(next.value, output.bytes.toByteArray()[6])
    }

    @Test fun physicalModeChangeAndReturnRetireUnsentAdaptiveDrag() = withTransport { device, socket ->
        val output = Shadow.extract<ProtocolReportSocketShadow>(socket).output
        val next = ControlCommandIdentifier.ADAPTIVE_VOLUME_CONFIG
        device.aacp.processPacket(modeReport(4), socket)
        synchronized(socket) {
            assertTrue(device.aacp.queueUiControl(ControlCommandIdentifier.AUTO_ANC_STRENGTH, byteArrayOf(79)))
            device.aacp.processPacket(modeReport(3), socket)
            device.aacp.processPacket(modeReport(4), socket)
            assertTrue(device.aacp.queueUiControl(next, byteArrayOf(1)))
        }
        runBlocking { withTimeout(3_000) {
            while (output.bytes.size() < 11) kotlinx.coroutines.delay(10)
        } }
        assertEquals(next.value, output.bytes.toByteArray()[6])
    }

    @Test fun queuedEditsCannotWriteToAReplacementSocket() = withTransport { device, socket ->
        val replacement = socket()
        val oldScope = AACPManager::class.java.getDeclaredField("connectionScope").apply { isAccessible = true }
            .get(device.aacp) as CoroutineScope
        try {
            synchronized(socket) {
                assertTrue(device.aacp.queueUiControl(ControlCommandIdentifier.AUTO_ANC_STRENGTH, byteArrayOf(52)))
                bind(device.aacp, replacement)
            }
            assertTrue(device.aacp.queueUiControl(ControlCommandIdentifier.LISTENING_MODE, byteArrayOf(3)))
            runBlocking { withTimeout(3_000) {
                oldScope.coroutineContext[Job]!!.children.toList().forEach { it.join() }
                while (Shadow.extract<ProtocolReportSocketShadow>(replacement).output.bytes.size() < 11)
                    kotlinx.coroutines.delay(10)
            } }
            assertEquals(0, Shadow.extract<ProtocolReportSocketShadow>(socket).output.bytes.size())
            assertEquals(11, Shadow.extract<ProtocolReportSocketShadow>(replacement).output.bytes.size())
        } finally { oldScope.cancel(); replacement.close() }
    }

    @Test fun delayedSliderCrossingEchoesStayQuietAndLaterPhysicalModesHaveFreshOrigins() = withTransport { device, socket ->
        val id = ControlCommandIdentifier.LISTENING_MODE
        device.aacp.processPacket(modeReport(2), socket)
        assertTrue(device.setListeningModeFromUi(3))
        assertTrue(device.setListeningModeFromUi(4))
        for (mode in listOf(3, 4)) {
            device.aacp.processPacket(modeReport(mode), socket)
            val quiet = requireNotNull(device.state.value.quietListeningModeReport)
            assertSame(device.state.value.controlStates[id], quiet.value)
            assertTrue(runBlocking { quiet.written.await() })
            device.aacp.processPacket(report(4), socket)
            assertSame("Unrelated emissions cannot discard the coalesced echo's origin", quiet,
                device.state.value.quietListeningModeReport)
        }
        assertFalse(id in device.state.value.requestedControls)
        for (physical in listOf(2, 3, 4)) {
            device.aacp.processPacket(modeReport(physical), socket)
            assertNull("A later physical report must not inherit a completed slider's origin",
                device.state.value.quietListeningModeReport)
        }
    }

    @Test fun concurrentlyDispatchedUiWritesClassifyEchoesInActualWireOrder() = withTransport { device, socket ->
        device.aacp.processPacket(modeReport(2), socket)
        val results = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
        val writers = listOf(3, 4).map { mode -> Thread { results += device.setListeningModeFromUi(mode) } }
        val pending = AACPManager::class.java.getDeclaredField("listeningModeWrites").apply { isAccessible = true }
        // Both requests register before either reaches the occupied transport's write lock.
        synchronized(socket) {
            writers.forEach { it.start() }
            val deadline = System.nanoTime() + 2_000_000_000L
            while (synchronized(device.aacp) { (pending.get(device.aacp) as List<*>).size } < 2 &&
                System.nanoTime() < deadline) Thread.yield()
        }
        writers.forEach { it.join(2_000); assertFalse("Each writer must finish", it.isAlive) }
        assertEquals(listOf(true, true), results)
        val bytes = Shadow.extract<ProtocolReportSocketShadow>(socket).output.bytes.toByteArray()
        assertEquals(22, bytes.size)
        for (packet in bytes.toList().chunked(11)) {
            val mode = packet[7].toInt()
            device.aacp.processPacket(modeReport(mode), socket)
            assertTrue(runBlocking { requireNotNull(device.state.value.quietListeningModeReport).written.await() })
        }
    }

    @Test fun aSameModeUiWriteDoesNotReserveSilenceForAFuturePhysicalReturn() = withTransport { device, socket ->
        device.aacp.processPacket(modeReport(3), socket)
        assertTrue(device.setListeningModeFromUi(3))
        assertTrue(device.state.value.requestedControls.isEmpty())
        device.aacp.processPacket(modeReport(2), socket)
        device.aacp.processPacket(modeReport(3), socket)
        assertNull(device.state.value.quietListeningModeReport)
    }

    @Test fun returningTheSliderToItsBaselineBeforeAnyEchoKeepsBothDelayedReportsQuiet() = withTransport { device, socket ->
        device.aacp.processPacket(modeReport(2), socket)
        assertTrue(device.setListeningModeFromUi(3))
        assertTrue(device.setListeningModeFromUi(2))
        for (mode in listOf(3, 2)) {
            device.aacp.processPacket(modeReport(mode), socket)
            assertTrue(runBlocking { requireNotNull(device.state.value.quietListeningModeReport).written.await() })
        }
        device.aacp.processPacket(modeReport(3), socket)
        assertNull(device.state.value.quietListeningModeReport)
    }

    @Test fun aSliderReturnWithoutAPendingControlEntryStillExpiresItsUnacknowledgedOrigins() = withTransport { device, socket ->
        device.aacp.processPacket(modeReport(2), socket)
        assertTrue(device.setListeningModeFromUi(3))
        assertTrue(device.setListeningModeFromUi(2))
        assertTrue(device.state.value.requestedControls.isEmpty())
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(11))
        device.aacp.processPacket(modeReport(3), socket)
        assertNull(device.state.value.quietListeningModeReport)
        device.aacp.processPacket(modeReport(2), socket)
        assertNull(device.state.value.quietListeningModeReport)
    }

    @Test fun anIndependentReportOrExternalCommandRetiresUnacknowledgedUiOrigins() = withTransport { device, socket ->
        device.aacp.processPacket(modeReport(2), socket)
        assertTrue(device.setListeningModeFromUi(3))
        device.aacp.processPacket(modeReport(4), socket)
        device.aacp.processPacket(modeReport(3), socket)
        assertNull(device.state.value.quietListeningModeReport)
        assertTrue(device.setListeningModeFromUi(2))
        assertTrue(device.setControlCommand(ControlCommandIdentifier.LISTENING_MODE, 4))
        device.aacp.processPacket(modeReport(4), socket)
        device.aacp.processPacket(modeReport(2), socket)
        assertNull(device.state.value.quietListeningModeReport)
    }

    @Test fun anEchoDuringTheUiWriteRemembersItsEventualSuccessOrFailure() = withTransport { device, socket ->
        val output = Shadow.extract<ProtocolReportSocketShadow>(socket).output
        for (success in listOf(true, false)) {
            device.aacp.processPacket(modeReport(2), socket)
            output.beforeWrite = {
                device.aacp.processPacket(modeReport(3), socket)
                val quiet = requireNotNull(device.state.value.quietListeningModeReport)
                assertFalse("Publication must not claim a still-running write succeeded", quiet.written.isCompleted)
                if (!success) throw java.io.IOException("Write failed after receiving a separate report")
            }
            assertEquals(success, device.setListeningModeFromUi(3))
            val quiet = requireNotNull(device.state.value.quietListeningModeReport)
            assertEquals(success, runBlocking { quiet.written.await() })
            device.aacp.processPacket(modeReport(2), socket)
            device.aacp.processPacket(modeReport(3), socket)
            assertNull("Neither completed nor failed writes may quiet a later independent report",
                device.state.value.quietListeningModeReport)
        }
    }

    @Test fun failedQuietWritesNeverTagLaterReports() = withTransport { device, socket ->
        val output = Shadow.extract<ProtocolReportSocketShadow>(socket).output
        output.failWrites = true
        assertFalse(device.setListeningModeFromUi(3))
        output.failWrites = false
        device.aacp.processPacket(modeReport(3), socket)
        assertNull(device.state.value.quietListeningModeReport)
    }

    @Test fun retiringTheTransportDiscardsQuietOriginsBeforeItsReplacementReports() = withTransport { device, original ->
        assertTrue(device.setListeningModeFromUi(3))
        val replacement = socket()
        try {
            assertTrue(device.aacp.disconnect(original))
            bind(device.aacp, replacement)
            device.aacp.processPacket(modeReport(3), original)
            assertNull(device.state.value.quietListeningModeReport)
            device.aacp.processPacket(modeReport(3), replacement)
            assertNull(device.state.value.quietListeningModeReport)
        } finally { device.aacp.disconnect(replacement); replacement.close() }
    }

    @Test fun aBlockedSubscriberReceivesEveryBurstAndRepeatedStageInOrder() = withTransport { device, socket ->
        val subscriber = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val resume = CompletableDeferred<Unit>()
        val events = mutableListOf<AppleEvent.ConversationAwareness>()
        subscriber.launch(start = CoroutineStart.UNDISPATCHED) {
            device.events.collect { event ->
                if (event is AppleEvent.ConversationAwareness) {
                    events += event
                    if (events.size == 1) resume.await()
                }
            }
        }
        try {
            val stages = listOf(1, 4, 1, 1, 2, 3, 9)
            stages.forEach { device.aacp.processPacket(report(it), socket) }
            assertEquals(listOf(1), events.map { it.stage })
            assertEquals(9, device.state.value.conversationAwarenessState)
            resume.complete(Unit)
            assertEquals(stages, events.map { it.stage })
            assertTrue(events.all { it.sourceSocket === socket })
            assertTrue(events.all { it.sourceSession == device.state.value.controlSession &&
                it.ownerGeneration == device.state.value.stemOwnerGeneration })
        } finally { subscriber.cancel() }
    }

    @Test fun retiringATransportCancelsItsQueuedStageAndRejectsItsLaterReports() = withTransport { device, original ->
        val subscriber = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val resume = CompletableDeferred<Unit>()
        val events = mutableListOf<AppleEvent.ConversationAwareness>()
        val replacement = socket()
        subscriber.launch(start = CoroutineStart.UNDISPATCHED) {
            device.events.collect { event ->
                if (event is AppleEvent.ConversationAwareness) {
                    events += event
                    if (events.size == 1) resume.await()
                }
            }
        }
        try {
            device.aacp.processPacket(report(1), original)
            device.aacp.processPacket(report(4), original)
            assertTrue(device.aacp.disconnect(original))
            bind(device.aacp, replacement)
            val beforeStale = device.state.value
            device.aacp.processPacket(report(1), original)
            assertSame(beforeStale, device.state.value)
            resume.complete(Unit)
            assertEquals(listOf(1), events.map { it.stage })
            device.aacp.processPacket(report(1), replacement)
            assertEquals(listOf(1, 1), events.map { it.stage })
            assertSame(original, events[0].sourceSocket)
            assertSame(replacement, events[1].sourceSocket)
            val active = device.state.value
            device.aacp.processPacket(report(4), original)
            assertSame(active, device.state.value)
            assertEquals(listOf(1, 1), events.map { it.stage })
        } finally { subscriber.cancel(); replacement.close() }
    }

    @Test fun malformedAndInactiveTransportReportsCannotPublishAnEvent() = withTransport { device, socket ->
        val subscriber = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val events = mutableListOf<AppleEvent>()
        subscriber.launch(start = CoroutineStart.UNDISPATCHED) { device.events.collect { events += it } }
        try {
            val beforeMalformed = device.state.value
            for (size in 0 until 10) device.aacp.processPacket(report(1).copyOf(size), socket)
            device.aacp.processPacket(report(1).also { it[0] = 1 }, socket)
            device.aacp.processPacket(report(1).also { it[5] = 1 }, socket)
            for (index in 6..8) device.aacp.processPacket(report(1).also { it[index] = -1 }, socket)
            device.aacp.processPacket(report(1) + 0, socket)
            for (stage in listOf(0, 5, 10, 255)) device.aacp.processPacket(report(stage), socket)
            assertSame(beforeMalformed, device.state.value)
            assertTrue(events.isEmpty())
            assertTrue(device.aacp.disconnect(socket))
            val beforeInactive = device.state.value
            device.aacp.processPacket(report(1), socket)
            device.aacp.processPacket(report(1), null)
            assertSame(beforeInactive, device.state.value)
            assertTrue(events.isEmpty())
        } finally { subscriber.cancel() }
    }

    @Test fun aNewSubscriberNeverReplaysAnEarlierSpeechStage() = withTransport { device, socket ->
        device.aacp.processPacket(report(1), socket)
        val subscriber = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val stages = mutableListOf<Int>()
        subscriber.launch(start = CoroutineStart.UNDISPATCHED) {
            device.events.collect { if (it is AppleEvent.ConversationAwareness) stages += it.stage }
        }
        try {
            assertTrue(stages.isEmpty())
            device.aacp.processPacket(report(4), socket)
            assertEquals(listOf(4), stages)
        } finally { subscriber.cancel() }
    }

    @Test fun everyActiveStageAdvancesTheSessionSequenceAndTerminalStagesRetainIt() = withTransport { device, socket ->
        assertEquals(0L, device.state.value.conversationAwarenessSequence)
        for ((index, stage) in listOf(1, 1, 2, 3).withIndex()) {
            device.aacp.processPacket(report(stage), socket)
            assertEquals(stage, device.state.value.conversationAwarenessState)
            assertEquals((index + 1).toLong(), device.state.value.conversationAwarenessSequence)
        }
        val active = device.state.value
        device.aacp.processPacket(report(4).also { it[8] = 0 }, socket)
        device.aacp.processPacket(report(5), socket)
        assertSame("Unrecognized packets cannot end a live conversation", active, device.state.value)
        for (stage in listOf(4, 6, 7, 8, 9)) {
            device.aacp.processPacket(report(stage), socket)
            assertEquals(stage, device.state.value.conversationAwarenessState)
            assertEquals("A coalesced terminal must retain evidence of the active speech", 4L,
                device.state.value.conversationAwarenessSequence)
        }
    }

    @Test fun successfulModeWriteMarkersSurviveAcknowledgementAndUnrelatedStateWithFreshIdentityPerWrite() = withTransport { device, socket ->
        val id = ControlCommandIdentifier.LISTENING_MODE
        device.aacp.processPacket(modeReport(2), socket)
        val value = byteArrayOf(3, 0, 0, 0)
        assertTrue(device.aacp.sendControlCommand(id.value, value))
        val marker = requireNotNull(device.state.value.lastListeningModeRequest)
        assertArrayEquals(byteArrayOf(3), marker)
        assertNotSame("The session marker cannot alias a caller-owned array", value, marker)
        value[0] = 4
        assertArrayEquals(byteArrayOf(3), marker)
        assertArrayEquals(byteArrayOf(3), device.state.value.requestedControls[id])
        device.aacp.processPacket(modeReport(3), socket)
        assertFalse(id in device.state.value.requestedControls)
        assertSame("Acknowledgement cannot erase a request before a conflated observer sees it", marker,
            device.state.value.lastListeningModeRequest)
        device.aacp.processPacket(report(1), socket)
        assertTrue(device.aacp.sendControlCommand(ControlCommandIdentifier.CONVERSATION_DETECT_CONFIG.value, true))
        assertSame("Unrelated state updates must preserve request identity", marker, device.state.value.lastListeningModeRequest)
        assertTrue(device.aacp.sendControlCommand(id.value, byteArrayOf(3)))
        val repeated = requireNotNull(device.state.value.lastListeningModeRequest)
        assertArrayEquals(byteArrayOf(3), repeated)
        assertNotSame("A new write of the same mode needs its own consumable marker", marker, repeated)
        assertFalse("A same-mode write need not invent a pending report", id in device.state.value.requestedControls)
        device.aacp.processPacket(modeReport(3), socket)
        assertSame(repeated, device.state.value.lastListeningModeRequest)
    }

    @Test fun anUnacknowledgedModeWriteExpiresItsMarkerWithThePendingRequest() = withTransport { device, socket ->
        val id = ControlCommandIdentifier.LISTENING_MODE
        assertTrue(device.setListeningModeFromUi(3))
        assertArrayEquals(byteArrayOf(3), device.state.value.requestedControls[id])
        assertArrayEquals(byteArrayOf(3), device.state.value.lastListeningModeRequest)
        @Suppress("UNCHECKED_CAST")
        val timeouts = AACPManager::class.java.getDeclaredField("controlTimeouts").apply { isAccessible = true }
            .get(device.aacp) as Map<ControlCommandIdentifier, Job>
        val timeout = requireNotNull(timeouts[id])
        runBlocking { withTimeout(12_000) { timeout.join() } }
        assertFalse("An unconfirmed command must leave the pending controls after its timeout", id in device.state.value.requestedControls)
        assertNull("An expired command cannot later classify automatic Transparency as manual", device.state.value.lastListeningModeRequest)
        device.aacp.processPacket(report(1), socket)
        device.aacp.processPacket(modeReport(3), socket)
        assertEquals(1L, device.state.value.conversationAwarenessSequence)
        assertArrayEquals(byteArrayOf(3), device.state.value.controlStates[id])
        assertFalse(id in device.state.value.requestedControls)
        assertNull("Later conversation activity cannot revive an expired request marker", device.state.value.lastListeningModeRequest)
        assertNull("An expired quiet write cannot silence its mode when a later physical report arrives",
            device.state.value.quietListeningModeReport)
    }

    @Test fun failedModeWritesCannotCreateOrReplaceASuccessfulRequestMarker() = withTransport { device, socket ->
        val id = ControlCommandIdentifier.LISTENING_MODE
        val output = Shadow.extract<ProtocolReportSocketShadow>(socket).output
        val initial = device.state.value
        output.failWrites = true
        assertFalse(device.aacp.sendControlCommand(id.value, byteArrayOf(3)))
        assertSame(initial, device.state.value)
        assertNull(device.state.value.lastListeningModeRequest)
        output.failWrites = false
        assertTrue(device.aacp.sendControlCommand(id.value, byteArrayOf(2)))
        val successful = device.state.value
        output.failWrites = true
        assertFalse(device.aacp.sendControlCommand(id.value, byteArrayOf(4)))
        assertSame(successful, device.state.value)
        assertArrayEquals(byteArrayOf(2), device.state.value.lastListeningModeRequest)
    }

    @Test fun retirementDuringAWriteCannotPublishOrClearReplacementSessionMetadata() = withTransport { device, original ->
        val id = ControlCommandIdentifier.LISTENING_MODE
        val replacement = socket()
        device.aacp.processPacket(report(1), original)
        assertTrue(device.aacp.sendControlCommand(id.value, byteArrayOf(2)))
        val output = Shadow.extract<ProtocolReportSocketShadow>(original).output
        try {
            output.beforeWrite = {
                assertTrue(device.aacp.disconnect(original))
                assertEquals(0L, device.state.value.conversationAwarenessSequence)
                assertNull(device.state.value.lastListeningModeRequest)
                bind(device.aacp, replacement)
                device.aacp.processPacket(report(2), replacement)
                assertTrue(device.aacp.sendControlCommand(id.value, byteArrayOf(4)))
            }
            assertFalse("A write retired before publication cannot publish a request", device.aacp.sendControlCommand(id.value, byteArrayOf(3)))
            val current = device.state.value
            assertEquals(1L, current.conversationAwarenessSequence)
            assertArrayEquals(byteArrayOf(4), current.lastListeningModeRequest)
            device.aacp.processPacket(report(3), original)
            device.aacp.processPacket(modeReport(3), original)
            assertSame("Retired reports cannot mutate replacement metadata", current, device.state.value)
            assertFalse(device.aacp.disconnect(original))
            assertSame("An old retirement cannot clear replacement metadata", current, device.state.value)
            assertTrue(device.aacp.disconnect(replacement))
            assertEquals(0L, device.state.value.conversationAwarenessSequence)
            assertNull(device.state.value.lastListeningModeRequest)
            val disconnected = device.state.value
            assertFalse(device.aacp.sendControlCommand(id.value, byteArrayOf(3)))
            assertSame(disconnected, device.state.value)
        } finally { replacement.close() }
    }

    private fun report(stage: Int) = byteArrayOf(4, 0, 4, 0, 0x4b, 0, 2, 0, 1, stage.toByte())
    private fun modeReport(mode: Int) = byteArrayOf(4, 0, 4, 0, 9, 0,
        ControlCommandIdentifier.LISTENING_MODE.value, mode.toByte(), 0, 0, 0)

    private fun socket(): BluetoothSocket = Shadow.newInstanceOf(BluetoothSocket::class.java).also { it.connect() }

    private fun bind(manager: AACPManager, socket: BluetoothSocket) {
        AACPManager::class.java.getDeclaredField("socket").apply { isAccessible = true }.set(manager, socket)
        AACPManager::class.java.getDeclaredField("connectionScope").apply { isAccessible = true }
            .set(manager, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
    }

    private fun withTransport(test: (AppleDevice, BluetoothSocket) -> Unit) {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val adapter = context.getSystemService(BluetoothManager::class.java).adapter
        val device = AppleDevice(context, adapter, adapter.getRemoteDevice("00:11:22:33:44:55"), ConnectionState.CONNECTED)
        val socket = socket()
        bind(device.aacp, socket)
        try { test(device, socket) } finally { device.aacp.disconnect(); socket.close() }
    }
}
