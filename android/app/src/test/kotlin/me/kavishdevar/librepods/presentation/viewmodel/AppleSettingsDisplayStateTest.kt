package me.kavishdevar.librepods.presentation.viewmodel

import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.CustomEqPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.StemPressPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.bluetooth.aacp.types.CustomEq
import me.kavishdevar.librepods.core.data.apple.BuddyState
import me.kavishdevar.librepods.core.data.heartrate.HeartRateSample
import me.kavishdevar.librepods.core.devices.AppleState
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.core.devices.PacketDestination
import me.kavishdevar.librepods.utils.NativeGameModeController
import org.junit.Assert.*
import org.junit.Test
import kotlin.time.Instant

class AppleSettingsDisplayStateTest {
    private val id = ControlCommandIdentifier.LISTENING_MODE
    private val initial = AppleUiState(state = AppleState(
        battery = setOf(Battery(BatteryComponent.LEFT, 80, BatteryStatus.CHARGING, 1000)),
        controlStates = mapOf(id to byteArrayOf(3, 0, 0, 0)),
        currentHeartRate = HeartRateSample(70, Instant.fromEpochMilliseconds(1000)),
        hrmState = BuddyState.ACTIVE,
    ))

    @Test fun packetTrafficAndUnchangedReadingsDoNotInvalidateTheOverview() = runBlocking {
        val packet = StemPressPacket.parse(byteArrayOf(4, 0, 4, 0, 0x19, 0, 5, 1))
        val traffic = (1..100).map { tick -> initial.copy(state = initial.state.copy(
            aacpPackets = List(tick) { packet },
            conversationAwarenessSequence = tick.toLong(),
            battery = initial.state.battery.map { it.copy(observedAt = 1000L + tick) }.toSet(),
            controlStates = mapOf(id to byteArrayOf(3, 0, 0, 0)),
            currentHeartRate = HeartRateSample(70, Instant.fromEpochMilliseconds(1000L + tick)),
        )) }
        val shown = (listOf(initial) + traffic).asFlow()
            .distinctUntilChanged(::sameAppleSettingsDisplay).toList()
        assertEquals(listOf(initial), shown)
        assertFalse("The diagnostic state must still see packets", sameDisplayedAppleState(initial.state, traffic.last().state))
    }

    @Test fun visibleReadingsPendingChoicesAndWritableChangesStillUpdateImmediately() {
        val changes = listOf(
            initial.copy(state = initial.state.copy(battery = initial.state.battery.map { it.copy(level = 79) }.toSet())),
            initial.copy(state = initial.state.copy(battery = initial.state.battery.map { it.copy(present = false) }.toSet())),
            initial.copy(state = initial.state.copy(controlStates = mapOf(id to byteArrayOf(4, 0, 0, 0)))),
            initial.copy(state = initial.state.copy(requestedControls = mapOf(id to byteArrayOf(2)))),
            initial.copy(state = initial.state.copy(liveControlReports = setOf(id))),
            initial.copy(state = initial.state.copy(loudSoundReductionEnabled = true)),
            initial.copy(loudSoundReductionWritable = true),
            initial.copy(state = initial.state.copy(currentHeartRate = HeartRateSample(71, Instant.fromEpochMilliseconds(1000)))),
            initial.copy(state = initial.state.copy(currentHeartRate = null)),
            initial.copy(state = initial.state.copy(hrmState = BuddyState.INACTIVE)),
            initial.copy(settings = initial.settings.copy(earDetectionEnabled = !initial.settings.earDetectionEnabled)),
            initial.copy(metadata = initial.metadata.copy(name = "Changed name")),
        )
        for (changed in changes) assertFalse("Visible state must propagate: $changed", sameAppleSettingsDisplay(initial, changed))
        val pending = initial.copy(state = initial.state.copy(requestedControls = mapOf(id to byteArrayOf(2))))
        assertFalse("Retiring an unconfirmed request restores the reported value", sameAppleSettingsDisplay(pending, initial))
    }

    @Test fun equalizerDiscoveryUsesReceivedPacketsWithoutRefreshingForEachPacketValue() {
        val eq = CustomEq(1, 50, 50, 50)
        val sent = initial.copy(state = initial.state.copy(aacpPackets = listOf(CustomEqPacket(eq, PacketDestination.DEVICE))))
        val received = initial.copy(state = initial.state.copy(customEqReported = true,
            aacpPackets = listOf(CustomEqPacket(eq, PacketDestination.HOST))))
        val repeated = received.copy(state = received.state.copy(aacpPackets = listOf(CustomEqPacket(eq.copy(low = 51), PacketDestination.HOST))))
        assertTrue(sameAppleSettingsDisplay(initial, sent))
        assertFalse("The EQ menu's discovery fallback must appear", sameAppleSettingsDisplay(initial, received))
        assertTrue("EQ values belong to the equalizer screen", sameAppleSettingsDisplay(received, repeated))
        assertTrue("History rollover cannot revoke support",
            sameAppleSettingsDisplay(received, received.copy(state = received.state.copy(aacpPackets = emptyList()))))
        assertFalse("Dropping discovery on a fresh session must update the menu", sameAppleSettingsDisplay(received, initial))
    }

    @Test fun gameModeReportsDoNotRefreshTheMenuUntilTheirDisplayedStatusChanges() {
        val initial = NativeGameModeController.State(active = true, available = true, requestedReceiverTargetMs = 20)
        val report = initial.copy(receiverReportSerial = 200, receiverReportAtMs = 25_000,
            receiverReportTenths = 200, receiverTargetMs = 20, shortMotionPublished = true)
        assertTrue(sameGameModeSettingsDisplay(initial, report))
        for (changed in listOf(report.copy(active = false), report.copy(available = false),
            report.copy(restoring = true), report.copy(remoteRestorePending = true),
            report.copy(issue = NativeGameModeController.Issue.RETARGET_UNCONFIRMED),
            report.copy(hostSupported = true), report.copy(adaptiveBufferAvailable = true),
            report.copy(requestedReceiverTargetMs = 30), report.copy(receiverTargetFeedbackPending = true))) {
            assertFalse("Displayed game-mode feedback must propagate", sameGameModeSettingsDisplay(report, changed))
        }
    }
}
