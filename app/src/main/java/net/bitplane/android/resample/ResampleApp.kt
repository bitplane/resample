package net.bitplane.android.resample

import android.app.Application
import net.bitplane.android.resample.audio.Store
import net.bitplane.android.resample.io.Importer
import java.io.File

class ResampleApp : Application() {
    val settings by lazy { Settings(this) }

    val editor by lazy {
        val store = Store(File(filesDir, "sources"))
        Editor(this, store, Importer(this, store), settings)
    }
}
