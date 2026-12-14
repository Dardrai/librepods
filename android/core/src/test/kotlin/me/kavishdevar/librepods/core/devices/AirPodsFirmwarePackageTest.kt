/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.devices

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class AirPodsFirmwarePackageTest {
    private val cdn = "https://updates.cdn-apple.com/MobileAssets2026/patches/140-17217/8100AAD7-26A4-4D69-AD36-E1D7E0C58682/" +
        "com_apple_MobileAsset_UARP_A3064/aec064f25e2331e51875936ad5cf7dcd3e9c196d.zip"

    @Test fun offersTheDeclaredSizeAndToleratesApplesZipTrailer() = runBlocking {
        val archive = archive()
        val asset = asset(archive)
        assertTrue(AirPodsFirmwarePackage.eligible(asset))
        val image = requireNotNull(AirPodsFirmwarePackage.inspect(asset, archive.inputStream()))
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
        val image = requireNotNull(AirPodsFirmwarePackage.inspect(release, bytes.inputStream()))
        assertEquals(listOf(10L, 0L, 123L, 0L), image.offer.version)
        assertNull(AirPodsFirmwarePackage.inspect(release.copy(build = "10A124"), bytes.inputStream()))
    }

    @Test fun catalogFolderAndBothBundleIdentifiersMustAgreeEvenOnTheSameBuild() = runBlocking {
        val variants = listOf("A2618", "A3048", "A3053", "A3056", "A3064", "A3532", "A3440")
        for (id in variants) {
            val family = requireNotNull(FirmwareFamily.fromCatalog(id))
            val bytes = archive(id)
            val source = asset(bytes, id)
            val image = requireNotNull(AirPodsFirmwarePackage.inspect(source, bytes.inputStream()))
            assertEquals(family, image.offer.family)
            assertFalse(image.offer.hasCaseImages)
            for (other in variants - id) {
                assertFalse(AirPodsFirmwarePackage.eligible(source.copy(catalogId = other)))
                for (wrong in listOf(archive(other, catalogId = id), archive(id, catalogId = other))) {
                    assertNull(AirPodsFirmwarePackage.inspect(asset(wrong, id), wrong.inputStream()))
                }
            }
        }
        for (id in listOf("A3122", "A2968", "A2700", "A3058", "A3059", "A3530", "A3529", "A2699", "A2084")) {
            assertFalse(AirPodsFirmwarePackage.eligible(asset(archive(id), id)))
        }
    }

    // Use downloaded public catalogs and archives, never a live device or network in the test.
    @Test fun matchingAppleCatalogsAndPackagesWhenProvided() = runBlocking {
        val path = System.getenv("LIBREPODS_FIRMWARE_CATALOG_DIR")
        assumeNotNull(path)
        val directory = File(requireNotNull(path))
        val files = requireNotNull(File(requireNotNull(System.getenv("LIBREPODS_FIRMWARE_9B47_DIR"))).listFiles())
        for (family in FirmwareFamily.entries) {
            val id = family.catalogId
            val device = AppleMetadata(model = family.model, modelNumber = family.budModels.first(), version3 = "8A1")
            val result = FirmwareCatalog.check(device) { File(directory, "$id-macos.xml").readBytes() }
            val asset = (result as FirmwareCheck.Matched).asset
            val archive = File(directory, "$id-${asset.build}.zip").takeIf { it.isFile }
                ?: files.single { it.name.endsWith("$id-${asset.build}.zip") }
            val image = archive.inputStream().use { AirPodsFirmwarePackage.inspect(asset, it) }
            assertEquals(id, family, image?.offer?.family)
            assertTrue(id, requireNotNull(image).offer.hasCaseImages)
        }
    }

    // Optional offline check. Point LIBREPODS_FIRMWARE_9B47_DIR at the seven Apple ZIPs.
    // The AirPods 5 digests pin archived 9B47 CDN files. Their catalog still listed 9A350
    // when these fixtures were collected. Only the other five use catalog 9B47 digests.
    @Test fun validatesApple9B47PackagesWhenProvided() = runBlocking {
        val path = System.getenv("LIBREPODS_FIRMWARE_9B47_DIR")
        assumeNotNull(path)
        val files = requireNotNull(File(requireNotNull(path)).listFiles())
        val digests = mapOf(
            "A2618" to "e271e5e2c13295d982af5713a78542b1d765b1d9599b03af9dc0f02eb13d269c",
            "A3048" to "a5b03a217eaf5daea623e2fef5a3b32f6203f5644db759375930dc80e2819ba6",
            "A3053" to "45ac1cc7c57e38712862108fb7b5895041f7ec1c027019b26f010ec08dd32288",
            "A3056" to "071e74f64987e2f89a385e0cfdde07a483b3bd88f8edfd5cfa8df815f4a9dc97",
            "A3064" to "cbfe1a82638fbc9a52f0f054b730bbc158fcf10745a68cb0dc705622ed1e9b2a",
            "A3532" to "e04b22a2cb4853ebe0f28dff062829490d1d1954b336eedec70aaca6972797bd",
            "A3440" to "76aa851244ef296019e9b2e370aebd7941dad0c61735a18372bf2ba6a65abaf1",
        )
        for ((id, hash) in digests) {
            val zip = files.single { it.name.endsWith("$id-9B47.zip") }
            val source = FirmwareAsset(id, "9B47", cdn.replace("A3064", id), zip.length(), "", hash)
            val image = requireNotNull(zip.inputStream().use { AirPodsFirmwarePackage.inspect(source, it) }) { id }
            assertEquals(id, image.offer.family.catalogId)
            assertTrue(id, image.offer.hasCaseImages)
            assertEquals(id in setOf("A2618", "A3048", "A3064"), image.offer.family.requiresCaseSigning)
            assertNull(image.read(image.offer.size, 1))
        }
    }

    @Test fun reportsMeasuredDownloadProgressAndFinishesOnlyAtTheDeclaredSize() = runBlocking {
        val bytes = archive()
        val source = asset(bytes)
        val progress = mutableListOf<Int>()
        val slowInput = object : FilterInputStream(bytes.inputStream()) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, 2))
        }
        assertNotNull(AirPodsFirmwarePackage.inspect(source, slowInput, onProgress = progress::add))
        assertEquals((0..100).toList(), progress)

        progress.clear()
        assertNull(AirPodsFirmwarePackage.inspect(source, (bytes + byteArrayOf(0)).inputStream(), onProgress = progress::add))
        assertEquals(99, progress.last())
    }

    @Test fun rejectsUntrustedUrlsDigestsSizesAndCaseCatalogs() {
        val source = asset(archive())
        val otherUrls = listOf(cdn.replace("https:", "http:"), cdn.replace("updates.cdn-apple.com", "updates.cdn-apple.com.evil.test"),
            cdn.replace("A3064", "A3122"), cdn.replace("/patches/", "/../"), "$cdn?redirect=https://example.com/")
        for (url in otherUrls) assertFalse(AirPodsFirmwarePackage.eligible(source.copy(archiveUrl = url)))
        assertFalse(AirPodsFirmwarePackage.eligible(source.copy(sha256 = null)))
        assertFalse(AirPodsFirmwarePackage.eligible(source.copy(archiveSize = Long.MAX_VALUE)))
        assertFalse(AirPodsFirmwarePackage.eligible(source.copy(catalogId = "A3122")))
    }

    @Test fun rejectsBadArchiveEvenWhenItsFilenameMatches() = runBlocking {
        val bytes = archive()
        val correct = asset(bytes)
        for (descriptor in listOf(correct.copy(build = "9A348"), correct.copy(sha256 = "0".repeat(64)),
            correct.copy(archiveSize = bytes.size - 1L), correct.copy(archiveSize = bytes.size + 1L))) {
            assertNull(AirPodsFirmwarePackage.inspect(descriptor, bytes.inputStream()))
        }
        for (wrong in listOf(archive(packageId = "A3122"), archive(catalogId = null), archive(declaredSize = 4096), archive(rowOffset = 100),
            archive(entryName = "../other/firmware.uarp"), "invalid".encodeToByteArray())) {
            assertNull(AirPodsFirmwarePackage.inspect(asset(wrong), wrong.inputStream()))
        }
    }

    @Test fun archiveAndImageMustFitInTheSameMemoryBudget() = runBlocking {
        val bytes = archive(declaredSize = 64 * 1024 * 1024, padImage = true)
        val failures = mutableListOf<FirmwareFailure>()
        assertNull(AirPodsFirmwarePackage.inspect(asset(bytes), bytes.inputStream(), failures::add))
        assertEquals(listOf(FirmwareFailure(FirmwareStage.VERIFY, FirmwareFailureReason.SIZE)), failures)
    }

    @Test fun cancelledDownloadDoesNotReturnAnImage() = runBlocking {
        val cancelled = object : InputStream() {
            override fun read(): Int = throw CancellationException("download cancelled")
        }
        try {
            AirPodsFirmwarePackage.inspect(asset(archive()), cancelled)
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
        assertNull(AirPodsFirmwarePackage.inspect(source, offline, failures::add))
        assertNull(AirPodsFirmwarePackage.inspect(source.copy(sha256 = "0".repeat(64)), bytes.inputStream(), failures::add))
        assertEquals(listOf(
            FirmwareFailure(FirmwareStage.DOWNLOAD, FirmwareFailureReason.TIMEOUT),
            FirmwareFailure(FirmwareStage.VERIFY, FirmwareFailureReason.CHECKSUM),
        ), failures)
    }

    private fun asset(bytes: ByteArray, id: String = "A3064") = FirmwareAsset(id, "9B47", cdn.replace("A3064", id), bytes.size.toLong(), "",
        MessageDigest.getInstance("SHA-256").digest(bytes).toHexString())

    private fun archive(packageId: String = "A3064", declaredSize: Int = 85, rowOffset: Int = 84,
                        entryName: String = "AssetData/Firmware.acsw/firmware.uarp",
                        version: IntArray = intArrayOf(9, 1, 47, 0), padImage: Boolean = false,
                        catalogId: String? = packageId): ByteArray {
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
            it.closeEntry()
            if (catalogId != null) {
                it.putNextEntry(ZipEntry("Info.plist"))
                val metadata = """<plist><dict><key>CFBundleIdentifier</key><string>com.apple.MobileAsset.UARP.$catalogId</string></dict></plist>"""
                it.write(metadata.encodeToByteArray())
            }
        }
        return bytes.toByteArray()
    }
}
