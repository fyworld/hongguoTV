// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

internal fun JSONArray.objects() = (0 until length()).mapNotNull { optJSONObject(it) }
internal fun JSONObject.str(key: String) = if (isNull(key)) "" else optString(key, "").trim()
internal fun cleanUrl(s: String) = s.replace("\\/","/").replace("\\u002F","/",ignoreCase=true).replace("\\u0026","&").replace("&amp;","&")

/**
 * TV-playable cover for account-endpoint rows.
 *
 * The account endpoints (favorites / history / reservations) return signed HEIC cover
 * URLs from p*-reading-sign.fqnovelpic.com. HEIF decoding needs API 28+, so those
 * covers decode to null on Android 7/8 TVs and every synced card renders blank
 * (the feed hit the same wall once — 3c603d6 routed grids to the website for that).
 * The signature locks the full path including the extension (.heic → 200, anything
 * else → 403), so no URL trick can ask that CDN for a different format.
 *
 * The escape hatch: fqnovelpic and byteimg share the novel-pic/{hash} object store.
 * The SAME hash served unsigned from p3-novel.byteimg.com with the website's
 * `~tplv-shrink:640:0.image` template returns a JPEG (verified live: 200,
 * image/jpeg, FFD8; .webp works too). So rewrite the host+template, drop the
 * signature query — no extra request, no expiry (the signed URL's x-expires dies
 * in ~30 days; this URL never does). Unrelated hosts/formats pass through as-is.
 */
internal fun coverUrl(s: String): String {
    val url = cleanUrl(s)
    val marker = "fqnovelpic.com/novel-pic/"
    val at = url.indexOf(marker)
    if (at < 0) return url
    val hash = url.substring(at + marker.length).substringBefore("~")
    if (!hash.matches(Regex("[0-9a-f]{16,64}"))) return url
    return "https://p3-novel.byteimg.com/novel-pic/$hash~tplv-shrink:640:0.image"
}
data class Series(val id: String, val title: String, val cover: String = "", val description: String = "", val badge: String = "", val tags: String = "") {
    fun toJson() = JSONObject().put("id",id).put("title",title).put("cover",cover).put("description",description).put("badge",badge).put("tags",tags)
    companion object { fun fromJson(o: JSONObject) = Series(o.str("id"),o.str("title"),o.str("cover"),o.str("description"),o.str("badge"),o.str("tags")) }
}
data class Detail(val series: Series, val episodes: List<String>, val contentType: ContentType = ContentType.SHORT)
data class RankPosition(val rank: Int?, val heat: String)
data class ComicRanking(val positions: Map<String,RankPosition>, val totalPages: Int, val updatedText: String)
data class CatalogPage(val items: List<Series>, val hasMore: Boolean, val ranking: ComicRanking? = null, val warning: String = "")
/**
 * One playback address. [codec]/[width]/[height] are the API metadata of the chosen
 * rendition (upstream Rendition fields, 2026-11-14 port) so the app layer can verify
 * them against the device's real decoder capabilities; [qualityValue] is the numeric
 * tier (0 = unknown/auto) for ladder-style comparisons. Defaults keep the legacy
 * 3-arg constructors of the fallback channels working unchanged.
 */
data class StreamInfo(val url: String, val key: ByteArray?, val quality: String,
                      val codec: String = "", val width: Int = 0, val height: Int = 0,
                      val qualityValue: Int = 0)
class SearchSessionExpiredException: IOException("搜索结果已过期，请从第 1 页重新搜索")

/**
 * Content repository rebuilt on the working provider chain from HongguoTV-Phone-TV-NoAds:
 *  - catalog: App landpage API with the lightweight X-Khronos/X-Gorgon signature
 *    (transport in AppApiTransport)
 *  - detail:  website /detail page (App video_detail currently returns an empty body)
 *  - stream:  channel scheduler over StreamSource implementations
 *    (App API unsigned video_model first, website public MP4 fallback)
 *  - search / ranking / suggestions: website pages and JSON endpoints
 * The old drpys multi_video_model chain (x-argus/x-ladon/x-helios/x-medusa) is retired.
 */
class ContentRepository(val http: OkHttpClient = OkHttpClient.Builder().connectTimeout(15,TimeUnit.SECONDS).readTimeout(30,TimeUnit.SECONDS).callTimeout(45,TimeUnit.SECONDS).build(), private val clock: () -> Long = System::currentTimeMillis) {
    private val site = "https://hongguoduanju.com"
    private val webUa = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_7 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.6 Mobile/15E148 Safari/604.1"
    /** Server-registered device identity: the 2026-10-27 crackdown rejects unregistered
     *  device_ids on the App API (playback + landpage feed) with HTTP 200 + empty body. */
    private val playbackSession = PlaybackDeviceSession.shared

    // 2026-12-16：官网被限流时的 App 备用搜索（/reading/bookapi/search/tab/v）
    private val appSearchHttp by lazy { http.newBuilder().cookieJar(okhttp3.CookieJar.NO_COOKIES).build() }
    private data class AppSearchCursor(
        val searchId: String, val passback: String, val nextOffset: Int?, val updatedAt: Long, val hasMore: Boolean,
    )
    private val appSearchCursors = linkedMapOf<Triple<ContentType, String, Int>, AppSearchCursor>()
    private var appSearchSigner: Pair<PlaybackDeviceSession.Profile, Signer>? = null

