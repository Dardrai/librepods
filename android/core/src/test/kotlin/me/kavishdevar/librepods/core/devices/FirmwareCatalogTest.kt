/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.devices

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

class FirmwareCatalogTest {
    @Test fun everySupportedInformationNumberSelectsOnlyItsOwnCatalog() = runBlocking {
        for (family in FirmwareFamily.entries) {
            val id = family.catalogId
            val xml = catalog(entry("9B47")).replace("A3064", id).encodeToByteArray()
            val models = AirPodsSpecs.getSpec(family.model).modelNumbers
            assertEquals(2, family.budModels.size)
            assertEquals(true, models.containsAll(family.budModels))
            for (number in models) {
                val info = buds.copy(model = family.model, modelNumber = number)
                assertEquals(family, FirmwareFamily.forDevice(info))
                val result = FirmwareCatalog.check(info) { url ->
                    val directory = "com_apple_MobileAsset_UARP_$id"
                    assertEquals("https://mesu.apple.com/assets/macos/$directory/$directory.xml", url)
                    xml
                } as FirmwareCheck.Available
                assertEquals(id, result.asset.catalogId)
                assertEquals(null, FirmwareFamily.forDevice(info.copy(modelNumber = family.caseModel)))
            }
        }
        assertEquals(null, FirmwareFamily.forDevice(AppleMetadata(model = AirPodsModel.AIRPODS_PRO_1, modelNumber = "A2084")))
        assertEquals(null, FirmwareFamily.forDevice(buds.copy(modelNumber = "A3048")))
    }

    private val buds = AppleMetadata(model = AirPodsModel.AIRPODS_PRO_3, modelNumber = "A3063", version1 = "9A348")
    private val folder = "com_apple_MobileAsset_UARP_A3064"
    private val archive = "${"a".repeat(40)}.zip"
    private val base = "https://updates.cdn-apple.com/MobileAssets2026/patches/140-17217/"
    private val sha256 = "y/4agmOPvJpS8PBUtzC7wVj88QdFpoyw3HBWIu0emyo="

    private fun entry(build: String) = """
        <dict><key>DeviceName</key><string>A3064</string><key>Build</key><string>$build</string>
        <key>FormatVersion</key><integer>1</integer><key>_CompressionAlgorithm</key><string>zip</string>
        <key>__BaseURL</key><string>$base</string><key>__RelativePath</key><string>$folder/$archive</string>
        <key>_DownloadSize</key><integer>12531705</integer><key>_MeasurementAlgorithm</key><string>SHA-1</string>
        <key>_Measurement</key><data>Zh3hLWOzYai7vi4MRkfShvMAVRA=</data>
        <key>_Measurement-SHA256</key><data>$sha256</data></dict>
    """.trimIndent()

    private fun catalog(assets: String) = """
        <?xml version="1.0" encoding="UTF-8"?>
        <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
        <plist version="1.0"><dict><key>AssetType</key><string>com.apple.MobileAsset.UARP.A3064</string>
        <key>FormatVersion</key><integer>1</integer><key>Assets</key><array>$assets</array></dict></plist>
    """.trimIndent().trimStart()

    private suspend fun check(xml: String, metadata: AppleMetadata = buds) =
        FirmwareCatalog.check(metadata) { xml.toByteArray() }

    @Test fun allPro3ModelNumbersResolveToTheSameProductionCatalogAndReceipt() = runBlocking {
        val xml = catalog(entry("9B47") + entry("9B9")).toByteArray()
        for (number in listOf("A3063", "A3064", "A3065")) {
            val result = FirmwareCatalog.check(buds.copy(modelNumber = number)) { url ->
                assertEquals("https://mesu.apple.com/assets/macos/$folder/$folder.xml", url)
                xml
            } as FirmwareCheck.Available
            assertEquals("9A348", result.installed)
            assertEquals("9B47", result.build)
            assertEquals("A3064", result.asset.catalogId)
            assertEquals("$base$folder/$archive", result.asset.archiveUrl)
            assertEquals(12531705L, result.asset.archiveSize)
            assertEquals("cbfe1a82638fbc9a52f0f054b730bbc158fcf10745a68cb0dc705622ed1e9b2a", result.asset.sha256)
        }
    }

    @Test fun selectsANewMajorAndItsOwnArchiveFromAnUnsortedCatalog() = runBlocking {
        val nextArchive = "${"b".repeat(64)}.zip"
        val nextEntry = entry("10A123").replace(archive, nextArchive)
        val xml = catalog(entry("10A9") + nextEntry + entry("9Z999"))
        val result = check(xml, buds.copy(version1 = "9B47")) as FirmwareCheck.Available
        assertEquals("10A123", result.build)
        assertEquals("$base$folder/$nextArchive", result.asset.archiveUrl)
    }

