/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

internal data class EldEncoderHealth(val peer: List<Int>, val generation: Long, val failed: Boolean) {
    companion object {
        fun fromNative(values: LongArray?): EldEncoderHealth? {
            if (values == null || values.size != 8) return null
            if (values[0] <= 0 || values[1] !in 0L..1L) return null
            val peer = List(6) { index ->
                val byte = values[index + 2]
                if (byte !in 0L..255L) return null
                byte.toInt()
            }
            if (peer.all { it == 0 }) return null
            return EldEncoderHealth(peer, values[0], values[1] == 1L)
        }
    }
}

/** Only owns a fallback decision; the existing Bluetooth stack remains the audio owner. */
internal class EldFailurePolicy(private val read: () -> EldEncoderHealth?) {
    data class Owner(val peer: List<Int>, val generation: Long, val epoch: Long, val target: Any)
    data class Candidate(val peer: List<Int>, val epoch: Long, val target: Any)
    private var selection: Pair<List<Int>, Any>? = null
    private val codecs = mutableMapOf<List<Int>, Int>()
    private val connected = mutableSetOf<List<Int>>()
    private var epoch = 0L
    private var lastAttemptedGeneration = 0L
    private var retired: Candidate? = null
    private var retiredGeneration = 0L
    private var latestHealthGeneration = 0L
    var owner: Owner? = null
        private set

    @Synchronized fun selected(peer: List<Int>?, target: Any?) {
        val next = peer?.takeIf(::validPeer)?.let { if (target == null) null else it.toList() to target }
        if (next != selection) { selection = next; epoch++; owner = null }
        refresh()
    }
    @Synchronized fun codec(peer: List<Int>, type: Int) {
        if (selection?.first == peer && codecs[peer] != type) { epoch++; retired = null }
        if (validPeer(peer)) codecs[peer.toList()] = type
        refresh()
    }
    @Synchronized fun changed() { refresh() }
    @Synchronized fun connected(peer: List<Int>) { if (validPeer(peer)) connected.add(peer.toList()); refresh() }
    @Synchronized fun candidate(): Candidate? = selection?.takeIf {
        it.first in connected && codecs[it.first] == EldCodecIdentity.MODULE_CODEC_ID
    }?.let { Candidate(it.first, epoch, it.second) }?.takeUnless { it == retired }
    @Synchronized fun retire(expected: Candidate) { if (candidate() == expected) {
        retired = expected; retiredGeneration = runCatching(read).getOrNull()?.generation ?: 0; owner = null
    } }
    @Synchronized fun resumed(peer: List<Int>) { if (selection?.first == peer) retired = null; refresh() }
    @Synchronized fun disconnected(peer: List<Int>) {
        codecs.remove(peer)
        connected.remove(peer)
        if (selection?.first == peer) { selection = null; epoch++; owner = null }
    }
    @Synchronized fun clear() { selection = null; codecs.clear(); connected.clear(); epoch++; owner = null }

    @Synchronized fun protectsHealthyEld(peer: List<Int>, target: Any): Boolean {
        if (selection != (peer to target) || peer !in connected ||
            codecs[peer] != EldCodecIdentity.MODULE_CODEC_ID) return false
        val health = runCatching(read).getOrNull() ?: return false
        if (health.generation < latestHealthGeneration) return false
        latestHealthGeneration = maxOf(latestHealthGeneration, health.generation)
        return validPeer(peer) && health.peer == peer && health.generation > lastAttemptedGeneration && !health.failed
    }

    private fun refresh(): EldEncoderHealth? {
        val health = runCatching(read).getOrNull()
        if (health != null) latestHealthGeneration = maxOf(latestHealthGeneration, health.generation)
        if (health != null && health.generation > retiredGeneration && health.peer == selection?.first) retired = null
        val selected = candidate()
        val fresh = health != null && health.generation == latestHealthGeneration &&
            health.generation > lastAttemptedGeneration
        owner = if (fresh && selected != null && health.peer == selected.peer)
            Owner(selected.peer, health.generation, selected.epoch, selected.target) else null
        return health
    }
    @Synchronized fun current(expected: Owner): Boolean {
        val health = runCatching(read).getOrNull()
        if (health == null) return false
        return selection == (expected.peer to expected.target) && epoch == expected.epoch &&
            codecs[expected.peer] == EldCodecIdentity.MODULE_CODEC_ID && health.peer == expected.peer &&
            health.generation == expected.generation && health.failed
    }
    /** A missed or changing health sample must not consume this generation's one fallback. */
    @Synchronized fun poll(pending: Candidate): Owner? {
        if (candidate() != pending || refresh()?.failed != true) return null
        val expected = owner ?: return null
        if (!current(expected)) return null
        lastAttemptedGeneration = expected.generation
        retired = pending
        retiredGeneration = expected.generation
        owner = null
        return expected
    }
    private fun validPeer(peer: List<Int>) = peer.size == 6 && peer.all { it in 0..255 } && peer.any { it != 0 }
}
