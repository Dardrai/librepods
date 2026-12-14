package me.kavishdevar.librepods.shizuku

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.currentCoroutineContext
import me.kavishdevar.librepods.BuildConfig
import me.kavishdevar.librepods.utils.HfpCallTransport
import rikka.shizuku.Shizuku
import com.topjohnwu.superuser.Shell
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class BridgeState(
    val availability: String = "Shizuku is not running",
    val connected: Boolean = false,
    val detail: String = "",
    val backend: String? = null,
)

/** Owned by the foreground service. Nothing is captured or routed just by creating this client. */
class ShizukuAudioClient @JvmOverloads constructor(context: Context,
    private val requireRoot: Boolean = false,
) : Closeable {
    private class PlaybackRequest(val remote: IAudioBridge, val address: String,
        @Volatile private var stillCurrent: () -> Boolean, private val job: Job?, private val helperUid: Int,
        val exclusiveMedia: Boolean = false) {
        val active = AtomicBoolean(true)
        fun updateCurrent(current: () -> Boolean) { stillCurrent = current }
        fun belongsTo(expected: () -> Boolean) = !exclusiveMedia && stillCurrent === expected
        fun current() = active.get() && job?.isActive != false && runCatching { stillCurrent() }.getOrDefault(false)
        val owner = object : IPlaybackRecoveryOwner.Stub() {
            override fun isCurrent() = AudioBridgeRules.helperOwnsRequest(helperUid, Binder.getCallingUid()) && current()
        }
    }

    private val context = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutableState = MutableStateFlow(if (requireRoot) BridgeState(availability = "Root access required") else BridgeState())
    val state: StateFlow<BridgeState> = mutableState.asStateFlow()
    private val lock = Any()
    private val ipc = Mutex()
    private var playbackRequest: PlaybackRequest? = null
    private var pairingRequest: PlaybackRequest? = null
    private var mediaRequest: PlaybackRequest? = null
    private val volumeRequests = mutableMapOf<String, Pair<Any, PlaybackRequest>>()
    private var volumeRoute: String? = null
    @Volatile private var volumeRouteVisit = Binder()
    private var microphoneProbeRequest: PlaybackRequest? = null
    private var communicationRequest: PlaybackRequest? = null
    private var spatialRequest: PlaybackRequest? = null
    private var atmosSpatialRequest: PlaybackRequest? = null
    private var headTrackerRequest: PlaybackRequest? = null
    private val usbHidConnections = mutableSetOf<IUsbHidConnection>()
    @Volatile private var bridge: IAudioBridge? = null
    @Volatile private var backendUid: Int? = null
    @Volatile private var rootBackend = false
    val isRoot: Boolean get() = !closed && bridge != null && rootBackend
    /** Probe capability, independent of whether UID 0 arrived through libsu or root-mode Shizuku. */
    internal val hasRootPrivileges: Boolean get() = !closed && bridge != null && backendUid == 0
    @Volatile private var closed = false
    private var connecting = false
    private var bound = false
    private var settingsRefresh = false
    private var rootTried = false
    private var rootPermissionRequested = false
    private val rootPreferences = this.context.getSharedPreferences("privileged_audio", Context.MODE_PRIVATE)
    private var bridgeDeath: IBinder.DeathRecipient? = null
    private val root = RootAudioConnection(this.context,
        connected = { service ->
            rootPreferences.edit().putBoolean("authorized_root", true).apply()
            rootPermissionRequested = false
            acceptBridge(service, 0, fromRoot = true)
        },
        disconnected = { if (rootBackend) disconnected("Root audio service stopped") },
        unavailable = {
            val requestFallback = synchronized(lock) {
                connecting = false
                rootPermissionRequested.also { rootPermissionRequested = false }
            }
            if (requireRoot) mutableState.update { it.copy(availability = "Root access required", detail = "Root access required") }
            else if (requestFallback) requestShizukuPermission() else connectShizuku()
        })
    private val args = Shizuku.UserServiceArgs(ComponentName(this.context, ShizukuAudioService::class.java))
        .daemon(false)
        .processNameSuffix("audio_bridge")
        .tag("librepods.audio.bridge.${android.os.Process.myUid()}.${UUID.randomUUID()}")
        .version(BuildConfig.VERSION_CODE)

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            synchronized(lock) {
                if (closed) {
                    runCatching { Shizuku.unbindUserService(args, this, true) }
                    return
                }
                if (rootBackend) {
                    runCatching { Shizuku.unbindUserService(args, this, true) }
                    bound = false
                    return
                }
                val helperUid = runCatching { Shizuku.getUid() }.getOrDefault(-1)
                if (!AudioBridgeRules.helperOwnsRequest(helperUid, helperUid)) {
                    runCatching { Shizuku.unbindUserService(args, this, true) }
                    disconnected("Unsupported Shizuku identity")
                    return
                }
                acceptBridge(service, helperUid, fromRoot = false)
            }
        }
        override fun onServiceDisconnected(name: ComponentName) {
            if (!rootBackend && bridge != null) disconnected("Shizuku audio service stopped")
        }
    }
    private val received = Shizuku.OnBinderReceivedListener {
        refreshAvailability()
        if (connecting) connect()
    }
    private val dead = Shizuku.OnBinderDeadListener {
        if (!rootBackend && bridge != null) disconnected("Shizuku stopped; restart it and connect again")
    }
    private val permissionResult = Shizuku.OnRequestPermissionResultListener { code, result ->
        if (code == PERMISSION_REQUEST && !closed) {
            if (result == PackageManager.PERMISSION_GRANTED) connectShizuku()
            else mutableState.update { it.copy(availability = "Shizuku permission denied") }
        }
    }

    init {
        if (!requireRoot) {
            Shizuku.addBinderReceivedListenerSticky(received)
            Shizuku.addBinderDeadListener(dead)
            Shizuku.addRequestPermissionResultListener(permissionResult)
        }
    }

    fun requestPermission() {
        if (closed) return
        if (isRoot) return
        synchronized(lock) {
            if (connecting || bridge != null) return
            connecting = true
            rootTried = true
            rootPermissionRequested = true
        }
        mutableState.update { it.copy(availability = "Requesting root access") }
        root.start()
    }

    private fun requestShizukuPermission() {
        if (closed || requireRoot) return
        runCatching {
            check(Shizuku.pingBinder()) { "Start Shizuku before connecting" }
            check(!Shizuku.isPreV11()) { "Update Shizuku to version 13 or newer" }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) connectShizuku()
            else Shizuku.requestPermission(PERMISSION_REQUEST)
        }.onFailure { error -> mutableState.update { it.copy(availability = error.message.orEmpty()) } }
    }

    fun connect() {
        synchronized(lock) {
            if (closed || bridge != null || bound || connecting) return
            if (AudioBridgeRules.mayReconnectRoot(Shell.isAppGrantedRoot(),
                    rootPreferences.getBoolean("authorized_root", false), attempted = rootTried)) {
                rootTried = true
                connecting = true
                mutableState.update { it.copy(availability = "Starting root audio service") }
                root.start()
                return
            }
        }
        if (requireRoot) {
            mutableState.update { it.copy(availability = "Root access required", detail = "Root access required") }
            return
        }
        connectShizuku()
    }

    private fun connectShizuku() {
        if (requireRoot) return
        runCatching {
            synchronized(lock) {
                if (closed || bridge != null || bound) return
                check(Shizuku.pingBinder()) { "Start Shizuku before connecting" }
                check(Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) { "Allow LibrePods in Shizuku first" }
                check(Shizuku.getVersion() >= 13) { "Update Shizuku to version 13 or newer" }
                connecting = true
                bound = true
                mutableState.update { it.copy(availability = "Starting audio service") }
            }
            Shizuku.bindUserService(args, connection)
        }.onFailure { error ->
            synchronized(lock) {
                connecting = false
                bound = false
                if (!closed) mutableState.update { it.copy(availability = error.message.orEmpty()) }
            }
        }
    }

    private fun acceptBridge(service: IBinder, uid: Int, fromRoot: Boolean) = synchronized(lock) {
        if (closed) return@synchronized
        val recipient = IBinder.DeathRecipient {
            disconnected("Audio service stopped", expected = service)
        }
        try {
            service.linkToDeath(recipient, 0)
            bridgeDeath = recipient
            backendUid = uid
            rootBackend = fromRoot
            bridge = IAudioBridge.Stub.asInterface(service)
            connecting = false
            android.util.Log.i("BluetoothAccess", "Connected: transport=${if (fromRoot) "root" else "shizuku"} helperUid=$uid")
            mutableState.update { it.copy(connected = true, detail = "",
                backend = if (fromRoot) "root" else "shizuku",
                availability = if (fromRoot) "Connected through root" else "Connected through Shizuku") }
        } catch (_: Exception) { disconnected("Audio service stopped before connecting") }
    }

    /** Restarts only the selected pair's native A2DP profile after the AirPods uplink has stopped. */
    suspend fun restoreNativePlayback(address: String, stillCurrent: () -> Boolean = { true }): Boolean =
        nativePlayback(address, stillCurrent, connectOnly = false)

    /** Explicit takeover joins Android's pending connection and never cycles an already connected profile. */
    suspend fun connectNativePlayback(address: String, stillCurrent: () -> Boolean): Boolean =
        nativePlayback(address, stillCurrent, connectOnly = true)

    suspend fun releaseNativePlayback(address: String, stillCurrent: () -> Boolean): Boolean =
        nativePlayback(address, stillCurrent, connectOnly = false, releaseOnly = true)

    suspend fun inspectNativePlayback(address: String, stillCurrent: () -> Boolean): Boolean =
        nativePlayback(address, stillCurrent, connectOnly = false, inspectOnly = true)

    private fun mediaControlBusy() = playbackRequest != null || communicationRequest != null || settingsRefresh

    /** Its owner outlives the pause IPC, and is retired synchronously on a newer local choice. */
    suspend fun pauseOwnedMedia(address: String, stillCurrent: () -> Boolean): Boolean {
        val selected = runCatching { A2dpRecoveryGuard(address).address }.getOrNull() ?: return false
        val request = synchronized(lock) {
            if (closed || mediaControlBusy() || mediaRequest?.exclusiveMedia == true) return false
            val remote = bridge ?: return false
            val uid = backendUid ?: return false
            mediaRequest?.active?.set(false)
            PlaybackRequest(remote, selected, stillCurrent, null, uid)
                .also { mediaRequest = it }
        }
        var acquired = false
        try {
            acquired = withContext(Dispatchers.IO) {
                ipc.withLock {
                    request.active.get() && request.remote.pauseOwnedMedia(request.address, request.owner)
                }
            }
            return acquired
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return false
        } finally {
            // A cancelled reply can still leave the helper holding this particular player.
            if (!acquired) releaseMediaRequest(request)
        }
    }

    internal fun cancelWearPause(expected: () -> Boolean) {
        val request = synchronized(lock) {
            mediaRequest?.takeIf { it.belongsTo(expected) }?.also { mediaRequest = null }
        } ?: return
        releaseMediaRequest(request)
    }

    suspend fun finishOwnedMedia(resume: Boolean, expected: (() -> Boolean)? = null): Boolean {
        val request = synchronized(lock) {
            mediaRequest?.takeIf { !it.exclusiveMedia && (expected == null || it.belongsTo(expected)) }
                ?.also { mediaRequest = null }
        } ?: return false
        return try { withContext(Dispatchers.IO) { ipc.withLock {
            request.remote.finishOwnedMedia(request.owner, resume && request.active.get())
        } } } catch (_: Exception) { false } finally { request.active.set(false) }
    }

    /** One explicit pause/play cycle using the same player, route and helper lease throughout. */
    internal suspend fun restartOwnedMedia(address: String, stillCurrent: () -> Boolean,
        awaitSuspend: suspend () -> Unit): Boolean {
        val selected = runCatching { A2dpRecoveryGuard(address).address }.getOrNull() ?: return false
        val job = currentCoroutineContext()[Job]
        val request = synchronized(lock) {
            if (closed || mediaRequest != null || mediaControlBusy()) return false
            PlaybackRequest(bridge ?: return false, selected, stillCurrent, job, backendUid ?: return false,
                exclusiveMedia = true).also { mediaRequest = it }
        }
        var finished = false
        try {
            val paused = recoveryMediaCall {
                request.current() && request.remote.pauseOwnedMedia(request.address, request.owner)
            }
            if (!paused) return false
            awaitSuspend()
            return recoveryMediaCall {
                request.remote.finishOwnedMedia(request.owner, request.current())
            }.also { finished = it }
        } finally {
            releaseMediaRequest(request, finished)
        }
    }

    private fun releaseMediaRequest(request: PlaybackRequest, finished: Boolean = false) {
        request.active.set(false)
        synchronized(lock) { if (mediaRequest === request) mediaRequest = null }
        if (!finished) scope.launch {
            ipc.withLock { runCatching { request.remote.finishOwnedMedia(request.owner, false) } }
        }
    }

    private suspend fun recoveryMediaCall(call: () -> Boolean): Boolean = withTimeoutOrNull(2000) {
        suspendCancellableCoroutine { result ->
            scope.launch {
                val value = ipc.withLock {
                    result.isActive && runCatching(call).getOrDefault(false)
                }
                if (result.isActive) result.resume(value)
            }
        }
    } ?: false

    fun cancelOwnedMedia() {
        val request = synchronized(lock) { mediaRequest.also { it?.active?.set(false); mediaRequest = null } } ?: return
        scope.launch { ipc.withLock { runCatching { request.remote.finishOwnedMedia(request.owner, false) } } }
    }

    /** A read-only receipt also drains a cancelled connect on this bridge before it can report quiet. */
    suspend fun nativeCall(address: String, connect: Boolean, stillCurrent: () -> Boolean): Int = try {
        withTimeoutOrNull(if (connect) 22_000L else 4_000L) {
            val callerJob = currentCoroutineContext()[Job]
            suspendCancellableCoroutine { continuation ->
                val request = synchronized(lock) {
                    check(!closed && !settingsRefresh && communicationRequest == null)
                    cancelPlaybackRecoveryLocked()
                    PlaybackRequest(checkNotNull(bridge), A2dpRecoveryGuard(address).address, stillCurrent, callerJob, checkNotNull(backendUid))
                        .also { playbackRequest = it }
                }
                continuation.invokeOnCancellation { request.active.set(false) }
                scope.launch {
                    val value = try { ipc.withLock {
                        if (request.active.get()) request.remote.nativeCall(request.address, request.owner, connect) else 0
                    } } catch (_: Exception) { 0 } finally {
                        request.active.set(false)
                        synchronized(lock) { if (playbackRequest === request) playbackRequest = null }
                    }
                    if (continuation.isActive) continuation.resume(value)
                }
            }
        } ?: 0
    } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { 0 }

    private suspend fun nativePlayback(address: String, stillCurrent: () -> Boolean, connectOnly: Boolean,
        releaseOnly: Boolean = false, inspectOnly: Boolean = false): Boolean = try {
        withTimeoutOrNull(if (inspectOnly) 3_000L else if (releaseOnly) 9_500L else if (connectOnly) 19_000L else 6500L) {
            val callerJob = currentCoroutineContext()[Job]
            suspendCancellableCoroutine { continuation ->
                val request = synchronized(lock) {
                    check(!closed && !settingsRefresh && communicationRequest == null) { "Another audio operation is active" }
                    cancelPlaybackRecoveryLocked()
                    PlaybackRequest(checkNotNull(bridge) { "Connect privileged access to restore playback" },
                        A2dpRecoveryGuard(address).address, stillCurrent, callerJob, checkNotNull(backendUid)).also { playbackRequest = it }
                }
                continuation.invokeOnCancellation {
                    request.active.set(false)
                    synchronized(lock) { if (playbackRequest === request) playbackRequest = null }
                }
                scope.launch {
                    val result = try {
                        ipc.withLock {
                            if (!request.active.get()) false
                            else if (inspectOnly) request.remote.inspectNativePlayback(request.address, request.owner)
                            else if (releaseOnly) request.remote.releaseNativePlayback(request.address, request.owner)
                            else if (connectOnly) request.remote.connectNativePlayback(request.address, request.owner)
                            else request.remote.restoreNativePlayback(request.address, request.owner)
                        }
                    } catch (error: Exception) {
                        synchronized(lock) {
                            if (!closed && playbackRequest === request) mutableState.update { it.copy(detail = error.message.orEmpty()) }
                        }
                        false
                    } finally {
                        request.active.set(false)
                        synchronized(lock) { if (playbackRequest === request) playbackRequest = null }
                    }
                    if (continuation.isActive) continuation.resume(result)
                }
            }
        } ?: false
    } catch (error: Exception) {
        if (error is CancellationException) throw error
        synchronized(lock) { if (!closed) mutableState.update { it.copy(detail = error.message.orEmpty()) } }
        false
    }

    /** Optional consent assistance: never waits for binding, asks permission or starts an audio route. */
    suspend fun confirmPairing(address: String, stillCurrent: () -> Boolean): Boolean {
        val remote = bridge
        if (remote == null) {
            android.util.Log.i("NearbyPairing", "Consent bridge unavailable: connected=false")
            return false
        }
        val allowed = pairingAllowed(remote)
        val ownerCurrent = if (allowed) runCatching(stillCurrent).getOrDefault(false) else null
        if (ownerCurrent != true) {
            android.util.Log.i("NearbyPairing", "Consent bridge declined: allowed=$allowed owner=$ownerCurrent")
            return false
        }
        val selected = runCatching { A2dpRecoveryGuard(address).address }.getOrNull() ?: return false
        return try {
            withTimeoutOrNull(1_200) {
                val callerJob = currentCoroutineContext()[Job]
                suspendCancellableCoroutine { continuation ->
                    val request = synchronized(lock) {
                        if (closed || bridge !== remote) null else {
                            pairingRequest?.active?.set(false)
                            PlaybackRequest(remote, selected,
                                { pairingAllowed(remote) && stillCurrent() }, callerJob, checkNotNull(backendUid)).also { pairingRequest = it }
                        }
                    }
                    if (request == null) { continuation.resume(false); return@suspendCancellableCoroutine }
                    continuation.invokeOnCancellation { request.active.set(false) }
                    scope.launch {
                        val result = try {
                            if (!request.active.get() || !pairingAllowed(remote)) false
                            else request.remote.confirmPairing(request.address, request.owner)
                        } catch (error: Exception) {
                            android.util.Log.i("NearbyPairing", "Consent bridge failed: ${error.javaClass.simpleName}")
                            false
                        }
                        finally {
                            request.active.set(false)
                            synchronized(lock) { if (pairingRequest === request) pairingRequest = null }
                        }
                        if (continuation.isActive) continuation.resume(result)
                    }
                }
            } ?: false
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            false
        }
    }

    internal fun canConfirmPairing(): Boolean = bridge?.let(::pairingAllowed) == true

    private fun pairingAllowed(remote: IAudioBridge): Boolean = !closed && bridge === remote &&
        synchronized(lock) { communicationRequest == null } && runCatching {
        context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
            (isRoot || (!rootBackend && Shizuku.pingBinder() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED))
    }.getOrDefault(false)

    /** The helper can authorize only this package's own CONTROL_AUDIO operation. */
    fun ensureOwnBackgroundAudio(): Boolean {
        val remote = bridge ?: return false
        return runCatching { !closed && remote.ensureOwnBackgroundAudio() && bridge === remote }.getOrDefault(false)
    }

    internal suspend fun inspectUsbAbsoluteVolumePolicy(policy: IUsbAbsoluteVolumePolicy, deviceId: Int,
        serial: String): Bundle? = usbVolumeCall { it.inspectUsbAbsoluteVolumePolicy(policy, deviceId, serial) }

    internal suspend fun openDongleHid(deviceName: String, serial: String, interfaceId: Int,
        stillCurrent: () -> Boolean): IUsbHidConnection? {
        val job = currentCoroutineContext()[Job]
        var opened: IUsbHidConnection? = null
        var request: PlaybackRequest? = null
        try { return withContext(Dispatchers.IO) { ipc.withLock {
            val remote = bridge
            if (closed || backendUid != 0 || remote == null) return@withLock null
            val lease = PlaybackRequest(remote, serial, stillCurrent, job, 0).also { request = it }
            val hid = remote.openDongleHid(deviceName, serial, interfaceId, lease.owner).also { opened = it }
            check(!closed && bridge === remote && backendUid == 0 && job?.isActive != false && stillCurrent()) {
                "USB dongle selection changed"
            }
            val guarded = object : IUsbHidConnection.Stub() {
                private val ended = AtomicBoolean(false)
                override fun descriptor(): ByteArray = hid.descriptor()
                override fun exchange(operation: Int, report: Int, payload: ByteArray): ByteArray =
                    hid.exchange(operation, report, payload)
                override fun close() {
                    if (!ended.compareAndSet(false, true)) return
                    lease.active.set(false)
                    runCatching { hid.close() }
                    synchronized(lock) { usbHidConnections -= this }
                }
            }
            opened = guarded
            synchronized(lock) {
                check(!closed && bridge === remote && job?.isActive != false)
                usbHidConnections += guarded
            }
            check(stillCurrent()) { "USB dongle selection changed" }
            guarded
        } } } catch (error: Exception) {
            // Blocking Binder can return after cancellation, before withContext delivers its result.
            request?.active?.set(false)
            runCatching { opened?.close() }
            throw error
        }
    }
    internal suspend fun startUsbAbsoluteVolume(owner: IPlaybackRecoveryOwner, policy: IUsbAbsoluteVolumePolicy,
        events: IUsbAbsoluteVolumeEvents, proof: Bundle): Bundle? = usbVolumeCall {
        it.startUsbAbsoluteVolume(owner, policy, events, proof)
    }
    internal suspend fun renewUsbAbsoluteVolume(owner: IPlaybackRecoveryOwner, proof: Bundle): Bundle? =
        usbVolumeCall { it.renewUsbAbsoluteVolume(owner, proof) }
    internal suspend fun notifyUsbAbsoluteVolume(owner: IPlaybackRecoveryOwner, proof: Bundle,
        acknowledgedRequestSequence: Long = 0): Bundle? =
        usbVolumeCall { it.notifyUsbAbsoluteVolume(owner, proof, acknowledgedRequestSequence) }
    internal suspend fun releaseUsbAbsoluteVolume(owner: IPlaybackRecoveryOwner): Bundle? =
        usbVolumeCall { it.releaseUsbAbsoluteVolume(owner) }
    private suspend fun usbVolumeCall(action: (IAudioBridge) -> Bundle): Bundle? = withContext(Dispatchers.IO) {
        ipc.withLock {
            val remote = bridge
            if (closed || backendUid != 0 || remote == null) return@withLock null
            try { action(remote).takeIf { !closed && bridge === remote && backendUid == 0 } }
            catch (_: Exception) { null }
        }
    }

    fun selectVolumeSyncRoute(address: String?) = synchronized(lock) {
        if (!volumeRoute.equals(address, ignoreCase = true)) {
            volumeRoute = address
            volumeRouteVisit = Binder()
        }
    }

    @androidx.annotation.WorkerThread
    fun checkVolumeSync(address: String, owner: Any, stillCurrent: () -> Boolean): Boolean {
        val selected = runCatching { A2dpRecoveryGuard(address).address }.getOrNull() ?: return false
        val visit: IBinder
        val request = synchronized(lock) {
            if (closed || !volumeRoute.equals(selected, true) || bridge == null) return false
            if (mediaControlBusy()) return false
            visit = volumeRouteVisit
            volumeRequests[selected]?.takeIf { it.first === owner &&
                it.second.remote === bridge && it.second.active.get() }
                ?.second ?: run {
                volumeRequests[selected]?.second?.active?.set(false)
                PlaybackRequest(checkNotNull(bridge), selected, { false }, null, checkNotNull(backendUid))
                    .also { volumeRequests[selected] = owner to it }
            }
        }
        val completed = CountDownLatch(1)
        val result = AtomicBoolean(false)
        scope.launch {
            try {
                result.set(ipc.withLock {
                    // A connection owns the healthy volume. Only this visit may move it.
                    request.updateCurrent { volumeRouteVisit === visit && stillCurrent() }
                    request.current() && request.remote.checkSelectedVolumeSync(selected, request.owner, visit)
                })
            } catch (_: Exception) { result.set(false) }
            finally { completed.countDown() }
        }
        return try {
            if (!completed.await(3_000, TimeUnit.MILLISECONDS)) {
                request.active.set(false)
                false
            } else result.get()
        } catch (_: InterruptedException) {
            request.active.set(false)
            Thread.currentThread().interrupt()
            false
        }
    }

    fun forgetVolumeSync(owner: Any) = forgetVolumeSyncMatching { it.first === owner }
    fun forgetVolumeSync(address: String) = forgetVolumeSyncMatching { it.second.address.equals(address, true) }
    private fun forgetVolumeSyncMatching(matches: (Pair<Any, PlaybackRequest>) -> Boolean) {
        val request = synchronized(lock) {
            val entry = volumeRequests.entries.firstOrNull { matches(it.value) } ?: return
            val removed = entry.value.second
            volumeRequests.remove(entry.key)
            removed.also { it.active.set(false) }
        }
        scope.launch { ipc.withLock { runCatching { request.remote.forgetVolumeSync(request.owner) } } }
    }

    fun cancelPlaybackRecovery() = synchronized(lock) { cancelPlaybackRecoveryLocked() }

    internal class MicrophoneProbeLease internal constructor(
        val readiness: Bundle,
        private val finishOwned: suspend () -> Bundle,
    ) {
        private val finished = AtomicBoolean()
        suspend fun finish(): Bundle = if (finished.compareAndSet(false, true)) finishOwned() else Bundle()
    }

    /** Private stats probe only. Root owns both the virtual policy and its receiving recorder. */
    internal suspend fun prepareMicrophoneProbe(pcm: ParcelFileDescriptor,
        stillCurrent: () -> Boolean): MicrophoneProbeLease {
        check(BuildConfig.DEBUG && android.os.Build.VERSION.SDK_INT == 37 && hasRootPrivileges)
        val remote = checkNotNull(bridge) { "Root audio service is unavailable" }
        val request = PlaybackRequest(remote, "", stillCurrent, currentCoroutineContext()[Job], 0)
        synchronized(lock) {
            check(!closed && bridge === remote && backendUid == 0 && microphoneProbeRequest == null &&
                communicationRequest == null && playbackRequest == null && pairingRequest == null && !settingsRefresh)
            microphoneProbeRequest = request
        }
        try {
            val ready = withContext(Dispatchers.IO) { ipc.withLock {
                check(request.active.get() && stillCurrent() && bridge === remote && !closed)
                remote.prepareMicrophoneProbe(pcm, request.owner)
            } }
            check(ready.getBoolean("ready") && ready.getInt("inputType") == 25 &&
                ready.getInt("sourceRate") == 64_000 && ready.getInt("mixRate") == 48_000) {
                "The private microphone input is not ready"
            }
            check(request.active.get() && stillCurrent() && bridge === remote && !closed)
            return MicrophoneProbeLease(ready) { finishMicrophoneProbe(request) }
        } catch (failure: Exception) {
            withContext(NonCancellable + Dispatchers.IO) { runCatching { finishMicrophoneProbe(request) } }
            throw failure
        }
    }

    private suspend fun finishMicrophoneProbe(request: PlaybackRequest): Bundle = try {
        // Preserve the owner's liveness until the root recorder has stopped intentionally.
        withContext(Dispatchers.IO) { ipc.withLock { request.remote.finishMicrophoneProbe(request.owner) } }
    } finally {
        request.active.set(false)
        synchronized(lock) { if (microphoneProbeRequest === request) microphoneProbeRequest = null }
    }

    internal class CommunicationLease internal constructor(
        val readiness: Bundle,
        private val inspectOwned: suspend () -> Bundle,
        private val muteOwned: suspend (Boolean) -> Boolean,
        private val quiesceOwned: suspend () -> Bundle,
        private val finishOwned: suspend (Boolean) -> Bundle,
    ) {
        private val finished = AtomicBoolean()
        suspend fun state(): Bundle = if (!finished.get()) inspectOwned() else Bundle()
        suspend fun setMuted(muted: Boolean): Boolean = !finished.get() && muteOwned(muted)
        suspend fun quiesce(): Bundle = if (!finished.get()) quiesceOwned() else Bundle()
        suspend fun finish(inputQuiet: Boolean): Bundle =
            if (finished.compareAndSet(false, true)) finishOwned(inputQuiet) else Bundle()
    }

    /** Inspection creates no streams or policies and never requests root permission. */
    internal suspend fun inspectCommunication(address: String, kind: Int, targetPackage: String = ""): Bundle =
        withContext(Dispatchers.IO) {
            val remote = checkNotNull(bridge) { "Root audio service is unavailable" }
            check(hasRootPrivileges)
            remote.inspectCommunication(A2dpRecoveryGuard(address).address, kind, targetPackage)
        }

    internal suspend fun prepareCommunication(pcm: ParcelFileDescriptor, address: String, kind: Int,
        targetPackage: String, recordingSession: Int, stillCurrent: () -> Boolean,
        allowMedia: Boolean = false, mediaPackage: String = ""): CommunicationLease {
        check(hasRootPrivileges) { "High-quality calls require root access" }
        val remote = checkNotNull(bridge)
        // A call owner belongs to its explicit lease, not the short preparation coroutine.
        val request = PlaybackRequest(remote, A2dpRecoveryGuard(address).address, stillCurrent, null, 0)
        synchronized(lock) {
            check(!closed && bridge === remote && backendUid == 0 && communicationRequest == null &&
                microphoneProbeRequest == null && playbackRequest == null && pairingRequest == null &&
                mediaRequest == null && !settingsRefresh) { "Another audio operation is active" }
            communicationRequest = request
        }
        try {
            val hfpControl = checkNotNull(HfpCallTransport.discover(context)) {
                "Bluetooth call control is unavailable. Restart Bluetooth after updating LibrePods."
            }
            val ready = withContext(Dispatchers.IO) { ipc.withLock {
                check(request.active.get() && stillCurrent() && bridge === remote && !closed)
                remote.prepareCommunication(pcm, request.owner, request.address, kind, targetPackage, recordingSession,
                    allowMedia, mediaPackage, 2, hfpControl)
            } }
            check(ready.getBoolean("ready") && ready.getInt("routeProtocol") == 2 &&
                ready.getInt("sourceRate") == 64_000 && ready.getInt("mixRate") == 48_000) {
                ready.getString("error") ?: "The call audio route is unavailable"
            }
            check(request.active.get() && stillCurrent() && bridge === remote && !closed)
            return CommunicationLease(ready,
                { withContext(Dispatchers.IO) { remote.communicationState(request.owner) } },
                { muted -> withContext(Dispatchers.IO) { remote.setCommunicationMuted(request.owner, muted) } },
                { withContext(NonCancellable + Dispatchers.IO) { ipc.withLock {
                    remote.finishCommunication(request.owner, false)
                } } },
                { quiet -> finishCommunication(request, quiet) })
        } catch (failure: Exception) {
            // No AACP input has started before this method returns a verified lease.
            withContext(NonCancellable + Dispatchers.IO) { runCatching { finishCommunication(request, true) } }
            throw failure
        }
    }

    private suspend fun finishCommunication(request: PlaybackRequest, inputQuiet: Boolean): Bundle = try {
        withContext(NonCancellable + Dispatchers.IO) { ipc.withLock {
            request.remote.finishCommunication(request.owner, inputQuiet)
        } }
    } finally {
        request.active.set(false)
        synchronized(lock) { if (communicationRequest === request) communicationRequest = null }
    }

    internal suspend fun inspectCompanionMedia(address: String): Bundle = withContext(Dispatchers.IO) {
        // Read-only evidence must remain available while a profile operation awaits its receipt.
        val remote = bridge
        val unavailable = when {
            closed || remote == null -> MediaInspectionReason.BRIDGE_UNAVAILABLE
            settingsRefresh -> MediaInspectionReason.SETTINGS_BUSY
            communicationRequest != null -> MediaInspectionReason.COMMUNICATION_BUSY
            else -> null
        }
        if (unavailable != null) return@withContext CompanionMediaInspection.failure(MediaInspectionStage.CLIENT, unavailable)
        try {
            val value = checkNotNull(remote).inspectCompanionMedia(A2dpRecoveryGuard(address).address)
            if (closed || bridge !== remote) CompanionMediaInspection.failure(MediaInspectionStage.CLIENT, MediaInspectionReason.BRIDGE_REPLACED)
            else value
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { CompanionMediaInspection.failure(MediaInspectionStage.CLIENT, CompanionMediaInspection.failureReason(error)) }
    }

    internal suspend fun inspectCallMedia(address: String): Bundle = withContext(Dispatchers.IO) {
        check(hasRootPrivileges) { "Root audio service is unavailable" }
        checkNotNull(bridge).inspectCallMedia(A2dpRecoveryGuard(address).address)
    }

    internal suspend fun inspectSpatialAudio(address: String, stillCurrent: () -> Boolean): Bundle =
        spatialAudioCall(address, stillCurrent) { remote, owner -> remote.inspectSpatialAudio(address, owner) }

    internal class HeadTrackerLease internal constructor(
        val readiness: Bundle,
        private val inspectOwned: suspend () -> Bundle,
        private val finishOwned: suspend () -> Bundle,
    ) {
        suspend fun state(): Bundle = inspectOwned()
        suspend fun finish(): Bundle = finishOwned()
    }

    /** DEBUG only. Consumes the read end of an HTP1 pose pipe; never requests privileged access. */
    internal suspend fun startHeadTrackerProbe(address: String, poses: ParcelFileDescriptor, seconds: Int,
        stillCurrent: () -> Boolean, onReportingChanged: (Boolean, Long) -> Unit,
        onStopped: (String) -> Unit): HeadTrackerLease =
        openHeadTracker(address, poses, seconds, false, stillCurrent, onReportingChanged, onStopped)

    /** Native preference is durable; automatic reconnects may only consume an already-enabled choice. */
    internal suspend fun openHeadTracking(address: String, poses: ParcelFileDescriptor,
        enablePreference: Boolean = false, stillCurrent: () -> Boolean,
        onReportingChanged: (Boolean, Long) -> Unit, onStopped: (String) -> Unit): HeadTrackerLease =
        openHeadTracker(address, poses, null, enablePreference, stillCurrent, onReportingChanged, onStopped)

    private suspend fun openHeadTracker(address: String, poses: ParcelFileDescriptor, seconds: Int?,
        enablePreference: Boolean, stillCurrent: () -> Boolean, onReportingChanged: (Boolean, Long) -> Unit,
        onStopped: (String) -> Unit): HeadTrackerLease {
        var request: PlaybackRequest? = null
        try {
            check(AudioBridgeRules.mayOpenHeadTracker(hasRootPrivileges, seconds != null, BuildConfig.DEBUG) &&
                (seconds == null || seconds in 1..30)) { "Head tracker is unavailable" }
            val remote = checkNotNull(bridge)
            val selected = A2dpRecoveryGuard(address).address
            // The lease outlives this short start coroutine; its predicate belongs to the source owner.
            val live = { !closed && bridge === remote && backendUid == 0 && stillCurrent() }
            val startJob = currentCoroutineContext()[Job]
            val selectedRequest = PlaybackRequest(remote, selected,
                { startJob?.isActive != false && live() }, null, 0).also { request = it }
            synchronized(lock) {
                check(!closed && bridge === remote && backendUid == 0 && headTrackerRequest == null &&
                    playbackRequest == null && pairingRequest == null && microphoneProbeRequest == null &&
                    communicationRequest == null && !settingsRefresh) { "Another audio operation is active" }
                headTrackerRequest = selectedRequest
            }
            fun matching() = selectedRequest.current() && synchronized(lock) {
                !closed && bridge === remote && headTrackerRequest === selectedRequest
            }
            val reportingChanged = onReportingChanged
            val stopped = onStopped
            val events = object : IHeadTrackerEvents.Stub() {
                override fun onReportingChanged(enabled: Boolean, intervalNanos: Long) {
                    if (!AudioBridgeRules.helperOwnsRequest(0, Binder.getCallingUid())) return
                    scope.launch { if (matching()) reportingChanged(enabled, intervalNanos) }
                }
                override fun onStopped(reason: String) {
                    if (!AudioBridgeRules.helperOwnsRequest(0, Binder.getCallingUid())) return
                    scope.launch {
                        val owned = synchronized(lock) {
                            if (headTrackerRequest !== selectedRequest) false else {
                                headTrackerRequest = null; selectedRequest.active.set(false); true
                            }
                        }
                        if (owned) stopped(reason)
                    }
                }
            }
            val ready = withContext(Dispatchers.IO) { ipc.withLock {
                check(matching()) { "Head-tracker owner changed" }
                if (seconds != null) remote.startHeadTrackerProbe(selected, selectedRequest.owner, poses, events, seconds)
                else remote.openHeadTracking(selected, selectedRequest.owner, poses, events, enablePreference)
            } }
            check(ready.getBoolean("ready") && ready.getBoolean("hal_handshake") && matching()) {
                "Head-tracker probe could not start: ${ready.getString("reason") ?: "unavailable"}"
            }
            selectedRequest.updateCurrent(live)
            check(startJob?.isActive != false && matching()) { "Head-tracker owner changed" }
            return HeadTrackerLease(ready,
                { withContext(Dispatchers.IO) { remote.headTrackerProbeState(selectedRequest.owner) } },
                { finishHeadTrackerProbe(selectedRequest) })
        } catch (error: Exception) {
            request?.let {
                it.active.set(false)
                withContext(NonCancellable + Dispatchers.IO) { runCatching { finishHeadTrackerProbe(it) } }
            }
            throw error
        } finally { runCatching { poses.close() } }
    }

    /** Explicit Off is independent of the desired-On predicate used by the former provider. */
    internal suspend fun disableHeadTracking(address: String, stillCurrent: () -> Boolean): Bundle =
        spatialAudioCall(address, stillCurrent) { remote, owner -> remote.disableHeadTracking(address, owner) }

    private suspend fun finishHeadTrackerProbe(request: PlaybackRequest): Bundle = try {
        withContext(NonCancellable + Dispatchers.IO) { ipc.withLock {
            request.remote.finishHeadTrackerProbe(request.owner)
        } }
    } finally {
        request.active.set(false)
        synchronized(lock) { if (headTrackerRequest === request) headTrackerRequest = null }
    }

    internal suspend fun setFixedSpatialEnabled(address: String, enabled: Boolean, stillCurrent: () -> Boolean): Bundle =
        spatialAudioCall(address, stillCurrent) { remote, owner -> remote.setFixedSpatialEnabled(address, owner, enabled) }

    internal suspend fun restoreSpatialAudio(address: String, stillCurrent: () -> Boolean): Bundle =
        spatialAudioCall(address, stillCurrent) { remote, owner -> remote.restoreSpatialAudio(address, owner) }

    internal suspend fun inspectAtmosSpatial(address: String, stillCurrent: () -> Boolean): Bundle =
        spatialAudioCall(address, stillCurrent) { remote, owner -> remote.inspectAtmosSpatial(address, owner) }

    internal suspend fun setAtmosSpatial(address: String, spatialEnabled: Boolean, headTrackingEnabled: Boolean,
        choiceEpoch: Long, stillCurrent: () -> Boolean): Bundle = spatialAudioCall(address, stillCurrent, master = true) { remote, owner ->
        remote.setAtmosSpatial(address, owner, spatialEnabled, headTrackingEnabled, choiceEpoch)
    }

    private suspend fun spatialAudioCall(address: String, stillCurrent: () -> Boolean,
        master: Boolean = false,
        action: (IAudioBridge, IPlaybackRecoveryOwner) -> Bundle): Bundle = withContext(Dispatchers.IO) {
        val selected = runCatching { A2dpRecoveryGuard(address).address }.getOrNull()
            ?: return@withContext SpatialAudioAccess.failure("invalid_address")
        ipc.withLock {
            val remote = bridge
            if (closed || remote == null || backendUid != 0)
                return@withLock SpatialAudioAccess.failure("root_required")
            if (!stillCurrent()) return@withLock SpatialAudioAccess.failure("owner_changed")
            val previous = synchronized(lock) { if (master) atmosSpatialRequest else spatialRequest }
            val reusable = previous?.takeIf { it.remote === remote && it.address == selected && it.current() }
            val live = { !closed && bridge === remote && backendUid == 0 && stillCurrent() }
            val job = currentCoroutineContext()[Job]
            val request = synchronized(lock) {
                val existing = if (master) atmosSpatialRequest else spatialRequest
                reusable?.takeIf { existing === it } ?: run {
                    existing?.let { old -> old.active.set(false); runCatching { old.remote.retireOwner(old.owner) } }
                    PlaybackRequest(remote, selected, live, null, 0).also {
                        if (master) atmosSpatialRequest = it else spatialRequest = it
                    }
                }
            }
            request.updateCurrent { job?.isActive != false && live() }
            try {
                val value = action(remote, request.owner)
                if (!closed && bridge === remote && request.active.get() && stillCurrent()) value
                else SpatialAudioAccess.failure("owner_changed")
            } catch (cancelled: CancellationException) { request.active.set(false); throw cancelled }
            catch (_: Exception) { SpatialAudioAccess.failure("unavailable") }
            finally {
                if (job?.isActive != false) request.updateCurrent(live) else request.active.set(false)
            }
        }
    }

    fun canRefreshSettings(): Boolean = synchronized(lock) {
        !closed && !settingsRefresh && playbackRequest == null && microphoneProbeRequest == null &&
            communicationRequest == null && !ipc.isLocked
    }

    fun tryBeginSettingsRefresh(): Boolean = synchronized(lock) {
        if (!canRefreshSettings()) false else { settingsRefresh = true; true }
    }

    fun endSettingsRefresh() = synchronized(lock) { settingsRefresh = false }

    /** AACP does not use AudioRecord, so Android's software sensor privacy must be checked explicitly. */
    fun isMicrophonePrivacyBlocked(): Boolean {
        val remote = bridge ?: return true
        return runCatching {
            if (closed) true else remote.isMicrophonePrivacyBlocked() || bridge !== remote || closed
        }.getOrDefault(true)
    }

    private fun cancelPlaybackRecoveryLocked() {
        playbackRequest?.active?.set(false)
        playbackRequest = null
    }

    private fun refreshAvailability() {
        if (closed || requireRoot || bridge != null || connecting) return
        val message = runCatching {
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) "Shizuku is available; connect to use audio controls"
            else "Shizuku is available; permission required"
        }.getOrDefault("Shizuku is not running")
        mutableState.update { it.copy(availability = message) }
    }

    private fun disconnected(reason: String, expected: IBinder? = null) {
        synchronized(lock) {
            if (expected != null && bridge?.asBinder() !== expected) return
            if (rootBackend) {
                rootTried = false
                root.retireBinding()
            }
            mediaRequest?.active?.set(false)
            mediaRequest = null
            pairingRequest?.active?.set(false)
            pairingRequest = null
            cancelPlaybackRecoveryLocked()
            volumeRequests.values.forEach { it.second.active.set(false) }
            volumeRequests.clear()
            microphoneProbeRequest?.active?.set(false)
            microphoneProbeRequest = null
            communicationRequest?.active?.set(false)
            communicationRequest = null
            spatialRequest?.active?.set(false)
            spatialRequest = null
            atmosSpatialRequest?.active?.set(false)
            atmosSpatialRequest = null
            headTrackerRequest?.active?.set(false)
            headTrackerRequest = null
            usbHidConnections.toList().forEach { runCatching { it.close() } }
            usbHidConnections.clear()
            bridgeDeath?.let { death -> bridge?.asBinder()?.let { runCatching { it.unlinkToDeath(death, 0) } } }
            bridgeDeath = null
            bridge = null
            backendUid = null
            rootBackend = false
            connecting = false
            bound = false
            mutableState.update { it.copy(connected = false, backend = null, availability = reason, detail = reason) }
        }
    }

    override fun close() {
        val retiring = mutableListOf<PlaybackRequest>()
        synchronized(lock) {
            if (closed) return
            closed = true
            mediaRequest?.also { it.active.set(false); retiring += it }
            mediaRequest = null
            pairingRequest?.active?.set(false)
            pairingRequest = null
            cancelPlaybackRecoveryLocked()
            volumeRequests.values.forEach { (_, request) -> request.active.set(false); retiring += request }
            volumeRequests.clear()
            microphoneProbeRequest?.also { it.active.set(false); retiring += it }
            microphoneProbeRequest = null
            communicationRequest?.also { it.active.set(false); retiring += it }
            communicationRequest = null
            spatialRequest?.also { it.active.set(false); retiring += it }
            spatialRequest = null
            atmosSpatialRequest?.also { it.active.set(false); retiring += it }
            atmosSpatialRequest = null
            headTrackerRequest?.also { it.active.set(false); retiring += it }
            headTrackerRequest = null
            usbHidConnections.toList().forEach { runCatching { it.close() } }
            usbHidConnections.clear()
            bridgeDeath?.let { death -> bridge?.asBinder()?.let { runCatching { it.unlinkToDeath(death, 0) } } }
            bridgeDeath = null
            // The tag is unique to this foreground-service instance; a late close cannot kill its replacement.
            if (bound) runCatching { Shizuku.unbindUserService(args, connection, true) }
            bound = false
            bridge = null
            backendUid = null
            rootBackend = false
        }
        // A one-way owner-specific release cannot close another client's shared root bridge.
        retiring.forEach { runCatching { it.remote.retireOwner(it.owner) } }
        root.close()
        if (!requireRoot) {
            Shizuku.removeBinderReceivedListener(received)
            Shizuku.removeBinderDeadListener(dead)
            Shizuku.removeRequestPermissionResultListener(permissionResult)
        }
        scope.cancel()
    }

    private companion object {
        const val PERMISSION_REQUEST = 18570
    }
}
