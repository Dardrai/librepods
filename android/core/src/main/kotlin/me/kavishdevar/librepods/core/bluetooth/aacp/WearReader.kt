/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

enum class WearSource { INPUT, READ, FOLLOW }
enum class WearQuery { READY, READING, BUSY, NO_REPLY, FAILED }

/** Last observation of the active provider. This never feeds wear routing or playback controls. */
data class WearTelemetry(
    val service: Int,
    val generation: Long,
    val state: Int? = null,
    val hint: Int? = null,
    val source: WearSource? = null,
    val reports: Long = 0,
    val changes: Long = 0,
    val ageSeconds: Long? = null,
    val query: WearQuery = WearQuery.READY,
)

/** One verified 9B47 IED provider. All access belongs to the RTBuddy monitor. */
internal class WearReader(val service: Int, val generation: Long) {
    private var value = WearTelemetry(service, generation)
    val reportCount get() = value.reports
    private var previousInput: Int? = null
    private var lastTime = 0L
    private var deadline = 0L
    private var requestedBy = WearSource.READ

    init { require(service in 1..127) }

    fun clear() {
        value = WearTelemetry(service, generation)
        previousInput = null
        deadline = 0
    }

    fun snapshot(now: Long): WearTelemetry {
        reading(now)
        if (value.state == null) return value
        return value.copy(ageSeconds = (now - lastTime).coerceAtLeast(0) / 1_000L)
    }

    fun reading(now: Long): Boolean {
        if (value.query != WearQuery.READING) return false
        if (now < deadline) return true
        value = value.copy(query = WearQuery.NO_REPLY)
        return false
    }

    // Only a user-initiated GET. SET D9 would inject a state into the wear classifier.
    fun request(now: Long, allowed: Boolean, follow: Boolean = false): ByteArray? {
        if (reading(now)) return null
        if (!allowed) {
            value = value.copy(query = WearQuery.BUSY)
            return null
        }
        value = value.copy(query = WearQuery.READING)
        requestedBy = if (follow) WearSource.FOLLOW else WearSource.READ
        deadline = now + StemProbe.TIMEOUT_MS
        return byteArrayOf(0x52, 7, 8, service.toByte(), 16, 2, 24, 0xd9.toByte(), 1)
    }

    fun failed() {
        if (value.query == WearQuery.READING) value = value.copy(query = WearQuery.FAILED)
    }

    fun reply(payload: ByteArray, now: Long) {
        if (!reading(now)) return
        val reply = StemReply.parse(payload) ?: return
        val report = reply.report ?: return
        if (reply.service != service || report.size != 2 || report[0] != 0xd9.toByte()) return
        if (reply.status != 0L) return failed()
        lastTime = now
        value = value.copy(state = report[1].toInt() and 255, hint = null,
            source = requestedBy, query = WearQuery.READY)
    }

    // A native state input is 28 bytes even though the HID descriptor advertises 167.
    fun input(bytes: ByteArray, offset: Int, length: Int, now: Long) {
        if (length != 28 || offset < 0 || offset > bytes.size - length) return
        if (!validInput(bytes, offset)) return
        val state = bytes[offset + 21].toInt() and 255
        val group = when (state) {
            1, 8 -> 1
            3 -> 3
            else -> 2
        }
        if (bytes[offset + 20].toInt() != group) return
        val changed = previousInput != null && previousInput != state
        previousInput = state
        lastTime = now
        value = value.copy(state = state, hint = bytes[offset + 22].toInt() and 255,
            source = WearSource.INPUT, reports = value.reports + 1,
            changes = value.changes + if (changed) 1 else 0)
    }

    private fun validInput(bytes: ByteArray, start: Int): Boolean {
        if (HEADER.indices.any { bytes[start + it] != HEADER[it] }) return false
        if ((4..11).any { bytes[start + it] != bytes[start + it + 8] }) return false
        return (23..27).all { bytes[start + it] == 0.toByte() }
    }

    companion object {
        private val HEADER = byteArrayOf(2, 4, 1, 16)
    }
}
