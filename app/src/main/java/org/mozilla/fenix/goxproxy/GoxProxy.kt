/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxproxy

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import mozilla.components.concept.engine.request.ErrorType
import org.mozilla.fenix.R
import org.mozilla.fenix.ext.components
import org.mozilla.fenix.utils.Settings
import java.util.concurrent.ConcurrentHashMap

/**
 * Proxy routing in the browser, the same way the FusionProxy homepage does it: direct-listed
 * sites open directly, other websites open through the proxy. When a page fails to connect the
 * other route is tried automatically in a new tab, so the failed tab and its address stay.
 *
 * Off until a proxy address is set in Settings.
 */
object GoxProxy {
    /** Hosts the user chose to open directly in this session (long press, menu, or fallback). */
    private val sessionDirectHosts: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Fallback targets opened recently, so reloading a failed tab does not open more tabs. */
    private val recentFallbacks = ConcurrentHashMap<String, Long>()
    private const val FALLBACK_DEDUPE_MS = 30_000L

    /** Connection-level failures that a different route can fix. */
    private val FALLBACK_ERRORS =
        setOf(
            ErrorType.ERROR_NET_INTERRUPT,
            ErrorType.ERROR_NET_TIMEOUT,
            ErrorType.ERROR_NET_RESET,
            ErrorType.ERROR_CONNECTION_REFUSED,
            ErrorType.ERROR_UNKNOWN_HOST,
            ErrorType.ERROR_SECURITY_SSL,
        )

    /** Where a switch leads: the address to open and whether that address is the direct one. */
    data class Switch(val url: String, val direct: Boolean)

    fun prefix(settings: Settings): String? = ProxyRouting.normalizePrefix(settings.goxProxyPrefix)

    fun directSites(settings: Settings): List<String> = ProxyRouting.parseSites(settings.goxDirectSites)

    private fun isDirectHost(settings: Settings, host: String): Boolean =
        ProxyRouting.isLocalHost(host) ||
            ProxyRouting.matches(host, directSites(settings)) ||
            ProxyRouting.matches(host, sessionDirectHosts)

    /**
     * For a top-level navigation, returns the proxied address to load instead, or null to load
     * [uri] as it is.
     */
    fun routeTopLevel(settings: Settings, uri: String, lastUri: String?, isRedirect: Boolean): String? {
        val prefix = prefix(settings) ?: return null
        if (ProxyRouting.isProxied(uri, prefix)) return null
        val host = ProxyRouting.hostOf(uri) ?: return null
        if (host == ProxyRouting.hostOf(prefix)) return null
        // The proxy itself redirects direct-listed sites to their real address; follow that
        // instead of sending it back to the proxy (its list can differ from this one).
        if (isRedirect && lastUri != null && ProxyRouting.isProxied(lastUri, prefix)) {
            sessionDirectHosts.add(host)
            return null
        }
        if (isDirectHost(settings, host)) return null
        return ProxyRouting.wrap(uri, prefix)
    }

    /** The other route for the page currently shown at [url]. */
    fun switchForPage(settings: Settings, url: String?): Switch? {
        val prefix = prefix(settings) ?: return null
        if (url == null) return null
        ProxyRouting.unwrap(url, prefix)?.let { return Switch(it, direct = true) }
        return ProxyRouting.wrap(url, prefix)?.let { Switch(it, direct = false) }
    }

    /** The other route for a link: links to non-direct sites open through the proxy by default. */
    fun switchForLink(settings: Settings, link: String): Switch? {
        val prefix = prefix(settings) ?: return null
        ProxyRouting.unwrap(link, prefix)?.let { return Switch(it, direct = true) }
        val host = ProxyRouting.hostOf(link) ?: return null
        if (host == ProxyRouting.hostOf(prefix)) return null
        return if (isDirectHost(settings, host)) {
            ProxyRouting.wrap(link, prefix)?.let { Switch(it, direct = false) }
        } else {
            Switch(link, direct = true)
        }
    }

    /** Remembers the choice so the interceptor does not send a direct address back to the proxy. */
    fun remember(switch: Switch) {
        val host = ProxyRouting.hostOf(switch.url) ?: return
        if (switch.direct) sessionDirectHosts.add(host) else sessionDirectHosts.remove(host)
    }

    /**
     * Called for a failed top-level load. Opens the other route in a new tab next to the failed
     * one (same private mode) and returns true if it did.
     */
    fun onLoadError(context: Context, tabId: String?, private: Boolean, errorType: ErrorType, uri: String?): Boolean {
        if (tabId == null || uri == null || errorType !in FALLBACK_ERRORS) return false
        val settings = context.components.settings
        val prefix = prefix(settings) ?: return false
        val switch =
            ProxyRouting.unwrap(uri, prefix)?.let { Switch(it, direct = true) }
                ?: ProxyRouting.wrap(uri, prefix)?.let { Switch(it, direct = false) }
                ?: return false
        val host = ProxyRouting.hostOf(switch.url) ?: return false
        if (ProxyRouting.isLocalHost(host) || host == ProxyRouting.hostOf(prefix)) return false

        val now = SystemClock.elapsedRealtime()
        recentFallbacks.entries.removeAll { now - it.value > FALLBACK_DEDUPE_MS }
        if (recentFallbacks.putIfAbsent(switch.url, now) != null) return false

        remember(switch)
        val appContext = context.applicationContext
        Handler(Looper.getMainLooper()).post {
            appContext.components.useCases.tabsUseCases.addTab(
                url = switch.url,
                selectTab = true,
                parentId = tabId,
                private = private,
            )
            val message =
                if (switch.direct) R.string.gox_proxy_fallback_direct else R.string.gox_proxy_fallback_proxy
            Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
        }
        return true
    }
}
