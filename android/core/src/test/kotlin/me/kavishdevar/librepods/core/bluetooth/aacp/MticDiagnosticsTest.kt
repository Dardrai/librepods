/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class MticDiagnosticsTest {
    private val data = MticDiagnosticTestData

    @Test fun batteryExtractionAndUnknownRetentionShareTheSameValidatedTransfer() {
        val battery = ByteBuffer.allocate(1015).order(ByteOrder.LITTLE_ENDIAN)
            .put(0x35, 2).putShort(0x85, 23).putShort(0x91, 48).array()
        val unknown = MticDiagnosticTestData.Row(byteArrayOf(3, 5, 7), byteArrayOf(9, 8, 7, 6), 0x44415441)
        val source = data.asset(listOf(MticDiagnosticTestData.Row(data.metadata(0x90000), battery), unknown, data.audio()),
            globalMetadata = byteArrayOf(2, 4, 6))
        val reader = data.collect(source)
        assertEquals(1, reader.result)
        assertEquals(23, reader.batteryHealth.single().cycleCount)
        assertEquals(480, reader.batteryHealth.single().capacityDeciMah)
        val captured = requireNotNull(reader.takeDiagnostics(2, "A3064", "9B47", 6, 2000))
        assertEquals(3, captured.rows.size)
        assertEquals(1, captured.audioRecordCount)
        assertEquals(2, captured.endpointId)
        assertArrayEquals(unknown.payload, captured.rows[1].payloadBytes)
        assertArrayEquals(unknown.metadata, captured.rows[1].metadataBytes)
        assertArrayEquals(byteArrayOf(2, 4, 6), captured.globalMetadataBytes)
        // The archive must own copies, not the caller's response or offer buffer.
        source.offer.fill(0)
        source.bytes.fill(0)
        assertArrayEquals(unknown.payload, captured.rows[1].payloadBytes)
        assertEquals(9L, captured.assetVersion.first())
        assertNull(reader.takeDiagnostics(2, "A3064", "9B47", 6, 2001))
    }

    @Test fun audioRequiresExactSchemaModelFirmwareAndPayload() {
        val valid = data.complete()
        val row = valid.rows.single()
        val audio = requireNotNull(valid.audioQuality(row))
        assertEquals(listOf(1, 257, 32768, 65535, 1234), audio.raw55)
        assertEquals(listOf(2, 258, 32769, 65534, 5678), audio.raw5f)
        assertEquals(listOf(4, 4, 1, 0, 0), audio.raw73)
        assertTrue(audio.timingLayout)
        assertNotNull(MticReportParser.parse(row, "A3063", "9B47", listOf(9L, 1L, 47L, 0L)))
        for (model in listOf("A3122", "A3048", null)) assertNull(MticReportParser.parse(row, model, "9B47", valid.assetVersion))
        for (firmware in listOf("9B48", "8B41", null)) assertNull(MticReportParser.parse(row, "A3064", firmware, valid.assetVersion))
        assertNull(MticReportParser.parse(row, "A3064", "9B47", listOf(9L, 1L, 48L, 0L)))
        val variants = listOf(
            MticDiagnosticTestData.Row(data.metadata(event = 0x00110000), data.audio().payload),
            MticDiagnosticTestData.Row(data.metadata(event = 0x00110002), data.audio().payload),
            MticDiagnosticTestData.Row(data.metadata(event = 0x00120001), data.audio().payload),
            MticDiagnosticTestData.Row(data.metadata(model = "A3122"), data.audio().payload),
            MticDiagnosticTestData.Row(data.metadata(), ByteArray(450)),
            MticDiagnosticTestData.Row(data.metadata(), ByteArray(452)),
            data.audio().copy(tag = 0x44415441),
        )
        for (variant in variants) {
            val captured = data.complete(listOf(variant))
            assertNull(captured.audioQuality(captured.rows.single()))
            assertNotNull(captured.rows.single().payloadBytes)
        }
    }

    @Test fun malformedMetadataRemainsRawAndNeverBecomesAKnownAudioRow() {
        val valid = data.metadata()
        val variants = listOf(
            valid.copyOf(24), valid + 0, valid.copyOf().also { ByteBuffer.wrap(it).putInt(4, Int.MAX_VALUE) },
            valid.copyOf().also { ByteBuffer.wrap(it).putInt(13, 0x20158200) },
            valid.copyOf().also { ByteBuffer.wrap(it).putInt(17, 3) },
            valid.copyOf().also { it[8] = 0 },
        )
        for (metadata in variants) {
            val captured = data.complete(listOf(data.audio().copy(metadata = metadata)))
            assertNull(captured.rows.single().identity)
            assertEquals(0, captured.audioRecordCount)
            assertArrayEquals(metadata, captured.rows.single().metadataBytes)
        }
        val reversed = valid.copyOfRange(13, 25) + valid.copyOfRange(0, 13)
        assertEquals(MticNativeIdentity("A3064", 0x00110001), MticNativeIdentity.parse(reversed))
    }

    @Test fun invalidLaterDescriptorDropsEveryStagedDiagnosticAndBatteryRow() {
        val source = data.asset(listOf(data.audio(), data.audio()))
        ByteBuffer.wrap(source.bytes).putInt(84 + 32, 124) // Payload overlaps first metadata.
        val reader = data.collect(source)
        assertEquals(2, reader.result)
        assertTrue(reader.batteryHealth.isEmpty())
        assertNull(reader.takeDiagnostics(0, "A3064", "9B47", 6, 2000))
    }

    @Test fun disabledAndDiscardedCollectorsNeverPublishRawBytes() {
        val source = data.asset(listOf(data.audio()))
        assertNull(data.collect(source, token = null).takeDiagnostics(0, "A3064", "9B47", 6, 2000))
        val reader = data.collect(source)
        reader.discardDiagnostics()
        assertEquals(1, reader.result)
        assertNull(reader.takeDiagnostics(0, "A3064", "9B47", 6, 2000))
    }

    @Test fun zeroLengthUnknownSectionsRemainCompleteExportableRows() {
        val row = MticDiagnosticTestData.Row(byteArrayOf(), byteArrayOf())
        val captured = data.complete(listOf(row))
        assertEquals(1, captured.rows.size)
        assertArrayEquals(byteArrayOf(), captured.rows.single().metadataBytes)
        assertArrayEquals(byteArrayOf(), captured.rows.single().payloadBytes)
        assertTrue(captured.rows.single().omissions.isEmpty())
    }

    @Test fun perRowAndPerAssetCapsDoNotRejectAValidTransfer() {
        val tooLarge = MticDiagnosticTestData.Row(ByteArray(4097), ByteArray(65537))
        val small = data.audio()
        val captured = data.complete(listOf(tooLarge, small), globalMetadata = ByteArray(4097))
        assertTrue(captured.globalMetadataOmitted)
        assertNull(captured.rows.first().metadataBytes)
        assertNull(captured.rows.first().payloadBytes)
        assertEquals(setOf(MticOmission.METADATA_LIMIT, MticOmission.PAYLOAD_LIMIT), captured.rows.first().omissions)
        assertEquals(1, captured.audioRecordCount)
        val nearCap = MticDiagnosticTestData.Row(data.metadata(123), ByteArray(65536))
        val limited = data.complete(listOf(nearCap, nearCap, small))
        assertEquals(3, limited.rows.size)
        assertEquals(setOf(MticOmission.ASSET_LIMIT), limited.rows[1].omissions)
        assertNull(limited.rows[1].payloadBytes)
        assertTrue(limited.retainedBytes <= MticDiagnosticLimits.MAX_ASSET_BYTES)
        assertEquals(1, limited.audioRecordCount)
    }

    @Test fun descriptorCountIsBoundedWithoutChangingTransferSuccess() {
        val captured = data.complete(List(70) { MticDiagnosticTestData.Row(byteArrayOf(), byteArrayOf()) })
        assertEquals(70, captured.descriptorCount)
        assertEquals(64, captured.rows.size)
        assertEquals(6, captured.omittedRows)
    }

    @Test fun optOutAndClearInvalidateEarlierCaptureTokens() {
        val archive = MticDiagnosticsArchive()
        assertFalse(archive.isEnabled)
        assertNull(archive.captureToken)
        assertFalse(archive.retain(1, data.complete()))
        archive.setEnabled(true)
        val token = requireNotNull(archive.captureToken)
        assertTrue(archive.retain(1, data.complete(token = token)))
        archive.clear()
        assertTrue(archive.state.value.assets.isEmpty())
        assertFalse(archive.retain(1, data.complete(token = token, sequence = 2)))
        assertTrue(archive.retain(1, data.complete(token = requireNotNull(archive.captureToken), sequence = 3)))
        archive.setEnabled(false)
        assertEquals(0, archive.state.value.retainedBytes)
        archive.setEnabled(true)
        assertFalse(archive.retain(1, data.complete(token = token, sequence = 4)))
    }

    @Test fun disconnectKeepsCompletedHistoryButRefusesLateOldSessionPublication() {
        val archive = MticDiagnosticsArchive().apply { setEnabled(true) }
        val token = requireNotNull(archive.captureToken)
        assertTrue(archive.retain(2, data.complete(token = token)))
        archive.retireSession(2)
        assertTrue(archive.state.value.assets.single().retired)
        assertFalse(archive.retain(2, data.complete(token = token, sequence = 2)))
        assertFalse(archive.retain(0, data.complete(token = token, sequence = 3)))
        assertTrue(archive.retain(3, data.complete(token = token, sequence = 4)))
        assertFalse(archive.state.value.assets.last().retired)
        archive.clear()
        assertFalse(archive.retain(2, data.complete(token = requireNotNull(archive.captureToken), sequence = 5)))
    }

    @Test fun aSlowEarlierOfferCannotReplaceANewerSummaryOrMoveAcrossSessions() {
        val archive = MticDiagnosticsArchive().apply { setEnabled(true) }
        val newer = data.complete(sequence = 8).copy(offeredAtMillis = 2_000, completedAtMillis = 2_200)
        val earlier = data.complete(listOf(data.audio(), data.audio()), sequence = 7)
            .copy(offeredAtMillis = 1_000, completedAtMillis = 2_300)
        assertTrue(archive.retain(3, newer))
        assertTrue(archive.retain(3, earlier))
        archive.retireSession(3)
        assertTrue(archive.retain(4, data.complete(sequence = 1).copy(sessionId = "new")))
        val reports = archive.state.value.reports
        assertEquals(listOf(7L, 7L, 8L, 1L), reports.map { it.sequence })
        assertEquals(listOf(0, 1), reports.take(2).map { it.row })
        assertTrue(reports.take(3).all { it.retired })
        assertFalse(reports.last().retired)
    }

    @Test fun archiveEvictsOldestByCountAndByteBudgetAndDeduplicatesCompletion() {
        val archive = MticDiagnosticsArchive().apply { setEnabled(true) }
        val token = requireNotNull(archive.captureToken)
        repeat(20) { assertTrue(archive.retain(1, data.complete(token = token, sequence = it.toLong()))) }
        assertEquals(16, archive.state.value.assets.size)
        assertEquals(4L, archive.state.value.evictedAssets)
        assertEquals(4L, archive.state.value.assets.first().asset.sequence)
        assertFalse(archive.retain(1, data.complete(token = token, sequence = 19)))
        archive.clear()
        val rows = listOf(MticDiagnosticTestData.Row(byteArrayOf(), ByteArray(65536)),
            MticDiagnosticTestData.Row(byteArrayOf(), ByteArray(60000)))
        repeat(12) { archive.retain(2, data.complete(rows, requireNotNull(archive.captureToken), it.toLong())) }
        val state = archive.state.value
        assertTrue(state.retainedBytes <= MticDiagnosticLimits.MAX_ARCHIVE_BYTES)
        assertTrue(state.assets.size < MticDiagnosticLimits.MAX_ASSETS)
        assertTrue(state.evictedAssets > 0)
        assertEquals(state.assets.sumOf { it.asset.retainedBytes }, state.retainedBytes)
    }

    @Test fun exportPreservesNativeBytesAndSessionProvenanceInValidBoundedJson() {
        val archive = MticDiagnosticsArchive().apply { setEnabled(true) }
        val unknown = MticDiagnosticTestData.Row(byteArrayOf(0, -1, 2), byteArrayOf(5, 7, -128))
        archive.retain(7, data.complete(listOf(data.audio(), unknown), token = requireNotNull(archive.captureToken)))
        archive.retireSession(7)
        val json = archive.exportJson()
        assertTrue(json.toByteArray().size <= MticDiagnosticLimits.MAX_EXPORT_BYTES)
        val asset = Json.parseToJsonElement(json).jsonObject.getValue("assets").jsonArray.single().jsonObject
        assertEquals("7", asset.getValue("connectionGeneration").jsonPrimitive.content)
        assertEquals("true", asset.getValue("retired").jsonPrimitive.content)
        assertEquals("9B47", asset.getValue("activeFirmware").jsonPrimitive.content)
        val rows = asset.getValue("rows").jsonArray
        assertEquals(listOf("4", "4", "1", "0", "0"), rows[0].jsonObject.getValue("audioQuality9B47")
            .jsonObject.getValue("raw73").jsonArray.map { it.jsonPrimitive.content })
        assertArrayEquals(unknown.payload, Base64.getDecoder().decode(rows[1].jsonObject.getValue("payload").jsonPrimitive.content))
        assertArrayEquals(unknown.metadata, Base64.getDecoder().decode(rows[1].jsonObject.getValue("metadata").jsonPrimitive.content))
        assertFalse(rows[1].jsonObject.containsKey("audioQuality9B47"))
        assertFalse(json.contains("macAddress"))
    }
}
