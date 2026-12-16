package com.hongguotv.core

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-12-16 晚：官网搜索 444 + 详情页 JS 挑战页（无 `_ROUTER_DATA`）。
 * 验证两条回退：搜索走 App 搜索接口，详情走 App 目录接口的 `book_info` + `item_data_list`。
 */
class AppFallbackTest {
    private fun repo(respond: (Request) -> Response): ContentRepository {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            if (request.url.encodedPath == "/service/2/device_register/") {
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body("""{"device_id":"1905892595378490","install_id":"1905892595382586"}""".toResponseBody()).build()
            } else respond(request)
        }.build()
        return ContentRepository(http)
    }

    private fun json(request: Request, code: Int, body: String) =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("x").body(body.toResponseBody()).build()

    @Test fun searchFallsBackToAppSearchWhenWebsiteReturns444() {
        val searchBody = JSONObject().put("code", 0).put("message", "SUCCESS").put("search_tabs", JSONArray().put(
            JSONObject().put("tab_type", 11).put("has_more", false).put("search_id", "sid").put("data", JSONArray().put(
                JSONObject().put("book_id", "7705472484295855128").put("search_result_id", "7705472484295855128")
                    .put("video_data", JSONArray().put(JSONObject()
                        .put("series_id", "7705472484295855128").put("series_name", "莞城人生")
                        .put("cover", "https://p3-novel.byteimg.com/x.jpg").put("episode_cnt", 137)
                        .put("rec_text", "爆剧"))))))).toString()
        var appSearchCalled = false
        val repo = repo { request ->
            when (request.url.encodedPath) {
                "/api/search/result" -> json(request, 444, "")
                "/reading/bookapi/search/tab/v" -> {
                    appSearchCalled = true
                    assertEquals("11", request.url.queryParameter("tab_type"))
                    assertEquals("莞城人生", request.url.queryParameter("query"))
                    json(request, 200, searchBody)
                }
                else -> throw AssertionError("unexpected " + request.url)
            }
        }
        val page = repo.search("莞城人生", 1, ContentType.SHORT)
        assertTrue(appSearchCalled)
        assertEquals(listOf("7705472484295855128"), page.items.map { it.id })
        assertEquals("莞城人生", page.items.first().title)
        assertEquals("全 137 集", page.items.first().badge)
    }

    @Test fun detailFallsBackToAppDirectoryWhenWebsiteReturnsChallengePage() {
        val dir = JSONObject().put("code", 0).put("data", JSONObject()
            .put("book_info", JSONObject().put("book_name", "莞城人生").put("serial_count", 3)
                .put("thumb_url", "https://p3-novel.byteimg.com/cover.jpg")
                .put("abstract", "简介").put("tags", "种田经营")
                .put("category_schema", JSONArray().put(JSONObject().put("name", "种田经营")).toString()))
            .put("item_data_list", JSONArray().put(JSONObject().put("item_id", "111"))
                .put(JSONObject().put("item_id", "222")).put(JSONObject().put("item_id", "333")))).toString()
        val repo = repo { request ->
            when (request.url.encodedPath) {
                "/detail" -> json(request, 200, "<html><body>请稍候</body></html>")
                "/reading/bookapi/directory/all_items/v/" -> json(request, 200, dir)
                else -> throw AssertionError("unexpected " + request.url)
            }
        }
        val detail = repo.detail("7705472484295855128")
        assertEquals("莞城人生", detail.series.title)
        assertEquals("全 3 集", detail.series.badge)
        assertEquals("种田经营", detail.series.tags)
        assertEquals("简介", detail.series.description)
        assertEquals(listOf("111", "222", "333"), detail.episodes)
    }
}
