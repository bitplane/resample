package net.bitplane.android.resample.ui

import android.content.Context
import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import net.bitplane.android.resample.fx.EQ_BANDS
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.bitplane.android.resample.Editor
import net.bitplane.android.resample.R
import net.bitplane.android.resample.Settings
import net.bitplane.android.resample.fx.Category
import net.bitplane.android.resample.fx.ChoiceParam
import net.bitplane.android.resample.fx.Effect
import net.bitplane.android.resample.fx.Effects
import net.bitplane.android.resample.fx.Kind
import net.bitplane.android.resample.fx.NumberParam
import net.bitplane.android.resample.fx.Param
import net.bitplane.android.resample.fx.TextParam
import net.bitplane.android.resample.fx.Values
import net.bitplane.android.resample.fx.ToggleParam
import net.bitplane.android.resample.search.Search
import net.bitplane.android.resample.search.Searchable
import net.bitplane.android.resample.search.Terms
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln

/** The effects sheet: the browser, or an effect's panel. */
@Composable
fun EffectsSheet(editor: Editor, settings: Settings, modifier: Modifier) {
    Column(modifier.background(Studio.surface)) {
        val e = editor.effect
        if (e == null) Browser(editor, settings) else Panel(editor, settings, e)
    }
}

/** Effects as search sees them: in the user's language, and in English behind that. */
private fun searchables(context: Context): List<Searchable<Effect>> {
    val local = context.resources
    val english = if (local.configuration.locales[0].language == "en") null else {
        context.createConfigurationContext(Configuration(local.configuration).apply { setLocale(Locale.ENGLISH) }).resources
    }
    fun terms(r: android.content.res.Resources, e: Effect) =
        Terms(r.getString(e.name), r.getStringArray(e.keywords).toList(), r.getString(e.about))
    return Effects.all.map { Searchable(it, terms(local, it), english?.let { r -> terms(r, it) }) }
}

@Composable
private fun Browser(editor: Editor, settings: Settings) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val locale = LocalConfiguration.current.locales[0]
    val index = remember(locale) { searchables(context) }
    var query by rememberSaveable { mutableStateOf("") }
    var category by rememberSaveable { mutableStateOf<Category?>(null) }
    BackHandler {
        when {
            query.isNotEmpty() -> query = ""
            category != null -> category = null
            else -> editor.closeEffects()
        }
    }

    Row(Modifier.fillMaxWidth().padding(start = 8.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        if (category != null && query.isEmpty()) Tool(R.drawable.ic_back, stringResource(R.string.back)) { category = null }
        TextField(
            query, { query = it }, Modifier.weight(1f),
            placeholder = { Text(stringResource(R.string.search_effects)) },
            leadingIcon = { Icon(painterResource(R.drawable.ic_search), null) },
            singleLine = true,
            colors = TextFieldDefaults.colors(
                focusedContainerColor = Studio.lane, unfocusedContainerColor = Studio.lane,
                focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
            ),
            shape = RoundedCornerShape(24.dp),
        )
        Tool(R.drawable.ic_close, stringResource(R.string.close)) { editor.closeEffects() }
    }

    val starred = settings.starredEffects.toSet()
    val recent = settings.recentEffects
    when {
        query.isNotBlank() -> {
            val found = Search.find(index, query) { e ->
                (if (e.id in starred) 15 else 0) + (if (e.id in recent) 10 else 0)
            }
            if (found.isEmpty()) {
                Text(stringResource(R.string.no_effects_found), Modifier.padding(24.dp), color = Studio.dim)
            } else {
                EffectList(found, editor::slowHere) { editor.choose(it) }
            }
        }
        category != null -> EffectList(Effects.all.filter { it.category == category }, editor::slowHere) { editor.choose(it) }
        else -> Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = 8.dp)) {
            Chips(stringResource(R.string.recent), recent.mapNotNull(Effects::byId)) { editor.choose(it) }
            Chips("★", starred.mapNotNull(Effects::byId)) { editor.choose(it) }
            val used = Effects.all.map { it.category }.toSet()
            for (row in Category.entries.filter { it in used }.chunked(2)) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                    for (c in row) {
                        Box(
                            Modifier.weight(1f).padding(4.dp).clip(RoundedCornerShape(10.dp)).background(Studio.lane)
                                .clickable { category = c }.padding(horizontal = 14.dp, vertical = 16.dp),
                        ) {
                            Column {
                                Text(stringResource(c.label), color = Studio.text, fontSize = 16.sp)
                                Text(
                                    Effects.all.filter { it.category == c }.take(3).joinToString(" · ") { resources.getString(it.name) },
                                    color = Studio.dim, fontSize = 12.sp, maxLines = 1,
                                )
                            }
                        }
                    }
                    if (row.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun Chips(label: String, effects: List<Effect>, onPick: (Effect) -> Unit) {
    if (effects.isEmpty()) return
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = Studio.dim, fontSize = 13.sp, modifier = Modifier.width(64.dp))
        for (e in effects) {
            Text(
                stringResource(e.name),
                Modifier.padding(end = 8.dp).clip(RoundedCornerShape(16.dp)).background(Studio.lane)
                    .clickable { onPick(e) }.padding(horizontal = 12.dp, vertical = 6.dp),
                color = Studio.text, fontSize = 14.sp,
            )
        }
    }
}

