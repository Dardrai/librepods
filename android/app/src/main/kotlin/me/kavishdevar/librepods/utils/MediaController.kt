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

@file:OptIn(ExperimentalEncodingApi::class)

package me.kavishdevar.librepods.utils

import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import kotlin.io.encoding.ExperimentalEncodingApi
import me.kavishdevar.librepods.core.devices.AppleSettings

// TODO: fragile play/pause, don't refactor unless needed. userPlayedMedia and iPaused etc. probably should not be here
object MediaController {
    private val conversationVolume = ConversationVolume()
    private var volumeTransition: Runnable? = null
    private var fitVolumeActive = false
    private var conversationAddress: String? = null
    private enum class ConversationPause { NONE, REQUESTED, PAUSED }
    private var conversationPause = ConversationPause.NONE
    private const val CONVERSATION_RELEASE_MS = 300L
    private var microphoneCaptureActive = false
    private val mediaAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
    private lateinit var audioManager: AudioManager
    var iPausedTheMedia = false
    var userPlayedTheMedia = false
    private val handler = Handler(Looper.getMainLooper())

    var pausedWhileTakingOver = false
    var pausedForOtherDevice = false

    private var lastSelfActionAt: Long = 0L
    private const val SELF_ACTION_IGNORE_MS = 800L
    private const val PLAYBACK_DEBOUNCE_MS = 300L
    private var lastPlaybackCallbackAt: Long = 0L
    private var lastKnownIsMusicActive: Boolean? = null

    private const val PAUSED_FOR_OTHER_DEVICE_CLEAR_MS = 500L
    private val clearPausedForOtherDeviceRunnable = Runnable {
        pausedForOtherDevice = false
        Log.d("MediaController", "Cleared pausedForOtherDevice after timeout, resuming normal playback monitoring")
    }

    var recentlyLostOwnership: Boolean = false

    private var lastPlayWithReplay: Boolean = false
    private var lastPlayTime: Long = 0L

    private var localMac: String? = null

    fun initialize(audioManager: AudioManager, localMac: String?) {
        this.localMac = localMac
        if (this::audioManager.isInitialized) {
            return
        }
        this.audioManager = audioManager
        Log.d("MediaController", "Initializing MediaController")

        audioManager.registerAudioPlaybackCallback(cb, null)
    }

    val cb = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            super.onPlaybackConfigChanged(configs)
            val now = SystemClock.uptimeMillis()
            val isActive = audioManager.isMusicActive
            observeConversationPlayback(isActive)
            Log.d("MediaController", "Playback config changed, iPausedTheMedia: $iPausedTheMedia, isActive: $isActive, pausedForOtherDevice: $pausedForOtherDevice, lastKnownIsMusicActive: $lastKnownIsMusicActive")

            if (!isActive && lastPlayWithReplay && now - lastPlayTime < 2500L) {
                Log.d("MediaController", "Music paused shortly after play with replay; retrying play")
                lastPlayWithReplay = false
                sendPlay()
                lastKnownIsMusicActive = true
                return
            }

            if (now - lastPlaybackCallbackAt < PLAYBACK_DEBOUNCE_MS) {
                Log.d("MediaController", "Ignoring playback callback due to debounce (${now - lastPlaybackCallbackAt}ms)")
                lastPlaybackCallbackAt = now
                return
            }
            lastPlaybackCallbackAt = now

            if (now - lastSelfActionAt < SELF_ACTION_IGNORE_MS) {
                Log.d("MediaController", "Ignoring playback callback because it's likely caused by our own action (${now - lastSelfActionAt}ms since last self-action)")
                lastKnownIsMusicActive = isActive
                return
            }

            Log.d("MediaController", "Configs received: ${configs?.size ?: 0} configurations")
            val currentActiveContentTypes = configs?.flatMap { config ->
                Log.d("MediaController", "Processing config: ${config}, audioAttributes: ${config.audioAttributes}")
                config.audioAttributes?.let { attrs ->
                    val contentType = attrs.contentType
                    Log.d("MediaController", "Config content type: $contentType")
                    listOf(contentType)
                } ?: run {
                    Log.d("MediaController", "Config has no audioAttributes")
                    emptyList()
                }
            }?.toSet() ?: emptySet()

            Log.d("MediaController", "Current active content types: $currentActiveContentTypes")

            val hasNewMusicOrMovie = currentActiveContentTypes.any { contentType ->
                contentType == android.media.AudioAttributes.CONTENT_TYPE_MUSIC ||
                contentType == android.media.AudioAttributes.CONTENT_TYPE_MOVIE
            }

            Log.d("MediaController", "Has new music or movie: $hasNewMusicOrMovie")

