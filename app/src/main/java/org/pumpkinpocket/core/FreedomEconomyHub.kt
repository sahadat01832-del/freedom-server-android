package org.pumpkinpocket.core

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.URLDecoder
import java.nio.channels.FileLock
import java.util.UUID
import kotlin.math.roundToLong

/**
 * Server-authoritative Phase 2 Economy & Atomic P2P Trade Engine.
 *
 * - Owns `shop_catalog.json`, `shop_balances.json`, `shop_log.jsonl`, and `trades.json`
 *   under `<serverDir>/data/` with a single synchronized lock (`sharedLock`) and atomic `.tmp -> rename`.
 * - Seeds the balanced 112-item default catalog (8 categories × 14 items) ONLY if missing.
 * - Verifies HMAC-SHA256 session tokens from `FreedomSecurityHub` when provided (rejects mismatches cleanly).
 * - Exposes `/api/economy/` routes on LAN `:8088` and the signed `:7777` UDP API proxy.
 * - All economy routes except `catalog` and `online` require a valid HMAC session token.
 */
class FreedomEconomyHub(
    private val serverDirProvider: () -> File?,
    private val securityHub: FreedomSecurityHub,
    private val onGive: (String, String, Int) -> JSONObject = { _, _, _ ->
        JSONObject().put("ok", false).put("error", "Not configured")
    },
    private val onTake: (String, String, Int) -> JSONObject = { _, _, _ ->
        JSONObject().put("ok", false).put("removed", 0).put("error", "Not configured")
    },
    private val onOnlinePlayers: () -> List<JSONObject> = { emptyList() }
) {
    /** Single lock guarding all economy files; shared with `/api/shop/` admin routes. */
    val sharedLock = Any()

    /** Serializes multi-step in-game swap execution without holding `sharedLock` during RPC waits. */
    private val tradeExecLock = Any()

    data class HttpResult(
        val status: String,
        val body: String,
        val contentType: String = "application/json; charset=utf-8"
    )

    private data class TradeItem(val itemKey: String, val name: String, val qty: Int)

    private fun dataDir(): File? = serverDirProvider()?.let { File(it, "data") }

    private fun writeFileAtomic(file: File, text: String) {
        try {
            file.parentFile?.mkdirs()
            // PID-suffixed temp file avoids clobbering a concurrent writer's temp file.
            val pid = android.os.Process.myPid()
            val tmp = File(file.parentFile, file.name + ".tmp." + pid + "." + System.nanoTime())
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(text, Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Cross-process advisory lock shared with `pumpkin-voice-relay` (POSIX fcntl lock,
     * matching `FileChannel.lock()` on Android/Linux). Always close via `use {}`.
     */
    class LockHandle internal constructor(
        private val raf: RandomAccessFile?,
        private val lock: FileLock?
    ) : AutoCloseable {
        override fun close() {
            try { lock?.release() } catch (_: Exception) {}
            try { raf?.close() } catch (_: Exception) {}
        }
    }

    fun acquireFileLock(fileName: String): LockHandle {
        val dir = dataDir() ?: return LockHandle(null, null)
        return try {
            dir.mkdirs()
            val raf = RandomAccessFile(File(dir, "$fileName.lock"), "rw")
            LockHandle(raf, raf.channel.lock())
        } catch (_: Exception) {
            LockHandle(null, null)
        }
    }

    private fun ensureCatalogSeededLocked() {
        val dir = dataDir() ?: return
        val f = File(dir, "shop_catalog.json")
        if (!f.exists() || !f.isFile) {
            dir.mkdirs()
            writeFileAtomic(f, defaultCatalogJson().toString(2) + "\n")
        }
    }

    fun readCatalogLocked(): JSONArray {
        ensureCatalogSeededLocked()
        val dir = dataDir() ?: return defaultCatalogJson()
        val f = File(dir, "shop_catalog.json")
        if (!f.exists() || !f.isFile) return defaultCatalogJson()
        return try {
            JSONArray(f.readText(Charsets.UTF_8).trim().ifBlank { "[]" })
        } catch (_: Exception) {
            JSONArray()
        }
    }

    fun saveCatalogLocked(arr: JSONArray) {
        val dir = dataDir() ?: return
        dir.mkdirs()
        writeFileAtomic(File(dir, "shop_catalog.json"), arr.toString(2) + "\n")
    }

    fun readBalancesLocked(): JSONObject {
        val dir = dataDir() ?: return JSONObject()
        val f = File(dir, "shop_balances.json")
        if (!f.exists() || !f.isFile) return JSONObject()
        return try {
            JSONObject(f.readText(Charsets.UTF_8).trim().ifBlank { "{}" })
        } catch (_: Exception) {
            JSONObject()
        }
    }

    fun saveBalancesLocked(obj: JSONObject) {
        val dir = dataDir() ?: return
        dir.mkdirs()
        writeFileAtomic(File(dir, "shop_balances.json"), obj.toString(2))
    }

    fun appendAuditLocked(entry: JSONObject) {
        try {
            val dir = dataDir() ?: return
            dir.mkdirs()
            File(dir, "shop_log.jsonl").appendText(entry.toString() + "\n", Charsets.UTF_8)
        } catch (_: Exception) {
        }
    }

    /** Quarantine log for ambiguous delivery outcomes (never auto-refunded). */
    fun appendPendingLocked(entry: JSONObject) {
        try {
            val dir = dataDir() ?: return
            dir.mkdirs()
            File(dir, "shop_pending.jsonl").appendText(entry.toString() + "\n", Charsets.UTF_8)
        } catch (_: Exception) {
        }
    }

    fun readLogsLocked(limit: Int = 50): JSONArray {
        val out = JSONArray()
        val dir = dataDir() ?: return out
        val f = File(dir, "shop_log.jsonl")
        if (!f.exists() || !f.isFile) return out
        try {
            val lines = f.readLines(Charsets.UTF_8).map { it.trim() }.filter { it.isNotEmpty() }.takeLast(limit)
            for (line in lines) {
                try {
                    out.put(JSONObject(line))
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun readTradesLocked(): JSONArray {
        val dir = dataDir() ?: return JSONArray()
        val f = File(dir, "trades.json")
        if (!f.exists() || !f.isFile) return JSONArray()
        return try {
            JSONArray(f.readText(Charsets.UTF_8).trim().ifBlank { "[]" })
        } catch (_: Exception) {
            JSONArray()
        }
    }

    private fun saveTradesLocked(arr: JSONArray) {
        val dir = dataDir() ?: return
        dir.mkdirs()
        writeFileAtomic(File(dir, "trades.json"), arr.toString(2))
    }

    private fun purgeExpiredTradesLocked(trades: JSONArray, nowSec: Long): Pair<JSONArray, Boolean> {
        var changed = false
        val keep = JSONArray()
        for (i in 0 until trades.length()) {
            val t = trades.optJSONObject(i) ?: continue
            val status = t.optString("status", "PENDING")
            val expiresAt = t.optLong("expires_at", 0L)
            val updatedAt = t.optLong("updated_at", t.optLong("created_at", nowSec))
            if (status == STATUS_PENDING && expiresAt > 0L && nowSec >= expiresAt) {
                t.put("status", STATUS_EXPIRED)
                t.put("updated_at", nowSec)
                changed = true
            } else if (status == STATUS_EXECUTING && (nowSec - updatedAt) > TRADE_EXECUTING_TIMEOUT_SECS) {
                t.put("status", STATUS_FAILED)
                t.put("error", "Recovered stale executing trade")
                t.put("updated_at", nowSec)
                changed = true
            }
            val finalStatus = t.optString("status", STATUS_PENDING)
            // Keep active trades and recent history (last 24h, capped at 200 entries).
            if (finalStatus == STATUS_PENDING || finalStatus == STATUS_EXECUTING || (nowSec - updatedAt) <= TRADE_HISTORY_TTL_SECS) {
                keep.put(t)
            } else {
                changed = true
            }
        }
        if (keep.length() > MAX_TRADES_STORED) {
            val trimmed = JSONArray()
            val start = keep.length() - MAX_TRADES_STORED
            for (i in start until keep.length()) trimmed.put(keep.get(i))
            return trimmed to true
        }
        return keep to changed
    }

    private fun parseJson(body: String): JSONObject =
        if (body.isBlank()) JSONObject() else JSONObject(body)

    private fun queryParam(query: String, key: String): String {
        if (query.isBlank()) return ""
        return query.split('&').firstNotNullOfOrNull { pair ->
            val kv = pair.split('=', limit = 2)
            if (kv.size == 2 && kv[0] == key) URLDecoder.decode(kv[1], "UTF-8") else null
        } ?: ""
    }

    private fun ok(obj: JSONObject): HttpResult =
        HttpResult("200 OK", obj.toString())

    private fun err(status: String, msg: String): HttpResult =
        HttpResult(status, JSONObject().put("ok", false).put("error", msg).toString())

    private fun bad(msg: String): HttpResult = err("400 Bad Request", msg)

    private fun extractSessionToken(headers: Map<String, String>, body: JSONObject?, query: String): String {
        val headerTok = headers["x-session-token"]?.trim().orEmpty()
        if (headerTok.isNotEmpty()) return headerTok
        val auth = headers["authorization"]?.trim().orEmpty()
        if (auth.startsWith("Bearer ", ignoreCase = true)) {
            val bearer = auth.substring(7).trim()
            if (bearer.isNotEmpty()) return bearer
        }
        val bodyTok = body?.optString("session_token", "")?.trim().orEmpty()
        if (bodyTok.isNotEmpty()) return bodyTok
        return queryParam(query, "session_token").trim()
    }

    private fun extractDeviceHash(body: JSONObject?, query: String): String {
        val bodyDh = body?.optString("device_hash", "")?.trim().orEmpty()
        if (bodyDh.isNotEmpty()) return bodyDh
        return queryParam(query, "device_hash").trim()
    }

    /**
     * Strict HMAC session token check: empty or invalid tokens always return 401.
     */
    private fun requireSessionToken(username: String, deviceHash: String, token: String): HttpResult? {
        if (!PLAYER_REGEX.matches(username)) {
            return err("401 Unauthorized", "Authentication required")
        }
        val clean = token.trim()
        if (clean.isEmpty()) {
            return err("401 Unauthorized", "Authentication required")
        }
        return if (securityHub.verifySessionToken(username, deviceHash, clean)) {
            null
        } else {
            err("401 Unauthorized", "Invalid session token")
        }
    }

    /** Optional token validation for public read-only routes (catalog). */
    private fun verifyOptionalToken(username: String, deviceHash: String, token: String): HttpResult? {
        if (token.trim().isEmpty()) return null
        return requireSessionToken(username, deviceHash, token)
    }

    private fun findCatalogItemLocked(catalog: JSONArray, itemId: Int): JSONObject? {
        for (i in 0 until catalog.length()) {
            val e = catalog.optJSONObject(i) ?: continue
            if (e.optInt("id", -1) == itemId) return e
        }
        return null
    }

    private fun findTradeIndexLocked(trades: JSONArray, tradeId: String): Int {
        for (i in 0 until trades.length()) {
            if (trades.optJSONObject(i)?.optString("trade_id") == tradeId) return i
        }
        return -1
    }

    private fun clampQtyMult(raw: Int): Int? {
        if (raw <= 0) return null
        val capped = raw.coerceAtMost(64)
        return when {
            capped >= 64 -> 64
            capped >= 32 -> 32
            capped >= 16 -> 16
            capped >= 8 -> 8
            else -> 1
        }
    }

    private data class GiveOutcome(val delivered: Int, val error: String, val pending: Boolean)

    private fun giveInChunks(player: String, itemKey: String, totalQty: Int): GiveOutcome {
        var remaining = totalQty
        var delivered = 0
        while (remaining > 0) {
            val chunk = minOf(remaining, 64)
            val res = try {
                onGive(player, itemKey, chunk)
            } catch (t: Throwable) {
                // Unknown outcome: treat as pending, never as a definitive refund.
                return GiveOutcome(delivered, t.message ?: "Give failed", true)
            }
            if (!res.optBoolean("ok", false)) {
                val pending = res.optBoolean("pending", false)
                return GiveOutcome(delivered, res.optString("error", "Give failed"), pending)
            }
            delivered += chunk
            remaining -= chunk
        }
        return GiveOutcome(delivered, "", false)
    }

    private fun takeInChunks(player: String, itemKey: String, totalQty: Int): Pair<Int, String> {
        var remaining = totalQty
        var taken = 0
        while (remaining > 0) {
            val chunk = minOf(remaining, 64)
            val res = try {
                onTake(player, itemKey, chunk)
            } catch (t: Throwable) {
                return taken to (t.message ?: "Take failed")
            }
            val removed = res.optInt("removed", 0)
            if (!res.optBoolean("ok", false) || removed < chunk) {
                if (removed > 0) taken += removed
                return taken to res.optString("error", "Not enough items in inventory")
            }
            taken += removed
            remaining -= chunk
        }
        return taken to ""
    }

    /**
     * Dispatches `/api/economy/` requests for both public `:7777` TCP and LAN `:8088`.
     */
    fun handlePublicRequest(
        method: String,
        path: String,
        query: String,
        body: String,
        headers: Map<String, String> = emptyMap()
    ): HttpResult? {
        return try {
            when ("$method $path") {
                "GET /api/economy/catalog" -> {
                    val tok = extractSessionToken(headers, null, query)
                    if (tok.isNotEmpty()) {
                        val u = queryParam(query, "username").ifEmpty { queryParam(query, "player") }
                        verifyOptionalToken(u, extractDeviceHash(null, query), tok)?.let { return it }
                    }
                    handleCatalog(queryParam(query, "category"), queryParam(query, "q").ifEmpty { queryParam(query, "query") })
                }
                "POST /api/economy/balance" -> {
                    val b = parseJson(body)
                    val u = b.optString("username", "").ifEmpty { b.optString("player", "") }.trim()
                    requireSessionToken(u, extractDeviceHash(b, query), extractSessionToken(headers, b, query))?.let { return it }
                    handleBalance(u)
                }
                "POST /api/economy/buy" -> {
                    val b = parseJson(body)
                    val u = b.optString("username", "").ifEmpty { b.optString("player", "") }.trim()
                    requireSessionToken(u, extractDeviceHash(b, query), extractSessionToken(headers, b, query))?.let { return it }
                    handleBuy(b)
                }
                "POST /api/economy/sell" -> {
                    val b = parseJson(body)
                    val u = b.optString("username", "").ifEmpty { b.optString("player", "") }.trim()
                    requireSessionToken(u, extractDeviceHash(b, query), extractSessionToken(headers, b, query))?.let { return it }
                    handleSell(b)
                }
                "POST /api/economy/sell-hand" -> {
                    val b = parseJson(body)
                    val u = b.optString("username", "").ifEmpty { b.optString("player", "") }.trim()
                    requireSessionToken(u, extractDeviceHash(b, query), extractSessionToken(headers, b, query))?.let { return it }
                    handleSellHand(b)
                }
                "POST /api/economy/pay" -> {
                    val b = parseJson(body)
                    val from = b.optString("from", "").ifEmpty { b.optString("sender", "") }.ifEmpty { b.optString("player", "") }.trim()
                    requireSessionToken(from, extractDeviceHash(b, query), extractSessionToken(headers, b, query))?.let { return it }
                    handlePay(b)
                }
                "GET /api/economy/online" -> handleOnlinePlayers()
                "POST /api/economy/trade/send" -> {
                    val b = parseJson(body)
                    val seller = b.optString("seller", "").trim()
                    requireSessionToken(seller, extractDeviceHash(b, query), extractSessionToken(headers, b, query))?.let { return it }
                    handleTradeSend(b)
                }
                "GET /api/economy/trade/inbox" -> {
                    val u = queryParam(query, "username").ifEmpty { queryParam(query, "player") }.trim()
                    requireSessionToken(u, extractDeviceHash(null, query), extractSessionToken(headers, null, query))?.let { return it }
                    handleTradeInbox(u)
                }
                "POST /api/economy/trade/respond" -> {
                    val b = parseJson(body)
                    val u = b.optString("username", "").ifEmpty { b.optString("player", "") }.trim()
                    requireSessionToken(u, extractDeviceHash(b, query), extractSessionToken(headers, b, query))?.let { return it }
                    handleTradeRespond(b)
                }
                else -> null
            }
        } catch (t: Throwable) {
            bad(t.message ?: "Bad request")
        }
    }

    fun handleCatalog(category: String = "", query: String = ""): HttpResult {
        val catFilter = category.trim()
        val qFilter = query.trim().lowercase()
        synchronized(sharedLock) {
            val catalog = readCatalogLocked()
            val categories = linkedSetOf<String>()
            val matched = mutableListOf<JSONObject>()
            for (i in 0 until catalog.length()) {
                val e = catalog.optJSONObject(i) ?: continue
                if (!e.optBoolean("enabled", true)) continue
                val cat = e.optString("category", "Blocks")
                val packQty = e.optInt("qty", 1).coerceAtLeast(1)
                val rawBuy = e.optLong("price", 0L)
                val rawSell = e.optLong("sell_price", 0L)
                val unitBuy = if (rawBuy > 0L) (rawBuy.toDouble() / packQty.toDouble()).roundToLong().coerceAtLeast(1L) else 0L
                val unitSell = if (rawSell > 0L) (rawSell.toDouble() / packQty.toDouble()).roundToLong().coerceAtLeast(1L) else 0L
                categories.add(cat)
                if (catFilter.isNotEmpty() && !cat.equals(catFilter, ignoreCase = true) && !catFilter.equals("all", ignoreCase = true)) {
                    continue
                }
                if (qFilter.isNotEmpty()) {
                    val hit = e.optString("name", "").lowercase().contains(qFilter) ||
                        e.optString("item_key", "").lowercase().contains(qFilter) ||
                        cat.lowercase().contains(qFilter)
                    if (!hit) continue
                }
                matched.add(
                    JSONObject()
                        .put("id", e.optInt("id", 0))
                        .put("item_key", e.optString("item_key", ""))
                        .put("name", e.optString("name", ""))
                        .put("category", cat)
                        .put("qty", packQty)
                        .put("price", rawBuy)
                        .put("sell_price", rawSell)
                        .put("unit_buy", unitBuy)
                        .put("unit_sell", unitSell)
                        .put("enabled", true)
                )
            }
            val catOrder = categories.toList().withIndex().associate { it.value to it.index }
            matched.sortWith(
                compareBy<JSONObject> { catOrder[it.optString("category", "Misc")] ?: Int.MAX_VALUE }
                    .thenBy { it.optLong("price", 0L) }
                    .thenBy { it.optInt("id", 0) }
            )
            val items = JSONArray()
            for (entry in matched) items.put(entry)
            return ok(
                JSONObject()
                    .put("ok", true)
                    .put("count", items.length())
                    .put("categories", JSONArray(categories.toList()))
                    .put("items", items)
            )
        }
    }

    fun handleBalance(username: String): HttpResult {
        val clean = username.trim()
        if (!PLAYER_REGEX.matches(clean)) return bad("Invalid username")
        val bal = synchronized(sharedLock) {
            readBalancesLocked().optLong(clean.lowercase(), 0L)
        }
        return ok(
            JSONObject()
                .put("ok", true)
                .put("username", clean)
                .put("balance", bal)
        )
    }

    fun handleBuy(body: JSONObject): HttpResult {
        val username = body.optString("username", "").ifEmpty { body.optString("player", "") }.trim()
        if (!PLAYER_REGEX.matches(username)) return bad("Invalid username")
        val itemId = body.optInt("item_id", -1)
        if (itemId <= 0) return bad("Invalid item_id")
        val rawQty = when {
            body.has("qty") -> body.optInt("qty", 1)
            body.has("qty_mult") -> body.optInt("qty_mult", 1)
            else -> 1
        }
        val mult = if (body.has("qty")) {
            if (rawQty !in 1..2304) return bad("qty must be between 1 and 2304")
            rawQty
        } else {
            clampQtyMult(rawQty) ?: return bad("qty_mult must be 1, 8, 16, 32 or 64")
        }

        val userKey = username.lowercase()
        val itemKey: String
        val itemName: String
        val unitQty: Int
        val unitPrice: Long
        val totalQty: Int
        val totalCost: Long
        val balAfterDeduct: Long

        synchronized(sharedLock) {
            acquireFileLock("shop_balances.json").use {
                val catalog = readCatalogLocked()
                val item = findCatalogItemLocked(catalog, itemId)
                    ?: return err("404 Not Found", "Item not found")
                if (!item.optBoolean("enabled", true)) return bad("Item is currently disabled")
                itemKey = item.optString("item_key", "").trim().lowercase()
                if (!ITEM_KEY_REGEX.matches(itemKey)) return bad("Invalid catalog item_key")
                itemName = item.optString("name", itemKey)
                unitQty = item.optInt("qty", 1).coerceAtLeast(1)
                unitPrice = item.optLong("price", -1L)
                if (unitPrice <= 0L) return bad("This item is sell-only")
                if (unitPrice > Long.MAX_VALUE / mult) return bad("Item price overflow")
                totalQty = unitQty * mult
                totalCost = unitPrice * mult

                // Re-read balances inside the file lock so another process never loses updates.
                val balances = readBalancesLocked()
                val cur = balances.optLong(userKey, 0L)
                if (cur < totalCost) return bad("Insufficient balance (have $cur, need $totalCost)")
                balAfterDeduct = cur - totalCost
                balances.put(userKey, balAfterDeduct)
                saveBalancesLocked(balances)
            }
        }

        val give = giveInChunks(username, itemKey, totalQty)
        val delivered = give.delivered
        val giveErr = give.error
        if (delivered < totalQty) {
            if (give.pending) {
                // Ambiguous delivery (timeout / unconfirmed). Never auto-refund: the items
                // may have been given. Keep the coins deducted and quarantine for review.
                var pendingBal = balAfterDeduct
                synchronized(sharedLock) {
                    acquireFileLock("shop_balances.json").use {
                        pendingBal = readBalancesLocked().optLong(userKey, balAfterDeduct)
                    }
                    appendAuditLocked(
                        JSONObject()
                            .put("ts", System.currentTimeMillis() / 1000L)
                            .put("action", "buy_pending")
                            .put("player", username)
                            .put("item_id", itemId)
                            .put("item_key", itemKey)
                            .put("qty_requested", totalQty)
                            .put("qty_delivered", delivered)
                            .put("cost", totalCost)
                            .put("balance_after", pendingBal)
                            .put("error", giveErr)
                    )
                    appendPendingLocked(
                        JSONObject()
                            .put("ts", System.currentTimeMillis() / 1000L)
                            .put("type", "buy_pending")
                            .put("player", username)
                            .put("item_id", itemId)
                            .put("item_key", itemKey)
                            .put("qty_requested", totalQty)
                            .put("qty_delivered", delivered)
                            .put("cost", totalCost)
                            .put("balance_after", pendingBal)
                            .put("error", giveErr)
                    )
                }
                return HttpResult(
                    "202 Accepted",
                    JSONObject()
                        .put("ok", false)
                        .put("pending", true)
                        .put("username", username)
                        .put("item_id", itemId)
                        .put("item_key", itemKey)
                        .put("qty_requested", totalQty)
                        .put("qty_delivered", delivered)
                        .put("cost", totalCost)
                        .put("balance", pendingBal)
                        .put("error", "Delivery unconfirmed (${giveErr.ifBlank { "timeout" }}); coins held pending verification")
                        .toString()
                )
            }
            val undelivered = totalQty - delivered
            val refund = if (delivered == 0) totalCost else ((totalCost.toDouble() * undelivered) / totalQty).roundToLong()
            var finalBal = balAfterDeduct
            synchronized(sharedLock) {
                acquireFileLock("shop_balances.json").use {
                    val balances = readBalancesLocked()
                    finalBal = balances.optLong(userKey, 0L) + refund
                    balances.put(userKey, finalBal)
                    saveBalancesLocked(balances)
                }
                appendAuditLocked(
                    JSONObject()
                        .put("ts", System.currentTimeMillis() / 1000L)
                        .put("action", "buy_refund")
                        .put("player", username)
                        .put("item_id", itemId)
                        .put("item_key", itemKey)
                        .put("qty_requested", totalQty)
                        .put("qty_delivered", delivered)
                        .put("refund", refund)
                        .put("balance_after", finalBal)
                        .put("error", giveErr)
                )
            }
            return bad("Delivery failed ($giveErr); refunded $refund coins")
        }

        val balAfterComplete: Long
        synchronized(sharedLock) {
            balAfterComplete = readBalancesLocked().optLong(userKey, balAfterDeduct)
            appendAuditLocked(
                JSONObject()
                    .put("ts", System.currentTimeMillis() / 1000L)
                    .put("action", "buy")
                    .put("player", username)
                    .put("item_id", itemId)
                    .put("item_key", itemKey)
                    .put("qty_mult", mult)
                    .put("qty", totalQty)
                    .put("cost", totalCost)
                    .put("balance_after", balAfterComplete)
            )
        }
        return ok(
            JSONObject()
                .put("ok", true)
                .put("username", username)
                .put("item_id", itemId)
                .put("item_key", itemKey)
                .put("name", itemName)
                .put("qty_mult", mult)
                .put("qty", totalQty)
                .put("cost", totalCost)
                .put("balance", balAfterComplete)
                .put("message", "Bought ${totalQty}× $itemName (-${totalCost}c)")
        )
    }

    fun handleSell(body: JSONObject): HttpResult {
        val username = body.optString("username", "").ifEmpty { body.optString("player", "") }.trim()
        if (!PLAYER_REGEX.matches(username)) return bad("Invalid username")
        val itemId = body.optInt("item_id", -1)
        if (itemId <= 0) return bad("Invalid item_id")
        val qty = body.optInt("qty", 1)
        if (qty !in 1..2304) return bad("qty must be between 1 and 2304")

        val itemKey: String
        val itemName: String
        val packQty: Int
        val sellPrice: Long
        synchronized(sharedLock) {
            val catalog = readCatalogLocked()
            val item = findCatalogItemLocked(catalog, itemId)
                ?: return err("404 Not Found", "Item not found")
            if (!item.optBoolean("enabled", true)) return bad("Item is currently disabled")
            sellPrice = item.optLong("sell_price", 0L)
            if (sellPrice <= 0L) return bad("This item cannot be sold")
            itemKey = item.optString("item_key", "").trim().lowercase()
            if (!ITEM_KEY_REGEX.matches(itemKey)) return bad("Invalid catalog item_key")
            itemName = item.optString("name", itemKey)
            packQty = item.optInt("qty", 1).coerceAtLeast(1)
            if (sellPrice > Long.MAX_VALUE / qty) return bad("Payout overflow")
        }

        val totalItems = packQty * qty
        val payout = sellPrice * qty

        // Take items FIRST, credit coins ONLY on verified full removal.
        val (taken, takeErr) = takeInChunks(username, itemKey, totalItems)
        if (taken < totalItems) {
            if (taken > 0) {
                val giveBack = giveInChunks(username, itemKey, taken)
                val returned = giveBack.delivered
                val retErr = giveBack.error
                if (returned < taken) {
                    Log.e("FreedomEconomy", "Sell rollback incomplete for $username ($itemKey): returned=$returned/$taken err=$retErr")
                    synchronized(sharedLock) {
                        appendAuditLocked(
                            JSONObject()
                                .put("ts", System.currentTimeMillis() / 1000L)
                                .put("action", "sell_rollback_failed")
                                .put("player", username)
                                .put("item_id", itemId)
                                .put("item_key", itemKey)
                                .put("qty_taken", taken)
                                .put("qty_returned", returned)
                                .put("error", retErr)
                        )
                    }
                }
            }
            return bad(takeErr.ifBlank { "Not enough items in inventory (need $totalItems)" })
        }

        val userKey = username.lowercase()
        var newBal: Long = 0L
        synchronized(sharedLock) {
            acquireFileLock("shop_balances.json").use {
                val balances = readBalancesLocked()
                val curBal = balances.optLong(userKey, 0L)
                newBal = if (curBal > Long.MAX_VALUE - payout) Long.MAX_VALUE else curBal + payout
                balances.put(userKey, newBal)
                saveBalancesLocked(balances)
            }
            appendAuditLocked(
                JSONObject()
                    .put("ts", System.currentTimeMillis() / 1000L)
                    .put("action", "sell")
                    .put("player", username)
                    .put("item_id", itemId)
                    .put("item_key", itemKey)
                    .put("packs", qty)
                    .put("qty", totalItems)
                    .put("payout", payout)
                    .put("balance_after", newBal)
            )
        }
        return ok(
            JSONObject()
                .put("ok", true)
                .put("username", username)
                .put("item_id", itemId)
                .put("item_key", itemKey)
                .put("name", itemName)
                .put("qty", totalItems)
                .put("payout", payout)
                .put("balance", newBal)
                .put("message", "Sold ${totalItems}× $itemName (+${payout}c)")
        )
    }

    /**
     * Sells a player's currently held stack by `item_key` (server-authoritatively
     * verified against `shop_catalog.json` and removed from live inventory first).
     */
    fun handleSellHand(body: JSONObject): HttpResult {
        val username = body.optString("username", "").ifEmpty { body.optString("player", "") }.trim()
        if (!PLAYER_REGEX.matches(username)) return bad("Invalid username")
        val itemKey = body.optString("item_key", "").trim().lowercase()
            .removePrefix("minecraft:")
        if (!ITEM_KEY_REGEX.matches(itemKey)) return bad("Invalid item_key")
        val qty = body.optInt("qty", 1)
        if (qty !in 1..64) return bad("qty must be between 1 and 64")

        val itemId: Int
        val itemName: String
        val sellPrice: Long
        val packQty: Int
        synchronized(sharedLock) {
            val catalog = readCatalogLocked()
            var found: JSONObject? = null
            for (i in 0 until catalog.length()) {
                val e = catalog.optJSONObject(i) ?: continue
                if (!e.optBoolean("enabled", true)) continue
                if (e.optString("item_key", "").trim().lowercase() == itemKey && e.optLong("sell_price", 0L) > 0L) {
                    found = e
                    break
                }
            }
            if (found == null) return bad("'$itemKey' is not sellable in the shop")
            itemId = found.optInt("id", 0)
            itemName = found.optString("name", itemKey)
            packQty = found.optInt("qty", 1).coerceAtLeast(1)
            sellPrice = found.optLong("sell_price", 0L)
            if (sellPrice <= 0L) return bad("This item cannot be sold")
        }

        // Floor payout: never round up fractional coins (prevents coin minting).
        val minPayout = computeSellHandPayout(sellPrice, packQty, qty)
        if (minPayout <= 0L) {
            return bad("Quantity too small to sell for 1 coin (sell more at once)")
        }

        val (taken, takeErr) = takeInChunks(username, itemKey, qty)
        if (taken <= 0) {
            return bad(takeErr.ifBlank { "Hold a sellable item in your main hand" })
        }
        val payout = computeSellHandPayout(sellPrice, packQty, taken)
        if (payout <= 0L) {
            // Return items if partial take cannot yield even 1 coin.
            giveInChunks(username, itemKey, taken)
            return bad("Quantity too small to sell for 1 coin (sell more at once)")
        }
        val userKey = username.lowercase()
        var newBal: Long = 0L
        synchronized(sharedLock) {
            acquireFileLock("shop_balances.json").use {
                val balances = readBalancesLocked()
                val curBal = balances.optLong(userKey, 0L)
                newBal = if (curBal > Long.MAX_VALUE - payout) Long.MAX_VALUE else curBal + payout
                balances.put(userKey, newBal)
                saveBalancesLocked(balances)
            }
            appendAuditLocked(
                JSONObject()
                    .put("ts", System.currentTimeMillis() / 1000L)
                    .put("action", "sell_hand")
                    .put("player", username)
                    .put("item_id", itemId)
                    .put("item_key", itemKey)
                    .put("qty", taken)
                    .put("payout", payout)
                    .put("balance_after", newBal)
            )
        }
        return ok(
            JSONObject()
                .put("ok", true)
                .put("username", username)
                .put("item_id", itemId)
                .put("item_key", itemKey)
                .put("name", itemName)
                .put("qty", taken)
                .put("payout", payout)
                .put("balance", newBal)
                .put("message", "Sold ${taken}× $itemName (+${payout}c)")
        )
    }

    fun handlePay(body: JSONObject): HttpResult {
        val from = body.optString("from", "")
            .ifEmpty { body.optString("sender", "") }
            .ifEmpty { body.optString("player", "") }
            .trim()
        val to = body.optString("to", "")
            .ifEmpty { body.optString("recipient", "") }
            .trim()
        val amount = body.optLong("amount", -1L)

        if (!PLAYER_REGEX.matches(from)) return bad("Invalid sender username")
        if (!PLAYER_REGEX.matches(to)) return bad("Invalid recipient username")
        if (from.equals(to, ignoreCase = true)) return bad("Cannot pay yourself")
        if (amount <= 0L || amount > MAX_TRANSFER_AMOUNT) return bad("Amount must be between 1 and $MAX_TRANSFER_AMOUNT")

        val fromKey = from.lowercase()
        val toKey = to.lowercase()
        var fromAfter: Long = 0L
        var toAfter: Long = 0L
        val nowSec = System.currentTimeMillis() / 1000L

        synchronized(sharedLock) {
            acquireFileLock("shop_balances.json").use {
                val balances = readBalancesLocked()
                val fromBal = balances.optLong(fromKey, 0L)
                if (fromBal < amount) return bad("Insufficient balance (have $fromBal, need $amount)")
                val toBal = balances.optLong(toKey, 0L)
                if (toBal > Long.MAX_VALUE - amount) return bad("Recipient balance limit exceeded")
                fromAfter = fromBal - amount
                toAfter = toBal + amount
                balances.put(fromKey, fromAfter).put(toKey, toAfter)
                saveBalancesLocked(balances)
            }
            appendAuditLocked(
                JSONObject()
                    .put("ts", nowSec)
                    .put("action", "pay_out")
                    .put("player", from)
                    .put("to", to)
                    .put("amount", amount)
                    .put("balance_after", fromAfter)
            )
            appendAuditLocked(
                JSONObject()
                    .put("ts", nowSec)
                    .put("action", "pay_in")
                    .put("player", to)
                    .put("from", from)
                    .put("amount", amount)
                    .put("balance_after", toAfter)
            )
        }
        return ok(
            JSONObject()
                .put("ok", true)
                .put("from", from)
                .put("to", to)
                .put("amount", amount)
                .put("balance", fromAfter)
                .put("to_balance", toAfter)
        )
    }

    fun handleOnlinePlayers(): HttpResult {
        val merged = linkedMapOf<String, JSONObject>()

        val liveList = try { onOnlinePlayers() } catch (_: Exception) { emptyList() }
        for (p in liveList) {
            val name = p.optString("username", p.optString("name", "")).trim()
            if (name.isEmpty()) continue
            merged[name.lowercase()] = JSONObject()
                .put("username", name)
                .put("team", p.optString("team", ""))
                .put("ping_ms", p.optInt("ping_ms", 0))
                .put("dimension", p.optString("dimension", "overworld"))
                .put("online", p.optBoolean("online", true))
        }

        val secOnline = try { securityHub.getOnlineUsersSnapshot() } catch (_: Exception) { JSONArray() }
        for (i in 0 until secOnline.length()) {
            val u = secOnline.optJSONObject(i) ?: continue
            val name = u.optString("username", "").trim()
            if (name.isEmpty()) continue
            val key = name.lowercase()
            val existing = merged[key]
            if (existing == null) {
                merged[key] = JSONObject()
                    .put("username", name)
                    .put("team", u.optString("team", ""))
                    .put("ping_ms", u.optInt("ping_ms", 0))
                    .put("dimension", u.optString("dimension", "overworld"))
                    .put("online", true)
            } else {
                if (existing.optString("team").isEmpty() && u.optString("team").isNotEmpty()) {
                    existing.put("team", u.optString("team"))
                }
                if (existing.optInt("ping_ms", 0) == 0 && u.optInt("ping_ms", 0) > 0) {
                    existing.put("ping_ms", u.optInt("ping_ms"))
                }
                existing.put("online", true)
            }
        }

        val players = JSONArray()
        for (entry in merged.values) players.put(entry)
        return ok(
            JSONObject()
                .put("ok", true)
                .put("count", players.length())
                .put("players", players)
        )
    }

    fun handleTradeSend(body: JSONObject): HttpResult {
        val seller = body.optString("seller", "").trim()
        val buyer = body.optString("buyer", "").trim()
        val price = body.optLong("price", -1L)
        if (!PLAYER_REGEX.matches(seller)) return bad("Invalid seller username")
        if (!PLAYER_REGEX.matches(buyer)) return bad("Invalid buyer username")
        if (seller.equals(buyer, ignoreCase = true)) return bad("Cannot trade with yourself")
        if (price < 0L || price > MAX_TRANSFER_AMOUNT) return bad("price must be between 0 and $MAX_TRANSFER_AMOUNT")

        val rawItems = body.optJSONArray("items") ?: return bad("Missing items array")
        if (rawItems.length() == 0) return bad("Trade must include at least 1 item")
        if (rawItems.length() > MAX_TRADE_ITEMS) return bad("Trade cannot exceed $MAX_TRADE_ITEMS item stacks")

        val cleanItems = JSONArray()
        for (i in 0 until rawItems.length()) {
            val itObj = rawItems.optJSONObject(i) ?: return bad("Invalid item entry at index $i")
            val key = itObj.optString("item_key", "").trim().lowercase()
            if (!ITEM_KEY_REGEX.matches(key)) return bad("Invalid item_key at index $i")
            val qty = itObj.optInt("qty", 0)
            if (qty !in 1..64) return bad("Item qty must be 1..64 at index $i")
            val name = itObj.optString("name", "").trim().ifBlank { key }
            cleanItems.put(
                JSONObject()
                    .put("item_key", key)
                    .put("name", name)
                    .put("qty", qty)
            )
        }

        val nowSec = System.currentTimeMillis() / 1000L
        val tradeId = "trd_" + UUID.randomUUID().toString().replace("-", "").take(12)
        val trade = JSONObject()
            .put("trade_id", tradeId)
            .put("seller", seller)
            .put("buyer", buyer)
            .put("items", cleanItems)
            .put("price", price)
            .put("status", STATUS_PENDING)
            .put("round", 0)
            .put("max_rounds", MAX_COUNTER_ROUNDS)
            .put("turn_user", buyer)
            .put("created_at", nowSec)
            .put("updated_at", nowSec)
            .put("expires_at", nowSec + TRADE_TTL_SECS)

        synchronized(sharedLock) {
            val (trades, _) = purgeExpiredTradesLocked(readTradesLocked(), nowSec)
            trades.put(trade)
            saveTradesLocked(trades)
            appendAuditLocked(
                JSONObject()
                    .put("ts", nowSec)
                    .put("action", "trade_send")
                    .put("trade_id", tradeId)
                    .put("seller", seller)
                    .put("buyer", buyer)
                    .put("price", price)
                    .put("items", cleanItems)
            )
        }
        return ok(
            JSONObject()
                .put("ok", true)
                .put("trade", trade)
                .put("message", "Trade request sent to $buyer!")
        )
    }

    fun handleTradeInbox(username: String): HttpResult {
        val clean = username.trim()
        if (!PLAYER_REGEX.matches(clean)) return bad("Invalid username")
        val nowSec = System.currentTimeMillis() / 1000L
        val incoming = JSONArray()
        val outgoing = JSONArray()

        synchronized(sharedLock) {
            val (trades, changed) = purgeExpiredTradesLocked(readTradesLocked(), nowSec)
            if (changed) saveTradesLocked(trades)
            for (i in 0 until trades.length()) {
                val t = trades.optJSONObject(i) ?: continue
                if (t.optString("status") != STATUS_PENDING) continue
                val buyer = t.optString("buyer")
                val seller = t.optString("seller")
                val turnUser = t.optString("turn_user")
                // Show a trade in `incoming` (actionable) whenever it is THIS
                // player's turn (fixes seller counter-offer deadlock).
                val myTurn = turnUser.equals(clean, ignoreCase = true) ||
                    (turnUser.isEmpty() && buyer.equals(clean, ignoreCase = true))
                if (myTurn) {
                    incoming.put(JSONObject(t.toString()))
                } else if (buyer.equals(clean, ignoreCase = true) || seller.equals(clean, ignoreCase = true)) {
                    outgoing.put(JSONObject(t.toString()))
                }
            }
        }
        return ok(
            JSONObject()
                .put("ok", true)
                .put("username", clean)
                .put("incoming", incoming)
                .put("outgoing", outgoing)
        )
    }

    fun handleTradeRespond(body: JSONObject): HttpResult {
        val tradeId = body.optString("trade_id", "").trim()
        val action = body.optString("action", "").trim().lowercase()
        val username = body.optString("username", "").ifEmpty { body.optString("player", "") }.trim()
        if (tradeId.isEmpty()) return bad("Missing trade_id")
        if (!PLAYER_REGEX.matches(username)) return bad("Invalid username")
        if (action !in setOf("accept", "decline", "counter")) {
            return bad("action must be accept, decline or counter")
        }

        val nowSec = System.currentTimeMillis() / 1000L

        if (action == "decline" || action == "counter") {
            synchronized(sharedLock) {
                val (trades, changed) = purgeExpiredTradesLocked(readTradesLocked(), nowSec)
                val idx = findTradeIndexLocked(trades, tradeId)
                if (idx < 0) {
                    if (changed) saveTradesLocked(trades)
                    return err("404 Not Found", "Trade not found")
                }
                val trade = trades.getJSONObject(idx)
                val status = trade.optString("status")
                if (status != STATUS_PENDING) {
                    if (changed) saveTradesLocked(trades)
                    return bad("Trade is no longer pending ($status)")
                }
                val seller = trade.optString("seller")
                val buyer = trade.optString("buyer")
                val isParticipant = username.equals(seller, ignoreCase = true) || username.equals(buyer, ignoreCase = true)
                if (!isParticipant) return err("403 Forbidden", "Not a participant in this trade")

                if (action == "decline") {
                    trade.put("status", STATUS_DECLINED)
                    trade.put("declined_by", username)
                    trade.put("updated_at", nowSec)
                    saveTradesLocked(trades)
                    appendAuditLocked(
                        JSONObject()
                            .put("ts", nowSec)
                            .put("action", "trade_decline")
                            .put("trade_id", tradeId)
                            .put("by", username)
                    )
                    return ok(
                        JSONObject()
                            .put("ok", true)
                            .put("trade", trade)
                            .put("message", "Trade declined.")
                    )
                }

                // Counter-offer
                val turnUser = trade.optString("turn_user")
                if (!username.equals(turnUser, ignoreCase = true)) {
                    return bad("It is not your turn to counter")
                }
                val round = trade.optInt("round", 0)
                if (round >= MAX_COUNTER_ROUNDS) {
                    return bad("Maximum counter-offer rounds ($MAX_COUNTER_ROUNDS) reached")
                }
                val counterPrice = body.optLong("counter_price", -1L)
                if (counterPrice < 0L || counterPrice > MAX_TRANSFER_AMOUNT) {
                    return bad("counter_price must be between 0 and $MAX_TRANSFER_AMOUNT")
                }
                val nextTurn = if (turnUser.equals(buyer, ignoreCase = true)) seller else buyer
                trade.put("round", round + 1)
                trade.put("price", counterPrice)
                trade.put("turn_user", nextTurn)
                trade.put("updated_at", nowSec)
                trade.put("expires_at", nowSec + TRADE_TTL_SECS)
                saveTradesLocked(trades)
                appendAuditLocked(
                    JSONObject()
                        .put("ts", nowSec)
                        .put("action", "trade_counter")
                        .put("trade_id", tradeId)
                        .put("by", username)
                        .put("round", round + 1)
                        .put("price", counterPrice)
                )
                return ok(
                    JSONObject()
                        .put("ok", true)
                        .put("trade", trade)
                        .put("message", "Counter-offer sent: ${counterPrice}c!")
                )
            }
        }

        // ACCEPT — atomic locked swap (take seller items FIRST -> move coins -> give buyer items, full rollback on any failure)
        synchronized(tradeExecLock) {
            val seller: String
            val buyer: String
            val price: Long
            val items = mutableListOf<TradeItem>()

            synchronized(sharedLock) {
                val (trades, changed) = purgeExpiredTradesLocked(readTradesLocked(), nowSec)
                val idx = findTradeIndexLocked(trades, tradeId)
                if (idx < 0) {
                    if (changed) saveTradesLocked(trades)
                    return err("404 Not Found", "Trade not found")
                }
                val trade = trades.getJSONObject(idx)
                val status = trade.optString("status")
                if (status != STATUS_PENDING) {
                    if (changed) saveTradesLocked(trades)
                    return bad("Trade is no longer pending ($status)")
                }
                seller = trade.optString("seller")
                buyer = trade.optString("buyer")
                val turnUser = trade.optString("turn_user")
                if (!username.equals(seller, ignoreCase = true) && !username.equals(buyer, ignoreCase = true)) {
                    return err("403 Forbidden", "Not a participant in this trade")
                }
                if (!username.equals(turnUser, ignoreCase = true)) {
                    return bad("It is not your turn to accept")
                }
                price = trade.optLong("price", 0L)
                val balances = readBalancesLocked()
                val buyerBal = balances.optLong(buyer.lowercase(), 0L)
                if (buyerBal < price) {
                    return bad("Buyer has insufficient balance (have $buyerBal, need $price)")
                }
                val rawItems = trade.optJSONArray("items") ?: JSONArray()
                for (i in 0 until rawItems.length()) {
                    val o = rawItems.optJSONObject(i) ?: continue
                    items.add(
                        TradeItem(
                            itemKey = o.optString("item_key"),
                            name = o.optString("name", o.optString("item_key")),
                            qty = o.optInt("qty", 1)
                        )
                    )
                }
                if (items.isEmpty()) return bad("Trade has no items")
                trade.put("status", STATUS_EXECUTING)
                trade.put("updated_at", nowSec)
                saveTradesLocked(trades)
            }

            // Step 1: take EVERY item from seller first.
            val takenFromSeller = mutableListOf<TradeItem>()
            for (it in items) {
                val (removed, takeErr) = takeInChunks(seller, it.itemKey, it.qty)
                if (removed < it.qty) {
                    if (removed > 0) takenFromSeller.add(it.copy(qty = removed))
                    rollbackGiveToSeller(tradeId, seller, takenFromSeller, "take_seller_failed")
                    markTradeFailedLocked(tradeId, "Seller missing ${it.qty}x ${it.itemKey}: $takeErr")
                    return bad("Seller does not have ${it.qty}x ${it.name} in inventory")
                }
                takenFromSeller.add(it)
            }

            // Step 2: atomically deduct buyer balance & credit seller balance.
            val buyerKey = buyer.lowercase()
            val sellerKey = seller.lowercase()
            var coinsMoved = false
            var coinFailReason = "Buyer balance dropped below $price before swap"
            synchronized(sharedLock) {
                acquireFileLock("shop_balances.json").use {
                    val balances = readBalancesLocked()
                    val curBuyer = balances.optLong(buyerKey, 0L)
                    val curSeller = balances.optLong(sellerKey, 0L)
                    when {
                        curBuyer < price -> coinsMoved = false
                        curSeller > Long.MAX_VALUE - price -> {
                            coinsMoved = false
                            coinFailReason = "Seller balance limit exceeded"
                        }
                        else -> {
                            balances.put(buyerKey, curBuyer - price).put(sellerKey, curSeller + price)
                            saveBalancesLocked(balances)
                            coinsMoved = true
                        }
                    }
                }
            }
            if (!coinsMoved) {
                rollbackGiveToSeller(tradeId, seller, takenFromSeller, "coin_move_failed")
                markTradeFailedLocked(tradeId, coinFailReason)
                return bad(coinFailReason)
            }

            // Step 3: give every item to buyer; roll back coins + items on ANY failure.
            val givenToBuyer = mutableListOf<TradeItem>()
            for (it in items) {
                val giveBuyer = giveInChunks(buyer, it.itemKey, it.qty)
                val delivered = giveBuyer.delivered
                val giveErr = giveBuyer.error
                if (delivered < it.qty) {
                    if (delivered > 0) givenToBuyer.add(it.copy(qty = delivered))
                    // Roll back coins.
                    synchronized(sharedLock) {
                        var refundedBuyer = 0L
                        var revertedSeller = 0L
                        acquireFileLock("shop_balances.json").use {
                            val balances = readBalancesLocked()
                            val curBuyer = balances.optLong(buyerKey, 0L)
                            refundedBuyer = if (curBuyer > Long.MAX_VALUE - price) Long.MAX_VALUE else curBuyer + price
                            revertedSeller = maxOf(0L, balances.optLong(sellerKey, 0L) - price)
                            balances.put(buyerKey, refundedBuyer)
                            balances.put(sellerKey, revertedSeller)
                            saveBalancesLocked(balances)
                        }
                        appendAuditLocked(
                            JSONObject()
                                .put("ts", System.currentTimeMillis() / 1000L)
                                .put("action", "trade_coin_rollback")
                                .put("trade_id", tradeId)
                                .put("buyer", buyer)
                                .put("seller", seller)
                                .put("price", price)
                                .put("buyer_balance_after", refundedBuyer)
                                .put("seller_balance_after", revertedSeller)
                        )
                    }
                    // Roll back any delivered buyer items & return seller items.
                    rollbackTakeFromBuyer(tradeId, buyer, givenToBuyer)
                    rollbackGiveToSeller(tradeId, seller, takenFromSeller, "give_buyer_failed")
                    markTradeFailedLocked(tradeId, "Give to buyer failed (${it.itemKey}): $giveErr")
                    return err("500 Internal Server Error", "Trade failed during delivery ($giveErr); coins & items rolled back")
                }
                givenToBuyer.add(it)
            }

            // Step 4: re-read authoritative balances, mark COMPLETED and write audit log.
            val completedTrade: JSONObject
            val buyerFinal: Long
            val sellerFinal: Long
            val doneSec = System.currentTimeMillis() / 1000L
            synchronized(sharedLock) {
                val freshBalances = readBalancesLocked()
                buyerFinal = freshBalances.optLong(buyerKey, 0L)
                sellerFinal = freshBalances.optLong(sellerKey, 0L)
                val trades = readTradesLocked()
                val idx = findTradeIndexLocked(trades, tradeId)
                completedTrade = if (idx >= 0) trades.getJSONObject(idx) else JSONObject().put("trade_id", tradeId)
                completedTrade.put("status", STATUS_COMPLETED)
                completedTrade.put("completed_at", doneSec)
                completedTrade.put("updated_at", doneSec)
                saveTradesLocked(trades)
                appendAuditLocked(
                    JSONObject()
                        .put("ts", doneSec)
                        .put("action", "trade_complete")
                        .put("trade_id", tradeId)
                        .put("seller", seller)
                        .put("buyer", buyer)
                        .put("price", price)
                        .put("items", completedTrade.optJSONArray("items") ?: JSONArray())
                        .put("buyer_balance_after", buyerFinal)
                        .put("seller_balance_after", sellerFinal)
                )
            }
            return ok(
                JSONObject()
                    .put("ok", true)
                    .put("trade", completedTrade)
                    .put("buyer_balance", buyerFinal)
                    .put("seller_balance", sellerFinal)
                    .put("balance", if (username.equals(buyer, ignoreCase = true)) buyerFinal else sellerFinal)
                    .put("message", "Trade completed! Items & coins swapped.")
            )
        }
    }

    private fun rollbackGiveToSeller(tradeId: String, seller: String, items: List<TradeItem>, stage: String) {
        for (back in items) {
            val giveBack = giveInChunks(seller, back.itemKey, back.qty)
            val returned = giveBack.delivered
            val retErr = giveBack.error
            if (returned < back.qty) {
                Log.e("FreedomEconomy", "Trade rollback give failed ($stage) trade=$tradeId seller=$seller ${back.itemKey} $returned/${back.qty}: $retErr")
                synchronized(sharedLock) {
                    appendAuditLocked(
                        JSONObject()
                            .put("ts", System.currentTimeMillis() / 1000L)
                            .put("action", "trade_rollback_failed")
                            .put("stage", stage)
                            .put("trade_id", tradeId)
                            .put("player", seller)
                            .put("item_key", back.itemKey)
                            .put("qty_expected", back.qty)
                            .put("qty_returned", returned)
                            .put("error", retErr)
                    )
                }
            }
        }
    }

    private fun rollbackTakeFromBuyer(tradeId: String, buyer: String, items: List<TradeItem>) {
        for (g in items) {
            val (removed, takeErr) = takeInChunks(buyer, g.itemKey, g.qty)
            if (removed < g.qty) {
                Log.e("FreedomEconomy", "Trade rollback take failed trade=$tradeId buyer=$buyer ${g.itemKey} $removed/${g.qty}: $takeErr")
                synchronized(sharedLock) {
                    appendAuditLocked(
                        JSONObject()
                            .put("ts", System.currentTimeMillis() / 1000L)
                            .put("action", "trade_rollback_failed")
                            .put("stage", "take_buyer")
                            .put("trade_id", tradeId)
                            .put("player", buyer)
                            .put("item_key", g.itemKey)
                            .put("qty_expected", g.qty)
                            .put("qty_removed", removed)
                            .put("error", takeErr)
                    )
                }
            }
        }
    }

    private fun markTradeFailedLocked(tradeId: String, reason: String) {
        val nowSec = System.currentTimeMillis() / 1000L
        synchronized(sharedLock) {
            val trades = readTradesLocked()
            val idx = findTradeIndexLocked(trades, tradeId)
            if (idx >= 0) {
                val t = trades.getJSONObject(idx)
                t.put("status", STATUS_FAILED)
                t.put("error", reason)
                t.put("updated_at", nowSec)
                saveTradesLocked(trades)
            }
            appendAuditLocked(
                JSONObject()
                    .put("ts", nowSec)
                    .put("action", "trade_failed")
                    .put("trade_id", tradeId)
                    .put("error", reason)
            )
        }
    }

    companion object {
        val ITEM_KEY_REGEX = Regex("^[a-z0-9_]+$")
        val PLAYER_REGEX = Regex("^[A-Za-z0-9_.]{1,32}$")
        const val TRADE_TTL_SECS = 90L
        const val TRADE_EXECUTING_TIMEOUT_SECS = 120L
        const val TRADE_HISTORY_TTL_SECS = 86_400L
        const val MAX_TRADES_STORED = 200
        const val MAX_TRADE_ITEMS = 16
        const val MAX_COUNTER_ROUNDS = 3
        const val MAX_TRANSFER_AMOUNT = 1_000_000_000L
        const val STATUS_PENDING = "PENDING"
        const val STATUS_EXECUTING = "EXECUTING"
        const val STATUS_COMPLETED = "COMPLETED"
        const val STATUS_DECLINED = "DECLINED"
        const val STATUS_EXPIRED = "EXPIRED"
        const val STATUS_FAILED = "FAILED"

        /** Routes that must present a valid session token (catalog and online stay public). */
        fun isEconomyAuthRequired(method: String, path: String): Boolean {
            val clean = path.trimEnd('/')
            if (clean == "/api/economy/catalog" || clean == "/api/economy/online") return false
            return clean.startsWith("/api/economy/")
        }

        /** Floor payout for sell-hand: fractional unit prices never round up. */
        fun computeSellHandPayout(sellPrice: Long, packQty: Int, qty: Int): Long {
            if (sellPrice <= 0L || packQty <= 0 || qty <= 0) return 0L
            val unitSell = sellPrice.toDouble() / packQty.toDouble()
            return kotlin.math.floor(unitSell * qty).toLong()
        }

        private data class SeedItem(
            val itemKey: String,
            val name: String,
            val category: String,
            val qty: Int,
            val price: Long
        )

        /**
         * Balanced 112-item default catalog (8 categories × 14 items).
         * Strictly sorted lowest -> highest price within each category.
         * `sell_price = Math.round(price * 0.35)` (between 33% and 40% of buy price).
         */
        fun defaultCatalogJson(): JSONArray {
            val seeds = listOf(
                // Blocks & Building (14)
                SeedItem("cobblestone", "Cobblestone", "Blocks & Building", 64, 20),
                SeedItem("netherrack", "Netherrack", "Blocks & Building", 64, 25),
                SeedItem("stone", "Stone", "Blocks & Building", 64, 40),
                SeedItem("stone_bricks", "Stone Bricks", "Blocks & Building", 64, 60),
                SeedItem("terracotta", "Terracotta", "Blocks & Building", 64, 80),
                SeedItem("glass", "Glass", "Blocks & Building", 64, 100),
                SeedItem("bricks", "Bricks", "Blocks & Building", 64, 120),
                SeedItem("magma_block", "Magma Block", "Blocks & Building", 32, 140),
                SeedItem("quartz_block", "Quartz Block", "Blocks & Building", 32, 180),
                SeedItem("glowstone", "Glowstone", "Blocks & Building", 16, 220),
                SeedItem("sea_lantern", "Sea Lantern", "Blocks & Building", 16, 280),
                SeedItem("obsidian", "Obsidian", "Blocks & Building", 16, 340),
                SeedItem("crying_obsidian", "Crying Obsidian", "Blocks & Building", 8, 420),
                SeedItem("gilded_blackstone", "Gilded Blackstone", "Blocks & Building", 8, 520),
                // Wood & Nature (14)
                SeedItem("bamboo", "Bamboo", "Wood & Nature", 64, 20),
                SeedItem("bone_meal", "Bone Meal", "Wood & Nature", 64, 40),
                SeedItem("oak_log", "Oak Log", "Wood & Nature", 32, 60),
                SeedItem("birch_log", "Birch Log", "Wood & Nature", 32, 65),
                SeedItem("spruce_log", "Spruce Log", "Wood & Nature", 32, 70),
                SeedItem("dark_oak_log", "Dark Oak Log", "Wood & Nature", 32, 80),
                SeedItem("cherry_log", "Cherry Log", "Wood & Nature", 32, 100),
                SeedItem("glow_berries", "Glow Berries", "Wood & Nature", 32, 110),
                SeedItem("moss_block", "Moss Block", "Wood & Nature", 32, 120),
                SeedItem("azalea", "Azalea", "Wood & Nature", 16, 140),
                SeedItem("honey_block", "Honey Block", "Wood & Nature", 8, 240),
                SeedItem("slime_block", "Slime Block", "Wood & Nature", 8, 280),
                SeedItem("wet_sponge", "Wet Sponge", "Wood & Nature", 4, 380),
                SeedItem("sponge", "Sponge", "Wood & Nature", 4, 460),
                // Food & Farming (14)
                SeedItem("wheat", "Wheat", "Food & Farming", 32, 20),
                SeedItem("sugar_cane", "Sugar Cane", "Food & Farming", 32, 30),
                SeedItem("cactus", "Cactus", "Food & Farming", 32, 40),
                SeedItem("carrot", "Carrot", "Food & Farming", 32, 45),
                SeedItem("potato", "Potato", "Food & Farming", 32, 50),
                SeedItem("bread", "Bread", "Food & Farming", 32, 60),
                SeedItem("cooked_chicken", "Cooked Chicken", "Food & Farming", 16, 70),
                SeedItem("cooked_salmon", "Cooked Salmon", "Food & Farming", 16, 80),
                SeedItem("pumpkin_pie", "Pumpkin Pie", "Food & Farming", 16, 90),
                SeedItem("cooked_porkchop", "Cooked Porkchop", "Food & Farming", 16, 100),
                SeedItem("cooked_beef", "Cooked Beef", "Food & Farming", 16, 120),
                SeedItem("golden_carrot", "Golden Carrot", "Food & Farming", 16, 200),
                SeedItem("golden_apple", "Golden Apple", "Food & Farming", 1, 260),
                SeedItem("enchanted_golden_apple", "Enchanted Golden Apple", "Food & Farming", 1, 2500),
                // Minerals & Ores (14)
                SeedItem("coal", "Coal", "Minerals & Ores", 32, 40),
                SeedItem("copper_ingot", "Copper Ingot", "Minerals & Ores", 32, 60),
                SeedItem("redstone", "Redstone Dust", "Minerals & Ores", 32, 80),
                SeedItem("lapis_lazuli", "Lapis Lazuli", "Minerals & Ores", 32, 100),
                SeedItem("quartz", "Nether Quartz", "Minerals & Ores", 32, 120),
                SeedItem("amethyst_shard", "Amethyst Shard", "Minerals & Ores", 16, 140),
                SeedItem("iron_ingot", "Iron Ingot", "Minerals & Ores", 16, 160),
                SeedItem("prismarine_crystals", "Prismarine Crystals", "Minerals & Ores", 16, 220),
                SeedItem("gold_ingot", "Gold Ingot", "Minerals & Ores", 16, 260),
                SeedItem("emerald", "Emerald", "Minerals & Ores", 8, 320),
                SeedItem("diamond", "Diamond", "Minerals & Ores", 2, 440),
                SeedItem("echo_shard", "Echo Shard", "Minerals & Ores", 2, 760),
                SeedItem("ancient_debris", "Ancient Debris", "Minerals & Ores", 1, 1200),
                SeedItem("netherite_ingot", "Netherite Ingot", "Minerals & Ores", 1, 4800),
                // Tools & Gear (14)
                SeedItem("flint_and_steel", "Flint and Steel", "Tools & Gear", 1, 40),
                SeedItem("shears", "Shears", "Tools & Gear", 1, 60),
                SeedItem("fishing_rod", "Fishing Rod", "Tools & Gear", 1, 80),
                SeedItem("bucket", "Bucket", "Tools & Gear", 1, 100),
                SeedItem("compass", "Compass", "Tools & Gear", 1, 140),
                SeedItem("clock", "Clock", "Tools & Gear", 1, 160),
                SeedItem("spyglass", "Spyglass", "Tools & Gear", 1, 180),
                SeedItem("iron_axe", "Iron Axe", "Tools & Gear", 1, 200),
                SeedItem("iron_pickaxe", "Iron Pickaxe", "Tools & Gear", 1, 220),
                SeedItem("diamond_shovel", "Diamond Shovel", "Tools & Gear", 1, 340),
                SeedItem("diamond_axe", "Diamond Axe", "Tools & Gear", 1, 640),
                SeedItem("diamond_pickaxe", "Diamond Pickaxe", "Tools & Gear", 1, 680),
                SeedItem("diamond_boots", "Diamond Boots", "Tools & Gear", 1, 840),
                SeedItem("elytra", "Elytra", "Tools & Gear", 1, 4200),
                // Combat & Potions (14)
                SeedItem("arrow", "Arrow", "Combat & Potions", 64, 40),
                SeedItem("spectral_arrow", "Spectral Arrow", "Combat & Potions", 32, 80),
                SeedItem("shield", "Shield", "Combat & Potions", 1, 100),
                SeedItem("bow", "Bow", "Combat & Potions", 1, 120),
                SeedItem("crossbow", "Crossbow", "Combat & Potions", 1, 180),
                SeedItem("iron_sword", "Iron Sword", "Combat & Potions", 1, 200),
                SeedItem("wind_charge", "Wind Charge", "Combat & Potions", 16, 240),
                SeedItem("tnt", "TNT", "Combat & Potions", 8, 300),
                SeedItem("iron_chestplate", "Iron Chestplate", "Combat & Potions", 1, 360),
                SeedItem("diamond_sword", "Diamond Sword", "Combat & Potions", 1, 540),
                SeedItem("end_crystal", "End Crystal", "Combat & Potions", 1, 620),
                SeedItem("totem_of_undying", "Totem of Undying", "Combat & Potions", 1, 900),
                SeedItem("diamond_chestplate", "Diamond Chestplate", "Combat & Potions", 1, 1360),
                SeedItem("trident", "Trident", "Combat & Potions", 1, 2800),
                // Redstone & Tech (14)
                SeedItem("lever", "Lever", "Redstone & Tech", 16, 20),
                SeedItem("redstone_torch", "Redstone Torch", "Redstone & Tech", 16, 40),
                SeedItem("target", "Target Block", "Redstone & Tech", 8, 80),
                SeedItem("dropper", "Dropper", "Redstone & Tech", 4, 100),
                SeedItem("repeater", "Redstone Repeater", "Redstone & Tech", 8, 120),
                SeedItem("comparator", "Redstone Comparator", "Redstone & Tech", 8, 160),
                SeedItem("dispenser", "Dispenser", "Redstone & Tech", 4, 180),
                SeedItem("piston", "Piston", "Redstone & Tech", 4, 200),
                SeedItem("observer", "Observer", "Redstone & Tech", 4, 240),
                SeedItem("sticky_piston", "Sticky Piston", "Redstone & Tech", 4, 280),
                SeedItem("daylight_detector", "Daylight Detector", "Redstone & Tech", 2, 300),
                SeedItem("crafter", "Crafter", "Redstone & Tech", 2, 340),
                SeedItem("hopper", "Hopper", "Redstone & Tech", 4, 400),
                SeedItem("sculk_sensor", "Sculk Sensor", "Redstone & Tech", 2, 480),
                // Utility & Rare (14)
                SeedItem("torch", "Torch", "Utility & Rare", 64, 20),
                SeedItem("ladder", "Ladder", "Utility & Rare", 32, 40),
                SeedItem("lantern", "Lantern", "Utility & Rare", 16, 80),
                SeedItem("firework_rocket", "Firework Rocket", "Utility & Rare", 32, 100),
                SeedItem("lead", "Lead", "Utility & Rare", 4, 120),
                SeedItem("experience_bottle", "Experience Bottle", "Utility & Rare", 16, 160),
                SeedItem("ender_pearl", "Ender Pearl", "Utility & Rare", 8, 180),
                SeedItem("saddle", "Saddle", "Utility & Rare", 1, 240),
                SeedItem("name_tag", "Name Tag", "Utility & Rare", 1, 280),
                SeedItem("enchanting_table", "Enchanting Table", "Utility & Rare", 1, 580),
                SeedItem("anvil", "Anvil", "Utility & Rare", 1, 640),
                SeedItem("shulker_box", "Shulker Box", "Utility & Rare", 1, 960),
                SeedItem("nether_star", "Nether Star", "Utility & Rare", 1, 3600),
                SeedItem("beacon", "Beacon", "Utility & Rare", 1, 4000)
            )
            val arr = JSONArray()
            seeds.forEachIndexed { idx, s ->
                arr.put(
                    JSONObject()
                        .put("id", idx + 1)
                        .put("item_key", s.itemKey)
                        .put("name", s.name)
                        .put("category", s.category)
                        .put("qty", s.qty)
                        .put("price", s.price)
                        .put("sell_price", (s.price * 0.35).roundToLong())
                        .put("enabled", true)
                )
            }
            return arr
        }
    }
}
