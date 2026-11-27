package net.bitplane.android.resample.ui

import android.graphics.Paint
import android.graphics.Path
import androidx.compose.foundation.Canvas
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

    /** The open effect's output, drawn faintly over the waveform. */
    fun ghost(canvas: android.graphics.Canvas, g: Ghost, height: Float) {
        val lane = height / g.columns.size
        for ((c, cols) in g.columns.withIndex()) {
            val n = cols.size / 2
            if (lines.size < n * 4) lines = FloatArray(n * 4)
            val mid = lane * (c + 0.5f)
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

/** Where the magnifier is: over [x], showing around [frame]. */
private data class Loupe(val frame: Long, val x: Float)

private class Taps {
    var time = 0L
    var x = 0f
}

/**
 * The waveform. One finger selects (or drags a selection handle); two fingers scroll and zoom;
 * a tap places the cursor, and a double-tap selects the stretch of sound under it.
 */
@Composable
fun Waveform(editor: Editor, doc: Document, modifier: Modifier = Modifier) {
    val density = LocalDensity.current
    val handleStrip = with(density) { 28.dp.toPx() }
    val renderer = remember { WaveRenderer() }
    val taps = remember { Taps() }
    var loupe by remember { mutableStateOf<Loupe?>(null) }
    var height by remember { mutableIntStateOf(0) }
    var image by remember { mutableStateOf<SpectroImage?>(null) }
    val measurer = rememberTextMeasurer()
    val spectrogram = editor.spectrogramView

    LaunchedEffect(editor.viewport, editor.effect) {
        if (editor.effect != null) editor.updateGhost()
    }
    // The spectrogram for whatever's in view, made in the background: the latest view each time
    // one's done, so it keeps up while recording or scrolling without falling behind.
    LaunchedEffect(spectrogram, height) {
        if (!spectrogram) {
            image = null
            return@LaunchedEffect
        }
        val lanes = (height - handleStrip).toInt()
        snapshotFlow { editor.document to editor.viewport }.conflate().collect { (d, vp) ->
            if (image?.let { it.doc === d && it.viewport == vp } == true) return@collect
            image = withContext(Dispatchers.Default) { Spectrogram.make(d, vp, lanes) } ?: image
        }
    }
    Canvas(
        modifier
            .onSizeChanged {
                height = it.height
                editor.viewport = editor.viewport.resized(it.width, doc.frames)
            }
            .pointerInput(doc) { gestures(editor, doc, handleStrip, taps) { loupe = it } },
    ) {
        val vp = editor.viewport
        if (vp.width <= 0) return@Canvas
        val sel = editor.selection
        val waveHeight = size.height - handleStrip
        val d = density.density

        // Lanes and centre lines, or the spectrogram.
        drawRect(Studio.lane, size = size.copy(height = waveHeight))
        val img = image
        if (spectrogram && img != null) {
            // Last made for a slightly different view, perhaps: stretched and shifted to fit this one.
            val x0 = vp.xOf(img.viewport.start)
            val x1 = vp.xOf(img.viewport.end)
            drawImage(
                img.bitmap.asImageBitmap(),
                dstOffset = IntOffset(x0.roundToInt(), 0),
                dstSize = IntSize(maxOf(1, (x1 - x0).roundToInt()), waveHeight.roundToInt()),
                filterQuality = FilterQuality.Low,
            )
            frequencyMarks(doc, waveHeight, measurer, d)
        } else if (!spectrogram) {
            for (c in 0 until doc.channels) {
                val lane = waveHeight / doc.channels
                val mid = lane * (c + 0.5f)
                drawLine(Studio.grid, Offset(0f, mid), Offset(size.width, mid))
                if (c > 0) drawLine(Studio.background, Offset(0f, lane * c), Offset(size.width, lane * c), 2 * d)
            }
        }
        if (sel != null) {
            val a = vp.xOf(sel.start).coerceIn(-1f, size.width + 1)
            val b = vp.xOf(sel.end).coerceIn(-1f, size.width + 1)
            drawRect(Studio.selection, Offset(a, 0f), size.copy(width = b - a, height = waveHeight))
        }
        editor.take?.let { t ->
            val a = vp.xOf(t.start).coerceIn(-1f, size.width + 1)
            val b = vp.xOf(t.end).coerceIn(-1f, size.width + 1)
            drawRect(Studio.record.copy(alpha = 0.16f), Offset(a, 0f), size.copy(width = b - a, height = waveHeight))
        }
        if (!spectrogram) drawIntoCanvas {
            renderer.draw(it.nativeCanvas, doc, vp, 0f, 0f, waveHeight, Studio.wave, Studio.waveSelected, sel, d)
        }
        // What the open effect will do, over the top, when it's been worked out for this view.
        editor.ghost?.takeIf { it.viewport == vp && it.columns.size == doc.channels }?.let { g ->
            drawIntoCanvas { renderer.ghost(it.nativeCanvas, g, waveHeight) }
        }
        if (sel == null) {
            val x = vp.xOf(editor.cursor)
            drawLine(Studio.cursor, Offset(x, 0f), Offset(x, waveHeight), 1.5f * d)
        } else {
            for (edge in listOf(sel.start, sel.end)) {
                val x = vp.xOf(edge)
                drawLine(Studio.accent, Offset(x, 0f), Offset(x, waveHeight + 6 * d), 1.5f * d)
                drawCircle(Studio.accent, 9 * d, Offset(x, waveHeight + handleStrip / 2 + 2 * d))
            }
        }
        if (editor.playhead >= 0) {
            val x = vp.xOf(editor.playhead)
            drawLine(Studio.playhead, Offset(x, 0f), Offset(x, waveHeight), 2 * d)
        }

        loupe?.let { l ->
            // The magnifier: the waveform around the edge being dragged, 16 times closer.
            val w = min(size.width * 0.6f, 280 * d).toInt()
            val h = min(waveHeight * 0.4f, 120 * d)
            val left = (l.x - w / 2f).coerceIn(4 * d, size.width - w - 4 * d)
            val top = 8 * d
            val per = max(Viewport.MIN_PER_PIXEL, vp.perPixel / 16)
            val lvp = Viewport(start = l.frame - w / 2.0 * per, perPixel = per, width = w, total = doc.frames)
            drawIntoCanvas { c ->
                val nc = c.nativeCanvas
                nc.withClip(left, top, left + w, top + h) {
                    nc.drawColor(Studio.background.toArgb())
                    if (sel != null) {
                        val a = left + lvp.xOf(sel.start).coerceIn(-1f, w + 1f)
                        val b = left + lvp.xOf(sel.end).coerceIn(-1f, w + 1f)
                        nc.drawRect(a, top, b, top + h, Paint().apply { color = Studio.selection.toArgb() })
                    }
                    // Snapping: the zero lines the edge lands on.
                    if (editor.snapToZero) {
                        val zero = Paint().apply { color = Studio.accent.copy(alpha = 0.5f).toArgb(); strokeWidth = 1 * d }
                        for (c in 0 until doc.channels) {
                            val y = top + h / doc.channels * (c + 0.5f)
                            nc.drawLine(left, y, left + w, y, zero)
                        }
                    }
                    renderer.draw(nc, doc, lvp, left, top, h, Studio.wave, Studio.waveSelected, sel, d)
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
}

/** Faint lines and labels at 100 Hz, 1 kHz and 10 kHz on each spectrogram lane. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.frequencyMarks(
    doc: Document, height: Float, measurer: androidx.compose.ui.text.TextMeasurer, d: Float,
) {
    val lanes = if (doc.channels <= 2) doc.channels else 1
    val lane = height / lanes
    val style = TextStyle(color = Color.White.copy(alpha = 0.6f), fontSize = 10.sp)
    for (l in 0 until lanes) {
        for ((hz, label) in listOf(100.0 to "100", 1000.0 to "1k", 10000.0 to "10k")) {
            if (hz >= doc.sampleRate / 2.0) continue
            val y = l * lane + Spectrogram.heightOf(hz, lane, doc.sampleRate)
            drawLine(Color.White.copy(alpha = 0.15f), Offset(0f, y), Offset(size.width, y), 1f)
            drawText(measurer, label, Offset(4 * d, y - 13 * d), style)
        }
        if (l > 0) drawLine(Studio.background, Offset(0f, lane * l), Offset(size.width, lane * l), 2 * d)
    }
}

private suspend fun PointerInputScope.gestures(
    editor: Editor, doc: Document, handleStrip: Float, taps: Taps, setLoupe: (Loupe?) -> Unit,
) {
    val slop = viewConfiguration.touchSlop
    val doubleTap = viewConfiguration.doubleTapTimeoutMillis
    val reach = 28.dp.toPx()
    val tapRadius = 48.dp.toPx()
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val vp0 = editor.viewport
        val before = editor.selection
        fun frameAt(x: Float) = vp0.frameAt(x).toLong().coerceIn(0, doc.frames)

        // A handle: the bottom strip (or just above it) near a selection edge.
        var anchor = frameAt(down.position.x)
        var mode = Mode.Pending
        if (before != null && down.position.y >= size.height - handleStrip - reach) {
            val toStart = abs(down.position.x - vp0.xOf(before.start))
            val toEnd = abs(down.position.x - vp0.xOf(before.end))
            if (min(toStart, toEnd) < reach) {
                // Dragging one edge is selecting from the other.
                anchor = if (toStart <= toEnd) before.end else before.start
                mode = Mode.Select
            }
        }
        while (true) {
            val event = awaitPointerEvent()
            val pressed = event.changes.filter { it.pressed }
            if (pressed.size >= 2 && mode != Mode.Transform) {
                if (mode == Mode.Select) editor.select(before)
                mode = Mode.Transform
                setLoupe(null)
            }
            if (pressed.isEmpty()) {
                if (mode == Mode.Pending) {
                    val frame = frameAt(down.position.x)
                    if (down.uptimeMillis - taps.time < doubleTap && abs(down.position.x - taps.x) < tapRadius) {
                        editor.selectStretch(frame)
                        taps.time = 0
                    } else {
                        editor.placeCursor(editor.snapped(frame))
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
                    event.changes.forEach { it.consume() }
                }
                Mode.Pending -> {
                    val change = event.changes.firstOrNull { it.id == down.id }
                    if (change != null && (change.position - down.position).getDistance() > slop) {
                        mode = Mode.Select
                        // A new selection: where the finger went down is one edge.
                        anchor = editor.snapped(anchor)
                    }
                }
                Mode.Select -> {}
            }
            if (mode == Mode.Select) {
                val change = event.changes.firstOrNull { it.id == down.id && it.pressed } ?: pressed.first()
                val x = change.position.x.coerceIn(0f, size.width.toFloat())
                val frame = editor.snapped(editor.viewport.frameAt(x).toLong().coerceIn(0, doc.frames))
                editor.select(Selection.between(anchor, frame))
                setLoupe(Loupe(frame, x))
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

/** The whole document, small, with the part in view boxed. Drag the box, or tap to jump. */
@Composable
fun Overview(editor: Editor, doc: Document, modifier: Modifier = Modifier) {
    val cache = remember(doc) { OverviewCache(doc) }
    val scroll = rememberScrollableState { delta ->
        val vp = editor.viewport
        val perPx = doc.frames.toDouble() / max(cache.width, 1)
        val next = vp.scrolled((delta * perPx / vp.perPixel).toFloat())
        editor.viewport = next
        ((next.start - vp.start) / perPx).toFloat()
    }
    Canvas(
        modifier
            .onSizeChanged { cache.width = it.width }
            .scrollable(scroll, Orientation.Horizontal)
            .pointerInput(doc) {
                detectTapGestures { p ->
                    val vp = editor.viewport
                    val centre = p.x / size.width * doc.frames
                    editor.viewport = vp.copy(start = centre - vp.width * vp.perPixel / 2).clamped()
                }
            },
    ) {
        val w = size.width.toInt()
        if (w <= 0 || doc.frames == 0L) return@Canvas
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
        val toX = size.width / doc.frames.toFloat()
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

/** The overview's columns, all channels together, made once per document and width. */
private class OverviewCache(private val doc: Document) {
    var width = 0
    private var cols = FloatArray(0)
    private var madeFor = -1

    fun columns(w: Int): FloatArray {
        if (w == madeFor) return cols
        cols = FloatArray(2 * w)
        val one = FloatArray(2 * w)
        val m = MinMax()
        val per = doc.frames.toDouble() / w
        for (c in 0 until doc.channels) {
            doc.columns(c, 0.0, per, w, one, m)
            for (i in 0 until 2 * w) {
                cols[i] = when {
                    c == 0 -> one[i]
                    i % 2 == 0 -> min(cols[i], one[i])
                    else -> max(cols[i], one[i])
                }
            }
        }
        madeFor = w
        return cols
    }
}
