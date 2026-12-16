/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.util.Base64

/**
 * Share links (vless, vmess, trojan, ss, hysteria2, socks) or a raw Xray outbound JSON, turned
 * into an Xray outbound, plus the full config the browser runs. No Android types, so it can be
 * tested on a plain JVM.
 */
object XrayConfig {
    /**
     * @property socksPort Local SOCKS5 port on 127.0.0.1. It requires [socksUser]/[socksPass], so
     *   other apps on the device cannot use it; the browser reaches it through [SocksBridge].
     */
    data class Options(
        val socksPort: Int,
        val socksUser: String,
        val socksPass: String,
        /** v2rayNG-style rules in order; empty sends everything through the node. */
        val rules: List<XrayRouting.Rule> = emptyList(),
        val domainStrategy: String = XrayRouting.DEFAULT_DOMAIN_STRATEGY,
        val doh: String = DEFAULT_DOH,
        val directSites: List<String> = emptyList(),
        val proxySites: List<String> = emptyList(),
        /**
         * Server host name -> IPv4 address resolved by the app. Xray then dials the node by IP
         * instead of using the system resolver, which the linux/arm build cannot reach on Android.
         */
        val serverHosts: Map<String, String> = emptyMap(),
        val core: XrayCoreOptions = XrayCoreOptions(),
        /** For a policy group or chain [link]: the member nodes (chain: in connection order). */
        val members: List<String> = emptyList(),
        /** EasyTier's SOCKS5 port and what goes there; null when EasyTier is off. */
        val easyTier: EasyTierRoute? = null,
        /**
         * VPN mode: a `tun` inbound reads other apps' packets from the VPN interface (handed over as
         * stdin), with their DNS answered by the DNS module.
         */
        val tun: Boolean = false,
    )

    const val TAG_TUN = "tun-in"
    private const val TAG_DNS_OUT = "dns-out"
    const val TUN_MTU = 1500

    /**
     * Traffic to [cidrs] and to `<name>.et.net` ([names]: label -> virtual IP) goes to EasyTier's
     * SOCKS5 server on 127.0.0.1:[socksPort], before any other rule.
     */
    data class EasyTierRoute(val socksPort: Int, val cidrs: List<String>, val names: Map<String, String>)

    /** No node: everything that would go through a node goes direct (EasyTier-only mode). */
    const val DIRECT_LINK = "direct://"
    const val TAG_EASYTIER = "easytier"

    const val DEFAULT_DOH = "https://8.8.8.8/dns-query"
    private const val WARP_ADDRESS_V4 = "172.16.0.2/32"
    private const val WIREGUARD_MTU = 1280
    const val WARP_MASQUE_SNI = "consumer-masque.cloudflareclient.com"
    private const val TAG_DNS = "dns-module"
    private const val TAG_BALANCER = "balancer"
    private const val GROUP_MEMBER_PREFIX = "proxy-g-"
    private const val CHAIN_HOP_PREFIX = "proxy-c-"
    private const val TAG_DOMESTIC_DNS = "domestic-dns"

    /** A display name for [link]: the `#fragment` of a share link, `ps` of vmess, or host:port. */
    fun nameOf(link: String): String {
        val text = link.trim()
        if (text == DIRECT_LINK) return "直连"
        runCatching {
            if (text.startsWith("vmess://", true)) {
                val json = JSONObject(decodeBase64(text.substring(8)))
                return json.optString("ps").ifBlank { json.optString("add") + ":" + json.optString("port") }
            }
            if (text.startsWith("{")) {
                val json = JSONObject(text)
                return json.optString("tag").ifBlank { json.optString("protocol", "outbound") }
            }
            val fragment = text.substringAfter('#', "")
            if (fragment.isNotBlank()) return decode(fragment)
            val link2 = parse(text)
            return "${link2.host}:${link2.port}"
        }
        return text.take(40)
    }

    /** Server host and port of [link] (for WireGuard, the first peer's endpoint). */
    fun endpointOf(link: String): Pair<String, Int>? =
        runCatching { endpointOf(outbound(link)) }.getOrNull()

    private fun endpointOf(out: JSONObject): Pair<String, Int>? {
        val s = out.optJSONObject("settings") ?: return null
        val peer = s.optJSONArray("peers")?.optJSONObject(0)
        if (peer != null) {
            val endpoint = peer.optString("endpoint")
            val host = if (endpoint.startsWith("[")) endpoint.substringAfter('[').substringBefore(']') else endpoint.substringBeforeLast(':')
            val port = endpoint.substringAfterLast(':').toIntOrNull() ?: return null
            return if (host.isNotBlank()) host to port else null
        }
        val host = s.optString("address")
        val port = s.optInt("port")
        return if (host.isNotBlank() && port > 0) host to port else null
    }

