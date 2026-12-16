/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import com.google.android.material.materialswitch.MaterialSwitch
import org.mozilla.fenix.ext.components
import java.util.concurrent.Executors

/** "后台与 VPN": keep-alive, VPN mode for other apps, and which apps use it. Changes apply at once. */
object ProxyServicePage {
    private val pool = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    @Suppress("LongMethod")
    fun show(context: Context, onChanged: () -> Unit) {
        val settings = context.components.settings
        val app = context.applicationContext
        val ui = ProxyUi(context)
        val page = ui.Page("后台与 VPN")
        val c = page.content
        var open = true
        // While refresh() sets the switches from the settings, their listeners do nothing.
        var updating = false
        fun options() = XrayController.serviceOptions(settings)
        fun save(o: ProxyServiceOptions) {
            settings.goxProxyService = o.toJson()
            ProxyService.sync(app)
            XrayController.apply(app)
            onChanged()
        }

        val keep = ui.section(c, "后台保持")
        lateinit var keepSwitch: MaterialSwitch
        keepSwitch = ui.switchRow(
            keep, "后台保持",
            "显示一个常驻通知，浏览器切到后台时系统不容易关掉它，代理和组网就不会断。耗电会多一点。",
            options().keepAlive,
        ) { on ->
            if (updating) return@switchRow
            if (on) askNotifications(context)
            save(options().copy(keepAlive = on))
        }

        val vpnCard = ui.section(c, "VPN 模式")
        val state = ui.row("", null)
        lateinit var vpnSwitch: MaterialSwitch
        vpnSwitch = ui.switchRow(
            vpnCard, "VPN 模式",
            "手机上的其他 App 也走代理，用同样的节点和路由规则；组网的虚拟网它们也能访问。浏览器本身仍走内置通道。系统会显示钥匙图标。",
            options().vpn,
        ) { on ->
            if (updating) return@switchRow
            if (!on) {
                save(options().copy(vpn = false))
                return@switchRow
            }
            val problem = when {
                !ProxyService.vpnSupported(context) -> "这台设备（32 位 ARM）的代理核心不支持 VPN 模式"
                else -> options().copy(vpn = true).vpnProblem()
            }
            if (problem != null) {
                ui.toast(problem, long = true)
                vpnSwitch.isChecked = false
                return@switchRow
            }
            askNotifications(context)
            strictPrivateDns(context)?.let { ui.toast(privateDnsWarning(it), long = true) }
            settings.goxProxyService = options().copy(vpn = true).toJson()
            if (VpnService.prepare(context) != null) {
                // The page polls the settings, so the switch follows a refusal by itself.
                VpnPermissionActivity.onResult = { onChanged() }
                context.startActivity(Intent(context, VpnPermissionActivity::class.java).addFlags(if (context is Activity) 0 else Intent.FLAG_ACTIVITY_NEW_TASK))
            } else {
                save(options())
            }
        }
        vpnCard.addView(state.view, ui.lp)

        val appsCard = ui.section(c, "分应用代理（VPN 模式）")
        val appsRow = ui.row("选择应用", null)
        val mode = ui.choiceRow(appsCard, "哪些 App 走 VPN", ProxyServiceOptions.APP_MODES, options().appMode) { m ->
            val o = options().copy(appMode = m)
            if (o.vpn && o.vpnProblem() != null) {
                ui.toast(o.vpnProblem()!! + "，先选应用", long = true)
                settings.goxProxyService = o.toJson()
                AppPickerPage.show(context, o.apps) { picked -> save(options().copy(apps = picked)) }
            } else {
                save(o)
            }
        }
        appsRow.view.background = ui.ripple(null, 0)
        appsRow.view.setOnClickListener { AppPickerPage.show(context, options().apps) { picked -> save(options().copy(apps = picked)) } }
        appsCard.addView(appsRow.view, ui.lp)

        c.addView(
            ui.note(
                "VPN 模式下，其他 App 的网络都经过浏览器里的代理核心；关掉代理开关也会关掉 VPN（只开组网时仍可用）。" +
                    "浏览器被系统关掉时 VPN 也会断开，建议同时开启“后台保持”。",
            ).apply { setPadding(ui.dp(28), ui.dp(16), ui.dp(28), 0) },
            ui.lp,
        )

        fun refresh() {
            if (!open) return
            val o = options()
            updating = true
            keepSwitch.isChecked = o.keepAlive
            vpnSwitch.isChecked = o.vpn
            updating = false
            mode.value = o.appMode
            mode.row?.summary(mode.label())
            val privateDns = if (o.vpn) strictPrivateDns(context) else null
            val (title, detail, color) = when {
                !o.vpn && ProxyService.revoked -> Triple("已断开", "其他 App 开启了 VPN，系统只允许一个 VPN，这里已自动关闭。浏览器不受影响，需要时再打开。", ui.warning)
                !o.vpn -> Triple("未开启", null, ui.onSurfaceVariant)
                privateDns != null -> Triple("其他 App 可能打不开网页", privateDnsWarning(privateDns), ui.warning)
                ProxyService.lastError.isNotEmpty() -> Triple("出错了", ProxyService.lastError, ui.error)
                ProxyService.tun != null -> Triple("VPN 已连接", XrayController.wantedLink(settings)?.let { XrayConfig.nameOf(it) }, ui.success)
                XrayController.wantedLink(settings) == null -> Triple("等待代理启动", "代理设置页里启动代理（或开启组网）后 VPN 自动连接", ui.warning)
                else -> Triple("正在连接…", null, ui.onSurface)
            }
            state.title.text = title
            state.title.setTextColor(color)
            state.summary(detail)
            appsRow.summary(
                when (o.appMode) {
                    ProxyServiceOptions.APPS_ALL -> "全部应用都走 VPN（浏览器除外）"
                    else -> "已选 ${o.apps.size} 个 · 点这里选择"
                },
            )
            appsRow.view.alpha = if (o.appMode == ProxyServiceOptions.APPS_ALL) 0.5f else 1f
            appsRow.view.isEnabled = o.appMode != ProxyServiceOptions.APPS_ALL
        }

        var notificationsAllowed = notificationsAllowed(context)
        fun poll() {
            if (!open) return
            // A notification posted before the permission was granted stays hidden; post it again.
            val allowed = notificationsAllowed(context)
            if (allowed && !notificationsAllowed) ProxyService.updateNotification(app)
            notificationsAllowed = allowed
            refresh()
            main.postDelayed({ poll() }, 2_000)
        }
        page.onClosed = {
            open = false
            onChanged()
        }
        page.show()
        poll()
    }