    /** 官网被限流/挑战页拦截的判定（444/403、或缺 `_ROUTER_DATA` 的挑战页）。 */
    private fun websiteBlocked(e: IOException): Boolean {
        val message = e.message.orEmpty()
        return message.contains("HTTP 444") || message.contains("HTTP 403") ||
            message.contains("页面没有内容数据") || message.contains("页面数据格式错误") ||
            message.contains("页面数据不完整") || message.contains("剧集详情暂不可用")
    }

    // ---------- shared HTTP helpers ----------

    private fun text(url: String, headers: Map<String,String> = emptyMap()): String {
        // The site's CDN edges intermittently 404/5xx a page that serves fine seconds
        // later (verified 2026-10: all four rank boards 404 on one probe, 200 on the
        // next). Retry transient failures once or twice so the blip never surfaces.
        var lastError: IOException? = null
        for (attempt in 1..3) {
            try { return textOnce(url, headers) }
            catch (e: IOException) {
                lastError = e
                val transient = e.message?.contains("HTTP 4") == true || e.message?.contains("HTTP 5") == true
                if (!transient || attempt == 3) throw e
                Thread.sleep(300L * attempt)
            }
        }
        throw lastError ?: IOException("内容请求失败")
    }

    private fun textOnce(url: String, headers: Map<String,String>): String {
        val builder = Request.Builder().url(url)
        for ((k,v) in headers) builder.header(k,v)
        return RequestScope.execute(http.newCall(builder.build())) { response ->
            if (!response.isSuccessful) throw IOException("内容请求失败（HTTP ${response.code}）")
            val body = response.body ?: throw IOException("内容响应为空")
            if (body.contentLength() > 16*1024*1024) throw IOException("内容响应过大")
            val input=body.byteStream(); val out=java.io.ByteArrayOutputStream(); val buffer=ByteArray(8192)
            while(out.size()<=16*1024*1024) { val n=input.read(buffer); if(n<0) break; out.write(buffer,0,n) }; val bytes=out.toByteArray()
            if(bytes.size > 16*1024*1024) throw IOException("内容响应过大")
            String(bytes,Charsets.UTF_8)
        }
    }

    private fun webText(url: String, referer: String = "$site/") = text(url, mapOf(
        "User-Agent" to webUa, "Referer" to referer, "Accept-Language" to "zh-CN,zh;q=0.9"))

    // ---------- App API transport + playback channels (AppApiTransport / StreamSource) ----------

    /** Shared App API transport: device identity, query profile, X-Khronos/X-Gorgon signature. */
    private val appApi = AppApiTransport(http, clock)

    /** Playback fallback chain: App API (multi-quality + CENC) -> public MP4 (360p). */
    private val streams = StreamScheduler(StreamSource.default(appApi, http, webUa, site))

    private fun appRequest(path: String, payload: String?): JSONObject =
        appApi.request(path, payload, signed = true, identity = playbackSession.profile(http))

    // ---------- danmaku (comment API, full signature chain) ----------

    /** Danmaku list client (30s window pagination; dedup/merge handled by the caller). */
    private val danmakuClient = DanmakuRepository(http, appApi)

    /** One danmaku window: [startOffsetMs] follows the previous page's nextCursorMs. */
    fun danmakuPage(videoId: String, seriesId: String, startOffsetMs: Long, durationMs: Long): DanmakuPage =
        danmakuClient.page(videoId, seriesId, startOffsetMs, durationMs)

    // ---------- catalog (App landpage) ----------

    private val catalogCursors = linkedMapOf<String, Pair<Int,String>>() // genre key -> (offset, session)

    private fun card(item: JSONObject): Series {
        val o = if (item.optJSONObject("video_data") != null) item.optJSONObject("video_data")!! else item
        val count = o.optInt("episode_cnt", o.optJSONObject("series_episode_info")?.optInt("episode_cnt", 0) ?: 0)
        // The landpage feed rows carry category_schema (a JSON string of {category_id,name}
        // pairs) instead of tags/category_list; parse it so the card keeps its tag row.
        val tags = o.optJSONArray("tags") ?: o.optJSONArray("category_list")
            ?: runCatching { JSONArray(o.str("category_schema")) }.getOrDefault(JSONArray())
        return Series(
            o.str("series_id_str").ifEmpty { o.str("series_id") },
            o.str("series_title").ifEmpty { o.str("series_name").ifEmpty { o.str("title").ifEmpty { item.str("name") } } },
            coverUrl(o.str("series_cover").ifEmpty { o.str("cover") }),
            o.str("series_intro").ifEmpty { o.str("description") },
            o.str("episode_right_text").ifEmpty { if(count>0) "全 $count 集" else "" },
            (0 until minOf(tags.length(),5)).joinToString(" · ") { tags.optJSONObject(it)?.str("name") ?: tags.optString(it) })
    }

    private fun valid(rows: List<Series>) = rows.filter { it.id.matches(Regex("[0-9]{1,30}")) && it.title.isNotBlank() }.distinctBy { it.id }

