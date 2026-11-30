package com.roy233.tvcast.data.bili.danmaku

import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class DanmakuProtoTest {

    private fun resource(name: String): ByteArray {
        return checkNotNull(javaClass.classLoader?.getResourceAsStream(name)) {
                "missing test resource: $name"
            }
            .use { it.readBytes() }
    }

    @Test
    fun decodesSegmentFields() {
        val segment = DanmakuProto.decodeSegment(resource("danmaku_seg_sample.bin"))

        assertEquals(3, segment.items.size)
        assertEquals(0, segment.state)
        assertEquals(emptyMap<Long, Int>(), segment.aiFlags)

        val first = segment.items[0]
        assertEquals(328008371L, first.id)
        assertEquals(40607, first.progressMs)
        assertEquals(1, first.mode)
        assertEquals(25, first.fontSize)
        assertEquals(16750950, first.color)
        assertEquals("eb2789fd", first.midHash)
        assertEquals("前方高能反应(～ o ～)~", first.content)
        assertEquals(9, first.weight)
        assertEquals(1382774695L, first.ctime)

        assertEquals(5, segment.items[2].mode)
    }

    @Test
    fun decodesViewMetadata() {
        val view = DanmakuProto.decodeView(resource("danmaku_view_sample.bin"))

        assertEquals(0, view.state)
        assertEquals(6000L, view.count)
        assertEquals(360000L, view.segConfig?.pageSizeMs)
        assertEquals(100, view.segConfig?.total)
        assertNull(view.playerConfig)
    }

    @Test
    fun rejectsTruncatedInput() {
        val truncated = byteArrayOf(0x0A, 0x05, 0x01)
        assertThrows(DanmakuProto.MalformedException::class.java) {
            DanmakuProto.decodeSegment(truncated)
        }
    }

    @Test
    fun rejectsEmptyInput() {
        assertThrows(DanmakuProto.MalformedException::class.java) {
            DanmakuProto.decodeSegment(ByteArray(0))
        }
    }

    @Test
    fun rejectsFieldThatWouldReadBeyondItsNestedMessage() {
        // The first item ends with an unterminated varint; the next top-level byte must not satisfy
        // it.
        val input = byteArrayOf(0x0a, 0x02, 0x08, 0x80.toByte(), 0x10, 0x00)
        assertThrows(DanmakuProto.MalformedException::class.java) {
            DanmakuProto.decodeSegment(input)
        }
    }

    @Test
    fun rejectsStringThatExtendsPastItsNestedMessage() {
        val input = byteArrayOf(0x0a, 0x03, 0x3a, 0x02, 0x61, 0x10, 0x00)
        assertThrows(DanmakuProto.MalformedException::class.java) {
            DanmakuProto.decodeSegment(input)
        }
    }

    @Test
    fun `window scan returns exactly the matching full entries`() {
        val bytes = resource("danmaku_seg_sample.bin")
        val full = DanmakuProto.decodeSegment(bytes)
        val firstTime = full.items.first().progressMs.toLong()
        val preview = DanmakuProto.decodeSegmentWindow(bytes, firstTime..firstTime)
        assertEquals(full.items.filter { it.progressMs.toLong() == firstTime }, preview.items)
        assertEquals(full.state, preview.state)
    }

    @Test
    fun `window scan rejects truncated nested data`() {
        val input = byteArrayOf(0x0a, 0x02, 0x08, 0x80.toByte(), 0x10, 0x00)
        assertThrows(DanmakuProto.MalformedException::class.java) {
            DanmakuProto.decodeSegmentWindow(input, 0L..15_000L)
        }
    }

    @Test
    fun `window scan accepts text before progress and uses the last progress field`() {
        val input = byteArrayOf(0x0a, 0x07, 0x3a, 0x01, 0x41, 0x10, 0x01, 0x10, 0x2a)
        val preview = DanmakuProto.decodeSegmentWindow(input, 42L..42L)
        assertEquals("A", preview.items.single().content)
        assertEquals(DanmakuProto.decodeSegment(input).items, preview.items)
    }

    @Test
    fun `window scan validates excluded items and keeps segment metadata`() {
        val valid =
            byteArrayOf(
                0x0a,
                0x05,
                0x3a,
                0x01,
                0x41,
                0x10,
                0x2a,
                0x10,
                0x01,
                0x1a,
                0x06,
                0x0a,
                0x04,
                0x08,
                0x01,
                0x10,
                0x02,
            )
        val full = DanmakuProto.decodeSegment(valid)
        val preview = DanmakuProto.decodeSegmentWindow(valid, 0L..1L)
        assertEquals(emptyList<Any>(), preview.items)
        assertEquals(full.state, preview.state)
        assertEquals(full.aiFlags, preview.aiFlags)

        val truncated =
            byteArrayOf(0x0a, 0x07, 0x10, 0x64, 0x3a, 0x04, 0x41, 0x42, 0x43, 0x10, 0x00)
        assertThrows(DanmakuProto.MalformedException::class.java) {
            DanmakuProto.decodeSegmentWindow(truncated, 0L..1L)
        }
    }

    @Test
    fun `large decoding cooperates with cancellation`() {
        val input = ByteArray(512) { if (it % 2 == 0) 0x0a else 0x00 }
        assertThrows(CancellationException::class.java) {
            DanmakuProto.decodeSegmentWindow(input, 0L..15_000L) { throw CancellationException() }
        }
        assertThrows(CancellationException::class.java) {
            DanmakuProto.decodeSegment(input) { throw CancellationException() }
        }
    }

    @Test
    fun `selective scan preserves full window result on unordered segment`() {
        val encoded = java.io.ByteArrayOutputStream()
        repeat(1_000) { i ->
            val entry = java.io.ByteArrayOutputStream()
            val time = ((i * 7_919) % 360_000).toLong()
            entry.write(0x3a) // content can precede progress
            entry.write(1)
            entry.write('A'.code + i % 5)
            entry.write(0x10)
            writeVarint(entry, time)
            val bytes = entry.toByteArray()
            encoded.write(0x0a)
            writeVarint(encoded, bytes.size.toLong())
            encoded.write(bytes)
        }
        val bytes = encoded.toByteArray()
        val full = DanmakuProto.decodeSegment(bytes)
        val preview = DanmakuProto.decodeSegmentWindow(bytes, 15_000L..29_999L)
        assertEquals(full.items.filter { it.progressMs in 15_000..29_999 }, preview.items)
    }

    private fun writeVarint(out: java.io.ByteArrayOutputStream, input: Long) {
        var value = input
        while (value >= 0x80) {
            out.write((value.toInt() and 0x7f) or 0x80)
            value = value ushr 7
        }
        out.write(value.toInt())
    }
}
