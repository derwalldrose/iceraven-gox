/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import android.content.Context
import org.mozilla.fenix.ext.components

/** v2rayNG-style "设置" page: TLS fragment, Mux, DNS, latency test, log level. Saved on close. */
object XrayCorePage {
    @Suppress("LongMethod")
    fun show(context: Context, onSaved: () -> Unit) {
        val settings = context.components.settings
        val ui = ProxyUi(context)
        val old = XrayController.core(settings)
        val oldDoh = settings.goxXrayDoh
        val page = ui.Page("高级设置")
        val c = page.content
        fun opts(list: List<String>) = list.map { it to it }

        val frag = ui.section(c, "TLS 分片（Fragment）")
        val fragment = ui.switchRow(frag, "启用分片", "把 TLS 握手拆成小片分开发，可绕过按 SNI 的阻断。对 TLS / REALITY 节点生效（REALITY 自动用 1-3）。", old.fragment)
        val packets = ui.choiceRow(frag, "分片的数据包", opts(XrayCoreOptions.FRAGMENT_PACKETS), old.fragmentPackets)
        val length = ui.field(frag, "分片长度（字节，范围）", old.fragmentLength, "50-100")
        val interval = ui.field(frag, "分片间隔（毫秒，范围）", old.fragmentInterval, "10-20")
        val maxSplit = ui.field(frag, "最多分成几片", old.fragmentMaxSplit, "10")

        val muxCard = ui.section(c, "Mux 多路复用")
        val mux = ui.switchRow(
            muxCard, "启用 Mux",
            "多个连接共用一条到节点的连接，打开网页少几次握手；可能不稳定。只对 VLESS / VMess 生效，xhttp 节点不用（它有自己的 xmux），有 flow 的节点只复用 UDP。",
            old.mux,
        )
        val muxConcurrency = ui.field(muxCard, "TCP 子连接数（-1 至 1024）", old.muxConcurrency.toString(), "8", ProxyUi.Kind.NUMBER)
        val xudpConcurrency = ui.field(muxCard, "XUDP 子连接数（-1 至 1024）", old.muxXudpConcurrency.toString(), "8", ProxyUi.Kind.NUMBER)
        val xudpQuic = ui.choiceRow(muxCard, "QUIC（UDP 443）处理方式", opts(XrayCoreOptions.XUDP_QUIC), old.muxXudpQuic)

        val dnsCard = ui.section(c, "DNS")
        val remoteDns = ui.field(
            dnsCard, "远程 DNS（经节点）", oldDoh, XrayConfig.DEFAULT_DOH, ProxyUi.Kind.URI,
            "留空用 ${XrayConfig.DEFAULT_DOH}。CF Worker 类节点连不了 Cloudflare 的 IP，别用 1.1.1.1。",
        )
        val domesticDns = ui.field(dnsCard, "直连 DNS（国内域名）", old.domesticDns, XrayCoreOptions.DEFAULT_DOMESTIC_DNS, ProxyUi.Kind.URI)
        val hosts = ui.field(dnsCard, "DNS 主机映射", old.hosts, "nas.home:192.168.0.2\nexample.com:1.2.3.4", ProxyUi.Kind.MULTI, "domain:地址，逗号或换行分隔。")
        val serveStale = ui.switchRow(dnsCard, "乐观缓存", "过期的缓存先拿来用，后台再刷新，打开网页更快。", old.serveStale)
        val parallel = ui.switchRow(dnsCard, "并行查询", "同时问多个 DNS，用最快的回答。", old.parallelQuery)

        val testCard = ui.section(c, "测速")
        val testUrl = ui.field(testCard, "真连接测速 URL", old.delayTestUrl, XrayCoreOptions.DEFAULT_DELAY_TEST_URL, ProxyUi.Kind.URI)
        val concurrency = ui.field(testCard, "同时测几个节点（1-16）", old.testConcurrency.toString(), "3", ProxyUi.Kind.NUMBER)

        val subCard = ui.section(c, "订阅")
        val autoTest = ui.switchRow(subCard, "更新订阅后自动测试", "在代理设置页里更新时生效，节点多时较慢。", old.autoTestAfterUpdate)
        val autoSort = ui.switchRow(subCard, "测试后自动排序", null, old.autoSortAfterTest)
        val autoRemove = ui.switchRow(subCard, "测试后自动删除无效节点", "删除的节点下次更新订阅时会回来；当前使用的节点不删。", old.autoRemoveInvalidAfterTest)

        val other = ui.section(c, "其他")
        val logLevel = ui.choiceRow(other, "日志级别", opts(XrayCoreOptions.LOG_LEVELS), old.logLevel)

        page.onClosed = {
            val problems = mutableListOf<String>()
            val range = Regex("""^\d+(-\d+)?$""")
            fun rangeOr(f: ProxyUi.Field, def: String, name: String) =
                f.value.ifEmpty { def }.let { if (range.matches(it)) it else { problems += name; def } }
            val dohText = remoteDns.value.let {
                val ok = it.isEmpty() || listOf("https://", "https+local://", "tcp://", "quic+local://").any { p -> it.startsWith(p) }
                if (ok) it else { problems += "远程 DNS"; oldDoh }
            }
            val url = testUrl.value.ifEmpty { XrayCoreOptions.DEFAULT_DELAY_TEST_URL }.let {
                if (SocksProbe.parseUrl(it) != null) it else { problems += "测速 URL"; old.delayTestUrl }
            }
            val d = XrayCoreOptions()
            val updated = XrayCoreOptions(
                fragment = fragment.isChecked,
                fragmentPackets = packets.value,
                fragmentLength = rangeOr(length, d.fragmentLength, "分片长度"),
                fragmentInterval = rangeOr(interval, d.fragmentInterval, "分片间隔"),
                fragmentMaxSplit = rangeOr(maxSplit, d.fragmentMaxSplit, "分片数"),
                mux = mux.isChecked,
                muxConcurrency = muxConcurrency.value.toIntOrNull()?.coerceIn(-1, 1024) ?: d.muxConcurrency,
                muxXudpConcurrency = xudpConcurrency.value.toIntOrNull()?.coerceIn(-1, 1024) ?: d.muxXudpConcurrency,
                muxXudpQuic = xudpQuic.value,
                domesticDns = domesticDns.value.ifEmpty { XrayCoreOptions.DEFAULT_DOMESTIC_DNS },
                hosts = hosts.value,
                serveStale = serveStale.isChecked,
                parallelQuery = parallel.isChecked,
                delayTestUrl = url,
                testConcurrency = concurrency.value.toIntOrNull()?.coerceIn(1, 16) ?: d.testConcurrency,
                logLevel = logLevel.value,
                autoTestAfterUpdate = autoTest.isChecked,
                autoSortAfterTest = autoSort.isChecked,
                autoRemoveInvalidAfterTest = autoRemove.isChecked,
            )
            if (problems.isNotEmpty()) ui.toast("格式不对，已保留原值：" + problems.joinToString("、"), long = true)
            settings.goxXrayCore = updated.toJson()
            settings.goxXrayDoh = dohText
            if (updated != old || dohText != oldDoh) onSaved()
        }
        page.show()
    }
}
