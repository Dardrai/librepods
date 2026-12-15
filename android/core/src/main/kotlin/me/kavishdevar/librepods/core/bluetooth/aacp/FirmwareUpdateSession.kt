/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import me.kavishdevar.librepods.core.bluetooth.aacp.types.MessageOpcode
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareUpdateWire.challengeHeader
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareUpdateWire.displayVersion
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareUpdateWire.header
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareUpdateWire.intBytes
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareUpdateWire.modelFromReply
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareUpdateWire.modelRequest
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareUpdateWire.rangeStatus
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareUpdateWire.rest
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareUpdateWire.u16
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareUpdateWire.words
import me.kavishdevar.librepods.core.data.apple.BatteryHealthReading
import me.kavishdevar.librepods.core.devices.FirmwareFamily
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

enum class FirmwareUpdatePhase {
    DISCOVERED, UP_TO_DATE, OFFERED, TRANSFERRING, PERSONALIZING, APPLYING, ACCEPTED, DEFERRED, DECLINED, FAILED,
    INTERRUPTED
}

data class FirmwareEndpointUpdate(
    val endpointId: Int, val model: String, val active: String?, val staged: String?,
    val phase: FirmwareUpdatePhase, val flags: Int? = null, val firmwareDataSent: Boolean = false,
    val finishedForThisAttempt: Boolean = false,
    val firmwareOfferAcknowledged: Boolean = false, val firmwareRangeSent: Boolean = false,
)

data class FirmwareEndpointIdentity(val endpointId: Int, val model: String, val protocolVersion: Int, val supportsUpdate: Boolean)

internal data class FirmwareProtocolReply(val status: Int, val version: Int, val extension: Int?) {
    val supportsUpdate: Boolean get() = status == 0 && when (version) {
        5 -> extension == null
        6 -> extension == null || extension == 0
        else -> false
    }

    companion object {
        // Standard discovery has two words. Tahoe's v6 response appends a zero word.
        fun parse(body: ByteBuffer): FirmwareProtocolReply? {
            if (body.remaining() != 4 && body.remaining() != 6) return null
            fun word() = body.short.toInt() and 0xffff
            return FirmwareProtocolReply(word(), word(), if (body.hasRemaining()) word() else null)
        }
    }
}

