/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import org.json.JSONArray
import org.json.JSONObject

/**
 * Core settings modelled on v2rayNG's "核心设置": TLS fragment, Mux, DNS (remote, direct, hosts,
 * optimistic cache, parallel query), latency test and log level. Stored as one JSON string.
 * Pure Kotlin (org.json only).
 */
data class XrayCoreOptions(
    val fragment: Boolean = false,
    val fragmentPackets: String = "tlshello",
    val fragmentLength: String = "50-100",
    val fragmentInterval: String = "10-20",
    val fragmentMaxSplit: String = "10",
    val mux: Boolean = false,
    val muxConcurrency: Int = 8,
    val muxXudpConcurrency: Int = 8,
    val muxXudpQuic: String = "reject",
    /** Direct DNS for mainland domains; plain IPs are queried over UDP, directly. */
    val domesticDns: String = DEFAULT_DOMESTIC_DNS,
    /** Extra hosts, `domain:address` separated by commas or new lines. */
    val hosts: String = "",
    val serveStale: Boolean = false,
    val parallelQuery: Boolean = false,
    val delayTestUrl: String = DEFAULT_DELAY_TEST_URL,
    val testConcurrency: Int = 3,
    val logLevel: String = "warning",
    /** After updating a subscription from the Xray page: test its nodes, then sort / drop failures. */
    val autoTestAfterUpdate: Boolean = false,
    val autoSortAfterTest: Boolean = false,
    val autoRemoveInvalidAfterTest: Boolean = false,
    /** Where geosite.dat / geoip.dat (and their .sha256sum) are downloaded from; empty = [DEFAULT_GEO_URL]. */
    val geoUrl: String = "",
) {
    fun toJson(): String =
        JSONObject()
            .put("fragment", fragment).put("fragmentPackets", fragmentPackets).put("fragmentLength", fragmentLength)
            .put("fragmentInterval", fragmentInterval).put("fragmentMaxSplit", fragmentMaxSplit)
            .put("mux", mux).put("muxConcurrency", muxConcurrency).put("muxXudpConcurrency", muxXudpConcurrency)
            .put("muxXudpQuic", muxXudpQuic)
            .put("domesticDns", domesticDns).put("hosts", hosts).put("serveStale", serveStale).put("parallelQuery", parallelQuery)
            .put("delayTestUrl", delayTestUrl).put("testConcurrency", testConcurrency).put("logLevel", logLevel)
            .put("autoTest", autoTestAfterUpdate).put("autoSort", autoSortAfterTest).put("autoRemoveInvalid", autoRemoveInvalidAfterTest)
            .put("geoUrl", geoUrl)
            .toString()

    /** Parsed [hosts]: domain -> one or more addresses. */
    fun userHosts(): Map<String, List<String>> =
        hosts.split(',', '\n', '，').map { it.trim() }.filter { it.contains(':') }.associate {
            val domain = it.substringBefore(':').trim()
            domain to it.substringAfter(':').split(' ', ';').map { a -> a.trim() }.filter { a -> a.isNotEmpty() }
        }.filter { (k, v) -> k.isNotEmpty() && v.isNotEmpty() }

    companion object {
        const val DEFAULT_DOMESTIC_DNS = "https+local://223.5.5.5/dns-query"
        const val DEFAULT_DELAY_TEST_URL = "https://www.gstatic.com/generate_204"
        /** Loyalsoldier/v2ray-rules-dat, what v2rayNG uses; each file has a .sha256sum next to it. */
        const val DEFAULT_GEO_URL = "https://github.com/Loyalsoldier/v2ray-rules-dat/releases/latest/download"
        val LOG_LEVELS = listOf("debug", "info", "warning", "error", "none")
        val FRAGMENT_PACKETS = listOf("tlshello", "1-3")
        val XUDP_QUIC = listOf("reject", "allow", "skip")

        fun fromJson(json: String): XrayCoreOptions {
            val o = runCatching { JSONObject(json) }.getOrNull() ?: return XrayCoreOptions()
            val d = XrayCoreOptions()
            fun s(k: String, def: String) = o.optString(k, def).ifBlank { def }
            return XrayCoreOptions(
                fragment = o.optBoolean("fragment", d.fragment),
                fragmentPackets = s("fragmentPackets", d.fragmentPackets),
                fragmentLength = s("fragmentLength", d.fragmentLength),
                fragmentInterval = s("fragmentInterval", d.fragmentInterval),
                fragmentMaxSplit = s("fragmentMaxSplit", d.fragmentMaxSplit),
                mux = o.optBoolean("mux", d.mux),
                muxConcurrency = o.optInt("muxConcurrency", d.muxConcurrency).coerceIn(-1, 1024),
                muxXudpConcurrency = o.optInt("muxXudpConcurrency", d.muxXudpConcurrency).coerceIn(-1, 1024),
                muxXudpQuic = s("muxXudpQuic", d.muxXudpQuic).takeIf { it in XUDP_QUIC } ?: d.muxXudpQuic,
                domesticDns = s("domesticDns", d.domesticDns),
                hosts = o.optString("hosts", d.hosts),
                serveStale = o.optBoolean("serveStale", d.serveStale),
                parallelQuery = o.optBoolean("parallelQuery", d.parallelQuery),
                delayTestUrl = s("delayTestUrl", d.delayTestUrl),
                testConcurrency = o.optInt("testConcurrency", d.testConcurrency).coerceIn(1, 16),
                logLevel = s("logLevel", d.logLevel).takeIf { it in LOG_LEVELS } ?: d.logLevel,
                autoTestAfterUpdate = o.optBoolean("autoTest", d.autoTestAfterUpdate),
                autoSortAfterTest = o.optBoolean("autoSort", d.autoSortAfterTest),
                autoRemoveInvalidAfterTest = o.optBoolean("autoRemoveInvalid", d.autoRemoveInvalidAfterTest),
                geoUrl = o.optString("geoUrl", d.geoUrl).trim(),
            )
        }

        /** Well-known DNS names pinned to their addresses, as v2rayNG does, so DoH by name needs no lookup. */
        val BUILTIN_HOSTS: Map<String, List<String>> = mapOf(
            "dns.alidns.com" to listOf("223.5.5.5", "223.6.6.6", "2400:3200::1", "2400:3200:baba::1"),
            "doh.pub" to listOf("1.12.12.12", "120.53.53.53"),
            "dot.pub" to listOf("1.12.12.12", "120.53.53.53"),
            "dns.google" to listOf("8.8.8.8", "8.8.4.4", "2001:4860:4860::8888", "2001:4860:4860::8844"),
            "cloudflare-dns.com" to listOf("104.16.248.249", "104.16.249.249", "2606:4700::6810:f8f9", "2606:4700::6810:f9f9"),
            "one.one.one.one" to listOf("1.1.1.1", "1.0.0.1", "2606:4700:4700::1111", "2606:4700:4700::1001"),
            "dns.quad9.net" to listOf("9.9.9.9", "149.112.112.112", "2620:fe::fe", "2620:fe::9"),
            "dns.sb" to listOf("185.222.222.222", "45.11.45.11", "2a09::", "2a11::"),
            "engage.cloudflareclient.com" to listOf("162.159.192.1"),
        )

        /** A JSON array of addresses, or a single string when there is one. */
        fun hostValue(addresses: List<String>): Any = if (addresses.size == 1) addresses[0] else JSONArray(addresses)
    }
}
