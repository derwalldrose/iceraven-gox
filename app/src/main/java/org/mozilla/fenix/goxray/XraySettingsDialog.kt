/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.mozilla.fenix.ext.components
import java.util.concurrent.Executors

/**
 * The Xray page, laid out like v2rayNG: a node list (tap to use, ⋮ for edit/share/test/delete),
 * "+" to import or add, ⋮ for test-all / sort / routing / diagnostics, and a start/stop button
 * with the connection status at the bottom. Every change is saved and applied right away.
 */
object XraySettingsDialog {
    private val pool = Executors.newFixedThreadPool(3)
    private val main = Handler(Looper.getMainLooper())

    /** One-line summary for the settings entry. */
    fun summary(context: Context): String {
        val settings = context.components.settings
        val node = XrayController.selectedNode(settings) ?: return "未添加节点"
        val state = if (settings.goxXrayEnabled) "已开启" else "未开启"
        val error = XrayController.lastError.takeIf { settings.goxXrayEnabled && it.isNotEmpty() }
        return listOfNotNull("$state · ${XrayConfig.nameOf(node)}", error).joinToString("\n")
    }

    /** Applies the settings and shows the outcome as a toast. */
    fun applyWithToast(context: Context, onDone: () -> Unit = {}) {
        val app = context.applicationContext
        XrayController.apply(app) { error ->
            val settings = app.components.settings
            val text =
                when {
                    error != null -> error
                    XrayController.isActive(settings) -> "Xray 已开启：" + XrayConfig.nameOf(XrayController.selectedNode(settings)!!)
                    else -> "Xray 已关闭"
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
        return parts.joinToString(" · ") + "    " + node.host + ":" + node.port
    }

    @Suppress("LongMethod", "ComplexMethod")
    fun show(context: Context, onSaved: () -> Unit) {
        val settings = context.components.settings
        val app = context.applicationContext
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val bg = color(context, android.R.attr.colorBackground, Color.WHITE)
        val textPrimary = color(context, android.R.attr.textColorPrimary, Color.BLACK)
        val textSecondary = color(context, android.R.attr.textColorSecondary, Color.GRAY)
        val accent = color(context, android.R.attr.colorAccent, Color.rgb(0x75, 0x42, 0xE5))
        val green = Color.rgb(0x2E, 0x7D, 0x32)
        val red = Color.rgb(0xC6, 0x28, 0x28)

        val nodes = XrayController.nodes(settings).toMutableList()
        var selected = settings.goxXraySelected.coerceIn(0, maxOf(0, nodes.lastIndex))
        var subs = XrayController.subs(settings)
        // "" = all, MANUAL, or a subscription id.
        var tab = ""
        val tabs = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val tabScroll = android.widget.HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(tabs)
        }
        val latency = mutableMapOf<String, String>()
        var status = ""

        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val statusText = TextView(context).apply {
            textSize = 14f
            setTextColor(textPrimary)
            setPadding(dp(16), 0, dp(8), 0)
            gravity = Gravity.CENTER_VERTICAL
        }
        val toggle = TextView(context).apply {
            textSize = 20f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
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
            status = if (settings.goxXrayEnabled) "正在启动…" else ""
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
            val fresh = added.filter { it !in nodes }.distinct()
            nodes += fresh
            save()
            refresh()
            val msg = "已导入 ${fresh.size} 个节点" + if (failed.isNotEmpty()) "，${failed.size} 行无法识别：${failed.first()}" else ""
            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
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
                Toast.makeText(context, "没有可更新的订阅", Toast.LENGTH_SHORT).show()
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
                    Toast.makeText(context, (ok + failed.map { "失败：$it" }).joinToString("\n"), Toast.LENGTH_LONG).show()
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
                                Toast.makeText(context, "已删除 ${bad.size} 个不通的节点", Toast.LENGTH_SHORT).show()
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
                text.isBlank() -> Toast.makeText(context, "剪贴板是空的", Toast.LENGTH_SHORT).show()
                XrayProfiles.looksLikeSubscription(text) -> addSubscription(text)
                else -> addLinks(text)
            }
        }

        fun row(index: Int, link: String): View {
            val isSelected = index == selected
            val bar = View(context).apply { setBackgroundColor(if (isSelected) accent else Color.TRANSPARENT) }
            val name = TextView(context).apply {
                text = XrayConfig.nameOf(link)
                textSize = 16f
                setTextColor(textPrimary)
                if (isSelected) setTypeface(typeface, Typeface.BOLD)
                isSingleLine = true
            }
            val sub = TextView(context).apply {
                text = describe(link)
                textSize = 12f
                setTextColor(textSecondary)
                isSingleLine = true
            }
            val texts = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(4), dp(10))
                addView(name)
                addView(sub)
            }
            val delay = TextView(context).apply {
                val value = latency[link].orEmpty()
                text = value
                textSize = 13f
                setTextColor(if (value.endsWith(" ms")) green else if (value == "…") textSecondary else red)
                maxWidth = dp(110)
                maxLines = 2
                gravity = Gravity.END
            }
            val more = TextView(context).apply {
                text = "⋮"
                textSize = 22f
                setTextColor(textSecondary)
                setPadding(dp(12), dp(4), dp(12), dp(4))
                setOnClickListener { anchor ->
                    PopupMenu(context, anchor).apply {
                        menu.add(0, 1, 0, "编辑")
                        menu.add(0, 2, 0, "编辑链接")
                        menu.add(0, 3, 0, "复制链接")
                        menu.add(0, 4, 0, "测速")
                        menu.add(0, 5, 0, "删除")
                        setOnMenuItemClickListener { item ->
                            when (item.itemId) {
                                1 -> XrayNodeEditor.edit(context, link) { replace(index, it) }
                                2 -> XrayNodeEditor.editRaw(context, link) { replace(index, it) }
                                3 -> copy(context, link)
                                4 -> { testNode(link, index); refresh() }
                                5 -> MaterialAlertDialogBuilder(context)
                                    .setMessage("删除节点“${XrayConfig.nameOf(link)}”？")
                                    .setNegativeButton(android.R.string.cancel, null)
                                    .setPositiveButton("删除") { _, _ -> delete(index) }
                                    .show()
                            }
                            true
                        }
                    }.show()
                }
            }
            return LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(bar, LinearLayout.LayoutParams(dp(4), ViewGroup.LayoutParams.MATCH_PARENT))
                addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(delay)
                addView(more)
                isClickable = true
                setBackgroundResource(selectableBackground(context))
                setOnClickListener { select(index) }
                setOnLongClickListener { XrayNodeEditor.edit(context, link) { replace(index, it) }; true }
            }
        }

        refresh = {
            tabs.removeAllViews()
            val groups = buildList {
                add("" to "全部")
                if (subs.isNotEmpty() && nodes.any { XrayProfiles.groupOf(it, subs) == XrayProfiles.MANUAL }) add(XrayProfiles.MANUAL to "手动")
                subs.forEach { add(it.id to it.name) }
            }
            tabScroll.visibility = if (subs.isEmpty()) View.GONE else View.VISIBLE
            groups.forEach { (id, label) ->
                tabs.addView(TextView(context).apply {
                    text = label
                    textSize = 14f
                    setPadding(dp(14), dp(8), dp(14), dp(8))
                    setTextColor(if (id == tab) Color.WHITE else textPrimary)
                    background = GradientDrawable().apply {
                        cornerRadius = dp(16).toFloat()
                        setColor(if (id == tab) accent else Color.argb(0x18, 0x80, 0x80, 0x80))
                    }
                    setOnClickListener {
                        tab = id
                        refresh()
                    }
                    setOnLongClickListener {
                        subs.firstOrNull { it.id == id }?.let { updateSubs(listOf(it.id)) }
                        true
                    }
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    setMargins(dp(4), dp(4), dp(4), dp(4))
                })
            }
            list.removeAllViews()
            subs.firstOrNull { it.id == tab }?.let { sub ->
                list.addView(TextView(context).apply {
                    text = XrayProfilePages.summary(sub) + "\n长按上方标签更新这个订阅"
                    textSize = 12f
                    setTextColor(textSecondary)
                    setPadding(dp(16), dp(4), dp(16), dp(4))
                })
            }
            if (nodes.isEmpty()) {
                list.addView(TextView(context).apply {
                    text = "还没有节点。\n复制分享链接（vless/vmess/trojan/ss/hysteria2/socks/http/wireguard/masque）、WireGuard 配置文件或订阅内容，点右上角 ＋ →“从剪贴板导入”。"
                    setTextColor(textSecondary)
                    setPadding(dp(20), dp(24), dp(20), dp(24))
                })
            }
            visible().forEach { index ->
                val link = nodes[index]
                list.addView(row(index, link))
                list.addView(View(context).apply { setBackgroundColor(Color.argb(0x22, 0x80, 0x80, 0x80)) },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))
            }
            val on = settings.goxXrayEnabled
            statusText.text =
                when {
                    status.isNotEmpty() -> status
                    !on -> "未启动"
                    XrayController.lastError.isNotEmpty() -> "错误：" + XrayController.lastError
                    XrayController.isRunning -> "已连接，点击测试连接"
                    else -> "未运行"
                }
            toggle.text = if (on) "■" else "▶"
            toggle.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (on) accent else Color.GRAY)
            }
        }

        statusText.setOnClickListener {
            val link = XrayController.selectedNode(settings) ?: return@setOnClickListener
            if (!settings.goxXrayEnabled || !XrayController.isRunning) return@setOnClickListener
            status = "正在测试…"
            refresh()
            testNode(link, selected) { result: String ->
                status = if (result.endsWith(" ms")) "连接成功：延时 $result" else "连接失败：$result"
            }
        }
        toggle.setOnClickListener {
            if (!settings.goxXrayEnabled && nodes.isEmpty()) {
                Toast.makeText(context, "先添加一个节点", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            settings.goxXrayEnabled = !settings.goxXrayEnabled
            applyNow()
        }

        fun barButton(label: String, onClick: (View) -> Unit) = TextView(context).apply {
            text = label
            textSize = 22f
            setTextColor(textPrimary)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setBackgroundResource(selectableBackground(context))
            setOnClickListener(onClick)
        }
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            addView(barButton("←") { dialog.dismiss() })
            addView(TextView(context).apply {
                text = "Xray 代理"
                textSize = 20f
                setTextColor(textPrimary)
                setPadding(dp(8), 0, 0, 0)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(barButton("＋") { anchor ->
                PopupMenu(context, anchor).apply {
                    menu.add(0, 100, 0, "从剪贴板导入")
                    NodeLink.PROTOCOLS.values.forEachIndexed { i, label -> menu.add(0, 200 + i, 0, "手动添加 $label") }
                    menu.add(0, 300, 0, "手动添加（链接或 JSON）")
                    menu.add(0, 400, 0, "生成 WARP 节点（MASQUE）")
                    menu.add(0, 500, 0, "添加订阅")
                    menu.add(0, 600, 0, "添加策略组（自动选节点）")
                    menu.add(0, 700, 0, "添加链式代理")
                    setOnMenuItemClickListener { item ->
                        when (item.itemId) {
                            100 -> importClipboard()
                            300 -> XrayNodeEditor.editRaw(context, "") { addLinks(it) }
                            500 -> addSubscription()
                            600 -> XrayProfilePages.editGroup(context, null) { addLinks(it) }
                            700 -> XrayProfilePages.editChain(context, null) { addLinks(it) }
                            400 -> MaterialAlertDialogBuilder(context)
                                .setTitle("生成 WARP 节点")
                                .setMessage(
                                    "向 Cloudflare 注册一个免费 WARP 设备，用 MASQUE（HTTP/3）连接。" +
                                        "需要同意 Cloudflare 的服务条款（cloudflare.com/application/terms）。" +
                                        (if (XrayController.isRunning) "注册请求经当前节点发出。" else "注册请求直连发出，国内可能连不上；可以先开一个能用的节点。"),
                                )
                                .setNegativeButton(android.R.string.cancel, null)
                                .setPositiveButton("同意并生成") { _, _ ->
                                    status = "正在注册 WARP…"
                                    refresh()
                                    pool.execute {
                                        val result = runCatching {
                                            WarpRegistrar.registerMasque { m, u, h, b -> XrayController.fetch(m, u, h, b) }
                                        }
                                        main.post {
                                            status = ""
                                            result.fold(
                                                onSuccess = { addLinks(it) },
                                                onFailure = { Toast.makeText(context, "生成失败：" + (it.message ?: it.javaClass.simpleName), Toast.LENGTH_LONG).show() },
                                            )
                                            refresh()
                                        }
                                    }
                                }
                                .show()
                            else -> XrayNodeEditor.addProtocol(context, NodeLink.PROTOCOLS.keys.elementAt(item.itemId - 200)) { addLinks(it) }
                        }
                        true
                    }
                }.show()
            })
            addView(barButton("⋮") { anchor ->
                PopupMenu(context, anchor).apply {
                    menu.add(0, 1, 0, "测试全部节点延迟")
                    menu.add(0, 2, 0, "按延迟排序")
                    menu.add(0, 6, 0, "更新订阅")
                    menu.add(0, 7, 0, "订阅分组")
                    menu.add(0, 3, 0, "路由设置")
                    menu.add(0, 5, 0, "设置（分片、Mux、DNS、测速）")
                    menu.add(0, 4, 0, "诊断")
                    setOnMenuItemClickListener { item ->
                        when (item.itemId) {
                            1 -> testMany(visible().filter { !XrayProfiles.isComposite(nodes[it]) })
                            2 -> sortAt(visible())
                            6 -> updateSubs(
                                if (subs.any { it.id == tab }) listOf(tab) else subs.filter { it.enabled }.map { it.id },
                            )
                            7 -> XrayProfilePages.showSubscriptions(
                                context,
                                onUpdate = { updateSubs(listOf(it)) },
                                onAdd = { addSubscription() },
                                onChanged = {
                                    reload()
                                    refresh()
                                    if (settings.goxXrayEnabled) applyNow()
                                },
                            )
                            3 -> XrayRoutingPage.show(context) { if (settings.goxXrayEnabled) applyNow() }
                            4 -> showDiagnostics(context)
                            5 -> XrayCorePage.show(context) { if (settings.goxXrayEnabled) applyNow() }
                        }
                        true
                    }
                }.show()
            })
        }
        val bottomBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), dp(16), dp(12))
            addView(statusText, LinearLayout.LayoutParams(0, dp(48), 1f))
            addView(toggle, LinearLayout.LayoutParams(dp(56), dp(56)))
        }
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            addView(topBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(tabScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(ScrollView(context).apply { addView(list) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(bottomBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            setOnApplyWindowInsetsListener { v, insets ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                } else {
                    @Suppress("DEPRECATION")
                    v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
                }
                insets
            }
        }
        refresh()
        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(bg))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        dialog.setOnDismissListener { onSaved() }
        dialog.show()
    }

    internal fun color(context: Context, attr: Int, fallback: Int): Int {
        val value = TypedValue()
        if (!context.theme.resolveAttribute(attr, value, true)) return fallback
        return if (value.resourceId != 0) {
            runCatching { context.getColorStateList(value.resourceId).defaultColor }.getOrDefault(fallback)
        } else {
            value.data
        }
    }

    internal fun selectableBackground(context: Context): Int {
        val value = TypedValue()
        context.theme.resolveAttribute(android.R.attr.selectableItemBackground, value, true)
        return value.resourceId
    }

    /** Valid links from pasted text: one per line, or a base64 subscription body. */
    fun parseImport(text: String): Pair<List<String>, List<String>> = XrayProfiles.parseImport(text)

    private fun copy(context: Context, text: String) {
        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText("Xray node", text))
        Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
    }

    private fun showDiagnostics(context: Context) {
        val text = TextView(context).apply {
            text = "正在检测…"
            setTextIsSelectable(true)
            val pad = (20 * context.resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            textSize = 12f
        }
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle("Xray 诊断")
            .setView(ScrollView(context).apply { addView(text) })
            .setPositiveButton("复制") { _, _ -> copy(context, text.text.toString()) }
            .setNegativeButton("关闭", null)
            .show()
        val app = context.applicationContext
        pool.execute {
            val result = runCatching { XrayController.diagnose(app) }.getOrElse { "诊断出错：" + it.message }
            main.post { if (dialog.isShowing) text.text = result }
        }
    }
}
