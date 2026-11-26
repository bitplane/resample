package net.bitplane.android.resample

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import net.bitplane.android.resample.ui.EditorScreen
import net.bitplane.android.resample.ui.ResampleTheme

class ResampleActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val editor = (application as ResampleApp).editor
        setContent {
            val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                uri?.let(editor::open)
            }
            ResampleTheme {
                EditorScreen(editor) { open.launch(arrayOf("audio/*", "video/*")) }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        (application as ResampleApp).editor.stop()
    }
}
