/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import org.json.JSONObject
import java.util.Locale

/**
 * The exit IP and where it is, as seen by an IP lookup service reached through the proxy.
 * Pure Kotlin (org.json only); the HTTP request is passed in.
 */
data class ExitInfo(val ip: String, val country: String, val city: String, val org: String) {
    /** "1.2.3.4 · 美国 洛杉矶 · Cloudflare" */
    fun summary(): String =
        listOf(ip, listOf(country, city).filter { it.isNotBlank() }.distinct().joinToString(" "), org)
            .filter { it.isNotBlank() }.joinToString(" · ")

    companion object {
        /**
         * Services in the order tried. ipinfo.io first (HTTPS, not behind Cloudflare, so it also works
         * through Cloudflare Worker nodes), then ip-api.com (Chinese names), then ip.sb.
         */
        val SERVICES = listOf(
            "https://ipinfo.io/json",
            "http://ip-api.com/json/?lang=zh-CN",
            "https://api.ip.sb/geoip",
        )

        /** Tries [SERVICES] with [get] (url -> HTTP status and body) until one answers. */
        fun lookup(get: (String) -> Pair<Int, String>): ExitInfo {
            var last: Throwable? = null
            for (url in SERVICES) {
                val result = runCatching {
                    val (code, body) = get(url)
                    require(code in 200..299) { "$url 返回 $code" }
                    parse(body) ?: throw IllegalStateException("$url 的回答看不懂")
                }
                result.getOrNull()?.let { return it }
                last = result.exceptionOrNull()
            }
            throw IllegalStateException("查不到出口 IP：" + (last?.message ?: "没有可用的服务"))
        }

        /** Parses the JSON of any of [SERVICES]; null when it has no IP. */
        fun parse(json: String): ExitInfo? {
            val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
            val ip = o.optString("ip").ifEmpty { o.optString("query") }
            if (ip.isEmpty()) return null
            val code = o.optString("country_code").ifEmpty { o.optString("countryCode") }
                .ifEmpty { o.optString("country").takeIf { it.length == 2 } ?: "" }
            val country = countryName(code).ifEmpty { o.optString("country").takeIf { it.length > 2 } ?: code }
            val org = o.optString("org").ifEmpty { o.optString("isp") }.ifEmpty { o.optString("organization") }
                .replace(Regex("""^AS\d+\s+"""), "")
            return ExitInfo(ip, country, o.optString("city"), org)
        }

        /** "US" -> "美国"; empty when unknown. */
        fun countryName(code: String): String {
            if (code.length != 2) return ""
            return runCatching {
                Locale.Builder().setRegion(code.uppercase(Locale.ROOT)).build().getDisplayCountry(Locale.SIMPLIFIED_CHINESE)
            }.getOrDefault("").takeIf { it.isNotBlank() && !it.equals(code, true) } ?: ""
        }
    }
}
