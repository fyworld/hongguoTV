// SPDX-License-Identifier: GPL-3.0-only
// Adapted from tsukiyo-zero/hongguoTV kotlin-tv 41ba81c (PlaybackShapes.kt); GPL-3.0-only.
// 2026-11-24 再对齐 tsukiyo-zero/hongguoTV eb960ff（新增官方 video_model/v1 端点）。
// 2026-12-26 再对齐 tsukiyo-zero/hongguoTV 468ba94 + adc3d63（完整档位形态优先 / 备用线路短暂冷却复用）。
// See kotlin-tv/NOTICE.md.
package com.hongguotv.core

/**
 * 播放模型的请求路径。
 *
 * 平台在 2026-11 反复切换：11-20 早只放 v1、11-20 晚只放 GET、11-22 恢复 player、
 * 11-23 再次只放 GET；同日晚上解禁但改按「请求画像」校验（见 [PlaybackSigner]）。
 * 11-23 深夜官方客户端改用 `POST /novel/player/video_model/v1/`（上游 eb960ff
 * 由 logcat FeatureInterceptor 与 APK 内 RpcOperation 双证），旧 `multi_video_model` 系列
 * 全部退为空体 —— 因此它是矩阵里必须预留的一条。
 *
 * [host] / [drScene] / [deviceLevel] 是路径自带的请求体差异：
 * preload 变体是官方现行端点（`reading.snssdk.com`，体 device_level=2 + dr_scene=preload）。
 */
enum class PlaybackPath(
    val label: String,
    val segment: String,
    val host: String = MobilePlayback.MODEL_BASE,
    val drScene: String? = null,
    val deviceLevel: Int = 1,
    val method: String = "POST",
    /** 请求体形态：`map`（biz_param + mixed_video_id_map）或 `flat`（扁平 snake_case）。 */
    val body: String = "map",
) {
    /**
     * 官方单集模型接口（上游 eb960ff → d859244 → N3urda dbfd925）。
     *
     * 路径**带尾部斜杠**（官方 `RpcOperation("$POST /novel/player/video_model/v1/")`），
     * 与旧端点不同，改配置时别把它去掉。
     *
     * 2026-11-25 起域名与请求体都变了：`reading.snssdk.com`（与 preload 同域）+
     * `video_id`/`biz_param`。同路径打 fqnovel 网关只回 720P 单档。
     *
     * 2026-11-26（上游 N3urda e2f9ef9 / 0.16.17）：能力等级 `device_level` 2 → 4。
     * 同机同集 A/B：level 2 要多一次 VOD 编码协商、部分样本只给 bytevc2；level 4 直接给
     * 5 档 HEVC。`video_platform` 保持 1024（level 4 + platform 3 对 preload 仍 100001）。
     *
     * 2026-12-03（上游 N3urda dbfd925 / 0.16.30，issue #179）：先跟上游换成扁平单集体，
     * 但本机同日 A/B 反证 —— 同一画像 / 同 field21=369 / flags 全零下：
     * `flat` 体 5.9KB 只回 1 档，`single` 体 20.4KB 回 5 档。因此**保留 `single`**，
     * `flat` 只在配置里留作热切换备选。真正过期的是 field21（312 → 369）。
     */
    POST_VIDEO_MODEL(
        "video-model", "novel/player/video_model/v1/",
        host = MobilePlayback.PRELOAD_BASE, deviceLevel = 4, body = "single",
    ),
    GET_VIDEO_TAB(
        "get", "reading/bookapi/video_tab/multi_video_model/v1",
        host = MobilePlayback.GET_TAB_BASE, method = "GET",
    ),
    POST_PLAYER("player", "novel/player/multi_video_model/player/v1"),
    POST_PRELOAD(
        "preload", "novel/player/multi_video_model/preload/v1",
        host = MobilePlayback.PRELOAD_BASE, drScene = "preload", deviceLevel = 4,
    ),
    POST_V1("v1", "novel/player/multi_video_model/v1"),
    ;

    companion object {
        fun byLabel(label: String?): PlaybackPath? = entries.firstOrNull { it.label == label }
    }
}

