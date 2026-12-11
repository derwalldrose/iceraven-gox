/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxproxy

/**
 * URL rules for routing pages through a FusionProxy / SiteProxy style web proxy, whose proxied
 * addresses look like `<prefix><scheme>/<host>/<path>`, e.g.
 * `https://proxy.example.com/token/https/github.com/explore`.
 *
 * Same model as the FusionProxy homepage: hosts in the direct list (and their subdomains) open
 * without the proxy, every other website opens through it. Pure string logic, no Android types.
 */
object ProxyRouting {
    const val DEFAULT_DIRECT_SITES = "google.com,linux.do,nodeseek.com"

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

    /** Splits a list typed by the user (commas, spaces or new lines) into bare host names. */
    fun parseSites(input: String): List<String> =
        input
            .split(',', ' ', '\n', '\t', ';', '，')
            .mapNotNull { normalizeSite(it) }
            .distinct()

    /** Accepts `example.com`, `*.example.com` or a full URL; returns the lower-case host or null. */
    fun normalizeSite(raw: String): String? {
        var s = raw.trim().lowercase()
        if (s.isEmpty()) return null
        if (schemeOf(s) != null) s = hostOf(s) ?: return null
        s = s.removePrefix("*.").removePrefix(".").trimEnd('.', '/')
        if (s.isEmpty() || !s.contains('.')) return null
        if (!s.all { it.isLetterOrDigit() || it == '.' || it == '-' }) return null
        return s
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

    /** True when [host] equals a listed site or is a subdomain of one. */
    fun matches(host: String, sites: Collection<String>): Boolean {
        val h = host.lowercase().trimEnd('.')
        return sites.any { h == it || h.endsWith(".$it") }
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

    private val LOCAL_SUFFIXES = listOf(".localhost", ".local", ".lan", ".internal", ".home.arpa")
}
