/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

/** Counters last for one foreground observation. Ear and feature values belong to the current route. */
data class WearLive(
    val role: Int? = null,
    val primaryGeneration: Long = 0,
    val serviceCount: Int = 0,
    val wear: WearTelemetry? = null,
    val primary: Int? = null,
    val secondary: Int? = null,
    val notices: Int = 0,
    val repeats: Int = 0,
    val stages: Int = 0,
    val contexts: Int = 0,
    val flag: Int? = null,
    val gate: Int? = null,
    val gateQuery: WearQuery = WearQuery.READY,
    val inputs: Int = 0,
    val candidates: Int = 0,
    val reports: Int = 0,
    val reads: Int = 0,
    val replies: Int = 0,
)

/** Called from the control reader and the foreground observer. Never acquire either transport lock here. */
internal class WearEvents(private val follow: Boolean) {
    private var signals = WearLive()
    private var route: StemRoute.Primary? = null
    private var pendingAt: Long? = null
    private var nextAllowed = 0L

    @Synchronized fun note(packet: ByteArray, owner: StemRoute.Primary, now: Long) {
        if (!validAacpMessage(packet)) return
        val event = ContextTimeline.decode(packet, now) ?: return
        sync(owner)
        val old = signals
        signals = when (event.kind) {
            SignalKind.ACTIVITY -> old.copy(stages = old.stages + 1)
            SignalKind.CONTEXT -> old.copy(contexts = old.contexts + 1, flag = event.value)
            SignalKind.WEAR -> {
                // A repeated OUT/OUT can accompany DETECTING -> TABLETOP. Coalesce only close bursts.
                if (follow && owner.role != null && !owner.inCase) pendingAt = now
                val repeat = old.primary == event.value && old.secondary == event.secondary
                old.copy(primary = event.value, secondary = event.secondary, notices = old.notices + 1,
                    repeats = old.repeats + if (repeat) 1 else 0)
            }
            else -> old
        }
    }

    private fun sync(owner: StemRoute.Primary) {
        if (route === owner) return
        route = owner
        pendingAt = null
        signals = signals.copy(role = owner.role, primaryGeneration = owner.generation,
            primary = null, secondary = null, flag = null)
    }

    @Synchronized fun snapshot(owner: StemRoute.Primary): WearLive {
        sync(owner)
        return signals
    }

    @Synchronized fun cancel() { pendingAt = null }

    @Synchronized fun takeDue(owner: StemRoute.Primary, now: Long): Boolean {
        sync(owner)
        val at = pendingAt ?: return false
        if (now - at < 300 || now < nextAllowed) return false
        pendingAt = null
        if (now - at >= 2_000) return false
        nextAllowed = now + 1_000
        return true
    }
}
