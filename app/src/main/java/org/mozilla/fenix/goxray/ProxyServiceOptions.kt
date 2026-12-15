/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import org.json.JSONArray
import org.json.JSONObject

/**
 * "后台与 VPN" settings, stored as JSON: keep the browser process alive with a foreground
 * service, and VPN mode for other apps with per-app selection. Pure Kotlin (org.json only).
 */
data class ProxyServiceOptions(
    val keepAlive: Boolean = false,
    val vpn: Boolean = false,
    /** [APPS_ALL], [APPS_INCLUDE] (only [apps] use the VPN) or [APPS_EXCLUDE] ([apps] bypass it). */
    val appMode: String = APPS_ALL,
    val apps: Set<String> = emptySet(),
) {
    /** Whether the foreground service should run. */
    val wanted: Boolean get() = keepAlive || vpn

    fun toJson(): String = JSONObject()
        .put("keepAlive", keepAlive)
        .put("vpn", vpn)
        .put("appMode", appMode)
        .put("apps", JSONArray(apps.sorted()))
        .toString()

    /** A reason VPN mode cannot start with these settings, or null. */
    fun vpnProblem(): String? =
        if (appMode == APPS_INCLUDE && apps.isEmpty()) "“只代理选中的应用”还没有选应用" else null

    companion object {
        const val APPS_ALL = "all"
        const val APPS_INCLUDE = "include"
        const val APPS_EXCLUDE = "exclude"
        val APP_MODES = listOf(
            APPS_ALL to "全部应用",
            APPS_INCLUDE to "只代理选中的应用",
            APPS_EXCLUDE to "选中的应用不走代理",
        )

        fun fromJson(text: String): ProxyServiceOptions {
            val o = runCatching { JSONObject(text) }.getOrNull() ?: return ProxyServiceOptions()
            val arr = o.optJSONArray("apps") ?: JSONArray()
            return ProxyServiceOptions(
                keepAlive = o.optBoolean("keepAlive"),
                vpn = o.optBoolean("vpn"),
                appMode = o.optString("appMode").takeIf { m -> APP_MODES.any { it.first == m } } ?: APPS_ALL,
                apps = (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotEmpty() }.toSet(),
            )
        }
    }
}