    fun home(page: Int = 1, type: ContentType = ContentType.SHORT): CatalogPage {
        require(page in 1..100)
        // The App feed carries one channel per content type (phone-version hongguoAppGenres):
        // short_play (real drama) and ai_series (AI drama). Each channel needs its own
        // req_scene as well, otherwise the server falls back to the real-drama feed and
        // the tabs would show the same content.
        // 2026-10: the feed's cover URLs switched to HEIC (p*-reading-sign.fqnovelpic.com,
        // signature-locked, no CDN format conversion) - HEIF decoding needs API 28+, so
        // covers went blank on Android 7/8 TVs. The website category pages serve the same
        // catalog with jpg/webp covers (byteimg CDN, no signature) and true pagination
        // (24/page), so the "全部" grid now reads the website for every content type.
        // The feed channels stay reserved for theme filtering (category_dim_theme) and
        // the home recommendation shelves.
        return ThemeCategory.parse(webText("$site/category/${categoryPath(type)}?page=$page"),page,
            Theme("all","全部"),type)
    }

    /** One landpage feed page.
     *  [themeIds] carries a numeric category_dim_theme filter (e.g. "37" for 穿越) —
     *  honoured on the short_play and comic_series channels. (The ai_series channel
     *  ignores the theme filter; the AI tab's 穿越 moved to its website category
     *  page on 2026-11-02, so no locally-filtered feed route remains.) */
    private fun feedPage(page: Int, genre: String, scene: String, themeIds: List<String>): CatalogPage {
        val cursorKey = "category:$genre${if(themeIds.isEmpty()) "" else ":theme${themeIds.joinToString(",")}"}"
        // The App feed is cursor-based: the server returns next_offset + session_id and
        // may return ANY number of items per call (5, 14, 23… — it used to be a fixed 18).
        // Page 1 keeps fetching forward until a full shelf (12+) is collected, so the home
        // shelves and the short-drama grid always open with a proper page of content.
        // Follow-up rounds are fault-tolerant (2026-10-31): risk control can answer any
        // single round with HTTP 200 + empty body; a mid-loop failure keeps the rows
        // already collected instead of discarding the page.
        var cursor = synchronized(catalogCursors) { catalogCursors[cursorKey] }
        var offset = if (page == 1) 0 else cursor?.first ?: (page - 1) * 18
        var sessionId = if (page == 1) "" else cursor?.second ?: ""
        val all = mutableListOf<Series>()
        var hasMore = false
        var round = 0
        while (true) {
            val payload = JSONObject()
                .put("req_scene", scene).put("offset", offset)
                .put("limit", 18)
                .put("req_type", "only_content").put("need_selector_panel", false)
                .put("client_req_type", if (offset > 0) 2 else 3)
                .put("session_id", sessionId).put("filter_ids", "")
                .put("select_items", JSONObject()
                    .put("genre", JSONArray().put(genre)).put("sort", JSONArray().put("online_time"))
                    .put("gender", JSONArray()).put("category_dim_theme", JSONArray(themeIds))
                    .put("category_dim_role", JSONArray()).put("category_dim_epoch", JSONArray())
                    .put("online_time", JSONArray()).put("creation_status", JSONArray()))
            val data = try {
                appRequest("/reading/distribution/category/landpage/v/", payload.toString())
            } catch (e: IOException) {
                // A follow-up round hitting risk control (HTTP 200 + empty body) must not
                // discard the rows already collected: the page returns what it has and
                // reports no further pages. Only the FIRST round's failure propagates —
                // an empty first round means the channel itself is unavailable.
                if (round == 0) throw e
                hasMore = false; break
            }
            val rows = data.optJSONObject("data")?.optJSONArray("video_data")
                ?: if (round == 0) throw IOException("首页数据暂不可用") else { hasMore = false; break }
            all += valid(rows.objects().map(::card))
            hasMore = data.optJSONObject("data")?.optBoolean("has_more", false) ?: false
            offset = data.optJSONObject("data")?.optInt("next_offset", offset + 18) ?: offset + 18
            sessionId = data.optJSONObject("data")?.str("session_id") ?: sessionId
            synchronized(catalogCursors) { catalogCursors[cursorKey] = offset to sessionId }
            round++
            // Enough content, nothing more, or a safety cap on follow-up rounds.
            val target = 12
            if ((page != 1) || all.size >= target || !hasMore || round >= 3) break
        }
        return CatalogPage(all, hasMore && page < 100)
    }

    fun comicRanking(page: Int = 1): CatalogPage = ranking(RankBoard.COMIC,page)

    // ---------- theme sub-categories (website category pages) ----------

    /** Website category root path for a content type (real-drama / comic-drama / ai-drama). */
    private fun categoryPath(type: ContentType) = when(type) {
        ContentType.COMIC -> "comic-drama"
        ContentType.AI -> "ai-drama"
        else -> "real-drama"
    }

    private val themeCache=linkedMapOf<String, Pair<Long,List<Theme>>>()
    private val themeTtlMs=30*60*1000L

