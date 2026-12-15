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
    /** Proxy every site, or send mainland China sites and LAN addresses direct. */
    enum class Mode { GLOBAL, BYPASS_CN }

    /**
     * @property socksPort Local SOCKS5 port on 127.0.0.1. It requires [socksUser]/[socksPass], so
     *   other apps on the device cannot use it; the browser reaches it through [SocksBridge].
     */
    data class Options(
        val socksPort: Int,
        val socksUser: String,
        val socksPass: String,
        val mode: Mode = Mode.BYPASS_CN,
        val doh: String = DEFAULT_DOH,
        val directSites: List<String> = emptyList(),
        val proxySites: List<String> = emptyList(),
        /**
         * Server host name -> IPv4 address resolved by the app. Xray then dials the node by IP
         * instead of using the system resolver, which the linux/arm build cannot reach on Android.
         */
        val serverHosts: Map<String, String> = emptyMap(),
    )

    const val DEFAULT_DOH = "https://8.8.8.8/dns-query"
    private const val CN_DOH = "https+local://223.5.5.5/dns-query"

    /** A display name for [link]: the `#fragment` of a share link, `ps` of vmess, or host:port. */
    fun nameOf(link: String): String {
        val text = link.trim()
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

    /** Server host and port of [link], for the TCP latency test. */
    fun endpointOf(link: String): Pair<String, Int>? =
        runCatching {
            val out = outbound(link)
            val s = out.getJSONObject("settings")
            val host = s.optString("address")
            val port = s.optInt("port")
            if (host.isNotBlank() && port > 0) host to port else null
        }.getOrNull()

    /** The Xray outbound (tag `proxy`) for [link]; throws [IllegalArgumentException] with a readable reason. */
    fun outbound(link: String): JSONObject {
        val text = link.trim()
        val scheme = text.substringBefore("://", "").lowercase()
        val out =
            when {
                text.startsWith("{") -> JSONObject(text)
                scheme == "vless" -> vless(parse(text))
                scheme == "trojan" -> trojan(parse(text))
                scheme == "vmess" -> vmess(text.substring(8))
                scheme == "ss" -> shadowsocks(text.substring(5))
                scheme == "hysteria2" || scheme == "hy2" -> hysteria2(parse(text))
                scheme == "socks" || scheme == "socks5" -> socks(parse(text))
                else -> throw IllegalArgumentException("不支持的链接类型：${scheme.ifEmpty { "?" }}")
            }
        out.put("tag", "proxy")
        return out
    }

    /** The complete config: a SOCKS inbound for the browser, the proxy, direct and block outbounds. */
    fun build(link: String, options: Options): JSONObject {
        val dns = JSONArray()
        if (options.mode == Mode.BYPASS_CN) {
            dns.put(JSONObject().put("address", CN_DOH).put("domains", JSONArray().put("geosite:cn")).put("skipFallback", true))
        }
        dns.put(options.doh.ifBlank { DEFAULT_DOH })

        val rules = JSONArray()
        fun rule(tag: String, domains: List<String>) {
            if (domains.isEmpty()) return
            val list = JSONArray()
            domains.forEach { list.put("domain:$it") }
            rules.put(JSONObject().put("type", "field").put("domain", list).put("outboundTag", tag))
        }
        rule("direct", options.directSites)
        rule("proxy", options.proxySites)
        rules.put(JSONObject().put("type", "field").put("ip", JSONArray().put("geoip:private")).put("outboundTag", "direct"))
        if (options.mode == Mode.BYPASS_CN) {
            rules.put(JSONObject().put("type", "field").put("domain", JSONArray().put("geosite:cn")).put("outboundTag", "direct"))
            rules.put(JSONObject().put("type", "field").put("ip", JSONArray().put("geoip:cn")).put("outboundTag", "direct"))
        }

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

        val proxy = outbound(link)
        val dnsConfig = JSONObject().put("servers", dns).put("queryStrategy", "UseIPv4")
        val server = proxy.optJSONObject("settings")?.optString("address").orEmpty()
        val serverIp = options.serverHosts[server]
        if (serverIp != null) {
            dnsConfig.put("hosts", JSONObject().put(server, serverIp))
            val stream = proxy.optJSONObject("streamSettings") ?: JSONObject().also { proxy.put("streamSettings", it) }
            val sockopt = stream.optJSONObject("sockopt") ?: JSONObject().also { stream.put("sockopt", it) }
            sockopt.put("domainStrategy", "UseIPv4")
        }

        return JSONObject()
            .put("log", JSONObject().put("loglevel", "warning"))
            .put("dns", dnsConfig)
            .put("inbounds", JSONArray().put(inbound))
            .put(
                "outbounds",
                JSONArray()
                    .put(proxy)
                    .put(
                        JSONObject()
                            .put("tag", "direct")
                            .put("protocol", "freedom")
                            .put("streamSettings", JSONObject().put("sockopt", JSONObject().put("domainStrategy", "UseIPv4"))),
                    )
                    .put(JSONObject().put("tag", "block").put("protocol", "blackhole")),
            )
            .put(
                "routing",
                JSONObject()
                    .put("domainStrategy", if (options.mode == Mode.BYPASS_CN) "IPIfNonMatch" else "AsIs")
                    .put("rules", rules),
            )
    }

    // ---- share links ----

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
        val authority = noFrag.substringBefore('?').substringBefore('/')
        val user = if (authority.contains('@')) decode(authority.substringBeforeLast('@')) else ""
        val hostPort = authority.substringAfterLast('@')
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
            require(l.q("pcs").isNotBlank()) { "Xray 不再支持跳过证书校验，请在链接里加 pcs=<证书 SHA256>" }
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
