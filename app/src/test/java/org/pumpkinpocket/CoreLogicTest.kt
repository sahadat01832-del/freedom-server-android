package org.pumpkinpocket

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.pumpkinpocket.core.AuthProof
import org.pumpkinpocket.core.AuthRateLimiter
import org.pumpkinpocket.core.ChallengeStore
import org.pumpkinpocket.core.HubAddressResolver
import org.pumpkinpocket.core.NodeIdentity
import org.pumpkinpocket.core.PasswordHasher
import org.pumpkinpocket.core.SecurityUtils
import org.pumpkinpocket.core.SessionStore
import org.pumpkinpocket.core.TunnelAccessStore

class CoreLogicTest {

    @Test
    fun loginProofMatchesDerivedKey() {
        val salted = PasswordHasher.hash("1234")
        val proof = AuthProof.computeProof("1234", salted.saltHex, "nonce-abc")
        assertNotNull(proof)
        assertTrue(AuthProof.verifyProof(salted.hashHex, "nonce-abc", proof!!))
        assertFalse(AuthProof.verifyProof(salted.hashHex, "nonce-abc", "00".repeat(32)))
        assertFalse(AuthProof.verifyProof(salted.hashHex, "other-nonce", proof))
        assertNull(AuthProof.computeProof("", salted.saltHex, "nonce-abc"))
    }

    @Test
    fun loginProofMatchesKnownVector() {
        // PBKDF2-HMAC-SHA256("1234", 16 zero bytes, 12000, 256) + HMAC over "nonce123".
        val salt = "00".repeat(16)
        val key = AuthProof.deriveKey("1234", salt)!!
        assertEquals("b07900d41f04c47af978dacc7772c00eed62995a543706e406ae4dc9f014eeb1", SecurityUtils.bytesToHex(key))
        assertEquals(
            "ee0e04b9e8f40b498eba337af60a2e56e4aba32a071da62da02a7b3452c5345f",
            AuthProof.computeProof("1234", salt, "nonce123")
        )
    }

    @Test
    fun safeBaseUrlRejectsBadUrls() {
        assertEquals("http://host:7777", SecurityUtils.safeBaseUrl(" http://HOST:7777/ "))
        assertEquals("https://a.example.com/path", SecurityUtils.safeBaseUrl("https://a.example.com/path/"))
        assertNull(SecurityUtils.safeBaseUrl("ftp://host"))
        assertNull(SecurityUtils.safeBaseUrl("http://user:pass@host:80"))
        assertNull(SecurityUtils.safeBaseUrl("javascript:alert(1)"))
        assertNull(SecurityUtils.safeBaseUrl("http://host bad"))
        assertNull(SecurityUtils.safeBaseUrl(""))
    }

    @Test
    fun hubAddressFallbackParsesAndOrdersCandidates() {
        val json = JSONObject()
            .put("schema_version", 1)
            .put("hub_url", "http://one.example:7777/")
            .put("hub_urls", org.json.JSONArray().put("https://two.example").put("not-a-url").put("http://one.example:7777"))
            .toString()
        val parsed = HubAddressResolver.parseHubUrls(json)
        assertEquals(listOf("http://one.example:7777", "https://two.example"), parsed)

        // config.json style array is also accepted, with hub_urls present
        val configStyle = """{"schema_version":1,"hub_urls":["http://a:1","https://b"]}"""
        val parsed2 = HubAddressResolver.parseHubUrls(configStyle)
        assertEquals(listOf("http://a:1", "https://b"), parsed2)

        val broken = HubAddressResolver.parseHubUrls("not json")
        assertTrue(broken.isEmpty())

        val candidates = HubAddressResolver.candidates(
            workingOverride = "http://override:7777",
            configured = "http://baked:7777",
            baked = "http://baked:7777",
            githubUrls = listOf("http://pages:7777", "http://override:7777")
        )
        assertEquals(listOf("http://override:7777", "http://baked:7777", "http://pages:7777"), candidates)
    }

    @Test
    fun nodeIdentityIsStableAndModelBased() {
        val a = NodeIdentity.generate("android-id-1", "samsung", "SM-A605F")
        val b = NodeIdentity.generate("android-id-1", "samsung", "SM-A605F")
        val c = NodeIdentity.generate("android-id-2", "samsung", "SM-A605F")
        assertEquals(a, b)
        assertTrue(a.startsWith("node-sm-a605f-"))
        assertTrue(a.length <= 40)
        assertTrue(a != c)
        assertTrue(a.matches(Regex("[a-z0-9-]+")))
    }

