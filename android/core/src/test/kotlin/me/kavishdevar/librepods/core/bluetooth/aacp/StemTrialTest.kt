/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import kotlinx.coroutines.runBlocking
import me.kavishdevar.librepods.core.bluetooth.aacp.StemFeature.DRIVER
import me.kavishdevar.librepods.core.bluetooth.aacp.StemFeature.GENERATE
import me.kavishdevar.librepods.core.bluetooth.aacp.StemFeature.MASK
import me.kavishdevar.librepods.core.bluetooth.aacp.StemFeature.SELECTOR
import org.junit.Assert.*
import org.junit.Test

class StemTrialTest {
    private val pair = StemBinding(22, 27, 1, 3L)

    @Test fun featureRequestsRouteToTheVerifiedProviderAndUseFullWidthSelectorValues() {
        assertArrayEquals("520708161002188201".hexToByteArray(), DRIVER.request(pair, null))
        assertArrayEquals("5207081b100218fa01".hexToByteArray(), MASK.request(pair, null))
        assertArrayEquals("4208081b10021a02d101".hexToByteArray(), SELECTOR.request(pair, 1))
        assertArrayEquals("420f081b10021a09d20100000000000000".hexToByteArray(), GENERATE.request(pair, 1))
        assertArrayEquals("040004001700000010000b00082a520708161002188201".hexToByteArray(),
            StemProbe.envelope(42, DRIVER.request(pair, null)))
        for (f in StemFeature.entries) {
            assertThrows(IllegalArgumentException::class.java) { f.request(pair, -1) }
            assertThrows(IllegalArgumentException::class.java) { f.request(pair, f.maximum + 1) }
            assertThrows(IllegalArgumentException::class.java) { f.request(pair.copy(relay = pair.driver), null) }
        }
    }

    private fun parse(body: String): StemReply? {
        val fields = body.hexToByteArray()
        return StemReply.parse(byteArrayOf(0, 0, 16, 0, fields.size.toByte(), (fields.size ushr 8).toByte()) + fields)
    }

    @Test fun setAcknowledgementAndGetValueRemainDistinct() {
        val ack = requireNotNull(parse("081010034a020809"))
        assertEquals(9, ack.service)
        assertEquals(0L, ack.status)
        assertNull(ack.report)
        val reply = requireNotNull(parse("081210035a0d08091a09d20000000000000000"))
        assertEquals(9, reply.service)
        assertEquals(0L, reply.status)
        assertEquals(0, GENERATE.read(requireNotNull(reply.report)))
        assertEquals(0xffff_ffffL, parse("4a08080910ffffffff0f")?.status)
        assertEquals(5L, parse("5a08080910051a02d101")?.status)
    }

    @Test fun rejectAmbiguousRepliesAndMalformedEnvelopeLengths() {
        val invalid = listOf(
            "080108014a020809", "100310034a020809",              // Duplicate sequence or log type
            "4a0208094a020809", "4a0208095a0608091a02fa00",      // Two response bodies
            "4a0408090809", "4a06080910001000",                  // Two services or statuses
            "5a0a08091a02fa001a02fa01", "5a020809",              // Duplicate or missing GET value
            "4a0608091a02fa01", "3a0608091a02fa00",              // SET with value, input event
            "4a020800", "4a03088001", "4a080809108080808010",   // Invalid service or > uint32 status
            "4a0208", "5a0608091a04d101", "4a0108", "4a02080980"
        )
        invalid.forEach { assertNull(it, parse(it)) }
        val payload = "000010000800080d10034a020809".hexToByteArray()
        for (length in payload.indices) assertNull(StemReply.parse(payload.copyOf(length)))
        for (index in 0..5) {
            val wrong = payload.clone()
            wrong[index] = (wrong[index] + 1).toByte()
            assertNull(StemReply.parse(wrong))
        }
    }

    @Test fun driverReadbackCanShareAnEnvelopeWithNativeAndRelayInput() {
        // Same layout as the 169-byte 9B47 driver confirmation, with synthetic readings.
        fun sample(service: Int, size: Int) = "3a%02x08%02x1a%02x".format(size + 4, service, size) + "00".repeat(size)
        val inputs = sample(8, 28) + sample(9, 28) + sample(8, 35) + sample(9, 35)
        val driver = "5a0608011a028201"
        val header = "08cd091003"
        val reply = requireNotNull(parse(header + inputs + driver))
        assertEquals(1, reply.service)
        assertEquals(1, DRIVER.read(requireNotNull(reply.report)))
        assertEquals(9, parse(header + inputs + "4a020809" + inputs)?.service)
        assertNull(parse(header + inputs))
        assertNull(parse(header + driver + inputs + driver))
        assertNull(parse(header + inputs + driver + "4a020809"))
    }

    @Test fun invalidInputOrReplyLikeBytesInASensorReportNeverCompleteAnExchange() {
        val driver = "5a0608011a028201"
        val embedded = "3a0c08091a08" + driver
        assertNull(parse(embedded))
        assertNull(parse(driver + "3a0508001a0101"))
        assertNull(parse("3a0508091a0201" + driver))
        assertNull(parse(driver + "3a0608091a010100"))
        assertNull(parse(driver + "3a0508091a01"))
        assertNull(parse(driver + "3a00"))
        assertNull(parse("3a0608091a02fa00" + "5a0408010801"))
        assertNull(parse(driver + "3a" + "00".repeat(4)))
        assertNull(parse(driver + "3a0508091a01d2".repeat(2_340)))
        assertNull(parse("5a3908011a35" + "00".repeat(53)))
    }

