package net.bitplane.android.resample

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import net.bitplane.android.resample.io.ExportFormat
import net.bitplane.android.resample.ui.EditorScreen
import net.bitplane.android.resample.ui.ExportScreen
import net.bitplane.android.resample.ui.ResampleTheme
import net.bitplane.android.resample.ui.SettingsScreen

/** Asks where to save a file: (name, MIME type) in, the place picked out. */
private class SaveAs : ActivityResultContract<Pair<String, String>, Uri?>() {
    override fun createIntent(context: Context, input: Pair<String, String>) =
        Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(input.second)
            .putExtra(Intent.EXTRA_TITLE, input.first)

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? = intent?.data.takeIf { resultCode == android.app.Activity.RESULT_OK }
}

private enum class Screen { Editor, Settings, Export }

class ResampleActivity : ComponentActivity() {
    private val app get() = application as ResampleApp

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val editor = app.editor
        if (savedInstanceState == null) handle(intent)
        setContent {
            var screen by rememberSaveable { mutableStateOf(Screen.Editor) }
            val types = arrayOf("audio/*", "video/*")
            val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(editor::open) }
            val insert = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(editor::insertFile) }
            var pending by rememberSaveable { mutableStateOf<String?>(null) }
            var pendingSelection by rememberSaveable { mutableStateOf(false) }
            val save = rememberLauncherForActivityResult(SaveAs()) { uri ->
                val name = pending
                if (uri != null && name != null) editor.export(app.settings.export, name, pendingSelection, uri)
            }
            val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
                if (granted[Manifest.permission.RECORD_AUDIO] == true) editor.startRecording()
                else editor.error = getString(R.string.error_mic_permission)
            }
            LaunchedEffect(editor.shareFile) {
                val file = editor.shareFile ?: return@LaunchedEffect
                editor.shareFile = null
                val uri = FileProvider.getUriForFile(this@ResampleActivity, "$packageName.files", file)
                val mime = ExportFormat.entries.firstOrNull { it.extension == file.extension }?.mime ?: "audio/*"
                val send = Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                startActivity(Intent.createChooser(send, file.name))
            }
            ResampleTheme {
                when (screen) {
                    Screen.Settings -> SettingsScreen(app.settings) { screen = Screen.Editor }
                    Screen.Export -> ExportScreen(editor, app.settings, onSave = { name, mime, selectionOnly ->
                        pending = name
                        pendingSelection = selectionOnly
                        save.launch(name to mime)
                    }) { screen = Screen.Editor }
                    Screen.Editor -> EditorScreen(
                        editor, app.settings,
                        onOpen = { open.launch(types) },
                        onInsert = { insert.launch(types) },
                        onExport = { screen = Screen.Export },
                        onRecord = {
                            if (has(Manifest.permission.RECORD_AUDIO)) editor.startRecording()
                            else ask.launch(wanted())
                        },
                        onSettings = { screen = Screen.Settings },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    /** Audio or video shared to us, or opened with us: open it. */
    private fun handle(intent: Intent?) {
        val uri = when (intent?.action) {
            Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            Intent.ACTION_VIEW -> intent.data
            else -> null
        } ?: return
        val editor = app.editor
        if (editor.recording || editor.busy != null) {
            editor.error = getString(R.string.error_busy_open)
            return
        }
        editor.open(uri)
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
