/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.devices

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import java.net.URL
import java.util.Base64
import javax.net.ssl.HttpsURLConnection
import javax.xml.parsers.DocumentBuilderFactory

private const val MAX_CATALOG_BYTES = 256 * 1024
private const val CATALOG_TIMEOUT_MS = 20_000L
private const val PLIST_DTD = """<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">"""

data class FirmwareAsset(
    val catalogId: String,
    val build: String,
    val archiveUrl: String,
    val archiveSize: Long,
    val sha1: String,
    val sha256: String?,
)

sealed interface FirmwareCheck {
    sealed interface Matched : FirmwareCheck {
        val installed: String
        val asset: FirmwareAsset
        val build get() = asset.build
    }
    data class Available(override val installed: String, override val asset: FirmwareAsset) : Matched
    data class NoNewer(override val installed: String, override val asset: FirmwareAsset) : Matched
    data object Unsupported : FirmwareCheck
    data object UnknownInstalled : FirmwareCheck
    data object Unavailable : FirmwareCheck
}

object FirmwareCatalog {
    private val catalogIds = mapOf(
        AirPodsModel.AIRPODS_1 to "A1523", AirPodsModel.AIRPODS_2 to "A2032", AirPodsModel.AIRPODS_3 to "A2564",
        AirPodsModel.AIRPODS_4 to "A3053", AirPodsModel.AIRPODS_4_ANC to "A3056",
        AirPodsModel.AIRPODS_5 to "A3532", AirPodsModel.AIRPODS_5_WCC to "A3440",
        AirPodsModel.AIRPODS_PRO_1 to "A2084", AirPodsModel.AIRPODS_PRO_2_LIGHTNING to "A2618",
        AirPodsModel.AIRPODS_PRO_2_USBC to "A3048", AirPodsModel.AIRPODS_PRO_3 to "A3064",
        AirPodsModel.AIRPODS_MAX_LIGHTNING to "A2096", AirPodsModel.AIRPODS_MAX_USBC to "A3184",
        AirPodsModel.AIRPODS_MAX_2 to "A3454",
    )
    private val legacy = setOf("A1523", "A2032", "A2564", "A2084", "A2096", "A3184")

    suspend fun check(metadata: AppleMetadata): FirmwareCheck = checkWithDiagnostics(metadata) {}

    suspend fun checkWithDiagnostics(metadata: AppleMetadata, onFailure: (FirmwareFailure) -> Unit): FirmwareCheck =
        withContext(Dispatchers.IO) { checkWithDiagnostics(metadata, onFailure, ::fetch) }

    internal suspend fun check(metadata: AppleMetadata, fetchCatalog: suspend (String) -> ByteArray): FirmwareCheck =
        checkWithDiagnostics(metadata, {}, fetchCatalog)

    internal suspend fun checkWithDiagnostics(metadata: AppleMetadata, onFailure: (FirmwareFailure) -> Unit,
                                               fetchCatalog: suspend (String) -> ByteArray): FirmwareCheck {
        val id = catalogIds[metadata.model] ?: return FirmwareCheck.Unsupported
        if (AirPodsModel.fromModelNumber(metadata.modelNumber) != metadata.model) return FirmwareCheck.Unsupported
        val installed = metadata.publicFirmware ?: return FirmwareCheck.UnknownInstalled
        val localOrder = releaseOrder(id, installed) ?: return FirmwareCheck.UnknownInstalled
        val type = if (id in legacy) "com.apple.MobileAsset.MobileAccessoryUpdate.$id.EA" else "com.apple.MobileAsset.UARP.$id"
        val folder = type.replace('.', '_')
        val platform = if (id == "A1523") "" else "macos/"
        return firmwareStep(FirmwareStage.CATALOG, onFailure) {
            val data = fetchCatalog("https://mesu.apple.com/assets/$platform$folder/$folder.xml")
            val candidates = entries(data, id, type).groupBy({ it.first }, { it.second })
            val newest = requireNotNull(candidates.keys.maxOrNull())
            val asset = requireNotNull(candidates.getValue(newest).distinct().singleOrNull())
            if (newest > localOrder) FirmwareCheck.Available(installed, asset)
            else FirmwareCheck.NoNewer(installed, asset)
        } ?: FirmwareCheck.Unavailable
    }

    private suspend fun fetch(url: String): ByteArray {
        val connection = URL(url).openConnection() as HttpsURLConnection
        return connection.withFirmwareHttpDeadline(CATALOG_TIMEOUT_MS) {
            instanceFollowRedirects = false
            connectTimeout = 8_000
            readTimeout = 8_000
            checkFirmwareHttp(FirmwareStage.CATALOG, responseCode)
            inputStream.use { it.readNBytes(MAX_CATALOG_BYTES + 1) }
        }
    }

    private fun entries(bytes: ByteArray, id: String, type: String): List<Pair<Release, FirmwareAsset>> {
        val catalog = applePlistFields(bytes)
        val assetType = catalog.plistValue("AssetType", "string")
        val legacyType = type.removePrefix("com.apple.MobileAsset.").replace('.', '_')
        require(assetType == type || (id in legacy && assetType == legacyType))
        require(catalog.plistValue("FormatVersion", "integer") == "1")
        val assets = requireNotNull(catalog["Assets"]).also { require(it.tagName == "array") }
        return assets.elements().map { entry ->
            val asset = asset(entry.fields(), id, type.replace('.', '_'))
            requireNotNull(releaseOrder(id, asset.build)) to asset
        }
    }

