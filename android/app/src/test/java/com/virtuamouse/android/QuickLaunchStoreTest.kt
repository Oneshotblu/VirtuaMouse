package com.virtuamouse.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

/** 1.0.20: the phone no longer keeps the order/hidden list, so files written by 1.0.19 must go (the rest stays). */
class QuickLaunchStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun anOldLayoutIsPurgedAndTheCachedConfigStays() {
        val root = tmp.newFolder("quicklaunch")
        val pc = File(root, UUID.randomUUID().toString()).apply { mkdirs() }
        val layout = File(pc, "layout.json").apply { writeText("{\"order\":[],\"hidden\":{}}") }
        val layoutTmp = File(pc, "layout.json.tmp").apply { writeText("{}") }
        val config = File(pc, "config.json").apply { writeText("{}") }

        QuickLaunchStore(root).purgeLayouts()

        assertFalse(layout.exists())
        assertFalse(layoutTmp.exists())
        assertTrue(config.exists())
    }
}
