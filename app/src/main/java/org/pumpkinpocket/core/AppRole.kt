package org.pumpkinpocket.core

import org.pumpkinpocket.BuildConfig

/**
 * Fixed product role of this APK, baked at build time by the Gradle flavor.
 * - HUB: main hub (launcher security API, node control center, public :7777).
 * - NODE: hosting clone with no launcher features; dials out to the hub.
 */
object AppRole {
    const val HUB = "hub"
    const val NODE = "node"

    val role: String get() = BuildConfig.ROLE
    val isNode: Boolean get() = role == NODE
    val isHub: Boolean get() = role == HUB

    /** Main hub base URL baked into node builds ("" on hub). */
    val bakedMainUrl: String get() = BuildConfig.MAIN_URL
    /** Shared tunnel secret baked into both builds. */
    val bakedTunnelSecret: String get() = BuildConfig.TUNNEL_SECRET
    /** GitHub Pages URL for node address fallback. */
    val githubConfigUrl: String get() = BuildConfig.GITHUB_CONFIG_URL
    /** Strong handshake secret baked into hub builds ("" on node). */
    val bakedHandshakeSecret: String get() = BuildConfig.HANDSHAKE_SECRET
    /** Legacy launcher handshake secret (hub builds only, "" on node). */
    val legacyHandshakeSecret: String get() = BuildConfig.LEGACY_HANDSHAKE_SECRET
    val appVersion: String get() = BuildConfig.VERSION_NAME
}
