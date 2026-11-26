package net.bitplane.android.resample.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.bitplane.android.resample.Editor
import net.bitplane.android.resample.R
import net.bitplane.android.resample.audio.Stats
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.log10

/** Levels and a spectrum of the selection, or of the whole file. */
@Composable
fun AnalyseSheet(editor: Editor, onDismiss: () -> Unit) {
    LaunchedEffect(Unit) { editor.analyse() }
    val stats = editor.stats
    val progress = editor.statsProgress
    var bars by rememberSaveable { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { editor.closeAnalysis(); onDismiss() },
        title = { Text(stringResource(if (editor.selection != null) R.string.analyse_selection else R.string.analyse_whole)) },
        text = {
            Column {
                if (stats == null) {
                    Text(stringResource(R.string.measuring), color = Studio.dim)
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(progress = { progress ?: 0f }, Modifier.fillMaxWidth())
                } else {
                    StatsTable(stats)
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(!bars, { bars = false }, { Text(stringResource(R.string.spectrum_line)) })
                        FilterChip(bars, { bars = true }, { Text(stringResource(R.string.spectrum_bars)) })
                    }
                    Spectrum(stats, bars, Modifier.fillMaxWidth().height(180.dp))
                }
            }
        },
        confirmButton = { TextButton({ editor.closeAnalysis(); onDismiss() }) { Text(stringResource(R.string.done)) } },
    )
}

private fun dbText(v: Double) =
    if (v.isInfinite() || v < -200) "−∞" else String.format(Locale.getDefault(), "%.1f", v).replace('-', '−')

@Composable
private fun StatsTable(s: Stats) {
    val rows = listOf(
        stringResource(R.string.length) to Times.format(s.frames / s.rate.toDouble()),
        stringResource(R.string.stat_peak) to dbText(s.peakDb) + " dBFS",
        stringResource(R.string.stat_rms) to dbText(s.rmsDb) + " dBFS",
        stringResource(R.string.stat_loudness) to dbText(s.lufs) + " LUFS",
        stringResource(R.string.stat_dc) to s.dc.joinToString(" / ") { dbText(20 * log10(maxOf(abs(it), 1e-12))) } + " dB",
        stringResource(R.string.stat_clipped) to s.clipped.toString(),
    )
    for ((label, value) in rows) {
        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
            Text(label, Modifier.weight(1f), color = Studio.dim, fontSize = 14.sp)
            Text(value, color = if (label == rows.last().first && s.clipped > 0) Studio.record else Studio.text, fontFamily = FontFamily.Monospace, fontSize = 14.sp)
        }
    }
}

/** The average spectrum on a log-frequency axis, -100 to 0 dB: a line, or third-octave bars. */
@Composable
private fun Spectrum(s: Stats, bars: Boolean, modifier: Modifier) {
    val measurer = rememberTextMeasurer()
    val label = TextStyle(color = Studio.dim, fontSize = 10.sp)
    Canvas(modifier.padding(top = 8.dp)) {
        val low = 20.0
        val high = s.rate / 2.0
        fun x(hz: Double) = (size.width * ln(hz / low) / ln(high / low)).toFloat()
        fun y(db: Double) = (size.height * (-db.coerceIn(-100.0, 0.0) / 100)).toFloat()
        drawRect(Studio.lane, size = size)
        for (db in listOf(-20.0, -40.0, -60.0, -80.0)) {
            drawLine(Studio.grid, Offset(0f, y(db)), Offset(size.width, y(db)))
            drawText(measurer, dbText(db), Offset(2f, y(db) - 14), label)
        }
        for ((hz, text) in listOf(100.0 to "100", 1000.0 to "1k", 10000.0 to "10k")) {
            if (hz >= high) continue
            drawLine(Studio.grid, Offset(x(hz), 0f), Offset(x(hz), size.height))
            drawText(measurer, text, Offset(x(hz) + 2, size.height - 14), label)
        }
        if (bars) {
            val bands = s.thirdOctaves()
            val w = size.width / bands.size.coerceAtLeast(1) * 0.8f
            for ((hz, db) in bands) {
                val top = y(db)
                drawRect(Studio.wave, Offset(x(hz) - w / 2, top), Size(w, size.height - top))
            }
        } else {
            val path = Path()
            var started = false
            for (b in 1 until s.spectrum.size) {
                val hz = b * s.rate.toDouble() / s.fftSize
                if (hz < low) continue
                val px = x(hz)
                val py = y(s.spectrum[b])
                if (!started) path.moveTo(px, py) else path.lineTo(px, py)
                started = true
            }
            drawPath(path, Studio.wave, style = Stroke(1.5f * density))
        }
        drawRect(Color.White.copy(alpha = 0.1f), size = size, style = Stroke(1f))
    }
}
