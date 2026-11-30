package com.roy233.tvcast.feature.danmaku.domain

import java.util.concurrent.CancellationException
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class DanmakuTimelinePolicyTest {
    private fun item(id: Long, time: Int, text: String, weight: Int = 0) =
        DanmakuItem(
            id,
            time,
            1,
            25,
            0xffffff,
            "",
            text,
            weight,
            0,
            0,
            0L,
        )

    @Test
    fun `merges exact text in aligned windows and preserves first style`() {
        val source = listOf(item(3, 15_000, "same"), item(2, 14_999, "same"), item(1, 10, "same"))
        val result = DanmakuTimelinePolicy.project(source)
        assertEquals(listOf("same x2", "same"), result.map { it.content })
        assertEquals(listOf(10, 15_000), result.map { it.progressMs })
        assertEquals("same", source.first().content)
    }

    @Test
    fun `caps each second with weight and deterministic tie breaking`() {
        val result =
            DanmakuTimelinePolicy.project((0L..11L).map { item(it, 1000, "text$it", it.toInt()) })
        assertEquals(8, result.size)
        assertEquals((4L..11L).toList(), result.map { it.id })
    }

    @Test
    fun `equal priority and identifiers retain stable input order`() {
        val input = List(12) { item(1, 1_000, "text$it", 5) }
        assertEquals(input.take(8), DanmakuTimelinePolicy.project(input))
    }

    @Test
    fun `large segment remains bounded per second regardless of input order`() {
        val input =
            (0L until 18_000L).map { id ->
                item(id, (id % 360).toInt() * 1_000, "message$id", (id % 10).toInt())
            }
        val projected = DanmakuTimelinePolicy.project(input)
        assertEquals(projected, DanmakuTimelinePolicy.project(input.reversed()))
        assertEquals(360 * DanmakuTimelinePolicy.MAX_PER_SECOND, projected.size)
    }

    @Test
    fun `optimized projection matches stable reference across varied inputs`() {
        val random = Random(8675309)
        repeat(100) {
            val input =
                List(500) { index ->
                    item(
                            id = random.nextInt(30).toLong(),
                            time = random.nextInt(-1, 45_000),
                            text = "text${random.nextInt(15)}",
                            weight = random.nextInt(-1, 12),
                        )
                        .copy(fontSize = index)
                }
            val grouped =
                input
                    .sortedWith(compareBy<DanmakuItem> { it.progressMs }.thenBy { it.id })
                    .filter { it.progressMs >= 0 }
                    .groupBy {
                        it.progressMs.toLong() / DanmakuTimelinePolicy.MERGE_WINDOW_MS to it.content
                    }
            val expected =
                grouped.values
                    .map { group ->
                        if (group.size == 1) group.first()
                        else group.first().copy(content = "${group.first().content} x${group.size}")
                    }
                    .groupBy { it.progressMs / 1_000 }
                    .values
                    .flatMap { second ->
                        second
                            .sortedWith(
                                compareByDescending<DanmakuItem> { it.weight }
                                    .thenBy { it.progressMs }
                                    .thenBy { it.id },
                            )
                            .take(DanmakuTimelinePolicy.MAX_PER_SECOND)
                    }
                    .sortedWith(compareBy<DanmakuItem> { it.progressMs }.thenBy { it.id })
            assertEquals(expected, DanmakuTimelinePolicy.project(input))
        }
    }

    @Test
    fun `adjacent segment entries share a merge window`() {
        val result =
            DanmakuTimelinePolicy.project(listOf(item(1, 14_000, "same"), item(2, 14_500, "same")))
        assertEquals(listOf("same x2"), result.map { it.content })
    }

    @Test
    fun `window projection keeps complete merge buckets and matches full projection`() {
        val input =
            listOf(
                item(1, 100, "same"),
                item(2, 14_999, "same"),
                item(3, 15_000, "other"),
                item(4, 29_999, "other"),
                item(5, 30_000, "later"),
            )
        val expected = DanmakuTimelinePolicy.project(input).filter { it.progressMs < 30_000 }
        assertEquals(expected, DanmakuTimelinePolicy.projectWindow(input, 9_000, 16_000))
    }

    @Test
    fun `live ingress merges and rejects stale sessions`() {
        val buffer = LiveDanmakuBuffer(capacity = 2)
        buffer.reset(1, true)
        val ticket = buffer.offer(1, listOf(item(1, 0, "same")))!!
        assertEquals(
            null,
            buffer.offer(
                1,
                listOf(item(2, 0, "same"), item(3, 0, "other"), item(4, 0, "overflow")),
            ),
        )
        assertEquals(listOf("same x2", "other"), buffer.drain(1, ticket, 100).map { it.content })
        buffer.reset(2, true)
        assertEquals(null, buffer.offer(1, listOf(item(5, 0, "old"))))
        assertEquals(emptyList<DanmakuItem>(), buffer.drain(2, ticket, 100))
    }

    @Test
    fun `old flush ticket cannot drain messages received after pause`() {
        val buffer = LiveDanmakuBuffer()
        buffer.reset(1, true)
        val oldTicket = buffer.offer(1, listOf(item(1, 0, "old")))!!
        buffer.reset(1, false)
        buffer.reset(1, true)
        val newTicket = buffer.offer(1, listOf(item(2, 0, "new")))!!
        assertEquals(emptyList<DanmakuItem>(), buffer.drain(1, oldTicket, 0))
        assertEquals(listOf("new"), buffer.drain(1, newTicket, 0).map { it.content })
    }

    @Test
    fun `projection checks cancellation before processing`() {
        assertThrows(CancellationException::class.java) {
            DanmakuTimelinePolicy.project(listOf(item(1, 0, "one"))) {
                throw CancellationException()
            }
        }
    }
}
