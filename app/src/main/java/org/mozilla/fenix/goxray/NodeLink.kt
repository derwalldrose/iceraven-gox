/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import org.json.JSONObject
import java.net.URLEncoder
import java.util.Base64

/**
 * Share link <-> editable fields, for the node form. Pure Kotlin (org.json only).
 *
 * Fields use the share-link query keys (type, security, sni, host, path, ...) plus
 * [ID], [PASSWORD], [USER], [METHOD], [ALTER_ID] and [CIPHER] for the parts outside the query.
 * Keys the form does not know are kept, so editing never drops parameters.
 */
object NodeLink {
    const val ID = "id"
    const val PASSWORD = "password"
    const val USER = "user"
    const val METHOD = "method"
    const val ALTER_ID = "aid"
    const val CIPHER = "scy"
    const val SECRET = "secretkey"

    /** Protocols the form can edit, with labels. */
    val PROTOCOLS = linkedMapOf(
        "vless" to "VLESS",
        "vmess" to "VMess",
        "trojan" to "Trojan",
        "ss" to "Shadowsocks",
        "hysteria2" to "Hysteria2",
        "socks" to "SOCKS",
        "http" to "HTTP",
        "wireguard" to "WireGuard",
        "masque" to "MASQUE",
        TsubasaNode.SCHEME to "tsubasa（抗丢包 UDP 隧道）",
    )

    class Node(
        var scheme: String,
        var name: String = "",
        var host: String = "",
        var port: Int = 443,
        val fields: LinkedHashMap<String, String> = linkedMapOf(),
    ) {
        operator fun get(key: String): String = fields[key].orEmpty()
        operator fun set(key: String, value: String) {
            if (value.isBlank()) fields.remove(key) else fields[key] = value.trim()
        }
    }

    /** Whether [link] can be opened in the form (JSON outbounds cannot). */
    fun editable(link: String): Boolean = runCatching { fromLink(link) }.isSuccess

    fun fromLink(link: String): Node {
        val text = link.trim()
        val scheme = text.substringBefore("://", "").lowercase().let {
            when (it) {
                "hy2" -> "hysteria2"
                "socks5" -> "socks"
                "wg" -> "wireguard"
                else -> it
            }
        }
        require(scheme in PROTOCOLS || scheme == "https") { "表单不支持：${scheme.ifEmpty { "JSON" }}" }
        if (scheme == "vmess") return fromVmess(text.substring(8))
        if (scheme == "ss") return fromShadowsocks(text.substring(5))
        val l = XrayConfig.parse(text)
        val node = Node(if (scheme == "https") "http" else scheme, l.name, l.host, l.port, LinkedHashMap(l.query))
        if (scheme == "https") node["security"] = "tls"
        when (scheme) {
            "vless" -> node[ID] = l.user
            "trojan", "hysteria2", TsubasaNode.SCHEME -> node[PASSWORD] = l.user
            "wireguard", "masque" -> node[SECRET] = l.user
            "http", "https" -> {
                node[USER] = l.user.substringBefore(':')
                node[PASSWORD] = l.user.substringAfter(':', "")
            }
            "socks" -> if (l.user.isNotBlank()) {
                val creds = if (l.user.contains(':')) l.user else runCatching { XrayConfig.decodeBase64(l.user) }.getOrDefault(l.user)
                node[USER] = creds.substringBefore(':')
                node[PASSWORD] = creds.substringAfter(':', "")
            }
        }
        return node
    }

