package net.bitplane.android.resample.ui

import android.graphics.Paint
import android.graphics.Path
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.withClip
import net.bitplane.android.resample.Editor
import net.bitplane.android.resample.Ghost
import net.bitplane.android.resample.audio.Selection
import net.bitplane.android.resample.audio.Document
import net.bitplane.android.resample.audio.MinMax
import net.bitplane.android.resample.audio.clipped
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Draws a document's channels as waveforms, allocating nothing per frame once warmed up. */
private class WaveRenderer {
    private var columns = FloatArray(0)
    private var lines = FloatArray(0)
    private var samples = FloatArray(0)
    private val minMax = MinMax()
    private val path = Path()
    private val paint = Paint().apply { strokeWidth = 1f }
    private val stroke = Paint().apply {
        style = Paint.Style.STROKE
        isAntiAlias = true
    }
    private val dot = Paint().apply { isAntiAlias = true }
    /** Clip marks: where the audio is at full scale. */
    private val clipPaint = Paint().apply {
        strokeWidth = 1f
        isAntiAlias = true
        color = Studio.record.toArgb()
    }
    private var clipLines = FloatArray(0)

    /**
     * Draws [doc] as seen through [vp] into the rectangle at ([left], [top]), [vp].width wide and
     * [height] high: in [color], or [selColor] inside [sel].
     */
    fun draw(
        canvas: android.graphics.Canvas, doc: Document, vp: Viewport, left: Float, top: Float, height: Float,
        color: Color, selColor: Color, sel: Selection?, density: Float,
    ) {
        val width = vp.width
        if (width <= 0) return
        draw(canvas, doc, vp, left, top, height, color.toArgb(), density)
        if (sel == null) return
        val a = max(left, left + vp.xOf(sel.start))
        val b = min(left + width, left + vp.xOf(sel.end))
        if (a >= b) return
        canvas.withClip(a, top, b, top + height) {
            draw(canvas, doc, vp, left, top, height, selColor.toArgb(), density)
        }
    }

    private val ghostPaint = Paint().apply {
        strokeWidth = 1f
        color = Studio.playhead.copy(alpha = 0.55f).toArgb()
    }

    /** The open effect's output, drawn faintly over the waveform at [top], [height] high. */
    fun ghost(canvas: android.graphics.Canvas, g: Ghost, top: Float, height: Float) {
        val lane = height / g.columns.size
        for ((c, cols) in g.columns.withIndex()) {
            val n = cols.size / 2
            if (lines.size < n * 4) lines = FloatArray(n * 4)
            val mid = top + lane * (c + 0.5f)
            val amp = lane * 0.46f
            var k = 0
            for (i in 0 until n) {
                val lo = cols[2 * i]
                val hi = cols[2 * i + 1]
                if (lo > hi) continue
                val px = g.firstColumn + i + 0.5f
                val y1 = mid - hi.coerceIn(-1f, 1f) * amp
                lines[k++] = px; lines[k++] = y1; lines[k++] = px; lines[k++] = max(mid - lo.coerceIn(-1f, 1f) * amp, y1 + 1)
            }
            canvas.drawLines(lines, 0, k, ghostPaint)
        }
    }

