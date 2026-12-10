package net.bitplane.android.resample.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.bitplane.android.resample.Editor
import net.bitplane.android.resample.R
import net.bitplane.android.resample.Settings
import net.bitplane.android.resample.io.ExportFormat
import net.bitplane.android.resample.io.ExportOptions
import java.util.Locale

/** The file name without characters that file systems refuse. */
private fun safeName(s: String) = s.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1F]"), "_").trim().ifEmpty { "audio" }

/** Choose a format and quality, then save to a place you pick, or share. */
@Composable
fun ExportScreen(editor: Editor, settings: Settings, onSave: (name: String, mime: String, selectionOnly: Boolean) -> Unit, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    // What's exported is the mix of every track.
    val project = editor.project
    var options by remember { mutableStateOf(settings.export) }
    val sel = editor.selection
    var selectionOnly by rememberSaveable { mutableStateOf(sel != null) }
    var base by rememberSaveable { mutableStateOf(editor.title.substringBeforeLast('.').ifEmpty { editor.title }) }
    val name = safeName(base) + "." + options.format.extension
    fun set(o: ExportOptions) {
        options = o
        settings.export = o
    }

    Column(Modifier.fillMaxSize().background(Studio.background).windowInsetsPadding(WindowInsets.safeDrawing)) {
        Row(Modifier.fillMaxWidth().height(52.dp), verticalAlignment = Alignment.CenterVertically) {
            Tool(R.drawable.ic_back, stringResource(R.string.back), onClick = onBack)
            Text(stringResource(R.string.export_title), style = MaterialTheme.typography.titleMedium)
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            OutlinedTextField(
                base, { base = it }, Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.export_name)) },
                suffix = { Text("." + options.format.extension) },
                singleLine = true,
            )
            Spacer(Modifier.height(8.dp))
            Pick(
                stringResource(R.string.export_format),
                ExportFormat.available.map { it to stringResource(it.label) }, options.format,
            ) { f ->
                // Each format keeps the quality last used with it.
                settings.exportFormat = f
                set(settings.export.copy(rate = options.rate, channels = options.channels))
            }
            when (options.format) {
                ExportFormat.Wav -> Pick(
                    stringResource(R.string.export_bits),
                    ExportOptions.WAV_BITS.map { it to stringResource(if (it == 32) R.string.bits_32f else R.string.bits_n, it) },
                    options.bits,
                ) { set(options.copy(bits = it)) }
                ExportFormat.Flac -> Pick(
                    stringResource(R.string.export_bits),
                    ExportOptions.FLAC_BITS.map { it to stringResource(R.string.bits_n, it) }, options.bits,
                ) { set(options.copy(bits = it)) }
                ExportFormat.M4a -> Pick(
                    stringResource(R.string.export_quality),
                    ExportOptions.M4A_KBPS.map { it to stringResource(R.string.kbps, it) }, options.kbps,
                ) { set(options.copy(kbps = it)) }
                ExportFormat.Opus -> Pick(
                    stringResource(R.string.export_quality),
                    ExportOptions.OPUS_KBPS.map { it to stringResource(R.string.kbps, it) }, options.kbps,
                ) { set(options.copy(kbps = it)) }
            }
            if (options.format != ExportFormat.Opus) {
                Pick(
                    stringResource(R.string.s_sample_rate),
                    listOf(0 to stringResource(R.string.same_as_file, kiloHertz(project.sampleRate) + " kHz")) +
                        listOf(22050, 32000, 44100, 48000, 96000)
                            .filter { options.format != ExportFormat.M4a || it <= 48000 }
                            .map { it to stringResource(R.string.khz, kiloHertz(it)) },
                    options.rate,
                ) { set(options.copy(rate = it)) }
            }
            Pick(
                stringResource(R.string.s_channels),
                listOf(
                    0 to stringResource(R.string.same_as_file, editor.channelsName(project.mixChannels)),
                    1 to stringResource(R.string.mono), 2 to stringResource(R.string.stereo),
                ),
                options.channels,
            ) { set(options.copy(channels = it)) }
            if (sel != null) {
                Pick(
                    stringResource(R.string.export_what),
                    listOf(false to stringResource(R.string.target_whole), true to stringResource(R.string.export_selection)),
                    selectionOnly,
                ) { selectionOnly = it }
            }
            val frames = if (selectionOnly && sel != null) sel.frames else project.frames
            Text(
                stringResource(R.string.export_size, size(options.estimateBytes(frames, project.sampleRate, project.mixChannels))),
                Modifier.padding(vertical = 12.dp), color = Studio.dim, fontSize = 13.sp,
            )
        }
        val busy = editor.busy
        if (busy != null) {
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                LinearProgressIndicator(progress = { busy }, Modifier.weight(1f))
                TextButton(editor::cancel) { Text(stringResource(R.string.cancel)) }
            }
        } else {
            Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton({ editor.export(options, name, selectionOnly, null) }, Modifier.weight(1f), enabled = project.frames > 0) {
                    Text(stringResource(R.string.share))
                }
                Button({ onSave(name, options.format.mime, selectionOnly) }, Modifier.weight(1f), enabled = project.frames > 0) {
                    Text(stringResource(R.string.save))
                }
            }
        }
    }
}

private fun size(bytes: Long): String = when {
    bytes >= 1L shl 30 -> String.format(Locale.getDefault(), "%.1f GB", bytes / (1L shl 30).toDouble())
    bytes >= 1L shl 20 -> String.format(Locale.getDefault(), "%.1f MB", bytes / (1L shl 20).toDouble())
    else -> String.format(Locale.getDefault(), "%d kB", maxOf(1, bytes / 1024))
}

@Composable
private fun <T> Pick(label: String, options: List<Pair<T, String>>, value: T, onPick: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Column(Modifier.fillMaxWidth().clickable { open = true }.padding(vertical = 10.dp)) {
            Text(label, color = Studio.text, fontSize = 16.sp)
            Text(options.firstOrNull { it.first == value }?.second ?: "?", color = Studio.accent, fontSize = 14.sp)
        }
        DropdownMenu(open, { open = false }) {
            for ((v, text) in options) DropdownMenuItem({ Text(text) }, { open = false; onPick(v) })
        }
    }
}