    fun toLink(node: Node): String {
        val f = LinkedHashMap(node.fields.filterValues { it.isNotBlank() })
        val host = if (node.host.contains(':') && !node.host.startsWith("[")) "[${node.host}]" else node.host
        val name = if (node.name.isBlank()) "" else "#" + enc(node.name)
        return when (node.scheme) {
            "vmess" -> toVmess(node)
            "ss" -> {
                val user = b64url("${f.remove(METHOD).orEmpty()}:${f.remove(PASSWORD).orEmpty()}")
                "ss://$user@$host:${node.port}${query(f)}$name"
            }
            else -> {
                val user =
                    when (node.scheme) {
                        "vless" -> enc(f.remove(ID).orEmpty())
                        "wireguard", "masque" -> enc(f.remove(SECRET).orEmpty())
                        "http" -> {
                            val u = f.remove(USER).orEmpty()
                            val p = f.remove(PASSWORD).orEmpty()
                            if (u.isEmpty() && p.isEmpty()) "" else enc(u) + ":" + enc(p)
                        }
                        "socks" -> {
                            val u = f.remove(USER).orEmpty()
                            val p = f.remove(PASSWORD).orEmpty()
                            if (u.isEmpty() && p.isEmpty()) "" else b64url("$u:$p")
                        }
                        else -> enc(f.remove(PASSWORD).orEmpty())
                    }
                val at = if (user.isEmpty()) "" else "$user@"
                "${node.scheme}://$at$host:${node.port}${query(f)}$name"
            }
        }
    }

    private fun fromVmess(payload: String): Node {
        val j = JSONObject(XrayConfig.decodeBase64(payload.substringBefore('#')))
        val node = Node("vmess", j.optString("ps"), j.optString("add"), j.optString("port").toIntOrNull() ?: j.optInt("port", 443))
        val net = j.optString("net").ifBlank { "tcp" }
        node[ID] = j.optString("id")
        node[ALTER_ID] = j.optString("aid").takeIf { it != "0" }.orEmpty()
        node[CIPHER] = j.optString("scy").takeIf { it != "auto" }.orEmpty()
        node["type"] = net
        node["headerType"] = j.optString("type").takeIf { it != "none" }.orEmpty()
        node["host"] = j.optString("host")
        if (net == "grpc") node["serviceName"] = j.optString("path") else node["path"] = j.optString("path")
        node["security"] = if (j.optString("tls") == "tls") "tls" else ""
        node["sni"] = j.optString("sni")
        node["alpn"] = j.optString("alpn")
        node["fp"] = j.optString("fp")
        return node
    }

    private fun toVmess(node: Node): String {
        val net = node["type"].ifBlank { "tcp" }
        val j = JSONObject()
            .put("v", "2")
            .put("ps", node.name)
            .put("add", node.host)
            .put("port", node.port.toString())
            .put("id", node[ID])
            .put("aid", node[ALTER_ID].ifBlank { "0" })
            .put("scy", node[CIPHER].ifBlank { "auto" })
            .put("net", net)
            .put("type", node["headerType"].ifBlank { "none" })
            .put("host", node["host"])
            .put("path", if (net == "grpc") node["serviceName"] else node["path"])
            .put("tls", if (node["security"] == "tls") "tls" else "")
            .put("sni", node["sni"])
            .put("alpn", node["alpn"])
            .put("fp", node["fp"])
        return "vmess://" + Base64.getEncoder().encodeToString(j.toString().toByteArray(Charsets.UTF_8))
    }

    private fun fromShadowsocks(payload: String): Node {
        val out = XrayConfig.outbound("ss://$payload").getJSONObject("settings")
        val name = payload.substringAfter('#', "").let { runCatching { java.net.URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }.getOrDefault(it) }
        val queryText = payload.substringBefore('#').substringAfter('?', "")
        val query = if (payload.substringBefore('#').contains('?')) XrayConfig.parse("ss://x@h:1?$queryText").query else emptyMap()
        val node = Node("ss", name, out.optString("address"), out.optInt("port"), LinkedHashMap(query))
        node[METHOD] = out.optString("method")
        node[PASSWORD] = out.optString("password")
        return node
    }

    private fun query(f: Map<String, String>): String =
        if (f.isEmpty()) "" else "?" + f.entries.joinToString("&") { enc(it.key) + "=" + enc(it.value) }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private fun b64url(s: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray(Charsets.UTF_8))
}
