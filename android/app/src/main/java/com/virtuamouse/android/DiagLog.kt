package com.virtuamouse.android

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Rotating plain-text log file: when the active file grows past [maxBytes] it becomes "<name>.1" (the
 * previous ".1" is dropped), so the total size stays under about twice [maxBytes]. Never throws: a log
 * that cannot be written must not take the app down. Pure JVM (no android.*), so it is unit tested.
 */
class DiagLogFile(
    val file: File,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val clock: () -> Long = System::currentTimeMillis
) {
    companion object {
        const val DEFAULT_MAX_BYTES = 256 * 1024L
    }

    private val older = File(file.path + ".1")
    private val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    @Synchronized
    fun append(tag: String, message: String) {
        try {
            file.parentFile?.mkdirs()
            if (file.length() > maxBytes) {
                older.delete()
                file.renameTo(older)
            }
            val clean = message.replace('\r', ' ').replace('\n', ' ')
            file.appendText("${format.format(Date(clock()))} [$tag] $clean\n", Charsets.UTF_8)
        } catch (ignored: Exception) {
        }
    }

    /** The newest [count] lines, oldest first (reads the rotated file too when the active one is short). */
    @Synchronized
    fun lastLines(count: Int): List<String> {
        if (count <= 0) return emptyList()
        val lines = ArrayDeque<String>()
        try {
            for (source in listOf(older, file)) {
                if (!source.exists()) continue
                source.forEachLine(Charsets.UTF_8) { line ->
                    lines.addLast(line)
                    if (lines.size > count) lines.removeFirst()
                }
            }
        } catch (ignored: Exception) {
        }
        return lines.toList()
    }

    @Synchronized
    fun clear() {
        try {
            file.delete()
            older.delete()
        } catch (ignored: Exception) {
        }
    }
}

/**
 * Process-wide diagnostic log (connects, disconnect reasons, PING spikes, write stalls, Bluetooth state
 * changes). Kept in the app's private storage; Settings -> Diagnostics shows the last 200 lines.
 */
object DiagLog {
    const val SHOWN_LINES = 200

    @Volatile
    private var sink: DiagLogFile? = null

    fun init(context: Context) {
        val target = File(context.applicationContext.filesDir, "diagnostics/virtuamouse-diag.log")
        if (sink?.file?.path != target.path) sink = DiagLogFile(target)
    }

    fun log(tag: String, message: String) {
        sink?.append(tag, message)
    }

    fun lastLines(count: Int = SHOWN_LINES): List<String> = sink?.lastLines(count) ?: emptyList()

    fun clear() {
        sink?.clear()
    }
}
