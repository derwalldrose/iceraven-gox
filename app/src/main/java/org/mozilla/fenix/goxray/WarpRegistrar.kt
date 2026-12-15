/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale

/**
 * Registers a free Cloudflare WARP device and enrolls a MASQUE key, like usque / Throne, and
 * returns a `masque://` link for Xray. Pure JVM (org.json and java.security).
 */
object WarpRegistrar {
    private const val API = "https://api.cloudflareclient.com/v0a4471"
    private val HEADERS = mapOf(
        "User-Agent" to "WARP for Android",
        "CF-Client-Version" to "a-6.35-4471",
        "Content-Type" to "application/json; charset=UTF-8",
    )

    /** [http] sends (method, url, headers, body) and returns the response. */
    fun registerMasque(name: String = "WARP MASQUE", http: (String, String, Map<String, String>, ByteArray?) -> SocksHttp.Response): String {
        val random = SecureRandom()
        val fakeWgKey = ByteArray(32).also { random.nextBytes(it) }
        val serial = ByteArray(8).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val tos = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).format(Date())
        val reg = JSONObject()
            .put("key", Base64.getEncoder().encodeToString(fakeWgKey))
            .put("install_id", "").put("fcm_token", "").put("tos", tos).put("model", "PC")
            .put("serial_number", serial).put("os_version", "").put("key_type", "curve25519")
            .put("tunnel_type", "wireguard").put("locale", "en_US")
        val account = call(http, "POST", "$API/reg", emptyMap(), reg)
        val id = account.optString("id")
        val token = account.optString("token")
        if (id.isBlank() || token.isBlank()) throw IOException("注册 WARP 失败：没有返回设备 ID")

        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"), random)
        val pair = generator.generateKeyPair()
        val enroll = JSONObject()
            .put("key", Base64.getEncoder().encodeToString(pair.public.encoded))
            .put("key_type", "secp256r1")
            .put("tunnel_type", "masque")
        val updated = call(http, "PATCH", "$API/reg/$id", mapOf("Authorization" to "Bearer $token"), enroll)

        val config = updated.optJSONObject("config") ?: throw IOException("注册 WARP 失败：没有返回配置")
        val peer = config.optJSONArray("peers")?.optJSONObject(0) ?: throw IOException("注册 WARP 失败：没有对端")
        val endpoint = peer.optJSONObject("endpoint")?.optString("v4").orEmpty()
        val host = endpoint.substringBeforeLast(':').ifBlank { endpoint }.ifBlank { "162.159.198.1" }
        val serverKey = peer.optString("public_key")
            .replace("-----BEGIN PUBLIC KEY-----", "").replace("-----END PUBLIC KEY-----", "")
            .replace("\n", "").replace("\r", "").trim()
        val v4 = config.optJSONObject("interface")?.optJSONObject("addresses")?.optString("v4").orEmpty()
        if (serverKey.isBlank() || v4.isBlank()) throw IOException("注册 WARP 失败：配置不完整")

        fun enc(v: String) = URLEncoder.encode(v, "UTF-8").replace("+", "%20")
        val privateKey = Base64.getEncoder().encodeToString(pair.private.encoded)
        return "masque://" + enc(privateKey) + "@" + host + ":443?publickey=" + enc(serverKey) +
            "&address=" + enc("$v4/32") + "&sni=" + XrayConfig.WARP_MASQUE_SNI + "#" + enc(name)
    }

    private fun call(
        http: (String, String, Map<String, String>, ByteArray?) -> SocksHttp.Response,
        method: String,
        url: String,
        extra: Map<String, String>,
        body: JSONObject,
    ): JSONObject {
        val r = http(method, url, HEADERS + extra, body.toString().toByteArray(Charsets.UTF_8))
        val json = runCatching { JSONObject(r.text) }.getOrNull()
        if (r.code != 200 || json == null) {
            val reason = json?.optJSONArray("errors")?.optJSONObject(0)?.optString("message") ?: r.text.take(80)
            throw IOException("Cloudflare 返回 ${r.code}：$reason")
        }
        return json
    }
}
