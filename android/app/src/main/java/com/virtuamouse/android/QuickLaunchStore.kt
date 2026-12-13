package com.virtuamouse.android

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Quick launch cache, one folder per PC (`<root>/<pc_id>/config.json` + `icons/<crc>.png`) in app-private
 * storage. The phone never decides what a button does: it only keeps what the PC sent (label, kind, icon).
 * No android.* imports except org.json, so JVM tests can use it.
 */
class QuickLaunchStore(private val root: File) {

    private fun dir(pcId: UUID) = File(root, pcId.toString())

    private fun iconFile(pcId: UUID, crc: Long) = File(File(dir(pcId), "icons"), String.format("%08x.png", crc))

    @Synchronized
    fun load(pcId: UUID): Protocol.QlConfig? {
        val file = File(dir(pcId), "config.json")
        if (!file.isFile) return null
        return try {
            val json = JSONObject(file.readText())
            val array = json.getJSONArray("slots")
            val slots = (0 until array.length()).map {
                val item = array.getJSONObject(it)
                Protocol.QlSlot(item.getInt("k"), item.getString("l"), item.getLong("c"))
            }
            if (slots.size == Protocol.QL_SLOTS) Protocol.QlConfig(json.getLong("revision"), slots) else null
        } catch (e: Exception) {
            null
        }
    }

    /** Saves [config] atomically and removes icon files that no slot uses any more. */
    @Synchronized
    fun save(pcId: UUID, config: Protocol.QlConfig) {
        val folder = dir(pcId)
        folder.mkdirs()
        val array = JSONArray()
        for (slot in config.slots) {
            array.put(JSONObject().put("k", slot.kind).put("l", slot.label).put("c", slot.iconCrc))
        }
        val temp = File(folder, "config.json.tmp")
        temp.writeText(JSONObject().put("revision", config.revision).put("slots", array).toString())
        val target = File(folder, "config.json")
        if (!temp.renameTo(target)) {
            target.delete()
            temp.renameTo(target)
        }
        val wanted = config.slots.filter { it.iconCrc != 0L }.map { iconFile(pcId, it.iconCrc).name }.toSet()
        File(folder, "icons").listFiles()?.filter { it.name !in wanted }?.forEach { it.delete() }
    }

    /** The order/hidden list an older version kept on this phone: the PC owns it again, so the stale files go. */
    @Synchronized
    fun purgeLayouts() {
        root.listFiles()?.forEach {
            File(it, "layout.json").delete()
            File(it, "layout.json.tmp").delete()
        }
    }

    @Synchronized
    fun icon(pcId: UUID, crc: Long): File? = if (crc == 0L) null else iconFile(pcId, crc).takeIf { it.isFile }

    @Synchronized
    fun saveIcon(pcId: UUID, crc: Long, png: ByteArray) {
        val file = iconFile(pcId, crc)
        file.parentFile?.mkdirs()
        file.writeBytes(png)
    }

    @Synchronized
    fun delete(pcId: UUID) {
        dir(pcId).deleteRecursively()
    }
}

/**
 * Rebuilds an icon PNG from QL_ICON chunks (sent in order, at most 900 bytes each). Chunks of a different
 * (slot, crc) restart the buffer. The caller verifies the CRC-32 of the result.
 */
class QuickIconAssembler {
    private var key: Pair<Int, Long>? = null
    private val parts = java.util.TreeMap<Int, ByteArray>()

    /** Returns the complete PNG when [chunk] was the last missing piece, otherwise null. */
    @Synchronized
    fun add(chunk: Protocol.QlIconChunk): ByteArray? {
        // chunk numbers may start at 0 or 1: anything in 0..chunks is accepted, completion = `chunks` distinct pieces.
        if (chunk.chunk > chunk.chunks) return null
        val id = Pair(chunk.slot, chunk.iconCrc)
        if (id != key) {
            key = id
            parts.clear()
        }
        parts[chunk.chunk] = chunk.data
        if (parts.size < chunk.chunks) return null
        val out = java.io.ByteArrayOutputStream()
        parts.values.forEach { out.write(it) }
        key = null
        parts.clear()
        return out.toByteArray()
    }

    @Synchronized
    fun reset() {
        key = null
        parts.clear()
    }
}