@Composable
private fun EffectList(effects: List<Effect>, slow: (Effect) -> Boolean, onPick: (Effect) -> Unit) {
    // Back to the top whenever the results change, so the best match is in view as you type.
    val state = rememberLazyListState()
    LaunchedEffect(effects) { state.scrollToItem(0) }
    LazyColumn(Modifier.fillMaxWidth(), state) {
        items(effects, key = { it.id }) { e ->
            Column(Modifier.fillMaxWidth().clickable { onPick(e) }.padding(horizontal = 20.dp, vertical = 10.dp)) {
                Text(stringResource(e.name), color = Studio.text, fontSize = 16.sp)
                Text(stringResource(e.about), color = Studio.dim, fontSize = 13.sp)
                if (slow(e)) Text(stringResource(R.string.slow_here), color = Studio.playhead, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun ColumnScope.Panel(editor: Editor, settings: Settings, e: Effect) {
    val values = editor.values ?: return
    // Read so the panel redraws when values change; each row is then given its own value, as a
    // number, so it redraws too. (Given the shared Values object, rows were skipped as unchanged.)
    editor.valuesVersion
    BackHandler { editor.browse() }
    var presets by remember { mutableStateOf(false) }

    Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Tool(R.drawable.ic_back, stringResource(R.string.back)) { editor.browse() }
        Column(Modifier.weight(1f)) {
            Text(stringResource(e.name), color = Studio.text, fontSize = 18.sp, fontWeight = FontWeight.Medium)
            Text(editor.targetDescription(), color = Studio.dim, fontSize = 12.sp)
        }
        val starred = e.id in settings.starredEffects
        Tool(
            if (starred) R.drawable.ic_star else R.drawable.ic_star_border,
            stringResource(if (starred) R.string.unstar else R.string.star),
            tint = if (starred) Studio.playhead else Studio.dim,
        ) { settings.toggleStar(e.id) }
        Box {
            TextButton({ presets = true }) { Text(stringResource(R.string.presets)) }
            DropdownMenu(presets, { presets = false }) {
                DropdownMenuItem({ Text(stringResource(R.string.preset_default)) }, { presets = false; editor.applyPreset(null) })
                for (p in e.presets) DropdownMenuItem({ Text(stringResource(p.name)) }, { presets = false; editor.applyPreset(p) })
            }
        }
    }

    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
        // What it measured or learned, or that it's measuring.
        val measuring = editor.measuring
        if (measuring != null) {
            Working(stringResource(R.string.measuring), measuring, inset = 0.dp)
        } else {
            editor.effectInfo()?.let { info ->
                Text(stringResource(info.format, *info.args), Modifier.padding(vertical = 6.dp), color = Studio.accent, fontSize = 14.sp)
            }
        }
        // How long it'd take to make, when that's worth knowing before starting.
        editor.applyEstimate?.let { seconds ->
            Text(stringResource(R.string.takes_about, Times.roughly(seconds)), Modifier.padding(vertical = 4.dp), color = Studio.dim, fontSize = 13.sp)
        }
        if (e.learns) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(editor::learn, enabled = editor.selection != null && !editor.learning) {
                    Text(stringResource(R.string.learn_from_selection))
                }
                if (editor.usingLearned && e.analyses) {
                    TextButton(editor::forgetLearned) { Text(stringResource(R.string.use_automatic)) }
                }
            }
        }
        if (e.params.isEmpty()) {
            Text(stringResource(e.about), color = Studio.dim, modifier = Modifier.padding(vertical = 12.dp))
        }
        val selected = editor.selection != null
        val shown = e.params.filter { e.shows(it, selected, values) }
        if (e.bands) {
            val bands = shown.filterIsInstance<NumberParam>()
            // The numbers themselves, not the shared Values: Compose would see the same object and skip.
            Bands(e, bands, bands.map { values.number(it.id) }, values, editor.document.sampleRate) { id, v -> editor.setValue(id, v) }
        }
        for (p in shown) if (!e.bands || p !is NumberParam) {
            if (p is TextParam) TextRow(p, values.text(p.id)) { editor.setText(p.id, it) }
            else ParamRow(p, values.number(p.id)) { editor.setValue(p.id, it) }
        }
    }

    val busy = editor.busy
    if (busy != null) {
        Working(null, busy, onCancel = editor::cancel)
    } else {
        PlayWaiting(editor)
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedButton(editor::togglePreview, enabled = editor.effectReady) {
                Icon(painterResource(if (editor.previewing) R.drawable.ic_stop else R.drawable.ic_play), null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.preview))
            }
            if (e.kind != Kind.Format && e.kind != Kind.Generate) {
                OutlinedButton(editor::toggleBypass, enabled = editor.previewing) {
                    Text(stringResource(if (editor.bypass) R.string.ab_original else R.string.ab_effect))
                }
            }
            Spacer(Modifier.weight(1f))
            Button(editor::applyEffect, enabled = editor.effectReady) { Text(stringResource(R.string.apply)) }
        }
    }
}

