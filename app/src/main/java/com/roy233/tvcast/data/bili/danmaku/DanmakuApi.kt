package com.roy233.tvcast.data.bili.danmaku

import com.roy233.tvcast.core.diagnostics.LogHub
import com.roy233.tvcast.data.auth.BiliSessionReader
import com.roy233.tvcast.data.bili.BiliApi
import com.roy233.tvcast.data.bili.BiliHttpClient
import com.roy233.tvcast.feature.danmaku.domain.DmSegment
import com.roy233.tvcast.feature.danmaku.domain.DmViewInfo
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/**
 * B 站弹幕接口。
 *
 * 只负责发请求和解码，不做缓存/调度；失败时由调用方决定是否重试。
 */
class DanmakuApi(
    private val sessionReader: BiliSessionReader,
    client: OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .build(),
) : DanmakuRemote {
    private val http = BiliHttpClient(client, BiliApi.UA)

    /** 在 IO 线程发起可取消的二进制请求。 */
    private suspend fun getBytes(url: String, purpose: String): ByteArray =
        withContext(Dispatchers.IO) {
            http.getBytesCancellable(url, purpose, sessionReader.cookie(), MAX_RESPONSE_BYTES)
        }

    /**
     * 拉取弹幕元数据。
     *
     * @param cid 视频 cid。
     */
    override suspend fun fetchView(cid: Long): DmViewInfo {
        val url = "$BASE/x/v2/dm/web/view?type=1&oid=$cid"
        val bytes = getBytes(url, "danmaku-view")
        return decode("danmaku-view", bytes, DanmakuProto::decodeView)
    }

    /**
     * 拉取一个 6 分钟分段。
     *
     * 优先 web 端点；失败时降级到 App 端点。
     *
     * @param aid 稿件 avid。
     * @param cid 视频 cid。
     * @param segmentIndex 1 开始的分段号。
     */
    override suspend fun fetchSegment(aid: Long, cid: Long, segmentIndex: Int): DmSegment =
        fetchSegmentInternal(aid, cid, segmentIndex, null, null)

    override suspend fun fetchSegmentWithPreview(
        aid: Long,
        cid: Long,
        segmentIndex: Int,
        range: LongRange,
        onPreview: suspend (DmSegment) -> Unit,
    ): DmSegment = fetchSegmentInternal(aid, cid, segmentIndex, range, onPreview)

    private suspend fun fetchSegmentInternal(
        aid: Long,
        cid: Long,
        segmentIndex: Int,
        range: LongRange?,
        onPreview: (suspend (DmSegment) -> Unit)?,
    ): DmSegment {
        val pid = if (aid > 0) "&pid=$aid" else ""
        val web = "$BASE/x/v2/dm/web/seg.so?type=1&oid=$cid$pid&segment_index=$segmentIndex"
        return try {
            val bytes = getBytes(web, "danmaku-seg")
            decodeSegment(bytes, "danmaku-seg", range, onPreview)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (webFailure: Exception) {
            val app = "$BASE/x/v2/dm/list/seg.so?type=1&oid=$cid$pid&segment_index=$segmentIndex"
            try {
                val bytes = getBytes(app, "danmaku-seg-app")
                decodeSegment(bytes, "danmaku-seg-app", range, onPreview)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (appFailure: Exception) {
                appFailure.addSuppressed(webFailure)
                throw appFailure
            }
        }
    }

    private suspend fun decodeSegment(
        bytes: ByteArray,
        purpose: String,
        range: LongRange?,
        onPreview: (suspend (DmSegment) -> Unit)?,
    ): DmSegment {
        val decodeContext = coroutineContext
        if (range != null && onPreview != null) {
            val preview =
                decode("$purpose-preview", bytes) {
                    DanmakuProto.decodeSegmentWindow(it, range) { decodeContext.ensureActive() }
                }
            onPreview(preview)
        }
        return decode(purpose, bytes) {
            DanmakuProto.decodeSegment(it) { decodeContext.ensureActive() }
        }
    }

    private suspend fun <T> decode(purpose: String, bytes: ByteArray, parser: (ByteArray) -> T): T {
        val queuedAt = System.nanoTime()
        return withContext(Dispatchers.Default) {
            val startedAt = System.nanoTime()
            val result = parser(bytes)
            val finishedAt = System.nanoTime()
            LogHub.d(
                "DanmakuApi",
                "decode purpose=$purpose bytes=${bytes.size} " +
                    "queue=${(startedAt - queuedAt) / NANOS_PER_MS}ms " +
                    "elapsed=${(finishedAt - startedAt) / NANOS_PER_MS}ms",
            )
            result
        }
    }

    private companion object {
        const val BASE = "https://api.bilibili.com"
        const val MAX_RESPONSE_BYTES = 8L * 1024 * 1024
        const val NANOS_PER_MS = 1_000_000L
    }
}