    /** Theme list for a content type: read from the category root page (selectorList,
     *  follows site changes); falls back to the built-in list when the page fails.
     *  Search-backed themes the site omits (穿越) are appended either way. */
    fun themes(type: ContentType): List<Theme> {
        val key="themes:${type.storedValue}"
        val now=System.currentTimeMillis()
        synchronized(themeCache) {
            val cached=themeCache[key]
            if(cached!=null && now<cached.first) return cached.second
        }
        val themes=runCatching { ThemeCategory.parseThemes(webText("$site/category/${categoryPath(type)}"),type) }
            .getOrNull()
        val list=themes?.let { ThemeCategory.withSearchBacked(it,type) } ?: ThemeCategory.fallback(type)
        if(themes!=null) synchronized(themeCache) { themeCache[key]=now+themeTtlMs to list }
        return list
    }

    /** One theme's series page.
     *  Routing (2026-11-02): the 穿越 theme is retired from every tab — no tab's
     *  strip carries it anymore. The routing markers and the defensive slug check
     *  stay for stale caches: a Library disk-cached 穿越 theme (7-day TTL) must
     *  still route to the search chain instead of a 404 category page. Fresh themes
     *  all walk their website category pages. */
    fun themeCatalog(type: ContentType, theme: Theme, page: Int = 1): CatalogPage {
        require(theme.slug.matches(Regex("[a-z0-9-]{1,40}")) && page in 1..100)
        if(theme.feedThemeId!=null && type!=ContentType.AI)
            return feedPage(page, feedGenre(type), feedScene(type), listOf(theme.feedThemeId))
        if(theme.searchKeyword!=null || theme.slug in ThemeCategory.searchBackedSlugs(type))
            return searchTheme(theme.searchKeyword ?: theme.label,page,type,
                if(type==ContentType.SHORT) 205 else null)
        return ThemeCategory.parse(webText("$site/category/${categoryPath(type)}/${theme.slug}?page=$page"),page,theme,type)
    }

    private fun feedGenre(type: ContentType) = when(type) {
        ContentType.COMIC -> "comic_series"; ContentType.AI -> "ai_series"; else -> "short_play"
    }
    private fun feedScene(type: ContentType) = when(type) {
        ContentType.COMIC -> "comic_series"; ContentType.AI -> "ai_series"; else -> "default"
    }

    /**
     * Search-backed theme catalog: website search for the theme keyword. The site's
     * search mixes real and AI dramas and carries no reliable per-type marker (the
     * category_list id system differs per page, genre is always 205), so the results
     * are shown unfiltered — same approach as the phone-version's keyword themes.
     *
     * 2026-11-01: the "genre is always 205" note was a stale observation from the old
     * SSR page — the XHR endpoint DOES carry a usable genre (205 real-drama, 203 comic,
     * 207 AI; probed 30 rows for 穿越: 29x205, 1x203, 0x207). Theme routing now uses
     * it: the real-drama 穿越 walks this chain with a genre=205 filter so the tab
     * stays real-drama-only while the search's 215-hit, 10-row true pagination
     * (vs the feed channel's risk-control-sensitive ~36/round) provides the depth.
     *
     * 2026-11-02: the search serves only 10 rows/page — after the genre filter a
     * theme page carried ~9 cards while every other theme's category page carries
     * 24, so the grid looked thin. Each theme page now merges 3 search pages
     * (~27 filtered rows): same depth as the category pages, and the infinite
     * scroll still walks the search's true pagination underneath.
     */
    private fun searchTheme(keyword: String, page: Int, type: ContentType, genreFilter: Int? = null): CatalogPage {
        val searchPages = 3
        val first = (0 until searchPages).map { offset ->
            val searchPage = (page - 1) * searchPages + 1 + offset
            runCatching { searchResult(keyword, searchPage) }
                .getOrNull()?.let { data ->
                    val rows = data.optJSONArray("searchList") ?: return@let null
                    rows.objects()
                        .filter { genreFilter == null || it.optJSONObject("video_data")?.optInt("genre", -1) == genreFilter }
                        .mapNotNull { it.optJSONObject("video_data")?.let(::card) }
                        .let { items -> items to data.optBoolean("hasMore", false) }
                }
        }
        // First search page failing means the theme itself cannot load — surface the error.
        if (first[0] == null) throw IOException("${keyword}数据结构已变化")
        val items = valid(first.mapNotNull { it?.first }.flatten())
        // hasMore: the deepest fetched search page still had more (or it was skipped
        // after a mid-loop failure — keep scrolling so the user can retry deeper).
        val hasMore = first.mapNotNull { it?.second }.any { it } || first.any { it == null }
        return CatalogPage(items, hasMore && page < 100)
    }