    /** The Xray outbound (tag `proxy`) for [link]; throws [IllegalArgumentException] with a readable reason. */
    fun outbound(link: String): JSONObject {
        val text = link.trim()
        val scheme = text.substringBefore("://", "").lowercase()
        val out =
            when {
                text.startsWith("{") -> JSONObject(text)
                XrayProfiles.isComposite(text) -> throw IllegalArgumentException("策略组和链式代理没有单独的出站")
                scheme == "vless" -> vless(parse(text))
                scheme == "trojan" -> trojan(parse(text))
                scheme == "vmess" -> vmess(text.substring(8))
                scheme == "ss" -> shadowsocks(text.substring(5))
                scheme == "hysteria2" || scheme == "hy2" -> hysteria2(parse(text))
                scheme == "socks" || scheme == "socks5" -> socks(parse(text))
                scheme == "http" || scheme == "https" -> http(parse(text), scheme == "https")
                scheme == "wireguard" || scheme == "wg" -> wireguard(parse(text))
                scheme == "masque" -> masque(parse(text))
                text == DIRECT_LINK -> freedom()
                scheme == TsubasaNode.SCHEME -> tsubasaPlaceholder(text)
                else -> throw IllegalArgumentException("不支持的链接类型：${scheme.ifEmpty { "?" }}")
            }
        out.put("tag", "proxy")
        return out
    }

