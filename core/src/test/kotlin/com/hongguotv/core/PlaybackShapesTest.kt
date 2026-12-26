// SPDX-License-Identifier: GPL-3.0-only
// Adapted from tsukiyo-zero/hongguoTV kotlin-tv 41ba81c (PlaybackShapesTest.kt); GPL-3.0-only.
package com.hongguotv.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 形态（路径 × 签名）记忆：顺序、恢复、成功与失败降级。 */
class PlaybackShapesTest {
    private val getV5 = PlaybackShape(PlaybackPath.GET_VIDEO_TAB, PlaybackSigner.V5)
    private val playerV5 = PlaybackShape(PlaybackPath.POST_PLAYER, PlaybackSigner.V5)
    private val v1Argus = PlaybackShape(PlaybackPath.POST_V1, PlaybackSigner.ARGUS)
    private val preloadV5 = PlaybackShape(PlaybackPath.POST_PRELOAD, PlaybackSigner.V5)
    private val videoModelV5 = PlaybackShape(PlaybackPath.POST_VIDEO_MODEL, PlaybackSigner.V5)

    @After
    fun reset() {
        PlaybackShapeMemory.restore(null)
        PlaybackShapeMemory.onChange = null
    }

    @Test
    fun coversAllPathAndSignerCombinations() {
        // 5 条路径 × 2 种签名 = 10 种形态，缺一种就少一条兜底。
        assertEquals(10, PlaybackShape.all.size)
        assertEquals(PlaybackShape.all.size, PlaybackShape.all.map { it.label }.toSet().size)
        PlaybackPath.entries.forEach { path ->
            PlaybackSigner.entries.forEach { signer ->
                assertTrue(
                    "missing ${path.label}-${signer.label}",
                    PlaybackShape.all.contains(PlaybackShape(path, signer)),
                )
            }
        }
    }

    @Test
    fun officialVideoModelPathKeepsTrailingSlash() {
        // 上游 eb960ff：官方客户端 11-23 深夜改打 /novel/player/video_model/v1/，
        // 尾部斜杠是官方 RpcOperation 原文，别在改配置时抹掉。
        val endpoint = PlaybackPath.POST_VIDEO_MODEL.resolve()
        assertEquals("/novel/player/video_model/v1/", endpoint.absolutePath)
        assertTrue(endpoint.absolutePath.endsWith("/"))
        // 上游 d859244（0.1.40）：同一个路径换到 reading.snssdk.com —— 同路径打 fqnovel 网关只回 720P 单档。
        // 上游 N3urda dbfd925（0.16.29，issue #179）：上游自己换成了扁平体（flat），但本机
        // 12-03 A/B 反证：flat 只回 1 档、single 回 5 档，因此我们保留 `single`（5 档）。
        assertEquals("reading.snssdk.com", endpoint.host.substringAfter("//"))
        assertEquals("single", endpoint.body)
        assertEquals(4, endpoint.deviceLevel)
        assertEquals(MobilePlayback.PRELOAD_BASE, endpoint.host)
        assertEquals("map", PlaybackPath.POST_PLAYER.resolve().body)
        // 旧端点不带尾斜杠，两者是不同的 path 特征。
        assertEquals("/novel/player/multi_video_model/v1", PlaybackPath.POST_V1.resolve().absolutePath)
    }

    @Test
    fun preloadPathCarriesItsOwnRequestBody() {
        // preload 是官方现行端点，自带 host / dr_scene / device_level（上游 N3urda ef328f3）。
        assertEquals(MobilePlayback.PRELOAD_BASE, PlaybackPath.POST_PRELOAD.host)
        assertEquals("preload", PlaybackPath.POST_PRELOAD.drScene)
        assertEquals(4, PlaybackPath.POST_PRELOAD.deviceLevel)
        assertEquals(MobilePlayback.MODEL_BASE, PlaybackPath.POST_PLAYER.host)
        assertNull(PlaybackPath.POST_PLAYER.drScene)
    }

