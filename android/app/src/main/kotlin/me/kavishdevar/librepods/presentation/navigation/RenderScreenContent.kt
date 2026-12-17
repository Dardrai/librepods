package me.kavishdevar.librepods.presentation.navigation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation3.runtime.NavBackStack
import me.kavishdevar.librepods.audio.nativeSpatialVersion
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.presentation.components.primitives.StyledScaffold
import me.kavishdevar.librepods.bluetooth.DeviceSettingsRefreshResult
import me.kavishdevar.librepods.presentation.screens.apple.RefreshStemDiscovery
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.data.updates.updates
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.Device
import me.kavishdevar.librepods.presentation.screens.DeviceListScreen
import me.kavishdevar.librepods.presentation.screens.OpenSourceLicensesScreen
import me.kavishdevar.librepods.presentation.screens.ReleaseNotesScreen
import me.kavishdevar.librepods.presentation.screens.apple.HeadphoneAccommodationsScreen
import me.kavishdevar.librepods.presentation.screens.apple.AccessibilitySettingsScreen
import me.kavishdevar.librepods.presentation.screens.apple.AppleSettingsRoute
import me.kavishdevar.librepods.presentation.screens.apple.AudioDiagnosticsScreen
import me.kavishdevar.librepods.presentation.screens.apple.LiveSignalsScreen
import me.kavishdevar.librepods.presentation.screens.apple.StemControlsScreen
import me.kavishdevar.librepods.presentation.screens.apple.StemPressActionScreen
import me.kavishdevar.librepods.presentation.screens.apple.StemAppRulesScreen
import me.kavishdevar.librepods.presentation.screens.apple.StemAppPickerScreen
import me.kavishdevar.librepods.presentation.screens.apple.StemAppRuleScreen
import me.kavishdevar.librepods.presentation.screens.apple.StemSwipeActionScreen
import me.kavishdevar.librepods.presentation.screens.apple.StemGestureSettingsScreen
import me.kavishdevar.librepods.presentation.screens.apple.CameraControlScreen
import me.kavishdevar.librepods.presentation.screens.apple.CameraDiagnosticsScreen
import me.kavishdevar.librepods.presentation.screens.apple.BatteryHealthRoute
import me.kavishdevar.librepods.presentation.screens.apple.CallControlScreen
import me.kavishdevar.librepods.presentation.screens.apple.DebugRoute
import me.kavishdevar.librepods.presentation.screens.apple.EqualizerRoute
import me.kavishdevar.librepods.presentation.screens.apple.HeadTrackingScreen
import me.kavishdevar.librepods.presentation.screens.apple.SpatialCalibrationRoute
import me.kavishdevar.librepods.presentation.screens.apple.HearingAidAdjustmentsScreen
import me.kavishdevar.librepods.presentation.screens.apple.HearingAidScreen
import me.kavishdevar.librepods.presentation.screens.apple.AcousticSealScreen
import me.kavishdevar.librepods.presentation.screens.apple.HearingProtectionScreen
import me.kavishdevar.librepods.presentation.screens.apple.HeartRateRoute
import me.kavishdevar.librepods.presentation.screens.apple.LongPress
import me.kavishdevar.librepods.presentation.screens.apple.MicrophoneSettingsRoute
import me.kavishdevar.librepods.presentation.screens.apple.RecordingScreenRoute
import me.kavishdevar.librepods.presentation.screens.apple.RenameScreen
import me.kavishdevar.librepods.presentation.screens.apple.TransparencySettingsScreen
import me.kavishdevar.librepods.presentation.screens.apple.UpdateHearingTestRoute
import me.kavishdevar.librepods.presentation.screens.apple.VersionScreen
import me.kavishdevar.librepods.presentation.screens.onboarding.OnboardingScreen
import me.kavishdevar.librepods.presentation.screens.settings.AppAccessibilitySettingsRoute
import me.kavishdevar.librepods.presentation.screens.settings.AppAppearanceSettingsRoute
import me.kavishdevar.librepods.presentation.screens.settings.AppSettingsScreen
import me.kavishdevar.librepods.presentation.screens.settings.BLESettingsScreenRoute
import me.kavishdevar.librepods.presentation.screens.settings.IslandSettingsRoute
import me.kavishdevar.librepods.presentation.screens.settings.island.IslandCompactCustomizeRoute
import me.kavishdevar.librepods.presentation.screens.settings.island.IslandCompactSizeAndPositionRoute
import me.kavishdevar.librepods.presentation.screens.settings.island.IslandExpandedCustomizeRoute
import me.kavishdevar.librepods.presentation.screens.settings.island.IslandExpandedSizeAndPositionRoute
import me.kavishdevar.librepods.presentation.search.LocalSettingsSearchTargets
import me.kavishdevar.librepods.presentation.search.SettingsSearchResult
import me.kavishdevar.librepods.presentation.search.SettingsSearchRoute
import me.kavishdevar.librepods.presentation.search.SettingsSearchTarget
import me.kavishdevar.librepods.presentation.search.SettingsSearchTargets
import me.kavishdevar.librepods.presentation.viewmodel.AppSettingsViewModel
import me.kavishdevar.librepods.presentation.viewmodel.AppleViewModel
import me.kavishdevar.librepods.repository.AppDataRepository
import me.kavishdevar.librepods.repository.HeartRateRepository
import me.kavishdevar.librepods.repository.RecordingRepository