    /** The complete config: a SOCKS inbound for the browser, the proxy, direct and block outbounds. */
    fun build(link: String, options: Options): JSONObject {
        // Mainland domains resolve through the direct DNS, the rest through the remote DoH (via the
        // node). DNS is only used for direct connections and for IPIfNonMatch/IPOnDemand.
        val core = options.core
        val dns = JSONArray()
        dns.put(
            JSONObject()
                .put("address", core.domesticDns.ifBlank { XrayCoreOptions.DEFAULT_DOMESTIC_DNS })
                .put("domains", JSONArray().put("geosite:cn"))
                .put("skipFallback", true)
                .put("tag", TAG_DOMESTIC_DNS),
        )
        if (link.trim() == DIRECT_LINK) {
            // Without a node the remote DoH would be dialled direct and fail; the direct DNS answers all.
            dns.getJSONObject(0).remove("domains")
            dns.getJSONObject(0).remove("skipFallback")
        } else {
            dns.put(options.doh.ifBlank { DEFAULT_DOH })
        }

        val rules = JSONArray()
        // Queries of the DNS module itself: the direct DNS goes direct, the remote one through the node.
        rules.put(JSONObject().put("type", "field").put("inboundTag", JSONArray().put(TAG_DOMESTIC_DNS)).put("outboundTag", "direct"))
        rules.put(JSONObject().put("type", "field").put("inboundTag", JSONArray().put(TAG_DNS)).put("outboundTag", "proxy"))
        // Apps in VPN mode ask any DNS server on port 53; the DNS module answers, with the same split.
        if (options.tun) {
            rules.put(
                JSONObject().put("type", "field").put("inboundTag", JSONArray().put(TAG_TUN))
                    .put("port", "53").put("outboundTag", TAG_DNS_OUT),
            )
        }
        // The virtual network comes before everything else, so "private IPs go direct" cannot catch it.
        options.easyTier?.let { et ->
            if (et.cidrs.isNotEmpty()) {
                rules.put(JSONObject().put("type", "field").put("ip", JSONArray(et.cidrs)).put("outboundTag", TAG_EASYTIER))
            }
            rules.put(
                JSONObject().put("type", "field")
                    .put("domain", JSONArray().put("domain:" + EasyTierOptions.DNS_SUFFIX))
                    .put("outboundTag", TAG_EASYTIER),
            )
        }
        fun rule(tag: String, domains: List<String>) {
            if (domains.isEmpty()) return
            val list = JSONArray()
            domains.forEach { list.put("domain:$it") }
            rules.put(JSONObject().put("type", "field").put("domain", list).put("outboundTag", tag))
        }
        // Per-site choices from the main menu come first, then the rule list.
        rule("direct", options.directSites)
        rule("proxy", options.proxySites)
        options.rules.forEach { r -> XrayRouting.toXray(r)?.let { rules.put(it) } }

        require(options.socksPort in 1..65535 && options.socksUser.isNotEmpty() && options.socksPass.isNotEmpty()) {
            "SOCKS inbound needs a port and credentials"
        }
        val account = JSONObject().put("user", options.socksUser).put("pass", options.socksPass)
        val inbound =
            JSONObject()
                .put("tag", "socks-in")
                .put("listen", "127.0.0.1")
                .put("port", options.socksPort)
                .put("protocol", "socks")
                .put("settings", JSONObject().put("auth", "password").put("accounts", JSONArray().put(account)).put("udp", false))
                .put(
                    "sniffing",
                    JSONObject().put("enabled", true).put("destOverride", JSONArray().put("http").put("tls")).put("routeOnly", true),
                )

        val inbounds = JSONArray().put(inbound)
        if (options.tun) {
            inbounds.put(
                JSONObject()
                    .put("tag", TAG_TUN)
                    .put("port", 0)
                    .put("protocol", "tun")
                    // The name is only checked against the interface; Android names it itself.
                    .put("settings", JSONObject().put("name", "gox0").put("mtu", TUN_MTU))
                    .put(
                        "sniffing",
                        JSONObject().put("enabled", true).put("destOverride", JSONArray().put("http").put("tls").put("quic")).put("routeOnly", true),
                    ),
            )
        }

        val dnsConfig = JSONObject().put("servers", dns).put("queryStrategy", "UseIPv4").put("tag", TAG_DNS)
        if (core.serveStale) dnsConfig.put("serveStale", true)
        if (core.parallelQuery) dnsConfig.put("enableParallelQuery", true)
        val hosts = JSONObject()
        XrayCoreOptions.BUILTIN_HOSTS.forEach { (k, v) -> hosts.put(k, XrayCoreOptions.hostValue(v)) }
        // Domains a rule blocks resolve to loopback, as in v2rayNG.
        options.rules.filter { it.enabled && it.outboundTag == XrayRouting.BLOCK }.flatMap { it.domain }
            .forEach { hosts.put(it, "127.0.0.1") }
        options.easyTier?.names?.forEach { (label, ip) -> hosts.put("$label.${EasyTierOptions.DNS_SUFFIX}", ip) }
        core.userHosts().forEach { (k, v) -> hosts.put(k, XrayCoreOptions.hostValue(v)) }
        dnsConfig.put("hosts", hosts)

        val proxies = mutableListOf<JSONObject>()
        var balancer: JSONObject? = null
        var observatory: Pair<String, JSONObject>? = null
        when {
            link.startsWith(XrayProfiles.GROUP_SCHEME, true) -> {
                val g = XrayProfiles.parseGroup(link)
                require(options.members.isNotEmpty()) { "策略组“${g.name}”没有匹配的节点" }
                options.members.forEachIndexed { i, m ->
                    proxies += outbound(m).put("tag", "$GROUP_MEMBER_PREFIX${i + 1}").also { applyCore(it, core) }
                }
                balancer = JSONObject()
                    .put("tag", TAG_BALANCER)
                    .put("selector", JSONArray().put(GROUP_MEMBER_PREFIX))
                    .put("strategy", JSONObject().put("type", g.strategy))
                    // Until the first probe (or when all fail) use the first member, never "direct".
                    .put("fallbackTag", "${GROUP_MEMBER_PREFIX}1")
                observatory =
                    if (g.strategy == "leastLoad") {
                        "burstObservatory" to JSONObject()
                            .put("subjectSelector", JSONArray().put(GROUP_MEMBER_PREFIX))
                            .put(
                                "pingConfig",
                                JSONObject().put("destination", core.delayTestUrl).put("connectivity", "")
                                    .put("interval", g.interval).put("sampling", 2).put("timeout", "30s"),
                            )
                    } else {
                        "observatory" to JSONObject()
                            .put("subjectSelector", JSONArray().put(GROUP_MEMBER_PREFIX))
                            .put("probeURL", core.delayTestUrl)
                            .put("probeInterval", g.interval)
                            .put("enableConcurrency", true)
                    }
            }
            link.startsWith(XrayProfiles.CHAIN_SCHEME, true) -> {
                require(options.members.size >= 2) { "链式代理至少要两个节点" }
                val hops = options.members.mapIndexed { i, m ->
                    outbound(m).put("tag", if (i == options.members.lastIndex) "proxy" else "$CHAIN_HOP_PREFIX${i + 1}")
                }
                // The exit is dialled through the hop before it, and so on back to the first hop.
                for (i in 1 until hops.size) {
                    val stream = hops[i].optJSONObject("streamSettings") ?: JSONObject().also { hops[i].put("streamSettings", it) }
                    val sockopt = stream.optJSONObject("sockopt") ?: JSONObject().also { stream.put("sockopt", it) }
                    sockopt.put("dialerProxy", hops[i - 1].getString("tag"))
                }
                hops.forEach { applyCore(it, core) }
                proxies += hops.asReversed()
            }
            else -> proxies += outbound(link).also { applyCore(it, core) }
        }
        for (proxy in proxies) {
            val endpoint = endpointOf(proxy) ?: continue
            val serverIp = options.serverHosts[endpoint.first] ?: continue
            hosts.put(endpoint.first, serverIp)
            // WireGuard dials the endpoint itself; give it the address directly.
            proxy.optJSONObject("settings")?.optJSONArray("peers")?.optJSONObject(0)?.put("endpoint", serverIp + ":" + endpoint.second)
            val stream = proxy.optJSONObject("streamSettings") ?: JSONObject().also { proxy.put("streamSettings", it) }
            val sockopt = stream.optJSONObject("sockopt") ?: JSONObject().also { stream.put("sockopt", it) }
            sockopt.put("domainStrategy", "UseIPv4")
        }
        // A node inside the virtual network (say a SOCKS proxy on a home box at 10.144.144.200) is
        // only reachable through EasyTier; the phone itself has no route there.
        options.easyTier?.let { et ->
            for (proxy in proxies) {
                if (!inVirtualNetwork(endpointOf(proxy)?.first ?: continue, et)) continue
                val stream = proxy.optJSONObject("streamSettings") ?: JSONObject().also { proxy.put("streamSettings", it) }
                val sockopt = stream.optJSONObject("sockopt") ?: JSONObject().also { stream.put("sockopt", it) }
                // Later hops of a chain are already dialled through the hop before them.
                if (!sockopt.has("dialerProxy")) sockopt.put("dialerProxy", TAG_EASYTIER)
            }
        }
        val strategy = options.domainStrategy.takeIf { it in XrayRouting.DOMAIN_STRATEGIES } ?: XrayRouting.DEFAULT_DOMAIN_STRATEGY
        if (balancer != null) {
            // Everything that would go to "proxy" goes to the balancer instead, including unmatched traffic.
            for (i in 0 until rules.length()) {
                val r = rules.getJSONObject(i)
                if (r.optString("outboundTag") == "proxy") {
                    r.remove("outboundTag")
                    r.put("balancerTag", TAG_BALANCER)
                }
            }
            val last = JSONObject().put("type", "field").put("balancerTag", TAG_BALANCER)
            // With IPIfNonMatch a catch-all network rule would stop the second (IP) pass; match by IP instead.
            if (strategy == "AsIs") last.put("network", "tcp,udp") else last.put("ip", JSONArray().put("0.0.0.0/0").put("::/0"))
            rules.put(last)
        }

        val outbounds = JSONArray()
        proxies.forEach { outbounds.put(it) }
        outbounds
            .put(
                JSONObject()
                    .put("tag", "direct")
                    .put("protocol", "freedom")
                    .put("streamSettings", JSONObject().put("sockopt", JSONObject().put("domainStrategy", "UseIPv4"))),
            )
            .put(JSONObject().put("tag", "block").put("protocol", "blackhole"))
        if (options.tun) outbounds.put(JSONObject().put("tag", TAG_DNS_OUT).put("protocol", "dns"))
        options.easyTier?.let { et ->
            val server = JSONObject().put("address", "127.0.0.1").put("port", et.socksPort)
            outbounds.put(
                JSONObject()
                    .put("tag", TAG_EASYTIER)
                    .put("protocol", "socks")
                    .put("settings", JSONObject().put("servers", JSONArray().put(server)))
                    // Send the virtual IP, not "name.et.net": EasyTier would look names up in public DNS.
                    .put("targetStrategy", "UseIPv4"),
            )
        }
        val routing = JSONObject().put("domainStrategy", strategy).put("rules", rules)
        balancer?.let { routing.put("balancers", JSONArray().put(it)) }
        val config = JSONObject()
            .put("log", JSONObject().put("loglevel", core.logLevel))
            .put("dns", dnsConfig)
            .put("inbounds", inbounds)
            .put("outbounds", outbounds)
            .put("routing", routing)
        observatory?.let { config.put(it.first, it.second) }
        return config
    }

