// SPDX-License-Identifier: GPL-3.0-only
// Adapted from N3urda/hongguoTV 6672b55 via tsukiyo-zero/hongguoTV 0236976; GPL-3.0-only.
package com.hongguotv.core

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

/**
 * v5 协议对拍：载波（AesV3 v5 常量表）与摘要（hashF13 v5 分支）都有独立 SDK 的
 * 合成向量，逐条比对 —— 这两处错一位，服务端就是 200+0 字节，肉眼看不出原因。
 */
class SignerV5Test {
    @Test fun matchesCarrierVectorsAcrossAllFourTimestampVariants() {
        val rows = JSONArray(javaClass.getResource("/signing-v5-carrier.json")!!.readText())
        assertEquals(4, rows.length())
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val actual = AesV3(hex(row.getString("key")), row.getInt("ts"), v5 = true)
                .encrypt(hex(row.getString("source")), hex(row.getString("iv")))
            assertEquals("carrier variant $i", row.getString("encrypted"), actual.hex())
        }
    }

    @Test fun matchesIndependentSdkDigestVectorsAcrossAllTimestampRotations() {
        val vectors = JSONArray(javaClass.getResource("/signing-v5-f13.json")!!.readText())
        val signer = Signer(mobileV5 = true)
        assertEquals(32, vectors.length())
        for (i in 0 until vectors.length()) {
            val row = vectors.getJSONObject(i)
            val result = signer.hashF13(hex(row.getString("query")), hex(row.getString("body")), row.getInt("ts"))
            assertEquals("timestamp class $i", row.getString("digest"), result.copyOf(16).hex())
            assertEquals(20, result.size)
            assertEquals(0x24, result[16].u() and 0x24)
        }
    }

    @Test fun adjustsOnlyTicketAndBindsCompressedBytesAndCurrentIdentity() {
        val body = byteArrayOf(31, -117, 8, 0, 1, 2, 3, 4)
        val first = mapOf(
            "device_id" to "123", "iid" to "456", "cdid" to "synthetic",
            "version_name" to "7.4.3.32", "channel" to "vivo_8662_64",
            "os_version" to "12", "device_type" to "PGT-AN10", "_rticket" to "1800000000000")
        val signer = Signer({ 1800000000000 }, random = { 0.5 }, processNonce = "synthetic", mobileV5 = true)
        for (ts in 1800000000..1800000031) {
            val request = signer.signPlaybackV5("https://example.test/model", first, body, ts.toLong() * 1000)
            val url = request.url.toHttpUrl()
            assertNull(url.queryParameter("ts"))
            first.filterKeys { it != "_rticket" }.forEach { (k, v) -> assertEquals(v, url.queryParameter(k)) }
            assertEquals(0, signer.branch(url.encodedQuery!!, body, ts))
            assertEquals(ts.toString(), request.headers["x-khronos"])
            assertEquals(digest("MD5", body).hex().uppercase(), request.headers["x-ss-stub"])
            assertArrayEquals(body, request.body)
            // v5 只保留三个签名头；旧链路的 argus/ladon/gorgon 是伪造特征。
            assertEquals(
                setOf("x-khronos", "x-helios", "x-medusa", "Content-Type", "x-ss-stub"),
                request.headers.keys)
            // 确定性（固定 random / nonce）：同输入两次必须完全相同。
            val again = signer.signPlaybackV5("https://example.test/model", first, body, ts.toLong() * 1000)
            assertEquals(request.headers["x-medusa"], again.headers["x-medusa"])
            // 身份变化必须改变 medusa 明文（服务端核对 query 与明文里的 device_id）。
            val other = signer.signPlaybackV5(
                "https://example.test/model", first + ("device_id" to "789"), body, ts.toLong() * 1000)
            assertNotEquals(request.headers["x-medusa"], other.headers["x-medusa"])
        }
    }

    @Test fun v5EnvelopeKeepsTheFullDeviceBlock() {
        // 上游 N3urda 69f219e（0.16.15）：官方 v04.10.03 在 `env.device` 里发 38 个字段，
        // 我们此前只内联 14 个 —— 缺字段不报错，只让 v5 接口回 HTTP 200 + 0 字节。
        // 这条用例盯住「信封别瘦回去」：补齐后密文载荷明显变长（旧信封约 330B）。
        val signer = Signer({ 1800000000000 }, random = { 0.5 },
            processNonce = "AAAAAAAAAAAAAAAAAAAAAAAA", mobileV5 = true)
        val values = mapOf(
            "device_id" to "123", "iid" to "456", "version_name" to "7.4.5.32",
            "channel" to "update_64", "os_version" to "16", "device_type" to "25053RT47C",
            "device_brand" to "Redmi")
        val request = signer.signPlaybackV5(
            "https://example.test/model", values, byteArrayOf(1, 2, 3), 1800000000000)
        val payload = java.util.Base64.getDecoder().decode(request.headers["x-medusa"])
        assertTrue("v5 信封只有 ${payload.size}B，设备字段可能被删回 14 个", payload.size >= 400)
    }

    @Test fun field21StaysOnTheCurrentProtocolWireValue() {
        // 上游 N3urda b993185（0.16.30，issue #179）：7.4.7.32 的 wire field 21 是 369
        //（zigzag 738）。SDK 直调仍发 312，但平台按 200+0B 拒。312 / 377 都是历史值。
        assertEquals(369, PlaybackConfig.defaults().medusaField21)
        // 该字段必须真的进签名：换值密文必变，否则「改常量」是空操作。
        val signer = Signer({ 1800000000000 }, random = { 0.5 },
            processNonce = "AAAAAAAAAAAAAAAAAAAAAAAA", mobileV5 = true)
        val values = mapOf(
            "device_id" to "123", "iid" to "456", "version_name" to "7.4.7.32",
            "channel" to "update_64", "os_version" to "16", "device_type" to "25053RT47C",
            "device_brand" to "Redmi")
        val body = byteArrayOf(1, 2, 3)
        val current = signer.signPlaybackV5(
            "https://example.test/model", values, body, 1800000000000, field21 = 369)
        val legacy = signer.signPlaybackV5(
            "https://example.test/model", values, body, 1800000000000, field21 = 312)
        assertNotEquals(current.headers["x-medusa"], legacy.headers["x-medusa"])
    }

    @Test fun legacySigningIsUnaffectedByTheV5Mode() {
        // 旧链路（目录/账号/旧播放）必须保持原样：branch 仍是 low%3，v5 常量不参与。
        val signer = Signer(mobileV5 = false)
        val query = "aid=8662&device_id=1"
        assertEquals(signer.branch(query, null, 1800000000),
            Signer(mobileV5 = false).branch(query, null, 1800000000))
        assertTrue(signer.branch(query, null, 1800000000) in 0..2)
    }
}