    @Test
    fun challengeIsOneTimeAndExpires() {
        val store = ChallengeStore(ttlMs = 1000)
        val ch = store.issue(nowMs = 100)
        assertNotNull(store.consume(ch.id, nowMs = 200))
        assertNull(store.consume(ch.id, nowMs = 200))
        val ch2 = store.issue(nowMs = 100)
        assertNull(store.consume(ch2.id, nowMs = 5000))
    }

    @Test
    fun sessionsRespectIdleAndRevoke() {
        val store = SessionStore(idleMs = 1000, absoluteMs = 10_000, maxSessions = 2)
        val s = store.create("owner", "Owner", emptySet(), nowMs = 0)
        assertNotNull(store.validate(s.token, nowMs = 500))
        // idle timeout
        assertNull(store.validate(s.token, nowMs = 5000))
        val s1 = store.create("owner", "Owner", emptySet(), nowMs = 0)
        store.revokeAll()
        assertNull(store.validate(s1.token, nowMs = 100))
    }

    @Test
    fun tunnelTicketsAreSingleUseAndBoundToNode() {
        val store = TunnelAccessStore(ticketTtlMs = 1000, sessionTtlMs = 10_000, maxTickets = 4, maxSessions = 4)
        val ticket = store.mintTicket("node-a", nowMs = 0)
        assertEquals("node-a", store.redeemTicket(ticket, nowMs = 100))
        assertNull(store.redeemTicket(ticket, nowMs = 100))
        val expired = store.mintTicket("node-a", nowMs = 0)
        assertNull(store.redeemTicket(expired, nowMs = 5000))
        val session = store.createSession("node-a", nowMs = 0)
        assertTrue(store.validateSession(session, "node-a", nowMs = 100))
        assertFalse(store.validateSession(session, "node-b", nowMs = 100))
        store.revokeAllForNode("node-a")
        assertFalse(store.validateSession(session, "node-a", nowMs = 200))
    }

    @Test
    fun rateLimiterLocksAfterFailures() {
        val limiter = AuthRateLimiter(windowMs = 60_000, maxFailures = 3, baseLockMs = 1000, maxLockMs = 5000)
        val keys = listOf("global-hub")
        repeat(2) { limiter.recordFailure(keys, nowMs = 100) }
        assertEquals(0L, limiter.lockRemainingMs(keys, nowMs = 100))
        limiter.recordFailure(keys, nowMs = 100)
        assertTrue(limiter.lockRemainingMs(keys, nowMs = 100) > 0L)
        assertEquals(0L, limiter.lockRemainingMs(keys, nowMs = 10_000))
        limiter.recordSuccess(keys)
        assertEquals(0L, limiter.lockRemainingMs(keys, nowMs = 200))
    }

    @Test
    fun pocketCommandSuccessRequiresOkResult() {
        assertTrue(org.pumpkinpocket.core.isPocketCommandResultOk("Ok(1)"))
        assertTrue(org.pumpkinpocket.core.isPocketCommandResultOk(" Ok(0) "))
        assertFalse(org.pumpkinpocket.core.isPocketCommandResultOk("()"))
        assertFalse(org.pumpkinpocket.core.isPocketCommandResultOk("Err(UnknownItem)"))
        assertFalse(org.pumpkinpocket.core.isPocketCommandResultOk(""))
        assertFalse(org.pumpkinpocket.core.isPocketCommandResultOk(null))
    }

    @Test
    fun economyRoutesRequireSessionTokenExceptPublicReads() {
        val hub = org.pumpkinpocket.core.FreedomEconomyHub
        listOf(
            "/api/economy/balance",
            "/api/economy/buy",
            "/api/economy/sell",
            "/api/economy/sell-hand",
            "/api/economy/pay",
            "/api/economy/trade/send",
            "/api/economy/trade/inbox",
            "/api/economy/trade/respond"
        ).forEach { path ->
            assertTrue("$path must require a token", hub.isEconomyAuthRequired("POST", path))
        }
        assertFalse(hub.isEconomyAuthRequired("GET", "/api/economy/catalog"))
        assertFalse(hub.isEconomyAuthRequired("GET", "/api/economy/online"))
        assertFalse(hub.isEconomyAuthRequired("GET", "/api/status"))
    }

    @Test
    fun sellHandPayoutAlwaysFloors() {
        val hub = org.pumpkinpocket.core.FreedomEconomyHub
        assertEquals(80L, hub.computeSellHandPayout(80L, 2, 2))
        assertEquals(40L, hub.computeSellHandPayout(80L, 2, 1))
        assertEquals(12L, hub.computeSellHandPayout(25L, 16, 8))
        assertEquals(0L, hub.computeSellHandPayout(1L, 4, 1))
        assertEquals(0L, hub.computeSellHandPayout(0L, 2, 2))
        assertEquals(0L, hub.computeSellHandPayout(25L, 16, 0))
    }

