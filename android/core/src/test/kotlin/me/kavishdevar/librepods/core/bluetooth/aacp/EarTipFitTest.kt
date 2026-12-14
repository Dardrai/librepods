/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class EarTipFitTest {
    // Synthetic action 6 from the 9B47 serializer replay. A full status and two 22-float blocks.
    private fun packet(first: Int = 100, second: Int = 200): ByteBuffer =
        ByteBuffer.allocate(188).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(byteArrayOf(4, 0, 4, 0, 0x21, 0, 1, 3))
            putShort(178)
            putShort(0)
            for (base in listOf(first, second)) for (i in 1..22) putFloat((base + i).toFloat())
        }

    @Test fun resultIsRightFirstRegardlessOfWhichBudIsLocal() {
        val frame = packet().array()
        val before = frame.copyOf()
        val fit = requireNotNull(EarTipFit.decode(frame))
        assertArrayEquals(before, frame)
        assertEquals(101f, fit.right.confidence, 0f)
        assertEquals(102f, fit.right.coherence, 0f)
        assertEquals(20.250904f, fit.right.seal, 0.00001f)
        assertEquals(201f, fit.left.confidence, 0f)
        assertEquals(202f, fit.left.coherence, 0f)
        assertEquals(23.136324f, fit.left.seal, 0.00001f)
        val reversed = requireNotNull(EarTipFit.decode(packet(200, 100).array()))
        assertEquals(fit.left, reversed.right)
        assertEquals(fit.right, reversed.left)
    }

    @Test fun onlyACompleteSuccessfulResultCanBeScored() {
        val full = packet().array()
        for (size in 0 until full.size) assertNull(EarTipFit.decode(full.copyOf(size)))
        assertNull(EarTipFit.decode(full + 0.toByte()))
        for (i in 0..11) {
            val changed = full.copyOf()
            changed[i] = (changed[i].toInt() xor 1).toByte()
            assertNull("header byte $i", EarTipFit.decode(changed))
        }
        for (status in listOf(1, 2, 3, 256)) assertNull(EarTipFit.decode(packet().putShort(10, status.toShort()).array()))
        for (op in 1..4) {
            val short = packet().put(7, op.toByte()).putShort(8, 2).array()
            assertNull(EarTipFit.decode(short.copyOf(12)))
            val empty = packet().put(7, op.toByte()).putShort(8, 0).array()
            assertNull(EarTipFit.decode(empty.copyOf(10)))
        }
    }

    @Test fun rejectsNonfiniteMeasurementsAndNonpositiveSealInputsOnEitherSide() {
        for (base in listOf(12, 100)) {
            for (offset in listOf(0, 4, 16, 20, 24)) {
                for (bad in listOf(Float.NaN, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY)) {
                    assertNull(EarTipFit.decode(packet().putFloat(base + offset, bad).array()))
                }
            }
            for (offset in listOf(16, 20, 24)) for (bad in listOf(-1f, 0f, -0f)) {
                assertNull(EarTipFit.decode(packet().putFloat(base + offset, bad).array()))
            }
        }
    }

    @Test fun threeDifferentBandsAndTwoSeparateWorkflows() {
        val data = packet().apply {
            putFloat(28, 0.1f)
            putFloat(32, 10f)
            putFloat(36, 100f)
            putFloat(116, 0.25f)
            putFloat(120, 0.25f)
            putFloat(124, 1f)
        }
        val fit = requireNotNull(EarTipFit.decode(data.array()))
        assertEquals(6.666f, fit.right.seal, 0.00001f)
        assertEquals(-4.013332f, fit.left.seal, 0.00001f)
        assertEquals(EarTipFit.Standalone(leftGoodSeal = false, rightGoodSeal = true), EarTipFit.standalone(fit))
        assertEquals(2, EarTipFit.hearingCode(fit))
    }

    private fun ear(score: Float, confidence: Float = -3f) = EarTipFit.Ear(confidence, 0f, score)

    @Test fun eitherLowConfidenceSuppressesBothSettingsVerdictsAndForcesHearingCodeThree() {
        val pair = EarTipFit.Result(ear(0f), ear(-0.001f))
        assertEquals(EarTipFit.Standalone(true, false), EarTipFit.standalone(pair))
        val low = ear(10f, -3.001f)
        val high = ear(10f)
        for (result in listOf(EarTipFit.Result(high, low), EarTipFit.Result(low, high))) {
            assertNull(EarTipFit.standalone(result))
            assertEquals(3, EarTipFit.hearingCode(result))
        }
    }

    @Test fun hearingBoundariesAreInclusiveAndPairUsesWorseCode() {
        val grades = listOf(-9.001f to 3, -9f to 2, 6f to 2, 6.001f to 1)
        for ((score, code) in grades) {
            assertEquals(code, EarTipFit.hearingCode(ear(score)))
            for ((other, secondCode) in grades) {
                val pair = EarTipFit.Result(ear(score), ear(other))
                assertEquals(maxOf(code, secondCode), EarTipFit.hearingCode(pair))
            }
        }
    }
}
