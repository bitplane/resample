package net.bitplane.android.resample

import android.app.Application
import net.bitplane.android.resample.audio.Store
import net.bitplane.android.resample.io.Importer
import java.io.File

class ResampleApp : Application() {
    override fun onCreate() {
        super.onCreate()
        net.bitplane.android.resample.ml.Models.open = { path -> assets.open(path) }
        net.bitplane.android.resample.audio.Document.crossfadeSeconds = settings.crossfadeMs / 1000.0
    }

    val settings by lazy { Settings(this) }

    val editor by lazy {
        // The work in progress is kept; audio only the undo history needs is cache.
        val store = Store(File(filesDir, "sources"), File(cacheDir, "history"))
        Editor(this, store, Importer(this, store), settings)
    }
}
