package net.bitplane.android.resample

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import net.bitplane.android.resample.ui.EditorScreen
import net.bitplane.android.resample.ui.ResampleTheme
import net.bitplane.android.resample.ui.SettingsScreen

class ResampleActivity : ComponentActivity() {
    private val app get() = application as ResampleApp

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val editor = app.editor
        setContent {
            var settings by rememberSaveable { mutableStateOf(false) }
            val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                uri?.let(editor::open)
            }
            val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
                if (granted[Manifest.permission.RECORD_AUDIO] == true) editor.startRecording()
                else editor.error = "Recording needs permission to use the microphone."
            }
            ResampleTheme {
                if (settings) {
                    SettingsScreen(app.settings) { settings = false }
                } else {
                    EditorScreen(
                        editor, app.settings,
                        onOpen = { open.launch(arrayOf("audio/*", "video/*")) },
                        onRecord = {
                            if (has(Manifest.permission.RECORD_AUDIO)) editor.startRecording()
                            else ask.launch(wanted())
                        },
                        onSettings = { settings = true },
                    )
                }
            }
        }
    }

    private fun has(permission: String) =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    /** The microphone, and on newer Android, notifications so recording's can show. */
    private fun wanted() = if (Build.VERSION.SDK_INT >= 33) {
        arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
    } else {
        arrayOf(Manifest.permission.RECORD_AUDIO)
    }

    override fun onStart() {
        super.onStart()
        app.editor.visible = true
    }

    override fun onStop() {
        super.onStop()
        app.editor.visible = false
    }
}
