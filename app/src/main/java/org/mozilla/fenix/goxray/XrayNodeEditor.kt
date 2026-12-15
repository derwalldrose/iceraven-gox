/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import android.content.Context
import android.content.DialogInterface
import android.graphics.Color
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** v2rayNG-style node form: fields per protocol, transport and TLS/REALITY; saves back to a share link. */
object XrayNodeEditor {
    private const val NAME = "_name"
    private const val HOST = "_host"
    private const val PORT = "_port"

    private val FLOWS = listOf("" to "无", "xtls-rprx-vision" to "xtls-rprx-vision", "xtls-rprx-vision-udp443" to "xtls-rprx-vision-udp443")
    private val VMESS_CIPHERS = listOf("" to "auto", "aes-128-gcm", "chacha20-poly1305", "none", "zero").map { it.pair() }
    private val SS_METHODS = listOf(
        "aes-128-gcm", "aes-256-gcm", "chacha20-ietf-poly1305", "xchacha20-ietf-poly1305",
        "2022-blake3-aes-128-gcm", "2022-blake3-aes-256-gcm", "2022-blake3-chacha20-poly1305", "none",
    ).map { it to it }
    private val NETWORKS = listOf("tcp" to "raw (tcp)", "ws" to "ws", "grpc" to "grpc", "xhttp" to "xhttp", "httpupgrade" to "httpupgrade")
    private val HEADER_TYPES = listOf("" to "none", "http" to "http")
    private val XHTTP_MODES = listOf("" to "auto", "packet-up" to "packet-up", "stream-up" to "stream-up", "stream-one" to "stream-one")
    private val GRPC_MODES = listOf("" to "gun", "multi" to "multi")
    private val FINGERPRINTS = listOf("" to "默认", "chrome", "firefox", "safari", "ios", "android", "edge", "360", "qq", "random", "randomized")
        .map { it.pair() }
    private val ALPNS = listOf("" to "默认", "h2", "http/1.1", "h2,http/1.1", "h3", "h3,h2,http/1.1").map { it.pair() }

    @Suppress("UNCHECKED_CAST")
    private fun Any.pair(): Pair<String, String> = if (this is Pair<*, *>) this as Pair<String, String> else (this as String) to this

    /** "手动添加": pick a protocol, then fill the form; or paste a link/JSON. */
    fun add(context: Context, onDone: (String) -> Unit) {
        val labels = NodeLink.PROTOCOLS.values.toList() + "分享链接 / outbound JSON"
        MaterialAlertDialogBuilder(context)
            .setTitle("添加节点")
            .setItems(labels.toTypedArray()) { _, which ->
                val scheme = NodeLink.PROTOCOLS.keys.elementAtOrNull(which)
                if (scheme == null) editRaw(context, "", onDone) else addProtocol(context, scheme, onDone)
            }
            .show()
    }

    /** Empty form for [scheme] with v2rayNG-like defaults. */
    fun addProtocol(context: Context, scheme: String, onDone: (String) -> Unit) {
        val node = NodeLink.Node(scheme, port = if (scheme == "socks") 1080 else 443)
        when (scheme) {
            "vless" -> {
                node["encryption"] = "none"
                node["type"] = "tcp"
                node["security"] = "tls"
                node["fp"] = "chrome"
            }
            "vmess", "trojan" -> {
                node["type"] = "tcp"
                node["security"] = "tls"
            }
            "ss" -> node[NodeLink.METHOD] = "aes-256-gcm"
        }
        form(context, node, onDone)
    }

    /** Opens [link] in the form, or as text when the form cannot represent it (JSON outbounds). */
    fun edit(context: Context, link: String, onDone: (String) -> Unit) {
        if (link.startsWith(XrayProfiles.GROUP_SCHEME, true)) return XrayProfilePages.editGroup(context, link, onDone)
        if (link.startsWith(XrayProfiles.CHAIN_SCHEME, true)) return XrayProfilePages.editChain(context, link, onDone)
        val node = runCatching { NodeLink.fromLink(link) }.getOrNull()
        if (node == null) editRaw(context, link, onDone) else form(context, node, onDone)
    }