/** Preview or playback waiting for rendering: preparing before it starts, catching up after. */
@Composable
fun PlayWaiting(editor: Editor) {
    val waiting = editor.playWaiting ?: return
    if (!editor.playing) return
    Working(stringResource(if (editor.playStarted) R.string.catching_up else R.string.preparing), waiting)
}

@Composable
private fun ParamRow(p: Param, value: Double, onChange: (Double) -> Unit) {
    when (p) {
        is NumberParam -> NumberRow(p, value, onChange)
        is ChoiceParam -> {
            var open by remember { mutableStateOf(false) }
            Box {
                Row(Modifier.fillMaxWidth().clickable { open = true }.padding(vertical = 12.dp)) {
                    Text(stringResource(p.label), Modifier.weight(1f), color = Studio.text)
                    Text(stringResource(p.options[value.toInt()]), color = Studio.accent)
                }
                DropdownMenu(open, { open = false }) {
                    p.options.forEachIndexed { i, o ->
                        DropdownMenuItem({ Text(stringResource(o)) }, { open = false; onChange(i.toDouble()) })
                    }
                }
            }
        }
        is TextParam -> {}
        is ToggleParam -> Row(
            Modifier.fillMaxWidth().clickable { onChange(if (value != 0.0) 0.0 else 1.0) }.padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(p.label), Modifier.weight(1f), color = Studio.text)
            Switch(value != 0.0, { onChange(if (it) 1.0 else 0.0) })
        }
    }
}

/**
 * A graphic equaliser's faders: one vertical slider per band, its value above (tap to type) and its
 * name below, over the effect's frequency response on the same log scale. Double-tap a slider to
 * put it back to its default.
 */
@Composable
private fun Bands(e: Effect, params: List<NumberParam>, current: List<Double>, values: Values, rate: Int, onChange: (String, Double) -> Unit) {
    var typing by remember { mutableStateOf<NumberParam?>(null) }
    val locale = LocalConfiguration.current.locales[0]
    Box(Modifier.fillMaxWidth().height(230.dp).padding(vertical = 6.dp)) {
        // The response behind: the bands are an octave apart, so each slider's column is its frequency.
        // Redrawn whenever this recomposes with new band values: the drawing lambda is new each time.
        Canvas(Modifier.fillMaxSize().padding(top = 22.dp, bottom = 22.dp)) {
            val n = params.size
            val col = size.width / n
            val p0 = params.first()
            fun y(db: Double) = (size.height * (1 - (db - p0.min) / (p0.max - p0.min))).toFloat()
            drawLine(Studio.grid, Offset(0f, y(0.0)), Offset(size.width, y(0.0)), 1.dp.toPx())
            val path = Path()
            val steps = 200
            for (k in 0..steps) {
                // Column centres are octaves from the first band: x maps to log frequency.
                val octave = -0.5 + k.toDouble() / steps * n
                val hz = EQ_BANDS.first() * Math.pow(2.0, octave)
                if (hz >= rate / 2.0) break
                val db = (e.response(values, rate, hz) ?: 0.0).coerceIn(p0.min, p0.max)
                val px = ((octave + 0.5) * col).toFloat()
                if (k == 0) path.moveTo(px, y(db)) else path.lineTo(px, y(db))
            }
            drawPath(path, Studio.accent.copy(alpha = 0.7f), style = Stroke(2.dp.toPx()))
        }
        Row(Modifier.fillMaxSize()) {
            params.forEachIndexed { i, p ->
                Column(Modifier.weight(1f).fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        String.format(locale, "%+.0f", current[i]).replace('-', '−'),
                        Modifier.clickable { typing = p }.height(22.dp), color = Studio.accent, fontSize = 11.sp,
                    )
                    VerticalSlider(
                        ((current[i] - p.min) / (p.max - p.min)).toFloat(),
                        { onChange(p.id, round(p, p.min + it * (p.max - p.min))) },
                        { onChange(p.id, p.default) },
                        Modifier.weight(1f).fillMaxWidth(),
                    )
                    Text(stringResource(p.label), Modifier.height(22.dp), color = Studio.dim, fontSize = 10.sp, maxLines = 1)
                }
            }
        }
    }
    typing?.let { p ->
        NumberDialog(p, current[params.indexOf(p)], { typing = null }) {
            onChange(p.id, it.coerceIn(p.min, p.max))
            typing = null
        }
    }
}

