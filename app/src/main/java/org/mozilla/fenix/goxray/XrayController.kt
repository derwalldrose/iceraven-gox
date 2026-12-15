/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.mozilla.fenix.ext.components
import org.mozilla.fenix.utils.Settings
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.Executors

/**
 * Runs the bundled Xray for the browser only (no VpnService).
 *
 * Xray listens for SOCKS5 on a random 127.0.0.1 port with per-run credentials. Gecko talks to a
 * [SocksBridge] on a unix socket inside the app's private files directory, so other apps can use
 * neither. All Gecko traffic, DNS included, then goes through Xray's routing.
 */
object XrayController {
    private const val TAG = "GoxXray"
    private const val STARTUP_TIMEOUT_MS = 4_000L
    private const val STATE_PREFS = "gox_xray_state"

    private val io = Executors.newSingleThreadExecutor()
    private val pool = Executors.newCachedThreadPool()
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var process: Process? = null
    @Volatile private var server: LocalServerSocket? = null
    @Volatile private var serverSocket: LocalSocket? = null
    @Volatile private var socketPath: String = ""
    @Volatile private var generation = 0

    /** Last start error or unexpected exit, shown in settings; empty while running fine. */
    @Volatile var lastError: String = ""
        private set

    val isRunning: Boolean get() = process?.isAlive == true

    fun nodes(settings: Settings): List<String> =
        settings.goxXrayNodes.lines().map { it.trim() }.filter { it.isNotEmpty() }

    fun selectedNode(settings: Settings): String? {
        val nodes = nodes(settings)
        if (nodes.isEmpty()) return null
        return nodes[settings.goxXraySelected.coerceIn(0, nodes.lastIndex)]
    }

    /** Whether Xray is switched on and has a node to use. */
    fun isActive(settings: Settings): Boolean = settings.goxXrayEnabled && selectedNode(settings) != null

    /**
     * Starts, restarts or stops Xray to match the settings, then points Gecko at it (or back to
     * direct). [onResult] runs on the main thread with an error message, or null on success.
     */
    fun apply(context: Context, onResult: (String?) -> Unit = {}) {
        val app = context.applicationContext
        io.execute {
            stopBlocking()
            val settings = app.components.settings
            val link = if (settings.goxXrayEnabled) selectedNode(settings) else null
            val state = app.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
            if (link == null) {
                lastError = ""
                val wasApplied = state.getBoolean("applied", false)
                state.edit().putBoolean("applied", false).apply()
                main.post {
                    if (wasApplied) GeckoPrefs.clearProxy()
                    onResult(null)
                }
                return@execute
            }
            val error =
                runCatching { startBlocking(app, settings, link) }
                    .exceptionOrNull()
                    ?.let { it.message ?: it.javaClass.simpleName }
            lastError = error.orEmpty()
            state.edit().putBoolean("applied", error == null).apply()
            val path = socketPath
            main.post {
                if (error == null) GeckoPrefs.useSocksFile(path) else GeckoPrefs.clearProxy()
                onResult(error)
            }
        }
    }

    private fun startBlocking(app: Context, settings: Settings, link: String) {
        val dir = File(app.filesDir, "xray").apply { mkdirs() }
        val binary = File(app.applicationInfo.nativeLibraryDir, "libxray.so")
        require(binary.exists()) { "安装包里没有 Xray（${binary.parent}）" }
        copyAssets(app, dir)
        killStale(dir)

        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val user = randomHex(8)
        val pass = randomHex(16)
        val host = XrayConfig.endpointOf(link)?.first
        val ip = host?.let { resolveIpv4(it) }
        val hosts = if (host != null && ip != null) mapOf(host to ip) else emptyMap()
        val config =
            XrayConfig.build(
                link,
                XrayConfig.Options(
                    socksPort = port,
                    socksUser = user,
                    socksPass = pass,
                    mode = if (settings.goxXrayMode == "global") XrayConfig.Mode.GLOBAL else XrayConfig.Mode.BYPASS_CN,
                    doh = settings.goxXrayDoh.trim(),
                    directSites = sites(settings.goxXrayDirectSites),
                    proxySites = sites(settings.goxXrayProxySites),
                    serverHosts = hosts,
                ),
            )
        val configFile = File(dir, "config.json")
        configFile.writeText(config.toString())
        val log = File(dir, "xray.log")

        val builder =
            ProcessBuilder(binary.path, "run", "-c", configFile.path)
                .directory(dir)
                .redirectErrorStream(true)
                .redirectOutput(log)
        builder.environment()["XRAY_LOCATION_ASSET"] = dir.path
        val started = builder.start()
        process = started
        pidOf(started)?.let { File(dir, "pid").writeText(it.toString()) }

        val deadline = System.currentTimeMillis() + STARTUP_TIMEOUT_MS
        while (!canConnect(port)) {
            if (!started.isAlive) throw IllegalStateException("Xray 启动失败：" + tail(log))
            if (System.currentTimeMillis() > deadline) {
                started.destroy()
                throw IllegalStateException("Xray 启动超时：" + tail(log))
            }
            Thread.sleep(100)
        }

        startBridge(File(dir, "s"), port, user, pass)
        val myGeneration = ++generation
        pool.execute {
            val code = runCatching { started.waitFor() }.getOrNull()
            if (myGeneration == generation) {
                lastError = "Xray 已退出（$code）：" + tail(log)
                Log.w(TAG, lastError)
            }
        }
    }