    /** [host] is a virtual-network address (in one of the routed CIDRs) or a `name.et.net` peer name. */
    internal fun inVirtualNetwork(host: String, et: EasyTierRoute): Boolean {
        if (host.endsWith("." + EasyTierOptions.DNS_SUFFIX, ignoreCase = true)) return true
        return et.cidrs.any { cidr ->
            val len = cidr.substringAfter('/', "")
            len.isNotEmpty() && EasyTierOptions.network("$host/$len") == cidr
        }
    }

    private fun freedom(): JSONObject =
        JSONObject().put("protocol", "freedom")
            .put("streamSettings", JSONObject().put("sockopt", JSONObject().put("domainStrategy", "UseIPv4")))

    /**
     * v2rayNG's global outbound options: Mux for VLESS/VMess (not with xhttp; TCP mux off with a
     * flow), and TLS ClientHello fragmentation via `finalmask` for TLS/REALITY.
     */
    fun applyCore(proxy: JSONObject, core: XrayCoreOptions) {
        val protocol = proxy.optString("protocol")
        val stream = proxy.optJSONObject("streamSettings")
        val network = stream?.optString("network").orEmpty()
        if (core.mux && protocol in setOf("vless", "vmess") && network != "xhttp") {
            val flow = proxy.optJSONObject("settings")?.optString("flow").orEmpty()
            proxy.put(
                "mux",
                JSONObject()
                    .put("enabled", true)
                    .put("concurrency", if (flow.isNotEmpty()) -1 else core.muxConcurrency)
                    .put("xudpConcurrency", core.muxXudpConcurrency)
                    .put("xudpProxyUDP443", core.muxXudpQuic),
            )
        }
        val security = stream?.optString("security").orEmpty()
        val chained = stream?.optJSONObject("sockopt")?.optString("dialerProxy").orEmpty().isNotEmpty()
        if (core.fragment && stream != null && security in setOf("tls", "reality") && !chained) {
            val packets = if (security == "reality" && core.fragmentPackets == "tlshello") "1-3" else core.fragmentPackets
            val fragment =
                JSONObject().put("type", "fragment").put(
                    "settings",
                    JSONObject()
                        .put("packets", packets)
                        .put("length", core.fragmentLength)
                        .put("delay", core.fragmentInterval)
                        .put("maxSplit", core.fragmentMaxSplit),
                )
            val mask = stream.optJSONObject("finalmask") ?: JSONObject().also { stream.put("finalmask", it) }
            if ((mask.optJSONArray("tcp")?.length() ?: 0) == 0) mask.put("tcp", JSONArray().put(fragment))
        }
    }

