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
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runs the bundled Xray for the browser only (no VpnService).
 *
 * Xray listens for SOCKS5 on a random 127.0.0.1 port with per-run credentials. Gecko talks to a
 * [SocksBridge] on a unix socket inside the app's private files directory, so other apps can use
 * neither. All Gecko traffic, DNS included, then goes through Xray's routing.
 */
object XrayController {
    private const val TAG = "GoxXray"
    private const val STARTUP_TIMEOUT_MS = 15_000L
    private const val STATE_PREFS = "gox_xray_state"
    private const val PROBE_TIMEOUT_MS = 8_000

    private val io = Executors.newSingleThreadExecutor()
    private val pool = Executors.newCachedThreadPool()
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var process: Process? = null
    @Volatile private var server: LocalServerSocket? = null
    @Volatile private var serverSocket: LocalSocket? = null
    @Volatile private var socketPath: String = ""
    @Volatile private var generation = 0
    @Volatile private var tcpBridge: ServerSocket? = null

    /** Xray's SOCKS port and credentials of the running instance, for the self-test. */
    @Volatile private var running: Running? = null

    /** Connections the bridge accepted from Gecko since the last start, and the last bridge error. */
    val bridgeConnections = AtomicInteger(0)
    @Volatile var bridgeError: String = ""
        private set

    /** Where Gecko was pointed: `file:///...` or `127.0.0.1:port`. */
    @Volatile var geckoTarget: String = ""
        private set

    private data class Running(val dir: File, val port: Int, val user: String, val pass: String)