@Composable
private fun createAppleViewModelFactory(
    device: AppleDevice,
    appDataRepository: AppDataRepository,
    recordingRepository: RecordingRepository,
    heartRateRepository: HeartRateRepository
): ViewModelProvider.Factory {
    val application = LocalContext.current.applicationContext as LibrePodsApplication
    return viewModelFactory {
        initializer {
            AppleViewModel(
                device = device,
                appDataRepository = appDataRepository,
                recordingRepository = recordingRepository,
                heartRateRepository = heartRateRepository,
                audioControllerProvider = { application.experimentalAudioControllers[device.macAddress] },
                gameModeControllerProvider = { application.nativeGameModeControllers[device.macAddress] },
                communicationControllerProvider = { application.communicationAudioControllers[device.macAddress] },
                headTrackingControllerProvider = { application.nativeHeadTrackingControllers[device.macAddress] },
            )
        }
    }
}

/** Go back to the page of the result when it is already open, and otherwise open it above the search. */
internal fun MutableList<Screen>.openSearchResult(search: Screen, result: SettingsSearchResult, targets: SettingsSearchTargets?) {
    if (lastOrNull() != search) return
    val destination = result.entry.destination
    targets?.current = if (result.entry.marksRow) SettingsSearchTarget(destination, result.title) else null
    if (destination in this) replaceIfCurrent(search, destination) else add(destination)
}