    private val knownAssetKeys = setOf(
        "Build", "DeviceName", "FirmwareBundle", "FirmwareVersionBuild", "FirmwareVersionMajor", "FirmwareVersionMinor",
        "FirmwareVersionRelease", "FormatVersion", "TrainName", "_CompressionAlgorithm", "_DownloadSize",
        "_IsZipStreamable", "_MasteredVersion", "_Measurement", "_Measurement-SHA256", "_MeasurementAlgorithm",
        "_UnarchivedSize", "__BaseURL", "__CanUseLocalCacheServer", "__RelativePath", "__override_dupe__",
    )

    private fun asset(fields: Map<String, Element>, id: String, folder: String): FirmwareAsset {
        // A newly introduced prerequisite or audience needs an applicability check before offering this asset.
        require(knownAssetKeys.containsAll(fields.keys))
        require(fields.plistValue("FormatVersion", "integer") == "1" && fields.plistValue("_CompressionAlgorithm", "string") == "zip")
        val name = fields.plistValue("DeviceName", "string")
        require(name == when {
            id == "A1523" -> "AirPods"
            id in legacy -> "Bluetooth Headset"
            else -> id
        })
        val build = if (id == "A1523") {
            listOf("Major", "Minor", "Release").joinToString(".") { fields.plistValue("FirmwareVersion$it", "integer") }
        } else fields.plistValue("Build", "string")
        val size = fields.plistValue("_DownloadSize", "integer").toLong()
        require(size > 0 && fields.plistValue("_MeasurementAlgorithm", "string") == "SHA-1")
        val sha1 = digest(fields.plistValue("_Measurement", "data"), 20)
        val sha256 = fields["_Measurement-SHA256"]?.let { digest(fields.plistValue("_Measurement-SHA256", "data"), 32) }
        return FirmwareAsset(id, build, archiveUrl(fields, id, folder), size, sha1, sha256)
    }

    private fun archiveUrl(fields: Map<String, Element>, id: String, folder: String): String {
        val original = fields.plistValue("__BaseURL", "string")
        val base = if (id == "A1523") original.replaceFirst("http://updates-http.cdn-apple.com/", "https://updates.cdn-apple.com/") else original
        require(base.matches(Regex("""https://updates\.cdn-apple\.com/(?:[A-Za-z0-9_-]+/)+""")))
        val relative = fields.plistValue("__RelativePath", "string")
        require(relative.matches(Regex("""$folder/(?:[a-f0-9]{40}|[a-f0-9]{64})\.zip""")))
        return base + relative
    }

    private fun digest(encoded: String, size: Int): String {
        val bytes = Base64.getDecoder().decode(encoded.filterNot(Char::isWhitespace))
        require(bytes.size == size)
        return bytes.toHexString()
    }

    private data class Release(val major: Int, val branch: Int, val revision: Int) : Comparable<Release> {
        override fun compareTo(other: Release) = compareValuesBy(this, other, Release::major, Release::branch, Release::revision)
    }
    private val dotted = Regex("""([1-9][0-9]?)\.([0-9]{1,3})\.([0-9]{1,3})""")
    private val publicBuild = Regex("""([1-9][0-9]?)([A-Z])([0-9]{1,5})""")
    fun compareBuilds(id: String, installed: String, target: String): Int? {
        val local = releaseOrder(id, installed) ?: return null
        val available = releaseOrder(id, target) ?: return null
        return local.compareTo(available)
    }

    private fun releaseOrder(id: String, build: String): Release? {
        val legacyNumber = id == "A1523"
        val match = (if (legacyNumber) dotted else publicBuild).matchEntire(build) ?: return null
        val (major, branch, revision) = match.destructured
        return Release(major.toInt(), if (legacyNumber) branch.toInt() else branch.single().code, revision.toInt())
    }
}

internal fun applePlistFields(bytes: ByteArray): Map<String, Element> {
    require(bytes.size in 1..MAX_CATALOG_BYTES)
    // Apple's public plist declares this external DTD. Parsing never needs a DTD or external entities.
    val xml = bytes.decodeToString(throwOnInvalidSequence = true).replaceFirst(PLIST_DTD, "")
    require("<!DOCTYPE" !in xml && "<!ENTITY" !in xml)
    val root = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        .parse(InputSource(StringReader(xml))).documentElement
    require(root.tagName == "plist")
    return requireNotNull(root.elements().singleOrNull()).fields()
}

private fun Element.elements() = generateSequence(firstChild) { it.nextSibling }.filterIsInstance<Element>().toList()

private fun Element.fields(): Map<String, Element> {
    require(tagName == "dict")
    return buildMap {
        for (pair in elements().chunked(2)) {
            require(pair.size == 2 && pair[0].tagName == "key")
            require(put(pair[0].textContent, pair[1]) == null)
        }
    }
}

internal fun Map<String, Element>.plistValue(key: String, tag: String): String {
    val element = requireNotNull(this[key])
    require(element.tagName == tag && element.elements().isEmpty())
    return element.textContent.trim()
}
