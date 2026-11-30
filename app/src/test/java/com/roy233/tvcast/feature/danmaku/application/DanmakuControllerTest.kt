package com.roy233.tvcast.feature.danmaku.application

import com.roy233.tvcast.feature.danmaku.domain.AiShieldLevel
import com.roy233.tvcast.feature.danmaku.domain.DanmakuItem
import com.roy233.tvcast.feature.danmaku.domain.DanmakuRenderer
import com.roy233.tvcast.feature.danmaku.domain.DanmakuRepository
import com.roy233.tvcast.feature.danmaku.domain.DanmakuSegmentKey
import com.roy233.tvcast.feature.danmaku.domain.DanmakuSettings
import com.roy233.tvcast.feature.danmaku.domain.DmSegConfig
import com.roy233.tvcast.feature.danmaku.domain.DmSegment
import com.roy233.tvcast.feature.danmaku.domain.DmViewInfo
import com.roy233.tvcast.feature.danmaku.domain.MediaClock
import com.roy233.tvcast.feature.danmaku.domain.VodDanmakuContent
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** 验证弹幕结果只由发起它的会话提交：换片之后到达的旧结果必须被丢弃。 */
class DanmakuControllerTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val renderer = RecordingRenderer()
    private val repository = LateSegmentRepository()
    private val controller =
        DanmakuController(scope, renderer, MediaClock(), repository, Dispatchers.Unconfined)

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `normal playback and segment transitions never replace the screen`() = runBlocking {
        controller.open(VIDEO_B, 1_500_000L, 0L)
        val replacements = renderer.replacements

        controller.onPlayerTime(30_000L)
        controller.onPlayerTime(60_000L)
        controller.onPlayerTime(359_000L)
        controller.onPlayerTime(360_000L)

        assertEquals(replacements, renderer.replacements)
        assertEquals("2/22/2", renderer.lastBatch().single())
        controller.onSeek(360_001L)
        assertEquals(replacements + 1, renderer.replacements)
    }

    @Test
    fun `segment transition fills overlap when the earlier neighbor fetch failed`() = runBlocking {
        var nextRequests = 0
        val repo =
            object : DanmakuRepository {
                override suspend fun view(content: VodDanmakuContent) =
                    DmViewInfo(
                        state = 0,
                        count = 0,
                        segConfig = DmSegConfig(pageSizeMs = 360_001L, total = 2),
                        playerConfig = null,
                    )

                override suspend fun segment(key: DanmakuSegmentKey): DmSegment {
                    if (key.index == 2 && ++nextRequests == 1) error("neighbor unavailable")
                    return segmentOf(key).let { segment ->
                        if (key.index == 2) {
                            segment.copy(
                                items = segment.items.map { it.copy(progressMs = 360_001) },
                            )
                        } else segment
                    }
                }
            }
        val output = RecordingRenderer()
        val subject = DanmakuController(scope, output, MediaClock(), repo, Dispatchers.Unconfined)
        subject.open(VIDEO_B, 1_000_000L, 0L)
        val replacements = output.replacements

        subject.onPlayerTime(360_000L)
        subject.onPlayerTime(360_001L)

        assertEquals(replacements, output.replacements)
        assertEquals("2/22/2", output.lastBatch().single())
    }

    @Test
    fun `open aligns the renderer timeline to the start position`() = runBlocking {
        controller.open(VIDEO_A, DURATION_MS, 12_000L)

        assertEquals(listOf(12_000L), renderer.seeks)
    }

    @Test
    fun `segment arriving after another video opened is discarded`() = runBlocking {
        controller.open(VIDEO_A, DURATION_MS, 0L)
        controller.open(VIDEO_B, DURATION_MS, 0L)

        assertEquals(listOf("2/22/1"), renderer.rendered())

        repository.completeLateSegment()

        assertEquals(listOf("2/22/1"), renderer.rendered())
    }

    @Test
    fun `seeking within the loaded segment does not fetch it again`() = runBlocking {
        controller.open(VIDEO_B, DURATION_MS, 0L)
        val requests = repository.requests.toList()

        controller.onSeek(10_000L)
        controller.onSeek(20_000L)

        assertEquals(requests, repository.requests)
        assertEquals(listOf(10_000L, 20_000L), renderer.seeks.takeLast(2))
    }

    @Test
    fun `returning to a prepared segment reuses its timeline`() = runBlocking {
        controller.open(VIDEO_B, 1_500_000L, 0L)
        controller.onSeek(360_000L)
        val requests = repository.requests.toList()

        controller.onSeek(0L)

        assertEquals(requests, repository.requests)
        assertEquals("2/22/1", renderer.lastBatch().single())
    }

    @Test
    fun `late seek result cannot replace the latest target`() = runBlocking {
        val late = LateSeekRepository()
        val output = RecordingRenderer()
        val subject = DanmakuController(scope, output, MediaClock(), late, Dispatchers.Unconfined)
        subject.open(VIDEO_B, 1_500_000L, 0L)
        subject.onSeek(360_000L)
        subject.onSeek(720_000L)
        val before = output.rendered().toList()

        late.completeAll()

        assertEquals(before, output.rendered())
        assertEquals("2/22/3", before.last())
    }

    @Test
    fun `priority window renders before full projection and seek invalidates it`() = runBlocking {
        val dispatcher = QueuedDispatcher()
        val output = RecordingRenderer()
        val subject = DanmakuController(scope, output, MediaClock(), repository, dispatcher)

        subject.open(VIDEO_B, DURATION_MS, 0L)
        assertEquals(emptyList<String>(), output.rendered())
        dispatcher.runNext() // filtering
        dispatcher.runNext() // priority window
        assertEquals(listOf("2/22/1"), output.rendered())

        subject.onSeek(5_000L)
        dispatcher.runNext() // full projection, applied at the latest seek position
        assertEquals(listOf("2/22/1", "2/22/1"), output.rendered())
        assertEquals(5_000L, output.seeks.last())
    }

    @Test
    fun `priority window is discarded when playback advances beyond its coverage`() = runBlocking {
        val dispatcher = QueuedDispatcher()
        val output = RecordingRenderer()
        val subject = DanmakuController(scope, output, MediaClock(), repository, dispatcher)

        subject.open(VIDEO_B, DURATION_MS, 0L)
        dispatcher.runNext()
        subject.onPlayerTime(6_000L)
        dispatcher.runNext()
        assertEquals(emptyList<String>(), output.rendered())
        dispatcher.runNext()
        assertEquals(listOf("2/22/1"), output.rendered())
    }

    @Test
    fun `initial segment is fetched while metadata is pending and reused`() = runBlocking {
        val delayed = DelayedViewRepository()
        val output = RecordingRenderer()
        val subject =
            DanmakuController(scope, output, MediaClock(), delayed, Dispatchers.Unconfined)

        subject.open(VIDEO_B, DURATION_MS, 0L)
        assertEquals(listOf(1), delayed.requests)
        assertEquals(emptyList<String>(), output.rendered())
        subject.onPlayerTime(0L)
        assertEquals(emptyList<String>(), output.rendered())

        delayed.completeView(state = 0)
        assertEquals(listOf("2/22/1"), output.rendered())
        assertEquals(1, delayed.requests.count { it == 1 })
    }

    @Test
    fun `speculative data is never rendered when metadata closes danmaku`() = runBlocking {
        val delayed = DelayedViewRepository()
        val output = RecordingRenderer()
        val subject =
            DanmakuController(scope, output, MediaClock(), delayed, Dispatchers.Unconfined)
        subject.open(VIDEO_B, DURATION_MS, 0L)
        delayed.completeView(state = 1)
        subject.onPlayerTime(1_000L)
        assertEquals(emptyList<String>(), output.rendered())
    }

    @Test
    fun `rebuild submits only history that can still be visible`() = runBlocking {
        val source = segmentOf(KEY_VIDEO_B).items.single()
        val items =
            listOf(
                source.copy(id = 1, progressMs = 4_000, content = "expired scroll"),
                source.copy(id = 2, progressMs = 4_001, content = "active scroll"),
                source.copy(id = 3, progressMs = 8_000, mode = 4, content = "expired fixed"),
                source.copy(id = 4, progressMs = 8_001, mode = 4, content = "active fixed"),
                source.copy(id = 5, progressMs = 13_000, content = "upcoming"),
            )
        val repo =
            object : DanmakuRepository {
                override suspend fun view(content: VodDanmakuContent) =
                    DmViewInfo(state = 0, count = 0, segConfig = SEG_CONFIG, playerConfig = null)

                override suspend fun segment(key: DanmakuSegmentKey) =
                    DmSegment(if (key.index == 1) items else emptyList(), 0, emptyMap())
            }
        val output = RecordingRenderer()
        val subject = DanmakuController(scope, output, MediaClock(), repo, Dispatchers.Unconfined)

        subject.open(VIDEO_B, DURATION_MS, 12_000L)

        assertEquals(listOf("active scroll", "active fixed", "upcoming"), output.lastBatch())
    }

    @Test
    fun `raw preview renders before full decoding and is not rebuilt when full data arrives`() =
        runBlocking {
            val previewRepo = PreviewRepository()
            val output = RecordingRenderer()
            val subject =
                DanmakuController(scope, output, MediaClock(), previewRepo, Dispatchers.Unconfined)

            subject.open(VIDEO_B, DURATION_MS, 0L)
            assertEquals(listOf("2/22/1"), output.rendered())
            previewRepo.completeFull()
            assertEquals(listOf("2/22/1"), output.rendered())
        }

    @Test
    fun `seek during raw preview rebuilds at the latest target after full decoding`() =
        runBlocking {
            val previewRepo = PreviewRepository()
            val output = RecordingRenderer()
            val subject =
                DanmakuController(scope, output, MediaClock(), previewRepo, Dispatchers.Unconfined)

            subject.open(VIDEO_B, DURATION_MS, 0L)
            subject.onSeek(5_000L)
            previewRepo.completeFull()
            assertEquals(listOf("2/22/1", "2/22/1"), output.rendered())
            assertEquals(5_000L, output.seeks.last())
        }

    @Test
    fun `raw preview waits for metadata and is discarded when uploader closed danmaku`() =
        runBlocking {
            val previewRepo = PreviewRepository(delayedView = true)
            val output = RecordingRenderer()
            val subject =
                DanmakuController(scope, output, MediaClock(), previewRepo, Dispatchers.Unconfined)

            subject.open(VIDEO_B, DURATION_MS, 0L)
            assertEquals(emptyList<String>(), output.rendered())
            previewRepo.completeView(state = 1)
            previewRepo.completeFull()
            assertEquals(emptyList<String>(), output.rendered())
        }

    @Test
    fun `seek before metadata discards the outdated raw preview`() = runBlocking {
        val previewRepo = PreviewRepository(delayedView = true)
        val output = RecordingRenderer()
        val subject =
            DanmakuController(scope, output, MediaClock(), previewRepo, Dispatchers.Unconfined)

        subject.open(VIDEO_B, DURATION_MS, 0L)
        subject.onSeek(5_000L)
        previewRepo.completeView(state = 0)
        assertEquals(emptyList<String>(), output.rendered())
        previewRepo.completeFull()
        assertEquals(listOf("2/22/1"), output.rendered())
    }

    @Test
    fun `reenabling after preview rebuilds the cleared window`() = runBlocking {
        val previewRepo = PreviewRepository()
        val output = RecordingRenderer()
        val subject =
            DanmakuController(scope, output, MediaClock(), previewRepo, Dispatchers.Unconfined)
        subject.open(VIDEO_B, DURATION_MS, 0L)

        subject.applySettings(DanmakuSettings(enabled = false))
        previewRepo.completeFull()
        subject.applySettings(DanmakuSettings(enabled = true))

        assertEquals(listOf("2/22/1", "2/22/1"), output.rendered())
    }

    @Test
    fun `changing shield while raw preview is displayed rebuilds with the new filter`() =
        runBlocking {
            val previewRepo = PreviewRepository()
            val output = RecordingRenderer()
            val subject =
                DanmakuController(scope, output, MediaClock(), previewRepo, Dispatchers.Unconfined)
            subject.open(VIDEO_B, DURATION_MS, 0L)
            assertEquals(listOf("2/22/1"), output.lastBatch())

            subject.applySettings(DanmakuSettings(aiShield = AiShieldLevel.LOW))
            previewRepo.completeFull()

            assertEquals(emptyList<String>(), output.lastBatch())
        }

    private class PreviewRepository(private val delayedView: Boolean = false) : DanmakuRepository {
        private var full: Continuation<DmSegment>? = null
        private var view: Continuation<DmViewInfo>? = null

        override suspend fun view(content: VodDanmakuContent): DmViewInfo {
            if (delayedView) return suspendCoroutine { view = it }
            return DmViewInfo(state = 0, count = 0, segConfig = SEG_CONFIG, playerConfig = null)
        }

        override suspend fun segment(key: DanmakuSegmentKey): DmSegment = segmentOf(key)

        override suspend fun segmentWithPreview(
            key: DanmakuSegmentKey,
            range: LongRange,
            onPreview: suspend (DmSegment) -> Unit,
        ): DmSegment {
            onPreview(segmentOf(key))
            return suspendCoroutine { full = it }
        }

        fun completeFull() {
            full?.resume(segmentOf(KEY_VIDEO_B))
            full = null
        }

        fun completeView(state: Int) {
            view?.resume(
                DmViewInfo(state = state, count = 0, segConfig = SEG_CONFIG, playerConfig = null),
            )
            view = null
        }
    }

    private class DelayedViewRepository : DanmakuRepository {
        private var viewContinuation: Continuation<DmViewInfo>? = null
        val requests = mutableListOf<Int>()

        override suspend fun view(content: VodDanmakuContent): DmViewInfo = suspendCoroutine {
            viewContinuation = it
        }

        override suspend fun segment(key: DanmakuSegmentKey): DmSegment {
            requests += key.index
            return segmentOf(key)
        }

        fun completeView(state: Int) {
            viewContinuation?.resume(DmViewInfo(state, 0, SEG_CONFIG, null))
            viewContinuation = null
        }
    }

    private class QueuedDispatcher : CoroutineDispatcher() {
        private val tasks = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            tasks.addLast(block)
        }

        fun runNext() = tasks.removeFirst().run()
    }

    private class LateSeekRepository : DanmakuRepository {
        private val pending = mutableListOf<Continuation<DmSegment>>()

        override suspend fun view(content: VodDanmakuContent) =
            DmViewInfo(state = 0, count = 0, segConfig = SEG_CONFIG, playerConfig = null)

        override suspend fun segment(key: DanmakuSegmentKey): DmSegment {
            if (key.index == 2) return suspendCoroutine { pending += it }
            return segmentOf(key)
        }

        fun completeAll() {
            pending.toList().forEach { it.resume(segmentOf(DanmakuSegmentKey(VIDEO_B, 2))) }
            pending.clear()
        }
    }

    /** 模拟无法被取消的旧分段请求。 */
    private class LateSegmentRepository : DanmakuRepository {
        private var lateContinuation: Continuation<DmSegment>? = null
        val requests = mutableListOf<DanmakuSegmentKey>()

        override suspend fun view(content: VodDanmakuContent): DmViewInfo =
            DmViewInfo(state = 0, count = 0, segConfig = SEG_CONFIG, playerConfig = null)

        override suspend fun segment(key: DanmakuSegmentKey): DmSegment {
            requests += key
            if (key.content == VIDEO_A) {
                return suspendCoroutine { continuation -> lateContinuation = continuation }
            }
            return segmentOf(key)
        }

        /** 让旧会话的分段在换片之后返回。 */
        fun completeLateSegment() {
            val continuation = lateContinuation ?: return
            lateContinuation = null
            continuation.resume(segmentOf(KEY_VIDEO_A))
        }
    }

    /** 记录渲染器收到的分段内容。 */
    private class RecordingRenderer : DanmakuRenderer {
        var replacements = 0
        private val segments = mutableListOf<List<String>>()

        /** 渲染器收到的时间轴定位请求。 */
        val seeks = mutableListOf<Long>()

        /** 按提交顺序返回每个分段的文本内容。 */
        fun rendered(): List<String> = segments.map { items -> items.single() }

        fun lastBatch(): List<String> = segments.last()

        override fun setContentHeight(heightPx: Int) = Unit

        override fun prepare() = Unit

        override fun applySettings(newSettings: DanmakuSettings) = Unit

        override fun replaceSegment(items: List<DanmakuItem>, level: AiShieldLevel) {
            replacements++
            segments += items.map { it.content }
        }

        override fun addSegment(items: List<DanmakuItem>, level: AiShieldLevel) {
            segments += items.map { it.content }
        }

        override fun pause() = Unit

        override fun resume() = Unit

        override fun seekTo(mediaMs: Long) {
            seeks += mediaMs
        }

        override fun clear() = Unit

        override fun release() = Unit
    }

    private companion object {
        const val DURATION_MS = 600_000L
        const val SCROLL_MODE = 1
        val VIDEO_A = VodDanmakuContent(aid = 1L, cid = 11L)
        val VIDEO_B = VodDanmakuContent(aid = 2L, cid = 22L)
        val KEY_VIDEO_A = DanmakuSegmentKey(VIDEO_A, index = 1)
        val KEY_VIDEO_B = DanmakuSegmentKey(VIDEO_B, index = 1)
        val SEG_CONFIG = DmSegConfig(pageSizeMs = 360_000L, total = 10)

        fun segmentOf(key: DanmakuSegmentKey): DmSegment =
            DmSegment(
                items =
                    listOf(
                        DanmakuItem(
                            id = 0L,
                            progressMs = (key.index - 1) * 360_000,
                            mode = SCROLL_MODE,
                            fontSize = 25,
                            color = 0xFFFFFF,
                            midHash = "",
                            content = "${key.content.aid}/${key.content.cid}/${key.index}",
                            weight = 0,
                            pool = 0,
                            attr = 0,
                            ctime = 0L,
                        ),
                    ),
                state = 0,
                aiFlags = emptyMap(),
            )
    }
}