    private fun draw(canvas: android.graphics.Canvas, doc: Document, vp: Viewport, left: Float, top: Float, height: Float, argb: Int, density: Float) {
        val lane = height / doc.channels
        val width = vp.width
        if (vp.perPixel >= 1) {
            if (columns.size < width * 2) columns = FloatArray(width * 2)
            if (lines.size < width * 4) lines = FloatArray(width * 4)
            if (clipLines.size < width * 4) clipLines = FloatArray(width * 4)
            paint.color = argb
            for (c in 0 until doc.channels) {
                val mid = top + lane * (c + 0.5f)
                val amp = lane * 0.46f
                doc.columns(c, vp.start, vp.perPixel, width, columns, minMax)
                var k = 0
                var m = 0
                for (x in 0 until width) {
                    val lo = columns[2 * x]
                    if (lo.isNaN()) continue
                    val hi = columns[2 * x + 1]
                    val y1 = mid - hi.coerceIn(-1f, 1f) * amp
                    val y2 = max(mid - lo.coerceIn(-1f, 1f) * amp, y1 + 1)
                    val px = left + x + 0.5f
                    lines[k++] = px; lines[k++] = y1; lines[k++] = px; lines[k++] = y2
                    // A clipped column is red, all the way.
                    if (clipped(hi) || clipped(lo)) {
                        clipLines[m++] = px; clipLines[m++] = y1; clipLines[m++] = px; clipLines[m++] = y2
                    }
                }
                canvas.drawLines(lines, 0, k, paint)
                if (m > 0) canvas.drawLines(clipLines, 0, m, clipPaint)
            }
        } else {
            // Close enough to see samples: join them up, and dot them when they're far apart.
            val first = floor(vp.start).toLong().coerceAtLeast(0)
            val last = min(ceil(vp.end).toLong() + 1, doc.frames)
            val n = (last - first).toInt()
            if (n <= 0) return
            if (samples.size < n * doc.channels) samples = FloatArray(n * doc.channels)
            doc.read(first, n, samples)
            stroke.color = argb
            stroke.strokeWidth = 1.5f * density
            dot.color = argb
            val dots = vp.perPixel < 1.0 / 6
            for (c in 0 until doc.channels) {
                val mid = top + lane * (c + 0.5f)
                val amp = lane * 0.46f
                path.rewind()
                for (i in 0 until n) {
                    val x = left + vp.xOf(first + i)
                    val y = mid - samples[i * doc.channels + c].coerceIn(-1f, 1f) * amp
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                    if (dots) canvas.drawCircle(x, y, 2.5f * density, dot)
                }
                canvas.drawPath(path, stroke)
                // Clipped samples get a red dot.
                for (i in 0 until n) {
                    val v = samples[i * doc.channels + c]
                    if (clipped(v)) canvas.drawCircle(left + vp.xOf(first + i), mid - v.coerceIn(-1f, 1f) * amp, 2.5f * density, clipPaint)
                }
            }
        }
    }
}

private enum class Mode { Pending, Select, Transform }

/** Where the magnifier is: over [x], showing around [frame] of track [lane]. */
private data class Loupe(val frame: Long, val x: Float, val lane: Int)

private class Taps {
    var time = 0L
    var x = 0f
}

/**
 * Where the lanes are in a waveform [area] pixels high: each track's [header] (when there are
 * several) above its waveform, sharing the height down to [minLane], then scrolling.
 */
private class Lanes(val count: Int, val area: Float, header: Float, minLane: Float, scroll: Float) {
    val header = if (count > 1) header else 0f
    val lane = if (count > 1) max(minLane, area / count - this.header) else area
    val stride = this.header + lane
    val maxScroll = max(0f, stride * count - area)
    val scroll = scroll.coerceIn(0f, maxScroll)

    fun headerTop(i: Int) = i * stride - scroll
    fun top(i: Int) = headerTop(i) + header
    fun at(y: Float) = ((y + scroll) / stride).toInt().coerceIn(0, count - 1)
}

/**
 * The tracks, a lane each. One finger selects (or drags a selection handle), across lanes if it
 * moves up or down; two fingers scroll (both ways) and zoom; a tap places the cursor, and a
 * double-tap selects the stretch of sound under it. With several tracks, each lane has a header:
 * its name (tap to select the track), mute, solo, and its settings.
 */
