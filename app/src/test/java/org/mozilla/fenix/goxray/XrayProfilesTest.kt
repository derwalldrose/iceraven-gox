/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Base64

@RunWith(AndroidJUnit4::class)
class XrayProfilesTest {
    private val u = "b831381d-6324-4d53-ad4f-8cda48b30811"
    private fun v(n: String, port: Int = 443) = "vless://$u@$n.example.com:$port?security=tls&type=tcp#$n"

    @Test
    fun mergeSubscription() {
        val sub = XrayProfiles.Subscription("s1", "机场", "https://x/sub", links = listOf(v("a"), v("b")))
        var m = XrayProfiles.merge(listOf(v("m1"), v("a"), v("b"), v("m2")), 2, sub, listOf(v("b"), v("c"), v("m2")))
        assertEquals(listOf(v("m1"), v("b"), v("c"), v("m2")), m.nodes)
        assertEquals(1, m.selected)
        assertEquals(listOf(v("b"), v("c")), sub.links)
        m = XrayProfiles.merge(m.nodes, 1, sub, listOf(v("d")))
        assertEquals(listOf(v("m1"), v("d"), v("m2")), m.nodes)
        assertEquals(1, m.selected)
        val other = XrayProfiles.Subscription("s2", "新", "https://y")
        m = XrayProfiles.merge(m.nodes, 0, other, listOf(v("f"), v("g")))
        assertEquals(listOf(v("f"), v("g")), m.nodes.takeLast(2))
        val (left, sel) = XrayProfiles.removeSub(m.nodes, 2, other)
        assertEquals(listOf(v("m1"), v("d"), v("m2")), left)
        assertEquals(2, sel)
        assertEquals(listOf(sub, other), XrayProfiles.loadSubs(XrayProfiles.saveSubs(listOf(sub, other))))
    }

    @Test
    fun groupsAndChains() {
        val g = XrayProfiles.Group("香港组", "leastPing", "s1", "香港|HK", "30s")
        assertEquals(g, XrayProfiles.parseGroup(XrayProfiles.groupLink(g)))
        val c = XrayProfiles.Chain("链", listOf("前置, 1", "落地|x"))
        assertEquals(c, XrayProfiles.parseChain(XrayProfiles.chainLink(c)))
        assertEquals("香港组", XrayConfig.nameOf(XrayProfiles.groupLink(g)))
        assertNotNull(XrayProfiles.validate(XrayProfiles.groupLink(g.copy(filter = "(["))))
        val all = listOf(v("香港01"), v("HK02"), v("日本"), v("m"), XrayProfiles.groupLink(g))
        val s1 = XrayProfiles.Subscription("s1", "x", "u", links = all.take(3))
        assertEquals(all.take(2), XrayProfiles.resolve(XrayProfiles.groupLink(g), all, listOf(s1)))
        assertEquals(listOf(v("m")), XrayProfiles.resolve(XrayProfiles.groupLink(g.copy(source = XrayProfiles.MANUAL, filter = "")), all, listOf(s1)))
        assertEquals(listOf(v("日本"), v("m")), XrayProfiles.resolve(XrayProfiles.chainLink(XrayProfiles.Chain("c", listOf("日本", "m"))), all, listOf(s1)))
    }

    @Test
    fun chainConfig() {
        val cfg = XrayConfig.build(
            XrayProfiles.chainLink(XrayProfiles.Chain("c", listOf("a", "b"))),
            XrayConfig.Options(1080, "u", "p", members = listOf(v("a"), v("b")), core = XrayCoreOptions(fragment = true)),
        )
        val exit = cfg.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("proxy", exit.getString("tag"))
        assertEquals("proxy-c-1", exit.getJSONObject("streamSettings").getJSONObject("sockopt").getString("dialerProxy"))
        assertTrue(!exit.getJSONObject("streamSettings").has("finalmask"))
    }

    @Test
    fun misc() {
        assertEquals(
            "已用 3.0 GB / 共 100.0 GB · 2027-01-01 到期",
            XrayProfiles.userInfo("upload=1000000000; download=2000000000; total=100000000000; expire=1798761600"),
        )
        assertTrue(XrayProfiles.looksLikeSubscription("https://a.com/api/v1/sub?token=x"))
        assertTrue(!XrayProfiles.looksLikeSubscription("http://u:p@1.2.3.4:8080"))
    }

    @Test
    fun withName() {
        val vl = v("香港").replace("#香港", "#香港")
        val vm = "vmess://" + Base64.getEncoder().encodeToString(
            """{"v":"2","ps":"日本","add":"j.example.com","port":"443","id":"$u","net":"tcp"}""".toByteArray(),
        )
        assertEquals("香港 2", XrayConfig.nameOf(XrayProfiles.withName(vl, "香港 2")))
        assertEquals("日本 2", XrayConfig.nameOf(XrayProfiles.withName(vm, "日本 2")))
        assertEquals("vmess", XrayConfig.outbound(XrayProfiles.withName(vm, "日本 2")).optString("protocol"))
        assertEquals("自由 2", XrayConfig.nameOf(XrayProfiles.withName("""{"protocol":"freedom","tag":"自由"}""", "自由 2")))
        assertEquals("1.2.3.4:1080 2", XrayConfig.nameOf(XrayProfiles.withName("socks://1.2.3.4:1080", "1.2.3.4:1080 2")))
    }

    @Test
    fun uniqueNames() {
        val hk = v("香港")
        val existing = listOf(hk, XrayProfiles.withName(hk, "香港 2"), v("日本"))
        val bare = "socks://1.2.3.4:1080"
        val out = XrayProfiles.uniqueNames(existing, listOf(hk, hk, v("日本"), bare, bare))
        assertEquals(listOf("香港 3", "香港 4", "日本 2", "1.2.3.4:1080", "1.2.3.4:1080 2"), out.map { XrayConfig.nameOf(it) })
        assertEquals(existing.size + out.size, (existing + out).toSet().size)
        assertEquals(listOf(hk), XrayProfiles.uniqueNames(listOf(v("日本")), listOf(hk)))
        val year = XrayProfiles.withName(hk, "Srv 2026")
        assertEquals("Srv 2026 2", XrayConfig.nameOf(XrayProfiles.uniqueNames(listOf(year), listOf(year))[0]))
    }

    @Test
    fun parseImport() {
        val (links, failed) = XrayProfiles.parseImport("${v("a")}\n\ntuic://x@h:1#x\n${v("b")}")
        assertEquals(listOf(v("a"), v("b")), links)
        assertEquals(1, failed.size)
        assertNull(XrayProfiles.validate(v("a")))
    }
}
