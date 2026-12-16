/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.graphics.ColorUtils
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import mozilla.components.ui.icons.R as iconsR
import org.mozilla.fenix.ext.components
import java.util.concurrent.Executors

/**
 * The "代理设置" page, laid out like v2rayNG: node cards (tap to use, ⋮ for edit/share/test/delete),
 * "+" to import or add, ⋮ for test-all / sort / subscriptions / routing / settings / diagnostics,
 * the EasyTier card on top and a status bar with the start/stop button at the bottom. Every change
 * is saved and applied right away.
 */
object XraySettingsDialog {
    private val pool = Executors.newFixedThreadPool(3)
    private val main = Handler(Looper.getMainLooper())

    /** One-line summary for the settings entry. */
    fun summary(context: Context): String {
        val settings = context.components.settings
        val et = if (EasyTierController.isEnabled(settings)) "组网已开启" else null
        val node = XrayController.selectedNode(settings)
        val proxy = when {
            node == null -> "未添加节点"
            settings.goxXrayEnabled -> "已开启 · " + XrayConfig.nameOf(node)
            else -> "未开启"
        }
        val error = XrayController.lastError.takeIf { settings.goxXrayEnabled && it.isNotEmpty() }
        return listOfNotNull(listOfNotNull(proxy, et).joinToString(" · "), error).joinToString("\n")
    }

    /** Applies the settings and shows the outcome as a toast. */
    fun applyWithToast(context: Context, onDone: () -> Unit = {}) {
        val app = context.applicationContext
        XrayController.apply(app) { error ->
            val settings = app.components.settings
            val text =
                when {
                    error != null -> error
                    XrayController.isActive(settings) -> "代理已开启：" + XrayConfig.nameOf(XrayController.selectedNode(settings)!!)
                    else -> "代理已关闭"
                }
            Toast.makeText(app, text, if (error != null) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
            onDone()
        }
    }

    /** "VLESS · xhttp · tls" for the second line of a node row. */
    fun describe(link: String): String {
        if (link.startsWith(XrayProfiles.GROUP_SCHEME, true)) {
            val g = XrayProfiles.parseGroup(link)
            return "策略组 · " + (XrayProfiles.STRATEGIES[g.strategy] ?: g.strategy).substringBefore('（') +
                (if (g.filter.isNotEmpty()) " · 过滤 ${g.filter}" else "")
        }
        if (link.startsWith(XrayProfiles.CHAIN_SCHEME, true)) return "链式代理 · " + XrayProfiles.parseChain(link).hops.joinToString(" → ")
        val node = runCatching { NodeLink.fromLink(link) }.getOrNull() ?: return "JSON"
        val parts = mutableListOf(NodeLink.PROTOCOLS[node.scheme] ?: node.scheme)
        if (node.scheme in setOf("vless", "vmess", "trojan")) {
            parts += node["type"].ifBlank { "tcp" }
            val security = node["security"].ifBlank { if (node.scheme == "trojan") "tls" else "" }
            if (security.isNotBlank() && security != "none") parts += security
        }
        return parts.joinToString(" · ") + "  ·  " + node.host + ":" + node.port
    }

    @Suppress("LongMethod", "ComplexMethod")
    fun show(context: Context, onSaved: () -> Unit) {
        val settings = context.components.settings
        val app = context.applicationContext
        val ui = ProxyUi(context)
        fun dp(v: Int) = ui.dp(v)

        val nodes = XrayController.nodes(settings).toMutableList()
        var selected = settings.goxXraySelected.coerceIn(0, maxOf(0, nodes.lastIndex))
        var subs = XrayController.subs(settings)
        // "" = all, MANUAL, or a subscription id.
        var tab = ""
        val latency = mutableMapOf<String, String>()
        var status = ""
        var open = true

        val page = ui.Page("代理设置", scroll = false)
        val (tabScroll, tabs) = ui.chipRow()
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(16))
        }
        val listScroll = ScrollView(context).apply {
            isFillViewport = true
            addView(list)
        }
        page.body.addView(
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(tabScroll, ui.lp)
                addView(listScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            },
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )

