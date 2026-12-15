/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Subscriptions, policy groups and proxy chains, like v2rayNG's. Pure Kotlin (org.json only).
 *
 * All nodes stay in one list (one link per line). A subscription remembers which links it
 * added, so a node's group is the subscription that lists it, or "手动" otherwise. Policy groups
 * (`group://`) and chains (`chain://`) are entries in the same list that refer to other nodes.
 */
object XrayProfiles {
    /** Group id for nodes not added by a subscription. */
    const val MANUAL = "_manual"
    const val GROUP_SCHEME = "group://"
    const val CHAIN_SCHEME = "chain://"

    /** Xray balancer strategies with v2rayNG's names. */
    val STRATEGIES = linkedMapOf(
        "leastPing" to "最低延迟（leastPing）",
        "leastLoad" to "最稳定（leastLoad）",
        "random" to "随机（random）",
        "roundRobin" to "轮询（roundRobin）",
    )

    data class Subscription(
        val id: String,
        var name: String,
        var url: String,
        var enabled: Boolean = true,
        /** Update automatically when the browser comes to the foreground and this many minutes have passed. */
        var autoUpdate: Boolean = false,
        var intervalMinutes: Int = 1440,
        /** Fetch through the running node (falls back to direct when Xray is off). */
        var viaProxy: Boolean = true,
        var updatedAt: Long = 0,
        /** "已用 1.2 GB / 共 100 GB · 2027-01-01 到期", from the `subscription-userinfo` header. */
        var info: String = "",
        var lastError: String = "",
        var links: List<String> = emptyList(),
    ) {
        fun due(now: Long): Boolean = enabled && autoUpdate && now - updatedAt >= intervalMinutes.coerceAtLeast(15) * 60_000L
    }

    // ---- subscriptions storage ----

