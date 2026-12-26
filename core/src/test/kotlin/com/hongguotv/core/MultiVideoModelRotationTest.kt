package com.hongguotv.core

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Identity-blocklist self-healing (upstream b597f28) + bytevc2 compat model
 * (upstream 265472f) for MultiVideoModelStreamSource.
 *
 * A "round" is one stream() call: it walks the six-shape matrix
 * (PlaybackShapeMemory.order(), `get-v5` first by default), then does the mid-call
 * identity rotation when the route map is exhausted. Two fully-empty rounds arm the
 * rotation; the third round rotates BEFORE its requests go out.
 *
 * 2026-11-23（上游 41ba81c）：路径按「tab 前缀 / POST 前缀」匹配，因为 v5 GET 用的是
 * 无尾斜杠的官方路径，而旧 Argus GET 仍带尾斜杠——两者是同一端点。
 */
class MultiVideoModelRotationTest {

    @org.junit.Before fun resetShapeMemory() = PlaybackShapeMemory.reset()

    /** Tab endpoint (either trailing slash: v5 GET vs legacy Argus GET). */
    private fun Request.isTabPath() = url.encodedPath.startsWith(
        "/reading/bookapi/video_tab/multi_video_model/v1")

    /**
     * 矩阵首位形态的路径（2026-12-26 起是 `preload/v1` + v5，上游 tsukiyo-zero 468ba94）。
     * 中途换身份后的「补一次首选形态」打的就是它，桩要放行这一条。
     */
    private fun Request.isPreferredShapePath() =
        url.encodedPath.startsWith("/novel/player/multi_video_model/preload/v1")

    /** 当前模型端点（`video_model/v1/` + v5）：lc 补打与 lf 确认走它。 */
    private fun Request.isVideoModelPath() =
        url.encodedPath.startsWith("/novel/player/video_model/v1")

    /** POST 播放端点：旧 `multi_video_model` 系列与 11-25 的单集 `video_model` 端点。 */
    private fun Request.isPostPath() =
        url.encodedPath.startsWith("/novel/player/multi_video_model/") ||
            url.encodedPath.startsWith("/novel/player/video_model/")

