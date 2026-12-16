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
import java.net.URLEncoder

@RunWith(AndroidJUnit4::class)
class XrayConfigTest {
    private val wgKey = "yAnz5TF+lXXJte14tji3zlMNq+hd2rYUIgJBgB3fBmk="
    private val wgPub = "bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo="

    @Test
    fun formRoundTrip() {
        val links = listOf(
            "http://user:pa%3Ass@proxy.example.com:8080#http",
            "https://proxy.example.com:443?sni=proxy.example.com#https",
            "wireguard://${URLEncoder.encode(wgKey, "UTF-8")}@engage.cloudflareclient.com:2408?publickey=${URLEncoder.encode(wgPub, "UTF-8")}" +
                "&address=172.16.0.2%2F32%2C2606%3A4700%3A110%3A8f81%3A%3A2%2F128&reserved=1%2C2%2C3&mtu=1280#wg",
            "wireguard://$wgKey@1.2.3.4:51820?publickey=$wgPub&address=10.0.0.2/32#raw",
            "masque://@m.example.com:443?host=m.example.com&path=%2Fmasque#mq",
            "vless://b831381d-6324-4d53-ad4f-8cda48b30811@a.example.com:443?security=tls&type=xhttp&path=%2Fx&sni=a.example.com#x",
        )
        for (l in links) {
            val back = NodeLink.toLink(NodeLink.fromLink(l))
            assertTrue(l, XrayConfig.outbound(l).similar(XrayConfig.outbound(back)))
        }
    }

    @Test
    fun wireguardConf() {
        val conf = "[Interface]\nPrivateKey = $wgKey\nAddress = 172.16.0.2/32, 2606:4700::2/128\nMTU = 1280\n\n" +
            "[Peer]\nPublicKey = $wgPub\nAllowedIPs = 0.0.0.0/0\nEndpoint = 162.159.192.1:2408\n"
        val link = XrayConfig.wireguardFromConf(conf)
        assertNotNull(link)
        assertEquals("162.159.192.1", XrayConfig.endpointOf(link!!)?.first)
    }

    @Test
    fun vpnModeConfig() {
        val et = XrayConfig.EasyTierRoute(18080, listOf("10.144.144.0/24"), mapOf("n100" to "10.144.144.200"))
        val link = "vless://b831381d-6324-4d53-ad4f-8cda48b30811@a.example.com:443?security=tls&type=tcp#香港"
        for (l in listOf(link, XrayConfig.DIRECT_LINK)) {
            val cfg = XrayConfig.build(l, XrayConfig.Options(10800, "u", "p", rules = XrayRouting.preset(XrayRouting.Preset.WHITE), easyTier = et, tun = true))
            val r = cfg.getJSONObject("routing").getJSONArray("rules")
            assertEquals("dns-out", r.getJSONObject(2).optString("outboundTag"))
            assertEquals("easytier", r.getJSONObject(3).optString("outboundTag"))
            assertEquals("tun", cfg.getJSONArray("inbounds").getJSONObject(1).optString("protocol"))
        }
        val plain = XrayConfig.build(link, XrayConfig.Options(10800, "u", "p"))
        assertTrue(!plain.toString().contains("tun-in"))
    }

    @Test
    fun nodeInVirtualNetworkDialsThroughEasyTier() {
        val et = XrayConfig.EasyTierRoute(18080, listOf("10.144.144.0/24"), mapOf("n100" to "10.144.144.200"))
        fun dialer(link: String, route: XrayConfig.EasyTierRoute? = et): String {
            val out = XrayConfig.build(link, XrayConfig.Options(10800, "u", "p", easyTier = route)).getJSONArray("outbounds").getJSONObject(0)
            return out.optJSONObject("streamSettings")?.optJSONObject("sockopt")?.optString("dialerProxy").orEmpty()
        }
        assertEquals("easytier", dialer("socks://10.144.144.200:11083#home"))
        assertEquals("easytier", dialer("socks://n100.et.net:11083#home"))
        assertEquals("", dialer("socks://192.168.0.200:11083#lan"))
        assertEquals("", dialer("socks://10.144.144.200:11083#home", route = null))
        assertEquals("", dialer("vless://b831381d-6324-4d53-ad4f-8cda48b30811@a.example.com:443?security=tls&type=tcp#x"))
    }

    @Test
    fun coreOptions() {
        assertEquals("https://m/x", XrayCoreOptions.fromJson(XrayCoreOptions(geoUrl = "https://m/x").toJson()).geoUrl)
        assertEquals(XrayCoreOptions(), XrayCoreOptions.fromJson(""))
    }
}

@RunWith(AndroidJUnit4::class)
class ProxyServiceTest {
    @Test
    fun exitInfoParse() {
        val a = ExitInfo.parse("""{"ip":"104.28.1.1","city":"Los Angeles","country":"US","org":"AS13335 Cloudflare, Inc."}""")!!
        assertEquals("104.28.1.1", a.ip)
        assertEquals("美国", a.country)
        assertEquals("Cloudflare, Inc.", a.org)
        val b = ExitInfo.parse("""{"status":"success","country":"日本","countryCode":"JP","city":"东京","isp":"Akamai","query":"1.1.1.2"}""")!!
        assertEquals("1.1.1.2", b.ip)
        assertEquals("东京", b.city)
        val c = ExitInfo.parse("""{"ip":"2.2.2.2","country":"Singapore","country_code":"SG","organization":"DigitalOcean"}""")!!
        assertEquals("新加坡", c.country)
        assertNull(ExitInfo.parse("<html>"))
        assertNull(ExitInfo.parse("{}"))
    }

    @Test
    fun exitInfoFallsBack() {
        val tried = mutableListOf<String>()
        val info = ExitInfo.lookup { url ->
            tried += url
            if (url.contains("ipinfo")) 403 to "" else 200 to """{"status":"success","countryCode":"US","query":"9.9.9.9"}"""
        }
        assertEquals("9.9.9.9", info.ip)
        assertEquals(2, tried.size)
    }

    @Test
    fun serviceOptions() {
        val o = ProxyServiceOptions(true, true, ProxyServiceOptions.APPS_INCLUDE, setOf("com.a", "com.b"))
        assertEquals(o, ProxyServiceOptions.fromJson(o.toJson()))
        assertEquals(ProxyServiceOptions(), ProxyServiceOptions.fromJson(""))
        assertNotNull(o.copy(apps = emptySet()).vpnProblem())
        assertNull(o.vpnProblem())
        assertNull(ProxyServiceOptions(vpn = true).vpnProblem())
    }
}
