/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive

/** One viewer. Only the signal mailbox and gate button are touched outside the sensor monitor. */
internal class WearWindow(follow: Boolean) {
    val events = WearEvents(follow)
    var inputs = 0
    var candidates = 0
    var reports = 0
    var reads = 0
    var replies = 0
    private var provider: WearReader? = null
    private var gate: Int? = null
    private var status = WearQuery.READY
    private var deadline = 0L
    private data class Ticket(val primary: Long, val provider: Long)
    @Volatile private var ticket: Ticket? = null

    fun checkGate(primary: Long, generation: Long) {
        ticket = Ticket(primary, generation)
    }

    fun bind(reader: WearReader?) {
        if (provider === reader) return
        provider = reader
        gate = null
        status = WearQuery.READY
        events.cancel()
    }

    fun pending(now: Long): Boolean {
        if (status != WearQuery.READING) return false
        if (now < deadline) return true
        status = WearQuery.NO_REPLY
        return false
    }

    fun takeGate(owner: StemRoute.Primary, reader: WearReader): Boolean {
        val requested = ticket ?: return false
        ticket = null
        return requested.primary == owner.generation && requested.provider == reader.generation
    }

    fun gateRequest(pair: StemBinding, now: Long, allowed: Boolean): ByteArray? {
        gate = null
        status = if (allowed) WearQuery.READING else WearQuery.BUSY
        deadline = now + StemProbe.TIMEOUT_MS
        return if (allowed) StemFeature.DRIVER.request(pair, null) else null
    }

    fun failed() { status = WearQuery.FAILED }

    fun reply(pair: StemBinding, reader: WearReader, bytes: ByteArray, now: Long) {
        if (pending(now)) {
            val reply = StemReply.parse(bytes) ?: return
            if (reply.service != pair.driver) return
            val report = reply.report ?: return
            if (reply.status != 0L) return failed()
            gate = StemFeature.DRIVER.read(report) ?: return
            status = WearQuery.READY
        } else {
            val requested = reader.reading(now)
            reader.reply(bytes, now)
            if (requested && reader.snapshot(now).query == WearQuery.READY) replies++
        }
    }

    fun snapshot(owner: StemRoute.Primary, sample: StemTelemetry, now: Long): WearLive {
        pending(now)
        return events.snapshot(owner).copy(serviceCount = sample.serviceCount, wear = sample.wear,
            gate = gate, gateQuery = status, inputs = inputs, candidates = candidates, reports = reports,
            reads = reads, replies = replies)
    }
}

/** No timer issues requests. Only an explicit gate check or a fresh ordinary wear event can do so. */
internal class WearMonitor(
    private val lock: Any,
    private val route: StemRoute,
    private val now: () -> Long,
    private val idle: () -> Boolean,
    private val allowed: (StemRoute.Primary) -> Boolean,
    private val write: (ByteArray, () -> Boolean) -> Boolean,
) {
    private val stems = route.stems

    fun observe(follow: Boolean, read: () -> StemTelemetry?, refresh: () -> Unit): Flow<WearLive> = flow {
        val window = WearWindow(follow)
        synchronized(lock) {
            if (stems.window != null) return@flow
            stems.subscribe()
            stems.window = window
            window.bind(stems.wear)
        }
        try {
            while (true) {
                val value = synchronized(lock) {
                    val sample = read() ?: return@synchronized null
                    window.bind(stems.wear)
                    window.snapshot(route.catalogPrimary, sample, now())
                } ?: break
                emit(value)
                process(window)
                refresh()
                delay(100)
            }
            emit(WearLive())
        } finally {
            synchronized(lock) {
                stems.window = null
                stems.unsubscribe()
            }
        }
    }.distinctUntilChanged().flowOn(Dispatchers.IO)

    private fun due(window: WearWindow, owner: StemRoute.Primary): Pair<WearReader, Boolean>? {
        if (owner.role == null || route.catalogPrimary !== owner) return null
        val reader = stems.wear ?: return null
        val time = now()
        if (window.pending(time) || reader.reading(time)) return null
        val gate = window.takeGate(owner, reader)
        if (!gate && !window.events.takeDue(owner, time)) return null
        return reader to gate
    }

    private suspend fun process(window: WearWindow) {
        val owner = route.primary
        val context = currentCoroutineContext()
        val (reader, gate) = synchronized(lock) { due(window, owner) } ?: return
        // Query Android audio only when something is due, without holding the sensor or socket lock.
        val quiet = idle()
        synchronized(lock) {
            fun current() = context.isActive && route.primary === owner && stems.wear === reader
            if (!current()) return
            val ok = quiet && allowed(owner)
            if (gate) checkGate(window, ok) { current() && allowed(owner) }
            else readState(window, reader, ok) { current() && allowed(owner) }
        }
    }

    private fun checkGate(window: WearWindow, ok: Boolean, current: () -> Boolean) {
        val pair = stems.binding ?: return
        val body = window.gateRequest(pair, now(), ok) ?: return
        if (!write(body) { current() && window.pending(now()) }) window.failed()
    }

    private fun readState(window: WearWindow, reader: WearReader, ok: Boolean, current: () -> Boolean) {
        val body = reader.request(now(), ok, follow = true) ?: return
        if (write(body) { current() && reader.reading(now()) }) window.reads++
        else reader.failed()
    }
}
