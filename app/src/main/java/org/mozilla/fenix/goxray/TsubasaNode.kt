/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import java.security.MessageDigest

/**
 * A tsubasa server as a node: `tsubasa://PASSWORD@HOST:PORT?addr=10.9.0.3/24&paths=4#name`.
 * The app runs the bundled yamabiko client for it in SOCKS mode on 127.0.0.1, and the proxy core
 * connects through that port. No Android types, so it can be tested on a plain JVM.
 *
 * The server must run `tsubasa-tun -mode server ... -multi -fec -obfs -streams` (FEC and obfs are
 * always on here). With `-multi` every client needs an inner address of its own ([addr]).
 */
data class TsubasaNode(
    val host: String,
    val port: Int,
    val password: String,
    /** This client's inner address on the server's tunnel, distinct per client. */
    val addr: String = DEFAULT_ADDR,
    /** UDP sockets (paths) to the server; each end sends on those that lose least. */
    val paths: Int = DEFAULT_PATHS,
    val name: String = "",
) {
    /** Identifies one running client: the same server, password and settings share it. */
    val key: String
        get() = sha256("$host\n$port\n$addr\n$paths\n$password").take(KEY_LENGTH)

    /**
     * The yamabiko config: SOCKS mode on 127.0.0.1:[socksPort], one exit at [serverIp]. The password
     * is not in it; the app passes it in the TSUBASA_PASSWORD environment variable.
     */
    fun toml(serverIp: String, socksPort: Int): String {
        val endpoint = (if (serverIp.contains(':')) "[$serverIp]" else serverIp) + ":" + port
        return buildString {
            append("exits = [").append(q("$EXIT=$endpoint")).append("]\n")
            append("active = ").append(q(EXIT)).append('\n')
            append("transport = \"udp\"\n")
            append("paths = ").append(paths).append('\n')
            append("tun-addr = ").append(q(addr)).append('\n')
            append("socks-listen = ").append(q("127.0.0.1:$socksPort")).append('\n')
            // Proxied TCP ends at the server, which opens the connection (and resolves the name).
            append("\n[streams]\ntcp = true\nudp = false\n")
            append("\n[fec]\nenabled = true\n")
            append("\n[obfs]\nenabled = true\n")
            // Everything the browser sends here is meant for the tunnel; the app routes the rest.
            append("\n[route]\nchina-direct = false\n")
            append("\n[names]\nenabled = false\n")
        }
    }

    companion object {
        const val SCHEME = "tsubasa"
        const val DEFAULT_PORT = 15310
        const val DEFAULT_ADDR = "10.9.0.3/24"
        const val DEFAULT_PATHS = 4
        const val MAX_PATHS = 8
        private const val EXIT = "server"
        private const val KEY_LENGTH = 16
        private const val MIN_PREFIX = 8
        private const val MAX_PREFIX = 30
        private const val HOST_MASK = 0xFFFFFFFFL

        fun isTsubasa(link: String): Boolean = link.trim().startsWith("$SCHEME://", ignoreCase = true)

        /** Parses a `tsubasa://` link; throws [IllegalArgumentException] with a readable reason. */
        fun parse(link: String): TsubasaNode {
            require(isTsubasa(link)) { "不是 tsubasa 链接" }
            val l = XrayConfig.parse(link.trim())
            require(l.host.isNotBlank()) { "服务器地址不能为空" }
            require(l.port in 1..65535) { "端口无效" }
            require(l.user.isNotEmpty()) { "密码不能为空" }
            val addr = l.query["addr"]?.trim().orEmpty().ifEmpty { DEFAULT_ADDR }
            addrProblem(addr)?.let { throw IllegalArgumentException(it) }
            val paths = l.query["paths"]?.trim().orEmpty().ifEmpty { DEFAULT_PATHS.toString() }.toIntOrNull()
            require(paths != null && paths in 1..MAX_PATHS) { "路径数要在 1 到 $MAX_PATHS 之间" }
            return TsubasaNode(l.host, l.port, l.user, addr, paths, l.name)
        }

        /** Why [addr] cannot be an inner address (e.g. `10.9.0.3/24`), or null. */
        fun addrProblem(addr: String): String? {
            val net = EasyTierOptions.network(addr)
            val len = addr.substringAfter('/', "").toIntOrNull()
            if (!addr.contains('/') || net == null || len == null) return "内部地址格式不对，例如 10.9.0.3/24"
            if (len !in MIN_PREFIX..MAX_PREFIX) return "内部地址的前缀要在 /$MIN_PREFIX 到 /$MAX_PREFIX 之间"
            val ip = ipv4(addr.substringBefore('/')) ?: return "内部地址格式不对，例如 10.9.0.3/24"
            val hostBits = HOST_MASK ushr len
            val host = ip and hostBits
            if (host == 0L || host == hostBits) return "内部地址不能是网段的第一个或最后一个地址"
            return null
        }

        private fun ipv4(text: String): Long? {
            val parts = text.split('.')
            if (parts.size != 4) return null
            var v = 0L
            for (p in parts) {
                val n = p.toIntOrNull() ?: return null
                if (n !in 0..255) return null
                v = (v shl 8) or n.toLong()
            }
            return v
        }

        private fun sha256(s: String): String =
            MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

        private fun q(s: String): String {
            val b = StringBuilder("\"")
            for (c in s) {
                when {
                    c == '\\' -> b.append("\\\\")
                    c == '"' -> b.append("\\\"")
                    c.code < 0x20 || c.code == 0x7F -> b.append("\\u%04x".format(c.code))
                    else -> b.append(c)
                }
            }
            return b.append('"').toString()
        }
    }
}
