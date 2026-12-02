// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 设备注册的 `Content-Type` 回归（上游 N3urda `2cb6244` / 0.16.28，issue #172）。
 *
 * 线上抓包证据：官方注册请求发的是 `application/octet-stream;tt-data=a`。
 * OkHttp 用 `RequestBody.contentType()` 生成最终的头，会**覆盖**调用方手写的
 * 同名头 —— 以前 body 只给 `application/octet-stream`，`tt-data=a` 就静默丢了。
 * 这两个断言分别盯住「手写头」和「真正上线的 body media type」。
 */
class DeviceRegisterContentTypeTest {
    @Test
    fun headerMapCarriesTheFullRegistrationContentType() {
        val body = DeviceRegister.payload(VendorConstants.device)
        val headers = DeviceRegister.headers(body, VendorConstants.device)
        assertEquals("application/octet-stream;tt-data=a", headers["Content-Type"])
    }

    @Test
    fun requestBodyMediaTypeKeepsTtDataParameter() {
        val request = DeviceRegister.request(VendorConstants.device)
        val type = request.body?.contentType()
        assertNotNull("注册请求必须带 body", type)
        // 这是 OkHttp 真正写进请求行的那个值；丢了 tt-data 就等于丢了官方画像。
        assertTrue("body media type 丢了 tt-data：$type", type.toString().contains("tt-data=a"))
        assertEquals("application/octet-stream;tt-data=a", type.toString())
        assertEquals("POST", request.method)
        assertTrue(request.url.toString().contains("/service/2/device_register/"))
    }

    @Test
    fun requestStillHasNoSignatureHeaders() {
        // 注册是匿名请求：带上 x-argus 等签名头会被判异常客户端（见 DeviceRegister 类注释）。
        val request = DeviceRegister.request(VendorConstants.device)
        listOf("x-argus", "x-ladon", "x-gorgon", "x-khronos").forEach { name ->
            assertEquals("注册请求不应带 $name", null, request.header(name))
        }
    }
}
