/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import org.mozilla.fenix.ext.components
import org.mozilla.fenix.utils.Settings
import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Runs the bundled EasyTier (easytier-core) without a TUN device. Its SOCKS5 server on a random
 * 127.0.0.1 port is the `easytier` outbound of the proxy core, so only the browser reaches the
 * virtual network. Status comes from easytier-cli over the RPC portal (also 127.0.0.1 only).
 */
object EasyTierController {
    private const val TAG = "GoxEasyTier"
    private const val STATE_PREFS = "gox_easytier_state"
    private const val STARTUP_TIMEOUT_MS = 15_000L
    private const val CLI_TIMEOUT_S = 5L
    private const val LOG_LIMIT = 1_000_000L
    private const val SIGNAL_BASE = 128
    private const val SIGSYS = 31
    private const val RESTART_WINDOW_MS = 60_000L
    private val RESTART_DELAYS_MS = longArrayOf(1_000, 2_000, 5_000, 5_000, 5_000)
    private val TIMESTAMPED = Regex("""^\d{4}-\d\d-\d\dT""")

    private val io = Executors.newSingleThreadExecutor()
    private val poller = Executors.newSingleThreadScheduledExecutor()
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var process: Process? = null
    @Volatile private var runningKey = ""
    @Volatile private var generation = 0
    @Volatile private var rpcPort = 0
    @Volatile private var startedAt = 0L
    @Volatile private var wanted = false
    private var restarts = 0
    private var lastRestartAt = 0L
    private var routesChangedPending = false

    /** EasyTier's SOCKS5 port; kept across restarts so the proxy config stays valid. */
    @Volatile var socksPort = 0
        private set

    @Volatile var lastError: String = ""
        private set

    /** The last status read from easytier-cli, or null before the first one. */
    @Volatile var status: EasyTierOptions.Status? = null
        private set

    /** Called (on the main thread) when routes or device names changed, so the proxy config is rebuilt. */
    @Volatile var onRoutesChanged: (() -> Unit)? = null

    val isRunning: Boolean get() = process?.isAlive == true

    fun options(settings: Settings): EasyTierOptions = EasyTierOptions.fromJson(settings.goxEasyTier)

    fun isEnabled(settings: Settings): Boolean = options(settings).enabled

    fun defaultHostname(): String = "gox-" + EasyTierOptions.dnsLabel(Build.MODEL ?: "").ifEmpty { "android" }