    // ---- share links ----

    /**
     * A `tsubasa://` node is run by the app's yamabiko client, and the app replaces the link with
     * `socks://127.0.0.1:PORT` before building a config. This only checks the link; the outbound
     * points at a closed port so that, should it ever be used unreplaced, nothing goes out.
     */
    private fun tsubasaPlaceholder(text: String): JSONObject {
        TsubasaNode.parse(text)
        return JSONObject()
            .put("protocol", "socks")
            .put("settings", JSONObject().put("servers", JSONArray().put(JSONObject().put("address", "127.0.0.1").put("port", 1))))
    }

    /** `scheme://user@host:port/path?query#name`, with IPv6 hosts in brackets. */
    data class Link(
        val user: String,
        val host: String,
        val port: Int,
        val query: Map<String, String>,
        val name: String,
    ) {
        fun q(key: String): String = query[key].orEmpty()
    }

    fun parse(text: String): Link {
        val afterScheme = text.substringAfter("://")
        val name = decode(afterScheme.substringAfter('#', ""))
        val noFrag = afterScheme.substringBefore('#')
        val queryText = noFrag.substringAfter('?', "")
        // The user part may contain '/' (base64 WireGuard keys), so split on '@' before looking for a path.
        val beforeQuery = noFrag.substringBefore('?')
        val user = if (beforeQuery.contains('@')) decode(beforeQuery.substringBeforeLast('@')) else ""
        val hostPort = beforeQuery.substringAfterLast('@').substringBefore('/')
        val host: String
        val portText: String
        if (hostPort.startsWith("[")) {
            host = hostPort.substring(1, hostPort.indexOf(']').also { require(it > 0) { "地址格式错误" } })
            portText = hostPort.substringAfter("]:", "")
        } else {
            host = hostPort.substringBeforeLast(':')
            portText = hostPort.substringAfterLast(':', "")
        }
        val port = portText.toIntOrNull() ?: throw IllegalArgumentException("缺少端口")
        require(host.isNotBlank() && port in 1..65535) { "地址或端口无效" }
        val query =
            queryText.split('&').filter { it.isNotEmpty() }.associate {
                decode(it.substringBefore('=')) to decode(it.substringAfter('=', ""))
            }
        return Link(user, host, port, query, name)
    }

    private fun vless(l: Link): JSONObject {
        require(l.user.isNotBlank()) { "VLESS 缺少 UUID" }
        val settings =
            JSONObject()
                .put("address", l.host)
                .put("port", l.port)
                .put("id", l.user)
                .put("encryption", l.q("encryption").ifBlank { "none" })
        if (l.q("flow").isNotBlank()) settings.put("flow", l.q("flow"))
        return JSONObject().put("protocol", "vless").put("settings", settings).put("streamSettings", stream(l, l.q("type")))
    }

    private fun trojan(l: Link): JSONObject {
        require(l.user.isNotBlank()) { "Trojan 缺少密码" }
        val settings = JSONObject().put("address", l.host).put("port", l.port).put("password", l.user)
        val security = l.q("security").ifBlank { "tls" }
        return JSONObject().put("protocol", "trojan").put("settings", settings).put("streamSettings", stream(l, l.q("type"), security))
    }

