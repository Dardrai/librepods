/*
    LibrePods - AirPods liberated from Appleâ€™s ecosystem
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

package me.kavishdevar.librepods.presentation.activities

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import android.view.Display
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.google.accompanist.permissions.rememberMultiplePermissionsState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import me.kavishdevar.librepods.BuildConfig
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.bluetooth.DeviceSettingsRefreshResult
import me.kavishdevar.librepods.bluetooth.nearbyDevicesPermissions
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.data.app.AccessibilitySettings
import me.kavishdevar.librepods.data.app.FontSettings
import me.kavishdevar.librepods.database.app.AppSettingsEntity
import me.kavishdevar.librepods.database.app.AppStateEntity
import me.kavishdevar.librepods.presentation.design.DesignSystem
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
import me.kavishdevar.librepods.presentation.design.NightTheme
import me.kavishdevar.librepods.presentation.navigation.NavigationRoot
import me.kavishdevar.librepods.presentation.screens.onboarding.OnboardingScreen
import me.kavishdevar.librepods.presentation.utils.LocalDebugMode
import me.kavishdevar.librepods.repository.AppDataRepository
import me.kavishdevar.librepods.services.FirmwareUpdateNotifications
import me.kavishdevar.librepods.services.LibrePodsService
import me.kavishdevar.librepods.utils.XposedState

private data class ActivitySettings(
    val nightMode: NightTheme,
    val designSystem: DesignSystem,
    val overrideMaterialColor: Color?,
    val accessibilitySettings: AccessibilitySettings,
    val fontSettings: FontSettings,
    val debugMode: Boolean,
    val useHighestRefreshRate: Boolean,
)

private fun AppSettingsEntity.activitySettings() = ActivitySettings(
    nightMode, designSystem, overrideMaterialColor, accessibilitySettings, fontSettings,
    debugMode, useHighestRefreshRate,
)

private data class AppNavigationState(val hasCompletedOnboarding: Boolean, val lastVersionShown: String?)
private fun AppStateEntity.navigationState() = AppNavigationState(hasCompletedOnboarding, lastVersionShown)

class MainActivity: ComponentActivity() {
    companion object {
        init {
            if (XposedState.isAvailable && XposedState.bluetoothScopeEnabled) {
                System.loadLibrary("fluoride_hooks")
            }
        }
    }

    val appDataRepository by lazy { (application as LibrePodsApplication).appDataRepository }
    private val firmwareDestination = MutableStateFlow<MacAddress?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        firmwareDestination.value = if (savedInstanceState == null) FirmwareUpdateNotifications.destination(intent)
            else savedInstanceState.getString("firmware_destination")?.let(::MacAddress)
        enableEdgeToEdge()

        setContent {
            // Screen-local options such as island sliders do not affect the activity theme.
            val activitySettings = remember(appDataRepository) {
                appDataRepository.settings.map { it.activitySettings() }.distinctUntilChanged()
            }
            val settings by activitySettings.collectAsState(initial = remember(appDataRepository) {
                appDataRepository.settings.value.activitySettings()
            })
            val firmwareDevice by firmwareDestination.collectAsState()

            val systemDarkTheme = isSystemInDarkTheme()

            val darkTheme = when (settings.nightMode) {
                NightTheme.Dark -> true
                NightTheme.Light -> false
                NightTheme.System -> systemDarkTheme
            }

            val view = LocalView.current
            val window = (view.context as Activity).window

            LaunchedEffect(darkTheme) {
                WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = !darkTheme
            }

            RefreshRatePreference(settings.useHighestRefreshRate)

            CompositionLocalProvider(
                LocalDebugMode provides settings.debugMode
            ) {
                LibrePodsTheme(
                    designSystem = settings.designSystem,
                    overrideMaterialColor = settings.overrideMaterialColor,
                    accessibilitySettings = settings.accessibilitySettings,
                    fontSettings = settings.fontSettings,
                    darkTheme = darkTheme
                ) {
//                For demo screenshots
//                val windowInsetsController = WindowCompat.getInsetsController(window, window.decorView)
//                windowInsetsController.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
//                windowInsetsController.hide(WindowInsetsCompat.Type.statusBars())

                    Main(firmwareDevice = firmwareDevice, firmwareOpened = { firmwareDestination.value = null })
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        firmwareDestination.value = FirmwareUpdateNotifications.destination(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("firmware_destination", firmwareDestination.value?.value)
    }
}

@Composable
internal fun RefreshRatePreference(enabled: Boolean) {
    val context = LocalContext.current
    val window = (LocalView.current.context as Activity).window
    LaunchedEffect(enabled, window) {
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        window.attributes = window.attributes.apply {
            preferredRefreshRate = if (enabled) display.supportedModes.maxOfOrNull { it.refreshRate } ?: 0f else 0f
        }
    }
}

@Composable
fun Main(
    appDataRepository: AppDataRepository = (LocalContext.current.applicationContext as LibrePodsApplication).appDataRepository,
    firmwareDevice: MacAddress? = null,
    firmwareOpened: () -> Unit = {},
) {
    val context = LocalContext.current
    val librepodsService = remember { mutableStateOf<LibrePodsService?>(null) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        librepodsService.value?.refreshCallPermissions()
    }

    val navigationState = remember(appDataRepository) {
        appDataRepository.state.map { it.navigationState() }.distinctUntilChanged()
    }
    val appState by navigationState.collectAsState(initial = remember(appDataRepository) {
        appDataRepository.state.value.navigationState()
    })


    val onboardingComplete = appState.hasCompletedOnboarding
    val bluetoothPermissions = rememberMultiplePermissionsState(nearbyDevicesPermissions)
    val bluetoothGranted = bluetoothPermissions.allPermissionsGranted

    val currentVersion = BuildConfig.VERSION_NAME.removeSuffix("-debug")
    val lastVersionShown = appState.lastVersionShown

    val releaseNotesShown = lastVersionShown == currentVersion

    val devicesState = remember(librepodsService.value) {
        librepodsService.value?.devices ?: MutableStateFlow(emptyMap())
    }.collectAsState()

    DisposableEffect(onboardingComplete, bluetoothGranted) {
        if (!onboardingComplete || !bluetoothGranted) {
            librepodsService.value = null
            onDispose { }
        } else {
            val connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                    val binder = service as LibrePodsService.LocalBinder
                    librepodsService.value = binder.getService()
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    librepodsService.value = null
                }
            }

            var bound = false
            try {
                context.startForegroundService(Intent(context, LibrePodsService::class.java))
                bound = context.bindService(Intent(context, LibrePodsService::class.java), connection, Context.BIND_AUTO_CREATE)
            } catch (denied: SecurityException) {
                Log.w("Main", "Bluetooth permission changed before service startup", denied)
            }

            onDispose {
                try {
                    if (bound) context.unbindService(connection)
                    librepodsService.value = null
                } catch(e: Exception) {
                    Log.w("Main", "Error while unbinding service: $e")
                }
            }
        }
    }

    if (onboardingComplete && !bluetoothGranted) {
        OnboardingScreen(initialItem = 3) { }
        return
    }

    NavigationRoot(
        showReleaseNotes = !releaseNotesShown,
        updatesShown = {
            appDataRepository.updateState {
                it.copy(lastVersionShown = currentVersion)
            }
        },
        showOnboarding = !onboardingComplete,
        onboardingComplete = {
            appDataRepository.updateState {
                it.copy(hasCompletedOnboarding = true)
            }
        },
        devicesState = devicesState,
        firmwareDevice = firmwareDevice,
        firmwareOpened = firmwareOpened,
        refreshDeviceSettings = { device ->
            librepodsService.value?.refreshDeviceSettings(device) ?: DeviceSettingsRefreshResult.UNAVAILABLE
        },
        refreshStemDiscovery = { device, session, mode ->
            librepodsService.value?.refreshStemDiscovery(device, session, mode) ?: DeviceSettingsRefreshResult.UNAVAILABLE
        }
    )
}