    /**
     * Starts, restarts (when the config changed) or stops EasyTier to match the settings. Blocking.
     * Returns what the proxy core should send to EasyTier, or null when it is off.
     */
    @Synchronized
    fun sync(app: Context): XrayConfig.EasyTierRoute? {
        val settings = app.components.settings
        val o = options(settings)
        if (!o.enabled) {
            wanted = false
            stop()
            lastError = ""
            return null
        }
        o.validate()?.let {
            wanted = false
            stop()
            lastError = it
            return null
        }
        wanted = true
        val dir = File(app.filesDir, "easytier").apply { mkdirs() }
        val state = app.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
        if (state.getString("network", null) != o.networkName) {
            // Another network: what was learned about the old one no longer applies.
            state.edit().putString("network", o.networkName).remove("routes").remove("names").apply()
        }
        val key = o.toJson()
        if (isRunning && key == runningKey) return route(app)
        stop()
        if (socksPort == 0 || !portFree(socksPort)) socksPort = freePort()
        // Another EasyTier on the phone may hold the port; then only connect out (P2P still works).
        val listen = o.listenPort > 0 && portFree(o.listenPort)
        val toml = o.toml(socksPort, defaultHostname(), listen, id(state, "instance"))
        lastError = runCatching { start(app, dir, toml, key, id(state, "machine")) }.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }.orEmpty()
        if (lastError.isEmpty()) restartsCleared()
        return route(app)
    }

    /** The CIDRs and names to send to EasyTier: configured ones plus what was learned from the network. */
    fun route(app: Context): XrayConfig.EasyTierRoute {
        val o = options(app.components.settings)
        val state = app.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
        val learned = state.getString("routes", "").orEmpty().split(',').filter { it.isNotBlank() }
        val names = runCatching { JSONObject(state.getString("names", "{}").orEmpty()) }.getOrDefault(JSONObject()).let { j ->
            j.keys().asSequence().associateWith { j.optString(it) }
        }
        val own = if (!o.dhcp) listOfNotNull(EasyTierOptions.network(o.ipv4)) else emptyList()
        val cidrs = (own + o.routeList() + learned).filter { safeRoute(it) }.distinct()
        return XrayConfig.EasyTierRoute(socksPort, cidrs, names)
    }

    /**
     * Java reports a child killed by a signal as 128 + the signal. SIGSYS (31) is Android's app
     * seccomp filter: the x86_64 Linux build calls poll/lstat, which apps may not use there.
     */
    private fun exitReason(code: Int): String = when (code) {
        SIGNAL_BASE + SIGSYS -> "（被系统拦截：这台设备是 x86_64，EasyTier 的 Linux 版用到了 Android 不允许 App 使用的系统调用；ARM 手机不受影响）"
        else -> if (code > SIGNAL_BASE) "（被信号 ${code - SIGNAL_BASE} 终止）" else "（退出码 $code）"
    }

    /** Never send everything (or loopback) into the virtual network, whatever a peer advertises. */
    private fun safeRoute(cidr: String): Boolean {
        val len = cidr.substringAfter('/').toIntOrNull() ?: return false
        return len >= 8 && !cidr.startsWith("127.") && !cidr.startsWith("0.")
    }

    private fun start(app: Context, dir: File, toml: String, key: String, machineId: String) {
        val core = File(app.applicationInfo.nativeLibraryDir, "libeasytier.so")
        require(core.exists()) { "安装包里没有 EasyTier" }
        killStale(dir)
        rpcPort = freePort()
        val config = File(dir, "config.toml")
        config.writeText(toml)
        val log = File(dir, "easytier.log")
        log.writeText("")
        val builder = ProcessBuilder(
            core.path, "-c", config.path,
            "--rpc-portal", "127.0.0.1:$rpcPort",
            "--rpc-portal-whitelist", "127.0.0.1/32",
            "--machine-id", machineId,
            "--console-log-level", "info",
        ).directory(dir).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log))
        builder.environment()["HOME"] = dir.path
        val started = XrayController.spawn(builder)
        val deadline = SystemClock.elapsedRealtime() + STARTUP_TIMEOUT_MS
        while (!canConnect(socksPort)) {
            if (!started.isAlive) throw IllegalStateException("EasyTier 启动失败" + exitReason(started.exitValue()) + "：" + tail(log))
            if (SystemClock.elapsedRealtime() > deadline) {
                started.destroy()
                throw IllegalStateException("EasyTier 启动超时：" + tail(log))
            }
            Thread.sleep(50)
        }
        process = started
        runningKey = key
        startedAt = SystemClock.elapsedRealtime()
        status = null
        pidOf(started)?.let { File(dir, "pid").writeText(it.toString()) }
        val myGeneration = ++generation
        Thread {
            val code = runCatching { started.waitFor() }.getOrNull()
            if (myGeneration == generation) {
                lastError = "EasyTier 已退出" + (code?.let { exitReason(it) } ?: "") + "：" + tail(log)
                Log.w(TAG, lastError)
                process = null
                runningKey = ""
                scheduleRestart(app)
            }
        }.apply { isDaemon = true }.start()
        schedulePoll(app, myGeneration, 2)
    }

    /** Reads the status right away (for the EasyTier page). Blocking; returns it, or null when not running. */
    fun refresh(app: Context): EasyTierOptions.Status? {
        if (!isRunning) return null
        val cli = File(app.applicationInfo.nativeLibraryDir, "libeasytier_cli.so")
        if (!cli.exists()) return null
        val dir = File(app.filesDir, "easytier")
        val s = EasyTierOptions.parseStatus(cli(cli, dir, "peer"), cli(cli, dir, "route"), cli(cli, dir, "node"))
        status = s
        learn(app, s)
        trimLog(File(dir, "easytier.log"))
        return s
    }

    /** Text table of `easytier-cli peer` for diagnostics. */
    fun peerTable(app: Context): String {
        val cli = File(app.applicationInfo.nativeLibraryDir, "libeasytier_cli.so")
        if (!isRunning || !cli.exists()) return ""
        return cli(cli, File(app.filesDir, "easytier"), "peer", json = false)
    }

    private fun cli(cli: File, dir: File, command: String, json: Boolean = true): String {
        val out = File(dir, "cli-$command.out")
        return runCatching {
            val args = mutableListOf(cli.path, "-p", "127.0.0.1:$rpcPort")
            if (json) args += listOf("-o", "json")
            args += command
            val p = XrayController.spawn(ProcessBuilder(args).directory(dir).redirectErrorStream(true).redirectOutput(out))
            if (!p.waitFor(CLI_TIMEOUT_S, TimeUnit.SECONDS)) {
                p.destroy()
                return ""
            }
            out.readText()
        }.getOrDefault("").also { out.delete() }
    }

    /** Polls every [delaySeconds]: quickly right after the start, then every 30 s. */
    private fun schedulePoll(app: Context, myGeneration: Int, delaySeconds: Long) {
        poller.schedule({
            if (myGeneration != generation || !isRunning) return@schedule
            runCatching { refresh(app) }.onFailure { Log.w(TAG, "status: ${it.message}") }
            val young = SystemClock.elapsedRealtime() - startedAt < 60_000
            schedulePoll(app, myGeneration, if (young) 3 else 30)
        }, delaySeconds, TimeUnit.SECONDS)
    }

    /** Remembers routes and names; asks for a proxy rebuild when something new appeared or moved. */
    private fun learn(app: Context, s: EasyTierOptions.Status) {
        val state = app.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
        val routes = state.getString("routes", "").orEmpty().split(',').filter { it.isNotBlank() }.toMutableList()
        val names = runCatching { JSONObject(state.getString("names", "{}").orEmpty()) }.getOrDefault(JSONObject())
        var changed = false
        s.routes.filter { safeRoute(it) && it !in routes }.forEach {
            routes += it
            changed = true
        }
        s.names.forEach { (k, v) ->
            if (names.optString(k) != v) {
                names.put(k, v)
                changed = true
            }
        }
        if (!changed) return
        state.edit().putString("routes", routes.joinToString(",")).putString("names", names.toString()).apply()
        synchronized(this) {
            if (routesChangedPending) return
            routesChangedPending = true
        }
        // Debounced: several peers usually show up together right after joining.
        main.postDelayed({
            synchronized(this) { routesChangedPending = false }
            onRoutesChanged?.invoke()
        }, 3_000)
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
        main.postDelayed({
            if (!wanted) return@postDelayed
            io.execute {
                val port = socksPort
                sync(app)
                // A new SOCKS port (the old one was taken) needs a new proxy config.
                if (port != socksPort) main.post { onRoutesChanged?.invoke() }
            }
        }, delay)
    }

    private fun restartsCleared() {
        if (SystemClock.elapsedRealtime() - lastRestartAt > RESTART_WINDOW_MS) restarts = 0
    }

    /** Whether EasyTier should run but does not (killed in the background, crashed and gave up). */
    fun needsStart(settings: Settings): Boolean = options(settings).enabled && !isRunning

    @Synchronized
    fun stop() {
        generation++
        process?.let {
            it.destroy()
            runCatching { it.waitFor(3, TimeUnit.SECONDS) }
            if (it.isAlive) it.destroyForcibly()
        }
        process = null
        runningKey = ""
        status = null
    }

    private fun id(state: android.content.SharedPreferences, key: String): String =
        state.getString(key, null) ?: UUID.randomUUID().toString().also { state.edit().putString(key, it).apply() }

    private fun killStale(dir: File) {
        val pidFile = File(dir, "pid")
        val pid = runCatching { pidFile.readText().trim().toInt() }.getOrNull() ?: return
        val cmdline = runCatching { File("/proc/$pid/cmdline").readText() }.getOrNull().orEmpty()
        if (cmdline.contains("libeasytier.so")) android.os.Process.killProcess(pid)
        pidFile.delete()
    }

    private fun trimLog(log: File) {
        if (log.length() > LOG_LIMIT) runCatching { RandomAccessFile(log, "rw").use { it.setLength(0) } }
    }

    private fun freePort(): Int = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

    private fun portFree(port: Int): Boolean =
        runCatching { ServerSocket().use { it.bind(InetSocketAddress("0.0.0.0", port)) } }.isSuccess

    private fun canConnect(port: Int): Boolean =
        runCatching { Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 200) } }.isSuccess

    private fun pidOf(process: Process): Int? =
        runCatching {
            val field = process.javaClass.getDeclaredField("pid")
            field.isAccessible = true
            field.getInt(process)
        }.getOrNull()

    private fun tail(log: File): String =
        runCatching {
            // Only timestamped lines: at start the core echoes its config, secret included.
            log.readLines().map { it.trim() }.filter { TIMESTAMPED.containsMatchIn(it) }
                .takeLast(2).joinToString(" | ").takeLast(300)
        }.getOrDefault("")
}
