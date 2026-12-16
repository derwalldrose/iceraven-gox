/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Runs the bundled yamabiko client for `tsubasa://` nodes, in SOCKS mode on a random 127.0.0.1
 * port, without a TUN device. A proxy core using the node holds it with [acquire] and lets go with
 * [release]; the client stops when nobody uses it. The same node used by the browser and by a
 * latency test shares one client, so the server never sees one inner address twice.
 *
 * The app is excluded from its own VPN, so the client's UDP goes out directly.
 */
object TsubasaController {
    private const val TAG = "GoxTsubasa"
    private const val BINARY = "libyamabiko.so"
    private const val STARTUP_TIMEOUT_MS = 10_000L
    private const val LOG_LIMIT = 1_000_000L
    private const val RESTART_WINDOW_MS = 60_000L
    private val RESTART_DELAYS_MS = longArrayOf(1_000, 2_000, 5_000, 5_000, 5_000)

    private val scheduler = Executors.newSingleThreadScheduledExecutor()

    private class Client(val node: TsubasaNode, val dir: File, val port: Int) {
        @Volatile var process: Process? = null
        var users = 0
        var generation = 0
        var restarts = 0
        var lastRestartAt = 0L
        @Volatile var startedAt = 0L
        @Volatile var lastError = ""
        val log: File get() = File(dir, "yamabiko.log")
        val alive: Boolean get() = process?.isAlive == true
    }

    private val clients = HashMap<String, Client>()

    /** Whether this install has the client (arm64 builds do). */
    fun available(app: Context): Boolean = File(app.applicationInfo.nativeLibraryDir, BINARY).exists()

    /**
     * Starts the client for [link] if needed and returns its SOCKS port. Blocking (resolves the
     * server and waits for the port). Throws with a readable reason.
     */
    @Synchronized
    fun acquire(app: Context, link: String): Int {
        val node = TsubasaNode.parse(link)
        val c = clients.getOrPut(node.key) {
            Client(node, File(app.filesDir, "tsubasa/${node.key}").apply { mkdirs() }, freePort())
        }
        if (!c.alive) {
            try {
                start(app, c)
            } catch (e: Exception) {
                if (c.users == 0) clients.remove(node.key)
                throw e
            }
        }
        c.users++
        return c.port
    }

    /** Lets go of [link]; the client stops when nothing uses it any more. */
    @Synchronized
    fun release(link: String) {
        val key = runCatching { TsubasaNode.parse(link).key }.getOrNull() ?: return
        val c = clients[key] ?: return
        c.users--
        if (c.users > 0) return
        clients.remove(key)
        stop(c)
    }

    /** Lines for the diagnostics dialog. */
    @Synchronized
    fun describe(): List<String> = clients.values.map { c ->
        val n = c.node
        val state = if (c.alive) "运行中 ${(SystemClock.elapsedRealtime() - c.startedAt) / 1000} 秒" else "未运行"
        "tsubasa ${n.name.ifBlank { n.host }}：$state，服务器 ${n.host}:${n.port}，内部地址 ${n.addr}，${n.paths} 条路径，" +
            "SOCKS 127.0.0.1:${c.port}，使用者 ${c.users}" + (if (c.lastError.isNotEmpty()) "\n  错误：" + c.lastError else "")
    }

