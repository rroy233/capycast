package com.roy233.tvcast.feature.danmaku.presentation

import master.flame.danmaku.danmaku.model.Duration
import master.flame.danmaku.danmaku.model.R2LDanmaku
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RollingDanmakusTest {
    @Test
    fun `backed render window stays valid while expired items are reclaimed`() {
        var now = 0L
        val items = RollingDanmakus { now }
        repeat(32) { items.addItem(item(it.toLong(), 8_000, it)) }
        val window = items.sub(0, 20_000)!!
        val active = item(9_000, 8_000, 32)
        assertTrue(window.addItem(active))
        items.addItem(active)
        now = 10_000
        repeat(31) { items.addItem(item(11_000L + it, 8_000, it)) }

        assertTrue(items.contains(active))
        assertTrue(window.contains(active))
        assertEquals(32, items.size())
    }

    @Test
    fun `pruning keeps active and future items and removes expired items`() {
        var now = 0L
        val items = RollingDanmakus { now }
        val expired = item(0, 4_000, 0)
        val active = item(0, 8_000, 1)
        val future = item(20_000, 8_000, 2)
        items.addItem(expired)
        items.addItem(active)
        items.addItem(future)
        now = 5_000
        repeat(29) { items.addItem(item(20_001L + it, 8_000, it + 3)) }

        assertFalse(items.contains(expired))
        assertTrue(items.contains(active))
        assertTrue(items.contains(future))
        assertEquals(31, items.size())
    }

    @Test
    fun `reused indices keep distinct entries at the same time`() {
        val items = RollingDanmakus { 0L }
        val first = item(1_000, 8_000, 3)
        val second = item(1_000, 8_000, 3)

        assertTrue(items.addItem(first))
        assertTrue(items.addItem(second))
        assertEquals(2, items.size())
    }

    private fun item(time: Long, duration: Long, index: Int) =
        R2LDanmaku(Duration(duration)).apply {
            setTime(time)
            this.index = index
        }
}
