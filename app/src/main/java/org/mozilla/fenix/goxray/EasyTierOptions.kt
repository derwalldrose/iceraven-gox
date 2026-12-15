/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import org.json.JSONArray
import org.json.JSONObject

/**
 * EasyTier settings (stored as JSON) and what the app learns from `easytier-cli`. No Android
 * types, so it can be tested on a plain JVM.
 *
 * EasyTier runs without a TUN device; the browser reaches the virtual network through EasyTier's
 * SOCKS5 server on 127.0.0.1, which Xray uses as the `easytier` outbound.
 */
data class EasyTierOptions(
    val enabled: Boolean = false,
    val networkName: String = "",
    val networkSecret: String = "",
    /** One peer URI per line, e.g. `udp://1.2.3.4:11010`. */
    val peers: String = "",
    val dhcp: Boolean = true,
    /** Static address with prefix, e.g. `10.144.144.5/24`; used when [dhcp] is off. */
    val ipv4: String = "",
    val hostname: String = "",
    /** Extra CIDRs to send into the virtual network, one per line (subnets other nodes share). */
    val routes: String = "",
    /** Port for incoming tcp/udp connections from other nodes; 0 = do not listen. */
    val listenPort: Int = DEFAULT_PORT,
    val latencyFirst: Boolean = false,
    val kcp: Boolean = false,
) {
    fun toJson(): String = JSONObject()
        .put("enabled", enabled)
        .put("networkName", networkName)
        .put("networkSecret", networkSecret)
        .put("peers", peers)
        .put("dhcp", dhcp)
        .put("ipv4", ipv4)
        .put("hostname", hostname)
        .put("routes", routes)
        .put("listenPort", listenPort)
        .put("latencyFirst", latencyFirst)
        .put("kcp", kcp)
        .toString()

    fun peerList(): List<String> = peers.lines().map { it.trim() }.filter { it.isNotEmpty() }

    fun routeList(): List<String> = split(routes).mapNotNull { network(it) }.distinct()

    /** A readable problem with the settings, or null. */
    fun validate(): String? {
        if (networkName.isBlank()) return "网络名称不能为空"
        if (peerList().isEmpty()) return "至少填一个节点地址"
        peerList().firstOrNull { !PEER.matches(it) }?.let { return "节点地址格式不对：$it（例如 udp://1.2.3.4:11010）" }
        if (!dhcp && network(ipv4) == null) return "IPv4 地址格式不对，例如 10.144.144.5/24"
        split(routes).firstOrNull { network(it) == null }?.let { return "网段格式不对：$it（例如 192.168.1.0/24）" }
        if (listenPort !in 0..65535) return "监听端口无效"
        return null
    }

    /**
     * The TOML config for easytier-core: no TUN, SOCKS5 on 127.0.0.1:[socksPort]. The RPC portal
     * and machine id are passed on the command line.
     */
    fun toml(socksPort: Int, defaultHostname: String, listen: Boolean = listenPort > 0, instanceId: String = ""): String {
        val b = StringBuilder()
        b.append("instance_name = ").append(q("gox")).append('\n')
        // A fixed id keeps this device the same peer (and DHCP address) across restarts.
        if (instanceId.isNotEmpty()) b.append("instance_id = ").append(q(instanceId)).append('\n')
        b.append("hostname = ").append(q(hostname.ifBlank { defaultHostname })).append('\n')
        if (dhcp) b.append("dhcp = true\n") else b.append("ipv4 = ").append(q(ipv4.trim())).append('\n')
        val listeners = if (listen) listOf("tcp://0.0.0.0:$listenPort", "udp://0.0.0.0:$listenPort") else emptyList()
        b.append("listeners = [").append(listeners.joinToString(", ") { q(it) }).append("]\n")
        b.append("socks5_proxy = ").append(q("socks5://127.0.0.1:$socksPort")).append('\n')
        b.append("\n[network_identity]\n")
        b.append("network_name = ").append(q(networkName.trim())).append('\n')
        b.append("network_secret = ").append(q(networkSecret)).append('\n')
        peerList().forEach { b.append("\n[[peer]]\nuri = ").append(q(it)).append('\n') }
        b.append("\n[flags]\nno_tun = true\n")
        if (latencyFirst) b.append("latency_first = true\n")
        if (kcp) b.append("enable_kcp_proxy = true\n")
        return b.toString()
    }

    /** A device in the virtual network, from `easytier-cli peer`. */
    data class Peer(
        val hostname: String,
        val ipv4: String,
        val cost: String,
        val latency: String,
        val loss: String,
        val tunnel: String,
        val nat: String,
        val version: String,
    ) {
        val isLocal: Boolean get() = cost.equals("Local", true)
        val isP2p: Boolean get() = cost.equals("p2p", true)
    }

    /**
     * What the CLI reported. [myIpv4] keeps its prefix (`10.144.144.1/24`); [routes] are the CIDRs
     * to send into the network; [names] host label -> IP.
     */
    data class Status(
        val myIpv4: String,
        val peers: List<Peer>,
        val routes: List<String>,
        val names: Map<String, String>,
    )

    companion object {
        const val DEFAULT_PORT = 11010
        /** Names of devices resolve as `<hostname>.et.net`, like EasyTier's magic DNS. */
        const val DNS_SUFFIX = "et.net"
        val PEER_SCHEMES = listOf("tcp", "udp", "ws", "wss", "quic", "wg", "faketcp")
        private val PEER = Regex("""^(tcp|udp|ws|wss|quic|wg|faketcp)://[^\s/]+:\d{1,5}(/\S*)?$""", RegexOption.IGNORE_CASE)

        fun fromJson(text: String): EasyTierOptions {
            val o = runCatching { JSONObject(text) }.getOrNull() ?: return EasyTierOptions()
            val d = EasyTierOptions()
            return EasyTierOptions(
                enabled = o.optBoolean("enabled", d.enabled),
                networkName = o.optString("networkName", d.networkName),
                networkSecret = o.optString("networkSecret", d.networkSecret),
                peers = o.optString("peers", d.peers),
                dhcp = o.optBoolean("dhcp", d.dhcp),
                ipv4 = o.optString("ipv4", d.ipv4),
                hostname = o.optString("hostname", d.hostname),
                routes = o.optString("routes", d.routes),
                listenPort = o.optInt("listenPort", d.listenPort),
                latencyFirst = o.optBoolean("latencyFirst", d.latencyFirst),
                kcp = o.optBoolean("kcp", d.kcp),
            )
        }

        fun split(text: String): List<String> = text.split('\n', ',', ' ', ';', '，').map { it.trim() }.filter { it.isNotEmpty() }

        /** `10.144.144.7/24` -> `10.144.144.0/24`; a bare address becomes /32; null when invalid. */
        fun network(cidr: String): String? {
            val text = cidr.trim()
            val ip = text.substringBefore('/')
            val len = if (text.contains('/')) text.substringAfter('/').toIntOrNull() ?: return null else 32
            if (len !in 0..32) return null
            val parts = ip.split('.')
            if (parts.size != 4) return null
            var v = 0L
            for (p in parts) {
                val n = p.toIntOrNull() ?: return null
                if (n !in 0..255 || p.length > 3) return null
                v = (v shl 8) or n.toLong()
            }
            val mask = if (len == 0) 0L else (0xFFFFFFFFL shl (32 - len)) and 0xFFFFFFFFL
            val net = v and mask
            return "${net shr 24 and 255}.${net shr 16 and 255}.${net shr 8 and 255}.${net and 255}/$len"
        }

        /** A host name usable in DNS, lower case; empty if nothing is left. */
        fun dnsLabel(hostname: String): String =
            hostname.lowercase().map { if (it.isLetterOrDigit() && it.code < 128 || it == '-') it else '-' }
                .joinToString("").trim('-').take(63)

        /**
         * Parses the JSON of `easytier-cli -o json peer`, `route` and `node`. Any of them may be
         * empty when the CLI failed.
         */
        fun parseStatus(peerJson: String, routeJson: String, nodeJson: String): Status {
            val peers = runCatching { JSONArray(peerJson) }.getOrDefault(JSONArray()).let { arr ->
                (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.map { p ->
                    Peer(
                        hostname = p.optString("hostname"),
                        ipv4 = p.optString("ipv4").substringBefore('/'),
                        cost = p.optString("cost"),
                        latency = p.optString("lat_ms").takeIf { it != "-" }.orEmpty(),
                        loss = p.optString("loss_rate").takeIf { it != "-" }.orEmpty(),
                        tunnel = p.optString("tunnel_proto").takeIf { it != "-" }.orEmpty(),
                        nat = p.optString("nat_type"),
                        version = p.optString("version"),
                    )
                }
            }
            val node = runCatching { JSONObject(nodeJson) }.getOrNull()
            val my = node?.optString("ipv4_addr").orEmpty().ifEmpty { peers.firstOrNull { it.isLocal }?.let { p -> p.ipv4 } ?: "" }
            val routes = linkedSetOf<String>()
            val names = linkedMapOf<String, String>()
            node?.optString("ipv4_addr")?.takeIf { it.contains('/') }?.let { network(it) }?.let { routes += it }
            val routeArr = runCatching { JSONArray(routeJson) }.getOrDefault(JSONArray())
            for (i in 0 until routeArr.length()) {
                val r = routeArr.optJSONObject(i) ?: continue
                val ip = r.optString("ipv4")
                if (ip.contains('/')) network(ip)?.let { routes += it }
                split(r.optString("proxy_cidrs")).mapNotNull { network(it) }.forEach { routes += it }
                val label = dnsLabel(r.optString("hostname"))
                val addr = ip.substringBefore('/')
                if (label.isNotEmpty() && network(addr) != null) names[label] = addr
            }
            for (p in peers) {
                val label = dnsLabel(p.hostname)
                if (label.isNotEmpty() && p.ipv4.isNotEmpty() && network(p.ipv4) != null) names.putIfAbsent(label, p.ipv4)
            }
            return Status(my, peers, routes.toList(), names)
        }

        private fun q(s: String): String {
            val b = StringBuilder("\"")
            for (c in s) {
                when {
                    c == '\\' -> b.append("\\\\")
                    c == '"' -> b.append("\\\"")
                    c == '\n' -> b.append("\\n")
                    c == '\t' -> b.append("\\t")
                    c.code < 0x20 || c.code == 0x7F -> b.append("\\u%04x".format(c.code))
                    else -> b.append(c)
                }
            }
            return b.append('"').toString()
        }
    }
}