/** One bonded AACP connection; downstream IDs and their sequence numbers live only as long as that link. */
class FirmwareUpdateSession(
    private var asset: FirmwareOffer?,
    private val readRange: (Long, Int) -> ByteArray?,
    private val onEndpoint: (FirmwareEndpointUpdate) -> Unit,
    private val write: (ByteArray) -> Boolean,
    private val personalize: (ByteArray, Int, (ByteArray?) -> Unit) -> Unit = { _, _, done -> done(null) },
    private val onIdentity: (FirmwareEndpointIdentity) -> Unit = {},
    private val onRootReset: () -> Unit = {},
    private var caseOnly: Boolean = false,
    completedModels: Set<String> = emptySet(),
    private val onCaseRouteEnded: () -> Unit = {},
    private val scheduleReadRetry: (() -> Unit) -> Unit = {},
    private val onBatteryHealth: ((BatteryHealthReading) -> Unit)? = null,
    private val shouldExpirePassiveMtic: () -> Boolean = { true },
    private val diagnosticsCapture: () -> Long? = { null },
    private val onMticDiagnostics: ((MticDiagnosticAsset) -> Unit)? = null,
    private val diagnosticsClock: () -> Long = System::currentTimeMillis,
    val family: FirmwareFamily = asset?.family ?: FirmwareFamily.PRO_3,
) {
    private val peers = mutableMapOf<Int, FirmwareUpdatePeer>()
    private val finishedModels = completedModels.toMutableSet()
    // Keep only route numbers when promoting this same socket from discovery to an explicit install.
    private val routesToProbe = mutableSetOf<Int>()
    private var priorRootModel: String? = null
    private var started = false
    private var caseRouteRecoveries = 0
    private var closed = false
    private val discovering get() = started && !closed && asset == null
    private val diagnosticSessionId = UUID.randomUUID().toString()
    private var diagnosticSequence = 0L
    private var diagnosticRouteGeneration = 0L

    val transferPending: Boolean
        @Synchronized get() = started && !closed && peers.values.any { it.phase == null || it.phase in transferring }

    val allEndpointsFinished: Boolean
        @Synchronized get() = if (caseOnly) {
            family.caseModel in finishedModels && peers.values.none { it.model == family.caseModel && it.phase in transferring }
        } else {
            finishedModels.containsAll(family.components) && !transferPending
        }

    @Volatile var lastActivitySerial = 0L
        private set
    // Firmware asset ranges served on this link, including any repeated requests.
    @Volatile var firmwareBytesSent = 0L
        private set
    @Volatile var transportFailed = false
        private set

    private fun accepts(offer: FirmwareOffer?, caseOnly: Boolean, completed: Set<String>): Boolean {
        if (caseOnly && offer?.hasCaseImages == false) return false
        if (offer != null && offer.family != family) return false
        return family.components.containsAll(completed)
    }

    @Synchronized fun start(): Boolean {
        if (closed || started || !accepts(asset, caseOnly, finishedModels)) return false
        started = true
        startPeer(0)
        return !closed
    }

    @Synchronized fun prepareTransfer(offer: FirmwareOffer, caseOnly: Boolean = false,
        completedModels: Set<String> = emptySet()): Boolean {
        if (!discovering || !accepts(offer, caseOnly, completedModels)) return false
        val knownRoot = peers.getValue(0).model
        if (knownRoot != null && knownRoot !in family.budModels) return false
        asset = offer
        this.caseOnly = caseOnly
        finishedModels.clear()
        finishedModels.addAll(completedModels)
        priorRootModel = knownRoot
        if (peers.values.any { it.mtic != null }) {
            // A sleeping device may announce only once. Keep its negotiated channel, then recheck identities.
            val negotiated = peers.values.filter { it.protocolVersion != 0 }
            for (peer in negotiated) {
                peer.model = null
                peer.active = null
                peer.staged = null
                peer.activeReported = false
                peer.phase = null
                armReadRetry(peer)
            }
            for (peer in negotiated) send(peer, 0xffff, modelRequest)
            return !closed
        }
        routesToProbe.addAll(peers.keys.filter { it != 0 })
        peers.clear()
        startPeer(0)
        return !closed
    }

    /** A role indication belongs to the current socket. The replacement root may reuse every route ID. */
    @Synchronized fun primaryChanged() {
        if (!started || closed) return
        val root = peers.getValue(0)
        if (root.syncReceived || peers.size > 1 || routesToProbe.isNotEmpty()) resetRoot()
    }

    private fun resetRoot() {
        for (old in peers.values.toList()) retire(old)
        diagnosticRouteGeneration++
        peers.clear()
        routesToProbe.clear()
        priorRootModel = null
        lastActivitySerial++
        onRootReset()
        startPeer(0)
    }

    private fun startPeer(id: Int) {
        if (closed) return
        val peer = FirmwareUpdatePeer(id)
        peers[id] = peer
        armReadRetry(peer)
        sendSync(peer)
        if (id == 0) requestCaseInfo()
    }

    private fun requestCaseInfo() {
        // Only Pro 3 has a verified supplementary case record. UARP discovers the case independently.
        if (!closed && family == FirmwareFamily.PRO_3) write(byteArrayOf(4, 0, 4, 0, MessageOpcode.CASE_INFO_REQUEST.value, 0))
    }

    private fun retire(peer: FirmwareUpdatePeer) {
        peer.mtic?.discardDiagnostics()
        if (peer.phase in transferring) publish(peer, FirmwareUpdatePhase.INTERRUPTED, finished = false)
    }

    private fun retireDownstream(peer: FirmwareUpdatePeer) {
        retire(peer)
        if (peer.model == family.caseModel) onCaseRouteEnded()
    }

    @Synchronized fun close() {
        if (closed) return
        closed = true
        peers.values.forEach(::retire)
        peers.clear()
    }

    /** Keep known downstream routes alive. Some cases announce their route only once per connection. */
    @Synchronized fun refreshVersions(authorize: () -> Boolean): Boolean {
        if (!discovering || !authorize()) return false
        for (peer in peers.values.toList()) {
            if (closed) break
            peer.active = null
            peer.staged = null
            peer.activeReported = false
            peer.phase = null
            armReadRetry(peer)
            requestOutstandingRead(peer)
        }
        requestCaseInfo()
        return !closed
    }

    private fun armReadRetry(peer: FirmwareUpdatePeer, retries: Int = if (asset != null && peer.id != 0) 3 else 1) {
        val generation = ++peer.readGeneration
        scheduleReadRetry {
            synchronized(this) {
                if (!closed && peers[peer.id] === peer && peer.readGeneration == generation) {
                    peer.readGeneration++
                    requestOutstandingRead(peer)
                    if (retries > 1 && !peer.syncReceived) armReadRetry(peer, retries - 1)
                }
            }
        }
    }

    private fun requestOutstandingRead(peer: FirmwareUpdatePeer) {
        if (peer.phase != null) return
        when {
            !peer.syncReceived -> sendSync(peer)
            peer.protocolVersion == 0 -> send(peer, 1, words(CONTROLLER_VERSION))
            peer.model == null -> send(peer, 0xffff, modelRequest)
            else -> requestMissingVersions(peer)
        }
    }

    private fun sendSync(peer: FirmwareUpdatePeer) {
        peer.outstandingSyncs++
        send(peer, 0)
    }

    @Synchronized fun feed(packet: ByteArray) {
        if (closed || !started) return
        if (packet.size < 14 || !validAacpMessage(packet) || packet[4].toInt() != 0x4f) return
        val size = (packet[6].toInt() and 255) or ((packet[7].toInt() and 255) shl 8)
        if (size != packet.size - 8) return
        val data = ByteBuffer.wrap(packet, 8, size)
        val type = header(data) ?: return
        val root = peers.getValue(0)
        when (type) {
            0x17, 0x19 -> reachability(root, type, data)
            0x1b -> downstream(root, data)
            else -> handle(root, type, data)
        }
    }

    private fun reachability(root: FirmwareUpdatePeer, type: Int, data: ByteBuffer) {
        if (data.remaining() != 2) return
        val id = data.u16()
        if (id !in 1..65534) return
        routesToProbe.remove(id)
        if (type == 0x19) {
            peers.remove(id)?.let {
                lastActivitySerial++
                retireDownstream(it)
            }
            send(root, 0x1a, words(0, id))
        } else if (id !in peers && peers.size >= 3) {
            send(root, 0x18, words(0x0b, id))
        } else {
            send(root, 0x18, words(0, id))
            if (closed) return
            val known = peers[id]
            if (known == null) {
                lastActivitySerial++
                startPeer(id)
            } else checkReannouncedCase(known)
        }
    }

    private fun canRecoverCase(peer: FirmwareUpdatePeer): Boolean {
        if (asset == null || peer.model != family.caseModel || family.caseModel in finishedModels) return false
        if (peer.firmwareDataSent || peer.firmwareProcessed) return false
        if (peer.paused || caseRouteRecoveries >= MAX_CASE_ROUTE_RECOVERIES) return false
        return peer.phase == null || peer.phase in recoverablePhases
    }

    private fun checkReannouncedCase(peer: FirmwareUpdatePeer) {
        if (peer.caseRouteCheckPending || !canRecoverCase(peer)) return
        val before = peer.progressSerial
        peer.caseRouteCheckPending = true
        lastActivitySerial++
        scheduleReadRetry {
            synchronized(this) {
                peer.caseRouteCheckPending = false
                if (peers[peer.id] === peer && before == peer.progressSerial && canRecoverCase(peer)) {
                    caseRouteRecoveries++
                    retireDownstream(peer)
                    startPeer(peer.id)
                }
            }
        }
    }

    private fun noteProgress(peer: FirmwareUpdatePeer) {
        peer.progressSerial++
        lastActivitySerial++
    }

    private fun downstream(root: FirmwareUpdatePeer, data: ByteBuffer) {
        if (data.remaining() < 8) return
        val id = data.u16()
        val type = header(data) ?: return
        val peer = peers[id]?.takeIf { id != 0 }
        // The parent link governs relay acknowledgements. From v5 the inner message suffices.
        if (root.protocolVersion < 5) send(root, 0x1c, words(if (peer == null) 0x0c else 0, id))
        if (peer != null && !closed) handle(peer, type, data)
    }

    private fun handle(peer: FirmwareUpdatePeer, type: Int, data: ByteBuffer) {
        when (type) {
            0, 2 -> negotiate(peer, type, data)
            0xffff -> readModel(peer, data)
            4 -> readVersion(peer, data)
            5 -> incomingAsset(peer, data)
            6 -> serveRange(peer, data)
            7 -> if (!receiveMticRange(peer, data)) receiveChallengeRange(peer, data)
            0x0d -> acknowledgeFirmwareOffer(peer, data)
            8 -> transferNotice(peer, data)
            9 -> processed(peer, data)
            0x0b -> applyResult(peer, data)
            0x0c -> if (data.remaining() == 2 && peer.mtic?.id == data.u16()) {
                val mtic = requireNotNull(peer.mtic)
                mtic.discardDiagnostics()
                peer.mtic = null
                if (mtic.acknowledged) send(peer, 0x10, words(mtic.id))
            }
            0x0f -> finishMtic(peer, data)
        }
    }

    private fun acknowledgeFirmwareOffer(peer: FirmwareUpdatePeer, data: ByteBuffer) {
        if (peer.firmwareOfferAcknowledged || peer.phase !in serving || peer.firmwareId == 0) return
        if (data.remaining() != 30 || !data.rest().contentEquals(asset?.body(peer.firmwareId))) return
        peer.firmwareOfferAcknowledged = true
        publish(peer, requireNotNull(peer.phase))
    }

    private fun negotiate(peer: FirmwareUpdatePeer, type: Int, data: ByteBuffer) {
        if (type == 0) {
            if (data.hasRemaining()) return
            if (peer.syncReceived && (peer.outstandingSyncs == 0 || peer.protocolVersion != 0)) {
                if (peer.id == 0) {
                    resetRoot()
                } else {
                    retireDownstream(peer)
                    startPeer(peer.id)
                }
            } else {
                if (peer.outstandingSyncs > 0) peer.outstandingSyncs--
                peer.syncReceived = true
                send(peer, 1, words(CONTROLLER_VERSION))
            }
            return
        }
        if (!peer.syncReceived || peer.protocolVersion != 0 || peer.phase != null) return
        val reply = FirmwareProtocolReply.parse(data) ?: return
        if (reply.status != 0 || reply.version == 0) {
            peer.phase = FirmwareUpdatePhase.DECLINED
            return
        }
        peer.protocolVersion = minOf(reply.version, CONTROLLER_VERSION)
        peer.transferProtocol = reply.supportsUpdate
        send(peer, 0xffff, modelRequest)
    }

    private fun supportsModel(id: Int, model: String?) =
        if (id == 0) model in family.budModels else model in family.components

    private fun readModel(peer: FirmwareUpdatePeer, data: ByteBuffer) {
        if (peer.protocolVersion == 0 || peer.model != null || peer.phase != null) return
        val model = modelFromReply(data) ?: return
        if (mticRootChanged(peer, model)) {
            resetRoot()
            return
        }
        val supportedModel = supportsModel(peer.id, model)
        peer.model = model
        if (!canReadMticFrom(peer)) peer.mtic = null
        onIdentity(FirmwareEndpointIdentity(peer.id, model, peer.protocolVersion, supportedModel && peer.transferProtocol))
        if (!supportedModel) {
            peer.phase = FirmwareUpdatePhase.DECLINED
            // These two standard reads also identify the installed versions in a diagnostic trace.
            if (asset != null) return
        }
        noteProgress(peer)
        if (peer.id == 0) rootIdentified() else startMtic(peer)
        requestMissingVersions(peer)
    }

    private fun rootIdentified() {
        for (peer in peers.values.toList()) {
            if (asset == null) offerIfReady(peer)
            startMtic(peer)
        }
    }

    private fun mticRootChanged(peer: FirmwareUpdatePeer, model: String): Boolean {
        val previous = priorRootModel ?: return false
        return peer.id == 0 && previous != model && peers.values.any { it.mtic != null }
    }

    private fun requestMissingVersions(peer: FirmwareUpdatePeer) {
        if (peer.active == null) send(peer, 3, intBytes(5))
        if (peer.staged == null) send(peer, 3, intBytes(6))
    }

    private fun transferNotice(peer: FirmwareUpdatePeer, data: ByteBuffer) {
        if (data.remaining() != 2) return
        val flags = data.u16()
        if (flags !in 1..2) return
        val paused = flags == 1
        if (peer.paused != paused) noteProgress(peer)
        peer.paused = paused
        send(peer, 0x0e, words(flags))
        if (!peer.paused) {
            peer.mtic?.let { requestMticRange(peer, it) }
            peer.challenge?.let { requestRange(peer, it) }
        }
    }

    private fun applyResult(peer: FirmwareUpdatePeer, data: ByteBuffer) {
        if (peer.phase != FirmwareUpdatePhase.APPLYING || data.remaining() != 4) return
        val status = data.u16()
        val disposition = data.u16()
        val phase = when {
            status != 0 -> FirmwareUpdatePhase.FAILED
            disposition == 1 -> FirmwareUpdatePhase.ACCEPTED
            disposition == 3 || disposition == 6 -> FirmwareUpdatePhase.DEFERRED
            else -> FirmwareUpdatePhase.FAILED
        }
        publish(peer, phase, if (status == 0) disposition else status)
    }

    private fun readVersion(peer: FirmwareUpdatePeer, data: ByteBuffer) {
        if (peer.model == null || peer.phase != null) return
        if (data.remaining() != 26 || data.u16() != 0) return
        val property = data.int
        if (data.int != 16) return
        val version = List(4) { data.uint32() }
        when (property) {
            5 -> peer.active = version
            6 -> peer.staged = version
            else -> return
        }
        noteProgress(peer)
        // A downstream can negotiate early. Wait for the primary to identify its family.
        peers.values.toList().forEach(::offerIfReady)
        if (peer.id == 0 && peer.hasVersions) probeKnownRoutes(peer)
    }

    private fun probeKnownRoutes(root: FirmwareUpdatePeer) {
        val hints = routesToProbe.toList()
        routesToProbe.clear()
        if (priorRootModel == null || priorRootModel == root.model) {
            for (id in hints) if (id !in peers && peers.size < 3) startPeer(id)
        }
        priorRootModel = null
    }

    private fun offerIfReady(peer: FirmwareUpdatePeer) {
        if (closed) return
        val root = peers.getValue(0)
        if (peer.phase != null || root.model !in family.budModels || !supportsModel(peer.id, peer.model)) return
        val active = peer.active ?: return
        if (asset == null) {
            publishReadback(peer, active)
            return
        }
        if (!root.hasVersions) return
        val staged = peer.staged ?: return
        publish(peer, FirmwareUpdatePhase.DISCOVERED)
        if (!shouldOffer(peer, active)) return
        val phase = peer.installationPhase(root, requireNotNull(asset), active, staged)
        if (phase == FirmwareUpdatePhase.OFFERED) peer.firmwareId = newId()
        publish(peer, phase)
        if (phase == FirmwareUpdatePhase.OFFERED) send(peer, 5, requireNotNull(asset).body(peer.firmwareId))
        if (phase == FirmwareUpdatePhase.APPLYING) send(peer, 0x0a)
    }

    private fun publishReadback(peer: FirmwareUpdatePeer, active: List<Long>) {
        if (peer.staged != null) {
            publish(peer, FirmwareUpdatePhase.DISCOVERED)
        } else if (!peer.activeReported) {
            peer.activeReported = true
            onEndpoint(FirmwareEndpointUpdate(peer.id, requireNotNull(peer.model), active.displayVersion(), null,
                FirmwareUpdatePhase.DISCOVERED))
        }
    }

    private fun shouldOffer(peer: FirmwareUpdatePeer, active: List<Long>): Boolean {
        val offer = asset ?: return false
        if (caseOnly && peer.model != family.caseModel) return false
        if (peer.model in finishedModels && active != offer.version) return false
        return peers.values.none { it !== peer && it.model == peer.model && it.phase in transferring }
    }

    private fun serveRange(peer: FirmwareUpdatePeer, data: ByteBuffer) {
        if (data.remaining() != 8 || peer.phase !in serving) return
        val request = data.duplicate()
        val id = data.u16()
        val offset = data.uint32()
        val requested = data.u16()
        val isFirmware = id == peer.firmwareId
        val ticket = peer.ticket?.takeIf { id == peer.ticketId }
        val size = if (isFirmware) asset?.size else ticket?.size?.toLong()
        val status = rangeStatus(size, offset, requested)
        if (status != 0 || size == null) {
            sendRange(peer, request, status, byteArrayOf())
            return
        }
        // Keep downstream cases within the smaller payload limit observed on Pro 3.
        val maximum = if (peer.model == family.caseModel) 206L else 971L
        val count = minOf(requested.toLong(), size - offset, maximum).toInt()
        val bytes = ticket?.copyOfRange(offset.toInt(), offset.toInt() + count) ?: readRange(offset, count)
        if (bytes == null || bytes.size != count) {
            sendRange(peer, request, 0x0b, byteArrayOf())
            if (!closed) fail(peer)
            return
        }
        noteProgress(peer)
        sendRange(peer, request, 0, bytes)
        if (!closed && isFirmware) {
            firmwareBytesSent += count
            firmwareRangeSent(peer, offset, count)
        } else if (!closed && ticket != null && offset + count > requireNotNull(peer.challenge).bytes.size) {
            // The personalized response begins with an echo of the case's own challenge.
            peer.ticketDataSent = true
        }
    }

    private fun firmwareRangeSent(peer: FirmwareUpdatePeer, offset: Long, count: Int) {
        if (!peer.recordRange(requireNotNull(asset), offset, count)) return
        val phase = requireNotNull(peer.phase)
        publish(peer, if (phase == FirmwareUpdatePhase.OFFERED) FirmwareUpdatePhase.TRANSFERRING else phase)
    }

    private fun sendRange(peer: FirmwareUpdatePeer, request: ByteBuffer, status: Int, bytes: ByteArray) {
        val response = ByteBuffer.allocate(12 + bytes.size).putShort(status.toShort())
            .put(request).putShort(bytes.size.toShort()).put(bytes).array()
        send(peer, 7, response)
    }

    private fun processed(peer: FirmwareUpdatePeer, data: ByteBuffer) {
        if (data.remaining() != 4) return
        val body = data.rest()
        val fields = ByteBuffer.wrap(body)
        val id = fields.u16()
        val flags = fields.u16()
        if (id == 0 || (id != peer.firmwareId && id != peer.ticketId)) return
        send(peer, 0x0f, body)
        if (closed || peer.phase !in serving) return
        if (flags != 1) {
            if (id == peer.ticketId) fail(peer)
            else publish(peer, FirmwareUpdatePhase.DECLINED, flags)
        } else {
            assetProcessed(peer, id)
        }
    }

    private fun assetProcessed(peer: FirmwareUpdatePeer, id: Int) {
        if (id == peer.firmwareId) {
            if (!peer.firmwareDataSent) return
            peer.firmwareProcessed = true
        } else {
            if (peer.ticket == null || !peer.ticketDataSent) return
            peer.ticket = null
            peer.challenge = null
            if (!peer.firmwareProcessed) publish(peer, FirmwareUpdatePhase.TRANSFERRING)
        }
        if (peer.firmwareProcessed && peer.challenge == null) {
            publish(peer, FirmwareUpdatePhase.APPLYING)
            send(peer, 0x0a)
        }
    }

    private fun incomingAsset(peer: FirmwareUpdatePeer, data: ByteBuffer) {
        if (data.remaining() != 30) return
        val body = data.rest()
        if (ByteBuffer.wrap(body).int == CaseMtic.TAG) {
            if (family == FirmwareFamily.PRO_3) incomingMtic(peer, body)
            return
        }
        if (family.requiresCaseSigning && peer.model == family.caseModel && peer.phase in serving)
            incomingChallenge(peer, body)
    }

    private fun incomingChallenge(peer: FirmwareUpdatePeer, body: ByteArray) {
        val incoming = challengeHeader(body) ?: return
        val (id, size) = incoming
        if (peer.mtic?.id == id) return
        if (peer.challenge?.let { it.id != id || it.bytes.size != size } == true) return
        send(peer, 0x0d, body)
        if (closed || peer.challenge != null) return
        if (peer.ticketId != 0) {
            // Only one personalized payload is expected per case.
            send(peer, 9, words(id, 2))
            fail(peer)
            return
        }
        val challenge = FirmwareSigningChallenge(id, size)
        peer.challenge = challenge
        publish(peer, FirmwareUpdatePhase.PERSONALIZING)
        requestRange(peer, challenge)
    }

    private fun incomingMtic(peer: FirmwareUpdatePeer, body: ByteArray) {
        if (!peer.transferProtocol || (peer.id == 0 && !hasBudMticConsumer(peer))) return
        if (peer.model != null && !canReadMticFrom(peer)) return
        val mtic = peer.mtic
        if (mtic == null) {
            val context = if (onMticDiagnostics != null) diagnosticsCapture()?.let { token ->
                MticCaptureContext(token, diagnosticSessionId, ++diagnosticSequence, diagnosticRouteGeneration, diagnosticsClock())
            } else null
            val incoming = CaseMtic.from(body, readBatteryHealth = onBatteryHealth != null, diagnosticContext = context) ?: return
            if (peer.challenge?.id == incoming.id) return
            peer.mtic = incoming
        } else if (!mtic.announcement.contentEquals(body)) return
        startMtic(peer, repeatOffer = true)
    }

    private fun canReadMticFrom(peer: FirmwareUpdatePeer): Boolean =
        (peer.id != 0 && peer.model == family.caseModel) || (hasBudMticConsumer(peer) && peer.model in firmwareBudModels)

    private fun hasBudMticConsumer(peer: FirmwareUpdatePeer): Boolean = onBatteryHealth != null ||
        (onMticDiagnostics != null && (peer.mtic?.diagnosticToken != null || diagnosticsCapture() != null))

    private fun finishMtic(peer: FirmwareUpdatePeer, data: ByteBuffer) {
        val mtic = peer.mtic ?: return
        if (data.remaining() != 4 || mtic.result == 0) return
        if (data.u16() != mtic.id || data.u16() != mtic.result) return
        peer.mtic = null
        noteProgress(peer)
        // Some cases leave version reads unanswered while sending MTIC.
        if (mtic.result == 1) requestMissingVersions(peer)
    }

    private fun startMtic(peer: FirmwareUpdatePeer, repeatOffer: Boolean = false) {
        val mtic = peer.mtic ?: return
        val root = peers[0] ?: return
        if (!canReadMticFrom(peer) || !hasMticTransferConsumer(mtic)) return
        if (root.model !in firmwareBudModels || !root.transferProtocol) return
        val firstAcknowledgement = !mtic.acknowledged
        if (!mtic.acknowledged || repeatOffer) {
            mtic.acknowledged = true
            send(peer, 0x0d, mtic.announcement)
            if (mtic.result != 0) send(peer, 9, words(mtic.id, mtic.result))
        }
        requestMticRange(peer, mtic)
        if (!closed && firstAcknowledgement && asset == null) watchPassiveMtic(peer, mtic)
    }

    private fun hasMticTransferConsumer(mtic: CaseMtic): Boolean =
        asset != null || onBatteryHealth != null || mtic.diagnosticToken != null

    private fun watchPassiveMtic(peer: FirmwareUpdatePeer, mtic: CaseMtic) {
        val before = peer.mticProgress
        scheduleReadRetry {
            synchronized(this) {
                if (closed || asset != null || peers[peer.id] !== peer || peer.mtic !== mtic ||
                    !shouldExpirePassiveMtic()) return@synchronized
                if (peer.mticProgress != before) {
                    watchPassiveMtic(peer, mtic)
                } else {
                    peer.mtic = null
                    mtic.discardDiagnostics()
                    if (mtic.result == 0) send(peer, 9, words(mtic.id, 2))
                }
            }
        }
    }

    private fun requestMticRange(peer: FirmwareUpdatePeer, mtic: CaseMtic) {
        if (closed || peer.paused) return
        if (!mtic.acknowledged || mtic.result != 0 || mtic.awaiting) return
        mtic.awaiting = true
        send(peer, 6, ByteBuffer.allocate(8).putShort(mtic.id.toShort()).putInt(mtic.offset)
            .putShort(mtic.requested.toShort()).array())
    }

    private fun receiveMticRange(peer: FirmwareUpdatePeer, data: ByteBuffer): Boolean {
        val mtic = peer.mtic ?: return false
        if (data.remaining() < 12 || (data.getShort(data.position() + 2).toInt() and 0xffff) != mtic.id) return false
        val status = data.u16()
        data.short // Asset ID already matched.
        val offset = data.uint32()
        val requested = data.u16()
        val count = data.u16()
        if (!mtic.awaiting || offset != mtic.offset.toLong() || requested != mtic.requested) return true
        mtic.awaiting = false
        if (mtic.diagnosticToken != diagnosticsCapture()) mtic.discardDiagnostics()
        if (status != 0 || count != data.remaining() || count !in 1..requested) mtic.reject() else mtic.consume(data)
        noteProgress(peer)
        peer.mticProgress++
        if (mtic.result == 0) {
            requestMticRange(peer, mtic)
        } else {
            send(peer, 9, words(mtic.id, mtic.result))
            if (!closed && mtic.result == 1) {
                for (reading in mtic.batteryHealth) {
                    val matchingModel = reading.model == peer.model ||
                        (reading.model in firmwareBudModels && peer.model in firmwareBudModels)
                    if (matchingModel) onBatteryHealth?.invoke(reading)
                }
                if (!closed && peers[peer.id] === peer) {
                    mtic.takeDiagnostics(peer.id, peer.model, peer.active?.displayVersion(), peer.protocolVersion,
                        diagnosticsClock())?.let { onMticDiagnostics?.invoke(it) }
                }
            }
        }
        return true
    }

    private fun requestRange(peer: FirmwareUpdatePeer, challenge: FirmwareSigningChallenge) {
        if (!peer.paused) challenge.nextRequest()?.let { send(peer, 6, it) }
    }

    private fun receiveChallengeRange(peer: FirmwareUpdatePeer, data: ByteBuffer) {
        val challenge = peer.challenge ?: return
        if (peer.phase != FirmwareUpdatePhase.PERSONALIZING) return
        when (challenge.receive(data)) {
            FirmwareSigningChallenge.Reply.IGNORED -> return
            FirmwareSigningChallenge.Reply.INVALID -> return fail(peer)
            FirmwareSigningChallenge.Reply.RECEIVED -> noteProgress(peer)
        }
        if (!challenge.complete) {
            requestRange(peer, challenge)
        } else {
            send(peer, 9, words(challenge.id, 1))
            if (!closed) personalize(challenge.bytes, peer.firmwareId) { signed -> ticketReady(peer, challenge, signed) }
        }
    }

    @Synchronized internal fun isAwaitingSigning(assetId: Int): Boolean = !closed &&
        peers.values.any { it.firmwareId == assetId && it.phase == FirmwareUpdatePhase.PERSONALIZING && it.ticketId == 0 }

    @Synchronized private fun ticketReady(peer: FirmwareUpdatePeer, challenge: FirmwareSigningChallenge, signed: ByteArray?) {
        if (closed || peers[peer.id] !== peer || peer.challenge !== challenge) return
        if (peer.phase != FirmwareUpdatePhase.PERSONALIZING || peer.ticketId != 0) return
        if (signed == null || signed.size !in 44..65536) {
            fail(peer)
            return
        }
        peer.ticketId = newId()
        peer.ticket = signed
        val body = ByteBuffer.allocate(30).putInt(IM4M).putShort(2).putShort(peer.ticketId.toShort())
            .putLong(0).putLong(0).putInt(signed.size).putShort(1).array()
        send(peer, 5, body)
    }

    private fun fail(peer: FirmwareUpdatePeer) {
        publish(peer, FirmwareUpdatePhase.FAILED)
        if (peer.ticketId != 0) send(peer, 0x0c, words(peer.ticketId))
        if (peer.firmwareId != 0) send(peer, 0x0c, words(peer.firmwareId))
    }

    private fun publish(peer: FirmwareUpdatePeer, phase: FirmwareUpdatePhase, flags: Int? = null,
        finished: Boolean = phase != FirmwareUpdatePhase.DISCOVERED && phase !in transferring) {
        val model = peer.model ?: return
        peer.phase = phase
        noteProgress(peer)
        // Once Apply is sent, loss of its reply must not send it again on a different route.
        val finishedForThisAttempt = finished || phase == FirmwareUpdatePhase.APPLYING
        if (finishedForThisAttempt) finishedModels.add(model)
        onEndpoint(FirmwareEndpointUpdate(peer.id, model, peer.active?.displayVersion(), peer.staged?.displayVersion(),
            phase, flags, peer.firmwareDataSent, finishedForThisAttempt, peer.firmwareOfferAcknowledged, peer.firmwareRangeSent))
    }

    private fun send(peer: FirmwareUpdatePeer, type: Int, body: ByteArray = byteArrayOf()) {
        if (closed) return
        var message = peer.message(type, body)
        if (peer.id != 0) message = peers.getValue(0).message(0x1b, words(peer.id) + message)
        val frame = byteArrayOf(4, 0, 4, 0, 0x4f, 0, message.size.toByte(), (message.size ushr 8).toByte()) + message
        if (!write(frame)) {
            transportFailed = true
            close()
        }
    }

    companion object {
        private const val CONTROLLER_VERSION = 7
        private const val MAX_CASE_ROUTE_RECOVERIES = 2
        private const val IM4M = 0x494d344d
        private val serving = setOf(FirmwareUpdatePhase.OFFERED, FirmwareUpdatePhase.TRANSFERRING, FirmwareUpdatePhase.PERSONALIZING)
        private val recoverablePhases = setOf(FirmwareUpdatePhase.OFFERED, FirmwareUpdatePhase.TRANSFERRING)
        private val transferring = serving + FirmwareUpdatePhase.APPLYING
        private val ids = AtomicInteger()
        private fun newId() = ids.updateAndGet { it % 65534 + 1 }
    }
}
