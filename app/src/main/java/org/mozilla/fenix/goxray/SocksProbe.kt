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
        if (auth != null) {
            SocksBridge.login(input, output, auth.first, auth.second)
        } else {
            output.write(byteArrayOf(5, 1, 0))
            output.flush()
            if (read(input) != 5 || read(input) != 0) throw IOException("SOCKS 握手被拒绝")
        }
        val name = host.toByteArray(Charsets.US_ASCII)
        output.write(byteArrayOf(5, 1, 0, 3, name.size.toByte()) + name + byteArrayOf(0, 80))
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
        output.write("GET $path HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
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

    private fun read(input: InputStream): Int {
        val b = input.read()
        if (b < 0) throw EOFException("连接被关闭")
        return b
    }
}
