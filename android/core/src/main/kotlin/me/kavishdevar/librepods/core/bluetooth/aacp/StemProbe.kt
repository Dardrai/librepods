/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.kavishdevar.librepods.core.bluetooth.aacp.StemFeature.DRIVER
import me.kavishdevar.librepods.core.bluetooth.aacp.StemFeature.GENERATE
import me.kavishdevar.librepods.core.bluetooth.aacp.StemFeature.MASK
import me.kavishdevar.librepods.core.bluetooth.aacp.StemFeature.SELECTOR

enum class StemTestState {
    READY, BUSY, CHECKING, ENABLED, RESTORING, COMPLETE, STOPPED, FAILED, UNCONFIRMED, CLOSED;

    val canReadWear: Boolean get() = when (this) {
        READY, BUSY, COMPLETE, STOPPED, FAILED -> true
        else -> false
    }
}

/** One bounded diagnostic attempt per socket. No change to classified gestures or host ownership. */
class StemProbe internal constructor(
    private val scope: CoroutineScope,
    private val monitor: Any,
    private val binding: () -> StemBinding?,
    private val allowed: () -> Boolean,
    private val send: (ByteArray, () -> Boolean) -> Boolean,
    private val idle: () -> Boolean = { true },
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val primaryGeneration: () -> Long = { 0L },
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    private val status = MutableStateFlow(StemTestState.READY)
    val state = status.asStateFlow()
    private val stopRequested = CompletableDeferred<Unit>()
    private var owner: StemBinding? = null
    // Read under the same monitor as acquisition. The catalog can change before the worker wakes.
    internal val gestureOwner: StemBinding?
        get() = if (status.value == StemTestState.ENABLED && !stopRequested.isCompleted) owner else null
    private var waiting: Pending? = null
    private var closed = false
    private var timedOut = false
    private var changed = false
    private val written = mutableSetOf<StemFeature>()

    private class Pending(val feature: StemFeature, val write: Boolean, val deadline: Long) {
        val result = CompletableDeferred<Int?>()
    }

    /** Dispatch to the sensor worker so UI callbacks never wait for the control socket. */
    fun start(expectedPrimary: Long, expectedProvider: Long) {
        if (!status.compareAndSet(StemTestState.READY, StemTestState.CHECKING) &&
            !status.compareAndSet(StemTestState.BUSY, StemTestState.CHECKING)) return
        scope.launch {
            if (idle() && acquire(expectedPrimary, expectedProvider)) runTest()
            else status.compareAndSet(StemTestState.CHECKING, StemTestState.BUSY)
        }
    }

    private fun acquire(expectedPrimary: Long, expectedProvider: Long): Boolean = synchronized(monitor) {
        if (closed || !allowed() || owner != null) return@synchronized false
        if (stopRequested.isCompleted) {
            status.value = StemTestState.STOPPED
            return@synchronized false
        }
        if (primaryGeneration() != expectedPrimary) return@synchronized false
        owner = binding()?.takeIf { it.generation == expectedProvider }
        owner != null
    }

    private suspend fun runTest() {
        val trial = StemTrial(::exchange)
        val enabled = trial.enable()
        val finished = enabled && listen()
        synchronized(monitor) { if (!closed) status.value = StemTestState.RESTORING }
        val restored = trial.restore(written)
        synchronized(monitor) {
            if (!closed) status.value = when {
                changed && (!restored || timedOut) -> StemTestState.UNCONFIRMED
                stopRequested.isCompleted -> StemTestState.STOPPED
                !enabled -> StemTestState.FAILED
                !finished -> StemTestState.STOPPED
                else -> StemTestState.COMPLETE
            }
        }
    }

    private suspend fun listen(): Boolean {
        status.compareAndSet(StemTestState.CHECKING, StemTestState.ENABLED)
        repeat(60) {
            if (stopRequested.isCompleted || !idle()) return false
            if (!synchronized(monitor) { valid() && allowed() }) return false
            pause(250)
        }
        return true
    }

    fun stop() {
        if (state.value in setOf(StemTestState.CHECKING, StemTestState.ENABLED)) stopRequested.complete(Unit)
    }

    internal fun close() = synchronized(monitor) {
        closed = true
        waiting?.result?.complete(null)
        stopRequested.complete(Unit)
        if (state.value != StemTestState.UNCONFIRMED) {
            status.value = if (changed && state.value in activeStates) StemTestState.UNCONFIRMED else StemTestState.CLOSED
        }
    }

    private fun valid() = !closed && owner != null && binding() == owner

    // RTBuddyManager holds monitor while dispatching a frame, after catalog changes.
    internal fun receive(payload: ByteArray) {
        val pending = waiting ?: return
        if (!valid() || clock() >= pending.deadline) {
            timedOut = true
            pending.result.complete(null)
            return
        }
        val reply = StemReply.parse(payload) ?: return
        if (reply.service != pending.feature.service(requireNotNull(owner)) || pending.write != (reply.report == null)) return
        if (reply.status != 0L) pending.result.complete(null)
        else if (pending.write) pending.result.complete(1)
        else pending.feature.read(requireNotNull(reply.report))?.let { pending.result.complete(it) }
    }

    private suspend fun exchange(feature: StemFeature, set: Int?): Int? {
        pause(200)
        val restoring = state.value == StemTestState.RESTORING
        if (!restoring && !idle()) return null
        // A canceled setup step never needs an undo write.
        if (restoring && set != null && feature !in written) return null
        val pending = synchronized(monitor) {
            if (!valid() || !canSend()) return null
            val request = feature.request(requireNotNull(owner), set)
            val item = Pending(feature, set != null, clock() + TIMEOUT_MS)
            waiting = item
            val sent = send(request) {
                val permit = valid() && canSend() && clock() < item.deadline
                if (permit && set != null) {
                    changed = true
                    written.add(feature)
                }
                permit
            }
            if (!sent) item.result.complete(null)
            item
        }
        val result = withTimeoutOrNull(TIMEOUT_MS) { pending.result.await() }
        synchronized(monitor) {
            if (!pending.result.isCompleted) timedOut = true
            waiting = null
        }
        return result
    }

    private fun canSend() = state.value == StemTestState.RESTORING || (allowed() && !stopRequested.isCompleted)

    internal companion object {
        const val TIMEOUT_MS = 1_200L
        private val activeStates = setOf(StemTestState.CHECKING, StemTestState.ENABLED, StemTestState.RESTORING)
        fun envelope(sequence: Int, body: ByteArray): ByteArray {
            require(sequence in 0..127 && body.size <= 32)
            return byteArrayOf(4, 0, 4, 0, 0x17, 0, 0, 0, 0x10, 0, (body.size + 2).toByte(), 0, 8, sequence.toByte()) + body
        }
    }
}

