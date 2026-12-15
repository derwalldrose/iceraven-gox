/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import android.app.Dialog
import android.content.Context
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
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import org.mozilla.fenix.ext.components

/** v2rayNG-style "设置" page: TLS fragment, Mux, DNS, latency test, log level. Saved on close. */
object XrayCorePage {
    @Suppress("LongMethod")
    fun show(context: Context, onSaved: () -> Unit) {
        val settings = context.components.settings
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val bg = XraySettingsDialog.color(context, android.R.attr.colorBackground, Color.WHITE)
        val textPrimary = XraySettingsDialog.color(context, android.R.attr.textColorPrimary, Color.BLACK)
        val textSecondary = XraySettingsDialog.color(context, android.R.attr.textColorSecondary, Color.GRAY)
        val old = XrayController.core(settings)
        val oldDoh = settings.goxXrayDoh
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), dp(24))
        }
        fun header(text: String) = content.addView(TextView(context).apply {
            this.text = text
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(textSecondary)
            setPadding(0, dp(18), 0, dp(2))
        }, lp)
        fun note(text: String) = content.addView(TextView(context).apply {
            this.text = text
            textSize = 12f
            setTextColor(textSecondary)
        }, lp)
        fun check(title: String, value: Boolean, summary: String = ""): CheckBox {
            val box = CheckBox(context).apply {
                text = title
                isChecked = value
                setTextColor(textPrimary)
            }
            content.addView(box, lp)
            if (summary.isNotEmpty()) note(summary)
            return box
        }
        fun field(title: String, value: String, hint: String = "", number: Boolean = false, multi: Boolean = false): EditText {
            content.addView(TextView(context).apply {
                text = title
                textSize = 12f
                setTextColor(textSecondary)
                setPadding(0, dp(8), 0, 0)
            }, lp)
            return EditText(context).apply {
                this.hint = hint
                setText(value)
                textSize = 14f
                inputType = when {
                    number -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED
                    multi -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                    else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                }
                if (multi) maxLines = 6 else isSingleLine = true
                content.addView(this, lp)
            }
        }
        fun choice(title: String, options: List<String>, value: String): Spinner {
            content.addView(TextView(context).apply {
                text = title
                textSize = 12f
                setTextColor(textSecondary)
                setPadding(0, dp(8), 0, 0)
            }, lp)
            return Spinner(context).apply {
                adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, options)
                setSelection(options.indexOf(value).coerceAtLeast(0))
                content.addView(this, lp)
            }
        }
        fun Spinner.value(options: List<String>) = options[selectedItemPosition.coerceIn(0, options.lastIndex)]

        header("TLS 分片（Fragment）")
        val fragment = check("启用分片", old.fragment, "把 TLS 握手拆成小片分开发，可绕过按 SNI 的阻断。对 TLS / REALITY 节点生效（REALITY 自动用 1-3）。")
        val packets = choice("分片的数据包", XrayCoreOptions.FRAGMENT_PACKETS, old.fragmentPackets)
        val length = field("分片长度（字节，范围）", old.fragmentLength, "50-100")
        val interval = field("分片间隔（毫秒，范围）", old.fragmentInterval, "10-20")
        val maxSplit = field("最多分成几片", old.fragmentMaxSplit, "10")

        header("Mux 多路复用")
        val mux = check("启用 Mux", old.mux, "多个连接共用一条到节点的连接，打开网页少几次握手；可能不稳定。只对 VLESS / VMess 生效，xhttp 节点不用（它有自己的 xmux），有 flow 的节点只复用 UDP。")
        val muxConcurrency = field("TCP 子连接数（-1 至 1024）", old.muxConcurrency.toString(), "8", number = true)
        val xudpConcurrency = field("XUDP 子连接数（-1 至 1024）", old.muxXudpConcurrency.toString(), "8", number = true)
        val xudpQuic = choice("QUIC（UDP 443）处理方式", XrayCoreOptions.XUDP_QUIC, old.muxXudpQuic)

        header("DNS")
        val remoteDns = field("远程 DNS（经节点），留空用 ${XrayConfig.DEFAULT_DOH}", oldDoh, XrayConfig.DEFAULT_DOH)
        note("CF Worker 类节点连不了 Cloudflare 的 IP，别用 1.1.1.1。")
        val domesticDns = field("直连 DNS（国内域名）", old.domesticDns, XrayCoreOptions.DEFAULT_DOMESTIC_DNS)
        val hosts = field("DNS 主机映射（domain:地址，逗号或换行分隔）", old.hosts, "nas.home:192.168.0.2\nexample.com:1.2.3.4", multi = true)
        val serveStale = check("乐观缓存（serveStale）", old.serveStale, "过期的缓存先拿来用，后台再刷新，打开网页更快。")
        val parallel = check("并行查询", old.parallelQuery, "同时问多个 DNS，用最快的回答。")

        header("测速")
        val testUrl = field("真连接测速 URL", old.delayTestUrl, XrayCoreOptions.DEFAULT_DELAY_TEST_URL)
        val concurrency = field("同时测几个节点（1-16）", old.testConcurrency.toString(), "3", number = true)

        header("订阅")
        val autoTest = check("更新订阅后自动测试", old.autoTestAfterUpdate, "在 Xray 页里更新时生效，节点多时较慢。")
        val autoSort = check("测试后自动排序", old.autoSortAfterTest)
        val autoRemove = check("测试后自动删除无效节点", old.autoRemoveInvalidAfterTest, "删除的节点下次更新订阅时会回来；当前使用的节点不删。")

        header("其他")
        val logLevel = choice("Xray 日志级别", XrayCoreOptions.LOG_LEVELS, old.logLevel)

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
                text = "Xray 设置"
                textSize = 20f
                setTextColor(textPrimary)
                setPadding(dp(8), 0, 0, 0)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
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
        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(bg))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        dialog.setOnDismissListener {
            fun t(e: EditText) = e.text.toString().trim()
            val problems = mutableListOf<String>()
            val range = Regex("""^\d+(-\d+)?$""")
            fun rangeOr(e: EditText, def: String, name: String) = t(e).ifEmpty { def }.let { if (range.matches(it)) it else { problems += name; def } }
            val dohText = t(remoteDns).let {
                if (it.isEmpty() || it.startsWith("https://") || it.startsWith("https+local://") || it.startsWith("tcp://") || it.startsWith("quic+local://")) it else { problems += "远程 DNS"; oldDoh }
            }
            val url = t(testUrl).ifEmpty { XrayCoreOptions.DEFAULT_DELAY_TEST_URL }.let {
                if (SocksProbe.parseUrl(it) != null) it else { problems += "测速 URL"; old.delayTestUrl }
            }
            val d = XrayCoreOptions()
            val updated = XrayCoreOptions(
                fragment = fragment.isChecked,
                fragmentPackets = packets.value(XrayCoreOptions.FRAGMENT_PACKETS),
                fragmentLength = rangeOr(length, d.fragmentLength, "分片长度"),
                fragmentInterval = rangeOr(interval, d.fragmentInterval, "分片间隔"),
                fragmentMaxSplit = rangeOr(maxSplit, d.fragmentMaxSplit, "分片数"),
                mux = mux.isChecked,
                muxConcurrency = t(muxConcurrency).toIntOrNull()?.coerceIn(-1, 1024) ?: d.muxConcurrency,
                muxXudpConcurrency = t(xudpConcurrency).toIntOrNull()?.coerceIn(-1, 1024) ?: d.muxXudpConcurrency,
                muxXudpQuic = xudpQuic.value(XrayCoreOptions.XUDP_QUIC),
                domesticDns = t(domesticDns).ifEmpty { XrayCoreOptions.DEFAULT_DOMESTIC_DNS },
                hosts = t(hosts),
                serveStale = serveStale.isChecked,
                parallelQuery = parallel.isChecked,
                delayTestUrl = url,
                testConcurrency = t(concurrency).toIntOrNull()?.coerceIn(1, 16) ?: d.testConcurrency,
                logLevel = logLevel.value(XrayCoreOptions.LOG_LEVELS),
                autoTestAfterUpdate = autoTest.isChecked,
                autoSortAfterTest = autoSort.isChecked,
                autoRemoveInvalidAfterTest = autoRemove.isChecked,
            )
            if (problems.isNotEmpty()) {
                Toast.makeText(context, "格式不对，已保留原值：" + problems.joinToString("、"), Toast.LENGTH_LONG).show()
            }
            settings.goxXrayCore = updated.toJson()
            settings.goxXrayDoh = dohText
            if (updated != old || dohText != oldDoh) onSaved()
        }
        dialog.show()
    }
}
