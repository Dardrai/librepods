/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package me.kavishdevar.librepods.utils

import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import me.kavishdevar.librepods.core.devices.AppleSettings

object MediaController {
    private val conversationVolume = ConversationVolume()
    private var volumeTransition: Runnable? = null
    private var volumeReserved = false
    private var conversationAddress: String? = null
    private enum class ConversationPause { NONE, REQUESTED, PAUSED }
    private var conversationPause = ConversationPause.NONE
    private var pauseDeadline = 0L
    private const val PAUSE_ACK_MS = 750L
    private const val CONVERSATION_RELEASE_MS = 300L
    private var microphoneCaptureActive = false
    private val mediaAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
    private lateinit var audioManager: AudioManager
    private val handler = Handler(Looper.getMainLooper())

    fun initialize(audioManager: AudioManager) {
        if (this::audioManager.isInitialized) return
        this.audioManager = audioManager
        audioManager.registerAudioPlaybackCallback(cb, null)
    }

    internal val cb = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            observeConversationPlayback(audioManager.isMusicActive)
        }
    }

    private fun sendMediaKey(key: Int) {
        audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
        audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
    }

    @Synchronized
    fun setMicrophoneCaptureActive(active: Boolean) {
        microphoneCaptureActive = active
        if (active) conversationVolume.owner?.let { cancelConversation(it) }
    }

    @Synchronized
    private fun observeConversationPlayback(active: Boolean) {
        if (conversationPause == ConversationPause.REQUESTED) {
            // An ignored media key must not turn a later manual stop into our pause.
            if (SystemClock.elapsedRealtime() >= pauseDeadline) conversationPause = ConversationPause.NONE
            else if (!active) conversationPause = ConversationPause.PAUSED
        } else if (conversationPause == ConversationPause.PAUSED && active) {
            // Playback was restarted independently. A later manual pause must stay paused.
            conversationPause = ConversationPause.NONE
        }
    }

    @Synchronized
    fun startSpeaking(stage: Int, owner: Any, address: String, settings: AppleSettings,
        stillCurrent: () -> Boolean = { true }) {
        if (volumeReserved || microphoneCaptureActive) return
        if (!settings.validConversationLevels() || audioManager.mode != AudioManager.MODE_NORMAL) return
        if (stage !in 1..3 || (stage != 1 && (!conversationVolume.owns(owner) || !conversationVolume.speaking))) return
        // An event from another connected pair must not retire the selected pair's fade.
        if (!isMediaRoute(address)) {
            cancelConversation(owner, restoreVolume = false)
            return
        }
        if (!conversationVolume.owns(owner)) {
            conversationVolume.owner?.let { cancelConversation(it, restoreVolume = false) }
        }
        val first = !conversationVolume.speaking
        // Speech is also reported during silent sensor checks and with the player idle.
        if (first && conversationPause == ConversationPause.NONE && !audioManager.isMusicActive) return
        if (!conversationVolume.begin(audioManager.getStreamVolume(AudioManager.STREAM_MUSIC),
            audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC), settings.conversationAwarenessVolume,
            settings.relativeConversationAwarenessVolumeEnabled, stage, owner,
            reducedPercent = settings.conversationAwarenessReducedVolume,
            pauseMusic = settings.conversationAwarenessPauseMusicEnabled)) return
        conversationAddress = address
        if (!conversationVolume.pauseOnly) conversationPause = ConversationPause.NONE
        if (first && conversationVolume.pauseOnly && conversationPause == ConversationPause.NONE) {
            if (!audioManager.isMusicActive || !isMediaRoute(address) || !stillCurrent()) {
                cancelConversation(owner, restoreVolume = false)
                return
            }
            pauseDeadline = SystemClock.elapsedRealtime() + PAUSE_ACK_MS
            conversationPause = ConversationPause.REQUESTED
            sendMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
        }
        runVolumeTransition(owner, stillCurrent)
    }

    @Synchronized
    fun stopSpeaking(owner: Any, stillCurrent: () -> Boolean = { true }, canResume: () -> Boolean) {
        if (!conversationVolume.owns(owner) || !conversationVolume.speaking) return
        if (!isMediaRoute(conversationAddress)) {
            cancelConversation(owner, restoreVolume = false)
            return
        }
        conversationVolume.end(audioManager.getStreamVolume(AudioManager.STREAM_MUSIC), owner)
        // Let adjacent phrases share one pause and one baseline. Duplicate terminal
        // reports cannot push the release later, and a fresh start cancels it.
        runVolumeTransition(owner, stillCurrent, CONVERSATION_RELEASE_MS, canResume)
    }

    @Synchronized
    fun retireConversationForCall() {
        conversationVolume.owner?.let { cancelConversation(it) }
    }

    /** Retiring a transport must never resume media or restore another route's volume. */
    @Synchronized
    fun cancelConversation(owner: Any, restoreVolume: Boolean = true) {
        if (!conversationVolume.owns(owner)) return
        volumeTransition?.let(handler::removeCallbacks)
        volumeTransition = null
        conversationPause = ConversationPause.NONE
        val current = runCatching { audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(-1)
        val allowed = restoreVolume && current >= 0 && isMediaRoute(conversationAddress)
        if (allowed && conversationVolume.waitForCancellation(current, owner)) {
            volumeTransition = object : Runnable {
                override fun run() = synchronized(this@MediaController) {
                    if (volumeTransition === this) cancelConversation(owner)
                }
            }.also { handler.postDelayed(it, 50) }
            return
        }
        val restore = conversationVolume.cancel(current, owner, restoreAllowed = allowed)
        restore?.let {
            runCatching {
                val maximum = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                if (audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) == current && isMediaRoute(conversationAddress)) {
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, it.coerceAtMost(maximum), 0)
                }
            }.onFailure { error -> Log.w("MediaController", "Could not restore conversation volume", error) }
        }
        conversationAddress = null
    }

    // Exclude other volume writers while the repair or test runs. Playback callbacks
    // must still be able to take the monitor during Binder waits and repair ramps.
    private inline fun <T> withVolumeReservation(action: () -> T): T? {
        synchronized(this) {
            if (volumeReserved || microphoneCaptureActive) return null
            if (conversationVolume.speaking || volumeTransition != null) return null
            volumeReserved = true
        }
        try {
            return action()
        } finally {
            synchronized(this) { volumeReserved = false }
        }
    }

    internal fun withIdleMediaVolume(action: () -> Unit) = withVolumeReservation(action) != null

    internal suspend fun <T> withFitVolume(action: suspend () -> T): T? = withVolumeReservation { action() }

    internal fun isMediaRoute(address: String?): Boolean = address != null && runCatching {
        audioManager.getAudioDevicesForAttributes(mediaAttributes).singleOrNull()?.address
            ?.equals(address, ignoreCase = true) == true
    }.getOrDefault(false)

    private fun updateConversationPause(canResume: () -> Boolean, stillCurrent: () -> Boolean) {
        if (conversationPause == ConversationPause.NONE) return
        observeConversationPlayback(audioManager.isMusicActive)
        // A short phrase can end before the player finishes processing Pause.
        if (conversationVolume.speaking || conversationPause == ConversationPause.REQUESTED) return
        val pausedByApp = conversationPause == ConversationPause.PAUSED
        conversationPause = ConversationPause.NONE
        if (!pausedByApp || audioManager.mode != AudioManager.MODE_NORMAL || !canResume()) return
        if (isMediaRoute(conversationAddress) && stillCurrent()) {
            sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
        }
    }

    private fun runVolumeTransition(owner: Any, stillCurrent: () -> Boolean, delayMs: Long = 0L,
        canResume: () -> Boolean = { false }) {
        volumeTransition?.let(handler::removeCallbacks)
        volumeTransition = object : Runnable {
            override fun run() = synchronized(this@MediaController) {
                if (volumeTransition !== this) return@synchronized
                try {
                    val current = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                    // The active output can change while the volume read is in flight.
                    if (!isMediaRoute(conversationAddress)) {
                        cancelConversation(owner, restoreVolume = false)
                        return@synchronized
                    }
                    if (!stillCurrent()) {
                        cancelConversation(owner)
                        return@synchronized
                    }
                    updateConversationPause(canResume, stillCurrent)
                    val next = conversationVolume.step(current, owner)
                    if (next != null) {
                        runCatching { audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0) }
                            .onFailure { Log.w("MediaController", "Checking volume after failed write", it) }
                        // Confirm synchronous changes now so a subsequent user mute always wins.
                        conversationVolume.observe(audioManager.getStreamVolume(AudioManager.STREAM_MUSIC), owner)
                    }
                    if (next != null || conversationVolume.awaitingReadback ||
                        conversationPause == ConversationPause.REQUESTED) {
                        handler.postDelayed(this, 50)
                    } else if (conversationVolume.speaking) {
                        // Keep observing manual volume and route changes after reaching the ducked level.
                        handler.postDelayed(this, 250)
                    } else {
                        volumeTransition = null
                    }
                } catch (error: RuntimeException) {
                    Log.w("MediaController", "Could not adjust conversation volume", error)
                    cancelConversation(owner, restoreVolume = false)
                }
            }
        }.also { handler.postDelayed(it, delayMs) }
    }
}