    @Test
    fun defaultOrderStartsWithRecentlyVerifiedCombination() {
        PlaybackShapeMemory.restore(null)
        val order = PlaybackShapeMemory.order()
        // 2026-12-26（上游 tsukiyo-zero 468ba94）：优先能返回完整清晰度阶梯的
        // preload / video_tab，单集 video_model 可能只回 720P 单档、仅作兜底。
        assertEquals(preloadV5, order.first())
        assertEquals(getV5, order[1])
        assertEquals(videoModelV5, order[2])
        assertEquals(PlaybackShape.all.size, order.size)
    }

    @Test
    fun preferenceOnlyMovesWithinItsGroup() {
        for (shape in PlaybackShape.all) {
            PlaybackShapeMemory.restore(shape)
            val order = PlaybackShapeMemory.order()
            assertEquals(PlaybackShape.fullLadder.toSet(), order.take(2).toSet())
            assertEquals(shape, order[if (shape in PlaybackShape.fullLadder) 0 else 2])
            assertEquals(PlaybackShape.all.toSet(), order.toSet())
            assertEquals(PlaybackShape.all.size, order.size)
        }
    }

    @Test
    fun limitedSinglePreferenceYieldsToFullLadderShapes() {
        // 历史记住的单集形态让位给完整档位形态（上游 468ba94）。
        PlaybackShapeMemory.restore(videoModelV5)
        val order = PlaybackShapeMemory.order()
        assertEquals(preloadV5, order.first())
        assertEquals(getV5, order[1])
        assertTrue(order.indexOf(videoModelV5) > 1)
    }

    @Test
    fun cooldownDoesNotExtendOnFallbackHitsAndHdSuccessResetsIt() {
        // 上游 adc3d63：两条高清形态连续两轮都失败且兜底成功 → 30s 内复用备用线路。
        PlaybackShapeMemory.restore(null)
        PlaybackShapeMemory.success(playerV5, true, 0L)
        assertEquals(PlaybackShape.fullLadder, PlaybackShapeMemory.order(1L).take(2))
        PlaybackShapeMemory.success(playerV5, true, 2L)
        PlaybackShapeMemory.success(playerV5, now = 20_000_000_000L)
        assertEquals(listOf(playerV5) + PlaybackShape.fullLadder, PlaybackShapeMemory.order(30_000_000_001L).take(3))
        assertEquals(PlaybackShape.fullLadder, PlaybackShapeMemory.order(30_000_000_002L).take(2))
        PlaybackShapeMemory.success(playerV5, true, 31_000_000_000L)
        PlaybackShapeMemory.success(playerV5, true, 32_000_000_000L)
        PlaybackShapeMemory.success(getV5, now = 33_000_000_000L)
        assertEquals(getV5, PlaybackShapeMemory.order(34_000_000_000L).first())
        PlaybackShapeMemory.success(playerV5, true, 35_000_000_000L)
        assertEquals(PlaybackShape.fullLadder, PlaybackShapeMemory.order(36_000_000_000L).take(2))
    }

    @Test
    fun successUpdatesPreferenceAndNotifiesOnce() {
        var changes = 0
        PlaybackShapeMemory.onChange = { changes++ }
        PlaybackShapeMemory.success(playerV5)
        PlaybackShapeMemory.success(playerV5)
        assertEquals(1, changes)
        assertEquals(playerV5, PlaybackShapeMemory.current())
    }

    @Test
    fun repeatedFailureClearsPreference() {
        PlaybackShapeMemory.restore(playerV5)
        PlaybackShapeMemory.failure(playerV5)
        assertEquals(playerV5, PlaybackShapeMemory.current())
        PlaybackShapeMemory.failure(playerV5)
        assertNull(PlaybackShapeMemory.current())
    }

    @Test
    fun successResetsFailureCounters() {
        PlaybackShapeMemory.restore(playerV5)
        PlaybackShapeMemory.failure(playerV5)
        PlaybackShapeMemory.success(playerV5)
        PlaybackShapeMemory.failure(playerV5)
        assertEquals(playerV5, PlaybackShapeMemory.current())
    }

    @Test
    fun parseRoundTripsLabels() {
        PlaybackShape.all.forEach { assertEquals(it, PlaybackShape.parse(it.label)) }
        assertNull(PlaybackShape.parse("unknown"))
        assertNull(PlaybackShape.parse(null))
        // 旧版只存了路径名，解析不出来的按「无记忆」处理。
        assertNull(PlaybackShape.parse("POST_PLAYER"))
    }
}