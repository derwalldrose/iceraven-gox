/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.DialogInterface
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.RadioButton
import android.widget.RadioGroup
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

        fun testNode(link: String, index: Int, onDone: (String) -> Unit = {}) {
            latency[link] = "…"
            pool.execute {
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
            save()
            if (settings.goxXrayEnabled && index == selected) applyNow() else refresh()
        }

        fun delete(index: Int) {
            val wasSelected = index == selected
            nodes.removeAt(index)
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

        fun importClipboard() {
            val clip = (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
            val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
            if (text.isBlank()) Toast.makeText(context, "剪贴板是空的", Toast.LENGTH_SHORT).show() else addLinks(text)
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
            list.removeAllViews()
            if (nodes.isEmpty()) {
                list.addView(TextView(context).apply {
                    text = "还没有节点。\n复制分享链接（vless/vmess/trojan/ss/hysteria2/socks）或订阅内容，点右上角 ＋ →“从剪贴板导入”。"
                    setTextColor(textSecondary)
                    setPadding(dp(20), dp(24), dp(20), dp(24))
                })
            }
            nodes.forEachIndexed { index, link ->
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
            testNode(link, selected) { result ->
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
                    setOnMenuItemClickListener { item ->
                        when (item.itemId) {
                            100 -> importClipboard()
                            300 -> XrayNodeEditor.editRaw(context, "") { addLinks(it) }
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
                    menu.add(0, 3, 0, "分流设置")
                    menu.add(0, 4, 0, "诊断")
                    setOnMenuItemClickListener { item ->
                        when (item.itemId) {
                            1 -> { nodes.forEachIndexed { i, link -> testNode(link, i) }; refresh() }
                            2 -> {
                                val current = nodes.getOrNull(selected)
                                nodes.sortBy { link -> latency[link]?.removeSuffix(" ms")?.toIntOrNull() ?: Int.MAX_VALUE }
                                selected = current?.let { nodes.indexOf(it) }?.coerceAtLeast(0) ?: 0
                                save()
                                refresh()
                            }
                            3 -> showRouting(context) { if (settings.goxXrayEnabled) applyNow() }
                            4 -> showDiagnostics(context)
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

    /** Routing options: mode, DoH, always-direct / always-proxy sites, TCP bridge. */
    private fun showRouting(context: Context, onSaved: () -> Unit) {
        val settings = context.components.settings
        val pad = (20 * context.resources.displayMetrics.density).toInt()
        val bypass = RadioButton(context).apply {
            id = View.generateViewId()
            text = "国内网站直连（推荐）"
        }
        val global = RadioButton(context).apply {
            id = View.generateViewId()
            text = "全部走代理"
        }
        val mode = RadioGroup(context).apply {
            addView(bypass)
            addView(global)
            check(if (settings.goxXrayMode == "global") global.id else bypass.id)
        }
        fun field(hint: String, value: String, multi: Boolean = false) = EditText(context).apply {
            this.hint = hint
            setText(value)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or
                (if (multi) InputType.TYPE_TEXT_FLAG_MULTI_LINE else 0)
            if (!multi) isSingleLine = true
        }
        val doh = field("DoH，留空用 ${XrayConfig.DEFAULT_DOH}（走节点）", settings.goxXrayDoh)
        val direct = field("总是直连的网站，逗号分隔", settings.goxXrayDirectSites, multi = true)
        val proxy = field("总是走代理的网站，逗号分隔", settings.goxXrayProxySites, multi = true)
        val tcpBridge = CheckBox(context).apply {
            text = "兼容模式：浏览器经本机端口连 Xray（socket 文件不通时再开；开启期间本机其他应用也能用这个端口）"
            isChecked = settings.goxXrayTcpBridge
        }
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            listOf(mode, doh, direct, proxy, tcpBridge).forEach { addView(it, lp) }
        }
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle("分流设置")
            .setView(ScrollView(context).apply { addView(layout) })
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("保存", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val dohText = doh.text.toString().trim()
                if (dohText.isNotEmpty() && !dohText.startsWith("https://") && !dohText.startsWith("https+local://")) {
                    doh.error = "需要 https:// 或 https+local:// 开头"
                    return@setOnClickListener
                }
                settings.goxXrayMode = if (mode.checkedRadioButtonId == global.id) "global" else "bypass_cn"
                settings.goxXrayDoh = dohText
                settings.goxXrayDirectSites = XrayController.sites(direct.text.toString()).joinToString(", ")
                settings.goxXrayProxySites = XrayController.sites(proxy.text.toString()).joinToString(", ")
                settings.goxXrayTcpBridge = tcpBridge.isChecked
                dialog.dismiss()
                onSaved()
            }
        }
        dialog.show()
    }

    private fun color(context: Context, attr: Int, fallback: Int): Int {
        val value = TypedValue()
        if (!context.theme.resolveAttribute(attr, value, true)) return fallback
        return if (value.resourceId != 0) {
            runCatching { context.getColorStateList(value.resourceId).defaultColor }.getOrDefault(fallback)
        } else {
            value.data
        }
    }

    private fun selectableBackground(context: Context): Int {
        val value = TypedValue()
        context.theme.resolveAttribute(android.R.attr.selectableItemBackground, value, true)
        return value.resourceId
    }

    /** Valid links from pasted text: one per line, or a base64 subscription body. */
    fun parseImport(text: String): Pair<List<String>, List<String>> {
        var body = text.trim()
        if (!body.contains("://") && !body.startsWith("{")) {
            body = runCatching { XrayConfig.decodeBase64(body) }.getOrDefault(body)
        }
        val lines = if (body.startsWith("{")) listOf(body.replace("\n", " ")) else body.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val ok = mutableListOf<String>()
        val failed = mutableListOf<String>()
        for (line in lines) {
            runCatching { XrayConfig.outbound(line) }.fold(
                onSuccess = { ok += line },
                onFailure = { failed += (it.message ?: line.take(30)) },
            )
        }
        return ok to failed
    }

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
