/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import android.content.Context
import android.content.DialogInterface
import android.graphics.Color
import android.text.InputType
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.mozilla.fenix.ext.components

/** Editors for policy groups, proxy chains and subscriptions, plus the subscription list. */
object XrayProfilePages {
    private class Form(val context: Context) {
        val density = context.resources.displayMetrics.density
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * density).toInt()
            setPadding(pad, pad / 4, pad, 0)
        }
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

        fun label(text: String) = layout.addView(TextView(context).apply {
            this.text = text
            textSize = 12f
            alpha = 0.7f
            setPadding(0, (8 * density).toInt(), 0, 0)
        }, lp)

        fun note(text: String): TextView = TextView(context).apply {
            this.text = text
            textSize = 12f
            alpha = 0.7f
            setPadding(0, (6 * density).toInt(), 0, 0)
            this@Form.layout.addView(this, lp)
        }

        fun text(title: String, value: String, hint: String = "", number: Boolean = false, multi: Boolean = false): EditText {
            label(title)
            return EditText(context).apply {
                this.hint = hint
                setText(value)
                textSize = 14f
                inputType = when {
                    number -> InputType.TYPE_CLASS_NUMBER
                    multi -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                    else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_URI
                }
                if (multi) maxLines = 8 else isSingleLine = true
                this@Form.layout.addView(this, lp)
            }
        }

        fun choice(title: String, options: List<Pair<String, String>>, value: String): Spinner {
            label(title)
            val all = if (options.any { it.first == value }) options else options + (value to value)
            return Spinner(context).apply {
                adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, all.map { it.second })
                setSelection(all.indexOfFirst { it.first == value }.coerceAtLeast(0))
                tag = all
                this@Form.layout.addView(this, lp)
            }
        }

        fun check(title: String, value: Boolean): CheckBox = CheckBox(context).apply {
            text = title
            isChecked = value
            this@Form.layout.addView(this, lp)
        }

        fun show(title: String, onSave: (DialogInterface, TextView) -> Unit) {
            val error = note("").apply {
                setTextColor(Color.rgb(0xC6, 0x28, 0x28))
                alpha = 1f
            }
            val dialog = MaterialAlertDialogBuilder(context)
                .setTitle(title)
                .setView(ScrollView(context).apply { addView(layout) })
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("保存", null)
                .create()
            dialog.setOnShowListener {
                dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener { onSave(dialog, error) }
            }
            dialog.show()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun Spinner.value(): String = (tag as List<Pair<String, String>>)[selectedItemPosition.coerceAtLeast(0)].first

    /** Sources a group can draw from: all nodes, manual ones, or one subscription. */
    private fun sources(subs: List<XrayProfiles.Subscription>): List<Pair<String, String>> =
        listOf("" to "全部节点", XrayProfiles.MANUAL to "手动添加的节点") + subs.map { it.id to "订阅：" + it.name }

    /** Policy group editor (v2rayNG's "策略组"): members by source and name filter, balancer strategy. */
    fun editGroup(context: Context, link: String?, onDone: (String) -> Unit) {
        val settings = context.components.settings
        val g = link?.let { XrayProfiles.parseGroup(it) } ?: XrayProfiles.Group()
        val subs = XrayController.subs(settings)
        val nodes = XrayController.nodes(settings)
        val f = Form(context)
        val name = f.text("名称", g.name)
        val strategy = f.choice("策略", XrayProfiles.STRATEGIES.toList(), g.strategy)
        val source = f.choice("成员来源", sources(subs), g.source)
        val filter = f.text("名称过滤（正则，可空）", g.filter, "例如 香港|HK|日本")
        val interval = f.text("探测间隔", g.interval, "3m（支持 s、m、h）")
        f.note("Xray 按间隔经每个成员访问测速 URL，自动选择；全部失败时用第一个成员。成员越多、间隔越短越耗流量和电。")
        val preview = f.note("")
        fun current() = XrayProfiles.Group(
            name.text.toString().trim().ifEmpty { "策略组" },
            strategy.value(),
            source.value(),
            filter.text.toString().trim(),
            interval.text.toString().trim().ifEmpty { "3m" },
        )
        fun updatePreview() {
            val members = runCatching { XrayProfiles.resolve(XrayProfiles.groupLink(current()), nodes, subs) }.getOrDefault(emptyList())
            preview.text = "当前匹配 ${members.size} 个节点" + members.take(5).joinToString("、", "：") { XrayConfig.nameOf(it) } +
                if (members.size > 5) " 等" else ""
        }
        updatePreview()
        filter.setOnFocusChangeListener { _, has -> if (!has) updatePreview() }
        source.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: android.widget.AdapterView<*>?, v: android.view.View?, pos: Int, id: Long) = updatePreview()
            override fun onNothingSelected(p: android.widget.AdapterView<*>?) = Unit
        }
        f.show(if (link == null) "添加策略组" else "编辑策略组") { dialog, error ->
            val group = current()
            val problem =
                when {
                    !XrayProfiles.DURATION.matches(group.interval) -> "探测间隔格式不对，例如 30s、3m、1h"
                    else -> XrayProfiles.validate(XrayProfiles.groupLink(group))
                }
            if (problem != null) {
                error.text = problem
                return@show
            }
            dialog.dismiss()
            onDone(XrayProfiles.groupLink(group))
        }
    }

    /** Proxy chain editor: first hop, optional middle hops, exit. */
    fun editChain(context: Context, link: String?, onDone: (String) -> Unit) {
        val settings = context.components.settings
        val c = link?.let { XrayProfiles.parseChain(it) } ?: XrayProfiles.Chain()
        val names = XrayController.nodes(settings).filter { !XrayProfiles.isComposite(it) }.map { XrayConfig.nameOf(it) }.distinct()
        val f = Form(context)
        val name = f.text("名称", c.name)
        val options = names.map { it to it }
        val first = f.choice("前置节点（先连这个）", options, c.hops.firstOrNull() ?: names.firstOrNull().orEmpty())
        val middle = f.text("中间节点（可空，每行一个节点名）", c.hops.drop(1).dropLast(1).joinToString("\n"), multi = true)
        val last = f.choice("落地节点（出口）", options, c.hops.drop(1).lastOrNull() ?: names.getOrNull(1).orEmpty())
        f.note("流量先到前置节点，再由它连到落地节点，网站看到的是落地节点的 IP。按节点名引用，改名后需要重新选。")
        f.show(if (link == null) "添加链式代理" else "编辑链式代理") { dialog, error ->
            val hops = listOf(first.value()) + middle.text.toString().lines().map { it.trim() }.filter { it.isNotEmpty() } + last.value()
            val chain = XrayProfiles.Chain(name.text.toString().trim().ifEmpty { "链式代理" }, hops)
            val result = XrayProfiles.chainLink(chain)
            val problem =
                when {
                    hops.distinct().size != hops.size -> "同一个节点不能用两次"
                    else -> XrayProfiles.validate(result)
                        ?: runCatching { XrayProfiles.resolve(result, XrayController.nodes(settings), XrayController.subs(settings)) }.exceptionOrNull()?.message
                }
            if (problem != null) {
                error.text = problem
                return@show
            }
            dialog.dismiss()
            onDone(result)
        }
    }

    /** Subscription editor; [onDone] gets the saved subscription. */
    fun editSubscription(context: Context, sub: XrayProfiles.Subscription?, url: String = "", onDone: (XrayProfiles.Subscription) -> Unit) {
        val s = sub ?: XrayProfiles.Subscription(XrayProfiles.newId(), "", url)
        val f = Form(context)
        val name = f.text("备注", s.name, "机场名")
        val address = f.text("订阅地址", s.url, "https://…", multi = true)
        val enabled = f.check("启用（更新全部时包括它）", s.enabled)
        val auto = f.check("自动更新", s.autoUpdate)
        val interval = f.text("自动更新间隔（分钟，最小 15）", s.intervalMinutes.toString(), "1440", number = true)
        f.note("自动更新在打开浏览器时检查，过了间隔就在后台更新；浏览器不开时不会更新。")
        val via = f.check("通过当前节点更新（Xray 没开时直连）", s.viaProxy)
        f.show(if (sub == null) "添加订阅" else "编辑订阅") { dialog, error ->
            val u = address.text.toString().trim()
            if (SocksProbe.parseUrl(u) == null) {
                error.text = "订阅地址需要 http:// 或 https:// 开头"
                return@show
            }
            s.name = name.text.toString().trim().ifEmpty { u.substringAfter("://").substringBefore('/') }
            s.url = u
            s.enabled = enabled.isChecked
            s.autoUpdate = auto.isChecked
            s.intervalMinutes = interval.text.toString().toIntOrNull()?.coerceAtLeast(15) ?: 1440
            s.viaProxy = via.isChecked
            dialog.dismiss()
            onDone(s)
        }
    }

    private fun ago(ms: Long): String {
        val min = ms / 60_000
        return when {
            min < 1 -> "刚刚"
            min < 60 -> "$min 分钟前"
            min < 60 * 24 -> "${min / 60} 小时前"
            else -> "${min / 60 / 24} 天前"
        }
    }

    /** One line for a subscription in lists. */
    fun summary(s: XrayProfiles.Subscription): String {
        val updated = if (s.updatedAt == 0L) "未更新" else ago(System.currentTimeMillis() - s.updatedAt) + "更新"
        return listOfNotNull(
            "${s.links.size} 个节点 · $updated" + if (s.autoUpdate) " · 自动" else "",
            s.info.takeIf { it.isNotEmpty() },
            s.lastError.takeIf { it.isNotEmpty() }?.let { "上次失败：$it" },
            if (!s.enabled) "已停用" else null,
        ).joinToString("\n")
    }

    /**
     * The subscription list ("订阅分组"): tap to edit, long press for update / delete.
     * [onUpdate] updates one subscription (by id), [onChanged] reloads the node page.
     */
    fun showSubscriptions(context: Context, onUpdate: (String) -> Unit, onAdd: () -> Unit, onChanged: () -> Unit) {
        val settings = context.components.settings
        val subs = XrayController.subs(settings)
        if (subs.isEmpty()) {
            MaterialAlertDialogBuilder(context)
                .setTitle("订阅分组")
                .setMessage("还没有订阅。复制订阅地址后点 ＋ →“从剪贴板导入”，或点“添加”。")
                .setNegativeButton("关闭", null)
                .setPositiveButton("添加") { _, _ -> onAdd() }
                .show()
            return
        }
        val items = subs.map { it.name + "\n" + summary(it) }.toTypedArray()
        MaterialAlertDialogBuilder(context)
            .setTitle("订阅分组（点选操作）")
            .setItems(items) { _, which ->
                val sub = subs[which]
                MaterialAlertDialogBuilder(context)
                    .setTitle(sub.name)
                    .setItems(arrayOf("更新", "编辑", "复制地址", "删除（连同它的节点）")) { _, action ->
                        when (action) {
                            0 -> onUpdate(sub.id)
                            1 -> editSubscription(context, sub) { edited ->
                                val all = XrayController.subs(settings)
                                all.replaceAll { if (it.id == edited.id) edited.also { e -> e.links = it.links } else it }
                                settings.goxXraySubs = XrayProfiles.saveSubs(all)
                                onChanged()
                            }
                            2 -> {
                                (context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                                    .setPrimaryClip(android.content.ClipData.newPlainText("subscription", sub.url))
                                android.widget.Toast.makeText(context, "已复制", android.widget.Toast.LENGTH_SHORT).show()
                            }
                            3 -> MaterialAlertDialogBuilder(context)
                                .setMessage("删除订阅“${sub.name}”和它的 ${sub.links.size} 个节点？")
                                .setNegativeButton(android.R.string.cancel, null)
                                .setPositiveButton("删除") { _, _ ->
                                    val all = XrayController.subs(settings)
                                    val target = all.firstOrNull { it.id == sub.id } ?: return@setPositiveButton
                                    val (nodes, selected) = XrayProfiles.removeSub(XrayController.nodes(settings), settings.goxXraySelected, target)
                                    all.remove(target)
                                    settings.goxXrayNodes = nodes.joinToString("\n")
                                    settings.goxXraySelected = selected
                                    settings.goxXraySubs = XrayProfiles.saveSubs(all)
                                    onChanged()
                                }
                                .show()
                        }
                    }
                    .show()
            }
            .setNegativeButton("关闭", null)
            .setPositiveButton("添加") { _, _ -> onAdd() }
            .show()
    }
}
