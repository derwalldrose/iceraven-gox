/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import org.json.JSONArray
import org.json.JSONObject

/**
 * Routing rules like v2rayNG's: an ordered list of rules, each sending matching traffic to the
 * proxy, direct or block. The presets are v2rayNG's `custom_routing_white/black/global` assets.
 * Pure Kotlin (org.json only).
 */
object XrayRouting {
    const val PROXY = "proxy"
    const val DIRECT = "direct"
    const val BLOCK = "block"

    val OUTBOUNDS = linkedMapOf(PROXY to "代理", DIRECT to "直连", BLOCK to "阻断")

    /** Xray `routing.domainStrategy` values; v2rayNG defaults to AsIs. */
    val DOMAIN_STRATEGIES = listOf("AsIs", "IPIfNonMatch", "IPOnDemand")
    const val DEFAULT_DOMAIN_STRATEGY = "AsIs"

    data class Rule(
        var remarks: String = "",
        var outboundTag: String = PROXY,
        var domain: List<String> = emptyList(),
        var ip: List<String> = emptyList(),
        var port: String = "",
        var network: String = "",
        var protocol: List<String> = emptyList(),
        var enabled: Boolean = true,
    ) {
        /** Xray needs at least one condition per rule. */
        val hasCondition: Boolean
            get() = domain.isNotEmpty() || ip.isNotEmpty() || port.isNotBlank() || network.isNotBlank() || protocol.isNotEmpty()

        /** "直连 · geosite:cn" for the rule list. */
        fun summary(): String {
            val what = listOfNotNull(
                domain.takeIf { it.isNotEmpty() }?.let { it.take(2).joinToString(", ") + if (it.size > 2) " 等 ${it.size} 项" else "" },
                ip.takeIf { it.isNotEmpty() }?.let { it.take(2).joinToString(", ") + if (it.size > 2) " 等 ${it.size} 项" else "" },
                network.takeIf { it.isNotBlank() },
                port.takeIf { it.isNotBlank() }?.let { "端口 $it" },
                protocol.takeIf { it.isNotEmpty() }?.joinToString(", "),
            )
            return (OUTBOUNDS[outboundTag] ?: outboundTag) + " · " + what.joinToString(" · ").ifEmpty { "（无条件，不生效）" }
        }
    }

    enum class Preset(val label: String) {
        WHITE("绕过大陆（白名单）"),
        BLACK("黑名单（只代理被墙的网站）"),
        GLOBAL("全局"),
    }

    private val CN_DNS_IPS = listOf(
        "223.5.5.5", "223.6.6.6", "2400:3200::1", "2400:3200:baba::1", "119.29.29.29", "1.12.12.12", "120.53.53.53",
        "2402:4e00::", "2402:4e00:1::", "180.76.76.76", "2400:da00::6666", "114.114.114.114", "114.114.115.115",
        "114.114.114.119", "114.114.115.119", "114.114.114.110", "114.114.115.110", "180.184.1.1", "180.184.2.2",
        "101.226.4.6", "218.30.118.6", "123.125.81.6", "140.207.198.6", "1.2.4.8", "210.2.4.8", "52.80.66.66",
        "117.50.22.22", "2400:7fc0:849e:200::4", "2404:c2c0:85d8:901::4", "117.50.10.10", "52.80.52.52",
        "2400:7fc0:849e:200::8", "2404:c2c0:85d8:901::8", "117.50.60.30", "52.80.60.30",
    )
    private val FOREIGN_DNS_IPS = listOf(
        "1.1.1.1", "1.0.0.1", "2606:4700:4700::1111", "2606:4700:4700::1001", "1.1.1.2", "1.0.0.2",
        "2606:4700:4700::1112", "2606:4700:4700::1002", "1.1.1.3", "1.0.0.3", "2606:4700:4700::1113",
        "2606:4700:4700::1003", "8.8.8.8", "8.8.4.4", "2001:4860:4860::8888", "2001:4860:4860::8844",
        "94.140.14.14", "94.140.15.15", "2a10:50c0::ad1:ff", "2a10:50c0::ad2:ff", "94.140.14.15", "94.140.15.16",
        "2a10:50c0::bad1:ff", "2a10:50c0::bad2:ff", "94.140.14.140", "94.140.14.141", "2a10:50c0::1:ff",
        "2a10:50c0::2:ff", "208.67.222.222", "208.67.220.220", "2620:119:35::35", "2620:119:53::53",
        "208.67.222.123", "208.67.220.123", "2620:119:35::123", "2620:119:53::123", "9.9.9.9", "149.112.112.112",
        "2620:fe::9", "2620:fe::fe", "9.9.9.11", "149.112.112.11", "2620:fe::11", "2620:fe::fe:11", "9.9.9.10",
        "149.112.112.10", "2620:fe::10", "2620:fe::fe:10", "77.88.8.8", "77.88.8.1", "2a02:6b8::feed:0ff",
        "2a02:6b8:0:1::feed:0ff", "77.88.8.88", "77.88.8.2", "2a02:6b8::feed:bad", "2a02:6b8:0:1::feed:bad",
        "77.88.8.7", "77.88.8.3", "2a02:6b8::feed:a11", "2a02:6b8:0:1::feed:a11",
    )

