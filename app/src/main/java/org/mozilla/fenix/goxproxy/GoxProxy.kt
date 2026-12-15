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
 * Switching between opening a page directly and through the web proxy. Navigation itself is left
 * as it is: pages opened directly (e.g. Google) keep opening their links directly, proxied pages
 * keep their links on the proxy. On top of that:
 * - a page that fails to connect is opened the other way in a new tab;
 * - long press on a link, or the main menu for the current page, opens it the other way.
 *
 * Off until a proxy address is set in Settings.
 */
object GoxProxy {
    /** Fallback targets opened recently, so reloading a failed tab does not open more tabs. */
    private val recentFallbacks = ConcurrentHashMap<String, Long>()
    private const val FALLBACK_DEDUPE_MS = 30_000L

    /** Connection-level failures that the other route can fix. */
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

    /**
     * The other route for [url]: proxied addresses switch to direct, web addresses to the proxy.
     * Search engine click-tracking links (e.g. `google.com/url?q=...`) switch to their real
     * destination, not to the tracking page.
     */
    fun switchFor(settings: Settings, url: String?): Switch? {
        // FusionProxy switching is off while the built-in Xray proxy is on.
        if (settings.goxXrayEnabled) return null
        val prefix = prefix(settings) ?: return null
        if (url == null) return null
        ProxyRouting.unwrap(url, prefix)?.let { return Switch(ProxyRouting.realDestination(it), direct = true) }
        val target = ProxyRouting.realDestination(url)
        val host = ProxyRouting.hostOf(target) ?: return null
        if (ProxyRouting.isLocalHost(host) || host == ProxyRouting.hostOf(prefix)) return null
        return ProxyRouting.wrap(target, prefix)?.let { Switch(it, direct = false) }
    }

    /**
     * Called for a failed top-level load. Opens the other route in a new tab next to the failed
     * one (same private mode) and returns true if it did.
     */
    fun onLoadError(context: Context, tabId: String?, private: Boolean, errorType: ErrorType, uri: String?): Boolean {
        if (tabId == null || errorType !in FALLBACK_ERRORS) return false
        val switch = switchFor(context.components.settings, uri) ?: return false

        val now = SystemClock.elapsedRealtime()
        recentFallbacks.entries.removeAll { now - it.value > FALLBACK_DEDUPE_MS }
        if (recentFallbacks.putIfAbsent(switch.url, now) != null) return false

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