/** A SET can reach the peer even when its reply is lost. Remember the old value before writing. */
internal class StemTrial(private val exchange: suspend (StemFeature, Int?) -> Int?) {
    private val changed = mutableMapOf<StemFeature, Int>()

    suspend fun enable(): Boolean {
        val driver = exchange(DRIVER, null) ?: return false
        val mask = exchange(MASK, null) ?: return false
        val selector = exchange(SELECTOR, null) ?: return false
        if (!change(SELECTOR, selector, 1)) return false
        val generation = exchange(GENERATE, null) ?: return false
        return change(GENERATE, generation, 1) && change(MASK, mask, mask or 0xfd) && change(DRIVER, driver, 1)
    }

    private suspend fun change(feature: StemFeature, before: Int, after: Int): Boolean {
        if (before == after) return true
        changed[feature] = before
        return write(feature, after)
    }

    private suspend fun write(feature: StemFeature, value: Int): Boolean =
        exchange(feature, value) != null && exchange(feature, null) == value

    suspend fun restore(admitted: Set<StemFeature> = changed.keys): Boolean {
        changed.keys.retainAll(admitted)
        var ok = true
        val mask = changed[MASK]
        if (mask != null) ok = write(MASK, 0)
        // D2 addresses the currently selected parameter. Never overwrite another selection.
        changed[GENERATE]?.let {
            if (exchange(SELECTOR, null) != 1 || !write(GENERATE, it)) ok = false
        }
        changed[SELECTOR]?.let { if (!write(SELECTOR, it)) ok = false }
        if (mask != null && mask != 0 && !write(MASK, mask)) ok = false
        changed[DRIVER]?.let { if (!write(DRIVER, it)) ok = false }
        return ok
    }
}
