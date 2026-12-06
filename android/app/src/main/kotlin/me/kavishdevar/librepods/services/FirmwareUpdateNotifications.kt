/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.services

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.edit
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.withTimeoutOrNull
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareEndpointRecord
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareUpdatePhase
import me.kavishdevar.librepods.core.bluetooth.aacp.awaitsCaseVerification
import me.kavishdevar.librepods.core.bluetooth.aacp.compareActiveBuild
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.InformationPacket
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.AppleMetadata
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.FirmwareCatalog
import me.kavishdevar.librepods.core.devices.FirmwareCheck
import me.kavishdevar.librepods.presentation.activities.MainActivity
import java.util.concurrent.TimeUnit

internal class FirmwareUpdateNotifications(
    private val context: Context,
    private val check: suspend (AppleMetadata) -> FirmwareCheck = FirmwareCatalog::check,
    private val now: () -> Long = SystemClock::elapsedRealtime,
) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val announced = context.getSharedPreferences(CHANNEL, Context.MODE_PRIVATE)

    fun createChannel() = manager.createNotificationChannel(
        NotificationChannel(CHANNEL, context.getString(R.string.firmware_notification_channel),
            NotificationManager.IMPORTANCE_LOW)
    )

    suspend fun observe(device: AppleDevice, isRegistered: () -> Boolean) {
        val address = device.macAddress
        val endpoints = device.aacp.firmwareHistory.endpoints
        var checkedVersion: Pair<String, String?>? = null
        var nextCheck = 0L
        var matched: FirmwareCheck.Matched? = null
        // Use the live information packet. Device metadata may have been restored from disk.
        combine(device.connectionState, device.state) { connection, state ->
            if (connection == ConnectionState.CONNECTED)
                state.aacpPackets.lastOrNull { it is InformationPacket }?.let { (it as InformationPacket).metadata }
            else null
        }.distinctUntilChangedBy { it?.let { info -> info.modelNumber to info.publicFirmware } }.collectLatest { metadata ->
            if (metadata?.publicFirmware == null) return@collectLatest
            val version = metadata.catalogVersion()
            val socket = device.aacp.captureAudioSocket() ?: return@collectLatest
            if (checkedVersion != version) {
                checkedVersion = version
                nextCheck = 0L
                matched = null
            }
            while (isRegistered() && device.aacp.ownsAudioSocket(socket)) {
                if (!enabled()) {
                    delay(RETRY_INTERVAL)
                    continue
                }
                if (now() >= nextCheck) {
                    val result = check(metadata)
                    matched = result as? FirmwareCheck.Matched
                    nextCheck = now() + if (result == FirmwareCheck.Unavailable) RETRY_INTERVAL else CHECK_INTERVAL
                }
                val wait = (nextCheck - now()).coerceAtLeast(1L)
                val result = matched
                if (result == null) {
                    delay(wait)
                } else {
                    withTimeoutOrNull(wait) {
                        endpoints.collect { records ->
                            if (isRegistered() && device.connectionState.value == ConnectionState.CONNECTED &&
                                device.aacp.ownsAudioSocket(socket)
                            ) {
                                announce(address, metadata.modelName, result, metadata.modelNumber, records)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun announce(address: MacAddress, deviceName: String, result: FirmwareCheck.Matched,
        primaryModel: String, records: Map<String, FirmwareEndpointRecord>) {
        val tag = address.value
        if (!result.shouldAnnounce(primaryModel, records)) {
            // A sleeping case may still owe us a version. Keep its existing notice until we can compare again.
            if (result.asset.catalogId != "A3064" || records["A3122"].compareActiveBuild(result.build) != null)
                manager.cancel(tag, NOTIFICATION_ID)
            return
        }
        if (announced.getString(tag, null) == result.build || !enabled()) return

        val open = Intent(context, MainActivity::class.java)
            .setData(Uri.fromParts(FIRMWARE_URI, tag, null))
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val destination = PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_airpods)
            .setContentTitle(context.getString(R.string.firmware_notification_title))
            .setContentText(context.getString(R.string.firmware_notification_text, result.build, deviceName))
            .setContentIntent(destination)
            .setAutoCancel(true)
            .build()
        try {
            manager.notify(tag, NOTIFICATION_ID, notification)
            announced.edit { putString(tag, result.build) }
        } catch (_: SecurityException) {
            // Permission can be revoked while the catalog request is in flight.
        }
    }

    fun forget(address: MacAddress) {
        manager.cancel(address.value, NOTIFICATION_ID)
        announced.edit { remove(address.value) }
    }

    private fun enabled() = manager.areNotificationsEnabled() &&
        (manager.getNotificationChannel(CHANNEL)?.importance ?: NotificationManager.IMPORTANCE_NONE) !=
        NotificationManager.IMPORTANCE_NONE

    companion object {
        const val CHANNEL = "airpods_firmware_updates"
        private const val FIRMWARE_URI = "librepods-firmware"
        private const val NOTIFICATION_ID = 1
        private val CHECK_INTERVAL = TimeUnit.DAYS.toMillis(1)
        private val RETRY_INTERVAL = TimeUnit.MINUTES.toMillis(15)

        fun destination(intent: Intent?): MacAddress? = intent?.data
            ?.takeIf { it.scheme == FIRMWARE_URI }
            ?.schemeSpecificPart
            ?.let { runCatching { MacAddress(it) }.getOrNull() }
    }
}

private fun AppleMetadata.catalogVersion() = model.name to publicFirmware

internal fun FirmwareCheck.Matched.shouldAnnounce(
    primaryModel: String, records: Map<String, FirmwareEndpointRecord>,
): Boolean {
    if (asset.catalogId != "A3064") return this is FirmwareCheck.Available
    return listOf("A3063", "A3064", "A3122").any { model ->
        val record = records[model]
        val older = record.compareActiveBuild(build)?.let { it < 0 }
            ?: (model == primaryModel && this is FirmwareCheck.Available)
        older && record?.staged != build && !record.awaitsCaseVerification(build) &&
            !(record?.target == build && record.phase in setOf(FirmwareUpdatePhase.OFFERED,
                FirmwareUpdatePhase.TRANSFERRING, FirmwareUpdatePhase.PERSONALIZING))
    }
}