    private fun vmess(payload: String): JSONObject {
        val j = JSONObject(decodeBase64(payload.substringBefore('#')))
        val port = j.optString("port").toIntOrNull() ?: j.optInt("port")
        require(j.optString("add").isNotBlank() && port in 1..65535) { "VMess 地址或端口无效" }
        val settings =
            JSONObject()
                .put("address", j.optString("add"))
                .put("port", port)
                .put("id", j.optString("id"))
                .put("security", j.optString("scy").ifBlank { "auto" })
        val query =
            mapOf(
                "host" to j.optString("host"),
                "path" to j.optString("path"),
                "serviceName" to j.optString("path"),
                "sni" to j.optString("sni"),
                "fp" to j.optString("fp"),
                "alpn" to j.optString("alpn"),
                "headerType" to j.optString("type"),
            )
        val link = Link(j.optString("id"), j.optString("add"), port, query, j.optString("ps"))
        val security = if (j.optString("tls") == "tls") "tls" else "none"
        return JSONObject().put("protocol", "vmess").put("settings", settings).put("streamSettings", stream(link, j.optString("net"), security))
    }

    /** SIP002 `ss://base64(method:pass)@host:port` and the legacy `ss://base64(method:pass@host:port)`. */
    private fun shadowsocks(payload: String): JSONObject {
        val body = payload.substringBefore('#').substringBefore('?').substringBefore('/')
        val method: String
        val password: String
        val host: String
        val port: Int
        if (body.contains('@')) {
            val userInfo = decode(body.substringBeforeLast('@'))
            val creds = if (userInfo.contains(':')) userInfo else decodeBase64(userInfo)
            method = creds.substringBefore(':')
            password = creds.substringAfter(':')
            val l = parse("ss://x@" + body.substringAfterLast('@'))
            host = l.host
            port = l.port
        } else {
            val plain = decodeBase64(body)
            method = plain.substringBefore(':')
            password = plain.substringAfter(':').substringBeforeLast('@')
            val l = parse("ss://x@" + plain.substringAfterLast('@'))
            host = l.host
            port = l.port
        }
        require(method.isNotBlank() && password.isNotBlank()) { "Shadowsocks 缺少加密方式或密码" }
        val settings = JSONObject().put("address", host).put("port", port).put("method", method).put("password", password)
        return JSONObject().put("protocol", "shadowsocks").put("settings", settings)
    }

    private fun hysteria2(l: Link): JSONObject {
        require(l.q("obfs").isBlank()) { "暂不支持 Hysteria2 obfs" }
        val tls = tlsSettings(l, defaultAlpn = "h3")
        val stream =
            JSONObject()
                .put("network", "hysteria")
                .put("security", "tls")
                .put("tlsSettings", tls)
                .put("hysteriaSettings", JSONObject().put("version", 2).put("auth", l.user))
        return JSONObject()
            .put("protocol", "hysteria")
            .put("settings", JSONObject().put("version", 2).put("address", l.host).put("port", l.port))
            .put("streamSettings", stream)
    }

    private fun socks(l: Link): JSONObject {
        val settings = JSONObject().put("address", l.host).put("port", l.port)
        if (l.user.isNotBlank()) {
            val creds = if (l.user.contains(':')) l.user else runCatching { decodeBase64(l.user) }.getOrDefault(l.user)
            settings.put("user", creds.substringBefore(':')).put("pass", creds.substringAfter(':', ""))
        }
        return JSONObject().put("protocol", "socks").put("settings", settings)
    }

    /** `http://[user:pass@]host:port` (HTTP CONNECT proxy); `https://` or security=tls for TLS. */
    private fun http(l: Link, https: Boolean): JSONObject {
        val settings = JSONObject().put("address", l.host).put("port", l.port)
        if (l.user.isNotBlank()) settings.put("user", l.user.substringBefore(':')).put("pass", l.user.substringAfter(':', ""))
        val out = JSONObject().put("protocol", "http").put("settings", settings)
        if (https || l.q("security") == "tls") {
            out.put("streamSettings", JSONObject().put("network", "raw").put("security", "tls").put("tlsSettings", tlsSettings(l)))
        }
        return out
    }

    /** v2rayNG's `wireguard://privateKey@host:port?publickey=&address=&reserved=&mtu=&presharedkey=`. */
    private fun wireguard(l: Link): JSONObject {
        require(l.user.isNotBlank()) { "WireGuard 缺少私钥" }
        require(l.q("publickey").isNotBlank()) { "WireGuard 缺少对端公钥 publickey" }
        val endpoint = (if (l.host.contains(':')) "[${l.host}]" else l.host) + ":" + l.port
        val peer = JSONObject().put("publicKey", l.q("publickey")).put("endpoint", endpoint)
        if (l.q("presharedkey").isNotBlank()) peer.put("preSharedKey", l.q("presharedkey"))
        val settings =
            JSONObject()
                .put("secretKey", l.user)
                .put("address", JSONArray(ipv4First(l.q("address"), WARP_ADDRESS_V4)))
                .put("peers", JSONArray().put(peer))
                .put("mtu", l.q("mtu").toIntOrNull() ?: WIREGUARD_MTU)
                // No root on Android: use the user-space stack.
                .put("noKernelTun", true)
        val reserved = l.q("reserved").split(',').mapNotNull { it.trim().toIntOrNull() }
        if (reserved.size == 3 && reserved.any { it != 0 }) settings.put("reserved", JSONArray(reserved))
        val out = JSONObject().put("protocol", "wireguard").put("settings", settings)
        if (l.q("dns").isNotBlank()) settings.put("remoteDNS", JSONArray(ipv4First(l.q("dns"), "")))
        return out
    }