@Composable
fun Waveform(editor: Editor, modifier: Modifier = Modifier) {
    val density = LocalDensity.current
    val handleStrip = with(density) { 28.dp.toPx() }
    val headerPx = with(density) { HEADER.toPx() }
    val minLane = with(density) { 96.dp.toPx() }
    val renderer = remember { WaveRenderer() }
    val taps = remember { Taps() }
    var loupe by remember { mutableStateOf<Loupe?>(null) }
    var height by remember { mutableIntStateOf(0) }
    var scroll by remember { mutableFloatStateOf(0f) }
    var images by remember { mutableStateOf<List<SpectroImage?>>(emptyList()) }
    var sheet by remember { mutableStateOf<Int?>(null) }
    val measurer = rememberTextMeasurer()
    val spectrogram = editor.spectrogramView
    val tracks = editor.shownTracks
    val area = max(0f, height - handleStrip)
    val lanes = Lanes(tracks.size, area, headerPx, minLane, scroll)
    val layout by rememberUpdatedState(lanes)

    LaunchedEffect(editor.viewport, editor.effect) {
        if (editor.effect != null) editor.updateGhost()
    }
    // Spectrograms for whatever's in view, made in the background: the latest view each time
    // they're done, so they keep up while recording or scrolling without falling behind.
    LaunchedEffect(spectrogram, lanes.lane.toInt()) {
        if (!spectrogram) {
            images = emptyList()
            return@LaunchedEffect
        }
        val h = layout.lane.toInt()
        snapshotFlow { editor.shownTracks.map { it.document } to editor.viewport }.conflate().collect { (docs, vp) ->
            val old = images
            if (old.size == docs.size && old.withIndex().all { (i, im) -> im != null && im.doc === docs[i] && im.viewport == vp }) return@collect
            images = withContext(Dispatchers.Default) {
                docs.mapIndexed { i, d -> Spectrogram.make(d, vp, h) ?: old.getOrNull(i) }
            }
        }
    }
    Box(modifier.onSizeChanged {
        height = it.height
        editor.viewport = editor.viewport.resized(it.width, editor.shownTracks.maxOf { t -> t.document.frames })
    }) {
        Canvas(
            Modifier.fillMaxSize().pointerInput(Unit) {
                gestures(editor, handleStrip, taps, { layout }, { scroll = (scroll + it).coerceIn(0f, layout.maxScroll) }) { loupe = it }
            },
        ) {
            val vp = editor.viewport
            if (vp.width <= 0) return@Canvas
            val sel = editor.selection
            val selected = editor.lanes
            val d = density.density
            val ghosts = editor.ghosts

            clipRect(0f, 0f, size.width, area) {
                for ((i, track) in tracks.withIndex()) {
                    val top = lanes.top(i)
                    val h = lanes.lane
                    if (top > area || top + h < 0) continue
                    val doc = track.document
                    val on = i in selected
                    drawRect(Studio.lane, Offset(0f, top), size.copy(height = h))
                    val img = images.getOrNull(i)
                    if (spectrogram && img != null) {
                        // Last made for a slightly different view, perhaps: stretched and shifted to fit this one.
                        val x0 = vp.xOf(img.viewport.start)
                        val x1 = vp.xOf(img.viewport.end)
                        drawImage(
                            img.bitmap.asImageBitmap(),
                            dstOffset = IntOffset(x0.roundToInt(), top.roundToInt()),
                            dstSize = IntSize(maxOf(1, (x1 - x0).roundToInt()), h.roundToInt()),
                            filterQuality = FilterQuality.Low,
                        )
                        frequencyMarks(doc, top, h, measurer, d)
                    } else if (!spectrogram) {
                        for (c in 0 until doc.channels) {
                            val lane = h / doc.channels
                            val mid = top + lane * (c + 0.5f)
                            drawLine(Studio.grid, Offset(0f, mid), Offset(size.width, mid))
                            if (c > 0) drawLine(Studio.background, Offset(0f, top + lane * c), Offset(size.width, top + lane * c), 2 * d)
                        }
                    }
                    if (sel != null && on) {
                        val a = vp.xOf(sel.start).coerceIn(-1f, size.width + 1)
                        val b = vp.xOf(sel.end).coerceIn(-1f, size.width + 1)
                        drawRect(Studio.selection, Offset(a, top), Size(b - a, h))
                    }
                    if (i == editor.lane) editor.take?.let { t ->
                        val a = vp.xOf(t.start).coerceIn(-1f, size.width + 1)
                        val b = vp.xOf(t.end).coerceIn(-1f, size.width + 1)
                        drawRect(Studio.record.copy(alpha = 0.16f), Offset(a, top), Size(b - a, h))
                    }
                    if (!spectrogram) drawIntoCanvas {
                        renderer.draw(it.nativeCanvas, doc, vp, 0f, top, h, Studio.wave, Studio.waveSelected, if (on) sel else null, d)
                    }
                    // What the open effect will do, over the top, when it's been worked out for this view.
                    ghosts[i]?.takeIf { it.viewport == vp && it.columns.size == doc.channels }?.let { g ->
                        drawIntoCanvas { renderer.ghost(it.nativeCanvas, g, top, h) }
                    }
                    if (sel == null && on) {
                        val x = vp.xOf(editor.cursor)
                        drawLine(Studio.cursor, Offset(x, top), Offset(x, top + h), 1.5f * d)
                    }
                }
                if (sel != null) {
                    val y0 = lanes.top(selected.first.coerceAtMost(tracks.size - 1))
                    val y1 = lanes.top(selected.last.coerceAtMost(tracks.size - 1)) + lanes.lane
                    for (edge in listOf(sel.start, sel.end)) {
                        val x = vp.xOf(edge)
                        drawLine(Studio.accent, Offset(x, y0), Offset(x, y1), 1.5f * d)
                    }
                }
                if (editor.playhead >= 0) {
                    val x = vp.xOf(editor.playhead)
                    drawLine(Studio.playhead, Offset(x, 0f), Offset(x, area), 2 * d)
                }
            }
            if (sel != null) {
                for (edge in listOf(sel.start, sel.end)) {
                    val x = vp.xOf(edge)
                    drawLine(Studio.accent, Offset(x, area - 2 * d), Offset(x, area + 6 * d), 1.5f * d)
                    drawCircle(Studio.accent, 9 * d, Offset(x, area + handleStrip / 2 + 2 * d))
                }
            }

            loupe?.let { l ->
                // The magnifier: the waveform around the edge being dragged, 16 times closer.
                val doc = tracks.getOrNull(l.lane)?.document ?: return@let
                val w = min(size.width * 0.6f, 280 * d).toInt()
                val h = min(area * 0.4f, 120 * d)
                val left = (l.x - w / 2f).coerceIn(4 * d, size.width - w - 4 * d)
                val top = 8 * d
                val per = max(Viewport.MIN_PER_PIXEL, vp.perPixel / 16)
                val lvp = Viewport(start = l.frame - w / 2.0 * per, perPixel = per, width = w, total = doc.frames)
                val shade = if (l.lane in selected) sel else null
                drawIntoCanvas { c ->
                    val nc = c.nativeCanvas
                    nc.withClip(left, top, left + w, top + h) {
                        nc.drawColor(Studio.background.toArgb())
                        if (shade != null) {
                            val a = left + lvp.xOf(shade.start).coerceIn(-1f, w + 1f)
                            val b = left + lvp.xOf(shade.end).coerceIn(-1f, w + 1f)
                            nc.drawRect(a, top, b, top + h, Paint().apply { color = Studio.selection.toArgb() })
                        }
                        // Snapping: the zero lines the edge lands on.
                        if (editor.snapToZero) {
                            val zero = Paint().apply { color = Studio.accent.copy(alpha = 0.5f).toArgb(); strokeWidth = 1 * d }
                            for (c2 in 0 until doc.channels) {
                                val y = top + h / doc.channels * (c2 + 0.5f)
                                nc.drawLine(left, y, left + w, y, zero)
                            }
                        }
                        renderer.draw(nc, doc, lvp, left, top, h, Studio.wave, Studio.waveSelected, shade, d)
                    }
                }
                val cx = left + w / 2f
                drawLine(Studio.accent, Offset(cx, top), Offset(cx, top + h), 1.5f * d)
                drawRect(
                    Studio.dim, Offset(left, top), size.copy(width = w.toFloat(), height = h),
                    style = androidx.compose.ui.graphics.drawscope.Stroke(1 * d),
                )
            }
        }
        if (tracks.size > 1) {
            val areaDp = with(density) { area.toDp() }
            Box(Modifier.fillMaxWidth().height(areaDp).clipToBounds()) {
                for (i in tracks.indices) {
                    val y = lanes.headerTop(i)
                    if (y + lanes.header < 0 || y > area) continue
                    TrackHeader(editor, i, Modifier.offset { IntOffset(0, y.roundToInt()) }.fillMaxWidth().height(HEADER)) { sheet = i }
                }
            }
        }
    }
    sheet?.let { i ->
        if (i < editor.project.tracks.size) TrackSheet(editor, i) { sheet = null } else sheet = null
    }
}

