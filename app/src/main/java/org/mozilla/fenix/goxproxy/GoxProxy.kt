/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxproxy

import org.mozilla.fenix.utils.Settings
import org.mozilla.fenix.goxray.goxProxyPrefix
import org.mozilla.fenix.goxray.goxXrayEnabled

/**
 * Switching between opening a page directly and through the web proxy, by hand: long press on a
 * link, or the main menu for the current page, opens it the other way. Navigation itself is left
 * as it is: pages opened directly keep opening their links directly, proxied pages keep their
 * links on the proxy.
 *
 * Off until a proxy address is set in Settings.
 */
object GoxProxy {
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
}
