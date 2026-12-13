package com.virtuamouse.android

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

/**
 * Update check against the public release list of VirtuaMouse on GitHub (same policy as the Windows
 * app): released version from the APK asset, 12 h between automatic checks, the person taps Download
 * and the system installer does the rest. Only the public list is read: nothing about the person or
 * the phone is sent. All network work happens on its own thread.
 */

/** One APK attached to a release. */
data class UpdateAsset(val name: String, val url: String, val size: Long, val digest: String?)

/** One entry of the release list; a draft is never offered. */
data class ReleaseEntry(val draft: Boolean, val notes: String, val assets: List<UpdateAsset>)

/** The release to offer: version numbers, release notes and the APK that carries them. */
data class UpdateRelease(val version: List<Int>, val notes: String, val asset: UpdateAsset) {
    val versionName: String get() = version.joinToString(".")
}

/** Deciding what to offer. Pure JVM (no android.*, no org.json), so it is unit tested. */
object UpdateRules {

    /** The APK name says the version: `VirtuaMouse-<x.y.z>.apk`. */
    private val APK_NAME = Regex("^VirtuaMouse-(\\d+(?:\\.\\d+)+)\\.apk$", RegexOption.IGNORE_CASE)

    /** `1.0.20` → [1, 0, 20]; null when a part is not a number. */
    fun parseVersion(text: String): List<Int>? = text.trim().split('.').map { it.toIntOrNull() ?: return null }

    fun versionInName(name: String): List<Int>? =
        APK_NAME.matchEntire(name.trim())?.groupValues?.get(1)?.let(::parseVersion)

    /** Number by number, a missing number counts as 0: 1.0.2 < 1.0.10 < 1.0.10.1. */
    fun isNewer(candidate: List<Int>, installed: List<Int>): Boolean {
        for (i in 0 until maxOf(candidate.size, installed.size)) {
            val a = candidate.getOrElse(i) { 0 }
            val b = installed.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    /** `sha256:<hex>` → the lowercase hex, only when it is a well-formed SHA-256 digest. */
    fun digestHex(digest: String?): String? {
        val text = digest?.trim()?.takeIf { it.startsWith("sha256:") } ?: return null
        val hex = text.substring(7).trim()
        if (hex.length != 64 || !hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
        return hex.lowercase(Locale.US)
    }

    /** The newest published release that carries a `VirtuaMouse-x.y.z.apk`; drafts and other assets are skipped. */
    fun newest(entries: List<ReleaseEntry>): UpdateRelease? {
        var best: UpdateRelease? = null
        for (entry in entries) {
            if (entry.draft) continue
            val asset = entry.assets.firstOrNull { versionInName(it.name) != null } ?: continue
            val version = versionInName(asset.name) ?: continue
            if (best == null || isNewer(version, best.version)) best = UpdateRelease(version, entry.notes, asset)
        }
        return best
    }

    /** "512 KB", "1.9 MB": a download progress without a long byte count. */
    fun sizeLabel(bytes: Long): String = if (bytes >= 1024 * 1024) {
        String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    } else {
        "${(bytes + 1023) / 1024} KB"
    }
}

/** Failure of the check or of the download, with a sentence for the person. */
class UpdateError(message: String) : Exception(message)

/**
 * The public release list of VirtuaMouse on GitHub (no token, https only, User-Agent
 * "VirtuaMouse-updater"). Blocking calls: use a background thread.
 */
object GitHub {

    private const val API = "https://api.github.com/repos/Oneshotblu/VirtuaMouse/releases?per_page=20"
    private const val AGENT = "VirtuaMouse-updater"

    /** The newest release that carries an APK, or a plain-words failure. */
    fun newestRelease(): UpdateRelease {
        val conn = open(API)
        try {
            val code = try {
                conn.responseCode
            } catch (e: IOException) {
                throw UpdateError("no internet connection")
            }
            if (code == 404) throw UpdateError("no release is published yet")
            if (code != 200) throw UpdateError("GitHub answered $code")
            val body = try {
                conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } catch (e: IOException) {
                throw UpdateError("the connection was interrupted")
            }
            return UpdateRules.newest(parseReleaseList(body)) ?: throw UpdateError("no release is published yet")
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Downloads [asset] into [dir] (older files there are deleted), then checks the size and, when the
     * release gives one, the SHA-256. A bad download is deleted before the plain-words error is thrown.
     */
    fun download(asset: UpdateAsset, dir: File, onProgress: (Long, Long) -> Unit): File {
        if (!dir.isDirectory && !dir.mkdirs()) throw UpdateError("the download folder could not be created")
        dir.listFiles()?.forEach { it.delete() }
        val part = File(dir, asset.name + ".part")
        val target = File(dir, asset.name)
        val conn = open(asset.url)
        try {
            val code = try {
                conn.responseCode
            } catch (e: IOException) {
                throw UpdateError("no internet connection")
            }
            if (code != 200) throw UpdateError("GitHub answered $code")
            var done = 0L
            try {
                FileOutputStream(part).use { out ->
                    conn.inputStream.use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                            done += read
                            onProgress(done, asset.size)
                        }
                    }
                }
            } catch (e: IOException) {
                throw UpdateError("the download was interrupted")
            }
        } finally {
            conn.disconnect()
        }
        if (!part.renameTo(target)) {
            part.delete()
            throw UpdateError("the download was interrupted")
        }
        if (asset.size > 0 && target.length() != asset.size) {
            target.delete()
            throw UpdateError("the download was interrupted")
        }
        val want = UpdateRules.digestHex(asset.digest)
        if (want != null && !sha256Hex(target).equals(want, ignoreCase = true)) {
            target.delete()
            throw UpdateError("the downloaded file does not match the release (checksum mismatch)")
        }
        return target
    }

    private fun open(url: String): HttpURLConnection {
        if (!url.startsWith("https://")) throw UpdateError("only https addresses are used")
        return try {
            (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 15_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", AGENT)
                setRequestProperty("Accept", "application/vnd.github+json")
            }
        } catch (e: Exception) {
            throw UpdateError("no internet connection")
        }
    }

    private fun parseReleaseList(json: String): List<ReleaseEntry> = try {
        val array = JSONArray(json)
        List(array.length()) { index ->
            val release = array.getJSONObject(index)
            val assets = release.optJSONArray("assets")
            ReleaseEntry(
                draft = release.optBoolean("draft", false),
                notes = release.text("body"),
                assets = List(assets?.length() ?: 0) { i ->
                    val asset = assets!!.getJSONObject(i)
                    UpdateAsset(
                        name = asset.text("name"),
                        url = asset.text("browser_download_url"),
                        size = asset.optLong("size", 0),
                        digest = asset.text("digest").ifBlank { null },
                    )
                },
            )
        }
    } catch (e: JSONException) {
        throw UpdateError("the release information could not be read")
    }

    /** A string that is missing or JSON null reads as "". */
    private fun JSONObject.text(key: String): String = if (isNull(key)) "" else optString(key)

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { String.format(Locale.US, "%02x", it) }
    }
}

/** "Check automatically" (default on) and the time of the last check, kept between launches. */
class UpdateStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences("updates", Context.MODE_PRIVATE)

    var checkAutomatically: Boolean
        get() = prefs.getBoolean(KEY_AUTO, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO, value).apply()

    var lastCheckMs: Long
        get() = prefs.getLong(KEY_LAST_CHECK, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_CHECK, value).apply()

    /** True when the automatic check may run again. */
    fun isDue(now: Long = System.currentTimeMillis()): Boolean = now - lastCheckMs >= INTERVAL_MS

    companion object {
        /** The same 12 h the desktop app waits. */
        const val INTERVAL_MS = 12L * 60 * 60 * 1000
        private const val KEY_AUTO = "check_automatically"
        private const val KEY_LAST_CHECK = "last_check"
    }
}

/** The outcome of a check, as the screens show it. */
sealed class UpdateStatus {