    /** The four website boards: 总热播榜 / 真人剧榜 / 漫剧榜 / AI剧榜.
     *  Each board holds 100 entries (5 pages x 20); the whole board is fetched at once —
     *  the TV grid renders all cards immediately and the infinite scroll simply has
     *  nothing more to append. */
    fun ranking(board: RankBoard, page: Int = 1): CatalogPage {
        require(page in 1..100)
        val first=ComicRank.parse(webText("$site/rank/${board.path}?page=$page"),page,board)
        val totalPages=first.ranking?.totalPages ?: 1
        if(totalPages<=page) return first
        // Fetch the remaining pages and merge items + positions into one full board.
        val items=first.items.toMutableList()
        val positions=first.ranking!!.positions.toMutableMap()
        for(next in page+1..minOf(totalPages,100)) {
            runCatching { ComicRank.parse(webText("$site/rank/${board.path}?page=$next"),next,board) }
                .onSuccess { part ->
                    val known=items.map { it.id }.toHashSet()
                    items+=part.items.filterNot { it.id in known }
                    // Map-plus would overwrite a rank/heat captured on an earlier page
                    // with a blank one from a later page (the site only stamps rank on
                    // the first page a series appears on); keep the richer existing entry.
                    part.ranking?.positions?.forEach { (id,position) ->
                        val existing=positions[id]
                        if(existing==null || (existing.rank==null && existing.heat.isBlank()))
                            positions[id]=position
                    }
                }
        }
        return CatalogPage(items,false,ComicRanking(positions,totalPages,first.ranking!!.updatedText))
    }

    // ---------- search (website XHR) ----------

    /**
     * The website search page went client-rendered (2026-10): /search/{keyword} now
     * returns a JS-only shell with no _ROUTER_DATA, and the data moved to the XHR
     * endpoint /api/search/result?query=...&page=... (discovered via the page's
     * _SdkGlueInit bdms config). The row shape is the same searchList the SSR page
     * used to embed, so card() parses rows unchanged. The endpoint serves real
     * pagination (10 rows/page, hasMore + totalPages fields).
     */
    private fun searchResult(keyword: String, page: Int): JSONObject {
        val encoded = appApi.urlEscape(keyword)
        val body = text("$site/api/search/result?query=$encoded&page=$page", mapOf(
            "User-Agent" to webUa, "Referer" to "$site/", "Accept" to "application/json", "Accept-Language" to "zh-CN,zh;q=0.9"))
        return JSONObject(body)
    }

    fun search(keyword: String, page: Int = 1, type: ContentType = ContentType.SHORT): CatalogPage {
        require(keyword.isNotBlank() && keyword.length<=80 && page in 1..100)
        return try {
            // The website search does not constrain content type; use it for both.
            val data = searchResult(keyword, page)
            val rows = data.optJSONArray("searchList") ?: throw IOException("搜索数据结构已变化")
            val items = valid(rows.objects().map(::card))
            CatalogPage(items, items.isNotEmpty() && data.optBoolean("hasMore", false) && page < 100)
        } catch (e: IOException) {
            if (!websiteBlocked(e)) throw e
            // 2026-12-16 晚：官网搜索返回 HTTP 444 → 走 App 备用搜索（对齐上游 N3urda 0.16.35）
            appSearch(keyword, page, type)
        }
    }

    /** App 备用搜索：`/reading/bookapi/search/tab/v`（注册匿名身份 + 六头签名）。 */
    private fun appSearch(keyword: String, page: Int, type: ContentType): CatalogPage {
        if (Thread.currentThread().isInterrupted) throw IOException("请求已取消")
        val identity = playbackSession.profile(appSearchHttp)
        val values = identity.values.toMutableMap()
        for (key in listOf("version_code", "manifest_version_code", "update_version_code", "pv_player")) values[key] = "72232"
        values["version_name"] = "7.2.2.32"
        // 搜索绑定的版本与播放不同：进程内单独缓存一个 signer，避免反复换进程指纹
        val signer = synchronized(appSearchCursors) {
            appSearchSigner?.takeIf { it.first === identity }?.second
                ?: Signer({ clock() }, values).also { appSearchSigner = identity to it }
        }
        val cursor = synchronized(appSearchCursors) {
            val now = clock()
            appSearchCursors.entries.removeAll {
                now - it.value.updatedAt !in 0..300_000L ||
                    (page == 1 && it.key.first == type && it.key.second == keyword)
            }
            appSearchCursors[Triple(type, keyword, page - 1)]
        }
        if (page > 1 && cursor == null) throw IOException("搜索会话已过期，请重新搜索")
        if (cursor != null && !cursor.hasMore) return CatalogPage(emptyList(), false)
        values.putAll(linkedMapOf(
            "query" to keyword, "count" to "20",
            "offset" to (cursor?.nextOffset ?: ((page - 1) * 20)).toString(),
            "tab_type" to type.searchTab.toString(),
            "bookshelf_search_plan" to "4", "use_correct" to "true", "user_is_login" to "0",
        ))
        cursor?.let {
            if (it.searchId.isNotBlank()) values["search_id"] = it.searchId
            if (it.passback.isNotBlank()) values["passback"] = it.passback
        }
        val signed = signer.sign("https://api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/search/tab/v", values)
        val builder = Request.Builder().url(signed.url)
        signed.headers.forEach { (k, v) -> builder.header(k, v) }
        if (identity.cookie.isNotBlank()) builder.header("Cookie", identity.cookie)
        val body = RequestScope.execute(appSearchHttp.newCall(builder.build())) { response ->
            if (!response.isSuccessful) throw IOException("备用搜索服务拒绝请求（HTTP ${response.code}）")
            response.body?.string().orEmpty()
        }
        val result = AppSearchPayload.parse(body, type, keyword)
        synchronized(appSearchCursors) {
            appSearchCursors[Triple(type, keyword, page)] =
                AppSearchCursor(result.searchId, result.passback, result.nextOffset, clock(), result.hasMore)
        }
        return CatalogPage(result.items, result.hasMore && page < 100)
    }

