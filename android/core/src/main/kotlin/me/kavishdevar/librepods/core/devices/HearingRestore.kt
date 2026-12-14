/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.devices

import kotlinx.coroutines.CancellationException
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommand
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier.HPS_GAIN_SWIPE
import me.kavishdevar.librepods.core.bluetooth.att.ATTHandle

/** Restore only changed, understood records. Never write enrollment or eligibility.
 * Each write consumes one freshly compared baseline and requires a new readback. */
internal class HearingRestore(
    private val saved: HearingBackup,
    private val reviewed: HearingBackup,
) {
    internal class Step(
        val field: HearingChange,
        val bytes: ByteArray,
        val handle: ATTHandle? = null,
    )

    private fun next(live: HearingBackup, changes: Set<HearingChange>): Step {
        fun transparency() = Step(HearingChange.TRANSPARENCY, saved.transparency.copyOf(), ATTHandle.TRANSPARENCY)
        return when {
            // Disable a conflicting processor before restoring the other one.
            live.custom && !saved.custom -> transparency()
            live.active && !saved.active -> Step(HearingChange.ACTIVATION, saved.hearing.copyOf())
            HearingChange.FITTING in changes -> Step(HearingChange.FITTING,
                saved.fitting.copyOf().apply { this[2] = 0x64 }, ATTHandle.HEARING_AID)
            HearingChange.SOURCE in changes -> Step(HearingChange.SOURCE, saved.source.copyOf())
            HearingChange.DESTINATIONS in changes || HearingChange.CURVES in changes -> {
                // In clinical mode edit just the two destination flags. Legacy PME uses
                // selector 2 for a full write even when the reported enrollment is 0.
                val packet = if (live.shared) live.pme.copyOf().also { saved.pme.copyInto(it, 10, 10, 12) }
                    else saved.pme.copyOf().apply { this[9] = 2 }
                Step(HearingChange.DESTINATIONS, packet)
            }
            HearingChange.ACTIVATION in changes -> Step(HearingChange.ACTIVATION, saved.hearing.copyOf())
            HearingChange.TRANSPARENCY in changes -> transparency()
            else -> Step(HearingChange.GAIN_SWIPE, byteArrayOf(4, 0, 4, 0, 9, 0) +
                ControlCommand(HPS_GAIN_SWIPE, byteArrayOf(requireNotNull(saved.gain))).toAACPPayload())
        }
    }

    suspend fun run(
        read: suspend () -> HearingBackup?,
        apply: suspend (HearingBackup, Step) -> Boolean,
    ): HearingRestoreResult {
        var attempted = false
        fun failed() = if (attempted) HearingRestoreResult.PARTIAL else HearingRestoreResult.RECHECK
        try {
            var live = read() ?: return failed()
            if (reviewed.changesFrom(live).isNotEmpty()) return failed()
            val sent = mutableSetOf<HearingChange>()
            while (true) {
                val changes = saved.changesFrom(live)
                if (changes.isEmpty()) return if (attempted) HearingRestoreResult.RESTORED else HearingRestoreResult.RECHECK
                if (!saved.restorableFrom(live)) return failed()
                val step = next(live, changes)
                if (!sent.add(step.field)) return failed()
                attempted = true
                if (!apply(live, step)) return failed()
                val after = read() ?: return failed()
                val changed = after.changesFrom(live)
                // Switching sources can reveal or hide the legacy curves. Never interpret a
                // zero snapshot under the shared source as a command to clear those curves.
                val allowed = when (step.field) {
                    HearingChange.SOURCE -> setOf(step.field, HearingChange.CURVES)
                    HearingChange.DESTINATIONS -> if (live.shared) setOf(step.field)
                        else setOf(step.field, HearingChange.CURVES)
                    else -> setOf(step.field)
                }
                val remaining = saved.changesFrom(after)
                // A source switch may reveal previously hidden curves. Those bytes were
                // unavailable for review, so don't overwrite them on this confirmation.
                if (changed.isEmpty() || !allowed.containsAll(changed) || step.field in remaining ||
                    step.field == HearingChange.SOURCE && HearingChange.CURVES in remaining) return failed()
                live = after
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return failed()
        }
    }
}
