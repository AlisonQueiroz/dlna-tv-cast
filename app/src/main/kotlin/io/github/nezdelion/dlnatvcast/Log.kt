package io.github.nezdelion.dlnatvcast

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Android's log, plus a copy in the app's own folder: some phones drop the lines of apps started
 * while USB debugging is off. Keeps the last one to two times [LIMIT] bytes.
 */
object Log {
    private const val LIMIT = 256 * 1024L
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "log").apply { isDaemon = true } }
    private val time = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.ROOT)
    @Volatile private var file: File? = null

    fun start(context: Context) {
        writer.execute { file = runCatching { context.getExternalFilesDir(null)?.let { File(it, "log.txt") } }.getOrNull() }
    }

    fun i(tag: String, text: String) {
        android.util.Log.i(tag, text)
        keep("I", text, null)
    }

    fun w(tag: String, text: String, error: Throwable? = null) {
        android.util.Log.w(tag, text, error)
        keep("W", text, error)
    }

    private fun keep(level: String, text: String, error: Throwable?) {
        val now = Date()
        writer.execute {
            runCatching {
                val to = file ?: return@runCatching
                if (to.length() > LIMIT) to.renameTo(File(to.path + ".old"))
                to.appendText("${time.format(now)} $level $text${error?.let { ": $it" } ?: ""}\n")
            }
        }
    }
}
