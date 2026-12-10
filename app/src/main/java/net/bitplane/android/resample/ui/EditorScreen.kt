package net.bitplane.android.resample.ui

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import net.bitplane.android.resample.Editor
import net.bitplane.android.resample.Labels
import net.bitplane.android.resample.fx.Effects
import net.bitplane.android.resample.R
import net.bitplane.android.resample.Settings
import net.bitplane.android.resample.audio.Document
import net.bitplane.android.resample.audio.Selection
import kotlin.math.log10

@Composable
fun EditorScreen(
    editor: Editor, settings: Settings,
    onOpen: () -> Unit, onInsert: () -> Unit, onExport: () -> Unit, onRecord: () -> Unit, onSettings: () -> Unit,
) {
    LaunchedEffect(editor.playing, editor.recording, editor.isOpening) {
        while (editor.playing || editor.recording || editor.isOpening) withFrameNanos { editor.tick() }
    }
    val view = LocalView.current
    SideEffect { view.keepScreenOn = editor.recording && settings.keepScreenOn }

    var dialog by remember { mutableStateOf<Dialog?>(null) }
    Box(Modifier.fillMaxSize().background(Studio.background)) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            TopBar(editor, onOpen, onExport, onSettings) { dialog = it }
            val busy = editor.busy
            if (busy != null && !editor.effectsOpen) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    LinearProgressIndicator(progress = { busy }, Modifier.weight(1f).padding(start = 16.dp))
                    TextButton(editor::cancel) { Text(stringResource(R.string.cancel)) }
                }
            }
            val doc = editor.document
            Overview(editor, Modifier.fillMaxWidth().height(44.dp).padding(horizontal = 8.dp, vertical = 4.dp))
            Ruler(editor, doc, Modifier.fillMaxWidth().height(26.dp))
            Box(Modifier.fillMaxWidth().weight(1f)) {
                Waveform(editor, Modifier.fillMaxSize())
                if (editor.shownFrames == 0L && editor.project.tracks.size == 1 && !editor.recording && editor.busy == null) {
                    Blank(Modifier.align(Alignment.Center))
                }
            }
            if (editor.recording) {
                RecordingBar(editor, settings)
            } else if (editor.effectsOpen) {
                Readout(editor)
                val height = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() }
                EffectsSheet(editor, settings, Modifier.fillMaxWidth().height(height * 0.46f))
            } else {
                Readout(editor)
                Transport(editor, onRecord)
                BottomBar(editor, onInsert) { dialog = it }
            }
        }
        Note(editor, Modifier.align(Alignment.BottomCenter).padding(bottom = 140.dp))
    }

    when (dialog) {
        Dialog.History -> HistoryDialog(editor) { dialog = null }
        Dialog.Analyse -> AnalyseSheet(editor) { dialog = null }
        Dialog.Silence -> TimeDialog(stringResource(R.string.insert_silence), "0:01.000", { dialog = null }) { seconds ->
            editor.insertSilence(editor.frames(seconds))
            dialog = null
        }
        null -> {}
    }
    editor.error?.let { message ->
        AlertDialog(
            onDismissRequest = { editor.error = null },
            confirmButton = { TextButton({ editor.error = null }) { Text(stringResource(R.string.ok)) } },
            text = { Text(message) },
        )
    }
}

private enum class Dialog { History, Silence, Analyse }

@Composable
private fun Blank(modifier: Modifier) {
    Text(
        stringResource(R.string.blank_hint),
        modifier.padding(32.dp), color = Studio.dim, textAlign = TextAlign.Center, fontSize = 15.sp,
    )
}

@Composable
private fun Note(editor: Editor, modifier: Modifier) {
    val note = editor.note ?: return
    LaunchedEffect(note) {
        delay(2000)
        editor.note = null
    }
    Text(
        note,
        modifier.clip(RoundedCornerShape(16.dp)).background(Studio.surface).padding(horizontal = 16.dp, vertical = 8.dp),
        color = Studio.text,
    )
}

