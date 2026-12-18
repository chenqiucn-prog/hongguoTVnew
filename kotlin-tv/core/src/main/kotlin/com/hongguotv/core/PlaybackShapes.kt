package com.hongguotv.core

/**
 * 取址「形态」矩阵（对齐上游 jycao2 0.1.44 修复）。
 *
 * 官方 /novel/player/ 取址接口族长期对空体/拒绝形态敏感：同一台机器换一条
 * 接口路径、或换一个签名器，结果可能完全不同。历史上 9.7MB 的「限流」误报
 * 根因正是：本地一直用「单集形态」去请求，命中官方拒绝/空体路径。0.1.44
 * 起把「路径 × 签名器」拆成可记忆、可轮转的矩阵，避免把单点失败误报成限流，
 * 并把官方真实使用的旧签名形态（argus 真四头）一并保留为兜底。
 *
 * 设计约束：
 * - 仅描述「路径 + 签名器」，不含具体参数——具体参数由 ContentRepository 组装；
 * - 形态记忆只记录「最近一次成功」的 shapeKey，不持久化任何敏感数据；
 * - 矩阵顺序即重试顺序：V5 系优先（与上游新指纹一致），ARGUS 旧形态兜底。
 */

/** 单条取址路径（不含签名器）。 */
enum class PlaybackPath(val label: String) {
    V5_SINGLE("video-model-v5"),
    V5_PRELOAD("video-model-preload-v5"),
    V5_PLAYER("video-model-player-v5"),
    LEGACY_SINGLE("video-model-legacy"),
    LEGACY_TAB("video-tab-legacy"),
}

/** 签名器类型：V5 走 [ContentRepository.argusSigner] 的 V5 分支；ARGUS 走旧四头。 */
enum class PlaybackSignerKind { V5, ARGUS }

/** 一条可记忆、可轮转的取址形态（路径 × 签名器）。 */
data class PlaybackShape(val path: PlaybackPath, val signer: PlaybackSignerKind) {
    val shapeKey: String = path.label + ":" + signer.name
}

/**
 * 形态矩阵：按「优先命中、旧形态兜底」排序。
 *
 * V5_SINGLE 为官方 0.1.44 起的主形态；ARGUS 两条为旧官方真实使用路径，
 * 在 V5 全空时兜底。矩阵顺序由 [PlaybackShapeMemory] 与重试循环共同遵循。
 */
object PlaybackShapes {
    val ALL: List<PlaybackShape> = listOf(
        PlaybackShape(PlaybackPath.V5_SINGLE, PlaybackSignerKind.V5),
        PlaybackShape(PlaybackPath.V5_PRELOAD, PlaybackSignerKind.V5),
        PlaybackShape(PlaybackPath.V5_PLAYER, PlaybackSignerKind.V5),
        // 旧签名兜底：官方旧版本真实路径（argus 真四头）。
        PlaybackShape(PlaybackPath.LEGACY_SINGLE, PlaybackSignerKind.ARGUS),
        PlaybackShape(PlaybackPath.LEGACY_TAB, PlaybackSignerKind.ARGUS),
    )

    /** 仅 V5 形态（首选，命中率高时直接走前 3 条）。 */
    val V5_ONLY: List<PlaybackShape> = ALL.filter { it.signer == PlaybackSignerKind.V5 }

    /** 仅 ARGUS 旧形态（V5 全空时兜底）。 */
    val LEGACY_ONLY: List<PlaybackShape> = ALL.filter { it.signer == PlaybackSignerKind.ARGUS }

    fun byKey(key: String): PlaybackShape? = ALL.firstOrNull { it.shapeKey == key }
}

/**
 * 形态记忆：记录最近一次「成功取到模型」的形态，供下次优先尝试。
 *
 * 约束：只存 shapeKey（无敏感数据）；可被 [ContentRepository] 持久化到
 * prefs（key=playback-shape-v1），重启后恢复。测试用 [resetForTest] 清内存态。
 */
final class PlaybackShapeMemory {
    @Volatile private var lastShape: String = PlaybackShapes.ALL.first().shapeKey

    fun current(): String = lastShape

    fun markSuccess(shape: PlaybackShape) { lastShape = shape.shapeKey }

    fun ordered(): List<PlaybackShape> {
        val list = PlaybackShapes.ALL.toMutableList()
        val preferred = list.indexOfFirst { it.shapeKey == lastShape }
        if (preferred > 0) {
            val p = list[preferred]
            list.removeAt(preferred)
            list.add(0, p)
        }
        return list
    }

    fun restore(shapeKey: String?) {
        if (shapeKey != null && PlaybackShapes.byKey(shapeKey) != null) lastShape = shapeKey
    }

    fun onChange(sink: (String) -> Unit) {
        lastShape.let { sink(it) }
    }

    fun resetForTest() { lastShape = PlaybackShapes.ALL.first().shapeKey }
}
