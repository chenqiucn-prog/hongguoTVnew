// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.os.Handler
import android.util.Log
import com.hongguotv.core.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService

/**
 * 自由刷剧（官方「猜你喜欢」个性化流）的队列与预取状态机，从 MainActivity 抽出
 * （2026-12-17，MainActivity 上帝对象拆分第一步）。
 *
 * 只管「队列里有什么、拉取/预取到哪一步」；起播、换剧、过渡动画、键位这些
 * 需要动 Activity 视图与播放器的部分留在 MainActivity（通过回调挂回去）。
 */
class FreeFeedController(
    private val main: Handler,
    private val io: ExecutorService,
    private val prefetch: ExecutorService,
    private val discovery: DiscoveryRepository,
    private val repository: ContentRepository,
    private val isDestroyed: () -> Boolean,
    private val hiddenIds: () -> Set<String>,
    private val progressOf: (String) -> WatchProgress?,
    private val maxQuality: () -> Int,
) {
    val items = mutableListOf<Series>()
    private val details = ConcurrentHashMap<String, Detail>()
    private val streams = ConcurrentHashMap<String, Pair<Long, StreamInfo>>()
    val videos = ConcurrentHashMap<String, Pair<Long, RemoteVideo>>()
    var cursor = -1; internal set
    internal var loading = false
    /** 队列已刷到底（官方流没有更多页）。主线程读写。 */
    var ended = false; internal set
    var status = ""; internal set
    internal var generation = 0
    internal var prefetching = Int.MIN_VALUE
    private val waiters = mutableListOf<(Boolean) -> Unit>()

    /** 队列有货直接过，没货（或正在拉）就挂到 load 的等待链上。 */
    fun ensureFeed(then: (Boolean) -> Unit) {
        if (items.isNotEmpty()) { maybePrefetch(); then(true); return }
        load(then)
    }

    /** 拉一页官方推荐流（后台），回主线程追加队列；多个等待方排队，完成后逐个唤醒。 */
    fun load(then: (Boolean) -> Unit) {
        if (loading) { waiters.add(then); return }
        loading = true
        val generation = ++this.generation
        status = "正在获取推荐…"
        io.submit {
            val result = runCatching { discovery.nextPage() }
            main.post {
                if (isDestroyed() || generation != this.generation) return@post
                loading = false
                var ok = false
                result.onSuccess { page ->
                    val known = items.mapTo(HashSet()) { it.id }
                    val fresh = page.items.filterNot { it.id in known || it.id in hiddenIds() }
                    items += fresh
                    if (!page.hasMore) ended = true
                    ok = items.isNotEmpty()
                    status = if (items.isEmpty()) "推荐接口没有返回内容" else "已就绪 · ${items.size} 部候选 · ${if (discovery.lastRoute == "TAB") "个性化推荐" else "热门榜单"}"
                    Log.i("HongguoTV", "recommend page fresh=${fresh.size} total=${items.size} route=${discovery.lastRoute} note=${discovery.lastNote}")
                    maybePrefetch()
                }.onFailure { error ->
                    status = "推荐暂不可用（${error.message ?: "网络异常"}）"
                    Log.w("HongguoTV", "recommend failed", error)
                }
                val pending = waiters.toList(); waiters.clear()
                pending.forEach { it(ok) }
                then(ok)
            }
        }
    }

    /** 队列剩不到 4 部就提前续拉下一页：刷到底部不用现场等网络。 */
    private fun maybePrefetch() {
        if (ended || loading) return
        if (items.size - (cursor + 1) <= 3) load({})
    }

    /** 预取当前部后面两部的详情与首集地址；首页预热传 -1，进 feed 后传 cursor。 */
    fun prefetch(index: Int) {
        if (prefetching == index) return
        prefetching = index
        val targets = mutableListOf<Pair<Int, Pair<String, String?>>>()
        for (offset in 1..2) {
            val next = items.getOrNull(index + offset) ?: continue
            if (index < 0 && offset == 2) continue
            targets += offset to (next.id to progressOf(next.id)?.episodeId)
        }
        prefetch.submit {
            for ((offset, target) in targets) {
                val (seriesId, wantedEpisode) = target
                val detail = details[seriesId] ?: runCatching { repository.detailFeed(seriesId) }.getOrNull()
                    ?.also { details[seriesId] = it } ?: continue
                val episode = detail.episodes.firstOrNull { it == wantedEpisode } ?: detail.episodes.firstOrNull() ?: continue
                val now = android.os.SystemClock.elapsedRealtime()
                val info = streams[episode]?.takeIf { now - it.first < 10 * 60 * 1000L }?.second
                    ?: runCatching { repository.stream(episode, maxQuality(), quiet = true) }.getOrNull()
                        ?.also { streams[episode] = now to it } ?: continue
                if (offset == 1 && !videos.containsKey(episode)) {
                    runCatching { RemoteVideo(repository.http, info).prepare() }.getOrNull()?.let { prepared ->
                        while (videos.size >= 3) {
                            val oldest = videos.entries.minByOrNull { it.value.first } ?: break
                            videos.remove(oldest.key)?.second?.let { runCatching { it.close() } }
                        }
                        videos[episode] = android.os.SystemClock.elapsedRealtime() to prepared
                        Log.i("HongguoTV", "Prefetch video ready episode=$episode from=$index")
                    }
                }
                Log.i("HongguoTV", "Prefetch recommend from=$index id=$seriesId episode=$episode stream=${streams.containsKey(episode)}")
            }
        }
    }

    /** 低内存时清空重来：代价只是下次进推荐重新拉一页。 */
    fun trimMemory() {
        items.clear(); details.clear(); streams.clear()
        releaseVideos()
        cursor = -1; generation++
    }

    /** 释放取过的首集流（内存告急 / 退出时调用）。 */
    fun releaseVideos() {
        videos.values.forEach { runCatching { it.second.close() } }
        videos.clear()
    }

    /** 换剧起播（主线程）：记录游标并触发预取与续页检查。 */
    fun markPlayed(index: Int) {
        cursor = index
        ended = false
        maybePrefetch()
    }

    /** 详情页/播放页需要读缓存时的只读访问器。 */
    fun cachedDetail(id: String): Detail? = details[id]
    fun cachedStream(id: String): StreamInfo? = streams[id]?.second
    fun cachedStreamAge(id: String): Long = streams[id]?.first?.let { android.os.SystemClock.elapsedRealtime() - it } ?: -1L
    fun putCachedStream(id: String, info: StreamInfo) { streams[id] = android.os.SystemClock.elapsedRealtime() to info }
    fun putCachedDetail(id: String, d: Detail) { details[id] = d }
    fun takeVideo(id: String): Pair<Long, RemoteVideo>? = videos.remove(id)
}