@Composable
private fun TopBar(editor: Editor, onOpen: () -> Unit, onExport: () -> Unit, onSettings: () -> Unit, show: (Dialog) -> Unit) {
    Row(Modifier.fillMaxWidth().height(52.dp).padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            editor.title, Modifier.weight(1f),
            style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        Tool(R.drawable.ic_undo, stringResource(R.string.undo), enabled = editor.canUndo) { editor.undo() }
        Tool(R.drawable.ic_redo, stringResource(R.string.redo), enabled = editor.canRedo) { editor.redo() }
        var menu by remember { mutableStateOf(false) }
        Box {
            Tool(R.drawable.ic_more, stringResource(R.string.more)) { menu = true }
            DropdownMenu(menu, { menu = false }) {
                val idle = !editor.recording && editor.busy == null
                val close = { menu = false }
                MenuItem(stringResource(R.string.menu_new), idle, close, editor::newDocument)
                MenuItem(stringResource(R.string.menu_open), idle, close, onOpen)
                MenuItem(stringResource(R.string.menu_export), idle && editor.project.frames > 0, close, onExport)
                MenuItem(stringResource(R.string.menu_history), idle, close) { show(Dialog.History) }
                MenuItem(stringResource(R.string.menu_settings), true, close, onSettings)
            }
        }
    }
}

/** The selection, or the cursor, as times you can tap to type. */
@Composable
private fun Readout(editor: Editor) {
    var typing by remember { mutableStateOf<Field?>(null) }
    val total = editor.shownFrames
    val sel = editor.selection
    val time = { frames: Long -> Times.format(editor.seconds(frames)) }
    Row(
        Modifier.fillMaxWidth().background(Studio.surface).padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (sel == null) {
            Value(stringResource(R.string.cursor), time(editor.cursor)) { typing = Field.Cursor }
            Spacer(Modifier.weight(1f))
            Value(stringResource(R.string.length), time(total)) {}
        } else {
            Value(stringResource(R.string.start), time(sel.start)) { typing = Field.Start }
            Spacer(Modifier.weight(1f))
            Value(stringResource(R.string.end), time(sel.end)) { typing = Field.End }
            Spacer(Modifier.weight(1f))
            Value(stringResource(R.string.length), time(sel.frames)) { typing = Field.Length }
        }
    }
    typing?.let { field ->
        TimeDialog(stringResource(field.label), time(field.get(editor, total)), { typing = null }) { seconds ->
            field.set(editor, total, editor.frames(seconds).coerceIn(0, total))
            typing = null
        }
    }
}

private enum class Field(@StringRes val label: Int) {
    Cursor(R.string.cursor), Start(R.string.selection_start), End(R.string.selection_end), Length(R.string.selection_length);

    fun get(e: Editor, total: Long): Long = when (this) {
        Cursor -> e.cursor
        Start -> e.selection?.start ?: 0
        End -> e.selection?.end ?: total
        Length -> e.selection?.frames ?: 0
    }

    fun set(e: Editor, total: Long, v: Long) {
        val s = e.selection
        when (this) {
            Cursor -> e.placeCursor(v)
            Start -> e.select(Selection.between(v, s?.end ?: total))
            End -> e.select(Selection.between(s?.start ?: 0, v))
            Length -> s?.let { e.select(Selection.between(it.start, minOf(total, it.start + v))) }
        }
        e.selection?.let { e.viewport = e.viewport.following(it.start) }
    }
}

@Composable
private fun Value(label: String, value: String, onClick: () -> Unit) {
    Column(Modifier.clickable(onClick = onClick).padding(horizontal = 4.dp, vertical = 2.dp)) {
        Text(label, fontSize = 11.sp, color = Studio.dim)
        Text(value, fontSize = 15.sp, fontFamily = FontFamily.Monospace, color = Studio.text)
    }
}