    /**
     * v2rayNG's `masque://privateKey@host:port?publickey=&address=&dns=&host=&path=&alpn=&sni=`.
     * With a key pair it is a Cloudflare WARP node (client certificate, pinned server key).
     */
    private fun masque(l: Link): JSONObject {
        val alpn = l.q("alpn").ifBlank { "h3" }
        require(alpn == "h3" || alpn == "h2") { "MASQUE 的 alpn 只能是 h3 或 h2" }
        val settings = JSONObject().put("address", l.host).put("port", l.port)
            .put("remoteDNS", JSONArray(ipv4First(l.q("dns"), "1.1.1.1,1.0.0.1")))
        val masque = JSONObject()
        if (l.q("host").isNotBlank()) masque.put("host", l.q("host"))
        if (l.q("path").isNotBlank()) masque.put("path", l.q("path"))
        if (l.q("headers").isNotBlank()) {
            masque.put("headers", runCatching { JSONObject(l.q("headers")) }.getOrNull() ?: throw IllegalArgumentException("MASQUE headers 不是合法 JSON"))
        }
        val warp = l.user.isNotBlank() || l.q("publickey").isNotBlank()
        if (warp) {
            require(l.user.isNotBlank() && l.q("publickey").isNotBlank()) { "WARP 需要私钥和对端公钥" }
            masque.put(
                "warp",
                JSONObject().put("privateKey", l.user).put("publicKey", l.q("publickey"))
                    .put("address", JSONArray(ipv4First(l.q("address"), WARP_ADDRESS_V4).take(1))),
            )
        }
        val tls = JSONObject().put("serverName", l.q("sni").ifBlank { if (warp) WARP_MASQUE_SNI else l.q("host").ifBlank { l.host } })
            .put("alpn", JSONArray().put(alpn))
        if (alpn == "h2" && l.q("fp").isNotBlank()) tls.put("fingerprint", l.q("fp"))
        if (l.q("pcs").isNotBlank()) tls.put("pinnedPeerCertSha256", l.q("pcs"))
        val stream = JSONObject().put("network", "masque").put("security", "tls").put("tlsSettings", tls).put("masqueSettings", masque)
        return JSONObject().put("protocol", "masque").put("settings", settings).put("streamSettings", stream)
    }

    /** Comma-separated addresses; IPv4 ones only (IPv6 is off), else [fallback]. */
    private fun ipv4First(text: String, fallback: String): List<String> {
        val all = text.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        return all.filter { !it.contains(':') }.ifEmpty { fallback.split(',').map { it.trim() }.filter { it.isNotEmpty() } }
    }

    /** A WireGuard `.conf` file ([Interface] / [Peer]) as a `wireguard://` link; null if [text] is not one. */
    fun wireguardFromConf(text: String): String? {
        if (!text.contains("[Interface]", true) || !text.contains("[Peer]", true)) return null
        val iface = mutableMapOf<String, String>()
        val peer = mutableMapOf<String, String>()
        var section: MutableMap<String, String>? = null
        for (raw in text.lines()) {
            val line = raw.substringBefore('#').trim()
            when {
                line.equals("[Interface]", true) -> section = iface
                line.equals("[Peer]", true) -> section = if (peer.isEmpty()) peer else null
                line.contains('=') -> section?.put(line.substringBefore('=').trim().lowercase(), line.substringAfter('=').trim())
            }
        }
        val endpoint = peer["endpoint"] ?: return null
        val key = iface["privatekey"] ?: return null
        fun enc(v: String) = java.net.URLEncoder.encode(v, "UTF-8").replace("+", "%20")
        val q = linkedMapOf("publickey" to peer["publickey"].orEmpty(), "address" to iface["address"].orEmpty().replace(" ", ""))
        iface["mtu"]?.let { q["mtu"] = it }
        peer["presharedkey"]?.let { q["presharedkey"] = it }
        peer["reserved"]?.let { q["reserved"] = it.replace(" ", "") }
        return "wireguard://" + enc(key) + "@" + endpoint + "?" + q.entries.joinToString("&") { it.key + "=" + enc(it.value) } + "#" + enc("WireGuard")
    }

