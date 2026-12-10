package net.bitplane.android.resample.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.bitplane.android.resample.Editor
import net.bitplane.android.resample.R
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt

/** A lane's header: its name (tap to select the track, long-press for settings), mute, solo, settings. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TrackHeader(editor: Editor, i: Int, modifier: Modifier, onSettings: () -> Unit) {
    val on = i in editor.lanes
    Row(modifier.background(Studio.surface).padding(start = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            editor.trackName(i),
            Modifier.weight(1f).combinedClickable(onClick = { editor.selectTrack(i) }, onLongClick = onSettings).padding(vertical = 5.dp),
            color = if (on) Studio.accent else Studio.text, fontSize = 13.sp,
            fontWeight = if (on) FontWeight.Bold else FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        Switch(stringResource(R.string.mute_short), stringResource(R.string.mute), editor.isMuted(i), Studio.record) { editor.toggleMute(i) }
        Switch(stringResource(R.string.solo_short), stringResource(R.string.solo), editor.isSoloed(i), Studio.playhead) { editor.toggleSolo(i) }
        IconButton(onSettings, Modifier.size(34.dp)) {
            Icon(painterResource(R.drawable.ic_more), stringResource(R.string.track_settings), Modifier.size(18.dp), tint = Studio.dim)
        }
    }
}

/** A small lit-when-on button: a letter, with the whole word for accessibility. */
@Composable
private fun Switch(letter: String, label: String, on: Boolean, color: Color, onToggle: () -> Unit) {
    Text(
        letter,
        Modifier
            .padding(horizontal = 3.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(if (on) color else Studio.lane)
            .toggleable(on, role = Role.Switch) { onToggle() }
            .semantics { contentDescription = label }
            .padding(horizontal = 7.dp, vertical = 2.dp),
        color = if (on) Color.Black else Studio.dim, fontSize = 12.sp, fontWeight = FontWeight.Bold,
    )
}

/** Track [i]'s settings: name, gain, pan, mute and solo, and what can be done with it. */
@Composable
fun TrackSheet(editor: Editor, i: Int, onDismiss: () -> Unit) {
    val t = editor.project.tracks.getOrNull(i) ?: return onDismiss()
    val locale = LocalConfiguration.current.locales[0]
    var name by remember(t.id) { mutableStateOf(t.name ?: "") }
    fun done() {
        val now = editor.project.tracks.getOrNull(i)
        val wanted = name.trim().ifEmpty { null }
        if (now != null && now.name != wanted) editor.changeTrack(i, now.copy(name = wanted))
        onDismiss()
    }
    fun act(action: () -> Unit) {
        action()
        onDismiss()
    }
    val count = editor.project.tracks.size
    AlertDialog(
        onDismissRequest = ::done,
        confirmButton = { TextButton(::done) { Text(stringResource(R.string.done)) } },
        title = { Text(editor.trackName(i)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    name, { name = it }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text(stringResource(R.string.track_name)) }, placeholder = { Text(stringResource(R.string.track_n, i + 1)) },
                )
                // Gain in dB, -24 to +12: a fader's range.
                val db = if (t.gain <= 0) MIN_DB else 20 * log10(t.gain)
                Labelled(stringResource(R.string.p_gain), String.format(locale, "%+.1f dB", db).replace('-', '−'))
                Slider(
                    ((db - MIN_DB) / (MAX_DB - MIN_DB)).toFloat().coerceIn(0f, 1f),
                    { x ->
                        val v = ((MIN_DB + x * (MAX_DB - MIN_DB)) * 2).roundToInt() / 2.0
                        editor.changeTrack(i, t.copy(gain = 10.0.pow(v / 20)))
                    },
                    Modifier.height(32.dp),
                )
                val pan = (t.pan * 100).roundToInt()
                Labelled(
                    stringResource(R.string.pan),
                    when {
                        pan < 0 -> stringResource(R.string.pan_left, -pan)
                        pan > 0 -> stringResource(R.string.pan_right, pan)
                        else -> stringResource(R.string.pan_centre)
                    },
                )
                Slider(
                    ((t.pan + 1) / 2).toFloat(),
                    { x -> editor.changeTrack(i, t.copy(pan = ((x * 2 - 1) * 20).roundToInt() / 20.0)) },
                    Modifier.height(32.dp),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(editor.isMuted(i), { editor.toggleMute(i) })
                    Text(stringResource(R.string.mute), Modifier.clickable { editor.toggleMute(i) })
                    Checkbox(editor.isSoloed(i), { editor.toggleSolo(i) }, Modifier.padding(start = 16.dp))
                    Text(stringResource(R.string.solo), Modifier.clickable { editor.toggleSolo(i) })
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (editor.canSplit(i)) OutlinedButton({ act { editor.splitStereo(i) } }) { Text(stringResource(R.string.split_stereo)) }
                    if (editor.canJoin(i)) OutlinedButton({ act { editor.joinStereo(i) } }) { Text(stringResource(R.string.join_stereo)) }
                    OutlinedButton({ act { editor.duplicateTrack(i) } }) { Text(stringResource(R.string.duplicate_track)) }
                    if (i > 0) OutlinedButton({ act { editor.moveTrack(i, -1) } }) { Text(stringResource(R.string.move_up)) }
                    if (i < count - 1) OutlinedButton({ act { editor.moveTrack(i, 1) } }) { Text(stringResource(R.string.move_down)) }
                    if (count > 1) OutlinedButton({ act { editor.deleteTrack(i) } }) { Text(stringResource(R.string.delete_track)) }
                }
            }
        },
    )
}

private const val MIN_DB = -24.0
private const val MAX_DB = 12.0

@Composable
private fun Labelled(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), color = Studio.text)
        Text(value, color = Studio.accent, fontFamily = FontFamily.Monospace)
    }
}
