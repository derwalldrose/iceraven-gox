/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxproxy

/**
 * URL rules for routing pages through a FusionProxy / SiteProxy style web proxy, whose proxied
 * addresses look like `<prefix><scheme>/<host>/<path>`, e.g.
 * `https://proxy.example.com/token/https/github.com/explore`.
 *
 * Pure string logic, no Android types.
 */
object ProxyRouting {
    /** Returns the prefix with a trailing slash, or null when [input] is not an http(s) URL. */
    fun normalizePrefix(input: String): String? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return null
        val scheme = schemeOf(trimmed) ?: return null
        if (hostOf(trimmed).isNullOrEmpty()) return null
        val rest = trimmed.substring(scheme.length + 3)
        if (rest.contains('?') || rest.contains('#')) return null
        return if (trimmed.endsWith("/")) trimmed else "$trimmed/"
    }

    fun isProxied(url: String, prefix: String): Boolean = prefix.isNotEmpty() && url.startsWith(prefix)

    /** `https://github.com/a?b` -> `<prefix>https/github.com/a?b`; null for non-web URLs. */
    fun wrap(url: String, prefix: String): String? {
        if (prefix.isEmpty() || isProxied(url, prefix)) return null
        val scheme = schemeOf(url) ?: return null
        if (hostOf(url).isNullOrEmpty()) return null
        return prefix + scheme + "/" + url.substring(scheme.length + 3)
    }

    /** Inverse of [wrap]; null when [url] is not a proxied page address. */
    fun unwrap(url: String, prefix: String): String? {
        if (!isProxied(url, prefix)) return null
        val rest = url.substring(prefix.length)
        val scheme = rest.substringBefore('/', "")
        if (scheme != "https" && scheme != "http") return null
        val tail = rest.substring(scheme.length + 1)
        val host = tail.takeWhile { it != '/' && it != '?' && it != '#' }
        if (host.isEmpty() || !host.contains('.')) return null
        return "$scheme://$tail"
    }

    /**
     * The real destination of a search engine's click-tracking link, or [url] itself.
     *
     * Google results often point at `https://www.google.com/url?q=<target>`; switching that address
     * to the proxy would send the redirect page through it (Google blocks proxy egress) instead of
     * the site the user wanted. Handles Google `/url`, DuckDuckGo `/l/` and Bing `/ck/a` links.
     */
    fun realDestination(url: String): String {
        var current = url
        repeat(MAX_REDIRECT_UNWRAP) {
            val next = trackingTarget(current) ?: return current
            current = next
        }
        return current
    }

    private fun trackingTarget(url: String): String? {
        val host = hostOf(url) ?: return null
        val path = pathOf(url)
        val target =
            when {
                isGoogleHost(host) && (path == "/url" || path == "/interstitial") ->
                    queryParam(url, "q") ?: queryParam(url, "url")
                (host == "duckduckgo.com" || host.endsWith(".duckduckgo.com")) && path == "/l/" ->
                    queryParam(url, "uddg")
                (host == "bing.com" || host.endsWith(".bing.com")) && path == "/ck/a" ->
                    queryParam(url, "u")?.let { decodeBingTarget(it) }
                else -> null
            } ?: return null
        return target.takeIf { schemeOf(it) != null && !hostOf(it).isNullOrEmpty() }
    }

    /** `google.com`, `www.google.com`, `google.co.jp`, `www.google.com.hk`, ... */
    private fun isGoogleHost(host: String): Boolean {
        val labels = host.removePrefix("www.").split('.')
        return labels.size in 2..3 && labels[0] == "google" && labels.drop(1).all { it.length in 2..3 }
    }

    /** Bing stores the target as `a1` followed by unpadded base64url. */
    private fun decodeBingTarget(value: String): String? {
        if (!value.startsWith("a1")) return null
        val encoded = value.substring(2).replace('-', '+').replace('_', '/')
        val padded = encoded + "=".repeat((4 - encoded.length % 4) % 4)
        return runCatching { String(java.util.Base64.getDecoder().decode(padded), Charsets.UTF_8) }.getOrNull()
    }

    private fun pathOf(url: String): String {
        val scheme = schemeOf(url) ?: return ""
        val rest = url.substring(scheme.length + 3)
        val start = rest.indexOf('/')
        if (start < 0) return "/"
        return rest.substring(start).takeWhile { it != '?' && it != '#' }
    }

    private fun queryParam(url: String, name: String): String? {
        val query = url.substringAfter('?', "").substringBefore('#')
        if (query.isEmpty()) return null
        return query
            .split('&')
            .firstOrNull { it.substringBefore('=') == name }
            ?.substringAfter('=', "")
            ?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrNull() }
            ?.ifEmpty { null }
    }

    /** Lower-case host of an http(s) URL without user info and port, or null. */
    fun hostOf(url: String): String? {
        val scheme = schemeOf(url) ?: return null
        val authority = url.substring(scheme.length + 3).takeWhile { it != '/' && it != '?' && it != '#' }
        val hostPort = authority.substringAfterLast('@')
        val host =
            if (hostPort.startsWith("[")) {
                hostPort.substringBefore(']') + "]"
            } else {
                hostPort.substringBefore(':')
            }
        return host.lowercase().trimEnd('.').ifEmpty { null }
    }

    /** Hosts the public proxy cannot reach: loopback, LAN addresses and single-label names. */
    fun isLocalHost(host: String): Boolean {
        if (host.startsWith("[")) return true
        if (!host.contains('.')) return true
        if (host == "localhost" || LOCAL_SUFFIXES.any { host.endsWith(it) }) return true
        val parts = host.split('.')
        if (parts.size == 4 && parts.all { p -> p.isNotEmpty() && p.all { it.isDigit() } }) {
            val a = parts[0].toInt()
            val b = parts[1].toInt()
            return a == 0 || a == 10 || a == 127 || (a == 169 && b == 254) || (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) || (a == 100 && b in 64..127)
        }
        return false
    }

    private fun schemeOf(url: String): String? =
        when {
            url.startsWith("https://", ignoreCase = true) -> "https"
            url.startsWith("http://", ignoreCase = true) -> "http"
            else -> null
        }

    private const val MAX_REDIRECT_UNWRAP = 3

    private val LOCAL_SUFFIXES = listOf(".localhost", ".local", ".lan", ".internal", ".home.arpa")
}