    /** An Xray process started for one node, listening for SOCKS5 with password on 127.0.0.1:[port]. */
    class Instance(val process: Process, val port: Int, val user: String, val pass: String, val log: File)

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
    /** The routing rules in use: saved ones, or the preset for the old mode setting. */
    fun rules(settings: Settings): List<XrayRouting.Rule> = XrayRouting.load(settings.goxXrayRules, settings.goxXrayMode)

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
            // Gecko is pointed at the socket either way, so turning Xray off later must clear it.
            state.edit().putBoolean("applied", true).apply()
            val path = socketPath
            val tcp = tcpBridge?.localPort
            // Fail closed: if Xray did not start, Gecko still points at the (now absent) socket, so pages
            // fail with a proxy error instead of silently going direct.
            val target = path.ifEmpty { File(File(app.filesDir, "xray"), "s").path }
            geckoTarget = if (error != null) "file://$target（Xray 未运行，网页会打不开）" else if (tcp != null) "127.0.0.1:$tcp" else "file://$path"
            main.post {
                when {
                    error != null -> GeckoPrefs.useSocksFile(target)
                    tcp != null -> GeckoPrefs.useSocksTcp(tcp)
                    else -> GeckoPrefs.useSocksFile(path)
                }
                onResult(error)
            }
        }
    }

    private fun startBlocking(app: Context, settings: Settings, link: String) {
        val dir = File(app.filesDir, "xray").apply { mkdirs() }
        killStale(dir)
        val instance =
            launch(
                app,
                link,
                dir,
                "config.json",
                rules = rules(settings),
                domainStrategy = settings.goxXrayDomainStrategy,
                doh = settings.goxXrayDoh.trim(),
                directSites = sites(settings.goxXrayDirectSites),
                proxySites = sites(settings.goxXrayProxySites),
            )
        process = instance.process
        pidOf(instance.process)?.let { File(dir, "pid").writeText(it.toString()) }
        running = Running(dir, instance.port, instance.user, instance.pass)
        bridgeConnections.set(0)
        bridgeError = ""

        val bridge = SocksBridge(instance.port, instance.user, instance.pass, pool) { bridgeError = it }
        startBridge(File(dir, "s"), bridge)
        if (settings.goxXrayTcpBridge) startTcpBridge(bridge)
        val myGeneration = ++generation
        val started = instance.process
        pool.execute {
            val code = runCatching { started.waitFor() }.getOrNull()
            if (myGeneration == generation) {
                lastError = "Xray 已退出（$code）：" + tail(instance.log)
                Log.w(TAG, lastError)
            }
        }
    }

    /**
     * Starts Xray for [link] with its own config file [configName] in [dir] and waits until its
     * SOCKS port answers. Throws with the end of Xray's log when it does not come up.
     */
    @Suppress("LongParameterList")
    fun launch(
        app: Context,
        link: String,
        dir: File,
        configName: String,
        rules: List<XrayRouting.Rule> = emptyList(),
        domainStrategy: String = XrayRouting.DEFAULT_DOMAIN_STRATEGY,
        doh: String = "",
        directSites: List<String> = emptyList(),
        proxySites: List<String> = emptyList(),
    ): Instance {
        val binary = File(app.applicationInfo.nativeLibraryDir, "libxray.so")
        require(binary.exists()) { "安装包里没有 Xray（${binary.parent}）" }
        copyAssets(app, dir)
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
                    rules = rules,
                    domainStrategy = domainStrategy,
                    doh = doh,
                    directSites = directSites,
                    proxySites = proxySites,
                    serverHosts = hosts,
                ),
            )
        val configFile = File(dir, configName)
        configFile.writeText(config.toString())
        val log = File(dir, configName.removeSuffix(".json") + ".log")
        val builder =
            ProcessBuilder(binary.path, "run", "-c", configFile.path)
                .directory(dir)
                .redirectErrorStream(true)
                .redirectOutput(log)
        builder.environment()["XRAY_LOCATION_ASSET"] = dir.path
        val started = builder.start()
        val deadline = System.currentTimeMillis() + STARTUP_TIMEOUT_MS
        while (!canConnect(port)) {
            if (!started.isAlive) throw IllegalStateException("Xray 启动失败：" + tail(log))
            if (System.currentTimeMillis() > deadline) {
                started.destroy()
                throw IllegalStateException("Xray 启动超时：" + tail(log))
            }
            Thread.sleep(50)
        }
        return Instance(started, port, user, pass, log)
    }

    /**
     * Real-connection test like v2rayNG's: a separate Xray for [link] fetches
     * http://www.gstatic.com/generate_204 through the node. Returns "123 ms" or a reason.
     */
    fun realDelay(app: Context, link: String, index: Int): String {
        val dir = File(app.filesDir, "xray").apply { mkdirs() }
        val instance = runCatching { launch(app, link, dir, "test-$index.json") }.getOrElse { return it.message ?: "启动失败" }
        return try {
            val start = System.nanoTime()
            Socket().use { socket ->
                socket.soTimeout = PROBE_TIMEOUT_MS
                socket.connect(InetSocketAddress("127.0.0.1", instance.port), 1000)
                val status = SocksProbe.httpGet(socket.getInputStream(), socket.getOutputStream(), instance.user to instance.pass)
                val ms = (System.nanoTime() - start) / 1_000_000
                if (status.contains(" 204") || status.contains(" 200")) "$ms ms" else status.take(30)
            }
        } catch (e: java.net.SocketTimeoutException) {
            "超时"
        } catch (e: Exception) {
            e.message?.take(40) ?: "失败"
        } finally {
            instance.process.destroy()
            File(dir, "test-$index.json").delete()
        }
    }

    /** Text for the diagnostics dialog; runs network checks, so call it off the main thread. */
    fun diagnose(app: Context): String {
        val settings = app.components.settings
        val lines = mutableListOf<String>()
        lines += "开关：" + (if (settings.goxXrayEnabled) "开" else "关") + "，节点：" + (selectedNode(settings)?.let { XrayConfig.nameOf(it) } ?: "无")
        lines += "Xray 进程：" + (if (isRunning) "运行中" else "未运行")
        val r = running
        if (r != null) lines += "Xray SOCKS 端口：127.0.0.1:${r.port}（需密码）"
        lines += "Gecko 代理地址：" + geckoTarget.ifEmpty { "未设置（直连）" }
        lines += "socket 文件：" + (if (socketPath.isNotEmpty() && File(socketPath).exists()) "存在" else "不存在")
        lines += "Gecko 经桥发起的连接数：${bridgeConnections.get()}" + bridgeError.takeIf { it.isNotEmpty() }?.let { "，最近错误：$it" }.orEmpty()
        if (lastError.isNotEmpty()) lines += "错误：$lastError"
        if (r != null && isRunning) {
            lines += "自检 1（直接连 Xray）：" + selfTest { s ->
                Socket().use {
                    it.soTimeout = PROBE_TIMEOUT_MS
                    it.connect(InetSocketAddress("127.0.0.1", r.port), 1000)
                    s(it.getInputStream(), it.getOutputStream(), r.user to r.pass)
                }
            }
            lines += "自检 2（经 socket 文件和桥，模拟 Gecko）：" + selfTest { s ->
                LocalSocket().use {
                    it.connect(LocalSocketAddress(socketPath, LocalSocketAddress.Namespace.FILESYSTEM))
                    it.soTimeout = PROBE_TIMEOUT_MS
                    s(it.inputStream, it.outputStream, null)
                }
            }
            lines += ""
            lines += "Xray 日志（最后 12 行）："
            lines += runCatching { File(r.dir, "config.log").readLines().filter { it.isNotBlank() }.takeLast(12) }.getOrDefault(emptyList())
        }
        return lines.joinToString("\n")
    }

    private fun selfTest(run: ((InputStream, OutputStream, Pair<String, String>?) -> String) -> String): String {
        val start = System.nanoTime()
        return runCatching {
            val status = run { input, output, auth -> SocksProbe.httpGet(input, output, auth) }
            "$status，${(System.nanoTime() - start) / 1_000_000} ms"
        }.getOrElse { "失败：" + (it.message ?: it.javaClass.simpleName) }
    }

    private fun startBridge(file: File, bridge: SocksBridge) {
        file.delete()
        val socket = LocalSocket(LocalSocket.SOCKET_STREAM)
        socket.bind(LocalSocketAddress(file.path, LocalSocketAddress.Namespace.FILESYSTEM))
        val listener = LocalServerSocket(socket.fileDescriptor)
        serverSocket = socket
        server = listener
        socketPath = file.path
        pool.execute {
            while (server === listener) {
                val client = runCatching { listener.accept() }.getOrNull() ?: break
                if (server !== listener) {
                    runCatching { client.close() }
                    break
                }
                bridgeConnections.incrementAndGet()
                pool.execute { serveCounted(bridge, client.inputStream, client.outputStream, client) }
            }
        }
    }

    /** Compatibility mode: the bridge also listens on a random 127.0.0.1 port (no password). */
    private fun startTcpBridge(bridge: SocksBridge) {
        val listener = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        tcpBridge = listener
        pool.execute {
            while (tcpBridge === listener) {
                val client = runCatching { listener.accept() }.getOrNull() ?: break
                bridgeConnections.incrementAndGet()
                pool.execute { serveCounted(bridge, client.getInputStream(), client.getOutputStream(), client) }
            }
        }
    }

    private fun serveCounted(bridge: SocksBridge, input: InputStream, output: OutputStream, closeable: java.io.Closeable) {
        runCatching { bridge.serve(input, output, closeable) }.onFailure { bridgeError = it.message ?: it.javaClass.simpleName }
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
        tcpBridge?.let { runCatching { it.close() } }
        tcpBridge = null
        running = null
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