    @Test
    fun pocketCommandOutcomeNeedsRpcOkAndOkResult() {
        assertTrue(org.pumpkinpocket.core.MsmpClient.PocketCommandOutcome(true, true, "Ok(1)", false).success)
        assertFalse(org.pumpkinpocket.core.MsmpClient.PocketCommandOutcome(true, false, "Ok(1)", false).success)
        assertFalse(org.pumpkinpocket.core.MsmpClient.PocketCommandOutcome(true, true, "Err(UnknownItem)", false).success)
        assertFalse(org.pumpkinpocket.core.MsmpClient.PocketCommandOutcome(true, true, "()", false).success)
        assertFalse(org.pumpkinpocket.core.MsmpClient.PocketCommandOutcome(false, false, null, true).success)
        assertTrue(org.pumpkinpocket.core.MsmpClient.PocketCommandOutcome(false, false, null, true).ambiguous)
    }

    @Test
    fun playitHealthTrackerTriggersAfterFiveFailuresInWindowWithBackoff() {
        val tracker = org.pumpkinpocket.core.PlayitHealthTracker(
            failureThreshold = 5,
            windowMs = 60_000L,
            minCooldownMs = 30_000L,
            maxCooldownMs = 300_000L,
            networkDebounceMs = 10_000L
        )
        // Old failure outside 60s window must not count toward threshold.
        assertFalse(tracker.onLogLine("ERROR dns error: old", 0L))
        assertFalse(tracker.onLogLine("ERROR failed to lookup: No address associated with hostname", 70_000L))
        assertFalse(tracker.onLogLine("INFO unrelated heartbeat line", 72_000L))
        assertFalse(tracker.onLogLine("WARN failed to authenticate with control server", 75_000L))
        assertFalse(tracker.onLogLine("WARN control session expired", 80_000L))
        assertFalse(tracker.onLogLine("ERROR dns error: retrying", 85_000L))
        assertTrue(tracker.onLogLine("ERROR dns error: still failing", 90_000L))

        // Inside 30s cooldown: must not thrash-loop.
        repeat(6) { idx ->
            assertFalse(tracker.onLogLine("ERROR dns error: cooldown", 95_000L + idx * 1_000L))
        }
        // After 30s cooldown passes (t=120s), next 5 failures trigger Heal #2 (60s cooldown).
        repeat(4) { idx ->
            assertFalse(tracker.onLogLine("ERROR dns error: wave2", 121_000L + idx * 1_000L))
        }
        assertTrue(tracker.onLogLine("ERROR dns error: wave2 final", 125_000L))
        // During 60s cooldown (up to 185s), must remain suppressed.
        repeat(6) { idx ->
            assertFalse(tracker.onLogLine("ERROR dns error: cooldown2", 160_000L + idx * 1_000L))
        }

        // Failure pattern takes precedence over healthy substring on the same line.
        assertTrue(org.pumpkinpocket.core.PlayitHealthTracker.isFailureLine("playit connected: control session expired"))

        // Healthy tunnel line resets streak and backoff immediately.
        assertFalse(tracker.onLogLine("INFO playit connected; tunnels loaded", 166_000L))
        repeat(4) { idx ->
            assertFalse(tracker.onLogLine("ERROR dns error: wave3", 167_000L + idx * 1_000L))
        }
        assertTrue(tracker.onLogLine("ERROR dns error: wave3 final", 171_000L))
    }

    @Test
    fun playitHealthTrackerDebouncesNetworkChangeAndResetsBackoff() {
        val tracker = org.pumpkinpocket.core.PlayitHealthTracker(
            failureThreshold = 5,
            windowMs = 60_000L,
            minCooldownMs = 30_000L,
            maxCooldownMs = 300_000L,
            networkDebounceMs = 10_000L
        )
        assertTrue(tracker.shouldHealOnNetworkChange(50_000L))
        // Back-to-back flapping within 10s must be ignored.
        assertFalse(tracker.shouldHealOnNetworkChange(55_000L))
        assertTrue(tracker.shouldHealOnNetworkChange(60_000L))
    }

    @Test
    fun configManagerDisablesBroadcastConsoleToOps() {
        val toml = org.pumpkinpocket.core.ConfigManager.renderPumpkinToml(
            org.pumpkinpocket.core.PumpkinSettings()
        )
        assertTrue(toml.contains("broadcast_console_to_ops = false"))
        assertFalse(toml.contains("broadcast_console_to_ops = true"))
    }
}
