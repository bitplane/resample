package net.bitplane.android.resample.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.bitplane.android.resample.MicMode
import net.bitplane.android.resample.R
import net.bitplane.android.resample.Settings
import net.bitplane.android.resample.audio.Encoding

@Composable
fun SettingsScreen(settings: Settings, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val inputs = remember { settings.inputs() }
    val (autoRate, autoChannels) = remember(settings.input) { settings.autoFormat() }
    Column(Modifier.fillMaxSize().background(Studio.background).windowInsetsPadding(WindowInsets.safeDrawing)) {
        Row(Modifier.fillMaxWidth().height(52.dp), verticalAlignment = Alignment.CenterVertically) {
            Tool(R.drawable.ic_back, "Back", onClick = onBack)
            Text("Settings", style = MaterialTheme.typography.titleMedium)
        }
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Heading("Recording")
            Choice(
                "Input",
                listOf(0 to "Automatic") + inputs.map { it.type to it.label },
                settings.input,
            ) { settings.input = it }
            Choice(
                "Microphone mode",
                MicMode.entries.filter { it != MicMode.Unprocessed || settings.unprocessedAvailable }.map { it to it.label },
                settings.micMode, about = settings.micMode.about,
            ) { settings.micMode = it }
            Choice(
                "Storage",
                listOf(Encoding.S16 to "16-bit", Encoding.F32 to "32-bit float"),
                settings.encoding,
                about = if (settings.encoding == Encoding.S16) "Half the space. Plenty for a phone's microphone."
                else "Room above full scale, and for very quiet sources. Twice the space.",
            ) { settings.encoding = it }
            if (settings.noiseSuppressionAvailable) {
                Toggle("Noise suppression", "The phone's own, applied as it records.", settings.noiseSuppression) { settings.noiseSuppression = it }
            }
            if (settings.autoGainAvailable) {
                Toggle("Automatic gain", "Evens out loud and quiet. Pumps on music.", settings.autoGain) { settings.autoGain = it }
            }
            Toggle("Keep the screen on", "While recording. Recording carries on with it off either way.", settings.keepScreenOn) {
                settings.keepScreenOn = it
            }

            Heading("New recordings")
            Text(
                "For recording into a blank document. Recording into existing audio matches it.",
                Modifier.padding(horizontal = 16.dp), color = Studio.dim, fontSize = 13.sp,
            )
            Choice(
                "Sample rate",
                listOf(0 to "Automatic (${autoRate / 1000.0} kHz)") + Settings.RATES.map { it to "${it / 1000.0} kHz" },
                settings.sampleRate,
            ) { settings.sampleRate = it }
            Choice(
                "Channels",
                listOf(0 to "Automatic (${if (autoChannels == 2) "stereo" else "mono"})", 1 to "Mono", 2 to "Stereo"),
                settings.channels,
            ) { settings.channels = it }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun Heading(text: String) {
    Text(
        text, Modifier.padding(start = 16.dp, top = 20.dp, bottom = 4.dp),
        color = Studio.accent, fontSize = 13.sp,
    )
}

@Composable
private fun <T> Choice(label: String, options: List<Pair<T, String>>, value: T, about: String? = null, onPick: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Column(Modifier.fillMaxWidth().clickable { open = true }.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text(label, color = Studio.text, fontSize = 16.sp)
            Text(options.firstOrNull { it.first == value }?.second ?: "?", color = Studio.dim, fontSize = 14.sp)
            if (about != null) Text(about, color = Studio.dim, fontSize = 12.sp)
        }
        DropdownMenu(open, { open = false }) {
            for ((v, text) in options) DropdownMenuItem({ Text(text) }, { open = false; onPick(v) })
        }
    }
}

@Composable
private fun Toggle(label: String, about: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable { onChange(!value) }.padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, color = Studio.text, fontSize = 16.sp)
            Text(about, color = Studio.dim, fontSize = 12.sp)
        }
        Spacer(Modifier.width(12.dp))
        Switch(value, onChange)
    }
}
