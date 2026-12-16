// SPDX-License-Identifier: GPL-3.0-only
// Adapted from N3urda/hongguoTV e0b017a (SearchPayload.kt); GPL-3.0-only.
package com.hongguotv.core

import java.io.IOException
import java.text.Normalizer
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup

/**
 * App 备用搜索响应解析（`/reading/bookapi/search/tab/v`）。
 *
 * 2026-12-16 晚：官网搜索接口 `/api/search/result` 返回 HTTP 444，详情页返回
 * JS 挑战页（200 但无 `_ROUTER_DATA`），手机端还能用但 TV 端打不开剧集。
 * 官网被限流时改走 App 搜索接口（对齐上游 N3urda 0.16.35 / e0b017a）。
 */
internal object AppSearchPayload {
    data class Page(
        val items: List<Series>,
        val hasMore: Boolean,
        val searchId: String,
        val passback: String,
        val nextOffset: Int?,
    )

    fun parse(body: String, type: ContentType, keyword: String): Page {
        if (body.isBlank()) throw IOException("搜索服务返回空内容，请稍后重试")
        val data = try { JSONObject(body.removePrefix("\uFEFF")) } catch (e: Exception) {
            throw IOException("搜索服务返回了无法识别的内容，请稍后重试", e)
        }
        val code = data.optInt("code", data.optInt("Code", -1))
        if (code != 0) throw IOException("搜索服务暂不可用（错误码 $code），请稍后重试")
        val tabs = data.optJSONArray("search_tabs")
            ?: data.optJSONObject("data")?.optJSONArray("search_tabs")
            ?: throw IOException("搜索数据格式已变化，需要更新内容接口")
        val tab = tabs.objects().firstOrNull { it.optInt("tab_type") == type.searchTab }
            ?: throw IOException("${type.label}搜索暂不可用，请稍后重试")
        val rows = tab.optJSONArray("data")
            ?: throw IOException("搜索列表格式已变化，需要更新内容接口")
        val items = mutableListOf<Series>()
        for (cell in rows.objects()) {
            val cells = mutableListOf(cell)
            val embedded = when (val raw = cell.opt("lynx_data")) {
                is JSONObject -> raw
                is String -> runCatching { JSONObject(raw) }.getOrNull()
                else -> null
            }
            embedded?.optJSONArray("cell_data")?.objects()?.let { cells.addAll(it) }
            for (row in cells) {
                val videos = when (val raw = row.opt("video_data")) {
                    is JSONArray -> raw.objects()
                    is JSONObject -> listOf(raw)
                    else -> emptyList()
                }
                for (video in videos) {
                    val id = video.str("series_id").ifEmpty { row.str("book_id").ifEmpty { row.str("search_result_id") } }
                    // 多季合一的 cell 只有一个行标题，里面挂着几部不同的剧。
                    val title = cleanTitle(
                        video.str("series_name").ifEmpty { video.str("series_title") }
                            .ifEmpty { video.str("title") }.ifEmpty {
                                row.optJSONObject("search_high_light")?.optJSONObject("title")?.str("text").orEmpty()
                            }.ifEmpty { row.str("cell_name") })
                    if (!id.matches(Regex("[0-9]{1,30}")) || title.isBlank()) continue
                    val count = video.optInt("episode_cnt")
                    val cover = video.str("cover").ifEmpty { video.str("cover_url") }
                        .ifEmpty { video.str("series_cover") }
                    items += Series(
                        id, title, coverUrl(cover),
                        video.str("video_desc").ifEmpty { video.str("series_intro") },
                        if (count > 0) "全 $count 集" else video.str("rec_text"),
                        video.str("sub_title"),
                    )
                }
            }
        }
        val more = when (val raw = tab.opt("has_more")) {
            is Boolean -> raw
            is Number -> raw.toInt() != 0
            is String -> raw == "1" || raw.equals("true", ignoreCase = true)
            else -> false
        }
        return Page(
            prioritize(items.distinctBy { it.id }, keyword), more,
            tab.str("search_id"), tab.str("passback"),
            tab.str("next_offset").toIntOrNull()?.takeIf { it >= 0 },
        )
    }

    fun prioritize(items: List<Series>, keyword: String): List<Series> {
        val query = normalized(keyword)
        if (query.isEmpty()) return items
        // 服务端会解析拼音/首字母；中文标题不可能包含拉丁查询词
        if (query.any { it in 'a'..'z' } && query.all { it in 'a'..'z' || it.isDigit() }) return items
        // 只保留点名的标题及其它季，不要把服务端顺带推荐的不相干剧混进来。
        val seriesQuery = query.replace(Regex("第[零〇一二三四五六七八九十百千万两0-9]+[季部集]"), "")
        return items.filter { item ->
            val title = normalized(item.title)
            title.contains(query) || (seriesQuery.length >= 2 && title.contains(seriesQuery))
        }.sortedBy { item ->
            val title = normalized(item.title)
            when { title == query -> 0; title.startsWith(query) -> 1; title.contains(query) -> 2; else -> 3 }
        }
    }

    private fun cleanTitle(value: String): String = Jsoup.parse(value).text().trim()
    private fun normalized(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }
}
