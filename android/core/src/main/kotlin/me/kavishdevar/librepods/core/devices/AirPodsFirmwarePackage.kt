/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.devices

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareOffer
import java.io.EOFException
import java.io.InputStream
import java.net.URL
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import javax.net.ssl.HttpsURLConnection

class VerifiedFirmwareImage internal constructor(val offer: FirmwareOffer, private val image: ByteArray) {
    suspend fun personalizeCase(challenge: ByteArray, firmwareAssetId: Int, isCurrent: () -> Boolean = { true },
        onRetry: (FirmwareSigningRetry) -> Unit = {}, onFailure: (FirmwareFailure) -> Unit = {}): ByteArray? =
        withContext(Dispatchers.IO) {
            if (!offer.hasCaseImages || !offer.family.requiresCaseSigning) return@withContext null
            CasePersonalization.answerWithDiagnostics(challenge, firmwareAssetId, image, onFailure,
                isCurrent = isCurrent, onRetry = onRetry, family = offer.family)
        }

    fun read(offset: Long, length: Int): ByteArray? {
        if (offset < 0 || length < 0 || offset > image.size.toLong() - length) return null
        return image.copyOfRange(offset.toInt(), offset.toInt() + length)
    }
}

object AirPodsFirmwarePackage {
    private const val BUNDLE = "AssetData/Firmware.acsw/"
    private const val HEADER_BYTES = 44
    private const val MAX_PACKAGE_BYTES = 64 * 1024 * 1024
    private const val DOWNLOAD_TIMEOUT_MS = 180_000L
    private val cdn = Regex("""https://updates\.cdn-apple\.com/(?:[A-Za-z0-9_-]+/)+com_apple_MobileAsset_UARP_(A[0-9]{4})/(?:[a-f0-9]{40}|[a-f0-9]{64})\.zip""")
    private val sha256 = Regex("[0-9a-f]{64}")

    suspend fun checkCaseSigning(onRetry: (FirmwareSigningRetry) -> Unit = {}): FirmwareFailure? =
        CaseSigningService.check(onRetry)

    suspend fun download(asset: FirmwareAsset, onFailure: (FirmwareFailure) -> Unit = {}): VerifiedFirmwareImage? =
        download(asset, onFailure) {}

    internal suspend fun download(asset: FirmwareAsset, onFailure: (FirmwareFailure) -> Unit,
                                  onProgress: (Int) -> Unit): VerifiedFirmwareImage? =
        withContext(Dispatchers.IO) {
            val archive = firmwareStep(FirmwareStage.DOWNLOAD, onFailure) {
                require(eligible(asset))
                val connection = URL(asset.archiveUrl).openConnection() as HttpsURLConnection
                connection.withFirmwareHttpDeadline(DOWNLOAD_TIMEOUT_MS) {
                    instanceFollowRedirects = false
                    useCaches = false
                    connectTimeout = 10_000
                    readTimeout = 10_000
                    setRequestProperty("Accept-Encoding", "identity")
                    checkFirmwareHttp(FirmwareStage.DOWNLOAD, responseCode)
                    inputStream.use { readArchive(asset, it, onProgress) }
                }
            } ?: return@withContext null
            verifyArchive(asset, archive, onFailure)
        }

    internal fun eligible(asset: FirmwareAsset): Boolean {
        val family = FirmwareFamily.fromCatalog(asset.catalogId) ?: return false
        val folder = cdn.matchEntire(asset.archiveUrl)?.groupValues?.get(1)
        return folder == family.catalogId && asset.archiveSize in 1L..(MAX_PACKAGE_BYTES - HEADER_BYTES).toLong() &&
            asset.sha256?.matches(sha256) == true
    }

    internal suspend fun inspect(asset: FirmwareAsset, input: InputStream, onFailure: (FirmwareFailure) -> Unit = {},
                                 onProgress: (Int) -> Unit = {}): VerifiedFirmwareImage? {
        val archive = firmwareStep(FirmwareStage.DOWNLOAD, onFailure) {
            require(eligible(asset))
            readArchive(asset, input, onProgress)
        } ?: return null
        return verifyArchive(asset, archive, onFailure)
    }

