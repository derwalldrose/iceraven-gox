/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ExecutorService

/**
 * Bridges the browser's SOCKS5 connection to Xray's password-protected SOCKS5 port.
 *
 * Gecko can use a SOCKS proxy on a unix socket in the app's private directory, which no other
 * app can open, but cannot send SOCKS credentials. Xray in turn cannot serve SOCKS on a unix
 * socket. The bridge answers Gecko's greeting with "no authentication", logs in to Xray on
 * 127.0.0.1 with the per-run credentials, and from then on copies bytes both ways, so Gecko's
 * CONNECT request and Xray's reply pass through unchanged.
 */
class SocksBridge(
    /**
     * Xray's current port and credentials. May block while Xray (re)starts, so connections made
     * meanwhile wait instead of failing; null when Xray is not available.
     */
    private val upstream: () -> Upstream?,
    private val executor: ExecutorService,
    private val onError: (String) -> Unit = {},
) {
    data class Upstream(val port: Int, val user: String, val pass: String)

    constructor(xrayPort: Int, user: String, pass: String, executor: ExecutorService, onError: (String) -> Unit = {}) :
        this({ Upstream(xrayPort, user, pass) }, executor, onError)

    /**
     * Serves one accepted browser connection; returns when either side closes. [closeClient] must
     * also wake a read blocked on the browser side (shut the socket down, not only close it), or
     * the browser never learns that Xray closed the connection and waits on it forever.
     */
    fun serve(client: InputStream, clientOut: OutputStream, closeClient: Closeable) {
        var xraySocket: Socket? = null
        try {
            acceptGreeting(client, clientOut)
            val target = upstream() ?: throw IOException("代理未运行")
            val socket = Socket()
            xraySocket = socket
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress("127.0.0.1", target.port), CONNECT_TIMEOUT_MS)
            login(socket.getInputStream(), socket.getOutputStream(), target.user, target.pass)
            val up = socket.getOutputStream()
            val down = socket.getInputStream()
            executor.execute {
                pipe(down, clientOut)
                // Xray closed it (node error, timeout, restart): end the browser's side as well.
                runCatching { closeClient.close() }
                runCatching { socket.close() }
            }
            pipe(client, up)
            runCatching { socket.shutdownOutput() }
        } catch (e: IOException) {
            onError(e.message ?: e.javaClass.simpleName)
            runCatching { closeClient.close() }
            runCatching { xraySocket?.close() }
        }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val VERSION: Int = 5

        /** Reads the client's method list and selects "no authentication". */
        fun acceptGreeting(input: InputStream, output: OutputStream) {
            if (readByte(input) != VERSION) throw IOException("not SOCKS5")
            val count = readByte(input)
            readFully(input, count)
            output.write(byteArrayOf(5, 0))
            output.flush()
        }

        /** RFC 1929 username/password login to the upstream SOCKS5 server. */
        fun login(input: InputStream, output: OutputStream, user: String, pass: String) {
            output.write(byteArrayOf(5, 1, 2))
            output.flush()
            if (readByte(input) != VERSION || readByte(input) != 2) throw IOException("upstream refused password auth")
            val u = user.toByteArray(Charsets.UTF_8)
            val p = pass.toByteArray(Charsets.UTF_8)
            require(u.size in 1..255 && p.size in 1..255)
            output.write(byteArrayOf(1, u.size.toByte()) + u + byteArrayOf(p.size.toByte()) + p)
            output.flush()
            readByte(input)
            if (readByte(input) != 0) throw IOException("upstream rejected credentials")
        }

        fun pipe(from: InputStream, to: OutputStream) {
            val buffer = ByteArray(32 * 1024)
            try {
                while (true) {
                    val n = from.read(buffer)
                    if (n < 0) break
                    to.write(buffer, 0, n)
                    to.flush()
                }
            } catch (_: IOException) {
                // Either side closed; the caller tears both down.
            }
        }

        private fun readByte(input: InputStream): Int {
            val b = input.read()
            if (b < 0) throw EOFException()
            return b
        }

        private fun readFully(input: InputStream, count: Int): ByteArray {
            val out = ByteArray(count)
            var off = 0
            while (off < count) {
                val n = input.read(out, off, count - off)
                if (n < 0) throw EOFException()
                off += n
            }
            return out
        }
    }
}
