package me.kavishdevar.librepods.presentation.screens.apple

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.effectiveControl
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import me.kavishdevar.librepods.presentation.components.primitives.StyledScaffold
import me.kavishdevar.librepods.presentation.components.primitives.styledToggle
import me.kavishdevar.librepods.presentation.viewmodel.AppleViewModel

/**
 * Plain on/off toggles for control commands that carry a boolean value
 * (1 = on, 2 = off). The checked state is null until the device has reported the command.
 */
@Composable
fun CallAndButtonSettingsRoute(
    viewModel: AppleViewModel,
    navigateBack: (() -> Unit)?,
) {
    val uiState by viewModel.uiState.collectAsState()
    val connection by viewModel.connectionState.collectAsState()
    val state = uiState.state

    fun checked(id: ControlCommandIdentifier): Boolean? =
        id.decodeBoolean(state.effectiveControl(id, uiState.settings))

    CallAndButtonSettingsScreen(
        navigateBack = navigateBack,
        enabled = connection == ConnectionState.CONNECTED,
        autoAnswer = checked(ControlCommandIdentifier.AUTO_ANSWER_MODE),
        systemSiri = checked(ControlCommandIdentifier.SYSTEM_SIRI_MODE),
        disableButtonInput = checked(ControlCommandIdentifier.DISABLE_BUTTON_INPUT),
        extendedHoldAndRelease = checked(ControlCommandIdentifier.EXTENDED_HOLD_AND_RELEASE),
        onChange = { id, value -> viewModel.setControlCommand(id, value) },
    )
}

@Composable
fun CallAndButtonSettingsScreen(
    navigateBack: (() -> Unit)?,
    enabled: Boolean,
    autoAnswer: Boolean?,
    systemSiri: Boolean?,
    disableButtonInput: Boolean?,
    extendedHoldAndRelease: Boolean?,
    onChange: (ControlCommandIdentifier, Boolean) -> Unit,
) {
    StyledScaffold(
        title = stringResource(R.string.call_and_button_settings),
        navigateBack = navigateBack
    ) { topPadding, bottomPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.surfaceContainer)
                .verticalScroll(rememberScrollState())
                .padding(top = 8.dp)
                .padding(horizontal = 16.dp)
        ) {
            Spacer(modifier = Modifier.height(topPadding))

            StyledList(description = stringResource(R.string.call_and_siri_description)) {
                styledToggle(
                    label = stringResource(R.string.auto_answer_calls),
                    checked = autoAnswer == true,
                    enabled = enabled && autoAnswer != null,
                    onCheckedChange = { onChange(ControlCommandIdentifier.AUTO_ANSWER_MODE, it) },
                )
                styledToggle(
                    label = stringResource(R.string.system_siri),
                    checked = systemSiri == true,
                    enabled = enabled && systemSiri != null,
                    onCheckedChange = { onChange(ControlCommandIdentifier.SYSTEM_SIRI_MODE, it) },
                )
            }

            Spacer(modifier = Modifier.height(24.dp))

            StyledList(description = stringResource(R.string.button_settings_description)) {
                styledToggle(
                    label = stringResource(R.string.disable_button_input),
                    checked = disableButtonInput == true,
                    enabled = enabled && disableButtonInput != null,
                    onCheckedChange = { onChange(ControlCommandIdentifier.DISABLE_BUTTON_INPUT, it) },
                )
                styledToggle(
                    label = stringResource(R.string.extended_hold_and_release),
                    checked = extendedHoldAndRelease == true,
                    enabled = enabled && extendedHoldAndRelease != null,
                    onCheckedChange = { onChange(ControlCommandIdentifier.EXTENDED_HOLD_AND_RELEASE, it) },
                )
            }

            Spacer(modifier = Modifier.height(bottomPadding))
        }
    }
}