/** A slider standing up: drag anywhere on it, from the bottom (0) to the top (1). */
@Composable
private fun VerticalSlider(value: Float, onChange: (Float) -> Unit, onReset: () -> Unit, modifier: Modifier) {
    val latest by rememberUpdatedState(onChange)
    val reset by rememberUpdatedState(onReset)
    Canvas(
        modifier
            .pointerInput(Unit) {
                detectTapGestures(onDoubleTap = { reset() }, onPress = { latest((1 - it.y / size.height).coerceIn(0f, 1f)) })
            }
            .pointerInput(Unit) {
                detectVerticalDragGestures { change, _ ->
                    change.consume()
                    latest((1 - change.position.y / size.height).coerceIn(0f, 1f))
                }
            },
    ) {
        val x = size.width / 2
        val thumb = size.height * (1 - value)
        val mid = size.height / 2
        drawLine(Studio.grid, Offset(x, 0f), Offset(x, size.height), 3.dp.toPx(), cap = StrokeCap.Round)
        // Filled from the middle (flat) to the value: up for boost, down for cut.
        drawLine(Studio.accent, Offset(x, mid), Offset(x, thumb), 3.dp.toPx())
        drawCircle(Studio.accent, 8.dp.toPx(), Offset(x, thumb))
    }
}

@Composable
private fun TextRow(p: TextParam, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value, { typed -> onChange(typed.filter { it.uppercaseChar() in p.allowed || it in p.allowed }) },
        Modifier.fillMaxWidth().padding(vertical = 6.dp),
        label = { Text(stringResource(p.label)) }, singleLine = true,
    )
}

/** A slider, with the value beside it to tap and type. Log-scaled where the parameter says. */
@Composable
private fun NumberRow(p: NumberParam, value: Double, onChange: (Double) -> Unit) {
    var typing by remember { mutableStateOf(false) }
    fun toSlider(v: Double) = if (p.log) ((ln(v) - ln(p.min)) / (ln(p.max) - ln(p.min))).toFloat()
    else ((v - p.min) / (p.max - p.min)).toFloat()
    fun fromSlider(x: Float) = if (p.log) exp(ln(p.min) + x * (ln(p.max) - ln(p.min))) else p.min + x * (p.max - p.min)

    Column(Modifier.fillMaxWidth().padding(top = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(p.label), Modifier.weight(1f), color = Studio.text)
            Text(
                formatValue(p, value),
                Modifier.clip(RoundedCornerShape(6.dp)).clickable { typing = true }.padding(horizontal = 6.dp, vertical = 2.dp),
                color = Studio.accent, fontFamily = FontFamily.Monospace,
            )
        }
        Slider(toSlider(value), { onChange(round(p, fromSlider(it))) }, Modifier.height(32.dp))
    }
    if (typing) NumberDialog(p, value, { typing = false }) {
        onChange(it.coerceIn(p.min, p.max))
        typing = false
    }
}

private fun round(p: NumberParam, v: Double): Double {
    var scale = 1.0
    repeat(p.decimals) { scale *= 10 }
    return Math.round(v * scale) / scale
}

/** A value with its unit, in the user's number format: "−12.0 dB", "1,5 s". */
fun formatValue(p: NumberParam, v: Double): String {
    val number = String.format(Locale.getDefault(), "%.${p.decimals}f", v).replace('-', '−')
    return if (p.unit.symbol.isEmpty()) number else "$number ${p.unit.symbol}"
}

@Composable
private fun NumberDialog(p: NumberParam, value: Double, onDismiss: () -> Unit, onValue: (Double) -> Unit) {
    var text by remember { mutableStateOf(String.format(Locale.getDefault(), "%.${p.decimals}f", value)) }
    val parsed = text.trim().replace(',', '.').replace('−', '-').toDoubleOrNull()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(p.label)) },
        text = {
            OutlinedTextField(
                text, { text = it }, singleLine = true, isError = parsed == null,
                suffix = { Text(p.unit.symbol) },
                supportingText = { Text(formatValue(p, p.min) + " – " + formatValue(p, p.max)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            )
        },
        confirmButton = { TextButton({ parsed?.let(onValue) }, enabled = parsed != null) { Text(stringResource(R.string.ok)) } },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