    fun loadSubs(json: String): MutableList<Subscription> {
        val array = runCatching { JSONArray(json) }.getOrNull() ?: return mutableListOf()
        return (0 until array.length()).mapNotNull { array.optJSONObject(it) }.mapNotNull { o ->
            val id = o.optString("id").ifBlank { return@mapNotNull null }
            val links = o.optJSONArray("links")?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() } }.orEmpty()
            Subscription(
                id = id,
                name = o.optString("name"),
                url = o.optString("url"),
                enabled = o.optBoolean("enabled", true),
                autoUpdate = o.optBoolean("autoUpdate", false),
                intervalMinutes = o.optInt("interval", 1440).coerceAtLeast(15),
                viaProxy = o.optBoolean("viaProxy", true),
                updatedAt = o.optLong("updatedAt", 0),
                info = o.optString("info"),
                lastError = o.optString("lastError"),
                links = links,
            )
        }.toMutableList()
    }

    fun saveSubs(subs: List<Subscription>): String {
        val array = JSONArray()
        subs.forEach { s ->
            array.put(
                JSONObject().put("id", s.id).put("name", s.name).put("url", s.url).put("enabled", s.enabled)
                    .put("autoUpdate", s.autoUpdate).put("interval", s.intervalMinutes).put("viaProxy", s.viaProxy)
                    .put("updatedAt", s.updatedAt).put("info", s.info).put("lastError", s.lastError)
                    .put("links", JSONArray(s.links)),
            )
        }
        return array.toString()
    }

    fun newId(): String = "s" + java.lang.Long.toString(System.currentTimeMillis(), 36) + (100..999).random()

    /** The id of the subscription that added [link], or [MANUAL]. */
    fun groupOf(link: String, subs: List<Subscription>): String = subs.firstOrNull { link in it.links }?.id ?: MANUAL

    /** Result of replacing a subscription's nodes. */
    data class Merge(val nodes: List<String>, val selected: Int, val added: Int, val removed: Int)

    /**
     * Replaces the nodes [sub] added before with [fresh], in the same place in the list. Links that
     * already exist elsewhere are not added twice. The selected node stays selected when it is
     * still there; if it was one of the replaced ones, the first new node is selected.
     */
    fun merge(nodes: List<String>, selected: Int, sub: Subscription, fresh: List<String>): Merge {
        val selectedLink = nodes.getOrNull(selected)
        val old = sub.links.toSet()
        val at = nodes.indexOfFirst { it in old }.let { if (it < 0) nodes.size else it }
        val before = nodes.take(at).filter { it !in old }
        val after = nodes.drop(at).filter { it !in old }
        val keep = (before + after).toSet()
        val added = fresh.distinct().filter { it !in keep }
        val result = before + added + after
        sub.links = added
        val newSelected =
            when {
                selectedLink != null && selectedLink in result -> result.indexOf(selectedLink)
                selectedLink != null && selectedLink in old && added.isNotEmpty() -> before.size
                else -> selected.coerceIn(0, maxOf(0, result.lastIndex))
            }
        return Merge(result, newSelected, added.count { it !in old }, old.count { it !in added.toSet() })
    }

    /** Removes [sub]'s nodes from the list, keeping the selection on the same node when possible. */
    fun removeSub(nodes: List<String>, selected: Int, sub: Subscription): Pair<List<String>, Int> {
        val selectedLink = nodes.getOrNull(selected)
        val result = nodes.filter { it !in sub.links.toSet() }
        return result to (result.indexOf(selectedLink).takeIf { it >= 0 } ?: 0)
    }

    /** `upload=1; download=2; total=3; expire=1700000000` -> a short Chinese summary. */
    fun userInfo(header: String?): String {
        if (header.isNullOrBlank()) return ""
        val v = header.split(';').associate { it.substringBefore('=').trim().lowercase() to it.substringAfter('=', "").trim() }
        fun num(k: String) = v[k]?.toDoubleOrNull()
        val used = (num("upload") ?: 0.0) + (num("download") ?: 0.0)
        val parts = mutableListOf<String>()
        val total = num("total")
        if (total != null && total > 0) parts += "已用 ${size(used)} / 共 ${size(total)}" else if (used > 0) parts += "已用 ${size(used)}"
        num("expire")?.takeIf { it > 0 }?.let { parts += SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(it.toLong() * 1000)) + " 到期" }
        return parts.joinToString(" · ")
    }

    private fun size(bytes: Double): String =
        when {
            bytes >= 1e12 -> "%.1f TB".format(bytes / 1e12)
            bytes >= 1e9 -> "%.1f GB".format(bytes / 1e9)
            else -> "%.0f MB".format(bytes / 1e6)
        }

    /** Whether [text] looks like a subscription address rather than a node link. */
    fun looksLikeSubscription(text: String): Boolean {
        val t = text.trim()
        if (t.contains('\n') || t.contains(' ')) return false
        if (!t.startsWith("http://", true) && !t.startsWith("https://", true)) return false
        val rest = t.substringAfter("://")
        if (rest.contains('#')) return false
        // http(s) proxy links are host:port with nothing after; subscriptions have a path or query.
        val afterHost = rest.substringAfter('/', "")
        return afterHost.isNotEmpty() || rest.contains('?')
    }

    // ---- policy groups and chains ----

    fun isComposite(link: String): Boolean =
        link.startsWith(GROUP_SCHEME, true) || link.startsWith(CHAIN_SCHEME, true)

    data class Group(
        var name: String = "策略组",
        var strategy: String = "leastPing",
        /** "" = all nodes, [MANUAL], or a subscription id. */
        var source: String = "",
        /** Regular expression on node names; empty matches all. */
        var filter: String = "",
        /** Probe interval, Xray duration like `3m`. */
        var interval: String = "3m",
    )

    data class Chain(
        var name: String = "链式代理",
        /** Node names in connection order: the first is dialled first, the last is the exit. */
        var hops: List<String> = emptyList(),
    )

    private fun query(link: String): Pair<Map<String, String>, String> {
        val body = link.substringAfter("://")
        val name = decode(body.substringAfter('#', ""))
        val q = body.substringBefore('#').substringAfter('?', "").split('&').filter { it.contains('=') }
            .associate { decode(it.substringBefore('=')) to decode(it.substringAfter('=')) }
        return q to name
    }

    fun parseGroup(link: String): Group {
        val (q, name) = query(link)
        return Group(
            name = name.ifBlank { "策略组" },
            strategy = q["strategy"]?.takeIf { it in STRATEGIES } ?: "leastPing",
            source = q["sub"].orEmpty(),
            filter = q["filter"].orEmpty(),
            interval = q["interval"]?.takeIf { DURATION.matches(it) } ?: "3m",
        )
    }

    fun groupLink(g: Group): String {
        val q = linkedMapOf("strategy" to g.strategy)
        if (g.source.isNotEmpty()) q["sub"] = g.source
        if (g.filter.isNotEmpty()) q["filter"] = g.filter
        if (g.interval != "3m") q["interval"] = g.interval
        return GROUP_SCHEME + "?" + q.entries.joinToString("&") { enc(it.key) + "=" + enc(it.value) } + "#" + enc(g.name)
    }

    fun parseChain(link: String): Chain {
        val (q, name) = query(link)
        return Chain(name.ifBlank { "链式代理" }, q["hops"].orEmpty().split(',').filter { it.isNotEmpty() }.map { decode(it) })
    }

    fun chainLink(c: Chain): String =
        CHAIN_SCHEME + "?hops=" + enc(c.hops.joinToString(",") { enc(it) }) + "#" + enc(c.name)

    val DURATION = Regex("""^[1-9]\d*(ms|s|m|h)$""")

    /** Validates [link] when it is a group or chain; returns an error or null. */
    fun validate(link: String): String? =
        when {
            link.startsWith(GROUP_SCHEME, true) -> parseGroup(link).let { g ->
                runCatching { if (g.filter.isNotEmpty()) Regex(g.filter) }.exceptionOrNull()?.let { "过滤条件不是合法正则：${it.message}" }
            }
            link.startsWith(CHAIN_SCHEME, true) -> if (parseChain(link).hops.size < 2) "链式代理至少要两个节点" else null
            else -> null
        }

    /** The plain nodes [link] stands for: group members, chain hops in order, or the link itself. */
    fun resolve(link: String, nodes: List<String>, subs: List<Subscription>): List<String> {
        val plain = nodes.filter { !isComposite(it) }
        return when {
            link.startsWith(GROUP_SCHEME, true) -> {
                val g = parseGroup(link)
                val regex = g.filter.takeIf { it.isNotEmpty() }?.let { runCatching { Regex(it) }.getOrNull() }
                plain.filter { n ->
                    (g.source.isEmpty() || groupOf(n, subs) == g.source) &&
                        (g.filter.isEmpty() || (regex?.containsMatchIn(XrayConfig.nameOf(n)) ?: XrayConfig.nameOf(n).contains(g.filter)))
                }
            }
            link.startsWith(CHAIN_SCHEME, true) ->
                parseChain(link).hops.map { name ->
                    plain.firstOrNull { XrayConfig.nameOf(it) == name } ?: throw IllegalArgumentException("链式代理里的节点“$name”不存在")
                }
            else -> listOf(link)
        }
    }

    /** Valid links from pasted text: one per line, or a base64 subscription body. */
    fun parseImport(text: String): Pair<List<String>, List<String>> {
        XrayConfig.wireguardFromConf(text)?.let { return listOf(it) to emptyList() }
        var body = text.trim()
        if (!body.contains("://") && !body.startsWith("{")) {
            body = runCatching { XrayConfig.decodeBase64(body) }.getOrDefault(body)
        }
        val lines = if (body.startsWith("{")) listOf(body.replace("\n", " ")) else body.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val ok = mutableListOf<String>()
        val failed = mutableListOf<String>()
        for (line in lines) {
            if (XrayProfiles.isComposite(line)) {
                val problem = XrayProfiles.validate(line)
                if (problem == null) ok += line else failed += problem
                continue
            }
            runCatching { XrayConfig.outbound(line) }.fold(
                onSuccess = { ok += line },
                onFailure = { failed += (it.message ?: line.take(30)) },
            )
        }
        return ok to failed
    }

    /** [link] with its display name set to [name] (the `#fragment`, vmess `ps`, or a JSON `tag`). */
    fun withName(link: String, name: String): String {
        val t = link.trim()
        return when {
            t == XrayConfig.DIRECT_LINK -> t
            t.startsWith("vmess://", true) -> runCatching {
                val json = JSONObject(XrayConfig.decodeBase64(t.substring(8))).put("ps", name)
                "vmess://" + java.util.Base64.getEncoder().encodeToString(json.toString().toByteArray(Charsets.UTF_8))
            }.getOrDefault(t)
            t.startsWith("{") -> runCatching { JSONObject(t).put("tag", name).toString() }.getOrDefault(t)
            else -> t.substringBefore('#') + "#" + enc(name)
        }
    }

    /**
     * [fresh] links to add after [existing] ones, renamed where a name is already taken: "香港"
     * becomes "香港 2", then "香港 3". So the same node can be imported twice, and every node
     * keeps a unique name and link (chains refer to nodes by name).
     */
    fun uniqueNames(existing: List<String>, fresh: List<String>): List<String> {
        val taken = existing.mapTo(HashSet()) { XrayConfig.nameOf(it) }
        return fresh.map { link ->
            val name = XrayConfig.nameOf(link)
            if (taken.add(name)) return@map link
            val base = Regex("""^(.*) (\d{1,3})$""").find(name)?.groupValues?.get(1) ?: name
            var n = 2
            while ("$base $n" in taken) n++
            val unique = "$base $n"
            taken += unique
            withName(link, unique)
        }
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private fun decode(s: String): String = runCatching { URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") }.getOrDefault(s)
}
