package net.bitplane.android.resample.ui

import androidx.annotation.DrawableRes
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
import androidx.compose.ui.platform.LocalView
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
import net.bitplane.android.resample.R
import net.bitplane.android.resample.Settings
import net.bitplane.android.resample.audio.Document
import net.bitplane.android.resample.audio.Selection
import kotlin.math.log10

@Composable
fun EditorScreen(editor: Editor, settings: Settings, onOpen: () -> Unit, onRecord: () -> Unit, onSettings: () -> Unit) {
    LaunchedEffect(editor.playing, editor.recording) {
        while (editor.playing || editor.recording) withFrameNanos { editor.tick() }
    }
    val view = LocalView.current
    SideEffect { view.keepScreenOn = editor.recording && settings.keepScreenOn }

    var dialog by remember { mutableStateOf<Dialog?>(null) }
    Box(Modifier.fillMaxSize().background(Studio.background)) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            TopBar(editor, onOpen, onSettings) { dialog = it }
            val importing = editor.importing
            if (importing != null) LinearProgressIndicator(progress = { importing }, Modifier.fillMaxWidth())
            val doc = editor.document
            Overview(editor, doc, Modifier.fillMaxWidth().height(44.dp).padding(horizontal = 8.dp, vertical = 4.dp))
            Ruler(editor, doc, Modifier.fillMaxWidth().height(26.dp))
            Box(Modifier.fillMaxWidth().weight(1f)) {
                Waveform(editor, doc, Modifier.fillMaxSize())
                if (doc.frames == 0L && !editor.recording && editor.importing == null) Blank(Modifier.align(Alignment.Center))
            }
            if (editor.recording) {
                RecordingBar(editor, settings)
            } else {
                Readout(editor, doc)
                Transport(editor, onRecord)
                BottomBar(editor) { dialog = it }
            }
        }
        Note(editor, Modifier.align(Alignment.BottomCenter).padding(bottom = 140.dp))
    }

    when (dialog) {
        Dialog.History -> HistoryDialog(editor) { dialog = null }
        Dialog.Silence -> TimeDialog("Insert silence", "0:01.000", { dialog = null }) { seconds ->
            editor.insertSilence(editor.frames(seconds))
            dialog = null
        }
        null -> {}
    }
    editor.error?.let { message ->
        AlertDialog(
            onDismissRequest = { editor.error = null },
            confirmButton = { TextButton({ editor.error = null }) { Text("OK") } },
            text = { Text(message) },
        )
    }
}

private enum class Dialog { History, Silence }