    private suspend fun readArchive(asset: FirmwareAsset, input: InputStream, onProgress: (Int) -> Unit): ByteArray =
        ByteArray(asset.archiveSize.toInt()).also {
            var reported = 0
            onProgress(reported)
            readFully(input, it) { received ->
                val percent = (received * 100L / asset.archiveSize).toInt().coerceAtMost(99)
                if (percent > reported) {
                    reported = percent
                    onProgress(percent)
                }
            }
            if (input.read() != -1) firmwareFailure(FirmwareStage.DOWNLOAD, FirmwareFailureReason.SIZE)
            onProgress(100)
        }

    private suspend fun verifyArchive(asset: FirmwareAsset, archive: ByteArray,
                                      onFailure: (FirmwareFailure) -> Unit): VerifiedFirmwareImage? =
        firmwareStep(FirmwareStage.VERIFY, onFailure) {
            if (MessageDigest.getInstance("SHA-256").digest(archive).toHexString() != asset.sha256)
                firmwareFailure(FirmwareStage.VERIFY, FirmwareFailureReason.CHECKSUM)
            ZipInputStream(archive.inputStream()).use {
                requireNotNull(readImage(it, asset, MAX_PACKAGE_BYTES - archive.size))
            }
        }

    private suspend fun readFully(input: InputStream, output: ByteArray, start: Int = 0, onRead: (Int) -> Unit = {}) {
        var cursor = start
        while (cursor < output.size) {
            currentCoroutineContext().ensureActive()
            val count = input.read(output, cursor, minOf(output.size - cursor, 32 * 1024))
            if (count <= 0) throw EOFException()
            cursor += count
            onRead(cursor)
        }
    }

    private fun matchesBundle(zip: ZipInputStream, expected: String, image: Boolean): Boolean {
        val bytes = zip.readNBytes(8193)
        if (bytes.size !in 1..8192) return false
        val fields = applePlistFields(bytes)
        if (fields.plistValue("CFBundleIdentifier", "string") != expected) return false
        return !image || fields.plistValue("FirmwareImageFile", "string") == "firmware.uarp"
    }

    private suspend fun readImage(zip: ZipInputStream, asset: FirmwareAsset, maxImageBytes: Int): VerifiedFirmwareImage? {
        val family = FirmwareFamily.fromCatalog(asset.catalogId) ?: return null
        // The two Pro 2 archives can share a board and build but contain different earbud images.
        val required = mutableMapOf(
            "Info.plist" to "com.apple.MobileAsset.UARP.${family.catalogId}",
            BUNDLE + "Info.plist" to "com.apple.accessory.updater.payload.${family.catalogId}",
        )
        var result: VerifiedFirmwareImage? = null
        while (true) {
            currentCoroutineContext().ensureActive()
            val entry = zip.nextEntry ?: break
            when (entry.name) {
                "Info.plist", BUNDLE + "Info.plist" -> {
                    val expected = required.remove(entry.name) ?: return null
                    if (!matchesBundle(zip, expected, image = entry.name.startsWith(BUNDLE))) return null
                }
                BUNDLE + "firmware.uarp" -> {
                    if (result != null) return null
                    result = readSuperBinary(zip, family, asset.build, maxImageBytes) ?: return null
                }
            }
        }
        return result.takeIf { required.isEmpty() }
    }

    private suspend fun readSuperBinary(zip: ZipInputStream, family: FirmwareFamily, build: String,
                                        maxImageBytes: Int): VerifiedFirmwareImage? {
        val header = zip.readNBytes(HEADER_BYTES)
        if (header.size != HEADER_BYTES) return null
        val imageSize = ByteBuffer.wrap(header).getInt(8)
        if (imageSize !in HEADER_BYTES..maxImageBytes) firmwareFailure(FirmwareStage.VERIFY, FirmwareFailureReason.SIZE)
        val image = header.copyOf(imageSize)
        readFully(zip, image, header.size)
        val offer = FirmwareOffer.fromSuperBinary(image, family) ?: return null
        val (major, branch, revision, suffix) = offer.version
        if (branch !in 0..25 || suffix != 0L || build != "${major}${'A' + branch.toInt()}$revision") return null
        // The ZIP entry also holds distributor metadata after the offered SuperBinary.
        return VerifiedFirmwareImage(offer, image)
    }
}