    // ---------- search suggestions (pinyin-initials capable, from provider_hongguo_suggestions.go) ----------

    private val suggestionCache = linkedMapOf<String, Pair<Long,List<String>>>()

    /** Search suggestions for the TV keyboard: supports pinyin initials like "BFLC". Cached 2 minutes. */
    fun suggestions(query: String): List<String> {
        val keyword = SearchSuggest.normalizeKeyword(query)
        if (keyword.isBlank()) return emptyList()
        val now = System.currentTimeMillis()
        synchronized(suggestionCache) {
            suggestionCache.entries.removeAll { now >= it.value.first }
            if (suggestionCache.size >= 128) suggestionCache.remove(suggestionCache.keys.first())
            val cached = suggestionCache[keyword]
            if (cached != null && now < cached.first) return cached.second
        }
        val encoded = appApi.urlEscape(keyword)
        val body = text("$site/incent_resource/suggestion?app_id=8662&query=$encoded&count=10", mapOf(
            "User-Agent" to webUa, "Referer" to "$site/", "Accept" to "application/json", "Accept-Language" to "zh-CN,zh;q=0.9"))
        val records = SearchSuggest.parseRecords(body)
        if (records.isEmpty()) throw IOException("搜索联想暂不可用")
        val names = SearchSuggest.suggestionNames(records)
        synchronized(suggestionCache) { suggestionCache[keyword] = now + 2*60*1000L to names }
        return names
    }

    /** Enhanced search (phone-version): website page + name records merged, ranked by title match. */
    fun searchEnhanced(keyword: String, type: ContentType = ContentType.SHORT): CatalogPage {
        val query = SearchSuggest.normalizeKeyword(keyword)
        val pageResult = runCatching { search(query, 1, type) }
        val names = runCatching { nameSearch(query) }
        if (pageResult.isFailure && names.isFailure) throw IOException("搜索暂不可用，请稍后重试")
        var dramas = pageResult.getOrDefault(CatalogPage(emptyList(), false)).items
        dramas = SearchSuggest.mergeDramas(dramas, names.getOrDefault(emptyList()))
        // Season completion: query missing seasons through the name endpoint.
        if (dramas.isNotEmpty()) {
            val extraQueries = SearchSuggest.seasonQueries(query, dramas)
            for (extra in extraQueries) {
                val more = runCatching { nameSearch(extra) }.getOrDefault(emptyList())
                dramas = SearchSuggest.mergeDramas(dramas, more)
            }
        }
        val sorted = SearchSuggest.sortForQuery(dramas, query)
        val warning = when {
            pageResult.isFailure -> "红果综合搜索暂不可用，已保留名称匹配结果，可重试"
            names.isFailure -> "红果名称检索暂不可用，结果可能缺少部分剧集，可重试"
            else -> ""
        }
        return CatalogPage(sorted, sorted.isNotEmpty(), null, warning)
    }

    /** Name-search dramas from the suggestion endpoint (mirrors fetchHongguoSearchNames, count=50). */
    private fun nameSearch(keyword: String): List<Series> {
        val encoded = appApi.urlEscape(keyword)
        val body = text("$site/incent_resource/suggestion?app_id=8662&query=$encoded&count=50", mapOf(
            "User-Agent" to webUa, "Referer" to "$site/", "Accept" to "application/json", "Accept-Language" to "zh-CN,zh;q=0.9"))
        val records = SearchSuggest.parseRecords(body)
        return SearchSuggest.nameSearchDramas(records)
    }

    // ---------- related series (season siblings, search-backed) ----------

    /**
     * Other parts of the same series, for the detail page's bottom card row.
     * The detail endpoint itself carries no related-content field (recommendations
     * is always empty), so this walks the search chains with the series BASE title
     * (see [SearchSuggest.seriesBase]) and keeps rows whose own base matches.
     *
     * 2026-11-21: the old rule only understood a trailing `第N季/第N部`. Real titles also use
     *  - 篇名分卷: `魏家逆子成首辅分宗篇` / `…折桂篇`
     *  - 季号带副标题: `…第三季：翰林篇` / `…第十季：兵势篇`
     * Both degraded to "base = full title", so every candidate was filtered out and the row
     * silently disappeared (实测：两条搜索链都能召回整族 10/10，是我们自己的归组判定丢的)。
     *
     * 查询顺序：先基名（实测召回最好），不够 2 条再试原标题（老命名靠它兜底）。最多 4 个请求，
     * 通常 2 个（和旧实现一样）。行按季号升序，篇名分卷（无季号）排在最前 —— 搜索/联想
     * 给的原始顺序就是剧情顺序（分宗篇 → 折桂篇 → 第三季…）。
     */
    fun relatedSeries(id: String, title: String): List<Series> {
        val base = SearchSuggest.seriesBase(title)
        val baseKey = SearchSuggest.searchText(base)
        if (baseKey.isBlank()) return emptyList()
        fun samePart(other: Series) = other.id != id &&
            other.id.matches(Regex("[0-9]{1,30}")) &&
            SearchSuggest.sameSeriesBase(title, other.title)
        // 第 1 季没季号、只带冒号副标题时（皇帝城：不肖子孙气晕朕），基名会退化成整条标题；
        // 查询先用副标题前的主名，才能召回「皇帝城第二季：…」这样的兄弟。
        val loose = SearchSuggest.subtitleMain(title)?.let { SearchSuggest.searchText(it) }
        val queries = buildList {
            val first = if (loose != null && loose != baseKey) loose else base
            add(first)
            if (first != base && SearchSuggest.searchText(base) != SearchSuggest.searchText(first)) add(base)
            val plain = title.trim()
            if (SearchSuggest.searchText(plain) != SearchSuggest.searchText(first)) add(plain)
        }
        var merged = emptyList<Series>()
        for (query in queries) {
            val page = runCatching { search(query, 1) }.getOrDefault(CatalogPage(emptyList(), false))
            val names = runCatching { nameSearch(query) }.getOrDefault(emptyList())
            merged = SearchSuggest.mergeDramas(merged, SearchSuggest.mergeDramas(page.items, names))
            if (merged.count(::samePart) >= 2) break
        }
        return merged.filter(::samePart)
            .distinctBy { SearchSuggest.searchText(it.title) }
            .sortedBy { SearchSuggest.seasonIndex(it.title) ?: 0 }
    }

