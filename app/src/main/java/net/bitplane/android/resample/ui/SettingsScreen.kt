package net.bitplane.android.resample.ui

import android.content.Context
import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.annotation.ArrayRes
import androidx.annotation.StringRes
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.bitplane.android.resample.MicMode
import net.bitplane.android.resample.R
import net.bitplane.android.resample.Settings
import net.bitplane.android.resample.audio.Encoding
import net.bitplane.android.resample.search.Search
import net.bitplane.android.resample.search.Searchable
import net.bitplane.android.resample.search.Terms
import java.util.Locale

/** A setting, as search and the list see it. */
private enum class Item(@StringRes val title: Int, @StringRes val about: Int, @ArrayRes val keywords: Int, @StringRes val section: Int) {
    Input(R.string.s_input, R.string.s_input_about, R.array.s_input_keywords, R.string.s_recording),
    MicModeItem(R.string.s_mic_mode, R.string.s_mic_mode_about, R.array.s_mic_mode_keywords, R.string.s_recording),
    Storage(R.string.s_storage, R.string.s_storage_about, R.array.s_storage_keywords, R.string.s_recording),
    NoiseSuppression(R.string.s_noise_suppression, R.string.s_noise_suppression_about, R.array.s_noise_suppression_keywords, R.string.s_recording),
    AutoGain(R.string.s_auto_gain, R.string.s_auto_gain_about, R.array.s_auto_gain_keywords, R.string.s_recording),
    KeepScreenOn(R.string.s_keep_screen_on, R.string.s_keep_screen_on_about, R.array.s_keep_screen_on_keywords, R.string.s_recording),
    SoundActivated(R.string.s_sound_activated, R.string.s_sound_activated_about, R.array.s_sound_activated_keywords, R.string.s_recording),
    TriggerLevel(R.string.s_trigger_level, R.string.s_trigger_level_about, R.array.s_sound_activated_keywords, R.string.s_recording),
    HangTime(R.string.s_hang_time, R.string.s_hang_time_about, R.array.s_sound_activated_keywords, R.string.s_recording),
    Crossfade(R.string.s_crossfade, R.string.s_crossfade_about, R.array.s_crossfade_keywords, R.string.s_editing),
    SnapZero(R.string.s_snap_zero, R.string.s_snap_zero_about, R.array.s_snap_zero_keywords, R.string.s_editing),
    SampleRate(R.string.s_sample_rate, R.string.s_sample_rate_about, R.array.s_sample_rate_keywords, R.string.s_new_recordings),
    Channels(R.string.s_channels, R.string.s_channels_about, R.array.s_channels_keywords, R.string.s_new_recordings),
}

private fun searchables(context: Context): List<Searchable<Item>> {
    val local = context.resources
    val english = if (local.configuration.locales[0].language == "en") null else {
        context.createConfigurationContext(Configuration(local.configuration).apply { setLocale(Locale.ENGLISH) }).resources
    }
    fun terms(r: android.content.res.Resources, i: Item) =
        Terms(r.getString(i.title), r.getStringArray(i.keywords).toList() + r.getString(i.section), r.getString(i.about))
    return Item.entries.map { Searchable(it, terms(local, it), english?.let { r -> terms(r, it) }) }
}

