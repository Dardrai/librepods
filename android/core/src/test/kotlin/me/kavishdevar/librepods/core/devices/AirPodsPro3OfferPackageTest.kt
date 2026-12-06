/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.devices

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class AirPodsPro3OfferPackageTest {
    private val cdn = "https://updates.cdn-apple.com/MobileAssets2026/patches/140-17217/8100AAD7-26A4-4D69-AD36-E1D7E0C58682/" +
        "com_apple_MobileAsset_UARP_A3064/aec064f25e2331e51875936ad5cf7dcd3e9c196d.zip"

    @Test fun offersTheDeclaredSizeAndToleratesApplesZipTrailer() = runBlocking {
        val archive = archive()
        val asset = asset(archive)
        assertTrue(AirPodsPro3OfferPackage.eligible(asset))
        val image = requireNotNull(AirPodsPro3OfferPackage.inspect(asset, archive.inputStream()))
        val offer = image.offer
        assertEquals(85L, offer.size)
        assertEquals(1, offer.payloadCount)
        assertEquals(listOf(9L, 1L, 47L, 0L), offer.version)
        assertArrayEquals(byteArrayOf(0), image.read(84, 1))
        assertNull(image.read(84, 2))
        assertNull(image.read(Long.MAX_VALUE, 1))
        assertNull(image.read(-1, 1))
        assertNull(image.read(1, -1))
    }

    @Test fun verifiesANewMajorAgainstTheBuildInThePackage() = runBlocking {
        val bytes = archive(version = intArrayOf(10, 0, 123, 0))
        val release = asset(bytes).copy(build = "10A123")
        val image = requireNotNull(AirPodsPro3OfferPackage.inspect(release, bytes.inputStream()))
        assertEquals(listOf(10L, 0L, 123L, 0L), image.offer.version)
        assertNull(AirPodsPro3OfferPackage.inspect(release.copy(build = "10A124"), bytes.inputStream()))
    }

    @Test fun reportsMeasuredDownloadProgressAndFinishesOnlyAtTheDeclaredSize() = runBlocking {
        val bytes = archive()
        val source = asset(bytes)
        val progress = mutableListOf<Int>()
        val slowInput = object : FilterInputStream(bytes.inputStream()) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, 2))
        }
        assertNotNull(AirPodsPro3OfferPackage.inspect(source, slowInput, onProgress = progress::add))
        assertEquals((0..100).toList(), progress)

        progress.clear()
        assertNull(AirPodsPro3OfferPackage.inspect(source, (bytes + byteArrayOf(0)).inputStream(), onProgress = progress::add))
        assertEquals(99, progress.last())
    }

    @Test fun rejectsUntrustedUrlsDigestsSizesAndCaseCatalogs() {
        val source = asset(archive())
        val otherUrls = listOf(cdn.replace("https:", "http:"), cdn.replace("updates.cdn-apple.com", "updates.cdn-apple.com.evil.test"),
            cdn.replace("A3064", "A3122"), cdn.replace("/patches/", "/../"), "$cdn?redirect=https://example.com/")
        for (url in otherUrls) assertFalse(AirPodsPro3OfferPackage.eligible(source.copy(archiveUrl = url)))
        assertFalse(AirPodsPro3OfferPackage.eligible(source.copy(sha256 = null)))
        assertFalse(AirPodsPro3OfferPackage.eligible(source.copy(archiveSize = Long.MAX_VALUE)))
        assertFalse(AirPodsPro3OfferPackage.eligible(source.copy(catalogId = "A3122")))
    }

    @Test fun rejectsBadArchiveEvenWhenItsFilenameMatches() = runBlocking {
        val bytes = archive()
        val correct = asset(bytes)
        for (descriptor in listOf(correct.copy(build = "9A348"), correct.copy(sha256 = "0".repeat(64)),
            correct.copy(archiveSize = bytes.size - 1L), correct.copy(archiveSize = bytes.size + 1L))) {
            assertNull(AirPodsPro3OfferPackage.inspect(descriptor, bytes.inputStream()))
        }
        for (wrong in listOf(archive(packageId = "A3122"), archive(declaredSize = 4096), archive(rowOffset = 100),
            archive(entryName = "../other/firmware.uarp"), "invalid".encodeToByteArray())) {
            assertNull(AirPodsPro3OfferPackage.inspect(asset(wrong), wrong.inputStream()))
        }
    }

    @Test fun archiveAndImageMustFitInTheSameMemoryBudget() = runBlocking {
        val bytes = archive(declaredSize = 64 * 1024 * 1024, padImage = true)
        val failures = mutableListOf<FirmwareFailure>()
        assertNull(AirPodsPro3OfferPackage.inspect(asset(bytes), bytes.inputStream(), failures::add))
        assertEquals(listOf(FirmwareFailure(FirmwareStage.VERIFY, FirmwareFailureReason.SIZE)), failures)
    }

    @Test fun cancelledDownloadDoesNotReturnAnImage() = runBlocking {
        val cancelled = object : InputStream() {
            override fun read(): Int = throw CancellationException("download cancelled")
        }
        try {
            AirPodsPro3OfferPackage.inspect(asset(archive()), cancelled)
            fail("Download cancellation was swallowed")
        } catch (expected: CancellationException) {
            assertEquals("download cancelled", expected.message)
        }
    }

    @Test fun captureDistinguishesAtSourceTimeoutAndFirmwareChecksumMismatch() = runBlocking {
        val bytes = archive()
        val source = asset(bytes)
        val failures = mutableListOf<FirmwareFailure>()
        val offline = object : InputStream() {
            override fun read(): Int = throw java.net.SocketTimeoutException("private network name")
        }
        assertNull(AirPodsPro3OfferPackage.inspect(source, offline, failures::add))
        assertNull(AirPodsPro3OfferPackage.inspect(source.copy(sha256 = "0".repeat(64)), bytes.inputStream(), failures::add))
        assertEquals(listOf(
            FirmwareFailure(FirmwareStage.DOWNLOAD, FirmwareFailureReason.TIMEOUT),
            FirmwareFailure(FirmwareStage.VERIFY, FirmwareFailureReason.CHECKSUM),
        ), failures)
    }

    private fun asset(bytes: ByteArray) = FirmwareAsset("A3064", "9B47", cdn, bytes.size.toLong(), "",
        MessageDigest.getInstance("SHA-256").digest(bytes).toHexString())

    private fun archive(packageId: String = "A3064", declaredSize: Int = 85, rowOffset: Int = 84,
                        entryName: String = "AssetData/Firmware.acsw/firmware.uarp",
                        version: IntArray = intArrayOf(9, 1, 47, 0), padImage: Boolean = false): ByteArray {
        val words = intArrayOf(3, 44, declaredSize, *version, 84, 0, 44, 40,
            40, 0x46544142, 0, 0, 0, 0, 84, 0, rowOffset, 1)
        val image = ByteBuffer.allocate(90).apply { words.forEach(::putInt) }.array()
        val info = """<plist><dict><key>CFBundleIdentifier</key><string>com.apple.accessory.updater.payload.$packageId</string>
            <key>FirmwareImageFile</key><string>firmware.uarp</string></dict></plist>""".trimIndent()
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use {
            it.putNextEntry(ZipEntry("AssetData/Firmware.acsw/Info.plist"))
            it.write(info.encodeToByteArray())
            it.closeEntry()
            it.putNextEntry(ZipEntry(entryName))
            it.write(image)
            if (padImage) {
                val zeros = ByteArray(32 * 1024)
                var remaining = declaredSize - image.size
                while (remaining > 0) {
                    val count = minOf(remaining, zeros.size)
                    it.write(zeros, 0, count)
                    remaining -= count
                }
            }
        }
        return bytes.toByteArray()
    }
}
