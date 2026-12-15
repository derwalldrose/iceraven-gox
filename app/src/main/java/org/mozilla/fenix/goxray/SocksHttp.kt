/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Minimal HTTP/1.1 client for subscriptions and WARP registration, either direct or through
 * Xray's SOCKS5 port, so it works the same way the browser's traffic does. Pure JVM.
 */
object SocksHttp {
    class Response(val code: Int, val headers: Map<String, String>, val body: ByteArray) {
        val text: String get() = String(body, Charsets.UTF_8)
    }

    /** A SOCKS5 proxy with username/password (Xray's local port). */
    data class Proxy(val port: Int, val user: String, val pass: String)

    private const val MAX_BODY = 8 * 1024 * 1024
    private const val MAX_REDIRECTS = 5

    @Suppress("LongParameterList")
    fun fetch(
        method: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        proxy: Proxy? = null,
        timeoutMs: Int = 15_000,
        maxBody: Int = MAX_BODY,
    ): Response {
        var current = url
        repeat(MAX_REDIRECTS + 1) {
            val r = once(method, current, headers, body, proxy, timeoutMs, maxBody)
            val location = r.headers["location"]
            if (r.code in 300..399 && location != null && method == "GET") {
                current = resolve(current, location)
            } else {
                return r
            }
        }
        throw IOException("重定向次数过多")
    }

    @Suppress("LongParameterList")
    private fun once(method: String, url: String, headers: Map<String, String>, body: ByteArray?, proxy: Proxy?, timeoutMs: Int, maxBody: Int): Response {
        val (https, hostPort, path) = SocksProbe.parseUrl(url) ?: throw IOException("网址无效：$url")
        val (host, port) = hostPort
        val raw = Socket()
        raw.use {
            raw.soTimeout = timeoutMs
            if (proxy != null) {
                raw.connect(InetSocketAddress("127.0.0.1", proxy.port), timeoutMs)
                SocksProbe.connect(raw.getInputStream(), raw.getOutputStream(), proxy.user to proxy.pass, host, port)
            } else {
                raw.connect(InetSocketAddress(host, port), timeoutMs)
            }
            val socket: Socket =
                if (https) {
                    val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                    (factory.createSocket(raw, host, port, true) as SSLSocket).also {
                        it.soTimeout = timeoutMs
                        it.startHandshake()
                    }
                } else {
                    raw
                }
            socket.use {
                val defaultPort = if (https) 443 else 80
                val head = StringBuilder()
                    .append("$method $path HTTP/1.1\r\n")
                    .append("Host: ").append(if (port == defaultPort) host else "$host:$port").append("\r\n")
                    .append("Connection: close\r\n")
                    .append("Accept-Encoding: identity\r\n")
                headers.forEach { (k, v) -> head.append(k).append(": ").append(v).append("\r\n") }
                if (body != null) head.append("Content-Length: ").append(body.size).append("\r\n")
                head.append("\r\n")
                val out = socket.getOutputStream()
                out.write(head.toString().toByteArray(Charsets.UTF_8))
                if (body != null) out.write(body)
                out.flush()
                return read(socket.getInputStream(), maxBody)
            }
        }
    }

    private fun read(input: InputStream, max: Int): Response {
        val status = line(input) ?: throw IOException("服务器没有响应")
        val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException("响应格式错误：${status.take(40)}")
        val headers = mutableMapOf<String, String>()
        while (true) {
            val l = line(input) ?: break
            if (l.isEmpty()) break
            if (l.contains(':')) headers[l.substringBefore(':').trim().lowercase()] = l.substringAfter(':').trim()
        }
        val body =
            when {
                headers["transfer-encoding"]?.contains("chunked", true) == true -> chunked(input, max)
                headers["content-length"] != null -> exactly(input, headers["content-length"]!!.toLong().coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), max)
                else -> all(input, max)
            }
        return Response(code, headers, body)
    }

    private fun chunked(input: InputStream, max: Int): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val size = line(input)?.substringBefore(';')?.trim()?.toIntOrNull(16) ?: break
            if (size == 0) break
            out.write(exactly(input, size, max))
            line(input)
            if (out.size() > max) throw IOException("内容太大")
        }
        return out.toByteArray()
    }

    private fun exactly(input: InputStream, n: Int, max: Int): ByteArray {
        if (n > max) throw IOException("内容太大")
        val b = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(b, off, n - off)
            if (r < 0) throw IOException("连接提前关闭")
            off += r
        }
        return b
    }

    private fun all(input: InputStream, max: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (true) {
            val r = input.read(buf)
            if (r < 0) break
            out.write(buf, 0, r)
            if (out.size() > max) throw IOException("内容太大")
        }
        return out.toByteArray()
    }

    private fun line(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
        }
    }

    private fun resolve(base: String, location: String): String {
        if (location.startsWith("http://", true) || location.startsWith("https://", true)) return location
        val origin = base.substringBefore("://") + "://" + base.substringAfter("://").substringBefore('/')
        return if (location.startsWith("/")) origin + location else base.substringBeforeLast('/') + "/" + location
    }
}
