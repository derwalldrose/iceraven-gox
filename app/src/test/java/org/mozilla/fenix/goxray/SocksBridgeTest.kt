/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class SocksBridgeTest {
    /** Upstream accepts the login, then closes the connection, as Xray does when a node fails. */
    @Test
    fun upstreamCloseReachesBrowser() {
        val pool = Executors.newCachedThreadPool()
        val loopback = InetAddress.getByName("127.0.0.1")
        val upstream = ServerSocket(0, 5, loopback)
        pool.execute {
            upstream.accept().use { s ->
                val i = s.getInputStream()
                val o = s.getOutputStream()
                i.read(ByteArray(3))
                o.write(byteArrayOf(5, 2))
                i.read(ByteArray(64))
                o.write(byteArrayOf(1, 0))
                o.flush()
            }
        }
        val front = ServerSocket(0, 5, loopback)
        val bridge = SocksBridge(upstream.localPort, "u", "p", pool)
        val served = CountDownLatch(1)
        val shut = CountDownLatch(1)
        pool.execute {
            val c = front.accept()
            val closer = Closeable {
                shut.countDown()
                runCatching { c.shutdownInput() }
                runCatching { c.shutdownOutput() }
                c.close()
            }
            bridge.serve(c.getInputStream(), c.getOutputStream(), closer)
            served.countDown()
        }
        Socket(loopback, front.localPort).use { browser ->
            browser.soTimeout = 5_000
            browser.getOutputStream().write(byteArrayOf(5, 1, 0))
            val reply = ByteArray(2)
            assertEquals(2, browser.getInputStream().read(reply))
            assertEquals(0, reply[1].toInt())
            // Nothing more is sent; the browser must see the end of the stream, not wait.
            assertEquals(-1, browser.getInputStream().read())
        }
        assertTrue(shut.await(5, TimeUnit.SECONDS))
        assertTrue(served.await(5, TimeUnit.SECONDS))
        pool.shutdownNow()
        upstream.close()
        front.close()
    }
}
