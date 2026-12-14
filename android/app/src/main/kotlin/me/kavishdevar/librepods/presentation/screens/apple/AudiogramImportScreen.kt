/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.att.types.parseHearingAidSettingsResponse
import me.kavishdevar.librepods.presentation.components.primitives.StyledListItem
import me.kavishdevar.librepods.presentation.components.primitives.StyledScaffold
import kotlin.math.log2

@Composable
internal fun AudiogramImportRow(session: Long, fitted: ByteArray?) {
    var open by remember(session) { mutableStateOf(false) }
    StyledListItem(contentText = stringResource(R.string.audiogram_import),
        supportingText = stringResource(R.string.audiogram_preview_only), onClick = { open = true })
    if (open) Dialog(onDismissRequest = { open = false }, properties = DialogProperties(
        usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn, decorFitsSystemWindows = false
    )) {
        AudiogramImportScreen(fitted, onClose = { open = false })
    }
}

@Composable
internal fun AudiogramImportScreen(fitted: ByteArray?, onClose: () -> Unit) {
    var draft by remember { mutableStateOf<AudiogramDraft?>(null) }
    var example by remember { mutableStateOf(false) }
    var manual by remember { mutableStateOf(false) }
    val left = remember(manual) { mutableStateMapOf<Int, String>() }
    val right = remember(manual) { mutableStateMapOf<Int, String>() }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val resolver = LocalContext.current.contentResolver
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            loading = true
            error = false
            try {
                draft = withContext(Dispatchers.IO) {
                    require(uri.scheme == "content")
                    requireNotNull(resolver.openInputStream(uri)).use(::readAudiogram)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = true
            } finally {
                loading = false
            }
        }
    }
    val result = draft
    fun back() {
        when {
            result != null -> { draft = null; example = false }
            manual -> manual = false
            else -> onClose()
        }
    }
    // Never put values or field state in the activity's saved instance bundle.
    CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
        StyledScaffold(title = stringResource(R.string.audiogram_import), navigateBack = ::back) { top, bottom ->
            key(manual, result) {
                Column(Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState())
                    .padding(start = 20.dp, end = 20.dp, top = top + 8.dp, bottom = bottom + 24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.audiogram_privacy), style = MaterialTheme.typography.bodyMedium)
                    when {
                        result != null -> {
                            AudiogramReview(result, fitted, example)
                            Button(onClick = onClose, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.audiogram_close))
                            }
                        }
                        manual -> AudiogramEntry(left, right) { draft = it }
                        loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                        else -> {
                            Button(onClick = {
                                try {
                                    picker.launch(arrayOf("application/json", "text/plain"))
                                } catch (_: android.content.ActivityNotFoundException) {
                                    error = true
                                }
                            }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.audiogram_file)) }
                            OutlinedButton(onClick = { manual = true; error = false }, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.audiogram_manual))
                            }
                            if (error) Text(stringResource(R.string.audiogram_invalid), color = MaterialTheme.colorScheme.error)
                            Text(stringResource(R.string.audiogram_format), style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = {
                                error = false
                                example = true
                                draft = readAudiogram(EXAMPLE_AUDIOGRAM.byteInputStream())
                            }) { Text(stringResource(R.string.audiogram_demo)) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AudiogramEntry(
    left: MutableMap<Int, String>,
    right: MutableMap<Int, String>,
    onReview: (AudiogramDraft) -> Unit
) {
    val ears = listOf(left, right)
    val labels = listOf(stringResource(R.string.left), stringResource(R.string.right))
    Text(stringResource(R.string.audiogram_instructions), style = MaterialTheme.typography.bodySmall)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Hz", Modifier.width(64.dp))
        for (label in labels) Text(label, Modifier.weight(1f), textAlign = TextAlign.Center)
    }
    for (hz in audiogramHz) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(hz.toString() + if (optionalFrequency(hz)) "*" else "", Modifier.width(64.dp))
            ears.forEachIndexed { index, ear ->
                val field = ear[hz].orEmpty()
                OutlinedTextField(value = field, onValueChange = { if (it.length <= 40) ear[hz] = it },
                    singleLine = true, isError = field.isNotBlank() && manualThreshold(field) == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
                    modifier = Modifier.weight(1f).semantics { contentDescription = labels[index] + " " + hz + " Hz" })
            }
        }
    }
    val l = manualEar(left)
    val r = manualEar(right)
    Button(enabled = l != null && r != null, onClick = {
        if (l != null && r != null) onReview(AudiogramDraft(l, r))
    }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.audiogram_review)) }
}

