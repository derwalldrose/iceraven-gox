/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EasyTierOptionsTest {
    private val o = EasyTierOptions(
        true, "lyf", "s\"e\\c", "udp://111.119.199.106:11010\n tcp://a.b:11010 ", true, "", "",
        "192.168.9.0/24\n10.1.2.3", 11010, true, false,
    )

    private fun res(name: String) = javaClass.getResource("/goxray/$name")!!.readText()

    @Test
    fun jsonRoundTrip() {
        assertEquals(o, EasyTierOptions.fromJson(o.toJson()))
        assertEquals(EasyTierOptions(), EasyTierOptions.fromJson("x"))
    }

    @Test
    fun validate() {
        assertNull(o.validate())
        assertNotNull(o.copy(peers = "1.2.3.4:11010").validate())
        assertNotNull(o.copy(dhcp = false, ipv4 = "10.144.144.300/24").validate())
        assertNull(o.copy(dhcp = false, ipv4 = "10.144.144.5/24").validate())
    }

    @Test
    fun networksAndNames() {
        assertEquals("10.144.144.0/24", EasyTierOptions.network("10.144.144.7/24"))
        assertEquals("10.1.2.3/32", EasyTierOptions.network("10.1.2.3"))
        assertNull(EasyTierOptions.network("1.2.3/8"))
        assertEquals(listOf("192.168.9.0/24", "10.1.2.3/32"), o.routeList())
        assertEquals("n100-box-1", EasyTierOptions.dnsLabel("N100 Box_1"))
        assertEquals("", EasyTierOptions.dnsLabel("测试"))
    }

    @Test
    fun tomlHasNoTunAndSocks() {
        val t = o.toml(18080, "gox-emu")
        assertTrue(t.contains("no_tun = true"))
        assertTrue(t.contains("socks5_proxy = \"socks5://127.0.0.1:18080\""))
        assertTrue(t.contains("network_secret = \"s\\\"e\\\\c\""))
    }

    @Test
    fun parseStatus() {
        val st = EasyTierOptions.parseStatus(res("easytier-peer.json"), res("easytier-route.json"), res("easytier-node.json"))
        assertEquals("10.144.0.2/16", st.myIpv4)
        assertEquals(listOf("10.144.0.0/16", "172.31.9.0/24"), st.routes)
        assertEquals(mapOf("b" to "10.144.0.2", "srv" to "10.144.0.1"), st.names)
        assertEquals(2, st.peers.size)
        assertTrue(st.peers[1].isP2p)
        val empty = EasyTierOptions.parseStatus("", "", "")
        assertTrue(empty.peers.isEmpty())
        assertEquals("", empty.myIpv4)
    }

    @Test
    fun xrayRulesForEasyTier() {
        val et = XrayConfig.EasyTierRoute(18080, listOf("10.144.0.0/16", "172.31.9.0/24"), mapOf("srv" to "10.144.0.1"))
        val rules = XrayRouting.preset(XrayRouting.Preset.WHITE)
        val group = XrayProfiles.groupLink(XrayProfiles.Group("g", "leastPing", "", "", "3m"))
        for ((link, members) in listOf(
            XrayConfig.DIRECT_LINK to emptyList(),
            "socks://127.0.0.1:1#n" to emptyList(),
            group to listOf("socks://127.0.0.1:1#a", "socks://127.0.0.1:2#b"),
        )) {
            val c = XrayConfig.build(link, XrayConfig.Options(10800, "u", "p", rules = rules, members = members, easyTier = et))
            val r = c.getJSONObject("routing").getJSONArray("rules").getJSONObject(2)
            assertEquals(link, "easytier", r.optString("outboundTag"))
            assertEquals(2, r.getJSONArray("ip").length())
            assertEquals("10.144.0.1", c.getJSONObject("dns").getJSONObject("hosts").optString("srv.et.net"))
        }
        val d = XrayConfig.build(XrayConfig.DIRECT_LINK, XrayConfig.Options(10800, "u", "p"))
        assertEquals("freedom", d.getJSONArray("outbounds").getJSONObject(0).optString("protocol"))
        assertFalse(d.toString().contains("easytier"))
    }
}
