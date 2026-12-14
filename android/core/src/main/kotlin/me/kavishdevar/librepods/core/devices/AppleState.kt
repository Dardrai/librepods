package me.kavishdevar.librepods.core.devices

import kotlinx.coroutines.Deferred
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.bluetooth.aacp.CaseInfoReport
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.AACPPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.RoutingRequest
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AudioSource
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AudioSourceType
import me.kavishdevar.librepods.core.bluetooth.aacp.types.CapabilityEntry
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ConnectedDevice
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.bluetooth.aacp.types.CustomEq
import me.kavishdevar.librepods.core.bluetooth.aacp.types.MagicKeyType
import me.kavishdevar.librepods.core.data.apple.BatteryHealth
import me.kavishdevar.librepods.core.data.apple.BuddyState
import me.kavishdevar.librepods.core.data.audio.MicrophoneState
import me.kavishdevar.librepods.core.data.heartrate.HeartRateSample
import me.kavishdevar.librepods.core.data.recording.RecordingState
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val noAudioSource = AudioSource(MacAddress("00:00:00:00:00:00"), AudioSourceType.NONE)

data class AppleState(
    val isLocallyConnected: Boolean = false,

    val owns: Boolean = true,

    val componentState: Set<DeviceComponentState> = emptySet(),

    val conversationAwarenessState: Int = 0,
    // Live transport markers survive StateFlow conflation without being cached as device settings.
    val conversationAwarenessSequence: Long = 0,
    val lastListeningModeRequest: ByteArray? = null,
    val quietListeningModeReport: QuietListeningModeReport? = null,

    val capabilities: Set<CapabilityEntry> = emptySet(),

    val battery: Set<Battery> = emptySet(),
    val batteryHealth: BatteryHealth = BatteryHealth(),
    val controlStates: Map<ControlCommandIdentifier, ByteArray> = emptyMap(),
    val requestedControls: Map<ControlCommandIdentifier, ByteArray> = emptyMap(),
    val liveControlReports: Set<ControlCommandIdentifier> = emptySet(),

    val magicKeys: Map<MagicKeyType, ByteArray> = emptyMap(),

    val headTrackingState: BuddyState = BuddyState.INACTIVE,
    val sensorStreamingConfig: Int? = null,

    val loudSoundReductionEnabled: Boolean = false,
    val loudSoundReductionReadStatus: SettingsReadStatus = SettingsReadStatus.WAITING,
    val transparencyData: ByteArray = byteArrayOf(),
    val hearingAidData: ByteArray = byteArrayOf(),
    val transparencyReadStatus: SettingsReadStatus = SettingsReadStatus.WAITING,
    val hearingAidReadStatus: SettingsReadStatus = SettingsReadStatus.WAITING,

    val customEq: CustomEq = CustomEq(1, 50, 50, 50),
    val requestedCustomEq: CustomEq? = null,
    val customEqReported: Boolean = false,

    val microphoneState: MicrophoneState = MicrophoneState(),
    val recordingState: RecordingState = RecordingState(),

    val audioSource: AudioSource = noAudioSource,
    internal val remoteMediaSender: MacAddress? = null,
    val remoteMediaGeneration: Long = 0,
    val stemOwnerGeneration: Long = 0,
    val stemPrimaryGeneration: Long = 0,
    val stemPrimarySwitching: Boolean = false,
    var connectedDevices: List<ConnectedDevice> = emptyList(),

    val leftIsPrimary: Boolean = true,
    val budRoleRaw: List<Int> = emptyList(),
    val caseInfo: CaseInfoReport? = null,

    val hearingModes: HearingModes = HearingModes(),
    val controlSession: Long = 0,
    val liveWearReport: Boolean = false,
    val hearingRestoreUnconfirmed: Boolean = false,
    val gainSwipeUnconfirmed: Boolean = false,
    val liveFirmwareMetadata: AppleMetadata? = null,
    val accommodationsRequest: AccommodationsRequestState = AccommodationsRequestState(),
    val accommodationsAudiogramSource: AccommodationsAudiogram? = null,

    val currentHeartRate: HeartRateSample? = null,
    val hrmState: BuddyState = BuddyState.INACTIVE,
    val heartRateInterval: Duration = 1.seconds,

    val aacpPackets: List<AACPPacket> = emptyList(),
): DeviceState {
    val remoteMediaActive: Boolean get() = controlSession > 0 &&
        audioSource.type == AudioSourceType.MEDIA && audioSource.mac == remoteMediaSender

    // Paused media and an unrecognized MEDIA source do not prove another host took control.
    val localControlPermitted: Boolean get() = !remoteMediaActive && audioSource.type != AudioSourceType.CALL &&
        (owns || ControlCommandIdentifier.OWNS_CONNECTION !in liveControlReports)

    // Both counters only increase within a control session. A bud swap retires gesture
    // delegation without inventing a host handoff for audio recovery or speech ducking.
    val stemActionGeneration: Long get() = stemOwnerGeneration + stemPrimaryGeneration
    val stemControlPermitted: Boolean get() = localControlPermitted && !stemPrimarySwitching

    internal fun stemGenerationAfter(previous: AppleState): Long =
        if (previous.controlSession == controlSession && previous.localControlPermitted && !localControlPermitted)
            previous.stemOwnerGeneration + 1 else stemOwnerGeneration
}

internal fun AppleState.scopeAudioRoute(previousSession: Long?) =
    if (controlSession == previousSession) this
    else copy(liveWearReport = false, hearingRestoreUnconfirmed = false, gainSwipeUnconfirmed = false,
        audioSource = noAudioSource, connectedDevices = emptyList(), remoteMediaSender = null,
        remoteMediaGeneration = 0, stemOwnerGeneration = 0, stemPrimaryGeneration = 0,
        stemPrimarySwitching = false, sensorStreamingConfig = null)

// The routing request and the media report can arrive in either order. A banner alone is not a request.
internal fun AppleState.withAudioRoute(source: AudioSource? = null, request: RoutingRequest? = null,
    hosts: List<ConnectedDevice> = connectedDevices): AppleState {
    if (request != null && hosts.none { it.macAddress == request.sender }) return this
    val reported = when {
        controlSession <= 0 -> noAudioSource
        source != null -> source
        hosts !== connectedDevices && hosts.none { it.macAddress == audioSource.mac } &&
            connectedDevices.any { it.macAddress == audioSource.mac } -> noAudioSource
        else -> audioSource
    }
    val sender = (request?.sender ?: remoteMediaSender)?.takeIf { candidate ->
        controlSession > 0 && hosts.any { it.macAddress == candidate } &&
            (source == null || source.type == AudioSourceType.MEDIA && source.mac == candidate)
    }
    val takeover = reported.type == AudioSourceType.MEDIA && reported.mac == sender && !remoteMediaActive
    // Keep the edge after release so a fast handoff survives StateFlow conflation.
    return copy(audioSource = reported, connectedDevices = hosts, remoteMediaSender = sender,
        remoteMediaGeneration = if (takeover) remoteMediaGeneration + 1 else remoteMediaGeneration)
}

enum class SettingsReadStatus { WAITING, READING, AVAILABLE, UNAVAILABLE }

/** The exact received report and write result survive conflated UI request/echo emissions. */
data class QuietListeningModeReport(val value: ByteArray, val written: Deferred<Boolean>)
