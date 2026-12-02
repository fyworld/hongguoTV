// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 播放线路轮换顺序（上游 N3urda `PlayRetryPlan.hosts` / `a42f9e7` 换 host 重试）。
 *
 * `GET video_tab` 的 v5 形态只打一条 host；该 host 超时/回空时要能明确知道下一条是谁，
 * 顺序必须与上游一致（b → hl → lf → b），否则换路会打到同一台机器上白费一次预算。
 */
class PlaybackRoutesHostTest {
    private val b = "api5-normal-sinfonlineb.fqnovel.com"
    private val hl = "api5-normal-hl.fqnovel.com"
    private val lf = "api5-normal-lf.fqnovel.com"

    @Test
    fun alternateWalksTheDocumentedRotation() {
        assertEquals(hl, PlaybackRoutes.alternate(b))
        assertEquals(lf, PlaybackRoutes.alternate(hl))
        assertEquals(b, PlaybackRoutes.alternate(lf))
    }

    @Test
    fun alternateIgnoresUnknownHosts() {
        // a 域（v5 模型通道）与 reading.snssdk.com 都不在轮换表里，换路没有意义。
        assertNull(PlaybackRoutes.alternate("api5-normal-sinfonlinea.fqnovel.com"))
        assertNull(PlaybackRoutes.alternate("reading.snssdk.com"))
        assertNull(PlaybackRoutes.alternate(""))
    }
}
