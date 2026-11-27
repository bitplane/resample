package net.bitplane.android.resample

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import androidx.annotation.StringRes
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.edit
import net.bitplane.android.resample.audio.Encoding
import net.bitplane.android.resample.io.ExportFormat
import net.bitplane.android.resample.io.ExportOptions
import kotlin.reflect.KProperty

/** How the microphone's signal is processed before we get it. */
enum class MicMode(val source: Int, @StringRes val label: Int, @StringRes val about: Int) {
    Standard(MediaRecorder.AudioSource.MIC, R.string.mic_standard, R.string.mic_standard_about),
    Unprocessed(MediaRecorder.AudioSource.UNPROCESSED, R.string.mic_unprocessed, R.string.mic_unprocessed_about),
    Camcorder(MediaRecorder.AudioSource.CAMCORDER, R.string.mic_camcorder, R.string.mic_camcorder_about),
    Voice(MediaRecorder.AudioSource.VOICE_RECOGNITION, R.string.mic_voice, R.string.mic_voice_about),
}

/** A recording input: a device type, which survives unplugging and replugging, unlike device ids. */
data class Input(val type: Int, val label: String, val device: AudioDeviceInfo)

/** The user's settings, saved as they change, and observable by Compose. */
class Settings(private val context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val audio = context.getSystemService(AudioManager::class.java)

    private inner class Pref<T>(private val key: String, default: T, private val get: (String) -> T, private val put: (String, T) -> Unit) {
        private val state: MutableState<T> = mutableStateOf(if (prefs.contains(key)) get(key) else default)
        operator fun getValue(thisRef: Any?, property: KProperty<*>) = state.value
        operator fun setValue(thisRef: Any?, property: KProperty<*>, value: T) {
            state.value = value
            put(key, value)
        }
    }

    private fun intPref(key: String, default: Int) =
        Pref(key, default, { prefs.getInt(it, default) }, { k, v -> prefs.edit { putInt(k, v) } })

    private fun boolPref(key: String, default: Boolean) =
        Pref(key, default, { prefs.getBoolean(it, default) }, { k, v -> prefs.edit { putBoolean(k, v) } })

    private inline fun <reified E : Enum<E>> enumPref(key: String, default: E) = Pref(
        key, default,
        { k -> runCatching { enumValueOf<E>(prefs.getString(k, null)!!) }.getOrDefault(default) },
        { k, v -> prefs.edit { putString(k, v.name) } },
    )

    /** The input's device type, or 0 for the phone's default. */
    var input by intPref("input", 0)
    var micMode by enumPref("micMode", MicMode.Standard)
    /** 0 for whatever the input prefers. */
    var sampleRate by intPref("sampleRate", 0)
    /** 0 for whatever the input offers: stereo if it can. */
    var channels by intPref("channels", 0)
    var encoding by enumPref("encoding", Encoding.S16)
    var noiseSuppression by boolPref("noiseSuppression", false)
    var autoGain by boolPref("autoGain", false)
    var keepScreenOn by boolPref("keepScreenOn", false)
    var soundActivated by boolPref("soundActivated", false)
    private var crossfadeStored by intPref("crossfadeMs", 10)

    /** Blend at edit joins, in milliseconds; 0 for hard joins. */
    var crossfadeMs: Int
        get() = crossfadeStored
        set(v) {
            crossfadeStored = v
            net.bitplane.android.resample.audio.Document.crossfadeSeconds = v / 1000.0
        }

    /** Selection edges and the cursor, set by hand, snap to the nearest zero crossing. */
    var snapToZero by boolPref("snapToZero", false)
    /** The editor shows a spectrogram instead of the waveform. */
    var spectrogram by boolPref("spectrogram", false)
    /** The level that starts sound-activated recording, in dBFS. */
    var triggerDb by intPref("triggerDb", -40)
    /** Quiet before sound-activated recording waits again, in tenths of a second. */
    var hangTenths by intPref("hangTenths", 20)

    var exportFormat by enumPref("exportFormat", ExportFormat.Wav)
    private var wavBits by intPref("wavBits", 16)
    private var flacBits by intPref("flacBits", 16)
    private var m4aKbps by intPref("m4aKbps", 192)
    private var opusKbps by intPref("opusKbps", 96)
    private var exportRate by intPref("exportRate", 0)
    private var exportChannels by intPref("exportChannels", 0)

    /** The last export's settings, each format remembering its own quality. */
    var export: ExportOptions
        get() {
            val f = exportFormat.takeIf { it in ExportFormat.available } ?: ExportFormat.Wav
            return ExportOptions(
                f,
                bits = if (f == ExportFormat.Flac) flacBits else wavBits,
                kbps = if (f == ExportFormat.Opus) opusKbps else m4aKbps,
                rate = exportRate, channels = exportChannels,
            )
        }
        set(o) {
            exportFormat = o.format
            when (o.format) {
                ExportFormat.Wav -> wavBits = o.bits
                ExportFormat.Flac -> flacBits = o.bits
                ExportFormat.M4a -> m4aKbps = o.kbps
                ExportFormat.Opus -> opusKbps = o.kbps
            }
            exportRate = o.rate
            exportChannels = o.channels
        }

    private fun listPref(key: String) = Pref(
        key, emptyList<String>(),
        { k -> prefs.getString(k, "")!!.split(',').filter { it.isNotEmpty() } },
        { k, v -> prefs.edit { putString(k, v.joinToString(",")) } },
    )

    /** Effect ids, most recently used first. */
    var recentEffects by listPref("recentEffects")
        private set
    /** Effect ids the user has starred. */
    var starredEffects by listPref("starredEffects")
        private set

    fun used(effect: String) {
        recentEffects = (listOf(effect) + recentEffects.filter { it != effect }).take(6)
    }

    fun toggleStar(effect: String) {
        starredEffects = if (effect in starredEffects) starredEffects - effect else starredEffects + effect
    }

    /** Inputs we can record from. Bluetooth needs a call-style link set up, so isn't offered yet. */
    fun inputs(): List<Input> = audio.getDevices(AudioManager.GET_DEVICES_INPUTS)
        .filter { it.type in INPUT_TYPES }
        .distinctBy { it.type }
        .map { Input(it.type, label(it), it) }

    private fun label(d: AudioDeviceInfo) = when (d.type) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> context.getString(R.string.input_builtin)
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> context.getString(R.string.input_headset)
        else -> context.getString(R.string.input_usb, d.productName)
    }

    /** The device to record from, or null to let the system choose. */
    fun inputDevice(): AudioDeviceInfo? = inputs().firstOrNull { it.type == input }?.device

    val unprocessedAvailable get() =
        audio.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED)?.toBoolean() == true
    val noiseSuppressionAvailable get() = NoiseSuppressor.isAvailable()
    val autoGainAvailable get() = AutomaticGainControl.isAvailable()

    /** Sample rate and channels for a new, blank document: what's set, or else [autoFormat]. */
    fun newFormat(): Pair<Int, Int> {
        val (rate, ch) = autoFormat()
        return (if (sampleRate > 0) sampleRate else rate) to (if (channels > 0) channels else ch)
    }

    /** What the input offers: stereo if it can, 48 kHz if it can. */
    fun autoFormat(): Pair<Int, Int> {
        val device = inputDevice() ?: audio.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        val rates = device?.sampleRates ?: IntArray(0)
        val rate = if (rates.isEmpty() || 48000 in rates) 48000 else rates.max()
        val ch = if (device != null && 2 in device.channelCounts) 2 else 1
        return rate to ch
    }

    companion object {
        val INPUT_TYPES = setOf(
            AudioDeviceInfo.TYPE_BUILTIN_MIC, AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET,
        )
        val RATES = listOf(16000, 22050, 32000, 44100, 48000, 96000)
        val TRIGGER_LEVELS = listOf(-60, -50, -45, -40, -35, -30, -25, -20)
        val HANG_TENTHS = listOf(5, 10, 20, 30, 50, 100)
        val CROSSFADES = listOf(0, 5, 10, 20, 50)
    }
}