        // Bottom status bar: state dot, title and detail; the round start/stop button on the right.
        val dot = View(context)
        val statusTitle = ui.text("", 15f, bold = true).apply { isSingleLine = true }
        val statusDetail = ui.text("", 12.5f, ui.onSurfaceVariant).apply { maxLines = 3 }
        val statusArea = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = ui.ripple(null, 16)
            addView(dot, LinearLayout.LayoutParams(dp(10), dp(10)).apply { marginEnd = dp(12) })
            addView(
                LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(statusTitle)
                    addView(statusDetail)
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
        }
        val playIcon = ProxyUi.PlayStopDrawable(ui.onPrimary, settings.goxXrayEnabled)
        val toggle = ImageView(context).apply {
            setImageDrawable(playIcon)
            elevation = dp(3).toFloat()
            contentDescription = "启动或停止代理"
        }
        page.footer.apply {
            visibility = View.VISIBLE
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(ui.container)
                val r = dp(24).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            setPadding(dp(8), dp(10), dp(16), dp(10))
            addView(statusArea, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(toggle, LinearLayout.LayoutParams(dp(56), dp(56)).apply { marginStart = dp(8) })
        }

        fun save() {
            settings.goxXrayNodes = nodes.joinToString("\n")
            settings.goxXraySelected = selected
        }

        fun saveSubs() {
            settings.goxXraySubs = XrayProfiles.saveSubs(subs)
        }

        /** Re-reads nodes and subscriptions after a subscription update or deletion. */
        fun reload() {
            nodes.clear()
            nodes += XrayController.nodes(settings)
            selected = settings.goxXraySelected.coerceIn(0, maxOf(0, nodes.lastIndex))
            subs = XrayController.subs(settings)
            if (tab != "" && tab != XrayProfiles.MANUAL && subs.none { it.id == tab }) tab = ""
        }

        fun visible(): List<Int> = nodes.indices.filter { tab == "" || XrayProfiles.groupOf(nodes[it], subs) == tab }

        lateinit var refresh: () -> Unit

        fun applyNow() {
            status = if (settings.goxXrayEnabled || EasyTierController.isEnabled(settings)) "正在启动…" else ""
            refresh()
            XrayController.apply(app) { error ->
                status = if (error != null) "启动失败：$error" else ""
                refresh()
                onSaved()
            }
        }

        fun testNode(link: String, index: Int, executor: java.util.concurrent.Executor = pool, onDone: (String) -> Unit = {}) {
            latency[link] = "…"
            executor.execute {
                val result = XrayController.realDelay(app, link, index)
                main.post {
                    latency[link] = result
                    onDone(result)
                    refresh()
                }
            }
        }

        fun select(index: Int) {
            if (index == selected) return
            selected = index
            save()
            if (settings.goxXrayEnabled) applyNow() else refresh()
        }

        fun replace(index: Int, edited: String) {
            val old = nodes[index]
            nodes[index] = edited
            latency.remove(old)
            subs.firstOrNull { old in it.links }?.let { sub ->
                sub.links = sub.links.map { if (it == old) edited else it }
                saveSubs()
            }
            save()
            if (settings.goxXrayEnabled && index == selected) applyNow() else refresh()
        }

        fun delete(index: Int) {
            val wasSelected = index == selected
            val removed = nodes.removeAt(index)
            subs.firstOrNull { removed in it.links }?.let { sub ->
                sub.links = sub.links - removed
                saveSubs()
            }
            if (index < selected || selected > nodes.lastIndex) selected = maxOf(0, selected - 1)
            if (nodes.isEmpty()) settings.goxXrayEnabled = false
            save()
            if (wasSelected && settings.goxXrayEnabled || nodes.isEmpty()) applyNow() else refresh()
        }

        fun addLinks(text: String) {
            val (added, failed) = parseImport(text)
            // The same node may be added again; a taken name gets " 2", " 3" so each stays distinct.
            val fresh = XrayProfiles.uniqueNames(nodes, added)
            val renamed = fresh.zip(added).count { (a, b) -> a != b }
            nodes += fresh
            save()
            refresh()
            val msg = "已导入 ${fresh.size} 个节点" +
                (if (renamed > 0) "（$renamed 个重名，已在名字后加编号）" else "") +
                if (failed.isNotEmpty()) "，${failed.size} 行无法识别：${failed.first()}" else ""
            ui.toast(msg, long = failed.isNotEmpty() || renamed > 0)
        }

        /** Tests [indices] with the configured concurrency, then runs [onAllDone] on the main thread. */
        fun testMany(indices: List<Int>, onAllDone: () -> Unit = {}) {
            if (indices.isEmpty()) return onAllDone()
            val executor = Executors.newFixedThreadPool(XrayController.core(settings).testConcurrency)
            val left = java.util.concurrent.atomic.AtomicInteger(indices.size)
            indices.forEach { i ->
                testNode(nodes[i], i, executor) { if (left.decrementAndGet() == 0) onAllDone() }
            }
            executor.shutdown()
            refresh()
        }

        fun ms(link: String): Int = latency[link]?.removeSuffix(" ms")?.toIntOrNull() ?: Int.MAX_VALUE

        /** Sorts the nodes at [indices] by latency, in their own positions; the selection follows its node. */
        fun sortAt(indices: List<Int>) {
            val current = nodes.getOrNull(selected)
            val sorted = indices.map { nodes[it] }.sortedBy { ms(it) }
            indices.forEachIndexed { k, i -> nodes[i] = sorted[k] }
            selected = current?.let { nodes.indexOf(it) }?.coerceAtLeast(0) ?: 0
            save()
            refresh()
        }

        fun updateSubs(ids: List<String>) {
            if (ids.isEmpty()) {
                ui.toast("没有可更新的订阅")
                return
            }
            status = "正在更新订阅…"
            refresh()
            pool.execute {
                val results = ids.map { id -> runCatching { XrayController.updateSubscription(app, id) } }
                main.post {
                    reload()
                    status = ""
                    val ok = results.mapNotNull { it.getOrNull() }
                    val failed = results.mapNotNull { it.exceptionOrNull()?.message }
                    ui.toast((ok + failed.map { "失败：$it" }).joinToString("\n"), long = true)
                    refresh()
                    val core = XrayController.core(settings)
                    if (!core.autoTestAfterUpdate) return@post
                    val links = subs.filter { it.id in ids }.flatMap { it.links }.toSet()
                    val indices = nodes.indices.filter { nodes[it] in links }
                    status = "正在测试 ${indices.size} 个节点…"
                    testMany(indices) {
                        status = ""
                        if (core.autoRemoveInvalidAfterTest) {
                            val bad = indices.map { nodes[it] }.filter { ms(it) == Int.MAX_VALUE && it != nodes.getOrNull(selected) }.toSet()
                            if (bad.isNotEmpty()) {
                                val current = nodes.getOrNull(selected)
                                nodes.removeAll(bad)
                                subs.forEach { s -> s.links = s.links.filter { it !in bad } }
                                selected = current?.let { nodes.indexOf(it) }?.coerceAtLeast(0) ?: 0
                                save()
                                saveSubs()
                                ui.toast("已删除 ${bad.size} 个不通的节点")
                            }
                        }
                        if (core.autoSortAfterTest) sortAt(nodes.indices.filter { nodes[it] in links }) else refresh()
                    }
                }
            }
        }

        fun addSubscription(url: String = "") {
            XrayProfilePages.editSubscription(context, null, url) { sub ->
                subs = XrayController.subs(settings).also { it += sub }
                saveSubs()
                tab = sub.id
                updateSubs(listOf(sub.id))
            }
        }

        fun importClipboard() {
            val clip = (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
            val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty().trim()
            when {
                text.isBlank() -> ui.toast("剪贴板是空的")
                XrayProfiles.looksLikeSubscription(text) -> addSubscription(text)
                else -> addLinks(text)
            }
        }

        fun generateWarp() {
            ui.confirm(
                "向 Cloudflare 注册一个免费 WARP 设备，用 MASQUE（HTTP/3）连接。" +
                    "需要同意 Cloudflare 的服务条款（cloudflare.com/application/terms）。" +
                    (if (XrayController.isRunning) "注册请求经当前节点发出。" else "注册请求直连发出，国内可能连不上；可以先开一个能用的节点。"),
                "同意并生成",
                title = "生成 WARP 节点",
            ) {
                status = "正在注册 WARP…"
                refresh()
                pool.execute {
                    val result = runCatching { WarpRegistrar.registerMasque { m, u, h, b -> XrayController.fetch(m, u, h, b) } }
                    main.post {
                        status = ""
                        result.fold(
                            onSuccess = { addLinks(it) },
                            onFailure = { ui.toast("生成失败：" + (it.message ?: it.javaClass.simpleName), long = true) },
                        )
                        refresh()
                    }
                }
            }
        }

        fun showSubscriptionList() {
            XrayProfilePages.showSubscriptions(
                context,
                onUpdate = { updateSubs(listOf(it)) },
                onAdd = { addSubscription() },
                onChanged = {
                    reload()
                    refresh()
                    if (settings.goxXrayEnabled) applyNow()
                },
            )
        }

        fun nodeCard(index: Int, link: String): View {
            val isSelected = index == selected
            val composite = XrayProfiles.isComposite(link)
            val fg = if (isSelected) ui.onPrimaryContainer else ui.onSurface
            val radio = View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    if (isSelected) setColor(ui.primary) else setStroke(dp(2), ui.outlineVariant)
                }
            }
            val texts = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(ui.text(XrayConfig.nameOf(link), 15.5f, fg, bold = isSelected).apply { isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.END })
                addView(ui.text(describe(link), 12.5f, if (isSelected) ColorUtils.setAlphaComponent(fg, 0xB0) else ui.onSurfaceVariant).apply {
                    isSingleLine = true
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setPadding(0, dp(2), 0, 0)
                })
            }
            val value = latency[link].orEmpty()
            val delay = when {
                value.isEmpty() -> null
                value == "…" -> ui.pill("测速中", ui.onSurfaceVariant)
                value.endsWith(" ms") -> ui.pill(value, ui.success)
                else -> ui.pill(value.take(14), ui.error)
            }
            val more = ui.iconButton(iconsR.drawable.mozac_ic_ellipsis_vertical_24, "更多", if (isSelected) fg else ui.onSurfaceVariant) { anchor ->
                ui.menu(
                    anchor,
                    listOf(
                        "编辑" to { XrayNodeEditor.edit(context, link) { replace(index, it) } },
                        if (composite) null else "编辑链接" to { XrayNodeEditor.editRaw(context, link) { replace(index, it) } },
                        "复制链接" to { copy(context, link) },
                        if (composite) null else "测速" to { testNode(link, index); refresh() },
                        "删除" to {
                            ui.confirm("删除节点“${XrayConfig.nameOf(link)}”？", "删除") { delete(index) }
                        },
                    ),
                )
            }
            return LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(64)
                setPadding(dp(16), dp(8), dp(4), dp(8))
                background = ui.ripple(ui.rounded(if (isSelected) ui.primaryContainer else ui.containerLow, 18), 18)
                addView(radio, LinearLayout.LayoutParams(dp(12), dp(12)).apply { marginEnd = dp(14) })
                addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                delay?.let { addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) }) }
                addView(more)
                setOnClickListener { select(index) }
                setOnLongClickListener { XrayNodeEditor.edit(context, link) { replace(index, it) }; true }
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    setMargins(dp(16), dp(4), dp(16), dp(4))
                }
            }
        }

        val etRow = ui.row("组网（EasyTier）", "", ImageView(context).apply {
            setImageResource(iconsR.drawable.mozac_ic_chevron_right_24)
            imageTintList = android.content.res.ColorStateList.valueOf(ui.onSurfaceVariant)
        })
        val etCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = ui.ripple(ui.rounded(ui.containerLow, 18), 18)
            addView(etRow.view, ui.lp)
            setOnClickListener { EasyTierPage.show(context) { if (open) applyNow() } }
        }

        val svcRow = ui.row("后台与 VPN", "", ImageView(context).apply {
            setImageResource(iconsR.drawable.mozac_ic_chevron_right_24)
            imageTintList = android.content.res.ColorStateList.valueOf(ui.onSurfaceVariant)
        })
        val svcCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = ui.ripple(ui.rounded(ui.containerLow, 18), 18)
            addView(svcRow.view, ui.lp)
            setOnClickListener { ProxyServicePage.show(context) { if (open) refresh() } }
        }

        fun svcSummary(): Pair<String, Int> {
            val o = XrayController.serviceOptions(settings)
            val parts = mutableListOf<String>()
            if (o.vpn) {
                parts += when {
                    ProxyService.tun != null -> "VPN 已开启 · " + ProxyServiceOptions.APP_MODES.first { it.first == o.appMode }.second
                    XrayController.wantedLink(settings) == null -> "VPN 等代理启动"
                    else -> "VPN 正在启动…"
                }
            }
            if (o.keepAlive) parts += "后台保持"
            if (ProxyService.lastError.isNotEmpty()) return ProxyService.lastError to ui.error
            if (!o.vpn && ProxyService.revoked) parts += "VPN 已被其他 App 接管，已自动关闭"
            return (parts.joinToString(" · ").ifEmpty { "未开启 · 让其他 App 也走代理，或让浏览器在后台不被关掉" }) to
                (if (ProxyService.tun != null) ui.success else if (!o.vpn && ProxyService.revoked) ui.warning else ui.onSurfaceVariant)
        }

        fun etSummary(): Pair<String, Int> {
            val o = EasyTierController.options(settings)
            val st = EasyTierController.status
            return when {
                !o.enabled -> (if (o.networkName.isEmpty()) "未设置 · 让浏览器访问你的 EasyTier 虚拟网" else "未开启 · ${o.networkName}") to ui.onSurfaceVariant
                EasyTierController.lastError.isNotEmpty() -> "错误：" + EasyTierController.lastError to ui.error
                !EasyTierController.isRunning -> "正在启动…" to ui.onSurfaceVariant
                st == null || st.myIpv4.isEmpty() -> "正在连接 ${o.networkName}…" to ui.warning
                else -> "已连接 · 本机 ${st.myIpv4.substringBefore('/')} · ${st.peers.count { !it.isLocal }} 台设备" to ui.success
            }
        }

        refresh = refresh@{
            if (!open) return@refresh
            tabs.removeAllViews()
            val groups = buildList {
                add("" to "全部")
                if (subs.isNotEmpty() && nodes.any { XrayProfiles.groupOf(it, subs) == XrayProfiles.MANUAL }) add(XrayProfiles.MANUAL to "手动")
                subs.forEach { add(it.id to it.name) }
            }
            tabScroll.visibility = if (subs.isEmpty()) View.GONE else View.VISIBLE
            groups.forEach { (id, label) ->
                ui.addChip(
                    tabs,
                    ui.chip(label, id == tab, onClick = {
                        tab = id
                        refresh()
                    }, onLongClick = subs.firstOrNull { it.id == id }?.let { s -> { updateSubs(listOf(s.id)) } }),
                )
            }
            list.removeAllViews()
            val (etText, etColor) = etSummary()
            etRow.summary(etText)
            etRow.summary.setTextColor(etColor)
            list.addView(etCard, ui.lp.apply { setMargins(dp(16), dp(4), dp(16), dp(8)) })
            val (svcText, svcColor) = svcSummary()
            svcRow.summary(svcText)
            svcRow.summary.setTextColor(svcColor)
            list.addView(svcCard, ui.lp.apply { setMargins(dp(16), 0, dp(16), dp(8)) })

            subs.firstOrNull { it.id == tab }?.let { sub ->
                list.addView(
                    LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(28), dp(4), dp(16), dp(4))
                        addView(ui.text(XrayProfilePages.summary(sub), 12.5f, ui.onSurfaceVariant), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                        addView(ui.textButton("更新") { updateSubs(listOf(sub.id)) })
                    },
                    ui.lp,
                )
            }
            if (nodes.isEmpty()) {
                list.addView(
                    LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.CENTER_HORIZONTAL
                        setPadding(dp(24), dp(32), dp(24), dp(24))
                        addView(ui.text("还没有节点", 18f, bold = true))
                        addView(ui.text(
                            "复制分享链接（vless、vmess、trojan、ss、hysteria2、socks、http、wireguard、masque）、WireGuard 配置或订阅地址，然后点下面的按钮。",
                            13.5f, ui.onSurfaceVariant,
                        ).apply {
                            gravity = Gravity.CENTER
                            setPadding(0, dp(8), 0, dp(16))
                        })
                        addView(ui.textButton("从剪贴板导入", filled = true) { importClipboard() })
                        addView(ui.textButton("手动添加") { XrayNodeEditor.add(context) { addLinks(it) } })
                    },
                    ui.lp,
                )
            }
            visible().forEach { index -> list.addView(nodeCard(index, nodes[index])) }

            val on = settings.goxXrayEnabled
            val etOn = EasyTierController.isEnabled(settings)
            val link = XrayController.wantedLink(settings)
            val error = XrayController.lastError.takeIf { link != null && it.isNotEmpty() }
            val (title, detail, color) =
                when {
                    status.isNotEmpty() -> Triple(status, "", ui.warning)
                    error != null -> Triple("出错了", error + "\n点这里查看诊断", ui.error)
                    !on -> Triple("未启动", if (etOn) "组网照常工作，其他网站直连" else "点右边的按钮启动", ui.outlineVariant)
                    !XrayController.isRunning -> Triple("未运行", "", ui.error)
                    else -> Triple(
                        "已连接",
                        XrayController.selectedNode(settings)?.let { n ->
                            XrayConfig.nameOf(n) + "\n" + XrayController.lastCheckFor(link).ifEmpty { "点这里测试连接、查看出口 IP" }
                        } ?: "",
                        ui.success,
                    )
                }
            statusTitle.text = title
            statusDetail.text = detail
            statusDetail.visibility = if (detail.isEmpty()) View.GONE else View.VISIBLE
            dot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
            }
            playIcon.playing = on
            playIcon.invalidateSelf()
            toggle.background = ui.ripple(GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(if (on) ui.primary else ColorUtils.blendARGB(ui.primary, ui.surface, 0.15f))
            }, 18)
        }

        statusArea.setOnClickListener {
            if (XrayController.lastError.isNotEmpty() && XrayController.wantedLink(settings) != null) return@setOnClickListener showDiagnostics(context)
            if (!settings.goxXrayEnabled || !XrayController.isRunning) return@setOnClickListener
            status = "正在测试连接和出口 IP…"
            refresh()
            pool.execute {
                val result = runCatching { XrayController.checkCurrent(app) }
                main.post {
                    status = ""
                    result.exceptionOrNull()?.let { ui.toast("连接失败：" + (it.message ?: it.javaClass.simpleName), long = true) }
                    refresh()
                }
            }
        }
        statusArea.setOnLongClickListener { showDiagnostics(context); true }
        toggle.setOnClickListener {
            if (!settings.goxXrayEnabled && nodes.isEmpty()) {
                ui.toast("先添加一个节点")
                return@setOnClickListener
            }
            settings.goxXrayEnabled = !settings.goxXrayEnabled
            applyNow()
        }

        page.action(iconsR.drawable.mozac_ic_plus_24, "添加") { anchor ->
            ui.menu(
                anchor,
                listOf(
                    "从剪贴板导入" to { importClipboard() },
                    "手动添加节点" to { XrayNodeEditor.add(context) { addLinks(it) } },
                    "添加订阅" to { addSubscription() },
                    "添加策略组（自动选节点）" to { XrayProfilePages.editGroup(context, null) { addLinks(it) } },
                    "添加链式代理" to { XrayProfilePages.editChain(context, null) { addLinks(it) } },
                    "生成 WARP 节点（MASQUE）" to { generateWarp() },
                ),
            )
        }
        page.action(iconsR.drawable.mozac_ic_ellipsis_vertical_24, "更多") { anchor ->
            ui.menu(
                anchor,
                listOf(
                    "测试全部节点延迟" to { testMany(visible().filter { !XrayProfiles.isComposite(nodes[it]) }) },
                    "按延迟排序" to { sortAt(visible()) },
                    "更新订阅" to { updateSubs(if (subs.any { it.id == tab }) listOf(tab) else subs.filter { it.enabled }.map { it.id }) },
                    "订阅管理" to { showSubscriptionList() },
                    "路由设置" to { XrayRoutingPage.show(context) { if (XrayController.wantedLink(settings) != null) applyNow() } },
                    "组网（EasyTier）" to { EasyTierPage.show(context) { if (open) applyNow() } },
                    "后台与 VPN" to { ProxyServicePage.show(context) { if (open) refresh() } },
                    "高级设置（分片、Mux、DNS、测速）" to { XrayCorePage.show(context) { if (XrayController.wantedLink(settings) != null) applyNow() } },
                    "诊断" to { showDiagnostics(context) },
                ),
            )
        }

        // While the page is open, keep the EasyTier status fresh.
        fun poll() {
            if (!open) return
            if (EasyTierController.isEnabled(settings)) {
                pool.execute {
                    runCatching { EasyTierController.refresh(app) }
                    main.post { refresh() }
                }
            } else if (svcSummary().first != svcRow.summary.text.toString()) {
                // VPN came up, failed, or was closed from the notification.
                refresh()
            }
            main.postDelayed({ poll() }, 4_000)
        }
        page.onClosed = {
            open = false
            onSaved()
        }
        refresh()
        page.show()
        poll()
    }

    /** Valid links from pasted text: one per line, or a base64 subscription body. */
    fun parseImport(text: String): Pair<List<String>, List<String>> = XrayProfiles.parseImport(text)

    internal fun copy(context: Context, text: String, label: String = "proxy node") {
        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
    }

    private fun showDiagnostics(context: Context) {
        val text = TextView(context).apply {
            text = "正在检测…"
            setTextIsSelectable(true)
            val pad = (20 * context.resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            textSize = 12f
            typeface = android.graphics.Typeface.MONOSPACE
        }
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle("诊断")
            .setView(ScrollView(context).apply { addView(text) })
            .setPositiveButton("复制") { _, _ -> copy(context, text.text.toString(), "diagnostics") }
            .setNegativeButton("关闭", null)
            .show()
        val app = context.applicationContext
        pool.execute {
            val result = runCatching { XrayController.diagnose(app) }.getOrElse { "诊断出错：" + it.message }
            main.post { if (dialog.isShowing) text.text = result }
        }
    }
}