    @Test fun equalAndAheadInstalledVersionsAreNeverUpgrades() = runBlocking {
        for (installed in listOf("9B47", "9B100", "10A1")) {
            val result = check(catalog(entry("9B47")), buds.copy(version1 = installed)) as FirmwareCheck.NoNewer
            assertEquals(installed, result.installed)
            assertEquals("9B47", result.build)
        }
    }

    @Test fun unclearDeviceOrFirmwareNeverMakesANetworkRequest() = runBlocking {
        suspend fun result(metadata: AppleMetadata) = FirmwareCatalog.check(metadata) { error("Unexpected catalog lookup") }
        assertEquals(FirmwareCheck.Unsupported, result(buds.copy(modelNumber = "A3122")))
        assertEquals(FirmwareCheck.Unsupported, result(buds.copy(modelNumber = "A3048")))
        assertEquals(FirmwareCheck.UnknownInstalled, result(buds.copy(version1 = "9B47a")))
        assertEquals(FirmwareCheck.UnknownInstalled, result(buds.copy(version1 = "")))
    }

    @Test fun errorsAreDistinctFromNoNewerFirmware() = runBlocking {
        assertEquals(FirmwareCheck.Unavailable, FirmwareCatalog.check(buds) { throw IOException("offline") })
        val xml = catalog(entry("9B47"))
        for (invalid in listOf(
            catalog(""), xml.replace("9B47", "not a build"), xml.replace("UARP.A3064", "UARP.A3122"),
            xml.replace("A3064</string><key>Build", "A3122</string><key>Build"), xml.replace(sha256, "===="),
            xml.replace("updates.cdn-apple.com", "example.org"), xml.replace("$folder/$archive", "../$archive"),
            xml.replace("<key>Build", "<key>PrerequisiteBuild</key><string>9A1</string><key>Build"),
            xml.replace("<key>Build", "<key>Build</key><string>9C1</string><key>Build"),
            catalog(entry("9B47") + entry("9B47").replace(archive, "${"b".repeat(40)}.zip")),
            xml.replace("<!DOCTYPE plist PUBLIC", "<!DOCTYPE unexpected PUBLIC"),
            "x".repeat(256 * 1024 + 1),
        )) assertEquals(FirmwareCheck.Unavailable, check(invalid))
    }

    @Test fun offlineCatalogCaptureReportsOnlyTheNetworkFailure() = runBlocking {
        val failures = mutableListOf<FirmwareFailure>()
        val result = FirmwareCatalog.checkWithDiagnostics(buds, failures::add) { throw IOException("private network name") }
        assertEquals(FirmwareCheck.Unavailable, result)
        assertEquals(listOf(FirmwareFailure(FirmwareStage.CATALOG, FirmwareFailureReason.IO)), failures)
    }

    @Test fun originalAirPodsUseDottedFirmwareAndTheOriginalProductionFeed() = runBlocking {
        val first = AppleMetadata(model = AirPodsModel.AIRPODS_1, modelNumber = "A1722", version1 = "6.8.7")
        val feed = "com_apple_MobileAsset_MobileAccessoryUpdate_A1523_EA"
        val xml = catalog(entry("9B47")).replace("com.apple.MobileAsset.UARP.A3064", "com.apple.MobileAsset.MobileAccessoryUpdate.A1523.EA")
            .replace("A3064</string>", "AirPods</string>").replace(folder, feed)
            .replace("<key>Build</key><string>9B47</string>", """
                <key>FirmwareVersionMajor</key><integer>6</integer><key>FirmwareVersionMinor</key><integer>8</integer>
                <key>FirmwareVersionRelease</key><integer>8</integer>
            """.trimIndent())
            .replace("https://updates.cdn-apple.com/", "http://updates-http.cdn-apple.com/")
            .replace("<key>_Measurement-SHA256</key><data>$sha256</data>", "")
        val result = FirmwareCatalog.check(first) { url ->
            assertEquals("https://mesu.apple.com/assets/$feed/$feed.xml", url)
            xml.toByteArray()
        } as FirmwareCheck.Available
        assertEquals("6.8.8", result.build)
        assertEquals(null, result.asset.sha256)
        assertEquals("$base$feed/$archive", result.asset.archiveUrl)
    }
}