/**
 * 该路径在**指定配置**下的运行时端点：配置里没有这条就回退到 enum 内置值
 * （等价于改配置前的硬编码行为）。
 *
 * 显式传配置是为了让「配置自检」能用候选配置发请求，而不去改全局状态。
 */
fun PlaybackPath.resolve(config: PlaybackConfig): PlaybackEndpoint =
    config.endpointFor(this)
        ?: PlaybackEndpoint(
            id = label, method = method, host = host, segment = segment,
            signer = "v5", drScene = drScene, deviceLevel = deviceLevel, body = body,
        )

/** 当前生效配置下的端点（线上调用）。 */
fun PlaybackPath.resolve(): PlaybackEndpoint = resolve(PlaybackConfigStore.current())

/** 播放请求的签名规范：v5（x-khronos/x-ss-stub）与旧 Argus（x-argus/x-ladon）。 */
enum class PlaybackSigner(val label: String) {
    V5("v5"),
    ARGUS("argus"),
}

/**
 * 形态 = 路径 × 签名规范。
 *
 * 只换路径不换签名是不够的：11-23 的故障正是「路径没变、签名规范变了」，
 * 固定签名会让轮换在同一条路径上反复空转。因此把两者都纳入形态维度。
 */
data class PlaybackShape(val path: PlaybackPath, val signer: PlaybackSigner) {
    val label: String = "${path.label}-${signer.label}"

    companion object {
        /**
         * 内置矩阵（5 路径 × 2 签名 = 10 种形态，按历史验证过的优先级排列）。
         *
         * 2026-11-25（上游 d859244 / 0.1.40）：`video-model-v5` 置顶——单集模型是当前唯一
         * 能取到 1080P 多档的形态；`preload-v5` 仍活着但只回 720P 单档，退第二位。
         * 11-24 之前这条是 `preload-v5` 打头（11-23 是靠它恢复的）。
         *
         * 2026-11-24：运行时顺序可由 `configs/playback.json` 的 `order` 调整
         * （见 [all]），这样平台换优先路径时不用发版。
         */
        private val BUILTIN_ALL: List<PlaybackShape> =
            listOf(
                PlaybackShape(PlaybackPath.POST_VIDEO_MODEL, PlaybackSigner.V5),
                PlaybackShape(PlaybackPath.POST_PRELOAD, PlaybackSigner.V5),
                PlaybackShape(PlaybackPath.GET_VIDEO_TAB, PlaybackSigner.V5),
                PlaybackShape(PlaybackPath.POST_VIDEO_MODEL, PlaybackSigner.ARGUS),
                PlaybackShape(PlaybackPath.POST_PLAYER, PlaybackSigner.V5),
                PlaybackShape(PlaybackPath.POST_V1, PlaybackSigner.ARGUS),
                PlaybackShape(PlaybackPath.GET_VIDEO_TAB, PlaybackSigner.ARGUS),
                PlaybackShape(PlaybackPath.POST_V1, PlaybackSigner.V5),
                PlaybackShape(PlaybackPath.POST_PLAYER, PlaybackSigner.ARGUS),
                PlaybackShape(PlaybackPath.POST_PRELOAD, PlaybackSigner.ARGUS),
            )

        /** 指定配置下的形态顺序：`shapeOrder` 优先（未列出的保持内置顺序排在其后）。 */
        fun allFor(config: PlaybackConfig): List<PlaybackShape> {
            val configured = config.shapeOrder
            if (configured.isEmpty()) return BUILTIN_ALL
            val byLabel = BUILTIN_ALL.associateBy { it.label }
            val ordered = configured.mapNotNull { byLabel[it] }
            return ordered + BUILTIN_ALL.filter { it.label !in configured }
        }

        /** 当前生效顺序（线上调用）。 */
        val all: List<PlaybackShape> get() = allFor(PlaybackConfigStore.current())

        /**
         * 能返回完整清晰度阶梯的形态：preload 与 video_tab 返回 360P–1080P 多档；
         * 单集 `video_model/v1` 可能只返回一档 720P，仅作为兜底。
         * 2026-12-26 对齐上游 tsukiyo-zero 468ba94。
         */
        val fullLadder: List<PlaybackShape> =
            listOf(
                PlaybackShape(PlaybackPath.POST_PRELOAD, PlaybackSigner.V5),
                PlaybackShape(PlaybackPath.GET_VIDEO_TAB, PlaybackSigner.V5),
            )

        fun parse(value: String?): PlaybackShape? = allFor(PlaybackConfig.defaults()).firstOrNull { it.label == value }
            ?: all.firstOrNull { it.label == value }
    }
}