@Composable
private fun AudiogramReview(draft: AudiogramDraft, fitted: ByteArray?, example: Boolean) {
    Text(stringResource(if (example) R.string.audiogram_sample_title else R.string.audiogram_review),
        style = MaterialTheme.typography.titleLarge)
    val current = remember(fitted) {
        fitted?.takeIf { it.getOrNull(1) == 2.toByte() }?.let(::parseHearingAidSettingsResponse)
    }
    var compare by remember { mutableStateOf(false) }
    val existing = current?.takeIf { compare }
    val dark = MaterialTheme.colorScheme.surface.luminance() < .4f
    val blue = if (dark) Color(0xff84c3ff) else Color(0xff0055ad)
    val red = if (dark) Color(0xffff9a99) else Color(0xffad282b)
    Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("dB HL")
                Text("× " + stringResource(R.string.left), color = blue)
                Text("○ " + stringResource(R.string.right), color = red)
            }
            val grid = MaterialTheme.colorScheme.outlineVariant
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.height(160.dp).width(36.dp), verticalArrangement = Arrangement.SpaceBetween) {
                    for (db in -10..90 step 20) Text(db.toString(), style = MaterialTheme.typography.labelSmall)
                }
                Canvas(Modifier.weight(1f).height(140.dp).padding(horizontal = 6.dp)) {
                    val radius = 4.dp.toPx()
                    fun x(hz: Int) = size.width * log2(hz / 250f) / 5f
                    for (i in 0..5) {
                        val y = size.height * i / 5f
                        drawLine(grid, Offset(0f, y), Offset(size.width, y))
                        val x = size.width * i / 5f
                        drawLine(grid, Offset(x, 0f), Offset(x, size.height))
                    }
                    fun curve(ear: AudiogramEar, color: Color, circle: Boolean) {
                        val points = audiogramHz.map { Offset(x(it), (ear[it] + 10) / 100f * size.height) }
                        val line = 2.dp.toPx()
                        points.zipWithNext { a, b -> drawLine(color, a, b, line) }
                        for (point in points) {
                            if (circle) drawCircle(color, radius, point, style = Stroke(line))
                            else for (dir in listOf(-1, 1)) {
                                val delta = Offset(radius, dir * radius)
                                drawLine(color, point - delta, point + delta, line)
                            }
                        }
                    }
                    curve(draft.right, red, true)
                    curve(draft.left, blue, false)
                }
            }
            Row(Modifier.fillMaxWidth().padding(start = 30.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                for (tick in listOf("250", "500", "1k", "2k", "4k", "8k Hz"))
                    Text(tick, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
    if (current != null) TextButton(onClick = { compare = !compare }) {
        Text(stringResource(if (compare) R.string.audiogram_hide else R.string.audiogram_compare))
    }
    if (existing != null) Text(stringResource(R.string.audiogram_original), style = MaterialTheme.typography.bodySmall)
    Row(Modifier.fillMaxWidth()) {
        Text("Hz", Modifier.weight(1f))
        Text(stringResource(R.string.left), Modifier.weight(1f), color = blue)
        Text(stringResource(R.string.right), Modifier.weight(1f), color = red)
    }
    audiogramHz.forEachIndexed { index, hz ->
        HorizontalDivider()
        Row(Modifier.fillMaxWidth()) {
            Text(hz.toString(), Modifier.weight(1f))
            for (ear in listOf(draft.left, draft.right)) {
                val previous = if (ear === draft.left) existing?.leftEQ else existing?.rightEQ
                val value = ear[hz].toString().removeSuffix(".0") + if (ear.estimated(hz)) "*" else ""
                Text(if (previous == null) value else value + " (" + previous[index].toString().removeSuffix(".0") + ")",
                    Modifier.weight(1f))
            }
        }
    }
    if (audiogramHz.any { draft.left.estimated(it) || draft.right.estimated(it) })
        Text(stringResource(R.string.audiogram_interpolation), style = MaterialTheme.typography.bodySmall)
}
