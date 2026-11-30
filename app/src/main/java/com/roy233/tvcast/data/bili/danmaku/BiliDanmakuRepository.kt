package com.roy233.tvcast.data.bili.danmaku

import com.roy233.tvcast.feature.danmaku.domain.DanmakuRepository
import com.roy233.tvcast.feature.danmaku.domain.DanmakuSegmentKey
import com.roy233.tvcast.feature.danmaku.domain.DmSegment
import com.roy233.tvcast.feature.danmaku.domain.DmViewInfo
import com.roy233.tvcast.feature.danmaku.domain.VodDanmakuContent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 弹幕数据缓存。
 *
 * 缓存键为内容身份：分段按 `(aid, cid) + 段号`，元数据按 `(aid, cid)`；跨会话保留最近 4 条。 网络请求在锁外执行，避免预取阻塞当前段读取。
 */
class BiliDanmakuRepository(
    private val remote: DanmakuRemote,
) : DanmakuRepository {

    private data class CachedSegment(val segment: DmSegment, val bytes: Long)

    private val segmentCache = LinkedHashMap<DanmakuSegmentKey, CachedSegment>(8, 0.75f, true)
    private val viewCache = LinkedHashMap<VodDanmakuContent, DmViewInfo>(8, 0.75f, true)

    /** 读取元数据；已按内容身份缓存则直接返回。 */
    override suspend fun view(content: VodDanmakuContent): DmViewInfo {
        synchronized(viewCache) {
            viewCache[content]?.let {
                return it
            }
        }
        val loaded = remote.fetchView(content.cid)
        synchronized(viewCache) {
            viewCache[content] = loaded
            trim(viewCache)
        }
        return loaded
    }

    /** 读取分段；已按内容身份与段号缓存则直接返回。 */
    override suspend fun segment(key: DanmakuSegmentKey): DmSegment {
        synchronized(segmentCache) {
            segmentCache[key]?.let {
                return it.segment
            }
        }
        val loaded = remote.fetchSegment(key.content.aid, key.content.cid, key.index)
        cacheSegment(key, loaded)
        return loaded
    }

    override suspend fun segmentWithPreview(
        key: DanmakuSegmentKey,
        range: LongRange,
        onPreview: suspend (DmSegment) -> Unit,
    ): DmSegment {
        synchronized(segmentCache) {
            segmentCache[key]?.let {
                return it.segment
            }
        }
        val loaded =
            remote.fetchSegmentWithPreview(
                key.content.aid,
                key.content.cid,
                key.index,
                range,
                onPreview,
            )
        cacheSegment(key, loaded)
        return loaded
    }

    private suspend fun cacheSegment(key: DanmakuSegmentKey, loaded: DmSegment) {
        val bytes = withContext(Dispatchers.Default) { estimatedBytes(loaded) }
        synchronized(segmentCache) {
            segmentCache[key] = CachedSegment(loaded, bytes)
            trim(segmentCache)
            while (
                segmentCache.values.sumOf { it.bytes } > MAX_CACHE_BYTES &&
                    segmentCache.isNotEmpty()
            ) {
                segmentCache.remove(segmentCache.keys.first())
            }
        }
    }

    private fun <K, V> trim(cache: LinkedHashMap<K, V>) {
        while (cache.size > MAX_ENTRIES) {
            val oldest = cache.keys.firstOrNull() ?: break
            cache.remove(oldest)
        }
    }

    private fun estimatedBytes(segment: DmSegment): Long =
        segment.items.sumOf { 128L + 2L * (it.content.length + it.midHash.length) } +
            segment.aiFlags.size * 48L

    private companion object {
        const val MAX_ENTRIES = 4
        const val MAX_CACHE_BYTES = 16L * 1024 * 1024
    }
}