            if (pausedForOtherDevice) {
                handler.removeCallbacks(clearPausedForOtherDeviceRunnable)
                handler.postDelayed(clearPausedForOtherDeviceRunnable, PAUSED_FOR_OTHER_DEVICE_CLEAR_MS)

                if (isActive) {
                    Log.d("MediaController", "Detected play while pausedForOtherDevice; attempting to take over")
                    if (!recentlyLostOwnership && hasNewMusicOrMovie) {
                        pausedForOtherDevice = false
                        userPlayedTheMedia = true
                        if (!pausedWhileTakingOver) {
//                            TODO
//                            ServiceManager.getService()?.takeOver("music")
                        }
                    } else {
                        Log.d("MediaController", "Skipping take-over due to recent ownership loss or no new music/movie")
                    }
                } else {
                    Log.d("MediaController", "Still not active while pausedForOtherDevice; will clear state after timeout")
                }

                lastKnownIsMusicActive = isActive
                return
            }

            if (configs != null && !iPausedTheMedia) {
                if (localMac.isNullOrBlank()) return
//                ServiceManager.getService()?.aacpManager?.sendMediaInformataion(
//                    localMac,
//                    isActive
//                )
                Log.d("MediaController", "User changed media state themselves; will wait for ear detection pause before auto-play")
                handler.postDelayed({
                    userPlayedTheMedia = audioManager.isMusicActive
                    if (audioManager.isMusicActive) {
                        pausedForOtherDevice = false
                    }
                }, 7)
            }

            Log.d("MediaController", "pausedWhileTakingOver: $pausedWhileTakingOver")
            if (!pausedWhileTakingOver && isActive && hasNewMusicOrMovie) {
                if (lastKnownIsMusicActive != true) {
                    if (!recentlyLostOwnership) {
                        Log.d("MediaController", "Music/movie is active and not pausedWhileTakingOver; requesting takeOver")
//                        TODO
//                        ServiceManager.getService()?.takeOver("music")
                    } else {
                        Log.d("MediaController", "Skipping take-over due to recent ownership loss")
                    }
                }
            }

