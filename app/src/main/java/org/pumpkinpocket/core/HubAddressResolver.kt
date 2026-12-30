package org.pumpkinpocket.core

import org.json.JSONObject

/**
 * Parses the public GitHub Pages address backup (no secrets) and builds the
 * ordered list of hub base URLs a node should try.
 */
object HubAddressResolver {
    /**
     * Accepts either a dedicated `nodes.json` document:
     *   {"schema_version":1,"hub_url":"http://...","hub_urls":["http://..."]}
     * or the existing launcher `config.json` (which may carry the same fields).
     * Every URL is validated; invalid entries are dropped.
     */
    fun parseHubUrls(jsonText: String): List<String> {
        val out = linkedSetOf<String>()
        try {
            val obj = JSONObject(jsonText)
            SecurityUtils.safeBaseUrl(obj.optString("hub_url", ""))?.let { out.add(it) }
            val arr = obj.optJSONArray("hub_urls")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    SecurityUtils.safeBaseUrl(arr.optString(i, ""))?.let { out.add(it) }
                }
            }
        } catch (_: Exception) {
            return emptyList()
        }
        return out.toList()
    }

    /**
     * Ordered candidates: last working override first, then the baked/settings
     * URL, then baked fallback, then addresses learned from GitHub Pages.
     */
    fun candidates(workingOverride: String?, configured: String?, baked: String?, githubUrls: List<String>): List<String> {
        val out = linkedSetOf<String>()
        SecurityUtils.safeBaseUrl(workingOverride)?.let { out.add(it) }
        SecurityUtils.safeBaseUrl(configured)?.let { out.add(it) }
        SecurityUtils.safeBaseUrl(baked)?.let { out.add(it) }
        githubUrls.forEach { SecurityUtils.safeBaseUrl(it)?.let { u -> out.add(u) } }
        return out.toList()
    }
}