    @Suppress("LongMethod")
    private fun form(context: Context, node: NodeLink.Node, onDone: (String) -> Unit) {
        val scheme = node.scheme
        if (scheme == "trojan" && node["security"].isBlank()) node["security"] = "tls"
        node[NAME] = node.name
        node[HOST] = node.host
        node[PORT] = node.port.toString()
        val f = Form(context, node)
        val stream = scheme in setOf("vless", "vmess", "trojan")
        val net = { f.v("type").ifBlank { "tcp" } }
        val sec = { f.v("security") }
        val tlsOn = { stream && sec() in setOf("tls", "reality") }

        f.header("基本")
        f.text("别名", NAME)
        f.text("地址", HOST, "域名或 IP")
        f.text("端口", PORT, number = true)

        f.header(NodeLink.PROTOCOLS.getValue(scheme))
        when (scheme) {
            "vless" -> {
                f.text("用户 ID（UUID）", NodeLink.ID)
                f.choice("流控 flow", "flow", FLOWS)
                f.text("加密 encryption", "encryption", "none")
            }
            "vmess" -> {
                f.text("用户 ID（UUID）", NodeLink.ID)
                f.text("额外 ID（alterId）", NodeLink.ALTER_ID, "0", number = true)
                f.choice("加密方式", NodeLink.CIPHER, VMESS_CIPHERS)
            }
            "trojan", "hysteria2" -> f.text("密码", NodeLink.PASSWORD)
            "ss" -> {
                f.choice("加密方式", NodeLink.METHOD, SS_METHODS)
                f.text("密码", NodeLink.PASSWORD)
            }
            "socks", "http" -> {
                f.text("用户名（可空）", NodeLink.USER)
                f.text("密码（可空）", NodeLink.PASSWORD)
                if (scheme == "http") f.choice("TLS（HTTPS 代理）", "security", listOf("" to "none", "tls" to "tls"))
            }
            "wireguard" -> {
                f.text("私钥（PrivateKey）", NodeLink.SECRET)
                f.text("对端公钥（PublicKey）", "publickey")
                f.text("预共享密钥（可空）", "presharedkey")
                f.text("本机地址（Address，逗号分隔）", "address", "172.16.0.2/32")
                f.text("reserved（如 1,2,3，WARP 用）", "reserved", "0,0,0")
                f.text("MTU", "mtu", "1280", number = true)
                f.note("WireGuard 握手特征明显，国内连境外容易被识别阻断。")
            }
            "masque" -> {
                f.text("私钥（WARP，可空）", NodeLink.SECRET, "base64 的 ECDSA P-256 私钥")
                f.text("对端公钥（WARP，可空）", "publickey")
                f.text("本机地址（WARP）", "address", "172.16.0.2/32")
                f.text("远程 DNS（逗号分隔）", "dns", "1.1.1.1,1.0.0.1")
                f.text("host（可空）", "host")
                f.text("path（可空）", "path")
                f.choice("ALPN", "alpn", listOf("" to "h3（QUIC）", "h2" to "h2（TCP）"))
                f.text("headers（JSON，可空）", "headers", multi = true)
            }
        }

        if (stream) {
            f.header("传输")
            f.choice("传输协议 network", "type", NETWORKS)
            f.choice("伪装类型", "headerType", HEADER_TYPES) { net() in setOf("tcp", "raw") }
            f.text("伪装域名 host", "host", "可空；没填 SNI 时也用作 SNI") { net() != "grpc" }
            f.text("路径 path", "path", "/") { net() in setOf("ws", "xhttp", "httpupgrade") || (net() in setOf("tcp", "raw") && f.v("headerType") == "http") }
            f.choice("xhttp 模式 mode", "mode", XHTTP_MODES) { net() == "xhttp" }
            f.text("xhttp extra（JSON）", "extra", "{\"xmux\":{...}}", multi = true) { net() == "xhttp" }
            f.text("gRPC serviceName", "serviceName") { net() == "grpc" }
            f.text("gRPC authority", "authority", "可空") { net() == "grpc" }
            f.choice("gRPC 模式", "mode", GRPC_MODES) { net() == "grpc" }

            f.header("传输层安全")
            val securities = if (scheme == "vmess") listOf("" to "none", "tls" to "tls") else listOf("" to "none", "tls" to "tls", "reality" to "reality")
            f.choice("security", "security", if (scheme == "trojan") securities.drop(1) + ("none" to "none") else securities)
        } else if (scheme == "hysteria2") {
            f.header("TLS")
        }
        if (scheme == "masque" || scheme == "http") f.header("TLS")
        f.text("SNI", "sni", "空则用伪装域名或地址") { tlsOn() || scheme in setOf("hysteria2", "masque") || (scheme == "http" && f.v("security") == "tls") }
        f.choice("指纹 fingerprint", "fp", FINGERPRINTS) { tlsOn() || (scheme == "masque" && f.v("alpn") == "h2") }
        f.choice("ALPN", "alpn", ALPNS) { (tlsOn() && sec() == "tls") || scheme == "hysteria2" || (scheme == "http" && f.v("security") == "tls") }
        f.text("ECH（echConfigList）", "ech", "如 cloudflare-ech.com+https://dns.alidns.com/dns-query") { (tlsOn() && sec() == "tls") }
        f.text("证书 SHA256（pcs，跳过校验时必填）", "pcs", "可空") { (tlsOn() && sec() == "tls") || scheme in setOf("hysteria2", "masque") || (scheme == "http" && f.v("security") == "tls") }
        f.text("公钥 pbk", "pbk") { tlsOn() && sec() == "reality" }
        f.text("shortId sid", "sid", "可空") { tlsOn() && sec() == "reality" }
        f.text("spiderX spx", "spx", "可空") { tlsOn() && sec() == "reality" }

        val kept = node.fields.keys.filter { it !in f.keys && !it.startsWith("_") }
        if (kept.isNotEmpty()) {
            f.note("其他参数（原样保留）：" + kept.joinToString(", ") { "$it=${node[it]}" })
        }
        val error = f.note("").apply { setTextColor(Color.rgb(0xC6, 0x28, 0x28)); visibility = View.GONE }
        f.update()

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(if (node.name.isBlank()) "编辑节点" else node.name)
            .setView(ScrollView(context).apply { addView(f.layout) })
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("保存", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                f.write()
                node.name = node.fields.remove(NAME).orEmpty()
                node.host = node.fields.remove(HOST).orEmpty().removePrefix("[").removeSuffix("]")
                val port = node.fields.remove(PORT)?.toIntOrNull()
                val problem =
                    when {
                        node.host.isBlank() -> "地址不能为空"
                        port == null || port !in 1..65535 -> "端口无效"
                        scheme in setOf("vless", "vmess") && node[NodeLink.ID].isBlank() -> "用户 ID 不能为空"
                        scheme in setOf("trojan", "hysteria2", "ss") && node[NodeLink.PASSWORD].isBlank() -> "密码不能为空"
                        scheme == "wireguard" && (node[NodeLink.SECRET].isBlank() || node["publickey"].isBlank()) -> "私钥和对端公钥不能为空"
                        else -> null
                    }
                val link = if (problem == null) {
                    node.port = port!!
                    NodeLink.toLink(node)
                } else {
                    null
                }
                val message = problem ?: runCatching { XrayConfig.outbound(link!!) }.exceptionOrNull()?.let { it.message ?: it.toString() }
                if (message != null) {
                    // Put the pseudo fields back so the next attempt starts from the same state.
                    node[NAME] = node.name
                    node[HOST] = node.host
                    node[PORT] = port?.toString().orEmpty()
                    error.text = message
                    error.visibility = View.VISIBLE
                    return@setOnClickListener
                }
                dialog.dismiss()
                onDone(link!!)
            }
        }
        dialog.show()
    }

    /** Plain text editor for a share link or an outbound JSON. */
    fun editRaw(context: Context, link: String, onDone: (String) -> Unit) {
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
            .setTitle(if (link.isEmpty()) "添加节点" else "编辑链接")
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

    /** Builds labelled rows bound to [node] fields; rows hide themselves when their condition is false. */
    private class Form(private val context: Context, private val node: NodeLink.Node) {
        private val density = context.resources.displayMetrics.density
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * density).toInt()
            setPadding(pad, pad / 4, pad, pad / 2)
        }
        private val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        private class Row(val key: String, val view: View, val visible: () -> Boolean, val value: () -> String)
        private val rows = mutableListOf<Row>()
        private val headers = mutableListOf<Pair<TextView, List<Row>>>()
        private var section = mutableListOf<Row>()
        val keys: Set<String> get() = rows.map { it.key }.toSet()

        /** Current value of [key]: the visible control's value, else the stored one. */
        fun v(key: String): String = rows.firstOrNull { it.key == key && it.visible() }?.value?.invoke() ?: node[key]

        fun header(text: String) {
            val view = TextView(context).apply {
                this.text = text
                setPadding(0, (14 * density).toInt(), 0, (2 * density).toInt())
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }
            layout.addView(view, lp)
            section = mutableListOf()
            headers += view to section
        }

        fun note(text: String): TextView = TextView(context).apply {
            this.text = text
            textSize = 12f
            setPadding(0, (8 * density).toInt(), 0, 0)
            this@Form.layout.addView(this, lp)
        }

        private fun row(label: String, control: View): LinearLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, (6 * density).toInt(), 0, 0)
            addView(TextView(context).apply {
                text = label
                textSize = 12f
                alpha = 0.7f
            }, lp)
            addView(control, lp)
            this@Form.layout.addView(this, lp)
        }

        private fun add(key: String, view: View, visible: () -> Boolean, value: () -> String) {
            val r = Row(key, view, visible, value)
            rows += r
            section += r
        }

        fun text(label: String, key: String, hint: String = "", number: Boolean = false, multi: Boolean = false, visible: () -> Boolean = { true }) {
            val input = EditText(context).apply {
                this.hint = hint
                setText(node[key])
                textSize = 15f
                inputType =
                    when {
                        number -> InputType.TYPE_CLASS_NUMBER
                        multi -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                        else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    }
                if (!multi) isSingleLine = true else maxLines = 6
            }
            add(key, row(label, input), visible) { input.text.toString().trim() }
        }

        fun choice(label: String, key: String, options: List<Pair<String, String>>, visible: () -> Boolean = { true }) {
            val current = node[key]
            val all = if (options.any { it.first == current }) options else options + (current to current)
            val spinner = Spinner(context)
            spinner.adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, all.map { it.second })
            spinner.setSelection(all.indexOfFirst { it.first == current }.coerceAtLeast(0))
            spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = update()
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
            add(key, row(label, spinner), visible) { all[spinner.selectedItemPosition.coerceIn(0, all.lastIndex)].first }
        }

        fun update() {
            rows.forEach { it.view.visibility = if (it.visible()) View.VISIBLE else View.GONE }
            headers.forEach { (h, list) -> h.visibility = if (list.isEmpty() || list.any { it.visible() }) View.VISIBLE else View.GONE }
        }

        /** Writes visible rows into the node; known fields whose rows are all hidden are removed. */
        fun write() {
            val visible = rows.filter { it.visible() }
            val values = visible.associate { it.key to it.value() }
            rows.map { it.key }.distinct().forEach { key ->
                node[key] = values[key].orEmpty()
            }
        }
    }
}
