package org.pumpkinpocket.core

import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory auth state for the web panel: failed-login rate limiting,
 * one-time login challenges, authenticated sessions and node panel tickets.
 * Everything is bounded and time limited.
 */
class AuthRateLimiter(
    private val windowMs: Long = 60_000L,
    private val maxFailures: Int = 6,
    private val baseLockMs: Long = 60_000L,
    private val maxLockMs: Long = 15 * 60_000L
) {
    private data class State(var fails: Int = 0, var windowStartMs: Long = 0L, var lockedUntilMs: Long = 0L)
    private val states = ConcurrentHashMap<String, State>()

    @Synchronized
    fun lockRemainingMs(keys: List<String>, nowMs: Long = System.currentTimeMillis()): Long {
        var remaining = 0L
        for (k in keys) {
            val st = states[k] ?: continue
            if (st.lockedUntilMs > nowMs) remaining = maxOf(remaining, st.lockedUntilMs - nowMs)
        }
        return remaining
    }

    @Synchronized
    fun recordFailure(keys: List<String>, nowMs: Long = System.currentTimeMillis()) {
        pruneLocked(nowMs)
        for (k in keys) {
            val st = states.getOrPut(k) { State() }
            if (nowMs - st.windowStartMs > windowMs) {
                st.windowStartMs = nowMs
                st.fails = 0
            }
            st.fails++
            if (st.fails >= maxFailures) {
                val over = st.fails - maxFailures
                val lock = (baseLockMs shl over.coerceAtMost(4)).coerceAtMost(maxLockMs)
                st.lockedUntilMs = nowMs + lock
                st.fails = maxFailures
                st.windowStartMs = nowMs
            }
        }
    }

    @Synchronized
    fun recordSuccess(keys: List<String>) {
        for (k in keys) states.remove(k)
    }

    private fun pruneLocked(nowMs: Long) {
        if (states.size < 256) return
        val it = states.entries.iterator()
        while (it.hasNext()) {
            val st = it.next().value
            if (st.lockedUntilMs <= nowMs && nowMs - st.windowStartMs > windowMs) it.remove()
        }
        while (states.size > 512) {
            val it2 = states.entries.iterator()
            if (it2.hasNext()) { it2.next(); it2.remove() } else break
        }
    }
}

class ChallengeStore(
    private val ttlMs: Long = 60_000L,
    private val maxEntries: Int = 128
) {
    data class Challenge(val id: String, val nonce: String, val expiresAtMs: Long)

    private val map = ConcurrentHashMap<String, Challenge>()

    @Synchronized
    fun issue(nowMs: Long = System.currentTimeMillis()): Challenge {
        pruneLocked(nowMs)
        if (map.size >= maxEntries) {
            map.entries.iterator().let { if (it.hasNext()) { it.next(); it.remove() } }
        }
        val c = Challenge(SecurityUtils.randomToken(18), SecurityUtils.randomToken(24), nowMs + ttlMs)
        map[c.id] = c
        return c
    }

    /** One-time use: the challenge is removed when looked up. */
    @Synchronized
    fun consume(id: String, nowMs: Long = System.currentTimeMillis()): Challenge? {
        val c = map.remove(id) ?: return null
        if (c.expiresAtMs < nowMs) return null
        return c
    }

    @Synchronized
    fun prune(nowMs: Long = System.currentTimeMillis()) = pruneLocked(nowMs)

    private fun pruneLocked(nowMs: Long) {
        val it = map.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value.expiresAtMs < nowMs) it.remove()
        }
    }
}