    // ---------- detail (website page) ----------

    fun detail(id: String, type: ContentType = ContentType.SHORT): Detail {
        require(id.matches(Regex("[0-9]{1,30}")))
        return try {
            detailFromWebsite(id, type)
        } catch (e: IOException) {
            // 2026-12-16 晚：官网详情页被 JS 挑战页拦截（200 但无 _ROUTER_DATA）→ 走 App 目录接口
            if (!websiteBlocked(e)) throw e
            detailFromApp(id, type)
        }
    }

    private fun detailFromWebsite(id: String, type: ContentType): Detail {
        val data = detailRouter(id)
        val loader = data.optJSONObject("loaderData") ?: throw IOException("剧集详情暂不可用")
        val page = (loader.keys().asSequence().mapNotNull { loader.optJSONObject(it) }
            .firstOrNull { it.length() > 0 && it.optJSONObject("seriesDetail") != null })
            ?: throw IOException("剧集详情暂不可用")
        val o = page.optJSONObject("seriesDetail") ?: throw IOException("剧集详情暂不可用")
        // 2026-11-27：网站只给前 3 集、且 vid 被混淆成 v1_xxx。网页元数据照用，
        // 完整分集目录改走 App 目录接口（见 EpisodeDirectory 的说明）。
        val episodes = EpisodeDirectory.fromWeb(o)
            ?: directoryEpisodes(id, EpisodeDirectory.expectedCount(o))
        val count = o.optInt("episode_cnt", episodes.size)
        val tags = o.optJSONArray("tags") ?: JSONArray()
        val series = Series(
            id,
            o.str("series_name").ifEmpty { o.str("series_title") },
            cleanUrl(o.str("series_cover")),
            o.str("series_intro"),
            o.str("episode_right_text").ifEmpty { if(count>0) "全 $count 集" else "" },
            (0 until minOf(tags.length(),5)).joinToString(" · ") { tags.optJSONObject(it)?.str("name") ?: tags.optString(it) })
        return Detail(series, episodes, type)
    }

    /**
     * 详情页偶发返回 200 但不含 `_ROUTER_DATA`（空壳页 / 风控页）。`text()` 只对 HTTP 4xx/5xx
     * 重试，这里补上空壳页重试：自动连播下一季时一下切过去失败会停在错误页，得手动点重试。
     */
    private fun detailRouter(id: String): JSONObject {
        var last: IOException? = null
        for (attempt in 1..3) {
            try {
                return extractRouter(webText("$site/detail?series_id=$id"))
            } catch (e: IOException) {
                last = e
                val msg = e.message.orEmpty()
                val emptyShell = msg.contains("页面没有内容数据") || msg.contains("页面数据格式错误") || msg.contains("页面数据不完整")
                if (!emptyShell || attempt == 3) throw e
                Thread.sleep(400L * attempt)
            }
        }
        throw last ?: IOException("剧集详情暂不可用")
    }

    /** 浏览签名器（Argsus 六头）：目录接口不需要登录或播放设备注册，与上游一致。 */
    private val browseSigner by lazy { Signer.shared { clock() } }

    /**
     * 完整分集目录（App API `/reading/bookapi/directory/all_items/v/`）。
     *
     * 网站 2026-11-27 起只暴露 3 条混淆预览 id，完整数字 id 只能从这里取。
     * 双域名回退（a/b），各自 5s 连接 / 8s 读 / 10s 总超时；失败保留最后一次异常原因。
     */
    private fun directoryEpisodes(id: String, expectedCount: Int): List<String> =
        EpisodeDirectory.fromData(appDirectory(id), expectedCount)