    /**
     * The system's private DNS host when it is set to a fixed host ("指定的私人 DNS 提供商"). In VPN
     * mode Android then sends all DNS as DNS over TLS into the VPN and, when that check fails,
     * apps cannot resolve any name; "自动" works.
     */
    private fun strictPrivateDns(context: Context): String? {
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java) ?: return null
        val net = cm.activeNetwork ?: return null
        return cm.getLinkProperties(net)?.privateDnsServerName?.takeIf { it.isNotBlank() }
    }

    private fun privateDnsWarning(host: String) =
        "系统设置了私人 DNS（$host），VPN 模式下其他 App 可能解析不了域名。请在系统设置 → 网络 → 私人 DNS 改为“自动”或关闭。"

    private fun notificationsAllowed(context: Context) =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    /** Android 13+: the notification of the service is hidden without this permission. */
    private fun askNotifications(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        var c: Context? = context
        while (c is ContextWrapper && c !is Activity) c = c.baseContext
        (c as? Activity)?.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0x70)
    }
}

/** Picks apps for per-app VPN: launcher apps with a search box; saved when the page closes. */
object AppPickerPage {
    private val pool = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private class App(val pkg: String, val label: String, val system: Boolean, var icon: Drawable? = null)

    @Suppress("LongMethod")
    fun show(context: Context, selected: Set<String>, onDone: (Set<String>) -> Unit) {
        val ui = ProxyUi(context)
        val page = ui.Page("选择应用")
        val c = page.content
        val chosen = selected.toMutableSet()
        val searchCard = ui.section(c, null)
        val search = ui.field(searchCard, "搜索", "", "应用名或包名")
        val showSystem = ui.switchRow(searchCard, "显示系统应用", null, false)
        val count = ui.note("正在读取应用列表…").apply { setPadding(ui.dp(28), ui.dp(12), ui.dp(28), 0) }
        c.addView(count, ui.lp)
        val list = ui.section(c, null)
        var apps: List<App> = emptyList()

        fun render() {
            list.removeAllViews()
            val q = search.value.lowercase()
            val shown = apps.filter { (showSystem.isChecked || !it.system || it.pkg in chosen) && (q.isEmpty() || it.label.lowercase().contains(q) || it.pkg.contains(q)) }
                .sortedWith(compareBy<App>({ it.pkg !in chosen }, { it.label.lowercase() }))
            count.text = "已选 ${chosen.size} 个 · 显示 ${shown.size} 个"
            shown.take(400).forEachIndexed { i, a ->
                if (i > 0) ui.divider(list)
                val box = MaterialSwitch(context).apply {
                    isChecked = a.pkg in chosen
                    contentDescription = a.label
                    setOnCheckedChangeListener { _, on ->
                        if (on) chosen += a.pkg else chosen -= a.pkg
                        count.text = "已选 ${chosen.size} 个 · 显示 ${shown.size} 个"
                    }
                }
                val r = ui.row(a.label, a.pkg, box) { box.toggle() }
                r.view.addView(ImageView(context).apply {
                    setImageDrawable(a.icon)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }, 0, LinearLayout.LayoutParams(ui.dp(36), ui.dp(36)).apply { marginEnd = ui.dp(14); gravity = Gravity.CENTER_VERTICAL })
                list.addView(r.view, ui.lp)
            }
            list.visibility = if (shown.isEmpty()) View.GONE else View.VISIBLE
        }

        search.input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = render()
        })
        showSystem.setOnCheckedChangeListener { _, _ -> render() }
        var open = true
        page.onClosed = {
            open = false
            if (chosen != selected) onDone(chosen.toSet())
        }
        page.show()
        val pm = context.packageManager
        val self = context.packageName
        pool.execute {
            val loaded = pm.getInstalledApplications(0)
                .filter { it.packageName != self && pm.checkPermission(Manifest.permission.INTERNET, it.packageName) == PackageManager.PERMISSION_GRANTED }
                .map { info ->
                    App(info.packageName, runCatching { pm.getApplicationLabel(info).toString() }.getOrDefault(info.packageName),
                        info.flags and ApplicationInfo.FLAG_SYSTEM != 0 && pm.getLaunchIntentForPackage(info.packageName) == null,
                        runCatching { pm.getApplicationIcon(info) }.getOrNull())
                }
            main.post {
                if (!open) return@post
                apps = loaded
                render()
            }
        }
    }
}
