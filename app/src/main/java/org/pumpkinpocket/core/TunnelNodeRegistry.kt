package org.pumpkinpocket.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Persistent node registry on the hub. Keeps every node ever seen (so offline
 * nodes stay listed), its last reported status summary and its block flag
 * (allow-list/revocation). Bounded and stored in `<serverDir>/tunnel_nodes.json`.
 */
class TunnelNodeRegistry(private val fileProvider: () -> File?) {
    data class NodeRecord(
        var nodeId: String = "",
        var nodeName: String = "",
        var lastSeenMs: Long = 0L,
        var addedAtMs: Long = 0L,
        var blocked: Boolean = false,
        var platform: String = "",
        var lanPanelUrl: String = "",
        var lastStatusJson: String = ""
    )

    private val records = LinkedHashMap<String, NodeRecord>()
    @Volatile private var loaded = false
    @Volatile private var lastSaveMs = 0L

    companion object {
        const val MAX_NODES = 200
        const val ONLINE_WINDOW_MS = 60_000L
        const val FILE_NAME = "tunnel_nodes.json"
    }

    @Synchronized
    fun loadOnce() {
        if (loaded) return
        loaded = true
        val file = fileProvider() ?: return
        if (!file.exists()) return
        try {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val nodes = root.optJSONObject("nodes") ?: return
            val keys = nodes.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                val o = nodes.optJSONObject(id) ?: continue
                val rec = NodeRecord(
                    nodeId = id,
                    nodeName = o.optString("node_name", ""),
                    lastSeenMs = o.optLong("last_seen_ms", 0L),
                    addedAtMs = o.optLong("added_at_ms", 0L),
                    blocked = o.optBoolean("blocked", false),
                    platform = o.optString("platform", ""),
                    lanPanelUrl = o.optString("lan_panel_url", ""),
                    lastStatusJson = o.optString("last_status", "")
                )
                if (id.isNotBlank()) records[id] = rec
            }
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun touch(
        nodeId: String,
        nodeName: String,
        platform: String = "",
        lanPanelUrl: String = "",
        statusJson: String = "",
        nowMs: Long = System.currentTimeMillis()
    ): NodeRecord? {
        loadOnce()
        val cleanId = nodeId.trim().take(40)
        if (cleanId.isBlank()) return null
        val rec = records.getOrPut(cleanId) { NodeRecord(nodeId = cleanId, addedAtMs = nowMs) }
        if (rec.blocked) return rec
        val cleanName = nodeName.trim().take(80)
        var changed = false
        if (cleanName.isNotBlank() && rec.nodeName != cleanName) { rec.nodeName = cleanName; changed = true }
        if (platform.isNotBlank() && rec.platform != platform) { rec.platform = platform; changed = true }
        if (lanPanelUrl.isNotBlank() && rec.lanPanelUrl != lanPanelUrl) { rec.lanPanelUrl = lanPanelUrl; changed = true }
        if (statusJson.isNotBlank() && rec.lastStatusJson != statusJson) { rec.lastStatusJson = statusJson; changed = true }
        rec.lastSeenMs = nowMs
        // Persist names/status/meta at most every 15 s; lastSeen is written too so offline age survives restarts.
        if (changed || nowMs - lastSaveMs > 15_000L) saveLocked(nowMs)
        return rec
    }

    @Synchronized
    fun get(nodeId: String): NodeRecord? {
        loadOnce()
        return records[nodeId]
    }

    @Synchronized
    fun isBlocked(nodeId: String): Boolean {
        loadOnce()
        return records[nodeId]?.blocked == true
    }

    @Synchronized
    fun setBlocked(nodeId: String, blocked: Boolean) {
        loadOnce()
        val rec = records[nodeId] ?: return
        rec.blocked = blocked
        saveLocked(System.currentTimeMillis(), force = true)
    }

    @Synchronized
    fun rename(nodeId: String, newName: String) {
        loadOnce()
        val rec = records[nodeId] ?: return
        rec.nodeName = newName.trim().take(80)
        saveLocked(System.currentTimeMillis(), force = true)
    }

    @Synchronized
    fun remove(nodeId: String) {
        loadOnce()
        records.remove(nodeId)
        saveLocked(System.currentTimeMillis(), force = true)
    }

    @Synchronized
    fun isOnline(nodeId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        loadOnce()
        val rec = records[nodeId] ?: return false
        return rec.lastSeenMs > 0L && nowMs - rec.lastSeenMs <= ONLINE_WINDOW_MS
    }

    @Synchronized
    fun snapshot(nowMs: Long = System.currentTimeMillis()): List<JSONObject> {
        loadOnce()
        return records.values.map { rec ->
            val ageMs = if (rec.lastSeenMs > 0L) (nowMs - rec.lastSeenMs).coerceAtLeast(0L) else Long.MAX_VALUE / 2
            val o = JSONObject()
                .put("node_id", rec.nodeId)
                .put("node_name", rec.nodeName.ifBlank { rec.nodeId })
                .put("online", ageMs <= ONLINE_WINDOW_MS)
                .put("last_seen_ms", rec.lastSeenMs)
                .put("age_secs", ageMs / 1000L)
                .put("blocked", rec.blocked)
                .put("platform", rec.platform)
                .put("lan_panel_url", rec.lanPanelUrl)
                .put("added_at_ms", rec.addedAtMs)
            try {
                if (rec.lastStatusJson.isNotBlank()) o.put("status", JSONObject(rec.lastStatusJson))
            } catch (_: Exception) {
            }
            o
        }.sortedWith(compareByDescending<JSONObject> { it.optBoolean("online", false) }.thenByDescending { it.optLong("last_seen_ms", 0L) })
    }

    @Synchronized
    fun saveNow() {
        loadOnce()
        saveLocked(System.currentTimeMillis(), force = true)
    }

    private fun saveLocked(nowMs: Long, force: Boolean = false) {
        if (!force && nowMs - lastSaveMs < 10_000L) return
        val file = fileProvider() ?: return
        try {
            if (!file.exists()) file.parentFile?.mkdirs()
            val nodes = JSONObject()
            records.values.toList().takeLast(MAX_NODES).forEach { rec ->
                val o = JSONObject()
                    .put("node_name", rec.nodeName)
                    .put("last_seen_ms", rec.lastSeenMs)
                    .put("added_at_ms", rec.addedAtMs)
                    .put("blocked", rec.blocked)
                    .put("platform", rec.platform)
                    .put("lan_panel_url", rec.lanPanelUrl)
                    .put("last_status", rec.lastStatusJson)
                nodes.put(rec.nodeId, o)
            }
            val arr = JSONArray()
            nodes.keys().let { keys -> while (keys.hasNext()) arr.put(keys.next()) }
            val root = JSONObject().put("schema_version", 1).put("nodes", nodes)
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(root.toString(2), Charsets.UTF_8)
            try { tmp.setReadable(false, false); tmp.setReadable(true, true) } catch (_: Exception) {}
            if (!tmp.renameTo(file)) {
                file.writeText(root.toString(2), Charsets.UTF_8)
                tmp.delete()
            }
            lastSaveMs = nowMs
        } catch (_: Exception) {
        }
    }
}