    private fun startBridge(file: File, port: Int, user: String, pass: String) {
        file.delete()
        val socket = LocalSocket(LocalSocket.SOCKET_STREAM)
        socket.bind(LocalSocketAddress(file.path, LocalSocketAddress.Namespace.FILESYSTEM))
        val listener = LocalServerSocket(socket.fileDescriptor)
        serverSocket = socket
        server = listener
        socketPath = file.path
        val bridge = SocksBridge(port, user, pass, pool)
        pool.execute {
            while (server === listener) {
                val client = runCatching { listener.accept() }.getOrNull() ?: break
                if (server !== listener) {
                    runCatching { client.close() }
                    break
                }
                pool.execute { bridge.serve(client.inputStream, client.outputStream, client) }
            }
        }
    }

    private fun stopBlocking() {
        generation++
        val listener = server
        server = null
        if (listener != null) {
            // accept() does not return on close() on every Android version; connect once to wake it.
            runCatching {
                LocalSocket().use { it.connect(LocalSocketAddress(socketPath, LocalSocketAddress.Namespace.FILESYSTEM)) }
            }
            runCatching { listener.close() }
            runCatching { serverSocket?.close() }
        }
        serverSocket = null
        process?.let {
            it.destroy()
            runCatching { it.waitFor() }
        }
        process = null
        if (socketPath.isNotEmpty()) File(socketPath).delete()
    }

    /** Kills an Xray left over from a previous app process (same uid, so allowed). */
    private fun killStale(dir: File) {
        val pidFile = File(dir, "pid")
        val pid = runCatching { pidFile.readText().trim().toInt() }.getOrNull() ?: return
        val cmdline = runCatching { File("/proc/$pid/cmdline").readText() }.getOrNull().orEmpty()
        if (cmdline.contains("libxray.so")) android.os.Process.killProcess(pid)
        pidFile.delete()
    }

    private fun copyAssets(app: Context, dir: File) {
        val stamp = app.packageManager.getPackageInfo(app.packageName, 0).lastUpdateTime.toString()
        val stampFile = File(dir, "assets.stamp")
        if (stampFile.exists() && stampFile.readText() == stamp && File(dir, "geosite.dat").exists()) return
        for (name in listOf("geoip.dat", "geosite.dat")) {
            app.assets.open("xray/$name").use { input -> File(dir, name).outputStream().use { input.copyTo(it) } }
        }
        stampFile.writeText(stamp)
    }

    private fun resolveIpv4(host: String): String? {
        if (host.all { it.isDigit() || it == '.' } || host.contains(':')) return null
        return runCatching { InetAddress.getAllByName(host).firstOrNull { it is Inet4Address }?.hostAddress }.getOrNull()
    }

    private fun canConnect(port: Int): Boolean =
        runCatching { Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 200) } }.isSuccess

    private fun pidOf(process: Process): Int? =
        runCatching {
            val field = process.javaClass.getDeclaredField("pid")
            field.isAccessible = true
            field.getInt(process)
        }.getOrNull()

    private fun tail(log: File): String =
        runCatching { log.readLines().filter { it.isNotBlank() }.takeLast(2).joinToString(" | ").takeLast(300) }
            .getOrDefault("")

    private fun randomHex(bytes: Int): String {
        val b = ByteArray(bytes)
        SecureRandom().nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }

    fun sites(text: String): List<String> =
        text.split(',', ' ', '\n', ';', '，')
            .map { it.trim().lowercase().removePrefix("*.").removePrefix(".") }
            .map { if (it.contains("://")) it.substringAfter("://").substringBefore('/') else it }
            .filter { it.contains('.') && it.all { c -> c.isLetterOrDigit() || c == '.' || c == '-' } }
            .distinct()
}
