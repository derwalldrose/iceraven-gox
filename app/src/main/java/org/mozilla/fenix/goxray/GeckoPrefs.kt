/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import org.mozilla.gecko.EventDispatcher
import org.mozilla.gecko.util.GeckoBundle

/** Sets Gecko preferences (default and user branch), the same way DohTxtController does. */
internal object GeckoPrefs {
    private const val PREF_TYPE_STRING = 32
    private const val PREF_TYPE_INT = 64
    private const val PREF_TYPE_BOOL = 128

    /** Sends all Gecko traffic to the SOCKS5 proxy on the unix socket at [socketPath], with remote DNS. */
    fun useSocksFile(socketPath: String) {
        setString("network.proxy.http", "")
        setString("network.proxy.ssl", "")
        setBool("network.proxy.share_proxy_settings", false)
        setString("network.proxy.socks", "file://$socketPath")
        setInt("network.proxy.socks_port", 0)
        setInt("network.proxy.socks_version", 5)
        setBool("network.proxy.socks_remote_dns", true)
        setBool("network.proxy.socks5_remote_dns", true)
        setString("network.proxy.no_proxies_on", "")
        // Fail instead of silently loading pages without the proxy.
        setBool("network.proxy.failover_direct", false)
        // WebRTC: no direct UDP (it would reveal the real IP); only TCP through the proxy.
        setBool("media.peerconnection.ice.proxy_only_if_behind_proxy", true)
        setInt("network.proxy.type", 1)
    }

    /** Compatibility mode: SOCKS5 on 127.0.0.1:[port] (the bridge), with remote DNS. */
    fun useSocksTcp(port: Int) {
        useSocksFile("")
        setString("network.proxy.socks", "127.0.0.1")
        setInt("network.proxy.socks_port", port)
        setInt("network.proxy.type", 1)
    }

    /** Back to direct connections. */
    fun clearProxy() {
        setInt("network.proxy.type", 0)
        setString("network.proxy.socks", "")
        setInt("network.proxy.socks_port", 0)
        setBool("media.peerconnection.ice.proxy_only_if_behind_proxy", false)
    }

    private fun setString(name: String, value: String) = set(name, PREF_TYPE_STRING) { b, k -> b.putString(k, value) }

    private fun setInt(name: String, value: Int) = set(name, PREF_TYPE_INT) { b, k -> b.putInt(k, value) }

    private fun setBool(name: String, value: Boolean) = set(name, PREF_TYPE_BOOL) { b, k -> b.putBoolean(k, value) }

    private fun set(name: String, type: Int, put: (GeckoBundle, String) -> Unit) {
        val defaults = GeckoBundle(1)
        put(defaults, name)
        EventDispatcher.getInstance().dispatch("GeckoView:SetDefaultPrefs", defaults)
        val item = GeckoBundle(4)
        item.putString("pref", name)
        item.putString("branch", "user")
        item.putInt("type", type)
        put(item, "value")
        val request = GeckoBundle(1)
        request.putBundleArray("prefs", arrayOf(item))
        EventDispatcher.getInstance().dispatch("GeckoView:Preferences:SetPref", request)
    }
}