private val HEADER = 30.dp

/** Faint lines and labels at 100 Hz, 1 kHz and 10 kHz on each of a spectrogram's lanes, from [top]. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.frequencyMarks(
    doc: Document, top: Float, height: Float, measurer: androidx.compose.ui.text.TextMeasurer, d: Float,
) {
    val lanes = if (doc.channels <= 2) doc.channels else 1
    val lane = height / lanes
    val style = TextStyle(color = Color.White.copy(alpha = 0.6f), fontSize = 10.sp)
    for (l in 0 until lanes) {
        for ((hz, label) in listOf(100.0 to "100", 1000.0 to "1k", 10000.0 to "10k")) {
            if (hz >= doc.sampleRate / 2.0) continue
            val y = top + l * lane + Spectrogram.heightOf(hz, lane, doc.sampleRate)
            drawLine(Color.White.copy(alpha = 0.15f), Offset(0f, y), Offset(size.width, y), 1f)
            drawText(measurer, label, Offset(4 * d, y - 13 * d), style)
        }
        if (l > 0) drawLine(Studio.background, Offset(0f, top + lane * l), Offset(size.width, top + lane * l), 2 * d)
    }
}

private suspend fun PointerInputScope.gestures(
    editor: Editor, handleStrip: Float, taps: Taps, layout: () -> Lanes, scrollBy: (Float) -> Unit, setLoupe: (Loupe?) -> Unit,
) {
    val slop = viewConfiguration.touchSlop
    val doubleTap = viewConfiguration.doubleTapTimeoutMillis
    val reach = 28.dp.toPx()
    val tapRadius = 48.dp.toPx()
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val vp0 = editor.viewport
        val before = editor.selection
        val lanesBefore = editor.lanes
        val frames = editor.shownTracks.maxOf { it.document.frames }
        fun frameAt(x: Float) = vp0.frameAt(x).toLong().coerceIn(0, frames)
        val downLane = layout().at(down.position.y)

        // A handle: the bottom strip (or just above it) near a selection edge.
        var anchor = frameAt(down.position.x)
        var mode = Mode.Pending
        var handle = false
        if (before != null && down.position.y >= size.height - handleStrip - reach) {
            val toStart = abs(down.position.x - vp0.xOf(before.start))
            val toEnd = abs(down.position.x - vp0.xOf(before.end))
            if (min(toStart, toEnd) < reach) {
                // Dragging one edge is selecting from the other.
                anchor = if (toStart <= toEnd) before.end else before.start
                mode = Mode.Select
                handle = true
            }
        }
        while (true) {
            val event = awaitPointerEvent()
            val pressed = event.changes.filter { it.pressed }
            if (pressed.size >= 2 && mode != Mode.Transform) {
                if (mode == Mode.Select) editor.select(before, lanesBefore)
                mode = Mode.Transform
                setLoupe(null)
            }
            if (pressed.isEmpty()) {
                if (mode == Mode.Pending) {
                    val frame = frameAt(down.position.x)
                    if (down.uptimeMillis - taps.time < doubleTap && abs(down.position.x - taps.x) < tapRadius) {
                        editor.selectStretch(frame, downLane)
                        taps.time = 0
                    } else {
                        editor.placeCursor(editor.snapped(frame, downLane), downLane)
                        taps.time = down.uptimeMillis
                        taps.x = down.position.x
                    }
                }
                setLoupe(null)
                break
            }
            when (mode) {
                Mode.Transform -> {
                    val zoom = event.calculateZoom()
                    val pan = event.calculatePan()
                    val centre = event.calculateCentroid(useCurrent = true)
                    editor.viewport = editor.viewport.zoomed(zoom.toDouble(), centre.x).scrolled(-pan.x)
                    scrollBy(-pan.y)
                    event.changes.forEach { it.consume() }
                }
                Mode.Pending -> {
                    val change = event.changes.firstOrNull { it.id == down.id }
                    if (change != null && (change.position - down.position).getDistance() > slop) {
                        mode = Mode.Select
                        // A new selection: where the finger went down is one edge.
                        anchor = editor.snapped(anchor, downLane)
                    }
                }
                Mode.Select -> {}
            }
            if (mode == Mode.Select) {
                val change = event.changes.firstOrNull { it.id == down.id && it.pressed } ?: pressed.first()
                val x = change.position.x.coerceIn(0f, size.width.toFloat())
                // A handle keeps the lanes; a new selection takes in those the finger has crossed.
                val lanes = if (handle) lanesBefore else layout().at(change.position.y).let { min(it, downLane)..max(it, downLane) }
                val under = if (handle) lanesBefore.first else layout().at(change.position.y)
                val frame = editor.snapped(editor.viewport.frameAt(x).toLong().coerceIn(0, frames), under)
                editor.select(Selection.between(anchor, frame), lanes)
                setLoupe(Loupe(frame, x, under))
                change.consume()
            }
        }
    }
}

/** Time marks. Drag to scroll (with fling); tap to put the cursor there. */
@Composable
fun Ruler(editor: Editor, doc: Document, modifier: Modifier = Modifier) {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val style = TextStyle(color = Studio.dim, fontSize = 11.sp)
    val scroll = rememberScrollableState { delta ->
        val vp = editor.viewport
        val next = vp.scrolled(-delta)
        editor.viewport = next
        ((vp.start - next.start) / vp.perPixel).toFloat()
    }
    Canvas(
        modifier
            .scrollable(scroll, Orientation.Horizontal)
            .pointerInput(doc) {
                detectTapGestures { editor.placeCursor(editor.viewport.frameAt(it.x).toLong()) }
            },
    ) {
        val vp = editor.viewport
        if (vp.width <= 0) return@Canvas
        val rate = doc.sampleRate.toDouble()
        val perPixel = vp.perPixel / rate
        val step = Times.step(with(density) { 84.dp.toPx() } * perPixel)
        val decimals = Times.decimals(step)
        val minor = step / 5
        var t = floor(vp.start / rate / minor) * minor
        val end = vp.end / rate
        while (t <= end) {
            val x = vp.xOf(t * rate)
            val major = abs(t / step - Math.round(t / step)) < 1e-6
            val h = if (major) size.height * 0.45f else size.height * 0.2f
            drawLine(Studio.dim, Offset(x, size.height - h), Offset(x, size.height), 1f)
            if (major) {
                drawText(measurer, Times.format(t, decimals), Offset(x + 3 * density.density, 1 * density.density), style)
            }
            t += minor
        }
    }
}