@Composable
fun SettingsScreen(settings: Settings, onBack: () -> Unit) {
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    var query by rememberSaveable { mutableStateOf("") }
    BackHandler { if (query.isNotEmpty()) query = "" else onBack() }
    val index = remember(locale) { searchables(context) }
    val available = Item.entries.filter {
        when (it) {
            Item.NoiseSuppression -> settings.noiseSuppressionAvailable
            Item.AutoGain -> settings.autoGainAvailable
            else -> true
        }
    }
    val shown = if (query.isBlank()) available else Search.find(index, query).filter { it in available }

    Column(Modifier.fillMaxSize().background(Studio.background).windowInsetsPadding(WindowInsets.safeDrawing)) {
        Row(Modifier.fillMaxWidth().height(52.dp), verticalAlignment = Alignment.CenterVertically) {
            Tool(R.drawable.ic_back, stringResource(R.string.back), onClick = onBack)
            Text(stringResource(R.string.menu_settings), style = MaterialTheme.typography.titleMedium)
        }
        TextField(
            query, { query = it }, Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            placeholder = { Text(stringResource(R.string.search_settings)) },
            leadingIcon = { Icon(painterResource(R.drawable.ic_search), null) },
            singleLine = true,
            colors = TextFieldDefaults.colors(
                focusedContainerColor = Studio.lane, unfocusedContainerColor = Studio.lane,
                focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
            ),
            shape = RoundedCornerShape(24.dp),
        )
        Column(Modifier.verticalScroll(rememberScrollState())) {
            if (shown.isEmpty()) Text(stringResource(R.string.no_settings_found), Modifier.padding(24.dp), color = Studio.dim)
            var section = 0
            for (item in shown) {
                if (query.isBlank() && item.section != section) {
                    section = item.section
                    Heading(stringResource(section))
                    if (section == R.string.s_new_recordings) {
                        Text(stringResource(R.string.s_new_recordings_about), Modifier.padding(horizontal = 16.dp), color = Studio.dim, fontSize = 13.sp)
                    }
                }
                Setting(item, settings)
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun Setting(item: Item, settings: Settings) {
    val title = stringResource(item.title)
    when (item) {
        Item.Input -> {
            val inputs = remember { settings.inputs() }
            Choice(title, listOf(0 to stringResource(R.string.automatic)) + inputs.map { it.type to it.label }, settings.input) { settings.input = it }
        }
        Item.MicModeItem -> Choice(
            title,
            MicMode.entries.filter { it != MicMode.Unprocessed || settings.unprocessedAvailable }.map { it to stringResource(it.label) },
            settings.micMode, about = stringResource(settings.micMode.about),
        ) { settings.micMode = it }
        Item.Storage -> Choice(
            title,
            listOf(Encoding.S16 to stringResource(R.string.bits_16), Encoding.F32 to stringResource(R.string.bits_32f)),
            settings.encoding,
            about = stringResource(if (settings.encoding == Encoding.S16) R.string.bits_16_about else R.string.bits_32f_about),
        ) { settings.encoding = it }
        Item.NoiseSuppression -> Toggle(title, stringResource(item.about), settings.noiseSuppression) { settings.noiseSuppression = it }
        Item.AutoGain -> Toggle(title, stringResource(item.about), settings.autoGain) { settings.autoGain = it }
        Item.KeepScreenOn -> Toggle(title, stringResource(item.about), settings.keepScreenOn) { settings.keepScreenOn = it }
        Item.SoundActivated -> Toggle(title, stringResource(item.about), settings.soundActivated) { settings.soundActivated = it }
        Item.TriggerLevel -> Choice(
            title, Settings.TRIGGER_LEVELS.map { it to stringResource(R.string.db_value, it) }, settings.triggerDb,
            about = stringResource(item.about),
        ) { settings.triggerDb = it }
        Item.HangTime -> Choice(
            title, Settings.HANG_TENTHS.map { it to stringResource(R.string.seconds_value, it / 10.0) }, settings.hangTenths,
            about = stringResource(item.about),
        ) { settings.hangTenths = it }
        Item.Crossfade -> Choice(
            title,
            Settings.CROSSFADES.map { it to if (it == 0) stringResource(R.string.off) else stringResource(R.string.ms_value, it) },
            settings.crossfadeMs, about = stringResource(item.about),
        ) { settings.crossfadeMs = it }
        Item.SnapZero -> Toggle(title, stringResource(item.about), settings.snapToZero) { settings.snapToZero = it }
        Item.SampleRate -> {
            val (auto, _) = remember(settings.input) { settings.autoFormat() }
            Choice(
                title,
                listOf(0 to stringResource(R.string.automatic_value, khz(auto))) + Settings.RATES.map { it to khz(it) },
                settings.sampleRate,
            ) { settings.sampleRate = it }
        }
        Item.Channels -> {
            val (_, auto) = remember(settings.input) { settings.autoFormat() }
            val mono = stringResource(R.string.mono)
            val stereo = stringResource(R.string.stereo)
            Choice(
                title,
                listOf(0 to stringResource(R.string.automatic_value, if (auto == 2) stereo else mono), 1 to mono, 2 to stereo),
                settings.channels,
            ) { settings.channels = it }
        }
    }
}

@Composable
private fun khz(rate: Int) = stringResource(R.string.khz, kiloHertz(rate))

@Composable
private fun Heading(text: String) {
    Text(text, Modifier.padding(start = 16.dp, top = 20.dp, bottom = 4.dp), color = Studio.accent, fontSize = 13.sp)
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
