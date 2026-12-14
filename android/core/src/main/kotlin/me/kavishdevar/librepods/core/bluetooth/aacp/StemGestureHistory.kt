/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import java.util.Collections

enum class StemEventKind {
    DOWN, UP, SINGLE, DOUBLE, HOLD, TRIPLE, SWIPE_UP, SWIPE_DOWN, UNKNOWN,
}

/** Diagnostic Neo classifications use a different numbering scheme from ordinary AACP buttons. */
data class StemEvent(val edge: Int, val classifier: Int) {
    val kind = when (edge) {
        1 -> StemEventKind.DOWN
        2 -> StemEventKind.UP
        0 -> when (classifier) {
            1 -> StemEventKind.SINGLE
            2 -> StemEventKind.DOUBLE
            3 -> StemEventKind.HOLD
            4 -> StemEventKind.TRIPLE
            5 -> StemEventKind.SWIPE_UP
            6 -> StemEventKind.SWIPE_DOWN
            else -> StemEventKind.UNKNOWN
        }
        else -> StemEventKind.UNKNOWN
    }
}

/** Newest first. A hold can be recognized before release, and swipes need no press edges. */
data class StemGestureHistory(
    val recent: List<StemEvent> = emptyList(),
    val presses: Int = 0,
    val releases: Int = 0,
    val recognized: Int = 0,
)

/** Only called for D1 inputs from the verified relay. Never dispatches button actions. */
internal class StemGestureRecorder {
    var history = StemGestureHistory()
        private set
    private val last = ByteArray(20)

    fun clear() {
        history = StemGestureHistory()
        last.fill(0)
    }

    fun record(bytes: ByteArray, start: Int, length: Int): Boolean {
        if (length != last.size) return false
        // Compare the entire previous D1, since its 8-bit counter wraps. Neither clock is a duration.
        if (history.recent.isNotEmpty() && last.indices.all { last[it] == bytes[start + it] }) return false
        bytes.copyInto(last, 0, start, start + length)
        val event = StemEvent(last[10].toInt() and 255, last[11].toInt() and 255)
        val recent = Collections.unmodifiableList(listOf(event) + history.recent.take(11))
        history = when (event.kind) {
            StemEventKind.DOWN -> history.copy(recent = recent, presses = history.presses + 1)
            StemEventKind.UP -> history.copy(recent = recent, releases = history.releases + 1)
            StemEventKind.UNKNOWN -> history.copy(recent = recent)
            else -> history.copy(recent = recent, recognized = history.recognized + 1)
        }
        return true
    }
}