    /** Transport and TLS/REALITY settings from the common share-link query keys. */
    private fun stream(l: Link, type: String, defaultSecurity: String = "none"): JSONObject {
        val network =
            when (type.lowercase().ifBlank { "tcp" }) {
                "tcp", "raw" -> "raw"
                "ws", "websocket" -> "ws"
                "grpc", "gun" -> "grpc"
                "xhttp", "splithttp" -> "xhttp"
                "httpupgrade" -> "httpupgrade"
                else -> throw IllegalArgumentException("不支持的传输方式：$type")
            }
        val s = JSONObject().put("network", network)
        val host = l.q("host")
        val path = l.q("path")
        when (network) {
            "raw" ->
                if (l.q("headerType") == "http") {
                    val request = JSONObject().put("path", JSONArray().put(path.ifBlank { "/" }))
                    if (host.isNotBlank()) request.put("headers", JSONObject().put("Host", JSONArray().put(host)))
                    s.put("rawSettings", JSONObject().put("header", JSONObject().put("type", "http").put("request", request)))
                }
            "ws" -> s.put("wsSettings", JSONObject().put("path", path.ifBlank { "/" }).apply { if (host.isNotBlank()) put("host", host) })
            "httpupgrade" ->
                s.put("httpupgradeSettings", JSONObject().put("path", path.ifBlank { "/" }).apply { if (host.isNotBlank()) put("host", host) })
            "grpc" -> {
                val g = JSONObject().put("serviceName", l.q("serviceName").ifBlank { path })
                if (l.q("authority").isNotBlank()) g.put("authority", l.q("authority"))
                if (l.q("mode") == "multi") g.put("multiMode", true)
                s.put("grpcSettings", g)
            }
            "xhttp" -> {
                val x = JSONObject().put("path", path.ifBlank { "/" })
                if (host.isNotBlank()) x.put("host", host)
                if (l.q("mode").isNotBlank()) x.put("mode", l.q("mode"))
                if (l.q("extra").isNotBlank()) {
                    val extra = runCatching { JSONObject(l.q("extra")) }.getOrNull()
                        ?: throw IllegalArgumentException("xhttp extra 不是合法 JSON")
                    x.put("extra", extra)
                }
                s.put("xhttpSettings", x)
            }
        }
        when (val security = l.q("security").ifBlank { defaultSecurity }) {
            "tls" -> s.put("security", "tls").put("tlsSettings", tlsSettings(l))
            "reality" -> {
                require(l.q("pbk").isNotBlank()) { "REALITY 缺少 pbk（公钥）" }
                val r =
                    JSONObject()
                        .put("serverName", l.q("sni").ifBlank { l.host })
                        .put("fingerprint", l.q("fp").ifBlank { "chrome" })
                        .put("password", l.q("pbk"))
                if (l.q("sid").isNotBlank()) r.put("shortId", l.q("sid"))
                if (l.q("spx").isNotBlank()) r.put("spiderX", l.q("spx"))
                s.put("security", "reality").put("realitySettings", r)
            }
            "none", "" -> Unit
            else -> throw IllegalArgumentException("不支持的加密层：$security")
        }
        return s
    }

    private fun tlsSettings(l: Link, defaultAlpn: String = ""): JSONObject {
        if (l.q("allowInsecure") == "1" || l.q("insecure") == "1") {
            require(l.q("pcs").isNotBlank()) { "代理核心不再支持跳过证书校验，请在链接里加 pcs=<证书 SHA256>" }
        }
        // Like v2rayN/v2rayNG: an empty sni falls back to the host header (CDN nodes put the real domain there).
        val sni = l.q("sni").ifBlank { l.q("peer") }.ifBlank { l.q("host").substringBefore(',').trim() }.ifBlank { l.host }
        val tls = JSONObject().put("serverName", sni)
        if (l.q("fp").isNotBlank()) tls.put("fingerprint", l.q("fp"))
        if (l.q("ech").isNotBlank()) tls.put("echConfigList", l.q("ech"))
        val alpn = l.q("alpn").ifBlank { defaultAlpn }
        if (alpn.isNotBlank()) tls.put("alpn", JSONArray().apply { alpn.split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { put(it) } })
        if (l.q("pcs").isNotBlank()) tls.put("pinnedPeerCertSha256", l.q("pcs"))
        return tls
    }

    private fun decode(s: String): String = runCatching { URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") }.getOrDefault(s)

    fun decodeBase64(s: String): String {
        val clean = s.trim().replace('-', '+').replace('_', '/').replace("\n", "").replace("\r", "")
        val padded = clean + "=".repeat((4 - clean.length % 4) % 4)
        return String(Base64.getDecoder().decode(padded), Charsets.UTF_8)
    }
}
