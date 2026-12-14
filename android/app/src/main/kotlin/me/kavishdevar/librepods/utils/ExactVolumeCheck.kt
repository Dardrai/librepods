/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import androidx.annotation.RequiresApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.kavishdevar.librepods.BuildConfig

/** A silent check. The Bluetooth process owns both changes and the restoration deadline. */
internal object ExactVolumeCheck {
    private const val CANCEL = 0
    private const val START = 1
    private const val READ = 2

    sealed interface Result {
        data object Blocked : Result
        data object Changed : Result
        data object Unconfirmed : Result
        data class Restored(val original: Int, val lower: Int, val exact: Boolean) : Result
    }

    @RequiresApi(36)
    suspend fun run(context: Context, address: String, owns: () -> Boolean, requested: Int?): Result {
        if (!BuildConfig.HEARING_BENCH) return Result.Blocked
        val audio = context.getSystemService(AudioManager::class.java) ?: return Result.Blocked
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
        val media = AudioManager.STREAM_MUSIC
        return MediaController.withFitVolume {
            val level = audio.getStreamVolume(media)
            val target = audio.getAudioDevicesForAttributes(attributes).singleOrNull()
                ?: return@withFitVolume Result.Blocked
            fun ready(): Boolean {
                if (!owns() || level <= 0 || audio.isVolumeFixed || audio.isStreamMute(media) ||
                    audio.getStreamVolume(media) != level || audio.mode != AudioManager.MODE_NORMAL ||
                    audio.isMusicActive || audio.activePlaybackConfigurations.isNotEmpty() ||
                    audio.activeRecordingConfigurations.isNotEmpty()) return false
                val output = audio.getAudioDevicesForAttributes(attributes).singleOrNull() ?: return false
                return output.id == target.id && EarTipFitPlayer.expectedRoute(output.type, output.address, address)
            }
            if (!ready()) return@withFitVolume Result.Blocked
            val peer = address.split(':').map { it.toInt(16).toByte() }.toByteArray()
            val client = NativeGameTransportClient.get(context.applicationContext)
            val query = client.query()
            val server = query.server?.takeIf { query.successful } ?: return@withFitVolume Result.Blocked
            exchange(::ready, requested) { action ->
                client.exactVolume(peer, action, server, requested.takeIf { action == START })
                    .takeIf { it.successful && it.server == server }?.values
            }
        } ?: Result.Blocked
    }

    // Only the two exact, acknowledged values can produce a successful round trip.
    internal fun terminal(values: LongArray?, requested: Int? = null): Result? {
        if (values == null || values.size != 5 || values.any { it !in -1L..127L }) return Result.Unconfirmed
        val (state, before, temporary, set, restored) = values
        return when (state) {
            in 1L..4L -> null
            5L, 9L -> {
                if (before !in 2L..127L || temporary !in 1L until before ||
                    temporary != (requested?.toLong() ?: (before - 1)) || restored != before ||
                    (state == 5L && set != temporary)) Result.Unconfirmed
                else Result.Restored(before.toInt(), temporary.toInt(), exact = state == 5L)
            }
            6L -> Result.Blocked
            7L -> Result.Changed
            else -> Result.Unconfirmed
        }
    }

    internal suspend fun exchange(ready: () -> Boolean, requested: Int? = null,
                                  request: suspend (Int) -> LongArray?): Result {
        currentCoroutineContext().ensureActive()
        if (!ready()) return Result.Blocked
        var finished = false
        try {
            val result = withTimeoutOrNull(6_000) {
                var response = terminal(request(START), requested)
                while (response == null) {
                    delay(100)
                    if (!ready()) return@withTimeoutOrNull Result.Unconfirmed
                    response = terminal(request(READ), requested)
                }
                response
            } ?: Result.Unconfirmed
            if (result is Result.Restored && !ready()) return Result.Unconfirmed
            finished = result != Result.Unconfirmed
            return result
        } finally {
            // A lost start reply can still mean the temporary change reached the buds.
            // Never send another start or issue a volume write from Android's slider.
            if (!finished) withContext(NonCancellable) {
                withTimeoutOrNull(1_500) { request(CANCEL) }
            }
        }
    }
}
