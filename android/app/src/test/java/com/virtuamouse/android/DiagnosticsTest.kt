package com.virtuamouse.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Diagnostic log rotation and the crash reporter's file handling (pure JVM). */
class DiagnosticsTest {

    @get:Rule
    val temp = TemporaryFolder()

    // -------------------------------------------------------------- DiagLogFile

    @Test
    fun appendsTimestampedTaggedLinesAndReturnsTheNewest() {
        val log = DiagLogFile(File(temp.root, "d/diag.log"), clock = { 0L })
        for (i in 1..5) log.append("connect", "line $i")
        val lines = log.lastLines(3)
        assertEquals(3, lines.size)
        assertTrue(lines[0].endsWith("[connect] line 3"))
        assertTrue(lines[2].endsWith("[connect] line 5"))
        assertTrue("starts with a date", Regex("""^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3} \[connect] """).containsMatchIn(lines[0]))
    }

    @Test
    fun newlinesInAMessageDoNotBreakTheOneLinePerEventFormat() {
        val log = DiagLogFile(File(temp.root, "diag.log"))
        log.append("x", "a\nb\r\nc")
        assertEquals(1, log.lastLines(10).size)
    }

    @Test
    fun rotatesWhenTheFileGrowsPastTheLimitAndKeepsTheOlderPart() {
        val file = File(temp.root, "diag.log")
        val log = DiagLogFile(file, maxBytes = 2_000)
        for (i in 1..200) log.append("t", "event number $i padding padding padding")
        assertTrue("rotated copy exists", File(file.path + ".1").exists())
        assertTrue("active file stays near the limit", file.length() < 2_000 + 200)
        val last = log.lastLines(200)
        assertTrue("newest line is present", last.last().endsWith("event number 200 padding padding padding"))
        assertTrue("lines from before the rotation are still readable", last.size > 30)
        // never more than the active file plus one rotated copy
        assertTrue(file.length() + File(file.path + ".1").length() < 2 * 2_000 + 400)
    }

    @Test
    fun lastLinesIsCappedAtTheRequestedCount() {
        val log = DiagLogFile(File(temp.root, "diag.log"))
        for (i in 1..500) log.append("t", "n$i")
        val lines = log.lastLines(DiagLog.SHOWN_LINES)
        assertEquals(200, lines.size)
        assertTrue(lines.first().endsWith("n301"))
        assertTrue(lines.last().endsWith("n500"))
    }

    @Test
    fun clearEmptiesTheLog() {
        val log = DiagLogFile(File(temp.root, "diag.log"))
        log.append("t", "x")
        log.clear()
        assertTrue(log.lastLines(10).isEmpty())
    }

    @Test
    fun anUnwritableLogNeverThrows() {
        val blocker = temp.newFile("not-a-directory")
        val log = DiagLogFile(File(blocker, "diag.log"))
        log.append("t", "x") // parent is a file: must be swallowed
        assertTrue(log.lastLines(5).isEmpty())
    }

    // ------------------------------------------------------------- CrashReporter

    @Test
    fun formatContainsVersionDeviceThreadAndStackTrace() {
        val text = CrashReporter.format(
            0L, "1.0.1", "Samsung SM-S936B, Android 15 (API 35)", "main",
            IllegalStateException("boom", RuntimeException("root cause"))
        )
        assertTrue(text.contains("VirtuaMouse: 1.0.1"))
        assertTrue(text.contains("Samsung SM-S936B"))
        assertTrue(text.contains("Thread: main"))
        assertTrue(text.contains("java.lang.IllegalStateException: boom"))
        assertTrue(text.contains("Caused by: java.lang.RuntimeException: root cause"))
        assertTrue(text.contains("at com.virtuamouse.android.DiagnosticsTest"))
    }

    @Test
    fun hugeTracesAreTruncated() {
        val text = CrashReporter.format(0L, "1", "d", "t", RuntimeException("x".repeat(100_000)))
        assertTrue(text.length < 21_000)
    }

    @Test
    fun writeReadClearRoundTrip() {
        val file = File(temp.root, "crash/last-crash.txt")
        assertNull(CrashReporter.read(file))
        CrashReporter.write(file, "details")
        assertEquals("details", CrashReporter.read(file))
        CrashReporter.clear(file)
        assertNull(CrashReporter.read(file))
        CrashReporter.clear(file) // clearing twice is fine
    }

    @Test
    fun handlerWritesTheCrashFileAndStillCallsThePreviousHandler() {
        val file = File(temp.root, "crash/last-crash.txt")
        var chained: Throwable? = null
        val handler = CrashReporter.Handler(file, "9.9", "Pixel", Thread.UncaughtExceptionHandler { _, e -> chained = e })
        val error = IllegalArgumentException("settings exploded")
        handler.uncaughtException(Thread.currentThread(), error)
        val saved = CrashReporter.read(file)
        assertNotNull(saved)
        assertTrue(saved!!.contains("settings exploded"))
        assertTrue(saved.contains("VirtuaMouse: 9.9"))
        assertSame(error, chained)
    }

    @Test
    fun handlerSurvivesAnUnwritableCrashFile() {
        val blocker = temp.newFile("blocker")
        var chained = false
        val handler = CrashReporter.Handler(File(blocker, "x.txt"), "1", "d", Thread.UncaughtExceptionHandler { _, _ -> chained = true })
        handler.uncaughtException(Thread.currentThread(), RuntimeException("x"))
        assertTrue("previous handler still runs", chained)
        assertFalse(File(blocker, "x.txt").exists())
    }
}
