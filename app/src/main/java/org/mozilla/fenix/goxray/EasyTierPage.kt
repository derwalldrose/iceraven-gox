/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.LinearLayout
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.mozilla.fenix.ext.components
import java.util.concurrent.Executors

/**
 * The EasyTier page: on/off, live status with the devices in the network, and the settings.
 * Settings are saved when the switch is turned or the page closes; [onSaved] then applies them.
 */
object EasyTierPage {
    private val pool = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    @Suppress("LongMethod")
    fun show(context: Context, onSaved: () -> Unit) {
        val settings = context.components.settings
        val app = context.applicationContext
        val ui = ProxyUi(context)
        var saved = EasyTierController.options(settings)
        var open = true
        val page = ui.Page("组网（EasyTier）")
        val c = page.content
        val banner = ui.banner(c)

        val top = ui.section(c, null)
        lateinit var enabled: com.google.android.material.materialswitch.MaterialSwitch

        val statusCard = ui.section(c, "状态")
        val stateRow = ui.row("未开启", null)
        statusCard.addView(stateRow.view, ui.lp)
        val devices = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        statusCard.addView(devices, ui.lp)

        val net = ui.section(c, "网络")
        val name = ui.field(net, "网络名称", saved.networkName, "和其他设备一致")
        val secret = ui.field(net, "网络密码", saved.networkSecret, "和其他设备一致", ProxyUi.Kind.PASSWORD)
        val peers = ui.field(
            net, "节点地址", saved.peers, "udp://1.2.3.4:11010", ProxyUi.Kind.MULTI,
            "每行一个，先连上它再找到网络里的其他设备。支持 tcp、udp、ws、wss、quic、wg。",
        )

        val me = ui.section(c, "本机")
        val ipv4 = ui.field(me, "虚拟 IPv4 地址", saved.ipv4, "10.144.144.5/24", helper = "带前缀长度；和网络里其他设备同一网段。")
        val dhcp = ui.switchRow(me, "自动分配地址（DHCP）", "由网络分配一个空闲地址，重启后尽量保持不变。", saved.dhcp) { ipv4.visible = !it }
        // The switch goes above the address field.
        me.removeView(ipv4.view)
        me.addView(ipv4.view, ui.lp)
        ipv4.visible = !saved.dhcp
        val hostname = ui.field(me, "设备名", saved.hostname, EasyTierController.defaultHostname(), helper = "其他设备看到的名字，也可以用 设备名.et.net 访问。")
        val port = ui.field(
            me, "监听端口", saved.listenPort.toString(), EasyTierOptions.DEFAULT_PORT.toString(), ProxyUi.Kind.NUMBER,
            "其他设备可以直接连进来，直连更容易成功；0 表示不监听。端口被占用时自动不监听。",
        )

        val routeCard = ui.section(c, "路由")
        val routes = ui.field(
            routeCard, "额外网段", saved.routes, "192.168.1.0/24", ProxyUi.Kind.MULTI,
            "虚拟网的网段和其他设备分享的子网会自动走组网；这里只填还要走组网的网段，每行一个。",
        )

        val adv = ui.section(c, "高级")
        val latencyFirst = ui.switchRow(adv, "延迟优先", "中转时选延迟最低的路径，而不是跳数最少的。", saved.latencyFirst)
        val kcp = ui.switchRow(adv, "KCP 加速", "用 KCP 承载 TCP，丢包多的网络上更快，流量稍多。", saved.kcp)

        c.addView(ui.note(
            "只有浏览器能访问虚拟网，手机上其他 App 不受影响。访问方式：虚拟 IP，例如 10.144.144.29，或 设备名.et.net。" +
                "代理没开时也能用，其他网站照常直连。",
        ).apply { setPadding(ui.dp(28), ui.dp(16), ui.dp(28), 0) }, ui.lp)

        fun current(on: Boolean = enabled.isChecked) = EasyTierOptions(
            enabled = on,
            networkName = name.value,
            networkSecret = secret.raw,
            peers = peers.value,
            dhcp = dhcp.isChecked,
            ipv4 = ipv4.value,
            hostname = hostname.value,
            routes = routes.value,
            listenPort = port.value.toIntOrNull() ?: -1,
            latencyFirst = latencyFirst.isChecked,
            kcp = kcp.isChecked,
        )

        /** Shows the problem next to the field it belongs to; returns false when there is one. */
        fun check(o: EasyTierOptions): Boolean {
            val problem = o.validate() ?: return true
            banner.showBanner(problem)
            page.scrollToTop()
            when {
                problem.startsWith("网络名称") -> name.error(problem)
                problem.startsWith("至少") || problem.startsWith("节点地址") -> peers.error(problem)
                problem.startsWith("IPv4") -> ipv4.error(problem)
                problem.startsWith("网段") -> routes.error(problem)
                problem.startsWith("监听") -> port.error(problem)
            }
            return false
        }

        fun commit(o: EasyTierOptions) {
            banner.showBanner(null)
            if (o == saved) return
            settings.goxEasyTier = o.toJson()
            saved = o
            onSaved()
        }

        enabled = ui.switchRow(top, "启用组网", "让浏览器加入你的 EasyTier 虚拟网。", saved.enabled) { on ->
            val o = current(on)
            if (on && !check(o)) {
                enabled.isChecked = false
                return@switchRow
            }
            commit(o)
        }

        fun refreshStatus() {
            if (!open) return
            val o = saved
            val st = EasyTierController.status
            val (title, detail) = when {
                !o.enabled -> "未开启" to "打开上面的开关后连接 ${o.networkName.ifEmpty { "网络" }}"
                EasyTierController.lastError.isNotEmpty() -> "出错了" to EasyTierController.lastError
                !EasyTierController.isRunning -> "正在启动…" to null
                st == null || st.myIpv4.isEmpty() -> "正在连接…" to "连上节点后会分配地址"
                else -> "已连接" to "本机 ${st.myIpv4} · ${o.networkName}"
            }
            stateRow.title.text = title
            stateRow.title.setTextColor(
                when (title) {
                    "已连接" -> ui.success
                    "出错了" -> ui.error
                    else -> ui.onSurface
                },
            )
            stateRow.summary(detail)
            devices.removeAllViews()
            st?.peers?.filter { !it.isLocal }?.sortedBy { it.ipv4.split('.').map { p -> p.toIntOrNull() ?: 0 }.fold(0L) { a, b -> a * 256 + b } }?.forEach { p ->
                val label = EasyTierOptions.dnsLabel(p.hostname)
                val how = when {
                    p.isP2p -> "直连" + (p.tunnel.takeIf { it.isNotEmpty() }?.let { " $it" } ?: "")
                    p.cost.startsWith("relay", true) -> "中转"
                    else -> p.cost
                }
                val summary = listOfNotNull(
                    p.ipv4.ifEmpty { "无地址" },
                    how,
                    p.latency.takeIf { it.isNotEmpty() }?.let { "${it.substringBefore('.')} ms" },
                    p.loss.takeIf { it.isNotEmpty() && it != "0.0%" }?.let { "丢包 $it" },
                ).joinToString(" · ")
                ui.divider(devices)
                devices.addView(ui.row(p.hostname.ifEmpty { "(无名)" }, summary) { anchor ->
                    ui.menu(
                        anchor,
                        listOf(
                            if (p.ipv4.isEmpty()) null else "复制 IP（${p.ipv4}）" to { XraySettingsDialog.copy(context, p.ipv4, "ip") },
                            if (label.isEmpty()) null else "复制域名（$label.et.net）" to { XraySettingsDialog.copy(context, "$label.${EasyTierOptions.DNS_SUFFIX}", "host") },
                        ),
                    )
                }.view, ui.lp)
            }
        }

        fun poll() {
            if (!open) return
            pool.execute {
                runCatching { EasyTierController.refresh(app) }
                main.post { refreshStatus() }
            }
            main.postDelayed({ poll() }, 3_000)
        }

        page.onCloseRequest = close@{
            val o = current()
            if (o == saved) return@close true
            if (!o.enabled || check(o)) {
                commit(o)
                return@close true
            }
            MaterialAlertDialogBuilder(context)
                .setMessage("设置有误，没有保存：" + o.validate())
                .setNegativeButton("继续编辑", null)
                .setPositiveButton("放弃修改") { _, _ -> page.close() }
                .show()
            false
        }
        page.onClosed = { open = false }
        refreshStatus()
        page.show()
        poll()
        if (saved.networkName.isEmpty()) name.input.requestFocus()
    }
}
