/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import android.app.Dialog
import android.content.Context
import android.content.DialogInterface
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.mozilla.fenix.ext.components

/**
 * v2rayNG-style routing page: domain strategy, the ordered rule list (tick to enable, tap to edit,
 * ⋮ to move or delete), presets, plus DoH and the per-site lists. Saved when the page closes.
 */
object XrayRoutingPage {
    @Suppress("LongMethod")
    fun show(context: Context, onSaved: () -> Unit) {
        val settings = context.components.settings
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val bg = XraySettingsDialog.color(context, android.R.attr.colorBackground, Color.WHITE)
        val textPrimary = XraySettingsDialog.color(context, android.R.attr.textColorPrimary, Color.BLACK)
        val textSecondary = XraySettingsDialog.color(context, android.R.attr.textColorSecondary, Color.GRAY)

        val rules = XrayController.rules(settings).toMutableList()
        val before = listOf(XrayRouting.toJson(rules), settings.goxXrayDomainStrategy, settings.goxXrayDoh, settings.goxXrayDirectSites, settings.goxXrayProxySites, settings.goxXrayTcpBridge.toString())
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        lateinit var refresh: () -> Unit

        fun header(text: String) = TextView(context).apply {
            this.text = text
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(textSecondary)
            setPadding(dp(16), dp(16), dp(16), dp(4))
        }

        fun row(index: Int, rule: XrayRouting.Rule): View {
            val check = CheckBox(context).apply {
                isChecked = rule.enabled
                setOnCheckedChangeListener { _, on -> rule.enabled = on }
            }
            val texts = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(4), dp(8), dp(4), dp(8))
                addView(TextView(context).apply {
                    text = rule.remarks.ifBlank { "未命名规则" }
                    textSize = 15f
                    setTextColor(textPrimary)
                })
                addView(TextView(context).apply {
                    text = rule.summary()
                    textSize = 12f
                    setTextColor(textSecondary)
                    maxLines = 2
                })
            }
            val more = TextView(context).apply {
                text = "⋮"
                textSize = 22f
                setTextColor(textSecondary)
                setPadding(dp(12), dp(4), dp(12), dp(4))
                setOnClickListener { anchor ->
                    PopupMenu(context, anchor).apply {
                        menu.add(0, 1, 0, "编辑")
                        if (index > 0) menu.add(0, 2, 0, "上移")
                        if (index < rules.lastIndex) menu.add(0, 3, 0, "下移")
                        menu.add(0, 4, 0, "删除")
                        setOnMenuItemClickListener { item ->
                            when (item.itemId) {
                                1 -> editRule(context, rule) { rules[index] = it; refresh() }
                                2 -> { rules.add(index - 1, rules.removeAt(index)); refresh() }
                                3 -> { rules.add(index + 1, rules.removeAt(index)); refresh() }
                                4 -> { rules.removeAt(index); refresh() }
                            }
                            true
                        }
                    }.show()
                }
            }
            return LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), 0, 0, 0)
                addView(check)
                addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(more)
                isClickable = true
                setBackgroundResource(XraySettingsDialog.selectableBackground(context))
                setOnClickListener { editRule(context, rule) { rules[index] = it; refresh() } }
            }
        }

        // Domain strategy
        val strategy = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, XrayRouting.DOMAIN_STRATEGIES)
            setSelection(XrayRouting.DOMAIN_STRATEGIES.indexOf(settings.goxXrayDomainStrategy).coerceAtLeast(0))
        }
        val strategyNote = TextView(context).apply {
            textSize = 12f
            setTextColor(textSecondary)
            setPadding(dp(16), 0, dp(16), 0)
            text = "AsIs：只按域名匹配，最快（v2rayNG 默认）。IPIfNonMatch：域名没匹配上时再查 IP 匹配 geoip，每个新域名要多一次 DNS 查询。"
        }

        fun field(hint: String, value: String, multi: Boolean = false) = EditText(context).apply {
            this.hint = hint
            setText(value)
            textSize = 14f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or (if (multi) InputType.TYPE_TEXT_FLAG_MULTI_LINE else 0)
            if (!multi) isSingleLine = true
        }
        val doh = field("远程 DNS（DoH），留空用 ${XrayConfig.DEFAULT_DOH}", settings.goxXrayDoh)
        val direct = field("总是直连的网站（菜单里“此网站直连”），逗号分隔", settings.goxXrayDirectSites, multi = true)
        val proxy = field("总是走代理的网站（菜单里“此网站走代理”），逗号分隔", settings.goxXrayProxySites, multi = true)
        val tcpBridge = CheckBox(context).apply {
            text = "兼容模式：浏览器经本机端口连 Xray（socket 文件不通时再开）"
            isChecked = settings.goxXrayTcpBridge
        }

        refresh = {
            list.removeAllViews()
            if (rules.isEmpty()) {
                list.addView(TextView(context).apply {
                    text = "没有规则：全部走代理。点右上角 ⋮ →“预定义规则”可以导入 v2rayNG 的默认规则。"
                    setTextColor(textSecondary)
                    setPadding(dp(16), dp(8), dp(16), dp(8))
                })
            }
            rules.forEachIndexed { i, r -> list.addView(row(i, r)) }
        }

        fun barButton(label: String, onClick: (View) -> Unit) = TextView(context).apply {
            text = label
            textSize = 22f
            setTextColor(textPrimary)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setBackgroundResource(XraySettingsDialog.selectableBackground(context))
            setOnClickListener(onClick)
        }
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            addView(barButton("←") { dialog.dismiss() })
            addView(TextView(context).apply {
                text = "路由设置"
                textSize = 20f
                setTextColor(textPrimary)
                setPadding(dp(8), 0, 0, 0)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(barButton("＋") { editRule(context, XrayRouting.Rule()) { rules.add(0, it); refresh() } })
            addView(barButton("⋮") { anchor ->
                PopupMenu(context, anchor).apply {
                    XrayRouting.Preset.values().forEachIndexed { i, p -> menu.add(0, i, 0, "预定义规则：" + p.label) }
                    setOnMenuItemClickListener { item ->
                        val preset = XrayRouting.Preset.values()[item.itemId]
                        MaterialAlertDialogBuilder(context)
                            .setMessage("用“${preset.label}”替换当前所有规则？")
                            .setNegativeButton(android.R.string.cancel, null)
                            .setPositiveButton("替换") { _, _ ->
                                rules.clear()
                                rules += XrayRouting.preset(preset)
                                refresh()
                            }
                            .show()
                        true
                    }
                }.show()
            })
        }

        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        val fieldLp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(dp(16), 0, dp(16), 0)
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(header("域名策略"), lp)
            addView(strategy, fieldLp)
            addView(strategyNote, lp)
            addView(header("规则（从上到下匹配，命中即停；都不命中走代理）"), lp)
            addView(list, lp)
            addView(header("DNS 与其他"), lp)
            addView(doh, fieldLp)
            addView(direct, fieldLp)
            addView(proxy, fieldLp)
            addView(tcpBridge, fieldLp)
            setPadding(0, 0, 0, dp(24))
        }
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            addView(topBar, lp)
            addView(ScrollView(context).apply { addView(content) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            setOnApplyWindowInsetsListener { v, insets ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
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
        dialog.setOnDismissListener {
            val dohText = doh.text.toString().trim().takeIf { it.isEmpty() || it.startsWith("https://") || it.startsWith("https+local://") }
            settings.goxXrayRules = XrayRouting.toJson(rules)
            settings.goxXrayDomainStrategy = XrayRouting.DOMAIN_STRATEGIES[strategy.selectedItemPosition.coerceIn(0, XrayRouting.DOMAIN_STRATEGIES.lastIndex)]
            if (dohText != null) settings.goxXrayDoh = dohText
            settings.goxXrayDirectSites = XrayController.sites(direct.text.toString()).joinToString(", ")
            settings.goxXrayProxySites = XrayController.sites(proxy.text.toString()).joinToString(", ")
            settings.goxXrayTcpBridge = tcpBridge.isChecked
            val after = listOf(settings.goxXrayRules, settings.goxXrayDomainStrategy, settings.goxXrayDoh, settings.goxXrayDirectSites, settings.goxXrayProxySites, settings.goxXrayTcpBridge.toString())
            if (dohText == null) android.widget.Toast.makeText(context, "DoH 需要 https:// 开头，未保存这一项", android.widget.Toast.LENGTH_LONG).show()
            if (after != before) onSaved()
        }
        dialog.show()
    }

    /** Edit one rule, like v2rayNG's rule page. */
    @Suppress("LongMethod")
    private fun editRule(context: Context, rule: XrayRouting.Rule, onDone: (XrayRouting.Rule) -> Unit) {
        val density = context.resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 4, pad, 0)
        }
        fun label(text: String) = layout.addView(TextView(context).apply {
            this.text = text
            textSize = 12f
            alpha = 0.7f
            setPadding(0, (8 * density).toInt(), 0, 0)
        }, lp)
        fun field(title: String, value: String, hint: String = "", multi: Boolean = false): EditText {
            label(title)
            return EditText(context).apply {
                this.hint = hint
                setText(value)
                textSize = 14f
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or (if (multi) InputType.TYPE_TEXT_FLAG_MULTI_LINE else 0)
                if (multi) maxLines = 8 else isSingleLine = true
                layout.addView(this, lp)
            }
        }
        fun choice(title: String, options: List<Pair<String, String>>, value: String): Spinner {
            label(title)
            val all = if (options.any { it.first == value }) options else options + (value to value)
            return Spinner(context).apply {
                adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, all.map { it.second })
                setSelection(all.indexOfFirst { it.first == value }.coerceAtLeast(0))
                tag = all
                layout.addView(this, lp)
            }
        }
        @Suppress("UNCHECKED_CAST")
        fun Spinner.value(): String = (tag as List<Pair<String, String>>)[selectedItemPosition].first

        val remarks = field("备注", rule.remarks)
        val outbound = choice("出站", XrayRouting.OUTBOUNDS.toList(), rule.outboundTag)
        val domain = field("域名（每行一个）", rule.domain.joinToString("\n"), "geosite:cn\ndomain:example.com\nfull:www.example.com\nkeyword:google", multi = true)
        val ip = field("IP（每行一个）", rule.ip.joinToString("\n"), "geoip:cn\n1.1.1.1\n10.0.0.0/8", multi = true)
        val port = field("端口", rule.port, "443 或 1000-2000 或 53,443")
        val network = choice("网络", listOf("" to "不限", "tcp" to "tcp", "udp" to "udp", "tcp,udp" to "tcp,udp"), rule.network)
        val protocol = field("协议（逗号分隔）", rule.protocol.joinToString(","), "http,tls,quic,bittorrent")
        val enabled = CheckBox(context).apply {
            text = "启用"
            isChecked = rule.enabled
            layout.addView(this, lp)
        }

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(if (rule.remarks.isBlank()) "规则" else rule.remarks)
            .setView(ScrollView(context).apply { addView(layout) })
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("保存", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val edited = XrayRouting.Rule(
                    remarks = remarks.text.toString().trim(),
                    outboundTag = outbound.value(),
                    domain = XrayRouting.split(domain.text.toString()),
                    ip = XrayRouting.split(ip.text.toString()),
                    port = port.text.toString().trim().replace(" ", ""),
                    network = network.value(),
                    protocol = XrayRouting.split(protocol.text.toString()),
                    enabled = enabled.isChecked,
                )
                if (!edited.hasCondition) {
                    domain.error = "域名、IP、端口、网络、协议至少填一项"
                    return@setOnClickListener
                }
                dialog.dismiss()
                onDone(edited)
            }
        }
        dialog.show()
    }
}
