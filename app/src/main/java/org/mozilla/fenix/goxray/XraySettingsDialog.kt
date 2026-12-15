/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.DialogInterface
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.mozilla.fenix.ext.components
import java.util.concurrent.Executors

/** Settings dialog for the built-in Xray: switch, nodes (import, edit, delete, latency), routing. */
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

    @Suppress("LongMethod")
    fun show(context: Context, onSaved: () -> Unit) {
        val settings = context.components.settings
        val density = context.resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val nodes = XrayController.nodes(settings).toMutableList()
        var selected = settings.goxXraySelected.coerceIn(0, maxOf(0, nodes.lastIndex))
        val latency = mutableMapOf<String, String>()

        val enabled = CheckBox(context).apply {
            text = "启用 Xray（只代理本浏览器；开启后不再使用 FusionProxy 切换）"
            isChecked = settings.goxXrayEnabled
        }
        val group = RadioGroup(context)
        val empty = TextView(context).apply { text = "还没有节点。复制分享链接（vless/vmess/trojan/ss/hysteria2/socks）或订阅内容后点“粘贴导入”。" }

        fun refresh() {
            group.removeAllViews()
            empty.visibility = if (nodes.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
            nodes.forEachIndexed { index, link ->
                val button = RadioButton(context)
                button.id = index + 1
                button.text = XrayConfig.nameOf(link) + (latency[link]?.let { "   $it" } ?: "")
                button.isChecked = index == selected
                button.setOnClickListener { selected = index }
                button.setOnLongClickListener {
                    MaterialAlertDialogBuilder(context)
                        .setTitle(XrayConfig.nameOf(link))
                        .setItems(arrayOf("复制链接", "编辑", "删除")) { _, which ->
                            when (which) {
                                0 -> copy(context, link)
                                1 -> editLink(context, link) { edited ->
                                    nodes[index] = edited
                                    refresh()
                                }
                                2 -> {
                                    nodes.removeAt(index)
                                    if (selected >= nodes.size) selected = maxOf(0, nodes.lastIndex)
                                    refresh()
                                }
                            }
                        }
                        .show()
                    true
                }
                group.addView(button)
            }
        }

        fun addLinks(text: String) {
            val (added, failed) = parseImport(text)
            val fresh = added.filter { it !in nodes }
            nodes += fresh
            refresh()
            val msg = "已导入 ${fresh.size} 个节点" + if (failed.isNotEmpty()) "，${failed.size} 行无法识别：${failed.first()}" else ""
            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
        }

        fun button(label: String, onClick: () -> Unit) = Button(context).apply {
            text = label
            isAllCaps = false
            setOnClickListener { onClick() }
        }
        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.START
            addView(button("粘贴导入") {
                val clip = (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
                val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                if (text.isBlank()) Toast.makeText(context, "剪贴板是空的", Toast.LENGTH_SHORT).show() else addLinks(text)
            })
            addView(button("手动添加") { editLink(context, "") { addLinks(it) } })
            addView(button("测速") {
                val app = context.applicationContext
                nodes.forEachIndexed { index, link ->
                    latency[link] = "…"
                    pool.execute {
                        val result = XrayController.realDelay(app, link, index)
                        main.post {
                            latency[link] = result
                            refresh()
                        }
                    }
                }
                refresh()
            })
            addView(button("诊断") { showDiagnostics(context) })
        }

        val bypass = RadioButton(context).apply {
            id = 1001
            text = "国内网站直连（推荐）"
        }
        val global = RadioButton(context).apply {
            id = 1002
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
        fun header(text: String) = TextView(context).apply {
            this.text = text
            setPadding(0, pad / 2, 0, 0)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(enabled, lp)
            addView(header("节点（点选使用，长按编辑/删除）"), lp)
            addView(empty, lp)
            addView(group, lp)
            addView(actions, lp)
            addView(header("分流"), lp)
            addView(mode, lp)
            addView(doh, lp)
            addView(direct, lp)
            addView(proxy, lp)
            addView(tcpBridge, lp)
        }
        refresh()

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle("Xray 代理")
            .setView(ScrollView(context).apply { addView(layout) })
            .setNegativeButton(android.R.string.cancel) { d: DialogInterface, _ -> d.cancel() }
            .setPositiveButton("保存", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                if (enabled.isChecked && nodes.isEmpty()) {
                    Toast.makeText(context, "先导入一个节点", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val dohText = doh.text.toString().trim()
                if (dohText.isNotEmpty() && !dohText.startsWith("https://") && !dohText.startsWith("https+local://")) {
                    doh.error = "需要 https:// 或 https+local:// 开头"
                    return@setOnClickListener
                }
                settings.goxXrayNodes = nodes.joinToString("\n")
                settings.goxXraySelected = selected
                settings.goxXrayMode = if (mode.checkedRadioButtonId == global.id) "global" else "bypass_cn"
                settings.goxXrayDoh = dohText
                settings.goxXrayDirectSites = XrayController.sites(direct.text.toString()).joinToString(", ")
                settings.goxXrayProxySites = XrayController.sites(proxy.text.toString()).joinToString(", ")
                settings.goxXrayTcpBridge = tcpBridge.isChecked
                settings.goxXrayEnabled = enabled.isChecked
                dialog.dismiss()
                applyWithToast(context, onSaved)
            }
        }
        dialog.show()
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

    private fun editLink(context: Context, link: String, onDone: (String) -> Unit) {
        val input = EditText(context).apply {
            hint = "分享链接或 Xray outbound JSON"
            setText(link)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minLines = 3
        }
        val box = LinearLayout(context).apply {
            val pad = (20 * context.resources.displayMetrics.density).toInt()
            setPadding(pad, 0, pad, 0)
            addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(if (link.isEmpty()) "添加节点" else "编辑节点")
            .setView(box)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("确定", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val text = input.text.toString().trim()
                val error = runCatching { XrayConfig.outbound(if (text.startsWith("{")) text else text.lines().first()) }.exceptionOrNull()
                if (text.isEmpty() || error != null) {
                    input.error = error?.message ?: "不能为空"
                    return@setOnClickListener
                }
                dialog.dismiss()
                onDone(if (text.startsWith("{")) text.replace("\n", " ") else text)
            }
        }
        dialog.show()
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
