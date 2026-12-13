package com.virtuamouse.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pure decision rules of the update check: asset name, version compare, digest, newest release.
 * No android.* and no org.json here on purpose (org.json is a stub in unit tests).
 */
class UpdatesTest {

    private val hex = "0123456789abcdef".repeat(4)

    private fun apk(version: String, digest: String? = null) =
        UpdateAsset("VirtuaMouse-$version.apk", "https://example.invalid/$version.apk", 100L, digest)

    @Test
    fun assetNameGivesTheVersion() {
        assertEquals(listOf(1, 0, 21), UpdateRules.versionInName("VirtuaMouse-1.0.21.apk"))
        assertEquals(listOf(2, 3, 4), UpdateRules.versionInName("virtuamouse-2.3.4.APK"))
        assertEquals(listOf(1, 0, 21), UpdateRules.versionInName(" VirtuaMouse-1.0.21.apk "))
        assertNull(UpdateRules.versionInName("VirtuaMouse-Setup-1.0.21.exe"))
        assertNull(UpdateRules.versionInName("VirtuaMouse-1.0.21.apk.sig"))
        assertNull(UpdateRules.versionInName("VirtuaMouse-1.apk"))
        assertNull(UpdateRules.versionInName("VirtuaMouse.apk"))
    }

    @Test
    fun versionsCompareNumberByNumber() {
        assertTrue(UpdateRules.isNewer(listOf(1, 0, 21), listOf(1, 0, 20)))
        assertFalse(UpdateRules.isNewer(listOf(1, 0, 20), listOf(1, 0, 21)))
        assertFalse(UpdateRules.isNewer(listOf(1, 0, 20), listOf(1, 0, 20)))
        // 2 < 10, although "2" > "10" as text.
        assertTrue(UpdateRules.isNewer(listOf(1, 0, 10), listOf(1, 0, 2)))
        // A missing number counts as 0.
        assertFalse(UpdateRules.isNewer(listOf(1, 0), listOf(1, 0, 0)))
        assertTrue(UpdateRules.isNewer(listOf(1, 0, 20, 1), listOf(1, 0, 20)))
    }

    @Test
    fun installedVersionIsRead() {
        assertEquals(listOf(1, 0, 20), UpdateRules.parseVersion("1.0.20"))
        assertEquals(listOf(7), UpdateRules.parseVersion(" 7 "))
        assertNull(UpdateRules.parseVersion(""))
        assertNull(UpdateRules.parseVersion("1.0.x"))
        assertNull(UpdateRules.parseVersion("v1.0.20"))
    }

    @Test
    fun digestIsOnlyTakenWhenWellFormed() {
        assertEquals(hex, UpdateRules.digestHex("sha256:$hex"))
        assertEquals(hex, UpdateRules.digestHex("sha256:${hex.uppercase()}"))
        assertNull(UpdateRules.digestHex(null))
        assertNull(UpdateRules.digestHex(""))
        assertNull(UpdateRules.digestHex("md5:$hex"))
        assertNull(UpdateRules.digestHex("sha256:abc"))
        assertNull(UpdateRules.digestHex("sha256:${"z".repeat(64)}"))
    }

    @Test
    fun newestReleaseSkipsDraftsAndReleasesWithoutTheApk() {
        val entries = listOf(
            ReleaseEntry(draft = true, notes = "draft", assets = listOf(apk("9.9.9"))),
            ReleaseEntry(draft = false, notes = "no files", assets = emptyList()),
            ReleaseEntry(draft = false, notes = "only checksums", assets = listOf(
                UpdateAsset("checksums.txt", "https://example.invalid/checksums.txt", 10L, null),
            )),
            ReleaseEntry(draft = false, notes = "old", assets = listOf(apk("1.0.20"))),
            ReleaseEntry(draft = false, notes = "new", assets = listOf(
                UpdateAsset("checksums.txt", "https://example.invalid/checksums.txt", 10L, null),
                apk("1.0.21"),
            )),
        )
        val newest = UpdateRules.newest(entries)
        assertEquals(listOf(1, 0, 21), newest?.version)
        assertEquals("new", newest?.notes)
        assertEquals("VirtuaMouse-1.0.21.apk", newest?.asset?.name)
    }

    @Test
    fun nothingIsOfferedWithoutAPublishedApk() {
        assertNull(UpdateRules.newest(emptyList()))
        assertNull(UpdateRules.newest(listOf(ReleaseEntry(draft = true, notes = "", assets = listOf(apk("2.0.0"))))))
        assertNull(UpdateRules.newest(listOf(ReleaseEntry(draft = false, notes = "", assets = emptyList()))))
    }

    @Test
    fun downloadSizeIsShort() {
        assertEquals("512 KB", UpdateRules.sizeLabel(524_288))
        assertEquals("1.0 MB", UpdateRules.sizeLabel(1024 * 1024))
        assertEquals("1.9 MB", UpdateRules.sizeLabel(2_000_000))
    }
}
