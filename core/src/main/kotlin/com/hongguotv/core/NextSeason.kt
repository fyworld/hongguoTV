// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

/**
 * 自动连播下一季（2026-12-15）。
 *
 * 短剧按季拆成不同的 series（`莞城人生` / `莞城人生第二季` / …），最后一集播完时
 * 现有自动连播只能停住。这里在「相关剧集」里挑出下一季。
 *
 * 保守规则（宁可不动，也不误跳到别的剧）：
 *  - 基名一致（[SearchSuggest.seriesBase]，兼容「第三季：副标题」与篇名分卷）
 *  - 当前标题带季号 → 只认「季号 = 当前 + 1」
 *  - 当前标题不带季号：若同系列里存在同样不带季号的候选（篇名分卷，顺序不可靠）→ 不跳；
 *    否则当前视为第 1 季，只认第 2 季
 *  - 候选必须唯一，多解时宁可不跳
 */
object NextSeason {
    private val numericId = Regex("[0-9]{1,30}")

    fun resolve(current: Series, candidates: List<Series>): Series? {
        val base = baseKey(current.title)
        if (base.isBlank()) return null
        val sameBase = candidates.filter { candidate ->
            candidate.id != current.id &&
                numericId.matches(candidate.id) &&
                SearchSuggest.sameSeriesBase(current.title, candidate.title)
        }
        val currentSeason = SearchSuggest.seasonIndex(current.title)
        if (currentSeason == null) {
            // 卷名分卷（…分宗篇 / …折桂篇）：都没有季号，搜索顺序才代表剧情顺序，不能靠季号判断
            if (sameBase.any { SearchSuggest.seasonIndex(it.title) == null }) return null
            return sameBase.filter { SearchSuggest.seasonIndex(it.title) == 2 }.singleOrNull()
        }
        return sameBase.filter { SearchSuggest.seasonIndex(it.title) == currentSeason + 1 }.singleOrNull()
    }

    private fun baseKey(title: String): String =
        SearchSuggest.searchText(SearchSuggest.seriesBase(title))
}
