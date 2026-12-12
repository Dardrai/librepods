/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

import me.kavishdevar.librepods.BuildConfig
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AppleMetadata

/** Pure receiver admission/math; native prerequisite probes do not apply this policy. */
internal object NativeGameModePolicy {
    val TARGET_RANGE_MS = 15..60
    const val DEFAULT_TARGET_MS = 60
    const val RESTORE_TARGET_MS = 150
    const val REPORT_WINDOW_MS = 2_000L
    // Pro 3 shipped with major 8. Missing display metadata still requires live route and timing checks.
    fun supportsReceiver(metadata: AppleMetadata) =
        metadata.model == AirPodsModel.AIRPODS_PRO_3 && (metadata.firmwareMajor ?: 8) >= 8

    fun configuredTargetMs(targetMs: Int?) =
        targetMs?.takeIf { !BuildConfig.GAME_RECEIVER_TARGET_LOCKED && it in TARGET_RANGE_MS } ?: BuildConfig.GAME_RECEIVER_TARGET_MS
    data class Owner(val peer: List<Int>, val mediaGeneration: Long, val controlSession: Long)
    data class Host(val peer: List<Int>, val mediaGeneration: Long, val startedMs: Long,
        val delaySerial: Long, val delayReceivedMs: Long, val delayTenths: Int,
        val reporting: Boolean, val encoderReady: Boolean, val flushReady: Boolean,
        val clockReady: Boolean, val streaming: Boolean, val scoOrMicrophone: Boolean,
        val delayReceivedNs: Long = delayReceivedMs * 1_000_000)
    data class Clock(val intervalTenths: Int, val driftMs: Int)
    private fun owns(expected: Owner, session: Long, host: Host) = expected.controlSession > 0 &&
        session == expected.controlSession && expected.mediaGeneration > 0 &&
        host.mediaGeneration == expected.mediaGeneration && expected.peer == host.peer &&
        expected.peer.size == 6 && expected.peer.all { it in 0..255 } && expected.peer.any { it != 0 }
    private fun ready(host: Host) = host.reporting && host.encoderReady && host.flushReady &&
        host.clockReady && !host.scoOrMicrophone
    const val SETTLE_MS = 500L
    fun warm(expected: Owner, session: Long, host: Host, nowMs: Long) =
        owns(expected, session, host) && ready(host) && host.streaming &&
            nowMs >= host.startedMs && nowMs - host.startedMs >= SETTLE_MS
    fun canApply(expected: Owner, session: Long, host: Host, nowMs: Long, targetMs: Int = DEFAULT_TARGET_MS) =
        warm(expected, session, host, nowMs) &&
        // Zero timing can survive a prior stream/app. The owned target still needs a fresh valid report before activation.
        canTarget(host, targetMs, nowMs)
    fun canTarget(host: Host, targetMs: Int, nowMs: Long): Boolean {
        if (targetMs !in TARGET_RANGE_MS || host.delayTenths !in 0..65534) return false
        // AVDTP can retain a single-digit delay across Start, or for minutes within a stream.
        // An expired report can admit a new target write. Activation still needs its own report.
        return host.delayTenths == 0 || host.delayTenths >= targetMs * 10 ||
            (host.delaySerial > 0 && host.delayReceivedMs in 1..nowMs &&
                nowMs - host.delayReceivedMs > REPORT_WINDOW_MS)
    }
    // Cleanup keeps its original owner even after Stop/SCO makes application inadmissible.
    fun canRestore(expected: Owner, session: Long, host: Host) = owns(expected, session, host)
    private fun reportInWindow(host: Host, beforeSerial: Long, sentMs: Long, sentNs: Long, nowMs: Long) =
        host.delaySerial > 0 && host.delaySerial > beforeSerial && host.delayReceivedMs in sentMs..nowMs &&
            // The native receipt can arrive on time while the controller is between polls.
            host.delayReceivedNs >= sentNs && host.delayReceivedNs - sentNs <= REPORT_WINDOW_MS * 1_000_000

    fun freshZero(expected: Owner, host: Host, beforeSerial: Long, write: GameTargetWrite, nowMs: Long) =
        host.delayTenths == 0 && warm(expected, expected.controlSession, host, nowMs) &&
            reportInWindow(host, beforeSerial, write.observedAfterMs, write.observedAfterNs, nowMs)

    fun freshRestoreReport(expected: Owner, session: Long, host: Host, beforeSerial: Long, sentMs: Long, nowMs: Long,
        sentNs: Long = sentMs * 1_000_000) =
        owns(expected, session, host) && host.reporting && reportInWindow(host, beforeSerial, sentMs, sentNs, nowMs) &&
            clock(host.delayTenths, RESTORE_TARGET_MS) != null
    fun freshReport(expected: Owner, session: Long, host: Host, beforeSerial: Long, sentMs: Long, nowMs: Long,
        sentNs: Long = sentMs * 1_000_000) =
        owns(expected, session, host) && ready(host) && reportInWindow(host, beforeSerial, sentMs, sentNs, nowMs) &&
            host.delayTenths in 1..65534
    fun clock(reportTenths: Int, targetMs: Int): Clock? {
        if (reportTenths !in 1..65534 || (targetMs !in TARGET_RANGE_MS && targetMs != RESTORE_TARGET_MS)) return null
        val report = reportTenths / 10
        // As on the Pico, don't undo a full normal refill by slowing the
        // sender as soon as the user-selected Game Mode target is confirmed.
        if (targetMs in TARGET_RANGE_MS && report > targetMs) return Clock(10, 0)
        var difference = kotlin.math.abs(report - targetMs)
        if (difference > 10 && targetMs != RESTORE_TARGET_MS) difference -= 10
        // Bound actual clock work, not the hypothetical drift on the no-work path.
        if (difference > 500) return null
        return Clock(if (report > targetMs) 11 else if (report < targetMs) 9 else 10, difference)
    }
}