class SessionStore(
    private val idleMs: Long = 30 * 60_000L,
    private val absoluteMs: Long = 12 * 60 * 60_000L,
    private val maxSessions: Int = 64
) {
    data class PanelSession(
        val token: String,
        val role: String,
        val name: String,
        val tabs: Set<String>,
        val createdAtMs: Long,
        val lastSeenMs: Long,
        val expiresAtMs: Long
    )

    private val map = ConcurrentHashMap<String, PanelSession>()

    @Synchronized
    fun create(role: String, name: String, tabs: Set<String>, nowMs: Long = System.currentTimeMillis()): PanelSession {
        pruneLocked(nowMs)
        while (map.size >= maxSessions) {
            val oldest = map.values.minByOrNull { it.lastSeenMs } ?: break
            map.remove(oldest.token)
        }
        val token = SecurityUtils.randomToken(32)
        val s = PanelSession(token, role, name, tabs, nowMs, nowMs, nowMs + absoluteMs)
        map[token] = s
        return s
    }

    @Synchronized
    fun validate(token: String, nowMs: Long = System.currentTimeMillis()): PanelSession? {
        if (token.isBlank()) return null
        val s = map[token] ?: return null
        if (s.expiresAtMs < nowMs || nowMs - s.lastSeenMs > idleMs) {
            map.remove(token)
            return null
        }
        val updated = s.copy(lastSeenMs = nowMs)
        map[token] = updated
        return updated
    }

    @Synchronized
    fun revoke(token: String) {
        map.remove(token)
    }

    @Synchronized
    fun revokeAll() {
        map.clear()
    }

    @Synchronized
    fun activeCount(nowMs: Long = System.currentTimeMillis()): Int {
        pruneLocked(nowMs)
        return map.size
    }

    private fun pruneLocked(nowMs: Long) {
        val it = map.entries.iterator()
        while (it.hasNext()) {
            val s = it.next().value
            if (s.expiresAtMs < nowMs || nowMs - s.lastSeenMs > idleMs) it.remove()
        }
    }
}

/** One-time tickets that open a node panel, plus the resulting per-node tunnel sessions. */
class TunnelAccessStore(
    private val ticketTtlMs: Long = 60_000L,
    private val sessionTtlMs: Long = 12 * 60 * 60_000L,
    private val maxTickets: Int = 64,
    private val maxSessions: Int = 64
) {
    private data class Ticket(val nodeId: String, val expiresAtMs: Long)
    private data class TunnelSession(val nodeId: String, val expiresAtMs: Long)

    private val tickets = ConcurrentHashMap<String, Ticket>()
    private val sessions = ConcurrentHashMap<String, TunnelSession>()

    @Synchronized
    fun mintTicket(nodeId: String, nowMs: Long = System.currentTimeMillis()): String {
        pruneLocked(nowMs)
        while (tickets.size >= maxTickets) {
            val first = tickets.keys.firstOrNull() ?: break
            tickets.remove(first)
        }
        val t = SecurityUtils.randomToken(24)
        tickets[t] = Ticket(nodeId, nowMs + ticketTtlMs)
        return t
    }

    @Synchronized
    fun redeemTicket(ticket: String, nowMs: Long = System.currentTimeMillis()): String? {
        val t = tickets.remove(ticket) ?: return null
        if (t.expiresAtMs < nowMs) return null
        return t.nodeId
    }

    @Synchronized
    fun createSession(nodeId: String, nowMs: Long = System.currentTimeMillis()): String {
        pruneLocked(nowMs)
        while (sessions.size >= maxSessions) {
            val first = sessions.entries.minByOrNull { it.value.expiresAtMs }?.key ?: break
            sessions.remove(first)
        }
        val s = SecurityUtils.randomToken(28)
        sessions[s] = TunnelSession(nodeId, nowMs + sessionTtlMs)
        return s
    }

    @Synchronized
    fun validateSession(token: String, expectedNodeId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (token.isBlank()) return false
        val s = sessions[token] ?: return false
        if (s.expiresAtMs < nowMs) {
            sessions.remove(token)
            return false
        }
        return s.nodeId == expectedNodeId
    }

    @Synchronized
    fun revokeAllForNode(nodeId: String) {
        tickets.entries.removeIf { it.value.nodeId == nodeId }
        sessions.entries.removeIf { it.value.nodeId == nodeId }
    }

    private fun pruneLocked(nowMs: Long) {
        tickets.entries.removeIf { it.value.expiresAtMs < nowMs }
        sessions.entries.removeIf { it.value.expiresAtMs < nowMs }
    }
}