@Composable
private fun TimeDialog(label: String, initial: String, onDismiss: () -> Unit, onTime: (Double) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    val seconds = Times.parse(text)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(label) },
        text = {
            OutlinedTextField(
                text, { text = it }, singleLine = true, isError = seconds == null,
                supportingText = { Text(stringResource(R.string.time_hint)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
        },
        confirmButton = { TextButton({ seconds?.let(onTime) }, enabled = seconds != null) { Text(stringResource(R.string.ok)) } },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun HistoryDialog(editor: Editor, onDismiss: () -> Unit) {
    val history = editor.history
    val list = rememberLazyListState(history.index)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.history)) },
        text = {
            LazyColumn(state = list, modifier = Modifier.heightIn(max = 420.dp)) {
                itemsIndexed(history.states) { i, state ->
                    val current = i == history.index
                    val undone = i > history.index
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable { editor.jump(i) }
                            .background(if (current) Studio.selection else Color.Transparent)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Text(
                            historyLabel(state.label), Modifier.weight(1f),
                            color = if (undone) Studio.dim else Studio.text,
                            fontWeight = if (current) FontWeight.Bold else FontWeight.Normal,
                        )
                        Text(
                            Times.format(state.project.frames / state.project.sampleRate.toDouble(), 1),
                            color = Studio.dim, fontFamily = FontFamily.Monospace, fontSize = 13.sp,
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onDismiss) { Text(stringResource(R.string.done)) } },
    )
}

@Composable
private fun Transport(editor: Editor, onRecord: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(64.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val empty = editor.document.frames == 0L
        Tool(R.drawable.ic_skip_start, stringResource(R.string.go_to_start), enabled = !empty) { editor.toStart() }
        Tool(
            if (editor.playing) R.drawable.ic_pause else R.drawable.ic_play,
            stringResource(if (editor.playing) R.string.pause else R.string.play), size = 40, enabled = !empty,
        ) { editor.togglePlay() }
        Tool(R.drawable.ic_loop, stringResource(R.string.loop), tint = if (editor.looping) Studio.accent else Studio.dim, enabled = !empty) {
            editor.looping = !editor.looping
        }
        Tool(
            R.drawable.ic_record, stringResource(if (editor.selection != null) R.string.record_over else R.string.record),
            tint = Studio.record, enabled = editor.ready && editor.busy == null,
        ) {
            onRecord()
        }
    }
}

/** While recording: the meter, the time, storage left, and pause and stop. */
@Composable
private fun RecordingBar(editor: Editor, settings: Settings) {
    Column(Modifier.fillMaxWidth().background(Studio.surface).padding(12.dp)) {
        Meter(editor.level, editor.clipped, editor::clearClip, if (settings.soundActivated) editor.triggerLevel else null)
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            val idle = editor.recordingPaused || editor.recordingWaiting
            Box(Modifier.size(10.dp).clip(CircleShape).background(if (idle) Studio.dim else Studio.record))
            Spacer(Modifier.width(8.dp))
            Text(
                Times.format(editor.seconds(editor.recorded), 1),
                fontFamily = FontFamily.Monospace, fontSize = 22.sp, color = Studio.text,
            )
            if (editor.recordingWaiting && !editor.recordingPaused) {
                Spacer(Modifier.width(10.dp))
                Text(stringResource(R.string.waiting_for_sound), color = Studio.dim, fontSize = 13.sp)
            }
            Spacer(Modifier.weight(1f))
            Text(left(editor.secondsLeft), color = Studio.dim, fontSize = 13.sp)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).clickable { settings.keepScreenOn = !settings.keepScreenOn }, verticalAlignment = Alignment.CenterVertically) {
                Checkbox(settings.keepScreenOn, { settings.keepScreenOn = it })
                Text(stringResource(R.string.keep_screen_on), color = Studio.text, fontSize = 14.sp)
            }
            Row(Modifier.weight(1f).clickable { editor.toggleSoundActivated() }, verticalAlignment = Alignment.CenterVertically) {
                Checkbox(settings.soundActivated, { editor.toggleSoundActivated() })
                Text(stringResource(R.string.sound_activated), color = Studio.text, fontSize = 14.sp)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            Tool(
                if (editor.recordingPaused) R.drawable.ic_record else R.drawable.ic_pause,
                stringResource(if (editor.recordingPaused) R.string.resume else R.string.pause), size = 36,
                tint = if (editor.recordingPaused) Studio.record else Studio.text,
            ) { editor.toggleRecordingPause() }
            Tool(R.drawable.ic_stop, stringResource(R.string.stop_recording), size = 44) { editor.stopRecording() }
        }
    }
}

