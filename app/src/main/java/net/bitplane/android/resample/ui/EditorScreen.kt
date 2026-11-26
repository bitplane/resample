package net.bitplane.android.resample.ui

import androidx.annotation.DrawableRes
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.bitplane.android.resample.Editor
import net.bitplane.android.resample.R
import net.bitplane.android.resample.Selection
import net.bitplane.android.resample.audio.Document

@Composable
fun EditorScreen(editor: Editor, onOpen: () -> Unit) {
    LaunchedEffect(editor.playing) {
        while (editor.playing) withFrameNanos { editor.tick() }
    }
    Column(
        Modifier
            .fillMaxSize()
            .background(Studio.background)
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        TopBar(editor, onOpen)
        val doc = editor.document
        val importing = editor.importing
        if (importing != null) LinearProgressIndicator(progress = { importing }, Modifier.fillMaxWidth())
        if (doc == null) {
            Empty(editor, onOpen, Modifier.weight(1f))
        } else {
            Overview(editor, doc, Modifier.fillMaxWidth().height(44.dp).padding(horizontal = 8.dp, vertical = 4.dp))
            Ruler(editor, doc, Modifier.fillMaxWidth().height(26.dp))
            Waveform(editor, doc, Modifier.fillMaxWidth().weight(1f))
            Readout(editor, doc)
            Transport(editor)
            BottomBar(editor)
        }
    }
    editor.error?.let { message ->
        AlertDialog(
            onDismissRequest = { editor.error = null },
            confirmButton = { TextButton({ editor.error = null }) { Text("OK") } },
            title = { Text("Couldn't open that") },
            text = { Text(message) },
        )
    }
}

@Composable
private fun TopBar(editor: Editor, onOpen: () -> Unit) {
    Row(Modifier.fillMaxWidth().height(52.dp).padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            editor.name ?: "Resample", Modifier.weight(1f),
            style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        Tool(R.drawable.ic_undo, "Undo", enabled = false) {}
        Tool(R.drawable.ic_redo, "Redo", enabled = false) {}
        var menu by remember { mutableStateOf(false) }
        Box {
            Tool(R.drawable.ic_more, "More") { menu = true }
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem({ Text("Open…") }, { menu = false; onOpen() })
                DropdownMenuItem({ Text("Export…") }, {}, enabled = false)
                DropdownMenuItem({ Text("Settings") }, {}, enabled = false)
            }
        }
    }
}

@Composable
private fun Empty(editor: Editor, onOpen: () -> Unit, modifier: Modifier) {
    Column(
        modifier.fillMaxWidth().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (editor.importing != null) {
            Text("Opening…", color = Studio.dim)
            return
        }
        Button(onOpen, Modifier.fillMaxWidth().height(56.dp)) {
            Icon(painterResource(R.drawable.ic_open), null)
            Spacer(Modifier.width(12.dp))
            Text("Open a file", fontSize = 17.sp)
        }
        Spacer(Modifier.height(16.dp))
        Text("Audio, or the sound from a video.", color = Studio.dim)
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
        confirmButton = { TextButton({ seconds?.let(onTime) }, enabled = seconds != null) { Text("Set") } },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun Transport(editor: Editor) {
    Row(
        Modifier.fillMaxWidth().height(64.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Tool(R.drawable.ic_skip_start, "Go to start") { editor.toStart() }
        Tool(
            if (editor.playing) R.drawable.ic_pause else R.drawable.ic_play,
            if (editor.playing) "Pause" else "Play", size = 40,
        ) { editor.togglePlay() }
        Tool(R.drawable.ic_loop, "Loop", tint = if (editor.looping) Studio.accent else Studio.dim) {
            editor.looping = !editor.looping
        }
        Tool(R.drawable.ic_record, "Record", tint = Studio.record, enabled = false) {}
    }
}

@Composable
private fun BottomBar(editor: Editor) {
    Row(Modifier.fillMaxWidth().background(Studio.surface).height(56.dp)) {
        var edit by remember { mutableStateOf(false) }
        var view by remember { mutableStateOf(false) }
        Box(Modifier.weight(1f)) {
            Tab(R.drawable.ic_cut, "Edit") { edit = true }
            DropdownMenu(edit, { edit = false }) {
                for (item in listOf("Cut", "Copy", "Paste", "Delete", "Trim to selection", "Insert silence", "Mix paste")) {
                    DropdownMenuItem({ Text(item) }, {}, enabled = false)
                }
                DropdownMenuItem({ Text("Select all") }, { edit = false; editor.selectAll() })
            }
        }
        Box(Modifier.weight(1f)) { Tab(R.drawable.ic_effects, "Effects", enabled = false) {} }
        Box(Modifier.weight(1f)) {
            Tab(R.drawable.ic_view, "View") { view = true }
            DropdownMenu(view, { view = false }) {
                DropdownMenuItem(
                    { Text("Zoom to selection") }, { view = false; editor.zoomToSelection() },
                    enabled = editor.selection != null,
                )
                DropdownMenuItem({ Text("Zoom to fit") }, { view = false; editor.zoomToFit() })
            }
        }
    }
}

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
private fun Tool(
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