    fun preset(preset: Preset): List<Rule> {
        val blockQuic = Rule("阻断udp443", BLOCK, port = "443", network = "udp")
        val lanIp = Rule("绕过局域网IP", DIRECT, ip = listOf("geoip:private"))
        val lanDomain = Rule("绕过局域网域名", DIRECT, domain = listOf("geosite:private"))
        val google = Rule("代理Google", PROXY, domain = listOf("geosite:google"))
        return when (preset) {
            Preset.WHITE -> listOf(
                blockQuic, google, lanIp, lanDomain,
                Rule("绕过中国公共DNSIP", DIRECT, ip = CN_DNS_IPS),
                Rule("绕过中国公共DNS域名", DIRECT, domain = listOf("domain:alidns.com", "domain:doh.pub", "domain:dot.pub", "domain:360.cn", "domain:onedns.net")),
                Rule("绕过中国IP", DIRECT, ip = listOf("geoip:cn")),
                Rule("绕过中国域名", DIRECT, domain = listOf("geosite:cn")),
            )
            Preset.BLACK -> listOf(
                blockQuic, google, lanIp, lanDomain,
                Rule("代理海外公共DNSIP", PROXY, ip = FOREIGN_DNS_IPS),
                Rule(
                    "代理海外公共DNS域名", PROXY,
                    domain = listOf(
                        "domain:cloudflare-dns.com", "domain:one.one.one.one", "domain:dns.google", "domain:adguard-dns.com",
                        "domain:opendns.com", "domain:umbrella.com", "domain:quad9.net", "domain:yandex.net",
                    ),
                ),
                Rule("代理IP", PROXY, ip = listOf("geoip:facebook", "geoip:fastly", "geoip:google", "geoip:netflix", "geoip:telegram", "geoip:twitter")),
                Rule("代理GFW", PROXY, domain = listOf("geosite:gfw", "geosite:greatfire")),
                Rule("最终直连", DIRECT, port = "0-65535"),
            )
            Preset.GLOBAL -> listOf(blockQuic, lanIp, lanDomain, Rule("最终代理", PROXY, port = "0-65535"))
        }
    }

    /** Saved rules, or the preset matching the old two-way mode setting when none are saved yet. */
    fun load(json: String, legacyMode: String): List<Rule> =
        if (json.isBlank()) preset(if (legacyMode == "global") Preset.GLOBAL else Preset.WHITE) else fromJson(json)

    fun toJson(rules: List<Rule>): String {
        val array = JSONArray()
        for (r in rules) {
            val o = JSONObject().put("remarks", r.remarks).put("outboundTag", r.outboundTag).put("enabled", r.enabled)
            if (r.domain.isNotEmpty()) o.put("domain", JSONArray(r.domain))
            if (r.ip.isNotEmpty()) o.put("ip", JSONArray(r.ip))
            if (r.port.isNotBlank()) o.put("port", r.port)
            if (r.network.isNotBlank()) o.put("network", r.network)
            if (r.protocol.isNotEmpty()) o.put("protocol", JSONArray(r.protocol))
            array.put(o)
        }
        return array.toString()
    }

    fun fromJson(json: String): List<Rule> {
        val array = runCatching { JSONArray(json) }.getOrNull() ?: return preset(Preset.WHITE)
        fun list(o: JSONObject, key: String): List<String> {
            val a = o.optJSONArray(key) ?: return emptyList()
            return (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }
        }
        return (0 until array.length()).mapNotNull { array.optJSONObject(it) }.map { o ->
            Rule(
                remarks = o.optString("remarks"),
                outboundTag = o.optString("outboundTag").ifBlank { PROXY },
                domain = list(o, "domain"),
                ip = list(o, "ip"),
                port = o.optString("port"),
                network = o.optString("network"),
                protocol = list(o, "protocol"),
                enabled = o.optBoolean("enabled", true),
            )
        }
    }

    /** The Xray `routing.rules` entry for [rule], or null when it is off or has no condition. */
    fun toXray(rule: Rule): JSONObject? {
        if (!rule.enabled || !rule.hasCondition) return null
        val o = JSONObject().put("type", "field").put("outboundTag", rule.outboundTag)
        if (rule.domain.isNotEmpty()) o.put("domain", JSONArray(rule.domain))
        if (rule.ip.isNotEmpty()) o.put("ip", JSONArray(rule.ip))
        if (rule.port.isNotBlank()) o.put("port", rule.port)
        if (rule.network.isNotBlank()) o.put("network", rule.network)
        if (rule.protocol.isNotEmpty()) o.put("protocol", JSONArray(rule.protocol))
        return o
    }

    /** Splits user input on newlines and commas. */
    fun split(text: String): List<String> = text.split('\n', ',').map { it.trim() }.filter { it.isNotEmpty() }
}