@Composable
fun RenderScreenContent(
    screen: Screen,
    backStack: NavBackStack<Screen>,
    devices: Map<MacAddress, Device<*, *, *>>,
    appDataRepository: AppDataRepository,
    recordingRepository: RecordingRepository,
    heartRateRepository: HeartRateRepository,
    showReleaseNotes: Boolean,
    updatesShown: () -> Unit,
    onboardingComplete: () -> Unit,
    refreshDeviceSettings: suspend (AppleDevice) -> DeviceSettingsRefreshResult,
    refreshStemDiscovery: RefreshStemDiscovery? = null,
) {
    val navigate: (Screen) -> Unit = { target ->
        if (backStack.lastOrNull() == screen && target !in backStack) backStack.add(target)
    }
    val navigateBack: (() -> Unit)? = if (backStack.indexOf(screen) > 0) {
        { backStack.popIfCurrent(screen) }
    } else if (screen is DeviceScreen) {
        {
            backStack.replaceIfCurrent(screen, Screen.DeviceList)
        }
    } else null

    // A restored route can outlive the service's device map. Keep it recoverable while the
    // service reconnects, and always paint a usable screen instead of returning an empty page.
    if (screen is DeviceScreen && devices[screen.macAddress] !is AppleDevice) {
        StyledScaffold(title = stringResource(R.string.airpods_not_connected), navigateBack = navigateBack) { top, bottom ->
            Box(Modifier.fillMaxSize().padding(top = top, bottom = bottom).padding(24.dp), contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.airpods_not_connected_description),
                    style = MaterialTheme.typography.bodyLarge)
            }
        }
        return
    }

    when (screen) {
        Screen.Onboarding -> {
            OnboardingScreen {
                if (backStack.lastOrNull() == screen) {
                    onboardingComplete()
                    backStack.replaceIfCurrent(screen, Screen.DeviceList)
                }
            }
        }

        Screen.DeviceList -> {
            DeviceListScreen(
                devices = devices,
                navigateToAppSettings = { navigate(Screen.AppSettings) },
                navigateToDevice = { macAddress ->
                    when (devices[macAddress]) {
                        is AppleDevice -> navigate(Screen.AppleScreen(macAddress))
                        else -> {}
                    }
                },
                navigateToHeartRateScreen = { macAddress ->
                    when (devices[macAddress]) {
                        is AppleDevice -> navigate(Screen.HeartRate(macAddress))
                        else -> {}
                    }
                }
            )
        }

        is Screen.AppleScreen -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )

            AppleSettingsRoute(
                viewModel = appleViewModel,
                refreshDeviceSettings = refreshDeviceSettings,
                navigateBack = navigateBack,
                navigateToRename = { navigate(Screen.Rename(screen.macAddress)) },
                navigateToHearingProtection = { navigate(Screen.HearingProtection(screen.macAddress)) },
                navigateToHearingAid = { navigate(Screen.HearingAid(screen.macAddress)) },
                navigateToSeal = { navigate(Screen.AcousticSeal(screen.macAddress)) },
                navigateToLeftLongPress = { navigate(Screen.LongPress(screen.macAddress, "left")) },
                navigateToRightLongPress = { navigate(Screen.LongPress(screen.macAddress, "right")) },
                navigateToEqualizer = { navigate(Screen.Equalizer(screen.macAddress)) },
                navigateToHeadTracking = { navigate(Screen.HeadTracking(screen.macAddress)) },
                navigateToSpatialCalibration = { navigate(Screen.SpatialCalibration(screen.macAddress)) },
                navigateToAccessibility = { navigate(Screen.Accessibility(screen.macAddress)) },
                navigateToVersion = { navigate(Screen.VersionInfo(screen.macAddress)) },
                navigateToBatteryHealth = { navigate(Screen.BatteryHealth(screen.macAddress)) },
                navigateToStemControls = { navigate(Screen.StemControls(screen.macAddress)) },
                navigateToCallControlScreen = { navigate(Screen.CallControl(screen.macAddress, it)) },
                navigateToMicrophoneSettings = { navigate(Screen.MicrophoneSettings(screen.macAddress)) },
                navigateToRecordingScreen = { navigate(Screen.Recording(screen.macAddress)) },
                navigateToHeartRateScreen = { navigate(Screen.HeartRate(screen.macAddress)) },
                navigateToDebugScreen = { navigate(Screen.Debug(screen.macAddress)) },
                navigateToSearch = { navigate(Screen.SettingsSearch(screen.macAddress)) },
            )
        }

        is Screen.Rename -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )
            RenameScreen(
                viewModel = appleViewModel,
                navigateBack = navigateBack,
                refreshDeviceSettings = refreshDeviceSettings,
            )
        }

        Screen.AppSettings -> {
            val factory = viewModelFactory {
                initializer { AppSettingsViewModel(appDataRepository = appDataRepository) }
            }
            val appSettingsViewModel: AppSettingsViewModel = viewModel(factory = factory)

            AppSettingsScreen(
                viewModel = appSettingsViewModel,
                navigateBack = navigateBack,
                navigateToOpenSourceLicenses = { navigate(Screen.OpenSourceLicenses) },
                navigateToReleaseNotesScreen = { navigate(Screen.ReleaseNotes) },
                navigateToBleSettingsScreen = { navigate(Screen.BLESettings) },
                navigateToAppAppearanceScreen = { navigate(Screen.AppAppearance) },
                navigateToAppAccessibilityScreen = { navigate(Screen.AppAccessibilitySettings) },
                navigateToIslandSettingsScreen = { navigate(Screen.IslandSettings) },
                navigateToSearch = {
                    val connected = devices.values.filterIsInstance<AppleDevice>().firstOrNull {
                        it.connectionState.value == ConnectionState.CONNECTED
                    }
                    navigate(Screen.SettingsSearch(connected?.macAddress))
                },
            )
        }

        is Screen.SettingsSearch -> {
            val targets = LocalSettingsSearchTargets.current
            SettingsSearchRoute(screen.device?.let { devices[it] as? AppleDevice }, navigateBack) { result ->
                backStack.openSearchResult(screen, result, targets)
            }
        }

        Screen.CaseSound -> {
            LaunchedEffect(Unit) {
                backStack.replaceIfCurrent(screen, Screen.AppSettings)
            }
        }

        is Screen.HeadTracking -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )
            HeadTrackingScreen(
                viewModel = appleViewModel,
                navigateBack = navigateBack,
            )
        }

        is Screen.SpatialCalibration -> {
            if (!nativeSpatialVersion) {
                LaunchedEffect(Unit) {
                    if (backStack.size > 1) backStack.popIfCurrent(screen)
                    else backStack.replaceIfCurrent(screen, Screen.DeviceList)
                }
                return
            }
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            SpatialCalibrationRoute(device, navigateBack = { navigateBack?.invoke() },
                isSelected = { devices.values.filterIsInstance<AppleDevice>().filter {
                    it.connectionState.value == ConnectionState.CONNECTED
                }.singleOrNull() === device })
        }

        is Screen.Accessibility -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )

            AccessibilitySettingsScreen(
                viewModel = appleViewModel,
                navigateBack = navigateBack,
                navigateToHeadphoneAccommodations = {
                    navigate(Screen.HeadphoneAccommodations(screen.macAddress))
                },
                navigateToStemGestureSettings = { navigate(Screen.StemGestureSettings(screen.macAddress)) },
            )
        }

        is Screen.HeadphoneAccommodations -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(key = "${screen.macAddress.value}:${device.connectionNumber}", factory = factory)
            HeadphoneAccommodationsScreen(appleViewModel, navigateBack, refreshDeviceSettings) {
                navigate(Screen.TransparencyCustomization(screen.macAddress))
            }
        }

        is Screen.TransparencyCustomization -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )
            TransparencySettingsScreen(
                viewModel = appleViewModel,
                navigateBack = navigateBack,
            )
        }

        is Screen.AcousticSeal -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}", factory = factory
            )
            AcousticSealScreen(appleViewModel, navigateBack)
        }

        is Screen.HearingAid -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )

            HearingAidScreen(
                viewModel = appleViewModel,
                navigateBack = navigateBack,
                navigateToHearingAidAdjustments = { navigate(Screen.HearingAidAdjustments(screen.macAddress)) },
                navigateToHearingTest = { navigate(Screen.UpdateHearingTest(screen.macAddress)) }
            )
        }

        is Screen.HearingAidAdjustments -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )
            HearingAidAdjustmentsScreen(
                viewModel = appleViewModel,
                navigateBack = navigateBack,
            )
        }

        Screen.OpenSourceLicenses -> OpenSourceLicensesScreen(navigateBack)

        is Screen.UpdateHearingTest -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )
            UpdateHearingTestRoute(
                viewModel = appleViewModel,
                navigateBack = navigateBack,
            )
        }

        is Screen.VersionInfo -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )
            VersionScreen(
                viewModel = appleViewModel,
                navigateBack = navigateBack
            )
        }

        is Screen.HearingProtection -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )
            HearingProtectionScreen(
                viewModel = appleViewModel,
                navigateBack = navigateBack,
            )
        }

        is Screen.Purchase -> {
            LaunchedEffect(Unit) {
                backStack.replaceIfCurrent(screen, Screen.AppSettings)
            }
        }

        is Screen.Equalizer -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )
            EqualizerRoute(
                viewModel = appleViewModel,
                navigateBack = navigateBack
            )
        }

        is Screen.StemControls -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            StemControlsScreen(device = device, navigateBack = navigateBack,
                navigateToPressAction = { bud, press -> navigate(Screen.StemPressAction(screen.macAddress, bud, press.name)) },
                navigateToLongPress = { navigate(Screen.LongPress(screen.macAddress, it)) },
                navigateToCameraControl = { navigate(Screen.CameraControl(screen.macAddress)) },
                navigateToCallControl = { navigate(Screen.CallControl(screen.macAddress, it)) },
                navigateToGestureSettings = { navigate(Screen.StemGestureSettings(screen.macAddress)) },
                navigateToAppRules = { navigate(Screen.StemAppRules(screen.macAddress)) },
                navigateToSwipeAction = { navigate(Screen.StemSwipeAction(screen.macAddress)) })
        }

        is Screen.StemPressAction -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}", factory = factory)
            StemPressActionScreen(device, appleViewModel, screen.bud, screen.press, navigateBack, screen.packageName)
        }

        is Screen.StemAppRules -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            StemAppRulesScreen(device, navigateBack,
                navigateToAddApp = { navigate(Screen.StemAppPicker(screen.macAddress)) },
                navigateToAppRule = { navigate(Screen.StemAppRule(screen.macAddress, it)) })
        }

        is Screen.StemAppPicker -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            StemAppPickerScreen(device, navigateBack) { packageName ->
                backStack.replaceIfCurrent(screen, Screen.StemAppRule(screen.macAddress, packageName))
            }
        }

        is Screen.StemAppRule -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            StemAppRuleScreen(device, screen.packageName, navigateBack,
                navigateToPressAction = { bud, press ->
                    navigate(Screen.StemPressAction(screen.macAddress, bud, press.name, screen.packageName))
                },
                navigateToSwipeAction = { navigate(Screen.StemSwipeAction(screen.macAddress, screen.packageName)) })
        }

        is Screen.StemSwipeAction -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            StemSwipeActionScreen(device, navigateBack, screen.packageName)
        }

        is Screen.CameraControl -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            CameraControlScreen(device, navigateBack)
        }

        is Screen.StemGestureSettings -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}", factory = factory)
            StemGestureSettingsScreen(appleViewModel, navigateBack)
        }

        is Screen.CameraDiagnostics -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            CameraDiagnosticsScreen(device, navigateBack)
        }

        is Screen.LiveSignals -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            LiveSignalsScreen(device, navigateBack, refreshStemDiscovery) {
                navigate(Screen.AudioDiagnostics(screen.macAddress))
            }
        }

        is Screen.AudioDiagnostics -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            AudioDiagnosticsScreen(archive = device.audioDiagnostics, navigateBack = navigateBack)
        }

        is Screen.LongPress -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )
            LongPress(
                viewModel = appleViewModel,
                name = screen.bud,
                navigateBack = navigateBack,
            )
        }

        is Screen.CallControl -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )
            CallControlScreen(
                viewModel = appleViewModel,
                action = screen.action,
                navigateBack = navigateBack,
            )
        }

        is Screen.MicrophoneSettings -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )
            MicrophoneSettingsRoute(
                viewModel = appleViewModel,
                navigateBack = navigateBack
            )
        }

        is Screen.ReleaseNotes -> {
            ReleaseNotesScreen(
                updates = updates,
                releaseNotesShown = {
                    if (backStack.lastOrNull() == screen) {
                        if (showReleaseNotes) {
                            backStack.replaceIfCurrent(screen, Screen.DeviceList)
                            updatesShown()
                        } else if (backStack.size > 1) {
                            backStack.popIfCurrent(screen)
                        } else {
                            backStack.replaceIfCurrent(screen, Screen.DeviceList)
                        }
                    }
                }
            )
        }

        is Screen.Recording -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )
            RecordingScreenRoute(
                viewModel = appleViewModel,
                navigateBack = navigateBack
            )
        }

        is Screen.Debug -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )
            DebugRoute(
                viewModel = appleViewModel,
                navigateBack = navigateBack,
                navigateToCameraDiagnostics = { navigate(Screen.CameraDiagnostics(screen.macAddress)) },
                navigateToAudioDiagnostics = { navigate(Screen.AudioDiagnostics(screen.macAddress)) },
                navigateToLiveSignals = { navigate(Screen.LiveSignals(screen.macAddress)) },
            )
        }

        is Screen.BLESettings -> {
            val factory = viewModelFactory {
                initializer { AppSettingsViewModel(appDataRepository = appDataRepository) }
            }
            val appSettingsViewModel: AppSettingsViewModel = viewModel(factory = factory)
            BLESettingsScreenRoute(
                viewModel = appSettingsViewModel,
                navigateBack = navigateBack
            )
        }

        is Screen.BatteryHealth -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory,
            )
            BatteryHealthRoute(viewModel = appleViewModel, navigateBack = navigateBack)
        }

        is Screen.HeartRate -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )
            HeartRateRoute(
                viewModel = appleViewModel,
                navigateBack = navigateBack
            )
        }

        Screen.AppAccessibilitySettings -> {
            val factory = viewModelFactory {
                initializer { AppSettingsViewModel(appDataRepository = appDataRepository) }
            }
            val appSettingsViewModel: AppSettingsViewModel = viewModel(factory = factory)
            AppAccessibilitySettingsRoute(
                viewModel = appSettingsViewModel,
                navigateBack = navigateBack
            )
        }

        Screen.AppAppearance -> {
            val factory = viewModelFactory {
                initializer { AppSettingsViewModel(appDataRepository = appDataRepository) }
            }
            val appSettingsViewModel: AppSettingsViewModel = viewModel(factory = factory)
            AppAppearanceSettingsRoute(
                viewModel = appSettingsViewModel,
                navigateBack = navigateBack
            )
        }

        Screen.IslandSettings -> {
            val factory = viewModelFactory {
                initializer { AppSettingsViewModel(appDataRepository = appDataRepository) }
            }
            val appSettingsViewModel: AppSettingsViewModel = viewModel(factory = factory)
            IslandSettingsRoute(
                viewModel = appSettingsViewModel,
                navigateBack = navigateBack,

                navigateToExpandedSizeAndPosition = { navigate(Screen.IslandExpandedSizeAndPosition) },
                navigateToCompactSizeAndPosition = { navigate(Screen.IslandCompactSizeAndPosition) },
                navigateToExpandedCustomize = { navigate(Screen.IslandExpandedCustomize) },
                navigateToCompactCustomize = { navigate(Screen.IslandCompactCustomize) }
            )
        }

        Screen.IslandCompactCustomize -> {
            val factory = viewModelFactory {
                initializer { AppSettingsViewModel(appDataRepository = appDataRepository) }
            }
            val appSettingsViewModel: AppSettingsViewModel = viewModel(factory = factory)
            IslandCompactCustomizeRoute(
                viewModel = appSettingsViewModel,
                navigateBack = navigateBack
            )
        }

        Screen.IslandCompactSizeAndPosition -> {
            val factory = viewModelFactory {
                initializer { AppSettingsViewModel(appDataRepository = appDataRepository) }
            }
            val appSettingsViewModel: AppSettingsViewModel = viewModel(factory = factory)
            IslandCompactSizeAndPositionRoute(
                viewModel = appSettingsViewModel,
                navigateBack = navigateBack
            )
        }

        Screen.IslandExpandedSizeAndPosition -> {
            val factory = viewModelFactory {
                initializer { AppSettingsViewModel(appDataRepository = appDataRepository) }
            }
            val appSettingsViewModel: AppSettingsViewModel = viewModel(factory = factory)
            IslandExpandedSizeAndPositionRoute(
                viewModel = appSettingsViewModel,
                navigateBack = navigateBack
            )
        }

        Screen.IslandExpandedCustomize -> {
            val factory = viewModelFactory {
                initializer { AppSettingsViewModel(appDataRepository = appDataRepository) }
            }
            val appSettingsViewModel: AppSettingsViewModel = viewModel(factory = factory)
            IslandExpandedCustomizeRoute(
                viewModel = appSettingsViewModel,
                navigateBack = navigateBack
            )
        }
    }
}