            lastKnownIsMusicActive = hasNewMusicOrMovie && isActive
        }
    }

    @Synchronized
    fun getMusicActive(): Boolean {
        return audioManager.isMusicActive
    }

    @Synchronized
    fun sendPlayPause() {
        if (audioManager.isMusicActive) {
            Log.d("MediaController", "Sending pause because music is active")
            sendPause()
        } else {
            Log.d("MediaController", "Sending play because music is not active")
            sendPlay()
        }
    }

    @Synchronized
    fun sendPreviousTrack() {
        Log.d("MediaController", "Sending previous track")
        audioManager.dispatchMediaKeyEvent(
            KeyEvent(
                KeyEvent.ACTION_DOWN,
                KeyEvent.KEYCODE_MEDIA_PREVIOUS
            )
        )
        audioManager.dispatchMediaKeyEvent(
            KeyEvent(
                KeyEvent.ACTION_UP,
                KeyEvent.KEYCODE_MEDIA_PREVIOUS
            )
        )
        lastSelfActionAt = SystemClock.uptimeMillis()
    }

    @Synchronized
    fun sendNextTrack() {
        Log.d("MediaController", "Sending next track")
        audioManager.dispatchMediaKeyEvent(
            KeyEvent(
                KeyEvent.ACTION_DOWN,
                KeyEvent.KEYCODE_MEDIA_NEXT
            )
        )
        audioManager.dispatchMediaKeyEvent(
            KeyEvent(
                KeyEvent.ACTION_UP,
                KeyEvent.KEYCODE_MEDIA_NEXT
            )
        )
        lastSelfActionAt = SystemClock.uptimeMillis()
    }

    @Synchronized
    fun sendPause(force: Boolean = false): Boolean {
        Log.d("MediaController", "Sending pause with iPausedTheMedia: $iPausedTheMedia, userPlayedTheMedia: $userPlayedTheMedia, isMusicActive: ${audioManager.isMusicActive}, force: $force")
        if ((audioManager.isMusicActive) && (!userPlayedTheMedia || force)) {
            audioManager.dispatchMediaKeyEvent(
                KeyEvent(
                    KeyEvent.ACTION_DOWN,
                    KeyEvent.KEYCODE_MEDIA_PAUSE
                )
            )
            audioManager.dispatchMediaKeyEvent(
                KeyEvent(
                    KeyEvent.ACTION_UP,
                    KeyEvent.KEYCODE_MEDIA_PAUSE
                )
            )
            iPausedTheMedia = true
            userPlayedTheMedia = false
            lastSelfActionAt = SystemClock.uptimeMillis()
            return true
        }
        return false
    }

    @Synchronized
    fun sendPlay(replayWhenPaused: Boolean = false, force: Boolean = false) {
        Log.d("MediaController", "Sending play with iPausedTheMedia: $iPausedTheMedia, replayWhenPaused: $replayWhenPaused, force: $force")
        if (replayWhenPaused) {
            lastPlayWithReplay = true
            lastPlayTime = SystemClock.uptimeMillis()
        }
        if (iPausedTheMedia || force) { // very creative, ik. thanks.
            Log.d("MediaController", "Sending play and setting userPlayedTheMedia to false")
            userPlayedTheMedia = false
            audioManager.dispatchMediaKeyEvent(
                KeyEvent(
                    KeyEvent.ACTION_DOWN,
                    KeyEvent.KEYCODE_MEDIA_PLAY
                )
            )
            audioManager.dispatchMediaKeyEvent(
                KeyEvent(
                    KeyEvent.ACTION_UP,
                    KeyEvent.KEYCODE_MEDIA_PLAY
                )
            )
            lastSelfActionAt = SystemClock.uptimeMillis()
        }
        if (!audioManager.isMusicActive) {
            Log.d("MediaController", "Setting iPausedTheMedia to false")
            iPausedTheMedia = false
        }
        if (pausedWhileTakingOver) {
            Log.d("MediaController", "Setting pausedWhileTakingOver to false")
            pausedWhileTakingOver = false
        }
    }

    @Synchronized
    fun setMicrophoneCaptureActive(active: Boolean) {
        microphoneCaptureActive = active
        if (active) conversationVolume.owner?.let { cancelConversation(it) }
    }

    @Synchronized
    private fun observeConversationPlayback(active: Boolean) {
        if (conversationPause == ConversationPause.REQUESTED && !active) {
            conversationPause = ConversationPause.PAUSED
        } else if (conversationPause == ConversationPause.PAUSED && active) {
            // Playback was restarted independently. A later manual pause must stay paused.
            clearConversationPause()
        }
    }

    private fun clearConversationPause() {
        if (conversationPause != ConversationPause.NONE) iPausedTheMedia = false
        conversationPause = ConversationPause.NONE
    }

    @Synchronized
    fun startSpeaking(stage: Int, owner: Any, address: String, settings: AppleSettings) {
        if (fitVolumeActive || microphoneCaptureActive || !settings.validConversationLevels() ||
            audioManager.mode != AudioManager.MODE_NORMAL) return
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
        if (!conversationVolume.pauseOnly) clearConversationPause()
        if (first && conversationVolume.pauseOnly && conversationPause == ConversationPause.NONE &&
            sendPause(force = true)) {
            conversationPause = ConversationPause.REQUESTED
        }
        runVolumeTransition(owner)
    }

    @Synchronized
    fun stopSpeaking(owner: Any, canResume: () -> Boolean) {
        if (!conversationVolume.owns(owner) || !conversationVolume.speaking) return
        if (!isMediaRoute(conversationAddress)) {
            cancelConversation(owner, restoreVolume = false)
            return
        }
        conversationVolume.end(audioManager.getStreamVolume(AudioManager.STREAM_MUSIC), owner)
        // Let adjacent phrases share one pause and one baseline. Duplicate terminal
        // reports cannot push the release later, and a fresh start cancels it.
        runVolumeTransition(owner, CONVERSATION_RELEASE_MS, canResume)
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
        val current = runCatching { audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrNull()
        val restore = conversationVolume.cancel(current ?: -1, owner,
            restoreAllowed = restoreVolume && current != null && isMediaRoute(conversationAddress))
        restore?.let {
            runCatching {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC,
                    it.coerceAtMost(audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)), 0)
            }.onFailure { error -> Log.w("MediaController", "Could not restore conversation volume", error) }
        }
        conversationAddress = null
        clearConversationPause()
    }

    @Synchronized
    internal fun withIdleMediaVolume(action: () -> Unit): Boolean {
        if (fitVolumeActive || microphoneCaptureActive || conversationVolume.speaking || volumeTransition != null) return false
        action()
        return true
    }

    // Reserve alongside volume repair and conversation ducking, without holding the monitor during playback.
    internal suspend fun <T> withFitVolume(action: suspend () -> T): T? {
        if (!withIdleMediaVolume { fitVolumeActive = true }) return null
        try {
            return action()
        } finally {
            synchronized(this) { fitVolumeActive = false }
        }
    }

    internal fun isMediaRoute(address: String?): Boolean = address != null && runCatching {
        audioManager.getAudioDevicesForAttributes(mediaAttributes).singleOrNull()?.address
            ?.equals(address, ignoreCase = true) == true
    }.getOrDefault(false)

    private fun runVolumeTransition(owner: Any, delayMs: Long = 0L, canResume: () -> Boolean = { false }) {
        volumeTransition?.let(handler::removeCallbacks)
        volumeTransition = object : Runnable {
            override fun run() = synchronized(this@MediaController) {
                if (volumeTransition !== this) return@synchronized
                if (!isMediaRoute(conversationAddress)) {
                    cancelConversation(owner, restoreVolume = false)
                    return@synchronized
                }
                try {
                    if (conversationPause != ConversationPause.NONE) {
                        observeConversationPlayback(audioManager.isMusicActive)
                        if (!conversationVolume.speaking) {
                            if (conversationPause == ConversationPause.PAUSED &&
                                audioManager.mode == AudioManager.MODE_NORMAL && canResume()) sendPlay()
                            clearConversationPause()
                        }
                    }
                    val next = conversationVolume.step(audioManager.getStreamVolume(AudioManager.STREAM_MUSIC), owner)
                    if (next != null) {
                        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0)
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
