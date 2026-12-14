/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.data.apple.BuddyState
import me.kavishdevar.librepods.core.devices.AppleState
import me.kavishdevar.librepods.presentation.viewmodel.AppleViewModel
import kotlin.math.roundToInt

private data class MotionRates(val requested: Int, val received: Int, val fresh: Int?, val submitted: Int?)

/** Sample existing counters only while visible. No new sensor owner, transport reads or per-pose UI updates. */
@Composable
internal fun motionReadings(viewModel: AppleViewModel, state: AppleState): String? {
    val config = state.sensorStreamingConfig?.let { stringResource(R.string.motion_sensor_setting, it) }
    if (state.headTrackingState != BuddyState.ACTIVE) return config
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var rates by remember(viewModel, state.controlSession, state.budRoleRaw) { mutableStateOf<MotionRates?>(null) }
    LaunchedEffect(lifecycle, viewModel, state.controlSession, state.budRoleRaw) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            rates = null
            var source = viewModel.motionDelivery()
            var poses = viewModel.headTrackingController?.poseDelivery()
            var at = SystemClock.elapsedRealtimeNanos()
            while (isActive) {
                delay(1_000)
                val next = viewModel.motionDelivery()
                val sent = viewModel.headTrackingController?.poseDelivery()
                val now = SystemClock.elapsedRealtimeNanos()
                val elapsed = now - at
                val received = next?.rateSince(source, elapsed)
                rates = if (next != null && received != null && next.requestedIntervalUs > 0) {
                    MotionRates((1e6 / next.requestedIntervalUs).roundToInt(), received,
                        next.freshRateSince(source, elapsed)?.takeIf { it != received }, sent?.rateSince(poses, elapsed))
                } else null
                source = next
                poses = sent
                at = now
            }
        }
    }
    val value = rates ?: return config
    return listOfNotNull(stringResource(R.string.motion_report_rates, value.requested, value.received),
        value.fresh?.let { stringResource(R.string.motion_fresh_rate, it) },
        value.submitted?.let { stringResource(R.string.motion_pose_rate, it) }, config).joinToString(" · ")
}
