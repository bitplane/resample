package net.bitplane.android.resample

import android.app.Application
import net.bitplane.android.resample.io.Importer
import java.io.File

class ResampleApp : Application() {
    val editor by lazy {
        val sources = File(filesDir, "sources").apply { mkdirs() }
        Editor(Importer(this, sources), sources)
    }
}
