/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * A plain-HTTP request through a SOCKS5 proxy, used for the real-connection latency test and
 * the diagnostics self-test. Returns the HTTP status line.
 */
object SocksProbe {
    const val TEST_HOST = "www.gstatic.com"
    const val TEST_PATH = "/generate_204"

    /**
     * Talks SOCKS5 on [input]/[output]: logs in with [auth] (or offers no authentication when
     * null), CONNECTs to [host]:80 by name, sends GET [path] and returns the status line.
     */
    fun httpGet(
        input: InputStream,
        output: OutputStream,
        auth: Pair<String, String>?,
        host: String = TEST_HOST,
        path: String = TEST_PATH,
    ): String {
        connect(input, output, auth, host, 80)
        return request(input, output, host, path)
    }

    /** SOCKS5 greeting (with [auth] or none) and CONNECT to [host]:[port] by name. */
    fun connect(input: InputStream, output: OutputStream, auth: Pair<String, String>?, host: String, port: Int) {
        if (auth != null) {
            SocksBridge.login(input, output, auth.first, auth.second)
        } else {
            output.write(byteArrayOf(5, 1, 0))
            output.flush()
            if (read(input) != 5 || read(input) != 0) throw IOException("SOCKS 握手被拒绝")
        }
        val name = host.toByteArray(Charsets.US_ASCII)
        output.write(byteArrayOf(5, 1, 0, 3, name.size.toByte()) + name + byteArrayOf((port shr 8).toByte(), port.toByte()))
        output.flush()
        read(input)
        val reply = read(input)
        read(input)
        val skip =
            when (read(input)) {
                1 -> 4
                4 -> 16
                3 -> read(input)
                else -> throw IOException("SOCKS 回复格式错误")
            }
        repeat(skip + 2) { read(input) }
        if (reply != 0) throw IOException("代理连接目标失败（SOCKS 错误 $reply）")
    }

    /** Sends GET [path] with Host [host] and returns the status line. */
    fun request(input: InputStream, output: OutputStream, host: String, path: String): String {
        output.write("GET $path HTTP/1.1\r\nHost: $host\r\nUser-Agent: Mozilla/5.0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
        output.flush()
        val line = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0 || c == '\n'.code) break
            if (c != '\r'.code) line.append(c.toChar())
        }
        if (!line.startsWith("HTTP/")) throw IOException("节点没有返回 HTTP 响应")
        return line.toString()
    }

    /** `https://host[:port]/path` -> (https?, host, port, path); null when it is not http(s). */
    fun parseUrl(url: String): Triple<Boolean, Pair<String, Int>, String>? {
        val https = url.startsWith("https://", true)
        if (!https && !url.startsWith("http://", true)) return null
        val rest = url.substringAfter("://")
        val authority = rest.substringBefore('/').substringBefore('?')
        val path = "/" + rest.substringAfter('/', "").let { if (rest.contains('/')) it else "" }
        val host = authority.substringBefore(':')
        val port = authority.substringAfter(':', "").toIntOrNull() ?: if (https) 443 else 80
        if (host.isBlank() || port !in 1..65535) return null
        return Triple(https, host to port, path)
    }

    private fun read(input: InputStream): Int {
        val b = input.read()
        if (b < 0) throw EOFException("连接被关闭")
        return b
    }
}
