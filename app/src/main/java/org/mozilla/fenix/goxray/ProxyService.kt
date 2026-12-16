/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import org.mozilla.fenix.R
import org.mozilla.fenix.ext.components
import java.io.File
import java.util.concurrent.Executors

/**
 * One foreground service for "后台保持" and VPN mode. With keep-alive it only holds a notification,
 * so Android is less likely to stop the browser (and with it the proxy core and EasyTier) in the
 * background. In VPN mode it also owns the VPN interface; the proxy core reads it through its
 * `tun` inbound, so other apps use the same nodes and routing rules. The browser itself and the
 * app's own processes are left out of the VPN: they keep using the built-in path, and the core's
 * own connections cannot loop back into the VPN.
 */
class ProxyService : VpnService() {
    private val io = Executors.newSingleThreadExecutor()
    @Volatile private var tunKey = ""

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Within a few seconds of startForegroundService, and before anything slow.
        goForeground()
        when (intent?.action) {
            ACTION_STOP -> {
                val settings = applicationContext.components.settings
                settings.goxProxyService = XrayController.serviceOptions(settings).copy(keepAlive = false, vpn = false).toJson()
                io.execute { reconcile() }
            }
            else -> io.execute { reconcile() }
        }
        return START_STICKY
    }

    /** Opens, rebuilds or closes the VPN interface to match the settings, then restarts the core when that changed. */
    private fun reconcile() {
        val app = applicationContext
        var options = XrayController.serviceOptions(app.components.settings)
        val wantTun = vpnWanted(app)
        val key = if (wantTun) options.toJson() else ""
        var changed = false
        if (key != tunKey || (wantTun && tun == null)) {
            val old = tun
            tun = null
            tunKey = ""
            if (wantTun) {
                val opened = runCatching { establish(options) }
                tun = opened.getOrNull()
                tunKey = if (tun != null) key else ""
                if (tun != null) revoked = false
                lastError = opened.exceptionOrNull()?.let { "VPN 启动失败：" + (it.message ?: it.javaClass.simpleName) }
                    ?: if (tun == null) "VPN 没有授权，或被其他 VPN 占用" else ""
                if (tun == null) {
                    // Turn VPN mode off rather than retry on every restart of the core.
                    val settings = app.components.settings
                    settings.goxProxyService = XrayController.serviceOptions(settings).copy(vpn = false).toJson()
                }
            } else {
                lastError = ""
            }
            runCatching { old?.close() }
            changed = old != null || tun != null
        }
        if (changed) XrayController.apply(app)
        options = XrayController.serviceOptions(app.components.settings)
        main.post {
            if (!options.wanted) {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            } else {
                updateNotification(app)
            }
        }
    }

    private fun establish(options: ProxyServiceOptions): ParcelFileDescriptor? {
        val b = Builder()
            .setSession("代理")
            .setMtu(XrayConfig.TUN_MTU)
            .addAddress(TUN_ADDRESS, 30)
            .addRoute("0.0.0.0", 0)
            // IPv6 goes into the VPN too, so it cannot leak around it; apps then fall back to IPv4.
            .addAddress(TUN_ADDRESS6, 126)
            .addRoute("::", 0)
            .addDnsServer(TUN_DNS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) b.setMetered(false)
        val self = packageName
        when (options.appMode) {
            ProxyServiceOptions.APPS_INCLUDE -> options.apps.filter { it != self }.forEach { runCatching { b.addAllowedApplication(it) } }
            else -> {
                b.addDisallowedApplication(self)
                if (options.appMode == ProxyServiceOptions.APPS_EXCLUDE) {
                    options.apps.filter { it != self }.forEach { runCatching { b.addDisallowedApplication(it) } }
                }
            }
        }
        openAppIntent(this)?.let { b.setConfigureIntent(it) }
        return b.establish()
    }

    /** The user turned the VPN off in system settings, or another VPN took over. */
    override fun onRevoke() {
        val settings = applicationContext.components.settings
        settings.goxProxyService = XrayController.serviceOptions(settings).copy(vpn = false).toJson()
        revoked = true
        io.execute { reconcile() }
    }

    override fun onDestroy() {
        instance = null
        val old = tun
        tun = null
        tunKey = ""
        if (old != null) {
            runCatching { old.close() }
            XrayController.apply(applicationContext)
        }
        io.shutdown()
        super.onDestroy()
    }

    private fun goForeground() {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(this), type)
    }

    companion object {
        private const val TAG = "GoxProxyService"
        private const val CHANNEL = "gox_proxy"
        private const val NOTIFICATION_ID = 0x6f78
        private const val ACTION_SYNC = "org.mozilla.fenix.goxray.SYNC"
        private const val ACTION_STOP = "org.mozilla.fenix.goxray.STOP"
        private const val TUN_ADDRESS = "172.19.0.1"
        private const val TUN_ADDRESS6 = "fdfe:dcba:9876::1"
        /** Inside the VPN's /30, so apps' DNS goes into the VPN, where the DNS module answers it. */
        private const val TUN_DNS = "172.19.0.2"
        private val main = Handler(Looper.getMainLooper())

        @Volatile private var instance: ProxyService? = null

        /** The open VPN interface; the proxy core gets it as stdin. */
        @Volatile var tun: ParcelFileDescriptor? = null
            private set

        @Volatile var lastError: String = ""
            private set

        /** Another VPN (or the system) took the VPN over; VPN mode was turned off. Cleared when it is on again. */
        @Volatile var revoked: Boolean = false
            private set

        val isRunning: Boolean get() = instance != null

        /** Xray's Android builds read the VPN interface from fd 0; the 32-bit ARM build is a plain Linux one. */
        fun vpnSupported(context: Context): Boolean = File(context.applicationInfo.nativeLibraryDir).name != "arm"

        fun wanted(context: Context): Boolean = XrayController.serviceOptions(context.components.settings).wanted

        /** VPN mode is on, allowed, possible, and the core will run. */
        fun vpnWanted(context: Context): Boolean {
            val settings = context.components.settings
            val o = XrayController.serviceOptions(settings)
            return o.vpn && o.vpnProblem() == null && vpnSupported(context) && VpnService.prepare(context) == null &&
                XrayController.wantedLink(settings) != null
        }

        /**
         * Starts, updates or stops the service to match the settings. Call on the main thread. From
         * the background Android may refuse to start it; the next time the browser comes to the
         * foreground it is started.
         */
        fun sync(context: Context) {
            val app = context.applicationContext
            val running = instance
            if (running != null) {
                running.io.execute { running.reconcile() }
                return
            }
            if (!wanted(app)) return
            runCatching {
                app.startForegroundService(Intent(app, ProxyService::class.java).setAction(ACTION_SYNC))
            }.onFailure { Log.w(TAG, "cannot start: ${it.message}") }
        }

        fun updateNotification(context: Context) {
            if (instance == null) return
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            runCatching { nm.notify(NOTIFICATION_ID, notification(context)) }
        }

        private fun openAppIntent(context: Context): PendingIntent? {
            val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return null
            return PendingIntent.getActivity(context, 1, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }

        private fun notification(context: Context): Notification {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm?.getNotificationChannel(CHANNEL) == null) {
                nm?.createNotificationChannel(
                    NotificationChannel(CHANNEL, "代理与组网", NotificationManager.IMPORTANCE_LOW).apply {
                        description = "后台保持和 VPN 模式运行时显示"
                        setShowBadge(false)
                    },
                )
            }
            val settings = context.components.settings
            val link = XrayController.wantedLink(settings)
            val vpn = tun != null
            val title = when {
                vpn -> "VPN 已开启"
                link != null -> "代理运行中"
                else -> "后台保持"
            }
            val parts = mutableListOf<String>()
            link?.let { parts += XrayConfig.nameOf(it) }
            if (EasyTierController.isEnabled(settings)) parts += "组网" + (EasyTierController.status?.myIpv4?.takeIf { it.isNotEmpty() }?.let { " ${it.substringBefore('/')}" } ?: "")
            if (lastError.isNotEmpty()) parts += lastError
            val stop = PendingIntent.getService(
                context, 2, Intent(context, ProxyService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            return NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_status_logo)
                .setContentTitle(title)
                .setContentText(parts.joinToString(" · ").ifEmpty { "浏览器在后台继续运行" })
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setContentIntent(openAppIntent(context))
                .addAction(0, if (vpn) "关闭 VPN 和后台保持" else "关闭后台保持", stop)
                .build()
        }
    }
}

/**
 * Asks for the VPN permission (the system dialog needs an activity result), then starts the
 * service; with no answer it turns VPN mode back off.
 */
class VpnPermissionActivity : android.app.Activity() {
    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        val intent = VpnService.prepare(this)
        if (intent == null) {
            done(true)
        } else {
            runCatching { startActivityForResult(intent, REQUEST) }.onFailure { done(false) }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST) done(resultCode == RESULT_OK)
    }

    private fun done(granted: Boolean) {
        val settings = applicationContext.components.settings
        if (!granted) {
            settings.goxProxyService = XrayController.serviceOptions(settings).copy(vpn = false).toJson()
            android.widget.Toast.makeText(this, "没有得到 VPN 授权，VPN 模式未开启", android.widget.Toast.LENGTH_LONG).show()
        }
        ProxyService.sync(this)
        XrayController.apply(this)
        onResult?.invoke(granted)
        onResult = null
        finish()
    }

    companion object {
        private const val REQUEST = 0x76
        /** For the page that asked: called once with whether permission was granted. */
        @Volatile var onResult: ((Boolean) -> Unit)? = null
    }
}
