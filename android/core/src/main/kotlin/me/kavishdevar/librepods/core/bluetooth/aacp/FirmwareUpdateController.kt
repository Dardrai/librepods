/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.os.SystemClock
import android.util.Log
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.core.data.apple.BatteryHealthReading
import me.kavishdevar.librepods.core.devices.AirPodsFirmwarePackage
import me.kavishdevar.librepods.core.devices.FirmwareAsset
import me.kavishdevar.librepods.core.devices.FirmwareFailure
import me.kavishdevar.librepods.core.devices.FirmwareFamily
import me.kavishdevar.librepods.core.devices.FirmwareSigningRetry
import me.kavishdevar.librepods.core.devices.VerifiedFirmwareImage

enum class FirmwareOperation {
    IDLE, CHECKING_SIGNING, DOWNLOADING, SERVING, INTERRUPTED, UNAVAILABLE;

    val busy: Boolean get() = when (this) {
        CHECKING_SIGNING, DOWNLOADING, SERVING -> true
        else -> false
    }
}

/** Owned by the Bluetooth connection. Leaving Settings or closing the lid does not retire it. */
class FirmwareUpdateController(
    private val history: FirmwareUpdateHistory,
    private val write: (BluetoothSocket, ByteArray, () -> Unit) -> Boolean,
    private val onEndpoint: (FirmwareEndpointUpdate) -> Unit = {},
    private val onFailure: (FirmwareFailure) -> Unit = {},
    private val onIdentity: (FirmwareEndpointIdentity) -> Unit = {},
    private val onRootReset: () -> Unit = {},
    private val resumeDevice: BluetoothDevice? = null,
    private val download: (suspend (FirmwareAsset, (FirmwareFailure) -> Unit) -> VerifiedFirmwareImage?)? = null,
    private val preflightSigning: suspend ((FirmwareSigningRetry) -> Unit) -> FirmwareFailure? =
        AirPodsFirmwarePackage::checkCaseSigning,
    private val onSigningRetry: (FirmwareSigningRetry) -> Unit = {},
    private val onBatteryHealth: ((BluetoothSocket, BatteryHealthReading) -> Unit)? = null,
    private val diagnosticsCapture: () -> Long? = { null },
    private val onMticDiagnostics: ((BluetoothSocket, MticDiagnosticAsset) -> Unit)? = null,
    private val connectedFamily: () -> FirmwareFamily? = { FirmwareFamily.PRO_3 },
) {
    private class Run(val socket: BluetoothSocket, val family: FirmwareFamily) {
        val install = CompletableDeferred<RequestedUpdate>()
        var request: RequestedUpdate? = null
        var mayResume = true
        var transferUntil = Long.MAX_VALUE
        var firmwareBytesBeforeSession = 0L
        lateinit var job: Job
        @Volatile var session: FirmwareUpdateSession? = null
        @Volatile var image: VerifiedFirmwareImage? = null
        @Volatile var targetBuild: String? = null

        fun canStartInstall(on: BluetoothSocket, asset: FirmwareAsset?, connected: FirmwareFamily) =
            socket === on && family == connected && !install.isCompleted && asset != null
    }

    @Volatile private var current: Run? = null
    private val state = MutableStateFlow(FirmwareOperation.IDLE)
    val operation = state.asStateFlow()
    private val attempt = MutableStateFlow<FirmwareUpdateProgress?>(null)
    val progress = attempt.asStateFlow()
    private class Resume(val request: RequestedUpdate, val image: VerifiedFirmwareImage?,
        val oldSocket: BluetoothSocket, val transferUntil: Long, val until: Long) {
        fun canAttach(socket: BluetoothSocket, device: BluetoothDevice?) =
            socket !== oldSocket && socket.remoteDevice == device
    }
    private var resume: Resume? = null
    private var expiry: Job? = null

    @Synchronized fun begin(socket: BluetoothSocket, asset: FirmwareAsset?, scope: CoroutineScope,
        caseOnly: Boolean = false, completedModels: Set<String> = emptySet(), explicitCaseRetry: Boolean = false): Boolean {
        if (!scope.isActive) return false
        val family = connectedFamily() ?: return false
        val previous = current
        if (previous?.canStartInstall(socket, asset, family) == false) return false
        expireIfDue()
        val waiting = resume
        if (asset == null && waiting?.canAttach(socket, resumeDevice) == false) return false
        val run = previous ?: Run(socket, family)
        val request = if (asset == null) waiting?.request else
            authorizeInstall(family, asset, caseOnly, completedModels, explicitCaseRetry) ?: return false
        if (request != null) {
            if (!attachRequest(run, request, if (asset == null) waiting else null)) return false
        } else if (attempt.value == null) {
            state.value = FirmwareOperation.IDLE
        }
        if (previous == null) {
            current = run
            run.job = scope.launch(start = CoroutineStart.LAZY) { serve(run) }
            run.job.start()
        }
        return true
    }

    private fun attachRequest(run: Run, request: RequestedUpdate, waiting: Resume?): Boolean {
        val family = run.family
        if (request.asset.catalogId != family.catalogId || !family.components.containsAll(request.completedModels)) return false
        if (waiting != null) {
            run.transferUntil = waiting.transferUntil
            run.image = waiting.image
        }
        startRequest(run, request, resuming = waiting != null)
        return true
    }

    private fun authorizeInstall(family: FirmwareFamily, asset: FirmwareAsset, caseOnly: Boolean, completedModels: Set<String>,
        explicitCaseRetry: Boolean): RequestedUpdate? {
        val case = history.endpoints.value[family.caseModel]
        if (explicitCaseRetry && (!caseOnly || !case.canRetryCaseUpdate(asset.build))) return null
        if (caseOnly && case.awaitsCaseVerification(asset.build) && !explicitCaseRetry) return null
        return RequestedUpdate(asset, caseOnly, completedModels.toSet()).excludingPendingCase(case)
    }

    @Synchronized fun resume(socket: BluetoothSocket, scope: CoroutineScope): Boolean {
        expireIfDue()
        return resume?.canAttach(socket, resumeDevice) == true && begin(socket, null, scope)
    }

    private fun startRequest(run: Run, request: RequestedUpdate, resuming: Boolean) {
        clearResume()
        val last = attempt.value
        run.firmwareBytesBeforeSession = if (resuming) last?.firmwareBytesSent ?: 0L else 0L
        attempt.value = if (resuming && last != null)
            last.copy(reconnecting = false, resumeAttempts = last.resumeAttempts + 1, signingFailure = null,
                downloadPercent = last.downloadPercent.takeIf { run.image != null })
        else FirmwareUpdateProgress(request.asset.build, request.caseOnly, family = run.family)
        run.mayResume = true
        run.request = request
        state.value = if (request.caseOnly && run.family.requiresCaseSigning && run.image == null)
            FirmwareOperation.CHECKING_SIGNING else FirmwareOperation.DOWNLOADING
        run.install.complete(request)
    }

    private suspend fun serve(run: Run) = coroutineScope {
        var result = FirmwareOperation.UNAVAILABLE
        try {
            if (SystemClock.elapsedRealtime() >= run.transferUntil) {
                result = FirmwareOperation.INTERRUPTED
                return@coroutineScope
            }
            if (run.image != null) run.targetBuild = run.request?.asset?.build
            val session = openSession(run, this)
            run.session = session
            if (!session.start()) return@coroutineScope
            // Keep the read-only session receiving reachability reports while we fetch the signed image.
            if (!prepareTransfer(run, run.install.await(), session)) return@coroutineScope
            synchronized(this@FirmwareUpdateController) { if (current === run) state.value = FirmwareOperation.SERVING }
            result = awaitTransfer(run, session)
        } catch (error: IOException) {
            Log.w("LibrePodsFirmware", "Firmware I/O failed: ${error.javaClass.simpleName}")
        } catch (error: SecurityException) {
            Log.w("LibrePodsFirmware", "Bluetooth access changed: ${error.javaClass.simpleName}")
        } finally {
            finish(run, result)
        }
    }

    private suspend fun prepareTransfer(run: Run, install: RequestedUpdate, session: FirmwareUpdateSession): Boolean {
        if (run.image != null) return ownsRoute(run)
        if (install.caseOnly && run.family.requiresCaseSigning && !checkCaseSigning(run)) return false
        val reportFailure: (FirmwareFailure) -> Unit = { if (current === run) onFailure(it) }
        val image = if (download != null) download(install.asset, reportFailure) else {
            AirPodsFirmwarePackage.download(install.asset, reportFailure) { percent ->
                synchronized(this) {
                    if (current === run) attempt.value = attempt.value?.copy(downloadPercent = percent)
                }
            }
        }
        if (image == null || image.offer.family != run.family) return false
        synchronized(this) {
            if (!ownsRoute(run)) return false
            run.transferUntil = SystemClock.elapsedRealtime() + TRANSFER_WINDOW_MS
            run.image = image
            run.targetBuild = install.asset.build
        }
        return session.prepareTransfer(image.offer, install.caseOnly, install.completedModels)
    }

    private suspend fun checkCaseSigning(run: Run): Boolean {
        val failure = preflightSigning { retry -> if (ownsRoute(run)) onSigningRetry(retry) }
        return synchronized(this) {
            if (!ownsRoute(run)) return@synchronized false
            if (failure != null) {
                signingFailed(run, failure)
                return@synchronized false
            }
            state.value = FirmwareOperation.DOWNLOADING
            true
        }
    }

    @Synchronized private fun signingFailed(run: Run, failure: FirmwareFailure) {
        if (current !== run) return
        attempt.value = attempt.value?.copy(signingFailure = failure)
        onFailure(failure)
    }

    private fun finish(run: Run, result: FirmwareOperation) {
        // End unfinished endpoint operations before clearing ownership of their callbacks.
        val session = run.session
        val transportFailed = session?.transportFailed == true
        session?.close()
        synchronized(this) {
            run.session = null
            if (current !== run) return
            recordTransferBytes(run, session)
            current = null
            history.versionSessionEnded()
            if (run.request != null || attempt.value == null)
                state.value = if (transportFailed && run.request != null) FirmwareOperation.INTERRUPTED else result
            if (transportFailed) rememberResume(run)
        }
    }

    private fun ownsRoute(run: Run) = current === run && connectedFamily() == run.family

    private fun openSession(run: Run, scope: CoroutineScope) =
        FirmwareUpdateSession(run.image?.offer, { offset, length -> run.image?.read(offset, length) },
            family = run.family,
            caseOnly = run.request?.caseOnly == true, completedModels = run.request?.completedModels.orEmpty(),
            onEndpoint = { update ->
                synchronized(this) {
                    if (ownsRoute(run)) {
                        history.observe(update, run.targetBuild)
                        recordProgress(run, update)
                        onEndpoint(update)
                    }
                }
            },
            write = { packet -> ownsRoute(run) && write(run.socket, packet) { check(ownsRoute(run)) } },
            personalize = { challenge, assetId, reply ->
                scope.launch {
                    fun isCurrent() = ownsRoute(run) && run.session?.isAwaitingSigning(assetId) == true
                    val ticket = run.image?.personalizeCase(challenge, assetId, isCurrent = ::isCurrent,
                        onRetry = { retry -> if (isCurrent()) onSigningRetry(retry) },
                        onFailure = { failure -> if (isCurrent()) signingFailed(run, failure) })
                    if (isCurrent()) reply(ticket)
                }
            },
            onIdentity = { identity -> if (current === run) onIdentity(identity) },
            onBatteryHealth = onBatteryHealth?.let { publish ->
                { reading -> if (current === run) publish(run.socket, reading) }
            },
            diagnosticsCapture = { captureDiagnostics(run) },
            onMticDiagnostics = mticDiagnosticsPublisher(run),
            shouldExpirePassiveMtic = { current === run && !run.install.isCompleted },
            onCaseRouteEnded = {
                synchronized(this) { if (current === run) history.caseRouteEnded(run.family.caseModel) }
            },
            scheduleReadRetry = { retry -> scope.launch { delay(5_000); retry() } },
            onRootReset = {
                synchronized(this) {
                    if (current === run) {
                        history.disconnected()
                        onRootReset()
                    }
                }
            })

    private fun captureDiagnostics(run: Run): Long? = if (current === run) diagnosticsCapture() else null

    private fun mticDiagnosticsPublisher(run: Run): ((MticDiagnosticAsset) -> Unit)? = onMticDiagnostics?.let { publish ->
        { record -> if (current === run) publish(run.socket, record) }
    }

    private fun recordProgress(run: Run, update: FirmwareEndpointUpdate) {
        val progress = attempt.value ?: return
        val request = run.request
        if (request != null) {
            if (!request.targets(update.model)) return
            run.request = request.observed(update)
            attempt.value = progress.observed(update)
        } else if (update.phase == FirmwareUpdatePhase.DISCOVERED && update.active == progress.build) {
            if (progress.family != run.family || (progress.caseOnly && update.model != run.family.caseModel)) return
            attempt.value = progress.observed(update.copy(phase = FirmwareUpdatePhase.UP_TO_DATE, finishedForThisAttempt = true))
        }
    }

    private fun recordTransferBytes(run: Run, session: FirmwareUpdateSession?) {
        val progress = attempt.value ?: return
        if (run.request == null || session == null) return
        val bytes = run.firmwareBytesBeforeSession + session.firmwareBytesSent
        if (bytes > progress.firmwareBytesSent) attempt.value = progress.copy(firmwareBytesSent = bytes)
    }

    private suspend fun awaitTransfer(run: Run, session: FirmwareUpdateSession): FirmwareOperation {
        var activity = session.lastActivitySerial
        var lastProgress = SystemClock.elapsedRealtime()
        while (!session.allEndpointsFinished) {
            delay(1_000)
            synchronized(this) { if (current === run) recordTransferBytes(run, session) }
            if (session.transportFailed) return FirmwareOperation.INTERRUPTED
            val now = SystemClock.elapsedRealtime()
            val serial = session.lastActivitySerial
            if (serial != activity) {
                lastProgress = now
                activity = serial
            }
            // Docking can bring a downstream endpoint online well after the root has answered.
            if (now >= run.transferUntil || now - lastProgress >= 5 * 60_000L) return FirmwareOperation.INTERRUPTED
        }
        return if (session.transportFailed) FirmwareOperation.INTERRUPTED else FirmwareOperation.IDLE
    }

    fun feed(socket: BluetoothSocket, packet: ByteArray) {
        val run = current?.takeIf { it.socket === socket && ownsRoute(it) } ?: return
        run.session?.feed(packet)
    }

    /** Capture under the transport guard, invoke outside it. A new run can reuse the same socket. */
    fun capturePrimaryChange(socket: BluetoothSocket): (() -> Unit)? {
        val run = current?.takeIf { it.socket === socket } ?: return null
        val session = run.session ?: return null
        return { if (current === run && run.session === session) session.primaryChanged() }
    }

    @Synchronized fun refreshVersions(socket: BluetoothSocket, scope: CoroutineScope): Boolean {
        expireIfDue()
        val run = current
        if (!scope.isActive || resume != null || run?.install?.isCompleted == true) return false
        if (run != null && run.socket !== socket) return false
        history.disconnected()
        if (run == null) return begin(socket, null, scope)
        val session = run.session ?: return true // Initial discovery is already queued.
        if (session.transportFailed) {
            releaseReadOnly()
            return begin(socket, null, scope)
        }
        scope.launch {
            session.refreshVersions { synchronized(this@FirmwareUpdateController) { current === run && !run.install.isCompleted } }
        }
        return true
    }

    /** A probe can temporarily own the channel while no real transfer is running. */
    @Synchronized fun releaseReadOnly(): Boolean {
        expireIfDue()
        if (resume != null || current?.install?.isCompleted == true) return false
        val previous = current
        current = null
        previous?.job?.cancel()
        if (previous != null) history.versionSessionEnded()
        return true
    }

    /** A live Information packet supersedes a cached model, even on the same socket. */
    @Synchronized fun identityReported() {
        val previous = current?.family ?: attempt.value?.family ?: return
        if (connectedFamily() == previous) return
        disconnected()
        attempt.value = null
        state.value = FirmwareOperation.IDLE
    }

    @Synchronized fun disconnected(temporary: Boolean = false) {
        val previous = current
        if (previous != null) recordTransferBytes(previous, previous.session)
        current = null
        previous?.job?.cancel()
        if (previous?.request != null) {
            val allReplied = previous.request?.pending == false &&
                attempt.value?.endpoints?.values?.none { it.phase == FirmwareUpdatePhase.APPLYING } == true
            state.value = if (allReplied) FirmwareOperation.IDLE else FirmwareOperation.INTERRUPTED
            if (temporary) rememberResume(previous)
        }
        if (!temporary) clearResume()
        history.disconnected()
    }

    @Synchronized fun disallowResume() {
        current?.mayResume = false
        clearResume()
    }

    // One controller belongs to one bonded pair. Only a new, ordinary settings connection consumes this intent.
    private fun rememberResume(run: Run) {
        val request = run.request ?: return
        val progress = attempt.value ?: return
        if (!run.mayResume || resumeDevice == null || run.socket.remoteDevice != resumeDevice) return
        if (!request.canReconnect(progress.resumeAttempts)) return
        val now = SystemClock.elapsedRealtime()
        val until = minOf(run.transferUntil, now + RESUME_WINDOW_MS)
        if (now >= until) return
        val waiting = Resume(request, run.image, run.socket, run.transferUntil, until)
        clearResume()
        resume = waiting
        attempt.value = progress.copy(reconnecting = true)
        expiry = CoroutineScope(Dispatchers.Default).launch {
            delay(until - now)
            synchronized(this@FirmwareUpdateController) { if (resume === waiting) clearResume() }
        }
    }

    private fun expireIfDue() {
        if (resume?.let { SystemClock.elapsedRealtime() >= it.until } == true) clearResume()
    }

    private fun clearResume() {
        expiry?.cancel()
        expiry = null
        resume = null
        if (attempt.value?.reconnecting == true) attempt.value = attempt.value?.copy(reconnecting = false)
    }

    private companion object {
        const val RESUME_WINDOW_MS = 5 * 60_000L
        const val TRANSFER_WINDOW_MS = 60 * 60_000L
    }
}