/** Every track, small and together, with the part in view boxed. Drag the box, or tap to jump. */
@Composable
fun Overview(editor: Editor, modifier: Modifier = Modifier) {
    val docs = editor.shownTracks.map { it.document }
    val cache = remember(docs) { OverviewCache(docs) }
    val frames = cache.frames
    val scroll = rememberScrollableState { delta ->
        val vp = editor.viewport
        val perPx = frames.toDouble() / max(cache.width, 1)
        val next = vp.scrolled((delta * perPx / vp.perPixel).toFloat())
        editor.viewport = next
        ((next.start - vp.start) / perPx).toFloat()
    }
    Canvas(
        modifier
            .onSizeChanged { cache.width = it.width }
            .scrollable(scroll, Orientation.Horizontal)
            .pointerInput(frames) {
                detectTapGestures { p ->
                    val vp = editor.viewport
                    val centre = p.x / size.width * frames
                    editor.viewport = vp.copy(start = centre - vp.width * vp.perPixel / 2).clamped()
                }
            },
    ) {
        val w = size.width.toInt()
        if (w <= 0 || frames == 0L) return@Canvas
        drawRect(Studio.lane)
        val mid = size.height / 2
        val amp = size.height * 0.45f
        val cols = cache.columns(w)
        for (x in 0 until w) {
            val lo = cols[2 * x]
            if (lo.isNaN()) continue
            drawLine(
                Studio.wave.copy(alpha = 0.7f),
                Offset(x + 0.5f, mid - cols[2 * x + 1].coerceIn(-1f, 1f) * amp),
                Offset(x + 0.5f, max(mid - lo.coerceIn(-1f, 1f) * amp, mid - cols[2 * x + 1] * amp + 1)),
            )
        }
        val toX = size.width / frames.toFloat()
        editor.selection?.let {
            drawRect(Studio.selection, Offset(it.start * toX, 0f), size.copy(width = max(1f, it.frames * toX)))
        }
        val vp = editor.viewport
        val a = (vp.start * toX).toFloat()
        val b = max(a + 4 * density, (vp.end * toX).toFloat())
        drawRect(Color.White.copy(alpha = 0.08f), Offset(a, 0f), size.copy(width = b - a))
        drawRect(
            Studio.text, Offset(a, 0f), size.copy(width = b - a),
            style = androidx.compose.ui.graphics.drawscope.Stroke(1.5f * density),
        )
        if (editor.playhead >= 0) {
            val x = editor.playhead * toX
            drawLine(Studio.playhead, Offset(x, 0f), Offset(x, size.height), 1.5f * density)
        }
    }
}

/** The overview's columns, every channel of every track together, made once per set of tracks and width. */
private class OverviewCache(private val docs: List<Document>) {
    var width = 0
    val frames = docs.maxOfOrNull { it.frames } ?: 0L
    private var cols = FloatArray(0)
    private var madeFor = -1

    fun columns(w: Int): FloatArray {
        if (w == madeFor) return cols
        cols = FloatArray(2 * w) { Float.NaN }
        val one = FloatArray(2 * w)
        val m = MinMax()
        val per = frames.toDouble() / w
        for (doc in docs) {
            for (c in 0 until doc.channels) {
                doc.columns(c, 0.0, per, w, one, m)
                for (i in 0 until 2 * w) {
                    if (one[i].isNaN()) continue
                    cols[i] = when {
                        cols[i].isNaN() -> one[i]
                        i % 2 == 0 -> min(cols[i], one[i])
                        else -> max(cols[i], one[i])
                    }
                }
            }
        }
        madeFor = w
        return cols
    }
}
