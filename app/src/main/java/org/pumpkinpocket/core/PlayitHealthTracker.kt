package org.pumpkinpocket.core

/**
 * Pure JVM watchdog tracker for `playit.log` DNS/control failures and network switches.
 * Triggers an auto-heal when >= [failureThreshold] failures occur within [windowMs],
 * then enforces exponential cooldown ([minCooldownMs]..[maxCooldownMs]) until recovery.
 */
internal class PlayitHealthTracker(
    private val failureThreshold: Int = DEFAULT_FAILURE_THRESHOLD,
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val minCooldownMs: Long = DEFAULT_MIN_COOLDOWN_MS,
    private val maxCooldownMs: Long = DEFAULT_MAX_COOLDOWN_MS,
    private val networkDebounceMs: Long = DEFAULT_NETWORK_DEBOUNCE_MS
) {
    private val failureTimestamps = ArrayDeque<Long>()
    private var consecutiveHeals: Int = 0
    private var nextLogHealAtMs: Long = 0L
    private var lastHealAtMs: Long = 0L

    @Synchronized
    fun onLogLine(line: String, nowMs: Long): Boolean {
        if (isFailureLine(line)) {
            pruneOld(nowMs)
            if (nowMs < nextLogHealAtMs) {
                return false
            }
            failureTimestamps.addLast(nowMs)
            if (failureTimestamps.size >= failureThreshold) {
                val cooldown = currentCooldownMs()
                nextLogHealAtMs = nowMs + cooldown
                lastHealAtMs = nowMs
                consecutiveHeals++
                failureTimestamps.clear()
                return true
            }
            return false
        }
        if (isHealthyLine(line)) {
            recordHealthy(nowMs)
        }
        return false
    }

    @Synchronized
    fun shouldHealOnNetworkChange(nowMs: Long): Boolean {
        if (lastHealAtMs > 0L && nowMs - lastHealAtMs < networkDebounceMs) {
            return false
        }
        lastHealAtMs = nowMs
        consecutiveHeals = 0
        nextLogHealAtMs = nowMs + minCooldownMs
        failureTimestamps.clear()
        return true
    }

    @Synchronized
    fun recordHealthy(@Suppress("UNUSED_PARAMETER") nowMs: Long = 0L) {
        failureTimestamps.clear()
        consecutiveHeals = 0
        nextLogHealAtMs = 0L
    }

    @Synchronized
    fun resetAll() {
        failureTimestamps.clear()
        consecutiveHeals = 0
        nextLogHealAtMs = 0L
        lastHealAtMs = 0L
    }

    private fun pruneOld(nowMs: Long) {
        val cutoff = nowMs - windowMs
        while (failureTimestamps.isNotEmpty() && failureTimestamps.first() < cutoff) {
            failureTimestamps.removeFirst()
        }
    }

    private fun currentCooldownMs(): Long {
        val shift = consecutiveHeals.coerceAtMost(4)
        return (minCooldownMs shl shift).coerceAtMost(maxCooldownMs)
    }

    companion object {
        const val DEFAULT_FAILURE_THRESHOLD = 5
        const val DEFAULT_WINDOW_MS = 60_000L
        const val DEFAULT_MIN_COOLDOWN_MS = 30_000L
        const val DEFAULT_MAX_COOLDOWN_MS = 300_000L
        const val DEFAULT_NETWORK_DEBOUNCE_MS = 10_000L

        private val FAILURE_PATTERNS = listOf(
            "dns error",
            "no address associated with hostname",
            "failed to authenticate",
            "control session expired"
        )

        private val HEALTHY_PATTERNS = listOf(
            "playit connected",
            "tunnels loaded",
            "control channel connected",
            "control session established",
            "client authenticated",
            "tunnel running",
            "got initial pong"
        )

        fun matchFailureReason(line: String): String? {
            val lower = line.lowercase()
            return FAILURE_PATTERNS.firstOrNull { lower.contains(it) }
        }

        fun isFailureLine(line: String): Boolean = matchFailureReason(line) != null

        fun isHealthyLine(line: String): Boolean {
            val lower = line.lowercase()
            return HEALTHY_PATTERNS.any { lower.contains(it) }
        }
    }
}