@Composable
private fun left(seconds: Long): String {
    val h = (seconds / 3600).toInt()
    val m = (seconds / 60 % 60).toInt()
    return if (h > 0) stringResource(R.string.time_left_hours, h, m) else stringResource(R.string.time_left_minutes, m)
}

/** A level meter from -60 to 0 dBFS, with a clip light that stays on until tapped. */
@Composable
private fun Meter(level: Float, clipped: Boolean, onClear: () -> Unit, trigger: Float? = null) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Canvas(Modifier.weight(1f).height(14.dp).clip(RoundedCornerShape(3.dp))) {
            drawRect(Studio.lane)
            val db = if (level > 0) 20 * log10(level) else -100f
            val fill = ((db + 60) / 60).coerceIn(0f, 1f)
            val green = Color(0xFF3DBE6A)
            drawRect(green, size = Size(size.width * minOf(fill, 0.8f), size.height))
            if (fill > 0.8f) drawRect(Studio.playhead, Offset(size.width * 0.8f, 0f), Size(size.width * (minOf(fill, 0.95f) - 0.8f), size.height))
            if (fill > 0.95f) drawRect(Studio.record, Offset(size.width * 0.95f, 0f), Size(size.width * (fill - 0.95f), size.height))
            // Marks every 12 dB.
            for (mark in listOf(-48, -36, -24, -12)) {
                val x = size.width * (mark + 60) / 60f
                drawLine(Studio.background, Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
            }
            // Where sound-activated recording starts.
            trigger?.let { t ->
                val x = size.width * ((20 * log10(t) + 60) / 60).coerceIn(0f, 1f)
                drawLine(Color.White, Offset(x, 0f), Offset(x, size.height), 2.dp.toPx())
            }
        }
        Spacer(Modifier.width(8.dp))
        Text(
            stringResource(R.string.clip),
            Modifier.clip(RoundedCornerShape(3.dp))
                .background(if (clipped) Studio.record else Studio.lane)
                .clickable(onClick = onClear)
                .padding(horizontal = 6.dp, vertical = 1.dp),
            fontSize = 11.sp, color = if (clipped) Color.White else Studio.dim, fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
private fun BottomBar(editor: Editor, onInsert: () -> Unit, show: (Dialog) -> Unit) {
    Row(Modifier.fillMaxWidth().background(Studio.surface).height(56.dp)) {
        var edit by remember { mutableStateOf(false) }
        var view by remember { mutableStateOf(false) }
        val sel = editor.selection != null
        val any = editor.project.frames > 0
        Box(Modifier.weight(1f)) {
            Tab(R.drawable.ic_cut, stringResource(R.string.edit), enabled = editor.busy == null) { edit = true }
            DropdownMenu(edit, { edit = false }) {
                val close = { edit = false }
                MenuItem(stringResource(R.string.cut), sel, close, editor::cut)
                MenuItem(stringResource(R.string.copy), sel, close, editor::copy)
                MenuItem(stringResource(if (sel) R.string.paste_over else R.string.paste), editor.clipboard.isNotEmpty(), close, editor::paste)
                MenuItem(stringResource(R.string.delete), sel, close, editor::delete)
                MenuItem(stringResource(R.string.trim), sel, close, editor::trim)
                editor.lastApplied?.let { last ->
                    MenuItem(stringResource(R.string.apply_again, stringResource(last.effect.name)), editor.canApplyAgain, close, editor::applyAgain)
                }
                MenuItem(stringResource(R.string.insert_file), true, close, onInsert)
                MenuItem(stringResource(R.string.insert_silence_menu), true, close) { show(Dialog.Silence) }
                MenuItem(stringResource(R.string.select_all), any, close, editor::selectAll)
                if (editor.canSplit(editor.lane)) {
                    MenuItem(stringResource(R.string.split_stereo), editor.busy == null, close) { editor.splitStereo(editor.lane) }
                }
                MenuItem(stringResource(R.string.duplicate_track), editor.busy == null, close) { editor.duplicateTrack(editor.lane) }
            }
        }
        Box(Modifier.weight(1f)) {
            Tab(R.drawable.ic_effects, stringResource(R.string.effects), enabled = editor.ready && editor.busy == null) { editor.openEffects() }
        }
        Box(Modifier.weight(1f)) {
            Tab(R.drawable.ic_view, stringResource(R.string.view)) { view = true }
            DropdownMenu(view, { view = false }) {
                val close = { view = false }
                MenuItem(stringResource(R.string.zoom_selection), sel, close, editor::zoomToSelection)
                MenuItem(stringResource(R.string.zoom_fit), any, close, editor::zoomToFit)
                MenuItem(stringResource(if (editor.spectrogramView) R.string.show_waveform else R.string.show_spectrogram), true, close) {
                    editor.spectrogramView = !editor.spectrogramView
                }
                DropdownMenuItem(
                    { Text(stringResource(R.string.s_snap_zero)) },
                    { editor.snapToZero = !editor.snapToZero },
                    trailingIcon = { if (editor.snapToZero) Icon(painterResource(R.drawable.ic_check), null) },
                )
                MenuItem(stringResource(R.string.menu_analyse), any, close) { show(Dialog.Analyse) }
                MenuItem(stringResource(R.string.menu_history), true, close) { show(Dialog.History) }
            }
        }
    }
}

@Composable
private fun MenuItem(label: String, enabled: Boolean, close: () -> Unit, action: () -> Unit) =
    DropdownMenuItem({ Text(label) }, { close(); action() }, enabled = enabled)

@Composable
private fun Tab(@DrawableRes icon: Int, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    val color = if (enabled) Studio.text else Studio.dim.copy(alpha = 0.5f)
    Column(
        Modifier.fillMaxSize().clickable(enabled = enabled, onClick = onClick),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(painterResource(icon), null, Modifier.size(22.dp), tint = color)
        Text(label, fontSize = 12.sp, color = color)
    }
}

@Composable
fun Tool(
    @DrawableRes icon: Int, label: String, size: Int = 26, tint: Color = Studio.text, enabled: Boolean = true,
    onClick: () -> Unit,
) {
    IconButton(onClick, enabled = enabled, modifier = Modifier.size((size + 22).dp)) {
        Icon(
            painterResource(icon), label, Modifier.size(size.dp),
            tint = if (enabled) tint else tint.copy(alpha = 0.3f),
        )
    }
}

/** A history step's label, stored as a key, in the user's language. */
@Composable
private fun historyLabel(key: String): String {
    val effect = if (key.startsWith(Labels.EFFECT)) Effects.byId(key.removePrefix(Labels.EFFECT)) else null
    if (effect != null) return stringResource(effect.name)
    if (key.startsWith(Labels.TRACK)) return stringResource(R.string.track_settings)
    return stringResource(
        when (key) {
            Labels.NEW -> R.string.h_new
            Labels.OPEN -> R.string.h_open
            Labels.CUT -> R.string.cut
            Labels.DELETE -> R.string.delete
            Labels.PASTE -> R.string.paste
            Labels.TRIM -> R.string.trim
            Labels.SILENCE -> R.string.h_silence
            Labels.RECORD -> R.string.record
            Labels.RECOVERED -> R.string.h_recovered
            Labels.INSERT -> R.string.h_insert
            Labels.SPLIT -> R.string.split_stereo
            Labels.JOIN -> R.string.h_join
            Labels.DUPLICATE -> R.string.duplicate_track
            Labels.DELETE_TRACK -> R.string.delete_track
            Labels.MOVE_TRACK -> R.string.h_move_track
            else -> return key
        },
    )
}
