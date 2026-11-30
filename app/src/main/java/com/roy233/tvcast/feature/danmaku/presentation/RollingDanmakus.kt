package com.roy233.tvcast.feature.danmaku.presentation

import java.util.IdentityHashMap
import master.flame.danmaku.danmaku.model.BaseDanmaku
import master.flame.danmaku.danmaku.model.IDanmakus
import master.flame.danmaku.danmaku.model.android.Danmakus

/** The DFM draw task owns this collection and calls addItem while holding its draw lock. */
internal class RollingDanmakus private constructor(
    private val nowMs: () -> Long,
    private val order: StableTimeComparator,
) : Danmakus(IDanmakus.ST_BY_TIME, false, order) {
    constructor(nowMs: () -> Long) : this(nowMs, StableTimeComparator())

    private var additions = 0

    // DFM can insert through a backed time-range view before adding to the root.
    override fun size(): Int = items.size

    override fun addItem(item: BaseDanmaku): Boolean {
        val added = super.addItem(item)
        if (++additions >= PRUNE_INTERVAL) {
            additions = 0
            val now = nowMs()
            forEachSync(
                object : IDanmakus.DefaultConsumer<BaseDanmaku>() {
                    override fun accept(item: BaseDanmaku): Int {
                        if (item.actualTime > now) return ACTION_BREAK
                        if (!item.isTimeOut(now)) return ACTION_CONTINUE
                        order.forget(item)
                        return ACTION_REMOVE
                    }
                },
            )
        }
        return added
    }

    override fun clear() {
        super.clear()
        order.clear()
        additions = 0
    }

    /** DFM reuses indices after removals; retain distinct items at the same timestamp. */
    private class StableTimeComparator : IDanmakus.BaseComparator(false) {
        private val ids = IdentityHashMap<BaseDanmaku, Long>()
        private var nextId = 0L

        override fun compare(first: BaseDanmaku, second: BaseDanmaku): Int {
            val result = super.compare(first, second)
            if (result != 0 || first === second) return result
            return id(first).compareTo(id(second))
        }

        private fun id(item: BaseDanmaku): Long = ids.getOrPut(item) { nextId++ }

        fun forget(item: BaseDanmaku) {
            ids.remove(item)
        }

        fun clear() {
            ids.clear()
        }
    }

    private companion object {
        const val PRUNE_INTERVAL = 32
    }
}
