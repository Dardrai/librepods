/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.hearing

import me.kavishdevar.librepods.core.hearing.IPhoneStimulusReference.Channel.LEFT
import me.kavishdevar.librepods.core.hearing.IPhoneStimulusReference.Channel.RIGHT
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.zip.CRC32
import kotlin.math.abs
import kotlin.math.roundToInt

class IPhoneStimulusReferenceTest {
    // Independent fixtures from airpods-protocol-lab/lab/windows/hearing_audio_math.h,
    // Generator::raw with three pulses, synthetic digital levels and no preview gain.
    // CRC-32 covers every Float32 in the active channel in little-endian order.
    private fun IPhoneStimulusReference.checkTrain(active: IPhoneStimulusReference.Channel, crc: Long) {
        val other = if (active == LEFT) RIGHT else LEFT
        val checksum = CRC32()
        for (frame in 0 until frameCount) {
            assertEquals(0f, sample(frame, other), 0f)
            val value = sample(frame, active)
            val bits = if (value == 0f) 0 else value.toRawBits() // Normalize signed silence.
            repeat(4) { checksum.update(bits ushr (8 * it)) }
        }
        assertEquals(crc, checksum.value)
    }

    @Test fun allEightFrequenciesMatchTheReplayed24A446SourceBeforeRouting() {
        // Archived iOS 24A446 generator and render code, synthetic −60 dBFS.
        // Host sin and pow. Same CRC with 257-frame and 10 ms render chunks.
        // The extra channel is an offline isolation control. Actual routing is unknown.
        val frequencies = listOf(250, 500, 1000, 2000, 3000, 4000, 6000, 8000)
        val expected = mapOf(
            44_100 to listOf(0x58c845f7L, 0x62dc87d2L, 0x16440837L, 0xb2f74c50L,
                0x2465f014L, 0x5d99c3b5L, 0xeefaef35L, 0xa80c3be2L),
            48_000 to listOf(0x8151a922L, 0xdbe92f92L, 0x7a10341bL, 0x1715ed34L,
                0xf56d5017L, 0xa68f6b63L, 0x7fab1e33L, 0x613c4a98L),
        )
        for ((rate, hashes) in expected) {
            assertEquals(frequencies.size, hashes.size)
            for ((i, hz) in frequencies.withIndex()) for (ear in listOf(LEFT, RIGHT)) {
                val train = IPhoneStimulusReference(rate, hz.toDouble(), -60.0, ear)
                assertEquals(if (rate == 48_000) 102_481 else 94_154, train.frameCount)
                train.checkTrain(ear, hashes[i])
            }
        }
    }

    @Test fun threePulsesKeepAbsolutePhaseAcrossTheLeadInAndBothPauses() {
        // 997 Hz produces a different phase at each start, exposing oscillator resets.
        val tone = IPhoneStimulusReference(48_000, 997.0, -36.25, LEFT)
        assertEquals(102_481, tone.frameCount)
        assertEquals(1_681, tone.rampFrames)
        val starts = mapOf(4_800 to -9.00672239e-6f, 24_000 to -1.19215451e-6f, 43_200 to 8.26992982e-6f)
        for ((start, first) in starts) {
            assertEquals(0f, tone.sample(start - 1, LEFT), 0f)
            assertEquals(first, tone.sample(start, LEFT), 0f)
            assertEquals(0f, tone.sample(start + 11_280, LEFT), 0f)
        }
        tone.checkTrain(LEFT, 0x5e28b977L)
    }

    @Test fun releaseStartsAfterThePulseAndExtendsIntoThePause() {
        val tone = IPhoneStimulusReference(48_000, 997.0, -36.25, LEFT)
        assertEquals(0.00671053119f, tone.sample(5_640, LEFT), 0f)
        assertEquals(-0.0102395425f, tone.sample(6_480, LEFT), 0f)
        assertEquals(0.00905146077f, tone.sample(14_399, LEFT), 0f)
        assertEquals(0.0105894636f, tone.sample(14_400, LEFT), 0f)
        assertEquals(-0.00320055452f, tone.sample(15_240, LEFT), 0f)
        assertEquals(-2.87746957e-7f, tone.sample(16_079, LEFT), 0f)
        assertTrue((16_080 until 24_000).all { tone.sample(it, LEFT) == 0f })
        assertTrue((54_480 until tone.frameCount).all { tone.sample(it, LEFT) == 0f })
    }

    @Test fun secondSampleRateUsesItsOwnFrameBudgetAndRightChannel() {
        val tone = IPhoneStimulusReference(44_100, 1_583.75, -32.5, RIGHT)
        assertEquals(94_154, tone.frameCount)
        assertEquals(1_544, tone.rampFrames)
        assertEquals(8.15506974e-6f, tone.sample(4_410, RIGHT), 0f)
        assertEquals(-8.15506974e-6f, tone.sample(22_050, RIGHT), 0f)
        assertEquals(8.15506974e-6f, tone.sample(39_690, RIGHT), 0f)
        tone.checkTrain(RIGHT, 0x0fffd5a6L)
    }

    @Test fun quietFloatSamplesSurviveWherePcm16WouldBeEntirelySilent() {
        val tone = IPhoneStimulusReference(48_000, 1_000.0, -110.0, RIGHT)
        val peak = (0 until tone.frameCount).maxOf { abs(tone.sample(it, RIGHT)) }
        assertEquals(3.16227766e-6f, peak, 0f)
        assertEquals(0, (peak * 32_768).roundToInt())
        tone.checkTrain(RIGHT, 0x8fcb8ca6L)
    }

    @Test fun extendedPostStimulusAddsOnlyOneSecondOfSilence() {
        val normal = IPhoneStimulusReference(48_000, 250.0, -60.0, RIGHT)
        val extended = IPhoneStimulusReference(48_000, 250.0, -60.0, RIGHT, extendedPostStimulus = true)
        assertEquals(normal.frameCount + 48_000, extended.frameCount)
        for (frame in 0 until normal.frameCount) {
            assertEquals(normal.sample(frame, RIGHT), extended.sample(frame, RIGHT), 0f)
        }
        assertTrue((normal.frameCount until extended.frameCount).all { extended.sample(it, RIGHT) == 0f })
    }

    @Test fun invalidSyntheticInputsFailInsteadOfProducingSilentFixtures() {
        assertThrows(IllegalArgumentException::class.java) { IPhoneStimulusReference(0, 250.0, -60.0, LEFT) }
        assertThrows(IllegalArgumentException::class.java) { IPhoneStimulusReference(48_000, Double.NaN, -60.0, LEFT) }
        assertThrows(IllegalArgumentException::class.java) { IPhoneStimulusReference(48_000, 8_000.0, Double.NaN, LEFT) }
    }
}