    /** App 目录接口的 `data`（`item_data_list` + `book_info`），双域名回退。 */
    private fun appDirectory(id: String): JSONObject {
        var failure: IOException? = null
        for (host in listOf("api5-normal-sinfonlinea.fqnovel.com", "api5-normal-sinfonlineb.fqnovel.com")) {
            if (Thread.currentThread().isInterrupted) throw IOException("请求已取消")
            val signed = browseSigner.sign(
                "https://$host/reading/bookapi/directory/all_items/v/",
                VendorConstants.device + mapOf("book_id" to id, "need_version" to "true"))
            try {
                val body = text(signed.url, signed.headers)
                val root = try { JSONObject(body) } catch (_: Exception) { throw IOException("完整分集响应格式异常") }
                val success = when {
                    root.has("code") -> root.optInt("code", -1) == 0
                    root.has("Code") -> root.optInt("Code", -1) == 0
                    else -> root.optString("message").equals("SUCCESS", ignoreCase = true)
                }
                if (!success) throw IOException("完整分集接口暂不可用")
                return root.optJSONObject("data") ?: throw IOException("完整分集数据缺失或异常")
            } catch (problem: IOException) {
                failure = problem
            }
        }
        throw IOException("完整分集暂不可用，请稍后重试", failure)
    }

    /**
     * 官网详情页被挑战页拦截时，用 App 目录接口的 `book_info` 拼出剧集信息。
     * 标题/封面/简介/标签/集数都来自 `book_info`，分集是 `item_data_list[].item_id`。
     */
    private fun detailFromApp(id: String, type: ContentType): Detail {
        val data = appDirectory(id)
        val info = data.optJSONObject("book_info") ?: throw IOException("剧集详情暂不可用")
        val expected = maxOf(info.optInt("serial_count", 0), info.optInt("drama_chapter_number", 0))
        val episodes = EpisodeDirectory.fromData(data, expected)
        val title = info.str("book_name").ifEmpty { info.str("original_book_name") }.ifEmpty { info.str("book_title") }
        if (title.isBlank()) throw IOException("剧集详情暂不可用")
        val cover = cleanUrl(info.str("thumb_url").ifEmpty { info.str("expand_thumb_url") }
            .ifEmpty { info.str("horiz_thumb_url") }.ifEmpty { info.str("detail_page_thumb_url") })
        val desc = info.str("abstract").ifEmpty { info.str("book_abstract_v2") }.ifEmpty { info.str("sub_abstract") }
        val categoryNames = runCatching {
            JSONArray(info.str("category_schema")).objects()
                .mapNotNull { it.str("name").takeIf { n -> n.isNotBlank() } }
        }.getOrDefault(emptyList())
        val tags = if (categoryNames.isNotEmpty()) categoryNames.take(5).joinToString(" · ") else info.str("tags")
        val series = Series(id, title, coverUrl(cover), desc, "全 ${episodes.size} 集", tags)
        return Detail(series, episodes, type)
    }

    // ---------- stream: channel scheduler (App API first, public MP4 fallback) ----------

    fun stream(id: String, maxQuality: Int = 1080, type: ContentType = ContentType.SHORT, metadataAhead: List<String> = emptyList(), speculative: Boolean = false): StreamInfo {
        require(id.matches(Regex("[0-9]{1,30}")))
        require(metadataAhead.size <= 2 && metadataAhead.all { it.matches(Regex("[0-9]{1,30}")) })
        // Channels live in StreamSource implementations; when an endpoint changes,
        // fix the affected channel (or add a new one to StreamSource.default) - this
        // method and the app never change.
        return streams.stream(id, maxQuality, type, metadataAhead, speculative)
    }

    /**
     * Every playable tier of one episode, TV-preference order (upstream streamLadder,
     * 2026-11-14 capability port). ONE playback-model request covers the whole ladder;
     * the app verifies each tier against the device's real decoder capabilities
     * (static probe + learned runtime failures) and plays the first one the box can
     * actually decode. This is the fix for "some episodes play only ~10 seconds":
     * boxes advertise AVC support they don't really have for portrait/oversized
     * renditions, so metadata alone is not enough - a failed tier is learned and
     * the next lower one is tried without re-requesting the model.
     */
    fun playbackTiers(
        id: String,
        maxQuality: Int = 1080,
        type: ContentType = ContentType.SHORT,
        metadataAhead: List<String> = emptyList(),
        speculative: Boolean = false,
        acceptable: (StreamInfo) -> Boolean = { true },
    ): List<StreamInfo> {
        require(id.matches(Regex("[0-9]{1,30}")))
        require(metadataAhead.size <= 2 && metadataAhead.all { it.matches(Regex("[0-9]{1,30}")) })
        return streams.ladder(id, maxQuality, type, metadataAhead, speculative, acceptable)
    }

    companion object {
        fun extractRouter(html: String): JSONObject {
            val marker=html.indexOf("_ROUTER_DATA"); if(marker<0) throw IOException("页面没有内容数据")
            val first=html.indexOf('{',marker); if(first<0) throw IOException("页面数据格式错误")
            var depth=0; var quoted=false; var escaped=false
            for(i in first until html.length) {
                val ch=html[i]
                if(quoted) { if(escaped) escaped=false else if(ch=='\\') escaped=true else if(ch=='"') quoted=false; continue }
                when(ch) { '"' -> quoted=true; '{','[' -> depth++; '}',']' -> { depth--; if(depth==0) return JSONObject(html.substring(first,i+1)) } }
            }
            throw IOException("页面数据不完整")
        }
    }
}