    @Test fun reportMatchingRequiresExactIdentityWidthAndValue() {
        assertEquals(255, MASK.read("faff".hexToByteArray()))
        assertEquals(12, SELECTOR.read("d10c".hexToByteArray()))
        assertNull(SELECTOR.read("d10d".hexToByteArray()))
        assertNull(DRIVER.read("8202".hexToByteArray()))
        assertNull(DRIVER.read("d101".hexToByteArray()))
        val enabled = "d20100000000000000".hexToByteArray()
        assertEquals(1, GENERATE.read(enabled))
        for (i in 2..8) assertNull(GENERATE.read(enabled.clone().apply { this[i] = 1 }))
        for (i in enabled.indices) assertNull(GENERATE.read(enabled.copyOf(i)))
        assertNull(GENERATE.read(enabled + 0.toByte()))
    }

    /** A timeout can follow a SET that actually reached the provider. */
    private class Sensor {
        val values = mutableMapOf(DRIVER to 0, MASK to 2, SELECTOR to 7, GENERATE to 0)
        val requests = mutableListOf<Pair<StemFeature, Int?>>()
        var timeoutAt = -1
        var wrongReadAt = -1
        val trial = StemTrial { feature, set ->
            requests += feature to set
            if (feature == GENERATE) assertEquals(1, values[SELECTOR])
            if (set != null) values[feature] = set
            when (requests.size) {
                timeoutAt -> null
                wrongReadAt -> 4
                else -> values.getValue(feature)
            }
        }
    }

    @Test fun serializesTheGuardedSelectorAndRestoresDriverLast() = runBlocking {
        val sensor = Sensor()
        val initial = sensor.values.toMap()
        assertTrue(sensor.trial.enable())
        assertEquals(listOf(DRIVER to null, MASK to null, SELECTOR to null,
            SELECTOR to 1, SELECTOR to null, GENERATE to null, GENERATE to 1, GENERATE to null,
            MASK to 255, MASK to null, DRIVER to 1, DRIVER to null), sensor.requests)
        sensor.requests.clear()
        assertTrue(sensor.trial.restore())
        assertEquals(listOf(MASK to 0, MASK to null, SELECTOR to null, GENERATE to 0, GENERATE to null,
            SELECTOR to 7, SELECTOR to null, MASK to 2, MASK to null, DRIVER to 0, DRIVER to null), sensor.requests)
        assertEquals(initial, sensor.values)
    }

    @Test fun timeoutAtEveryStepOnlyRevertsKnownChanges() = runBlocking {
        for (step in 1..12) {
            val sensor = Sensor()
            val initial = sensor.values.toMap()
            sensor.timeoutAt = step
            assertFalse("step $step", sensor.trial.enable())
            assertEquals(step, sensor.requests.size)
            assertTrue(sensor.trial.restore())
            assertEquals(initial, sensor.values)
            if (step < 4) assertTrue(sensor.requests.none { it.second != null })
            if (step <= 5) assertTrue(sensor.requests.none { it.first == GENERATE })
            if (step == 6) assertTrue(sensor.requests.none { it.first == GENERATE && it.second != null })
        }
    }

    @Test fun wrongSelectorReadbackNeverUnlocksGenerationAccess() = runBlocking {
        val sensor = Sensor()
        sensor.wrongReadAt = 5
        assertFalse(sensor.trial.enable())
        assertTrue(sensor.trial.restore())
        assertTrue(sensor.requests.none { it.first == GENERATE })
        assertEquals(7, sensor.values[SELECTOR])
    }

    @Test fun canceledBeforeTransportAdmissionNeverWritesAnUndoForThatFeature() = runBlocking {
        val sensor = Sensor()
        sensor.timeoutAt = 9
        assertFalse(sensor.trial.enable())
        // The sender refused the mask before the socket accepted it. Only earlier SETs went through.
        sensor.values[MASK] = 2
        sensor.requests.clear()
        assertTrue(sensor.trial.restore(setOf(SELECTOR, GENERATE)))
        assertTrue(sensor.requests.none { it.first == MASK || it.first == DRIVER })
        assertEquals(7, sensor.values[SELECTOR])
        assertEquals(0, sensor.values[GENERATE])
    }

    @Test fun lostSelectorBeforeCleanupSkipsD2ButStillTriesDriverRestoration() = runBlocking {
        val sensor = Sensor()
        assertTrue(sensor.trial.enable())
        sensor.values[SELECTOR] = 4
        sensor.requests.clear()
        assertFalse(sensor.trial.restore())
        assertTrue(sensor.requests.none { it.first == GENERATE })
        assertEquals(0, sensor.values[DRIVER])
        assertEquals(2, sensor.values[MASK])
    }

    @Test fun aFailedRestoreReadbackCannotReportSuccess() = runBlocking {
        val sensor = Sensor()
        assertTrue(sensor.trial.enable())
        sensor.requests.clear()
        sensor.timeoutAt = 2
        assertFalse(sensor.trial.restore())
        assertEquals(DRIVER to null, sensor.requests.last())
    }

    @Test fun alreadyActiveFeaturesSurviveTheVisitWithoutWrites() = runBlocking {
        val sensor = Sensor()
        sensor.values.putAll(mapOf(DRIVER to 1, MASK to 253, SELECTOR to 1, GENERATE to 1))
        assertTrue(sensor.trial.enable())
        assertTrue(sensor.trial.restore())
        assertEquals(listOf(DRIVER to null, MASK to null, SELECTOR to null, GENERATE to null), sensor.requests)
    }
}
