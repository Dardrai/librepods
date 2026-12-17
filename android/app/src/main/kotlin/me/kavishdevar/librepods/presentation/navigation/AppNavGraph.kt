package me.kavishdevar.librepods.presentation.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavEntry
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.Device
import me.kavishdevar.librepods.bluetooth.DeviceSettingsRefreshResult
import me.kavishdevar.librepods.presentation.screens.apple.RefreshStemDiscovery
import me.kavishdevar.librepods.presentation.search.LocalSettingsSearchTarget
import me.kavishdevar.librepods.presentation.search.LocalSettingsSearchTargets
import me.kavishdevar.librepods.presentation.search.SETTINGS_SEARCH_TARGET_MILLIS
import me.kavishdevar.librepods.presentation.search.SettingsSearchTargets

@Composable
fun AppNavGraph(
    backStack: NavBackStack<Screen>,
    devicesState: State<Map<MacAddress, Device<*, *, *>>>,
    showReleaseNotes: Boolean = false,
    updatesShown: () -> Unit = {},
    onboardingComplete: () -> Unit = {},
    refreshDeviceSettings: suspend (AppleDevice) -> DeviceSettingsRefreshResult,
    refreshStemDiscovery: RefreshStemDiscovery? = null,
) {
    val devices by devicesState
    val latestDevices by rememberUpdatedState(devices)
    val context = LocalContext.current

    val appDataRepository by lazy { (context.applicationContext as LibrePodsApplication).appDataRepository }
    val recordingRepository by lazy { (context.applicationContext as LibrePodsApplication).recordingRepository }
    val heartRateRepository by lazy { (context.applicationContext as LibrePodsApplication).heartRateRepository }

    val currentDevice: Device<*, *, *>? = devices[backStack.lastOrNull()?.let { (it as? DeviceScreen)?.macAddress }]

    LaunchedEffect(currentDevice) {
        val device = currentDevice as? AppleDevice ?: return@LaunchedEffect

        var wasConnected = false

        device.connectionState.collect { state ->
            when (state) {
                ConnectionState.CONNECTED -> {
                    wasConnected = true
                }

                ConnectionState.DISCONNECTED -> {
                    if (!wasConnected || devicesState.value[device.macAddress] !== device) return@collect

                    // Update the stack once. Navigation3 animates the whole pop and owns the
                    // outgoing content until it finishes; no scene receiver must acknowledge it.
                    while (backStack.size > 1 &&
                        (backStack.lastOrNull() as? DeviceScreen)?.macAddress == device.macAddress
                    ) {
                        backStack.removeAt(backStack.lastIndex)
                    }
                }

                else -> Unit
            }
        }
    }

    val swipeEnabled by remember(appDataRepository) {
        appDataRepository.settings.map { it.swipeAnywhereForBack }.distinctUntilChanged()
    }.collectAsState(initial = remember(appDataRepository) {
        appDataRepository.settings.value.swipeAnywhereForBack
    })

    val top = backStack.lastOrNull()
    val searchTargets = remember { SettingsSearchTargets() }
    LaunchedEffect(searchTargets.current) {
        if (searchTargets.current == null) return@LaunchedEffect
        delay(SETTINGS_SEARCH_TARGET_MILLIS)
        searchTargets.current = null
    }
    SwipeBackNavDisplay(
        backStack = backStack,
        swipeEnabled = swipeEnabled,
        onBack = { if (top != null) backStack.popIfCurrent(top) },
        entryProvider = { screen ->
            NavEntry(screen) {
                CompositionLocalProvider(
                    LocalSettingsSearchTargets provides searchTargets,
                    LocalSettingsSearchTarget provides searchTargets.current?.takeIf { target -> target.screen == screen },
                ) {
                    RenderScreenContent(
                        screen = screen,
                        backStack = backStack,
                        devices = latestDevices,
                        appDataRepository = appDataRepository,
                        recordingRepository = recordingRepository,
                        heartRateRepository = heartRateRepository,
                        showReleaseNotes = showReleaseNotes,
                        updatesShown = updatesShown,
                        onboardingComplete = onboardingComplete,
                        refreshDeviceSettings = refreshDeviceSettings,
                        refreshStemDiscovery = refreshStemDiscovery,
                    )
                }
            }
        },
    )
}
