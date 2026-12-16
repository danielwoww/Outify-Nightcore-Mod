package cc.tomko.outify.debug

import android.util.Log
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

/** Debug builds only. Keep the last two small logs in private cache across logcat rollover. */
internal object PlaybackTrace {
    private val writer = Executors.newSingleThreadExecutor()
    @Volatile private var directory: File? = null

    fun start(cacheDir: File) {
        directory = cacheDir
        log("process started")
    }

    fun log(message: String) {
        Log.i("OutifyPause", message)
        val dir = directory ?: return
        val time = System.currentTimeMillis()
        writer.execute {
            try {
                val file = File(dir, "playback.log")
                if (file.length() >= 128 * 1024 && !file.renameTo(File(dir, "playback.previous.log"))) {
                    file.writeText("")
                }
                file.appendText("$time $message\n")
            } catch (error: IOException) {
                Log.w("OutifyPause", "Cannot save playback trace", error)
            }
        }
    }
}
