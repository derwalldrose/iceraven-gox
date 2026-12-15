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
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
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
    private const val RESTART_WINDOW_MS = 60_000L
    private val RESTART_DELAYS_MS = longArrayOf(1_000, 2_000, 5_000, 5_000, 5_000)

    private val io = Executors.newSingleThreadExecutor()
    private val pool = Executors.newCachedThreadPool()
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var process: Process? = null
    @Volatile private var server: LocalServerSocket? = null
    @Volatile private var serverSocket: LocalSocket? = null
    @Volatile private var socketPath: String = ""
    @Volatile private var generation = 0
    @Volatile private var tcpBridge: ServerSocket? = null
    @Volatile private var wanted = false
    @Volatile private var starting = false
    @Volatile private var observing = false
    private val pending = AtomicInteger(0)
    private val subsLock = Any()
    /** Subscription servers pick the format by User-Agent; ask for the v2ray (base64) one. */
    private const val SUBSCRIPTION_UA = "v2rayNG/1.10.0"
    private val readyLock = java.util.concurrent.locks.ReentrantLock()
    private val readyChanged = readyLock.newCondition()
    private var restarts = 0
    private var lastRestartAt = 0L
    private val bridge = SocksBridge({ waitForXray() }, pool) { bridgeError = it }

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

    /** The routing rules in use: saved ones, or the preset for the old mode setting. */
    fun rules(settings: Settings): List<XrayRouting.Rule> = XrayRouting.load(settings.goxXrayRules, settings.goxXrayMode)

    /** Whether the proxy is switched on and has a node to use. */
    fun isActive(settings: Settings): Boolean = settings.goxXrayEnabled && selectedNode(settings) != null

    /**
     * What the core should run: the selected node when the proxy is on; with only EasyTier on, a
     * direct "node" so that just the virtual network goes through EasyTier; null to stop.
     */
    fun wantedLink(settings: Settings): String? =
        (if (settings.goxXrayEnabled) selectedNode(settings) else null)
            ?: if (EasyTierController.isEnabled(settings)) XrayConfig.DIRECT_LINK else null

    /**
     * Starts, restarts or stops Xray to match the settings, then points Gecko at it (or back to
     * direct). [onResult] runs on the main thread with an error message, or null on success.
     */
    fun apply(context: Context, onResult: (String?) -> Unit = {}) {
        val app = context.applicationContext
        observeForeground(app)
        pending.incrementAndGet()
        io.execute {
            try {
                applyBlocking(app, onResult)
            } finally {
                pending.decrementAndGet()
            }
        }
    }

    /** Restarts Xray if it should run but is not (killed in the background, crashed). */
    fun ensureRunning(context: Context) {
        val settings = context.components.settings
        if (starting || pending.get() != 0) return
        if (wantedLink(settings) != null && !isRunning) {
            Log.i(TAG, "proxy not running, restarting")
            apply(context)
        } else if (EasyTierController.needsStart(settings)) {
            // Only EasyTier is down: start it without touching the running core.
            val app = context.applicationContext
            io.execute {
                val port = EasyTierController.socksPort
                EasyTierController.sync(app)
                if (port != EasyTierController.socksPort) apply(app)
            }
        }
    }

    private fun applyBlocking(app: Context, onResult: (String?) -> Unit) {
        val settings = app.components.settings
        val link = wantedLink(settings)
        // EasyTier first, while the old core still serves pages: the new config needs its SOCKS port
        // and routes. It keeps running when only the proxy settings changed.
        val easyTier = runCatching { EasyTierController.sync(app) }.getOrNull()
        stopXray()
        val state = app.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
        if (link == null) {
            wanted = false
            stopBridges()
            lastError = ""
            val wasApplied = state.getBoolean("applied", false)
            state.edit().putBoolean("applied", false).apply()
            main.post {
                if (wasApplied) GeckoPrefs.clearProxy()
                onResult(null)
            }
            return
        }
        wanted = true
        val dir = File(app.filesDir, "xray").apply { mkdirs() }
        bridgeConnections.set(0)
        bridgeError = ""
        // The bridge comes up first: connections made while Xray starts wait for it instead of failing.
        val bridgeFailure = runCatching { ensureBridges(dir, settings.goxXrayTcpBridge) }.exceptionOrNull()
        setStarting(true)
        val error =
            (bridgeFailure ?: runCatching { startXray(app, settings, link, dir, easyTier) }.exceptionOrNull())
                ?.let { it.message ?: it.javaClass.simpleName }
        setStarting(false)
        if (error == null) restartsCleared()
        lastError = error.orEmpty()
        // Gecko is pointed at the socket either way, so turning Xray off later must clear it.
        state.edit().putBoolean("applied", true).apply()
        val path = File(dir, "s").path
        val tcp = tcpBridge?.localPort
        // Fail closed: if Xray did not start, Gecko still points at the socket, whose connections then
        // fail with a proxy error instead of silently going direct.
        geckoTarget = (if (tcp != null) "127.0.0.1:$tcp" else "file://$path") + if (error != null) "（代理未运行，网页会打不开）" else ""
        main.post {
            if (tcp != null) GeckoPrefs.useSocksTcp(tcp) else GeckoPrefs.useSocksFile(path)
            onResult(error)
        }
    }

    private fun startXray(app: Context, settings: Settings, link: String, dir: File, easyTier: XrayConfig.EasyTierRoute?) {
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
                core = core(settings),
                easyTier = easyTier,
            )
        process = instance.process
        pidOf(instance.process)?.let { File(dir, "pid").writeText(it.toString()) }
        running = Running(dir, instance.port, instance.user, instance.pass)
        val myGeneration = ++generation
        val started = instance.process
        pool.execute {
            val code = runCatching { started.waitFor() }.getOrNull()
            if (myGeneration == generation) {
                lastError = "代理已退出（$code）：" + tail(instance.log)
                Log.w(TAG, lastError)
                scheduleRestart(app)
            }
        }
    }

    /** Watchdog: restart after 1, 2, 5, 5, 5 s; give up after 5 failures within a minute. */
    private fun scheduleRestart(app: Context) {
        if (!wanted) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastRestartAt > RESTART_WINDOW_MS) restarts = 0
        if (restarts >= RESTART_DELAYS_MS.size) {
            lastError += "（连续退出 ${RESTART_DELAYS_MS.size} 次，已停止自动重启）"
            return
        }
        val delay = RESTART_DELAYS_MS[restarts]
        restarts++
        lastRestartAt = now
        setStarting(true)
        main.postDelayed({ if (wanted) apply(app) else setStarting(false) }, delay)
    }

    private fun restartsCleared() {
        if (SystemClock.elapsedRealtime() - lastRestartAt > RESTART_WINDOW_MS) restarts = 0
    }

    private fun observeForeground(app: Context) {
        if (observing) return
        observing = true
        // New devices or subnets in the virtual network: rebuild the config so they are routed.
        EasyTierController.onRoutesChanged = { if (wantedLink(app.components.settings) != null) apply(app) }
        main.post {
            ProcessLifecycleOwner.get().lifecycle.addObserver(
                object : DefaultLifecycleObserver {
                    override fun onStart(owner: LifecycleOwner) {
                        ensureRunning(app)
                        autoUpdateSubscriptions(app)
                    }
                },
            )
        }
    }

    private fun setStarting(value: Boolean) {
        readyLock.lock()
        try {
            starting = value
            readyChanged.signalAll()
        } finally {
            readyLock.unlock()
        }
    }

    /** For the bridge: the running Xray, waiting up to the startup timeout while it starts. */
    private fun waitForXray(): SocksBridge.Upstream? {
        val deadline = SystemClock.elapsedRealtime() + STARTUP_TIMEOUT_MS
        readyLock.lock()
        try {
            while (true) {
                val r = running
                if (r != null && isRunning) return SocksBridge.Upstream(r.port, r.user, r.pass)
                val left = deadline - SystemClock.elapsedRealtime()
                if (!starting || left <= 0) return null
                readyChanged.await(left, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
        } finally {
            readyLock.unlock()
        }
    }

    fun core(settings: Settings): XrayCoreOptions = XrayCoreOptions.fromJson(settings.goxXrayCore)

    fun subs(settings: Settings): MutableList<XrayProfiles.Subscription> = XrayProfiles.loadSubs(settings.goxXraySubs)

    /**
     * Downloads [sub] and replaces its nodes. Blocking; returns a summary or throws with a reason.
     * Saves the node list, selection and subscriptions, and restarts Xray if the selected node changed.
     */
    fun updateSubscription(app: Context, subId: String): String {
        val settings = app.components.settings
        val sub = subs(settings).firstOrNull { it.id == subId } ?: throw IllegalArgumentException("订阅不存在")
        val response = runCatching {
            val proxy = if (sub.viaProxy) httpProxy() else null
            SocksHttp.fetch("GET", sub.url, mapOf("User-Agent" to SUBSCRIPTION_UA, "Accept" to "*/*"), proxy = proxy)
        }
        val error: String?
        var summary = ""
        var restart = false
        synchronized(subsLock) {
            // Reload: other updates may have finished meanwhile.
            val all = subs(settings)
            val current = all.firstOrNull { it.id == subId } ?: throw IllegalArgumentException("订阅不存在")
            error = response.fold(
                onSuccess = { r ->
                    if (r.code !in 200..299) return@fold "服务器返回 ${r.code}"
                    val (links, failed) = XraySettingsDialog.parseImport(r.text)
                    if (links.isEmpty()) return@fold "没有可用的节点" + if (failed.isNotEmpty()) "（${failed.size} 行无法识别：${failed.first()}）" else "（需要 v2ray 格式：base64 或每行一个链接）"
                    val nodes = nodes(settings)
                    val oldSelected = nodes.getOrNull(settings.goxXraySelected)
                    val merge = XrayProfiles.merge(nodes, settings.goxXraySelected, current, links)
                    settings.goxXrayNodes = merge.nodes.joinToString("\n")
                    settings.goxXraySelected = merge.selected
                    restart = isActive(settings) && merge.nodes.getOrNull(merge.selected) != oldSelected
                    current.info = XrayProfiles.userInfo(r.headers["subscription-userinfo"])
                    current.updatedAt = System.currentTimeMillis()
                    summary = "${current.name}：${current.links.size} 个节点（新增 ${merge.added}，移除 ${merge.removed}" +
                        (if (failed.isNotEmpty()) "，${failed.size} 行无法识别" else "") + "）"
                    null
                },
                onFailure = { it.message ?: it.javaClass.simpleName },
            )
            current.lastError = error.orEmpty()
            settings.goxXraySubs = XrayProfiles.saveSubs(all)
        }
        if (restart) apply(app)
        if (error != null) throw IllegalStateException("${sub.name}：$error")
        return summary
    }

    /** Updates the subscriptions whose auto-update interval has passed, in the background. */
    fun autoUpdateSubscriptions(app: Context) {
        val now = System.currentTimeMillis()
        val due = subs(app.components.settings).filter { it.due(now) }
        if (due.isEmpty()) return
        pool.execute {
            due.forEach { sub -> runCatching { updateSubscription(app, sub.id) }.onFailure { Log.w(TAG, it.message.orEmpty()) } }
        }
    }

    /** Xray's SOCKS port while it runs, so app-side requests (subscriptions, WARP) go the same way as pages. */
    fun httpProxy(): SocksHttp.Proxy? = running?.takeIf { isRunning }?.let { SocksHttp.Proxy(it.port, it.user, it.pass) }

    /** HTTP through the running Xray, or direct when it is off. Blocking. */
    fun fetch(method: String, url: String, headers: Map<String, String> = emptyMap(), body: ByteArray? = null): SocksHttp.Response =
        SocksHttp.fetch(method, url, headers, body, httpProxy())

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
        core: XrayCoreOptions = XrayCoreOptions(),
        easyTier: XrayConfig.EasyTierRoute? = null,
    ): Instance {
        val binary = File(app.applicationInfo.nativeLibraryDir, "libxray.so")
        require(binary.exists()) { "安装包里没有代理核心（${binary.parent}）" }
        copyAssets(app, dir)
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val user = randomHex(8)
        val pass = randomHex(16)
        val settings = app.components.settings
        val members = if (XrayProfiles.isComposite(link)) XrayProfiles.resolve(link, nodes(settings), subs(settings)) else emptyList()
        val hosts = (members.ifEmpty { listOf(link) })
            .mapNotNull { XrayConfig.endpointOf(it)?.first }
            .distinct()
            .mapNotNull { h -> resolveIpv4(h)?.let { h to it } }
            .toMap()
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
                    core = core,
                    members = members,
                    easyTier = easyTier,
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
            if (!started.isAlive) throw IllegalStateException("代理启动失败：" + tail(log))
            if (System.currentTimeMillis() > deadline) {
                started.destroy()
                throw IllegalStateException("代理启动超时：" + tail(log))
            }
            Thread.sleep(50)
        }
        return Instance(started, port, user, pass, log)
    }

    /**
     * Real-connection test like v2rayNG's: a separate Xray for [link] (with the core settings, so
     * fragment and mux count) fetches the test URL through the node. Returns "123 ms" or a reason.
     */
    fun realDelay(app: Context, link: String, index: Int): String {
        val dir = File(app.filesDir, "xray").apply { mkdirs() }
        val core = core(app.components.settings)
        val instance = runCatching { launch(app, link, dir, "test-$index.json", core = core.copy(logLevel = "warning")) }
            .getOrElse { return it.message ?: "启动失败" }
        return try {
            val start = System.nanoTime()
            val status = probe(instance.port, instance.user to instance.pass, core.delayTestUrl)
            val ms = (System.nanoTime() - start) / 1_000_000
            val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
            if (code in 200..399) "$ms ms" else status.take(30)
        } catch (e: java.net.SocketTimeoutException) {
            "超时"
        } catch (e: Exception) {
            e.message?.take(40) ?: "失败"
        } finally {
            instance.process.destroy()
            File(dir, "test-$index.json").delete()
            File(dir, "test-$index.log").delete()
        }
    }

    /** GET [url] (http or https) through the SOCKS5 proxy on 127.0.0.1:[port]; returns the status line. */
    private fun probe(port: Int, auth: Pair<String, String>, url: String): String {
        val (https, hostPort, path) = SocksProbe.parseUrl(url) ?: SocksProbe.parseUrl(XrayCoreOptions.DEFAULT_DELAY_TEST_URL)!!
        val (host, targetPort) = hostPort
        Socket().use { socket ->
            socket.soTimeout = PROBE_TIMEOUT_MS
            socket.connect(InetSocketAddress("127.0.0.1", port), 1000)
            SocksProbe.connect(socket.getInputStream(), socket.getOutputStream(), auth, host, targetPort)
            if (!https) return SocksProbe.request(socket.getInputStream(), socket.getOutputStream(), host, path)
            val factory = javax.net.ssl.SSLSocketFactory.getDefault() as javax.net.ssl.SSLSocketFactory
            (factory.createSocket(socket, host, targetPort, true) as javax.net.ssl.SSLSocket).use { tls ->
                tls.soTimeout = PROBE_TIMEOUT_MS
                tls.startHandshake()
                return SocksProbe.request(tls.inputStream, tls.outputStream, host, path)
            }
        }
    }

    /** Text for the diagnostics dialog; runs network checks, so call it off the main thread. */
    fun diagnose(app: Context): String {
        val settings = app.components.settings
        val lines = mutableListOf<String>()
        lines += "代理开关：" + (if (settings.goxXrayEnabled) "开" else "关") + "，节点：" + (selectedNode(settings)?.let { XrayConfig.nameOf(it) } ?: "无")
        lines += "代理核心进程：" + (if (isRunning) "运行中" else "未运行") + (wantedLink(settings)?.let { "，使用：" + XrayConfig.nameOf(it) } ?: "")
        val r = running
        if (r != null) lines += "核心 SOCKS 端口：127.0.0.1:${r.port}（需密码）"
        lines += "浏览器代理地址：" + geckoTarget.ifEmpty { "未设置（直连）" }
        lines += "socket 文件：" + (if (socketPath.isNotEmpty() && File(socketPath).exists()) "存在" else "不存在")
        lines += "Gecko 经桥发起的连接数：${bridgeConnections.get()}" + bridgeError.takeIf { it.isNotEmpty() }?.let { "，最近错误：$it" }.orEmpty()
        if (lastError.isNotEmpty()) lines += "错误：$lastError"
        if (EasyTierController.isEnabled(settings)) {
            val st = EasyTierController.refresh(app)
            lines += "组网（EasyTier）：" + (if (EasyTierController.isRunning) "运行中，SOCKS 127.0.0.1:${EasyTierController.socksPort}" else "未运行") +
                (st?.let { "，本机 ${it.myIpv4.ifEmpty { "未分配" }}，${it.peers.count { p -> !p.isLocal }} 台设备" } ?: "")
            if (EasyTierController.lastError.isNotEmpty()) lines += "组网错误：" + EasyTierController.lastError
            lines += "组网路由：" + EasyTierController.route(app).cidrs.joinToString(", ").ifEmpty { "（还没有）" }
            EasyTierController.peerTable(app).takeIf { it.isNotBlank() }?.let { lines += it.trim() }
        }
        if (r != null && isRunning) {
            lines += "自检 1（直接连代理核心）：" + selfTest { s ->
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
            lines += "核心日志（最后 12 行）："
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

    /** Starts the unix-socket bridge (and the TCP one in compatibility mode) unless already running. */
    private fun ensureBridges(dir: File, tcp: Boolean) {
        if (server == null) {
            val file = File(dir, "s")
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
                    pool.execute { serveCounted(client.inputStream, client.outputStream, client) }
                }
            }
        }
        if (tcp && tcpBridge == null) {
            // Compatibility mode: the bridge also listens on a random 127.0.0.1 port (no password).
            val listener = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            tcpBridge = listener
            pool.execute {
                while (tcpBridge === listener) {
                    val client = runCatching { listener.accept() }.getOrNull() ?: break
                    bridgeConnections.incrementAndGet()
                    pool.execute { serveCounted(client.getInputStream(), client.getOutputStream(), client) }
                }
            }
        } else if (!tcp && tcpBridge != null) {
            tcpBridge?.let { runCatching { it.close() } }
            tcpBridge = null
        }
    }

    private fun serveCounted(input: InputStream, output: OutputStream, closeable: java.io.Closeable) {
        runCatching { bridge.serve(input, output, closeable) }.onFailure { bridgeError = it.message ?: it.javaClass.simpleName }
    }

    private fun stopXray() {
        generation++
        running = null
        process?.let {
            it.destroy()
            runCatching { it.waitFor() }
        }
        process = null
    }

    private fun stopBridges() {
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
