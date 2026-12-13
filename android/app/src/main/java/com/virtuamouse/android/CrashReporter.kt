package com.virtuamouse.android

import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Writes the stack trace of an uncaught exception to a file in the app's private storage; the next start
 * of [MainActivity] shows it ("VirtuaMouse closed unexpectedly") with a Copy button, then deletes it.
 * Nothing is ever sent anywhere.
 */
object CrashReporter {

    private const val FILE_NAME = "last-crash.txt"
    private const val MAX_CHARS = 20_000

    fun crashFile(context: Context): File = File(File(context.applicationContext.filesDir, "crash"), FILE_NAME)

    /** Installs the uncaught-exception handler (chained to the one that was there before). */
    fun install(context: Context) {
        val app = context.applicationContext
        var previous = Thread.getDefaultUncaughtExceptionHandler()
        if (previous is Handler) previous = previous.previous
        val version = try {
            app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: "?"
        } catch (e: Exception) {
            "?"
        }
        val device = "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
        Thread.setDefaultUncaughtExceptionHandler(Handler(crashFile(app), version, device, previous))
    }

    fun pending(context: Context): String? = read(crashFile(context))

    fun clear(context: Context) = clear(crashFile(context))

    // -- pure JVM parts (unit tested) ---------------------------------------------------------------------

    fun format(timeMs: Long, appVersion: String, device: String, threadName: String, error: Throwable): String {
        val stack = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(timeMs))
        val text = "Time: $time\nVirtuaMouse: $appVersion\nDevice: $device\nThread: $threadName\n\n$stack"
        return if (text.length > MAX_CHARS) text.substring(0, MAX_CHARS) + "\n..." else text
    }

    fun write(file: File, text: String) {
        file.parentFile?.mkdirs()
        file.writeText(text, Charsets.UTF_8)
    }

    fun read(file: File): String? =
        try {
            if (file.isFile) file.readText(Charsets.UTF_8).takeIf { it.isNotBlank() } else null
        } catch (e: Exception) {
            null
        }

    fun clear(file: File) {
        try {
            file.delete()
        } catch (ignored: Exception) {
        }
    }

    class Handler(
        private val file: File,
        private val appVersion: String,
        private val device: String,
        val previous: Thread.UncaughtExceptionHandler?
    ) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(thread: Thread, error: Throwable) {
            try {
                write(file, format(System.currentTimeMillis(), appVersion, device, thread.name, error))
                DiagLog.log("crash", "${error.javaClass.name}: ${error.message} (thread ${thread.name})")
            } catch (ignored: Throwable) {
                // The reporter itself must never hide the original crash.
            }
            previous?.uncaughtException(thread, error)
        }
    }
}
