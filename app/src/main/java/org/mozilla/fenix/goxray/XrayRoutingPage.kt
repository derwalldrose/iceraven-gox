/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import android.content.Context
import android.view.Gravity
import android.widget.LinearLayout
import com.google.android.material.materialswitch.MaterialSwitch
import mozilla.components.ui.icons.R as iconsR
import org.mozilla.fenix.ext.components

/**
 * v2rayNG-style routing page: domain strategy, the ordered rule list (switch to enable, tap to
 * edit, ⋮ to move or delete), presets, plus the per-site lists. Saved when the page closes.
 */
object XrayRoutingPage {
    @Suppress("LongMethod")
    fun show(context: Context, onSaved: () -> Unit) {
        val settings = context.components.settings
        val ui = ProxyUi(context)
        val rules = XrayController.rules(settings).toMutableList()
        fun snapshot() = listOf(XrayRouting.toJson(rules), settings.goxXrayDomainStrategy, settings.goxXrayDirectSites, settings.goxXrayProxySites, settings.goxXrayTcpBridge.toString())
        val before = snapshot()
        val page = ui.Page("路由设置")
        val c = page.content

        val strategyCard = ui.section(c, "域名策略")
        val strategy = ui.choiceRow(strategyCard, "域名策略", XrayRouting.DOMAIN_STRATEGIES.map { it to it }, settings.goxXrayDomainStrategy)
        strategyCard.addView(ui.note("AsIs：只按域名匹配，最快（v2rayNG 默认）。IPIfNonMatch：域名没匹配上时再查 IP 匹配 geoip，每个新域名要多一次 DNS 查询。"), ui.lp)

        c.addView(ui.text("规则", 13.5f, ui.primary, bold = true).apply { setPadding(ui.dp(28), ui.dp(18), ui.dp(28), ui.dp(2)) }, ui.lp)
        c.addView(ui.note("从上到下匹配，命中即停；都不命中走代理。组网的虚拟网段总在最前面。").apply { setPadding(ui.dp(28), 0, ui.dp(28), ui.dp(8)) }, ui.lp)
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = ui.rounded(ui.containerLow, 20)
            clipToOutline = true
            setPadding(0, ui.dp(4), 0, ui.dp(4))
        }
        c.addView(list, ui.lp.apply { setMargins(ui.dp(16), 0, ui.dp(16), 0) })
        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(ui.dp(16), ui.dp(4), ui.dp(16), 0)
        }
        c.addView(actions, ui.lp)

        val sites = ui.section(c, "按网站")
        val direct = ui.field(sites, "总是直连的网站", settings.goxXrayDirectSites, "example.cn, bank.com", ProxyUi.Kind.MULTI, "主菜单里“此网站直连”加到这里；逗号分隔。")
        val proxy = ui.field(sites, "总是走代理的网站", settings.goxXrayProxySites, "example.com", ProxyUi.Kind.MULTI, "主菜单里“此网站走代理”加到这里。")

        val other = ui.section(c, "其他")
        val tcpBridge = ui.switchRow(other, "兼容模式", "浏览器经本机端口连代理（socket 文件不通时再开）。DNS 在“高级设置”里。", settings.goxXrayTcpBridge)

        lateinit var refresh: () -> Unit

        fun row(index: Int, rule: XrayRouting.Rule) {
            val switch = MaterialSwitch(context).apply {
                isChecked = rule.enabled
                setOnCheckedChangeListener { _, on -> rule.enabled = on }
                contentDescription = "启用"
            }
            val more = ui.iconButton(iconsR.drawable.mozac_ic_ellipsis_vertical_24, "更多", ui.onSurfaceVariant) { anchor ->
                ui.menu(
                    anchor,
                    listOf(
                        "编辑" to { editRule(context, rule) { rules[index] = it; refresh() } },
                        if (index > 0) "上移" to { rules.add(index - 1, rules.removeAt(index)); refresh() } else null,
                        if (index < rules.lastIndex) "下移" to { rules.add(index + 1, rules.removeAt(index)); refresh() } else null,
                        "删除" to { rules.removeAt(index); refresh() },
                    ),
                )
            }
            val trailing = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(switch)
                addView(more)
            }
            if (index > 0) ui.divider(list)
            list.addView(
                ui.row(rule.remarks.ifBlank { "未命名规则" }, rule.summary(), trailing) { editRule(context, rule) { rules[index] = it; refresh() } }.view,
                ui.lp,
            )
        }

        refresh = {
            list.removeAllViews()
            if (rules.isEmpty()) list.addView(ui.note("没有规则：全部走代理。点下面的“预设”可以导入 v2rayNG 的默认规则。").apply { setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12)) }, ui.lp)
            rules.forEachIndexed { i, r -> row(i, r) }
        }

        fun choosePreset() {
            val presets = XrayRouting.Preset.values()
            com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
                .setTitle("预设规则（会替换当前规则）")
                .setItems(presets.map { it.label }.toTypedArray()) { _, which ->
                    ui.confirm("用“${presets[which].label}”替换当前所有规则？", "替换") {
                        rules.clear()
                        rules += XrayRouting.preset(presets[which])
                        refresh()
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
        actions.addView(ui.textButton("导入预设规则") { choosePreset() })
        page.action(iconsR.drawable.mozac_ic_plus_24, "添加规则") { editRule(context, XrayRouting.Rule()) { rules.add(0, it); refresh() } }

        page.onClosed = {
            settings.goxXrayRules = XrayRouting.toJson(rules)
            settings.goxXrayDomainStrategy = strategy.value.takeIf { it in XrayRouting.DOMAIN_STRATEGIES } ?: XrayRouting.DEFAULT_DOMAIN_STRATEGY
            settings.goxXrayDirectSites = XrayController.sites(direct.raw).joinToString(", ")
            settings.goxXrayProxySites = XrayController.sites(proxy.raw).joinToString(", ")
            settings.goxXrayTcpBridge = tcpBridge.isChecked
            if (snapshot() != before) onSaved()
        }
        refresh()
        page.show()
    }

    /** Edit one rule on its own page, like v2rayNG's rule page. */
    @Suppress("LongMethod")
    private fun editRule(context: Context, rule: XrayRouting.Rule, onDone: (XrayRouting.Rule) -> Unit) {
        val ui = ProxyUi(context)
        val page = ui.Page(if (rule.remarks.isBlank()) "规则" else rule.remarks)
        val c = page.content
        val banner = ui.banner(c)
        val basic = ui.section(c, null)
        val remarks = ui.field(basic, "备注", rule.remarks)
        val outbound = ui.choiceRow(basic, "出站", XrayRouting.OUTBOUNDS.toList(), rule.outboundTag)
        val enabled = ui.switchRow(basic, "启用", null, rule.enabled)
        val cond = ui.section(c, "条件（至少填一项）")
        val domain = ui.field(cond, "域名（每行一个）", rule.domain.joinToString("\n"), "geosite:cn\ndomain:example.com\nfull:www.example.com\nkeyword:google", ProxyUi.Kind.MULTI)
        val ip = ui.field(cond, "IP（每行一个）", rule.ip.joinToString("\n"), "geoip:cn\n1.1.1.1\n10.0.0.0/8", ProxyUi.Kind.MULTI)
        val port = ui.field(cond, "端口", rule.port, "443 或 1000-2000 或 53,443")
        val network = ui.choiceRow(cond, "网络", listOf("" to "不限", "tcp" to "tcp", "udp" to "udp", "tcp,udp" to "tcp,udp"), rule.network)
        val protocol = ui.field(cond, "协议（逗号分隔）", rule.protocol.joinToString(","), "http,tls,quic,bittorrent")

        fun current() = XrayRouting.Rule(
            remarks = remarks.value,
            outboundTag = outbound.value,
            domain = XrayRouting.split(domain.raw),
            ip = XrayRouting.split(ip.raw),
            port = port.value.replace(" ", ""),
            network = network.value,
            protocol = XrayRouting.split(protocol.raw),
            enabled = enabled.isChecked,
        )
        val start = current()
        page.textAction("保存") {
            val edited = current()
            if (!edited.hasCondition) {
                banner.showBanner("域名、IP、端口、网络、协议至少填一项")
                page.scrollToTop()
                return@textAction
            }
            page.close()
            onDone(edited)
        }
        page.onCloseRequest = { confirmDiscard(ui, page, current() != start) }
        page.show()
    }

    /** For editors: asks before throwing away changes; returns true when the page may close now. */
    internal fun confirmDiscard(ui: ProxyUi, page: ProxyUi.Page, changed: Boolean): Boolean {
        if (!changed) return true
        ui.confirm("放弃这次的修改？", "放弃") { page.close() }
        return false
    }
}