@Composable
private fun Blank(modifier: Modifier) {
    Text(
        "Press ● to record,\nor open a file from the ⋮ menu.",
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
private fun TopBar(editor: Editor, onOpen: () -> Unit, onSettings: () -> Unit, show: (Dialog) -> Unit) {
    Row(Modifier.fillMaxWidth().height(52.dp).padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            editor.title, Modifier.weight(1f),
            style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        Tool(R.drawable.ic_undo, "Undo", enabled = editor.canUndo) { editor.undo() }
        Tool(R.drawable.ic_redo, "Redo", enabled = editor.canRedo) { editor.redo() }
        var menu by remember { mutableStateOf(false) }
        Box {
            Tool(R.drawable.ic_more, "More") { menu = true }
            DropdownMenu(menu, { menu = false }) {
                val idle = !editor.recording
                DropdownMenuItem({ Text("New") }, { menu = false; editor.newDocument() }, enabled = idle)
                DropdownMenuItem({ Text("Open…") }, { menu = false; onOpen() }, enabled = idle)
                DropdownMenuItem({ Text("Export…") }, {}, enabled = false)
                DropdownMenuItem({ Text("History…") }, { menu = false; show(Dialog.History) }, enabled = idle)
                DropdownMenuItem({ Text("Settings") }, { menu = false; onSettings() })
            }
        }
    }
}

/** The selection, or the cursor, as times you can tap to type. */
@Composable
private fun Readout(editor: Editor, doc: Document) {
    var typing by remember { mutableStateOf<Field?>(null) }
    val sel = editor.selection
    val time = { frames: Long -> Times.format(editor.seconds(frames)) }
    Row(
        Modifier.fillMaxWidth().background(Studio.surface).padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (sel == null) {
            Value("Cursor", time(editor.cursor)) { typing = Field.Cursor }
            Spacer(Modifier.weight(1f))
            Value("Length", time(doc.frames)) {}
        } else {
            Value("Start", time(sel.start)) { typing = Field.Start }
            Spacer(Modifier.weight(1f))
            Value("End", time(sel.end)) { typing = Field.End }
            Spacer(Modifier.weight(1f))
            Value("Length", time(sel.frames)) { typing = Field.Length }
        }
    }
    typing?.let { field ->
        TimeDialog(field.label, time(field.get(editor, doc)), { typing = null }) { seconds ->
            field.set(editor, doc, editor.frames(seconds).coerceIn(0, doc.frames))
            typing = null
        }
    }
}

private enum class Field(val label: String) {
    Cursor("Cursor"), Start("Selection start"), End("Selection end"), Length("Selection length");

    fun get(e: Editor, doc: Document): Long = when (this) {
        Cursor -> e.cursor
        Start -> e.selection?.start ?: 0
        End -> e.selection?.end ?: doc.frames
        Length -> e.selection?.frames ?: 0
    }

    fun set(e: Editor, doc: Document, v: Long) {
        val s = e.selection
        when (this) {
            Cursor -> e.placeCursor(v)
            Start -> e.select(Selection.between(v, s?.end ?: doc.frames))
            End -> e.select(Selection.between(s?.start ?: 0, v))
            Length -> s?.let { e.select(Selection.between(it.start, minOf(doc.frames, it.start + v))) }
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
                supportingText = { Text("Like 1:02.5, or seconds") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
        },
        confirmButton = { TextButton({ seconds?.let(onTime) }, enabled = seconds != null) { Text("OK") } },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun HistoryDialog(editor: Editor, onDismiss: () -> Unit) {
    val history = editor.history
    val list = rememberLazyListState(history.index)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("History") },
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
                            state.label, Modifier.weight(1f),
                            color = if (undone) Studio.dim else Studio.text,
                            fontWeight = if (current) FontWeight.Bold else FontWeight.Normal,
                        )
                        Text(
                            Times.format(state.document.frames / state.document.sampleRate.toDouble(), 1),
                            color = Studio.dim, fontFamily = FontFamily.Monospace, fontSize = 13.sp,
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onDismiss) { Text("Done") } },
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
        Tool(R.drawable.ic_skip_start, "Go to start", enabled = !empty) { editor.toStart() }
        Tool(
            if (editor.playing) R.drawable.ic_pause else R.drawable.ic_play,
            if (editor.playing) "Pause" else "Play", size = 40, enabled = !empty,
        ) { editor.togglePlay() }
        Tool(R.drawable.ic_loop, "Loop", tint = if (editor.looping) Studio.accent else Studio.dim, enabled = !empty) {
            editor.looping = !editor.looping
        }
        Tool(R.drawable.ic_record, if (editor.selection != null) "Record over selection" else "Record", tint = Studio.record, enabled = editor.ready) {
            onRecord()
        }
    }
}

/** While recording: the meter, the time, storage left, and pause and stop. */
@Composable
private fun RecordingBar(editor: Editor, settings: Settings) {
    Column(Modifier.fillMaxWidth().background(Studio.surface).padding(12.dp)) {
        Meter(editor.level, editor.clipped, editor::clearClip)
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(10.dp).clip(CircleShape).background(if (editor.recordingPaused) Studio.dim else Studio.record))
            Spacer(Modifier.width(8.dp))
            Text(
                Times.format(editor.seconds(editor.recorded), 1),
                fontFamily = FontFamily.Monospace, fontSize = 22.sp, color = Studio.text,
            )
            Spacer(Modifier.weight(1f))
            Text(left(editor.secondsLeft), color = Studio.dim, fontSize = 13.sp)
        }
        Row(Modifier.fillMaxWidth().clickable { settings.keepScreenOn = !settings.keepScreenOn }, verticalAlignment = Alignment.CenterVertically) {
            Checkbox(settings.keepScreenOn, { settings.keepScreenOn = it })
            Text("Keep the screen on", color = Studio.text)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            Tool(
                if (editor.recordingPaused) R.drawable.ic_record else R.drawable.ic_pause,
                if (editor.recordingPaused) "Resume" else "Pause", size = 36,
                tint = if (editor.recordingPaused) Studio.record else Studio.text,
            ) { editor.toggleRecordingPause() }
            Tool(R.drawable.ic_stop, "Stop recording", size = 44) { editor.stopRecording() }
        }
    }
}

private fun left(seconds: Long): String {
    val h = seconds / 3600
    val m = seconds / 60 % 60
    return if (h > 0) "${h}h ${m}m left" else "${m}m left"
}

/** A level meter from -60 to 0 dBFS, with a clip light that stays on until tapped. */
@Composable
private fun Meter(level: Float, clipped: Boolean, onClear: () -> Unit) {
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
        }
        Spacer(Modifier.width(8.dp))
        Text(
            "CLIP",
            Modifier.clip(RoundedCornerShape(3.dp))
                .background(if (clipped) Studio.record else Studio.lane)
                .clickable(onClick = onClear)
                .padding(horizontal = 6.dp, vertical = 1.dp),
            fontSize = 11.sp, color = if (clipped) Color.White else Studio.dim, fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
private fun BottomBar(editor: Editor, show: (Dialog) -> Unit) {
    Row(Modifier.fillMaxWidth().background(Studio.surface).height(56.dp)) {
        var edit by remember { mutableStateOf(false) }
        var view by remember { mutableStateOf(false) }
        val sel = editor.selection != null
        val any = editor.document.frames > 0
        Box(Modifier.weight(1f)) {
            Tab(R.drawable.ic_cut, "Edit") { edit = true }
            DropdownMenu(edit, { edit = false }) {
                val close = { edit = false }
                MenuItem("Cut", sel, close, editor::cut)
                MenuItem("Copy", sel, close, editor::copy)
                MenuItem(if (sel) "Paste over selection" else "Paste", editor.clipboard != null, close, editor::paste)
                MenuItem("Delete", sel, close, editor::delete)
                MenuItem("Trim to selection", sel, close, editor::trim)
                MenuItem("Insert silence…", true, close) { show(Dialog.Silence) }
                MenuItem("Select all", any, close, editor::selectAll)
            }
        }
        Box(Modifier.weight(1f)) { Tab(R.drawable.ic_effects, "Effects", enabled = false) {} }
        Box(Modifier.weight(1f)) {
            Tab(R.drawable.ic_view, "View") { view = true }
            DropdownMenu(view, { view = false }) {
                DropdownMenuItem({ Text("Zoom to selection") }, { view = false; editor.zoomToSelection() }, enabled = sel)
                DropdownMenuItem({ Text("Zoom to fit") }, { view = false; editor.zoomToFit() }, enabled = any)
                DropdownMenuItem({ Text("History…") }, { view = false; show(Dialog.History) })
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
