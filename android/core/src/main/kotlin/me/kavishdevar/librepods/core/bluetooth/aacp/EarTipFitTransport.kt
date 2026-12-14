/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull

/** One direct AACP setup transaction. Writes use the socket lock, never this monitor. */
internal class EarTipFitTransport<T : Any>(
    private val current: () -> T?,
    private val write: (T, ByteArray, () -> Unit) -> Boolean,
    private val nowNanos: () -> Long,
    private val log: (String) -> Unit,
    private val ackTimeoutMs: Long = 3_000,
    private val resultTimeoutMs: Long = 10_000,
) {
    private class Exchange<T>(val socket: T) {
        val ack = CompletableDeferred<Boolean>()
        val result = CompletableDeferred<EarTipFit.Result?>()
        var sentAt = Long.MAX_VALUE
        var playingAt = Long.MAX_VALUE
        var stopPending = false
        var invalidated = false
    }

    private var active: Exchange<T>? = null
    private var retryAt = 0L

    @Synchronized private fun reserve(expected: T): Exchange<T>? {
        when {
            current() !== expected -> log("unavailable")
            active != null -> log("busy")
            nowNanos() < retryAt -> log("cooldown")
            else -> return Exchange(expected).also { active = it }
        }
        return null
    }

    suspend fun run(expected: T, onStarted: suspend () -> Unit): EarTipFit.Result? {
        val context = currentCoroutineContext()
        context.ensureActive()
        val test = reserve(expected) ?: return null
        var measured: EarTipFit.Result? = null
        try {
            val sent = write(expected, request(1)) {
                synchronized(this) {
                    check(context.isActive && owns(test) && !test.result.isCompleted)
                    test.stopPending = true
                    test.sentAt = nowNanos()
                    log("start")
                }
            }
            if (!sent) {
                context.ensureActive()
                log("start-failed")
                return null
            }
            when (withTimeoutOrNull(ackTimeoutMs) { test.ack.await() }) {
                null -> log("ack-timeout")
                false -> return null
                true -> measured = measure(test, onStarted)
            }
        } finally {
            finish(test, measured != null)
        }
        return measured?.takeIf { synchronized(this) { !test.invalidated && current() === expected } }
    }

    private suspend fun measure(test: Exchange<T>, onStarted: suspend () -> Unit): EarTipFit.Result? {
        val value = withTimeoutOrNull(resultTimeoutMs) {
            synchronized(this@EarTipFitTransport) {
                if (!owns(test) || test.result.isCompleted) return@withTimeoutOrNull null
                test.playingAt = nowNanos()
            }
            currentCoroutineContext().ensureActive()
            onStarted()
            test.result.await()
        }
        if (!test.result.isCompleted) log("result-timeout")
        return value
    }

    private fun owns(test: Exchange<T>) = active === test && current() === test.socket

    private fun finish(test: Exchange<T>, success: Boolean) {
        try {
            if (synchronized(this) { test.stopPending }) {
                val stopped = write(test.socket, request(3)) {
                    synchronized(this) {
                        check(active === test && test.stopPending)
                        test.stopPending = false
                    }
                }
                log(if (stopped) "stop" else "stop-failed")
            }
        } finally {
            synchronized(this) {
                if (active === test) {
                    active = null
                    // There is no request ID. Drain late replies after cancellation or failure.
                    if (test.sentAt != Long.MAX_VALUE)
                        retryAt = nowNanos() + if (success) 500_000_000L else 5_000_000_000L
                }
            }
        }
    }

    /** Caller checked the AACP message header and opcode. Never retain fit data in packet history. */
    @Synchronized fun receive(source: T, packet: ByteArray, readAtNanos: Long): Boolean {
        if (packet.getOrNull(6)?.toInt() != 1) return false
        val test = active ?: return true
        if (test.socket !== source || !owns(test) || test.result.isCompleted) return true
        val received = if (readAtNanos > 0) readAtNanos else nowNanos()
        accept(test, packet, received)
        return true
    }

    private fun accept(test: Exchange<T>, packet: ByteArray, received: Long) {
        when {
            received < test.sentAt -> log("stale")
            packet.contentEquals(STARTED) -> if (test.ack.complete(true)) log("ack")
            packet.size == 12 && packet[8].toInt() == 2 -> fail(test, "rejected")
            packet.getOrNull(7)?.toInt() != 3 -> fail(test, "invalid")
            received < test.playingAt -> log("stale")
            else -> {
                val measured = EarTipFit.decode(packet)
                if (measured == null) fail(test, "invalid")
                else {
                    log("result")
                    test.result.complete(measured)
                }
            }
        }
    }

    private fun fail(test: Exchange<T>, reason: String) {
        test.invalidated = true
        log(reason)
        test.ack.complete(false)
        test.result.complete(null)
    }

    @Synchronized fun primaryChanged(source: T) {
        active?.takeIf { it.socket === source }?.let { fail(it, "primary-changed") }
    }

    /** Transfer stop ownership to the old socket's bounded final write, never its replacement. */
    @Synchronized fun retire(source: T?): ByteArray? {
        val test = active
        if (test != null && test.socket !== source) return null
        retryAt = 0L
        if (test == null) return null
        active = null
        fail(test, "disconnected")
        if (!test.stopPending) return null
        test.stopPending = false
        return request(3)
    }

    private companion object {
        val STARTED = byteArrayOf(4, 0, 4, 0, 0x21, 0, 1, 2, 2, 0, 0, 0)
        fun request(operation: Byte) = byteArrayOf(4, 0, 4, 0, 0x21, 0, 1, operation, 0, 0)
    }
}
