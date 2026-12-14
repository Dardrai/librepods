/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class SignalKind { CONTEXT, ACTIVITY, WEAR, PRIMARY, MODE, AWARENESS, MARK }

data class SignalEvent(
    val offsetMs: Long,
    val kind: SignalKind,
    val value: Int,
    val secondary: Int? = null,
    val priorStage: Int? = null,
    val sinceStageMs: Long? = null,
)

data class ContextSnapshot(val running: Boolean = false, val events: List<SignalEvent> = emptyList()) {
    fun csv(): String = buildString {
        appendLine("elapsed_ms,event,value,secondary,preceding_stage,delta_ms")
        for (row in events) {
            appendLine(listOf(row.offsetMs, row.kind.name, row.value, row.secondary, row.priorStage, row.sinceStageMs)
                .joinToString(",") { it?.toString().orEmpty() })
        }
    }
}

/** Per-device, foreground only. Never request context or use it to change a setting. */
class ContextTimeline internal constructor() {
    private val current = MutableStateFlow(ContextSnapshot())
    val state = current.asStateFlow()
    private var startMs = 0L
    private var latestStage: SignalEvent? = null
    private var primary: Int? = null
    private var lastPacketMs = 0L
    private var marker = 0

    @Synchronized internal fun start(nowMs: Long) {
        clear()
        startMs = nowMs
        current.value = ContextSnapshot(running = true)
    }

    @Synchronized fun clear() {
        current.value = ContextSnapshot()
        latestStage = null
        primary = null
        lastPacketMs = 0
        marker = 0
    }

    @Synchronized internal fun roleChanged() {
        latestStage = null
        primary = null
    }

    @Synchronized fun stop() {
        if (current.value.running) current.value = current.value.copy(running = false)
        latestStage = null
    }

    @Synchronized internal fun mark(nowMs: Long) {
        if (current.value.running) add(SignalEvent(nowMs - startMs, SignalKind.MARK, ++marker))
    }

    // Only the reviewed shapes. Do not retain opaque context data, names, identifiers or clock time.
    @Synchronized internal fun observe(packet: ByteArray, nowMs: Long) {
        if (!current.value.running || nowMs < startMs || !validAacpMessage(packet)) return
        val time = nowMs - startMs
        if (time < lastPacketMs) return
        val event = decode(packet, time) ?: return
        lastPacketMs = time
        if (event.kind == SignalKind.PRIMARY) {
            if (primary != null && primary != event.value) latestStage = null
            primary = event.value
        }
        if (event.kind == SignalKind.ACTIVITY) latestStage = event
        val previous = latestStage
        add(if (event.kind == SignalKind.CONTEXT && previous != null)
            event.copy(priorStage = previous.value, sinceStageMs = time - previous.offsetMs) else event)
    }

    private fun add(event: SignalEvent) {
        val history = current.value.events
        val combined = history + event
        val rows = if (event.offsetMs < (history.lastOrNull()?.offsetMs ?: 0L))
            combined.sortedBy { it.offsetMs } else combined
        current.value = ContextSnapshot(true, rows.takeLast(MAX_EVENTS))
    }

    internal companion object {
        fun decode(p: ByteArray, t: Long): SignalEvent? = when (p[4].toInt()) {
            0x52 -> tagged(p, t, SignalKind.CONTEXT, CONTEXT_HEADER, 0..1)
            0x4b -> conversationStage(p)?.let { SignalEvent(t, SignalKind.ACTIVITY, it) }
            6 -> if (p.size == 8 && p[6].toInt() in 0..3 && p[7].toInt() in 0..3)
                SignalEvent(t, SignalKind.WEAR, p[6].toInt(), p[7].toInt()) else null
            8 -> if (p.size == 10 && p[6].toInt() in 1..2) SignalEvent(t, SignalKind.PRIMARY, p[6].toInt()) else null
            9 -> control(p, t)
            else -> null
        }

        private fun tagged(p: ByteArray, t: Long, kind: SignalKind, header: ByteArray, values: IntRange): SignalEvent? {
            if (p.size != header.size + 7 || p.last().toInt() !in values) return null
            if (!header.indices.all { p[6 + it] == header[it] }) return null
            return SignalEvent(t, kind, p.last().toInt())
        }

        private fun control(p: ByteArray, t: Long): SignalEvent? {
            if (p.size != 11 || (8..10).any { p[it] != 0.toByte() }) return null
            val v = p[7].toInt()
            return when (p[6].toInt()) {
                0x0d -> if (v in 1..4) SignalEvent(t, SignalKind.MODE, v) else null
                0x28 -> if (v in 1..2) SignalEvent(t, SignalKind.AWARENESS, v) else null
                else -> null
            }
        }


        private const val MAX_EVENTS = 128
        private val CONTEXT_HEADER = byteArrayOf(3, 0, 2, 1)
    }
}
