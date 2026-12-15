/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import mozilla.components.ui.icons.R as iconsR
import org.mozilla.fenix.ext.components

/** Editors for policy groups, proxy chains and subscriptions, plus the subscription list. */
object XrayProfilePages {
    /** Sources a group can draw from: all nodes, manual ones, or one subscription. */
    private fun sources(subs: List<XrayProfiles.Subscription>): List<Pair<String, String>> =
        listOf("" to "全部节点", XrayProfiles.MANUAL to "手动添加的节点") + subs.map { it.id to "订阅：" + it.name }

    private fun onEdit(field: ProxyUi.Field, action: () -> Unit) {
        field.input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = action()
        })
    }

    /** Policy group editor (v2rayNG's "策略组"): members by source and name filter, balancer strategy. */
    @Suppress("LongMethod")
    fun editGroup(context: Context, link: String?, onDone: (String) -> Unit) {
        val settings = context.components.settings
        val g = link?.let { XrayProfiles.parseGroup(it) } ?: XrayProfiles.Group()
        val subs = XrayController.subs(settings)
        val nodes = XrayController.nodes(settings)
        val ui = ProxyUi(context)
        val page = ui.Page(if (link == null) "添加策略组" else "编辑策略组")
        val c = page.content
        val banner = ui.banner(c)
        val card = ui.section(c, null)
        val name = ui.field(card, "名称", g.name, "策略组")
        lateinit var updatePreview: () -> Unit
        val strategy = ui.choiceRow(card, "策略", XrayProfiles.STRATEGIES.toList(), g.strategy)
        val source = ui.choiceRow(card, "成员来源", sources(subs), g.source) { updatePreview() }
        val filter = ui.field(card, "名称过滤（正则，可空）", g.filter, "例如 香港|HK|日本")
        val interval = ui.field(card, "探测间隔", g.interval, "3m", helper = "支持 s、m、h，例如 30s、3m、1h。")
        val previewCard = ui.section(c, "成员")
        val preview = ui.note("").also { previewCard.addView(it, ui.lp) }
        c.addView(ui.note("代理核心按间隔经每个成员访问测速 URL，自动选择；全部失败时用第一个成员。成员越多、间隔越短越耗流量和电。").apply {
            setPadding(ui.dp(28), ui.dp(12), ui.dp(28), 0)
        }, ui.lp)
        fun current() = XrayProfiles.Group(
            name.value.ifEmpty { "策略组" },
            strategy.value,
            source.value,
            filter.value,
            interval.value.ifEmpty { "3m" },
        )
        updatePreview = {
            val members = runCatching { XrayProfiles.resolve(XrayProfiles.groupLink(current()), nodes, subs) }.getOrDefault(emptyList())
            preview.text = "当前匹配 ${members.size} 个节点" + members.take(8).joinToString("、", "：") { XrayConfig.nameOf(it) } +
                if (members.size > 8) " 等" else ""
            preview.setTextColor(if (members.isEmpty()) ui.error else ui.onSurfaceVariant)
        }
        updatePreview()
        onEdit(filter) { updatePreview() }
        val start = current()
        page.textAction("保存") {
            val group = current()
            val problem = if (!XrayProfiles.DURATION.matches(group.interval)) "探测间隔格式不对，例如 30s、3m、1h" else XrayProfiles.validate(XrayProfiles.groupLink(group))
            if (problem != null) {
                banner.showBanner(problem)
                page.scrollToTop()
                return@textAction
            }
            page.close()
            onDone(XrayProfiles.groupLink(group))
        }
        page.onCloseRequest = { XrayRoutingPage.confirmDiscard(ui, page, current() != start) }
        page.show()
    }

    /** Proxy chain editor: first hop, optional middle hops, exit. */
    fun editChain(context: Context, link: String?, onDone: (String) -> Unit) {
        val settings = context.components.settings
        val c0 = link?.let { XrayProfiles.parseChain(it) } ?: XrayProfiles.Chain()
        val names = XrayController.nodes(settings).filter { !XrayProfiles.isComposite(it) }.map { XrayConfig.nameOf(it) }.distinct()
        val ui = ProxyUi(context)
        val page = ui.Page(if (link == null) "添加链式代理" else "编辑链式代理")
        val c = page.content
        val banner = ui.banner(c)
        val card = ui.section(c, null)
        val name = ui.field(card, "名称", c0.name, "链式代理")
        val options = names.map { it to it }
        val first = ui.choiceRow(card, "前置节点（先连这个）", options, c0.hops.firstOrNull() ?: names.firstOrNull().orEmpty())
        val middle = ui.field(card, "中间节点（可空）", c0.hops.drop(1).dropLast(1).joinToString("\n"), "每行一个节点名", ProxyUi.Kind.MULTI)
        val last = ui.choiceRow(card, "落地节点（出口）", options, c0.hops.drop(1).lastOrNull() ?: names.getOrNull(1).orEmpty())
        c.addView(ui.note("流量先到前置节点，再由它连到落地节点，网站看到的是落地节点的 IP。按节点名引用，改名后需要重新选。").apply {
            setPadding(ui.dp(28), ui.dp(12), ui.dp(28), 0)
        }, ui.lp)
        fun hops() = listOf(first.value) + middle.raw.lines().map { it.trim() }.filter { it.isNotEmpty() } + last.value
        val start = hops() + name.value
        page.textAction("保存") {
            val hops = hops()
            val result = XrayProfiles.chainLink(XrayProfiles.Chain(name.value.ifEmpty { "链式代理" }, hops))
            val problem =
                when {
                    hops.distinct().size != hops.size -> "同一个节点不能用两次"
                    else -> XrayProfiles.validate(result)
                        ?: runCatching { XrayProfiles.resolve(result, XrayController.nodes(settings), XrayController.subs(settings)) }.exceptionOrNull()?.message
                }
            if (problem != null) {
                banner.showBanner(problem)
                page.scrollToTop()
                return@textAction
            }
            page.close()
            onDone(result)
        }
        page.onCloseRequest = { XrayRoutingPage.confirmDiscard(ui, page, hops() + name.value != start) }
        page.show()
    }

    /** Subscription editor; [onDone] gets the saved subscription. */
    fun editSubscription(context: Context, sub: XrayProfiles.Subscription?, url: String = "", onDone: (XrayProfiles.Subscription) -> Unit) {
        val s = sub ?: XrayProfiles.Subscription(XrayProfiles.newId(), "", url)
        val ui = ProxyUi(context)
        val page = ui.Page(if (sub == null) "添加订阅" else "编辑订阅")
        val c = page.content
        val banner = ui.banner(c)
        val card = ui.section(c, null)
        val name = ui.field(card, "备注", s.name, "机场名")
        val address = ui.field(card, "订阅地址", s.url, "https://…", ProxyUi.Kind.MULTI)
        val enabled = ui.switchRow(card, "启用", "“更新全部订阅”时包括它。", s.enabled)
        val update = ui.section(c, "更新")
        lateinit var interval: ProxyUi.Field
        val auto = ui.switchRow(update, "自动更新", "打开浏览器时检查，过了间隔就在后台更新；浏览器不开时不会更新。", s.autoUpdate) { interval.visible = it }
        interval = ui.field(update, "自动更新间隔（分钟，最小 15）", s.intervalMinutes.toString(), "1440", ProxyUi.Kind.NUMBER)
        interval.visible = s.autoUpdate
        val via = ui.switchRow(update, "通过当前节点更新", "代理没开时直连。", s.viaProxy)
        val startUrl = s.url
        page.textAction("保存") {
            val u = address.value
            if (SocksProbe.parseUrl(u) == null) {
                address.error("订阅地址需要 http:// 或 https:// 开头")
                banner.showBanner("订阅地址需要 http:// 或 https:// 开头")
                return@textAction
            }
            s.name = name.value.ifEmpty { u.substringAfter("://").substringBefore('/') }
            s.url = u
            s.enabled = enabled.isChecked
            s.autoUpdate = auto.isChecked
            s.intervalMinutes = interval.value.toIntOrNull()?.coerceAtLeast(15) ?: 1440
            s.viaProxy = via.isChecked
            page.close()
            onDone(s)
        }
        page.onCloseRequest = { XrayRoutingPage.confirmDiscard(ui, page, address.value != startUrl || name.value != s.name) }
        page.show()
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
     * The subscription list ("订阅管理"): a card per subscription with update / edit / copy /
     * delete. [onUpdate] updates one subscription (by id), [onChanged] reloads the node page.
     */
    @Suppress("LongMethod")
    fun showSubscriptions(context: Context, onUpdate: (String) -> Unit, onAdd: () -> Unit, onChanged: () -> Unit) {
        val settings = context.components.settings
        val ui = ProxyUi(context)
        val page = ui.Page("订阅管理")
        val c = page.content
        lateinit var refresh: () -> Unit
        refresh = {
            c.removeAllViews()
            val subs = XrayController.subs(settings)
            if (subs.isEmpty()) {
                c.addView(ui.note("还没有订阅。复制订阅地址后在代理设置页点 ＋ →“从剪贴板导入”，或点右上角 ＋。").apply {
                    setPadding(ui.dp(28), ui.dp(24), ui.dp(28), 0)
                }, ui.lp)
            }
            subs.forEach { sub ->
                val card = ui.section(c, null)
                val more = ui.iconButton(iconsR.drawable.mozac_ic_ellipsis_vertical_24, "更多", ui.onSurfaceVariant) { anchor ->
                    ui.menu(
                        anchor,
                        listOf(
                            "更新" to {
                                page.close()
                                onUpdate(sub.id)
                            },
                            "编辑" to {
                                editSubscription(context, sub) { edited ->
                                    val all = XrayController.subs(settings)
                                    all.replaceAll { if (it.id == edited.id) edited.also { e -> e.links = it.links } else it }
                                    settings.goxXraySubs = XrayProfiles.saveSubs(all)
                                    onChanged()
                                    refresh()
                                }
                            },
                            "复制地址" to { XraySettingsDialog.copy(context, sub.url, "subscription") },
                            "删除（连同它的节点）" to {
                                ui.confirm("删除订阅“${sub.name}”和它的 ${sub.links.size} 个节点？", "删除") {
                                    val all = XrayController.subs(settings)
                                    val target = all.firstOrNull { it.id == sub.id } ?: return@confirm
                                    val (nodes, selected) = XrayProfiles.removeSub(XrayController.nodes(settings), settings.goxXraySelected, target)
                                    all.remove(target)
                                    settings.goxXrayNodes = nodes.joinToString("\n")
                                    settings.goxXraySelected = selected
                                    settings.goxXraySubs = XrayProfiles.saveSubs(all)
                                    onChanged()
                                    refresh()
                                }
                            },
                        ),
                    )
                }
                val r = ui.row(sub.name, summary(sub), more) {
                    editSubscription(context, sub) { edited ->
                        val all = XrayController.subs(settings)
                        all.replaceAll { if (it.id == edited.id) edited.also { e -> e.links = it.links } else it }
                        settings.goxXraySubs = XrayProfiles.saveSubs(all)
                        onChanged()
                        refresh()
                    }
                }
                if (sub.lastError.isNotEmpty()) r.summary.setTextColor(ui.error)
                card.addView(r.view, ui.lp)
            }
        }
        page.action(iconsR.drawable.mozac_ic_plus_24, "添加订阅") {
            page.close()
            onAdd()
        }
        refresh()
        page.show()
    }
}
