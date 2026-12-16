package me.kavishdevar.librepods.services

import android.bluetooth.BluetoothSocket
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.AppleState
import me.kavishdevar.librepods.core.devices.ComponentStatus
import me.kavishdevar.librepods.core.devices.Device
import me.kavishdevar.librepods.core.devices.DeviceComponent
import me.kavishdevar.librepods.core.devices.DeviceComponentState
import me.kavishdevar.librepods.core.devices.effectiveEarDetection
import me.kavishdevar.librepods.shizuku.ShizukuAudioClient
import me.kavishdevar.librepods.utils.MediaController
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "LibrePodsService"

/**
 * Ear-detection auto-pause: pauses phone media through the companion bridge when the buds come out and
 * resumes only the playback this pair paused, on the same control transport.
 */
internal class WearMediaController(
    private val scope: CoroutineScope,
    private val destroying: () -> Boolean,
    private val devices: StateFlow<Map<MacAddress, Device<*, *, *>>>,
    /** Resolved on every use so the service's lazy bridge is not created early. */
    private val bridge: () -> ShizukuAudioClient,
    private val callActive: () -> Boolean,
    private val isAudioConnected: (AppleDevice) -> Boolean,
    private val keepCompactVisible: () -> Boolean,
    private val showConnectedIsland: (Device<*, *, *>) -> Unit,
    private val closeIsland: () -> Unit,
) {
    private class WearMedia(val transport: BluetoothSocket, val session: Long, val ownerGeneration: Long,
        eligible: (WearMedia) -> Boolean) {
        @Volatile var paused = false
        val pauseCompleted = CompletableDeferred<Unit>()
        @Volatile var playQueued = false
        val resuming = AtomicBoolean()
        val current = { eligible(this) }
        fun matches(socket: BluetoothSocket, state: AppleState) =
            transport === socket && session == state.controlSession && ownerGeneration == state.stemOwnerGeneration
        // Keep the receipt through a bounce until Play actually claims it. After
        // that, a fresh removal can pause the player again.
        fun retainOnRemoval(old: EarPresence, socket: BluetoothSocket, live: AppleState): Boolean {
            val reuse = old == EarPresence.PARTIAL || !pauseCompleted.isCompleted || playQueued
            return reuse && matches(socket, live) && !resuming.get()
        }
        // The bridge asks again before acting. Drop a queued Play if the last bud
        // came out, and a queued Pause if all available buds are back in.
        fun accepts(presence: EarPresence) =
            if (paused) presence != EarPresence.NONE else presence != EarPresence.FULL
    }
    private val wearMediaEpochs = ConcurrentHashMap<MacAddress, WearMedia>()

    /** Forgets every pause this service owns and cancels the bridge's owned media session. */
    fun retireAll() {
        wearMediaEpochs.clear()
        bridge().cancelOwnedMedia()
    }

    fun retireForOtherRoute() {
        wearMediaEpochs.forEach { (address, owner) ->
            if (!MediaController.isMediaRoute(address.value)) retire(address, owner)
        }
    }

    private fun retire(address: MacAddress, owner: WearMedia) {
        if (wearMediaEpochs.remove(address, owner)) bridge().cancelWearPause(owner.current)
    }

    // A settings change or a lost transport need not produce another wear report.
    fun retireIfIneligible(address: MacAddress) {
        val owner = wearMediaEpochs[address] ?: return
        val device = devices.value[address] as? AppleDevice
        if (device == null || !canFollowEars(device, owner)) retire(address, owner)
    }

    private fun AppleState.hasWearReportFor(session: Long) = session > 0 && liveWearReport && controlSession == session
    private fun AppleState.hasLocalOwner(generation: Long) = localControlPermitted && stemOwnerGeneration == generation

    private fun canFollowEars(device: AppleDevice, owner: WearMedia): Boolean {
        val settings = device.settings.value
        val state = device.state.value
        return state.hasWearReportFor(owner.session) && state.hasLocalOwner(owner.ownerGeneration) &&
            settings.hostAutoPause && state.effectiveEarDetection(settings) && device.aacp.ownsAudioSocket(owner.transport)
    }

    fun onComponentStateChange(
        device: AppleDevice,
        previous: AppleState,
        current: AppleState,
        transport: BluetoothSocket?
    ) {
        // StateFlow can skip the disconnected emission. The first live report establishes a baseline.
        val session = current.controlSession
        if (!current.liveWearReport || !previous.hasWearReportFor(session)) return
        if (transport == null || !device.aacp.ownsAudioSocket(transport)) return
        val live = device.state.value
        val old = earPresenceOf(previous.componentState)
        val new = earPresenceOf(current.componentState)
        // A second FULL report (one worn and one cased -> both worn) does not
        // schedule another Play. Keep a pending transition while readiness agrees.
        if (!live.hasWearReportFor(session) || earPresenceOf(live.componentState) != new) return
        if (old == new || !MediaController.isMediaRoute(device.macAddress.value)) return

        if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, "earPresence: $old -> $new")

        // new != NONE because old!=new
        if (old == EarPresence.NONE) {
            showConnectedIsland(device)
        }

        if (new == EarPresence.NONE && keepCompactVisible()) {
            closeIsland()
        }

        // A handoff can leave Android's route and the control socket intact. A primary
        // bud swap alone leaves the audio owner unchanged and may keep the pause.
        val generation = current.stemOwnerGeneration
        if (!current.localControlPermitted || !previous.hasLocalOwner(generation) || !live.hasLocalOwner(generation)) {
            retireIfIneligible(device.macAddress)
            return
        }
        if (!device.settings.value.hostAutoPause || !live.effectiveEarDetection(device.settings.value) || callActive()) return
        val shouldPause = new == EarPresence.NONE || old == EarPresence.FULL && new == EarPresence.PARTIAL
        if (shouldPause) {
            val owner = WearMedia(transport, session, generation) { pause ->
                !destroying() && devices.value[device.macAddress] === device && wearMediaEpochs[device.macAddress] === pause &&
                    canFollowEars(device, pause) && !callActive() && isAudioConnected(device) &&
                    pause.accepts(earPresenceOf(device.state.value.componentState))
            }
            val retained = wearMediaEpochs.compute(device.macAddress) { _, pause ->
                pause?.takeIf { it.retainOnRemoval(old, transport, live) } ?: owner
            }
            if (retained !== owner) return
            scope.launch {
                try {
                    bridge().connect()
                    if (withTimeoutOrNull(2000) { bridge().state.first { it.connected } } == null || !owner.current()) return@launch
                    owner.paused = bridge().pauseOwnedMedia(device.macAddress.value, owner.current)
                } finally {
                    if (!owner.paused) wearMediaEpochs.remove(device.macAddress, owner)
                    owner.pauseCompleted.complete(Unit)
                }
            }
        } else if (new == EarPresence.FULL || old == EarPresence.NONE) {
            val owner = wearMediaEpochs[device.macAddress] ?: return
            // The IO observer can see another removal before Main runs this job.
            owner.playQueued = true
            scope.launch {
                owner.pauseCompleted.await()
                if (!owner.paused || !owner.matches(transport, current) ||
                    earPresenceOf(device.state.value.componentState) != new) return@launch
                if (!owner.current() || !MediaController.isMediaRoute(device.macAddress.value)) {
                    retire(device.macAddress, owner)
                    return@launch
                }
                // Several insertions can await one receipt. Only one may consume it.
                if (!owner.resuming.compareAndSet(false, true)) return@launch
                bridge().finishOwnedMedia(resume = true, expected = owner.current)
                wearMediaEpochs.remove(device.macAddress, owner)
            }
        }
    }
}

internal enum class EarPresence { NONE, PARTIAL, FULL }

internal fun earPresenceOf(components: Set<DeviceComponentState>): EarPresence {
    if (components.isEmpty()) return EarPresence.NONE
    val inEarCount = components.count { it.status == ComponentStatus.IN_EAR }
    val outOfCaseCount = components.count { it.status != ComponentStatus.IN_CASE }
    val completeReport = components.any { it.component == DeviceComponent.HEADSET } ||
        components.any { it.component == DeviceComponent.LEFT } && components.any { it.component == DeviceComponent.RIGHT }
    return when (inEarCount) {
        0 -> EarPresence.NONE
        // Only an explicit in-case report makes the other bud unnecessary for playback.
        outOfCaseCount -> if (completeReport) EarPresence.FULL else EarPresence.PARTIAL
        else -> EarPresence.PARTIAL
    }
}