    private fun start(app: Context, c: Client) {
        val binary = File(app.applicationInfo.nativeLibraryDir, BINARY)
        require(binary.exists()) { "这个安装包没有 tsubasa 客户端（只有 arm64 版带）" }
        killStale(c.dir)
        val node = c.node
        // The client has no resolver on Android; give it the address.
        val ip = resolve(node.host) ?: throw IllegalStateException("tsubasa：解析不了服务器地址 ${node.host}")
        if (!portFree(c.port)) throw IllegalStateException("tsubasa：本地端口 ${c.port} 被占用")
        val config = File(c.dir, "yamabiko.toml")
        config.writeText(node.toml(ip, c.port))
        val log = c.log
        if (log.length() > LOG_LIMIT) runCatching { RandomAccessFile(log, "rw").use { it.setLength(0) } }
        val builder = ProcessBuilder(binary.path, "-config", config.path)
            .directory(c.dir).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log))
        builder.environment()["TSUBASA_PASSWORD"] = node.password
        builder.environment()["HOME"] = c.dir.path
        val started = XrayController.spawn(builder)
        val deadline = SystemClock.elapsedRealtime() + STARTUP_TIMEOUT_MS
        while (!canConnect(c.port)) {
            if (!started.isAlive) throw IllegalStateException("tsubasa 启动失败（退出码 ${started.exitValue()}）：" + tail(log))
            if (SystemClock.elapsedRealtime() > deadline) {
                started.destroy()
                throw IllegalStateException("tsubasa 启动超时：" + tail(log))
            }
            Thread.sleep(50)
        }
        c.process = started
        c.startedAt = SystemClock.elapsedRealtime()
        c.lastError = ""
        pidOf(started)?.let { File(c.dir, "pid").writeText(it.toString()) }
        val myGeneration = ++c.generation
        Thread {
            val code = runCatching { started.waitFor() }.getOrNull()
            synchronized(this) {
                if (myGeneration != c.generation || clients[node.key] !== c) return@Thread
                c.process = null
                c.lastError = "tsubasa 已退出（${code ?: "?"}）：" + tail(log)
                Log.w(TAG, c.lastError)
                scheduleRestart(app, c)
            }
        }.apply { isDaemon = true }.start()
    }

    /** Restart after 1, 2, 5, 5, 5 s, on the same port so the proxy config stays valid. */
    private fun scheduleRestart(app: Context, c: Client) {
        val now = SystemClock.elapsedRealtime()
        if (now - c.lastRestartAt > RESTART_WINDOW_MS) c.restarts = 0
        if (c.restarts >= RESTART_DELAYS_MS.size) {
            c.lastError += "（连续退出 ${RESTART_DELAYS_MS.size} 次，已停止自动重启）"
            return
        }
        val delay = RESTART_DELAYS_MS[c.restarts]
        c.restarts++
        c.lastRestartAt = now
        val myGeneration = c.generation
        scheduler.schedule({
            synchronized(this) {
                if (myGeneration != c.generation || clients[c.node.key] !== c || c.alive) return@schedule
                runCatching { start(app, c) }.onFailure {
                    c.lastError = it.message ?: it.javaClass.simpleName
                    scheduleRestart(app, c)
                }
            }
        }, delay, TimeUnit.MILLISECONDS)
    }

    private fun stop(c: Client) {
        c.generation++
        c.process?.let {
            it.destroy()
            runCatching { it.waitFor(3, TimeUnit.SECONDS) }
            if (it.isAlive) it.destroyForcibly()
        }
        c.process = null
        File(c.dir, "pid").delete()
    }

    /** Kills a client left over from a previous app process (same uid, so allowed). */
    private fun killStale(dir: File) {
        val pidFile = File(dir, "pid")
        val pid = runCatching { pidFile.readText().trim().toInt() }.getOrNull() ?: return
        val cmdline = runCatching { File("/proc/$pid/cmdline").readText() }.getOrNull().orEmpty()
        if (cmdline.contains(BINARY)) android.os.Process.killProcess(pid)
        pidFile.delete()
    }

    private fun resolve(host: String): String? {
        if (host.all { it.isDigit() || it == '.' } || host.contains(':')) return host
        return runCatching {
            val all = InetAddress.getAllByName(host)
            (all.firstOrNull { it is Inet4Address } ?: all.firstOrNull())?.hostAddress
        }.getOrNull()
    }

    private fun freePort(): Int = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

    private fun portFree(port: Int): Boolean =
        runCatching { ServerSocket().use { it.bind(InetSocketAddress("127.0.0.1", port)) } }.isSuccess

    private fun canConnect(port: Int): Boolean =
        runCatching { Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 200) } }.isSuccess

    private fun pidOf(process: Process): Int? =
        runCatching {
            val field = process.javaClass.getDeclaredField("pid")
            field.isAccessible = true
            field.getInt(process)
        }.getOrNull()

    private fun tail(log: File): String =
        runCatching { log.readLines().filter { it.isNotBlank() }.takeLast(2).joinToString(" | ").takeLast(300) }.getOrDefault("")
}
