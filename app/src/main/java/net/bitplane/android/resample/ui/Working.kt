package net.bitplane.android.resample.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.bitplane.android.resample.R

/**
 * Work under way, shown the same way everywhere: what's happening, how far it's got, roughly how
 * long is left once its pace shows that, and Cancel where it can be. Opening, measuring, preparing
 * a preview, catching up, applying and exporting all use this, so they look and behave alike
 * however slow the phone or long the audio. Nothing else shows progress.
 */
@Composable
fun Working(label: String?, progress: Float, modifier: Modifier = Modifier, inset: Dp = 16.dp, onCancel: (() -> Unit)? = null) {
    val pace = remember(label) { Pace() }
    val left = pace.secondsLeft(progress)?.takeIf { it >= 3 }
    Row(modifier.fillMaxWidth().padding(horizontal = inset, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            if (label != null || left != null) Row {
                Text(label ?: "", Modifier.weight(1f), color = Studio.dim, fontSize = 13.sp)
                if (left != null) Text(stringResource(R.string.time_left, Times.roughly(left)), color = Studio.dim, fontSize = 13.sp)
            }
            LinearProgressIndicator(progress = { progress }, Modifier.fillMaxWidth().padding(vertical = 6.dp))
        }
        if (onCancel != null) TextButton(onCancel) { Text(stringResource(R.string.cancel)) }
    }
}

/**
 * How long's left, from how fast progress has moved since it was first seen: nothing until a
 * second has passed and it's moved, as the start is often slower or faster than the rest.
 */
class Pace(private val clock: () -> Long = System::nanoTime) {
    private var t0 = 0L
    private var p0 = 0f

    fun secondsLeft(progress: Float): Double? {
        val now = clock()
        if (t0 == 0L || progress < p0) {
            t0 = now
            p0 = progress
            return null
        }
        val elapsed = (now - t0) / 1e9
        val moved = progress - p0
        if (elapsed < 1 || moved < 0.01f) return null
        return elapsed * (1 - progress) / moved
    }
}
