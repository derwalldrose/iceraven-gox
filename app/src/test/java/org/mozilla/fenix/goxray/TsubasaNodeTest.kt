/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TsubasaNodeTest {
    @Test
    fun parsesLinkWithDefaults() {
        val n = TsubasaNode.parse("tsubasa://p%40ss%3Aw0rd@23.80.90.243:15310#lax")
        assertEquals("23.80.90.243", n.host)
        assertEquals(15310, n.port)
        assertEquals("p@ss:w0rd", n.password)
        assertEquals(TsubasaNode.DEFAULT_ADDR, n.addr)
        assertEquals(TsubasaNode.DEFAULT_PATHS, n.paths)
        assertEquals("lax", n.name)
        assertEquals("lax", XrayConfig.nameOf("tsubasa://p@23.80.90.243:15310#lax"))
    }

    @Test
    fun parsesOptions() {
        val n = TsubasaNode.parse("tsubasa://pw@[2607:f5b4::6d6]:15311?addr=10.9.0.7%2F24&paths=2")
        assertEquals("2607:f5b4::6d6", n.host)
        assertEquals("10.9.0.7/24", n.addr)
        assertEquals(2, n.paths)
    }

    @Test
    fun rejectsBadLinks() {
        for (bad in listOf(
            "tsubasa://1.2.3.4:15310",
            "tsubasa://pw@1.2.3.4:15310?addr=10.9.0.3",
            "tsubasa://pw@1.2.3.4:15310?addr=10.9.0.0/24",
            "tsubasa://pw@1.2.3.4:15310?addr=10.9.0.255/24",
            "tsubasa://pw@1.2.3.4:15310?addr=10.9.0.3/31",
            "tsubasa://pw@1.2.3.4:15310?paths=0",
            "tsubasa://pw@1.2.3.4:15310?paths=9",
        )) {
            try {
                TsubasaNode.parse(bad)
                fail("accepted $bad")
            } catch (e: IllegalArgumentException) {
                assertNotNull(e.message)
            }
        }
        assertNull(TsubasaNode.addrProblem("10.9.0.3/24"))
    }

    @Test
    fun tomlHasNoPasswordAndListensOnLoopback() {
        val n = TsubasaNode.parse("tsubasa://secret%22pw@lax.example:15310?addr=10.9.0.3/24&paths=4#lax")
        val t = n.toml("23.80.90.243", 40123)
        assertFalse(t.contains("secret"))
        assertTrue(t.contains("exits = [\"server=23.80.90.243:15310\"]"))
        assertTrue(t.contains("socks-listen = \"127.0.0.1:40123\""))
        assertTrue(t.contains("tun-addr = \"10.9.0.3/24\""))
        assertTrue(t.contains("paths = 4"))
        assertTrue(t.contains("[streams]\ntcp = true"))
        assertTrue(t.contains("[fec]\nenabled = true"))
        assertTrue(t.contains("[obfs]\nenabled = true"))
        assertTrue(t.contains("china-direct = false"))
        assertTrue(n.toml("2607:f5b4::6d6", 1).contains("server=[2607:f5b4::6d6]:15310"))
    }

    @Test
    fun keySeparatesClients() {
        val a = TsubasaNode.parse("tsubasa://pw@1.2.3.4:15310#a")
        assertEquals(a.key, TsubasaNode.parse("tsubasa://pw@1.2.3.4:15310#renamed").key)
        assertNotEquals(a.key, TsubasaNode.parse("tsubasa://pw@1.2.3.4:15310?addr=10.9.0.4/24").key)
        assertNotEquals(a.key, TsubasaNode.parse("tsubasa://pw2@1.2.3.4:15310").key)
    }

    @Test
    fun outboundOnlyValidatesAndFormRoundTrips() {
        val link = "tsubasa://pw@1.2.3.4:15310?addr=10.9.0.3%2F24&paths=4#o1"
        val out = XrayConfig.outbound(link)
        assertEquals("socks", out.getString("protocol"))
        assertEquals(1, out.getJSONObject("settings").getJSONArray("servers").getJSONObject(0).getInt("port"))
        try {
            XrayConfig.outbound("tsubasa://1.2.3.4:15310")
            fail("no password accepted")
        } catch (e: IllegalArgumentException) {
            assertEquals("密码不能为空", e.message)
        }
        val node = NodeLink.fromLink(link)
        assertEquals("pw", node[NodeLink.PASSWORD])
        assertEquals("10.9.0.3/24", node["addr"])
        val back = TsubasaNode.parse(NodeLink.toLink(node))
        assertEquals(TsubasaNode.parse(link), back)
    }
}