    abstract fun text(): String

    object Unknown : UpdateStatus() {
        override fun text() = "Not checked yet."
    }

    object Checking : UpdateStatus() {
        override fun text() = "Checking for updates\u2026"
    }

    class UpToDate(val version: String) : UpdateStatus() {
        override fun text() = if (version.isBlank()) "Up to date." else "Up to date ($version)."
    }

    class Available(val release: UpdateRelease) : UpdateStatus() {
        override fun text() = "Version ${release.versionName} available."
    }

    class Failed(val message: String) : UpdateStatus() {
        override fun text() = message.replaceFirstChar { it.uppercaseChar() }
    }
}

/** The versionName the system knows for this app (PackageManager, not BuildConfig). */
fun installedVersionName(context: Context): String? = try {
    context.packageManager.getPackageInfo(context.packageName, 0).versionName
} catch (e: Exception) {
    null
}

/**
 * Checks GitHub on a background thread. [onStatus] is called at once with [UpdateStatus.Checking] (on the
 * calling thread) and then on the main thread with the outcome.
 */
fun checkForUpdate(context: Context, store: UpdateStore, onStatus: (UpdateStatus) -> Unit) {
    val installed = UpdateRules.parseVersion(installedVersionName(context).orEmpty())
    if (installed == null) {
        onStatus(UpdateStatus.Failed("the installed version could not be read"))
        return
    }
    store.lastCheckMs = System.currentTimeMillis()
    onStatus(UpdateStatus.Checking)
    Thread({
        val result = try {
            val release = GitHub.newestRelease()
            if (UpdateRules.isNewer(release.version, installed)) UpdateStatus.Available(release)
            else UpdateStatus.UpToDate(release.versionName)
        } catch (e: UpdateError) {
            UpdateStatus.Failed(e.message ?: "the update check failed")
        } catch (e: Exception) {
            UpdateStatus.Failed("the update check failed")
        }
        Handler(Looper.getMainLooper()).post { onStatus(result) }
    }, "update-check").apply { isDaemon = true }.start()
}

/** Hands the downloaded APK to the system installer through a FileProvider. */
object UpdateInstaller {

    /** Matches the provider authority in AndroidManifest.xml (`${applicationId}.updates`). */
    private const val AUTHORITY_SUFFIX = ".updates"

    fun install(context: Context, apk: File) {
        val uri = FileProvider.getUriForFile(context, context.packageName + AUTHORITY_SUFFIX, apk)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(intent)
    }

    /** The per-app "install unknown apps" screen. */
    fun allowInstallsIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
}