    /** Always-blocked fixture: registration OK, tab + POST both empty forever. */
    private fun blockedHttp(): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val request = chain.request()
            respond(request, "", setCookie = request.url.encodedPath == "/service/2/device_register/")
        }
        .callTimeout(5, TimeUnit.SECONDS)
        .build()

    private fun source(http: OkHttpClient, session: PlaybackDeviceSession) =
        MultiVideoModelStreamSource(AppApiTransport(http), http, session,
            routes = PlaybackRoutes { 0L }, sleep = {})

    @Test
    fun twoConsecutiveEmptyRoundsRotateIdentityOnceAndTagSubsequentFailures() {
        val registrations = AtomicInteger()
        val session = PlaybackDeviceSession { registrations.incrementAndGet(); DeviceRegister.Registered("333", "444") }
        val http = blockedHttp()
        val source = source(http, session)

        // Round 1: the whole shape matrix comes back empty; the route map is drained
        // (POST shapes) so the MID-CALL rotation fires (registrations=2), the fresh
        // identity's first shape also comes back empty, and the surfaced error is
        // already tagged rotated=1.
        val first = assertThrows(EmptyPlaybackResponseException::class.java) { source.stream("123", 1080, ContentType.SHORT) }
        assertTrue(first.detail.orEmpty().contains("rotated=1"))
        assertEquals(2, registrations.get())
        // Rounds 2-3: this failure period already rotated - no second rotation.
        val second = assertThrows(EmptyPlaybackResponseException::class.java) { source.stream("123", 1080, ContentType.SHORT) }
        assertTrue(second.detail.orEmpty().contains("rotated=1"))
        assertEquals(2, registrations.get())
        val third = assertThrows(EmptyPlaybackResponseException::class.java) { source.stream("123", 1080, ContentType.SHORT) }
        assertTrue(third.detail.orEmpty().contains("rotated=1"))
        assertEquals(2, registrations.get())
    }

    @Test
    fun successfulPlaybackResetsIdentityRotationStateForTheNextIncident() {
        val registrations = AtomicInteger()
        val session = PlaybackDeviceSession { registrations.incrementAndGet(); DeviceRegister.Registered("333", "444") }
        // 首选形态（video-model+v5）对轮换后的新身份放行一次（registrations==2 之后的
        // 第一次补打），之后继续屏蔽 —— 复现上游「新身份即时恢复、但会被再次屏蔽」。
        val recoveredOnce = AtomicBoolean(false)
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                when {
                    request.url.encodedPath == "/service/2/device_register/" ->
                        respond(request, """{"device_id":"333","install_id":"444"}""", setCookie = true)
                    request.isPreferredShapePath() -> {
                        val fresh = registrations.get() == 2 && recoveredOnce.compareAndSet(false, true)
                        respond(request, if (fresh) tabModel() else "")
                    }
                    else -> respond(request, "")
                }
            }
            .callTimeout(5, TimeUnit.SECONDS)
            .build()
        val source = source(http, session)

        // Round 1: matrix empty drains the route map; the MID-CALL rotation fires
        // (fresh identity, registrations=2) and the tab call succeeds on it - ONE
        // call recovers. Success resets the healing state.
        val recovered = source.stream("123", 1080, ContentType.SHORT)
        assertEquals("https://example.test/video", recovered.url)
        assertEquals(2, registrations.get()) // rotation preceded the successful tab call
        // New incident counts fresh: round 2 drains the map again, the mid-call
        // rotation fires inside it (registrations=3), the new identity is also
        // blocked, and the error is tagged rotated=1.
        val second = assertThrows(EmptyPlaybackResponseException::class.java) { source.stream("123", 1080, ContentType.SHORT) }
        assertTrue(second.detail.orEmpty().contains("rotated=1"))
        assertEquals(3, registrations.get())
    }

    @Test
    fun rotateFailureStillCountsTheRoundAndNeverRetriesWithinThePeriod() {
        val calls = AtomicInteger()
        val session = PlaybackDeviceSession {
            if (calls.incrementAndGet() == 1) DeviceRegister.Registered("333", "444")
            else throw java.io.IOException("registration down")
        }
        val source = source(blockedHttp(), session)
        assertThrows(EmptyPlaybackResponseException::class.java) { source.stream("123", 1080, ContentType.SHORT) }
        assertThrows(EmptyPlaybackResponseException::class.java) { source.stream("123", 1080, ContentType.SHORT) }
        // Round 3: rotation attempt fails (registration down) - the period is still marked
        // rotated: no retry, the old identity keeps serving (profile stays cached).
        val third = assertThrows(EmptyPlaybackResponseException::class.java) { source.stream("123", 1080, ContentType.SHORT) }
        assertTrue(third.detail.orEmpty().contains("rotated=1"))
        assertEquals(2, calls.get()) // 1 initial registration + 1 failed rotation attempt
        // Round 4: no further rotation attempts within this failure period.
        val fourth = assertThrows(EmptyPlaybackResponseException::class.java) { source.stream("123", 1080, ContentType.SHORT) }
        assertTrue(fourth.detail.orEmpty().contains("rotated=1"))
        assertEquals(2, calls.get())
    }

    @Test
    fun bytevc2OnlyFallbackRequestsOneCompatibleModelAndPreservesOtherParameters() {
        val fallbackRequests = java.util.concurrent.CopyOnWriteArrayList<Request>()
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                when {
                    request.url.encodedPath == "/service/2/device_register/" ->
                        respond(request, """{"device_id":"333","install_id":"444"}""", setCookie = true)
                    request.isTabPath() -> respond(request, "")
                    request.isPostPath() -> respond(request, fallbackOnlyModel())
                    else -> {
                        fallbackRequests.add(request)
                        // Original fallback: all bytevc2. Compat request: returns h264.
                        if (request.url.queryParameter("force_codec") == "h264") respond(request, compatModel())
                        else respond(request, bytevc2Model())
                    }
                }
            }
            .callTimeout(5, TimeUnit.SECONDS)
            .build()
        val source = source(http, PlaybackDeviceSession())

        val info = source.stream("123", 1080, ContentType.SHORT)
        assertEquals("https://example.test/compat-video", info.url)
        assertEquals("720P", info.quality)
        assertEquals(2, fallbackRequests.size) // original + exactly one compat request
        // The compat request keeps the original URL's other parameters (token here).
        assertEquals("fixture", fallbackRequests.last().url.queryParameter("token"))
        assertEquals("0", fallbackRequests.last().url.queryParameter("codec_type"))
        assertEquals("h264", fallbackRequests.last().url.queryParameter("force_codec"))
    }

    @Test
    fun mixedCodecsSkipTheCompatRequest() {
        val fallbackRequests = java.util.concurrent.CopyOnWriteArrayList<Request>()
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                when {
                    request.url.encodedPath == "/service/2/device_register/" ->
                        respond(request, """{"device_id":"333","install_id":"444"}""", setCookie = true)
                    request.isTabPath() -> respond(request, "")
                    request.isPostPath() -> respond(request, fallbackOnlyModel())
                    else -> {
                        fallbackRequests.add(request)
                        respond(request, mixedModel())
                    }
                }
            }
            .callTimeout(5, TimeUnit.SECONDS)
            .build()
        val source = source(http, PlaybackDeviceSession())

        val info = source.stream("123", 1080, ContentType.SHORT)
        assertEquals("https://example.test/h265-video", info.url)
        assertEquals(1, fallbackRequests.size) // h265 present - no compat request
    }

    @Test
    fun currentModelOnLfRouteRecoversWhenEveryTabRouteIsEmpty() {
        // 上游 N3urda b993185（0.16.30，issue #179）：GET 与「当前 POST」在同一条线路上
        // 给出不同结果。三条 GET（b/hl/lf）全空时，官方客户端最后会在 lf 上打一次模型 POST。
        // 不补这一步，就会把「今天 GET 轴被关」误判成整轮断播（11-23 同型误判）。
        val requests = java.util.concurrent.CopyOnWriteArrayList<Request>()
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                requests += request
                when {
                    request.url.encodedPath == "/service/2/device_register/" ->
                        respond(request, """{"device_id":"333","install_id":"444"}""", setCookie = true)
                    request.method == "POST" && request.isVideoModelPath() &&
                        request.url.host == "api5-normal-lf.fqnovel.com" -> respond(request, tabModel())
                    else -> respond(request, "")
                }
            }
            .callTimeout(5, TimeUnit.SECONDS)
            .build()
        val source = source(http, PlaybackDeviceSession())

        val info = source.stream("123", 1080, ContentType.SHORT)
        assertEquals("https://example.test/video", info.url)
        // v5 GET（带 x-khronos，且不带旧 Argus 链）按 b → hl → lf 逐条试完，一次不漏。
        val v5Tabs = requests.filter {
            it.isTabPath() && it.header("x-khronos") != null && it.header("x-argus") == null
        }
        assertEquals(
            listOf(
                "api5-normal-sinfonlineb.fqnovel.com",
                "api5-normal-hl.fqnovel.com",
                "api5-normal-lf.fqnovel.com"),
            v5Tabs.map { it.url.host })
        // 收尾那一次必须是 lf 上的模型 POST（不是又一条 GET）。
        val last = requests.last()
        assertEquals("api5-normal-lf.fqnovel.com", last.url.host)
        assertEquals("POST", last.method)
        assertTrue(last.isVideoModelPath())
    }

    @Test
    fun allEmptyRoundReportsTheLfConfirmationInTheDiagnostic() {
        // 三条 GET + lf 模型都空时，错误串要带上 `alternate-model=lf/empty`，
        // 与上游 PlaybackDiagnosticException 同义 —— 看截图就能分清「全线路空」与「没试完」。
        val session = PlaybackDeviceSession { DeviceRegister.Registered("333", "444") }
        val source = source(blockedHttp(), session)
        val error = assertThrows(EmptyPlaybackResponseException::class.java) {
            source.stream("123", 1080, ContentType.SHORT)
        }
        assertTrue(
            error.detail.orEmpty(),
            error.detail.orEmpty().contains("alternate-model=lf/empty"))
    }

    // ---------- fixtures ----------

    private fun respond(request: Request, body: String, setCookie: Boolean = false): Response =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(200).message("fixture")
            .apply { if (setCookie) addHeader("Set-Cookie", "ttreq=test; Path=/") }
            .body(body.toResponseBody())
            .build()

    /** POST response whose model has only fallback_api (no inline video_list). */
    private fun fallbackOnlyModel() = JSONObject()
        .put("code", 0)
        .put("data", JSONObject().put("123", JSONObject()
            .put("video_model", JSONObject().put("fallback_api", "https://api.fqnovel.com/fallback?token=fixture"))))
        .toString()

    /** Fallback body: every offered variant is bytevc2 (TV-unplayable). */
    private fun bytevc2Model() = JSONObject()
        .put("video_info", JSONObject().put("data", JSONObject().put("video_list", JSONObject()
            .put("0", JSONObject()
                .put("main_url", "https://example.test/bytevc2-video")
                .put("codec_type", "bytevc2")
                .put("video_meta", JSONObject().put("definition", "720p").put("codec_type", "bytevc2"))))))
        .toString()

    /** Compat body: the h264 variant the compat request returns. */
    private fun compatModel() = JSONObject()
        .put("video_info", JSONObject().put("data", JSONObject().put("video_list", JSONObject()
            .put("0", JSONObject()
                .put("main_url", "https://example.test/compat-video")
                .put("codec_type", "h264")
                .put("video_meta", JSONObject().put("definition", "720p").put("codec_type", "h264"))))))
        .toString()

    /** Fallback body: h265 + bytevc2 mix - compat request must NOT trigger. */
    private fun mixedModel() = JSONObject()
        .put("video_info", JSONObject().put("data", JSONObject().put("video_list", JSONObject()
            .put("0", JSONObject()
                .put("main_url", "https://example.test/h265-video")
                .put("codec_type", "h265")
                .put("video_meta", JSONObject().put("definition", "1080p").put("codec_type", "h265")))
            .put("1", JSONObject()
                .put("main_url", "https://example.test/bytevc2-video")
                .put("codec_type", "bytevc2")
                .put("video_meta", JSONObject().put("definition", "720p").put("codec_type", "bytevc2"))))))
        .toString()

    /** Tab-endpoint success body (identity works again) for either GET signature. */
    private fun tabModel() = JSONObject()
        .put("code", 0)
        .put("data", JSONObject().put("video_model_data", JSONObject().put("123", JSONObject()
            .put("video_model", JSONObject().put("video_list", JSONObject()
                .put("0", JSONObject()
                    .put("main_url", "https://example.test/video")
                    .put("codec_type", "h264")
                    .put("video_meta", JSONObject().put("definition", "720p").put("codec_type", "h264"))))))))
        .toString()
}