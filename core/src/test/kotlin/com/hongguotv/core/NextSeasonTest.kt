// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NextSeasonTest {
    private fun series(id: String, title: String) = Series(id = id, title = title)

    @Test fun unnumberedCurrentIsTreatedAsSeasonOne() {
        val next = NextSeason.resolve(
            series("1", "莞城人生"),
            listOf(series("2", "莞城人生第二季"), series("3", "莞城人生第三季")),
        )
        assertEquals("2", next?.id)
    }

    @Test fun numberedCurrentAdvancesExactlyOneSeason() {
        val next = NextSeason.resolve(
            series("2", "莞城人生第二季"),
            listOf(series("1", "莞城人生"), series("3", "莞城人生第三季"), series("4", "莞城人生第四季")),
        )
        assertEquals("3", next?.id)
    }

    @Test fun colonSubtitleFirstSeasonAdvancesToNumberedSecond() {
        // 「皇帝城：不肖子孙气晕朕」→「皇帝城第二季：不肖子孙气晕朕」
        val season1 = series("9001", "皇帝城：不肖子孙气晕朕")
        val season2 = series("9002", "皇帝城第二季：不肖子孙气晕朕")
        val season3 = series("9003", "皇帝城第三季：不肖子孙气晕朕")
        assertEquals("9002", NextSeason.resolve(season1, listOf(season2, season3))?.id)
        assertEquals("9003", NextSeason.resolve(season2, listOf(season1, season3))?.id)
    }

    @Test fun bracketedSeasonAdvancesTwoCharBase() {
        // 墨战 → 墨战（第二季）
        val season1 = series("9001", "墨战")
        val season2 = series("9002", "墨战（第二季）")
        assertEquals("9002", NextSeason.resolve(season1, listOf(season2))?.id)
        assertEquals(null, NextSeason.resolve(season2, listOf(season1)))
    }

    @Test fun numericSeasonAdvancesFromFirstToSecond() {
        // 一品布衣 → 一品布衣2：烽火篇；同季重复条目（带书名号）不能令 singleOrNull 失效
        val s1 = series("9001", "一品布衣")
        val s2 = series("9002", "一品布衣2：烽火篇")
        val s2dup = series("9003", "《一品布衣2：烽火篇》")
        val s3 = series("9004", "一品布衣3：朝堂篇")
        assertEquals("9002", NextSeason.resolve(s1, listOf(s2, s2dup, s3))?.id)
        assertEquals("9004", NextSeason.resolve(s2, listOf(s1, s2dup, s3))?.id)
    }

    @Test fun lastSeasonHasNoNext() {
        assertNull(
            NextSeason.resolve(
                series("3", "莞城人生第三季"),
                listOf(series("1", "莞城人生"), series("2", "莞城人生第二季")),
            )
        )
    }

    @Test fun supportsSeasonWithSubtitle() {
        val next = NextSeason.resolve(
            series("10", "魏家逆子成首辅第三季：翰林篇"),
            listOf(series("11", "魏家逆子成首辅第四季：兵势篇"), series("12", "魏家逆子成首辅第二季：xx")),
        )
        assertEquals("11", next?.id)
    }

    @Test fun volumeChaptersAreNotOrderedBySeasonNumber() {
        // 篇名分卷都没有季号，顺序只能靠搜索返回顺序，无法可靠判断下一部 → 不跳
        assertNull(
            NextSeason.resolve(
                series("20", "魏家逆子成首辅分宗篇"),
                listOf(series("21", "魏家逆子成首辅折桂篇"), series("22", "魏家逆子成首辅第三季：翰林篇")),
            )
        )
    }

    @Test fun ambiguousCandidatesAreRejected() {
        assertNull(
            NextSeason.resolve(
                series("1", "莞城人生"),
                listOf(series("2", "莞城人生第二季"), series("3", "莞城人生第二季")),
            )
        )
    }

    @Test fun unrelatedOrInvalidCandidatesAreIgnored() {
        val next = NextSeason.resolve(
            series("1", "莞城人生"),
            listOf(series("2", "莞城往事第二季"), series("abc", "莞城人生第二季")),
        )
        assertNull(next)
    }
}