/**
 * 记住最近一次成功的形态：进程内生效，[onChange] 由 app 层接到偏好存储上。
 *
 * 顺序规则：完整档位优先，历史偏好仅在同组内优先，短期冷却除外；
 * 首选形态连续失败两次即清空，避免平台长期关掉某条组合时每次都白试。
 */
object PlaybackShapeMemory {
    @Volatile private var preferred: PlaybackShape? = null
    private val failures = mutableMapOf<PlaybackShape, Int>()

    /** 形态变化回调（null 表示清空记忆）；app 层用它把结果写进 SharedPreferences。 */
    @Volatile var onChange: ((PlaybackShape?) -> Unit)? = null

    fun current(): PlaybackShape? = preferred

    @Synchronized
    fun restore(shape: PlaybackShape?) {
        preferred = shape
        failures.clear()
        lastMiss = null
        coolingSince = null
    }

    private const val WINDOW_NS = 30_000_000_000L
    private var lastMiss: Long? = null
    private var coolingSince: Long? = null

    @Synchronized
    fun order(now: Long = System.nanoTime()): List<PlaybackShape> {
        val first = preferred
        val cooling = coolingSince?.let { now - it < WINDOW_NS } == true
        return buildList {
            // 冷却只提前一条已验证的兜底；它失效时立即尝试完整档位。
            if (first != null && (first in PlaybackShape.fullLadder || cooling)) add(first)
            PlaybackShape.fullLadder.filterTo(this) { it !in this }
            if (first != null && first !in this) add(first)
            PlaybackShape.all.filterTo(this) { it !in this }
        }
    }

    @Synchronized
    fun success(shape: PlaybackShape, missedBoth: Boolean = false, now: Long = System.nanoTime()) {
        if (shape in PlaybackShape.fullLadder) {
            lastMiss = null
            coolingSince = null
        } else if (missedBoth) {
            // 仅统计两条高清请求均失败且兜底成功的轮次；冷却命中不续期。
            if (lastMiss?.let { now - it < WINDOW_NS } == true) {
                coolingSince = now
                lastMiss = null
            } else {
                lastMiss = now
            }
        }
        failures.clear()
        if (preferred == shape) return
        preferred = shape
        onChange?.invoke(shape)
    }

    @Synchronized
    fun failure(shape: PlaybackShape) {
        val count = (failures[shape] ?: 0) + 1
        failures[shape] = count
        if (count >= 2 && preferred == shape) {
            preferred = null
            failures.clear()
            onChange?.invoke(null)
        }
    }

    /** 测试钩子：清空记忆与失败计数。 */
    internal fun reset() {
        restore(null)
        onChange = null
    }

    /**
     * 配置热更新后清空形态记忆（2026-11-24）。
     *
     * 记忆里的「上次成功形态」是按旧配置学到的；配置一变（路径/画像/常量），
     * 那条形态很可能先空转两次才被清掉，白烧配额。这里连同偏好一起重置，
     * 让新一轮直接从新配置的首选形态开始。
     */
    @Synchronized
    internal fun onConfigChanged() {
        val changed = preferred != null
        preferred = null
        failures.clear()
        lastMiss = null
        coolingSince = null
        if (changed) onChange?.invoke(null)
    }
}
