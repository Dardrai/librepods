/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.log10

/** AirPods Pro 3 (0x2027), 9B47, ordinary iOS 27.0.1 scoring.
 * These are seal scores, independent of rear-vent history and acoustic calibration. */
object EarTipFit {
    private const val EAR_SIZE = 88
    private const val RIGHT = 12
    private const val LEFT = RIGHT + EAR_SIZE
    // AACP 0x21, setup type 1, incoming result 3, 178-byte payload, success status.
    // The host stop and short status replies must never be treated as measurements.
    private val header = byteArrayOf(4, 0, 4, 0, 0x21, 0, 1, 3, 0xb2.toByte(), 0, 0, 0)

    data class Ear(val confidence: Float, val coherence: Float, val seal: Float) {
        init {
            require(confidence.isFinite() && coherence.isFinite() && seal.isFinite())
        }
    }

    data class Result(val left: Ear, val right: Ear) {
        val confident get() = left.confidence >= -3f && right.confidence >= -3f
    }

    data class Standalone(val leftGoodSeal: Boolean, val rightGoodSeal: Boolean)

    /** Incoming complete AACP packet only. Ignore unassigned fields in each ear block. */
    fun decode(frame: ByteArray): Result? {
        if (frame.size != LEFT + EAR_SIZE || header.indices.any { frame[it] != header[it] }) return null
        val data = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN)
        val right = data.ear(RIGHT) ?: return null
        val left = data.ear(LEFT) ?: return null
        return Result(left, right)
    }

    private fun ByteBuffer.ear(base: Int): Ear? {
        val confidence = getFloat(base)
        val coherence = getFloat(base + 4)
        val a = getFloat(base + 16)
        val b = getFloat(base + 20)
        val c = getFloat(base + 24)
        if (!confidence.isFinite() || !coherence.isFinite()) return null
        if (!a.isFinite() || !b.isFinite() || !c.isFinite() || a <= 0f || b <= 0f || c <= 0f) return null
        // Preserve the Float32 multiplier and fused operation order. No range is known for coherence.
        val firstTwo = Math.fma(log10(a), 10f, log10(b) * 10f)
        return Ear(confidence, coherence, Math.fma(log10(c), 10f, firstTwo) * 0.3333f)
    }

    /** Settings suppresses both verdicts when either confidence check fails. */
    fun standalone(result: Result): Standalone? =
        if (result.confident) Standalone(result.left.seal >= 0f, result.right.seal >= 0f) else null

    /** HearingModeUI default codes. Code 3 also represents low confidence. */
    fun hearingCode(ear: Ear): Int = when {
        ear.seal < -9f -> 3
        ear.seal > 6f -> 1
        else -> 2
    }

    fun hearingCode(result: Result): Int =
        if (result.confident) maxOf(hearingCode(result.left), hearingCode(result.right)) else 3
}
