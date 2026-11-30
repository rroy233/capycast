package com.roy233.tvcast.feature.danmaku.domain

import java.util.Collections
import java.util.PriorityQueue

/** Deterministic projection of source comments onto a bounded display timeline. */
object DanmakuTimelinePolicy {
    const val MERGE_WINDOW_MS = 15_000L
    const val MAX_PER_SECOND = 8

    private class Group(var first: DanmakuItem, var sourceOrder: Int, var count: Int = 1)

    private val timelineOrder =
        compareBy<Group> { it.first.progressMs }.thenBy { it.first.id }.thenBy { it.sourceOrder }
    private val priorityOrder =
        compareByDescending<Group> { it.first.weight }
            .thenBy { it.first.progressMs }
            .thenBy { it.first.id }
            .thenBy { it.sourceOrder }
    private val worstFirstOrder = Collections.reverseOrder(priorityOrder)

    /** Project whole merge buckets that overlap a requested media-time range. */
    fun projectWindow(
        items: List<DanmakuItem>,
        startMs: Long,
        endMs: Long,
        checkCancelled: () -> Unit = {},
    ): List<DanmakuItem> {
        if (endMs < startMs || endMs < 0) return emptyList()
        val firstBucket = startMs.coerceAtLeast(0) / MERGE_WINDOW_MS
        val lastBucket = endMs / MERGE_WINDOW_MS
        val selected = ArrayList<DanmakuItem>()
        items.forEachIndexed { index, item ->
            if (index % CANCELLATION_CHECK_INTERVAL == 0) checkCancelled()
            if (
                item.progressMs >= 0 &&
                    item.progressMs.toLong() / MERGE_WINDOW_MS in firstBucket..lastBucket
            )
                selected.add(item)
        }
        return project(selected, checkCancelled)
    }

    fun project(items: List<DanmakuItem>, checkCancelled: () -> Unit = {}): List<DanmakuItem> {
        // Group first without sorting the entire input. Each group retains the same representative
        // that the time/id stable ordering would have selected.
        val windows = HashMap<Long, MutableMap<String, Group>>()
        items.forEachIndexed { index, item ->
            if (index % CANCELLATION_CHECK_INTERVAL == 0) checkCancelled()
            if (item.progressMs >= 0) {
                val groups =
                    windows.getOrPut(item.progressMs.toLong() / MERGE_WINDOW_MS) { HashMap() }
                val group = groups[item.content]
                if (group == null) {
                    groups[item.content] = Group(item, index)
                } else {
                    group.count++
                    if (
                        item.progressMs < group.first.progressMs ||
                            (item.progressMs == group.first.progressMs && item.id < group.first.id)
                    ) {
                        group.first = item
                        group.sourceOrder = index
                    }
                }
            }
        }

        // Keep only the best eight candidates for each second before sorting the result.
        val seconds = HashMap<Int, PriorityQueue<Group>>()
        var processed = 0
        for (window in windows.values) {
            for (group in window.values) {
                if (processed++ % CANCELLATION_CHECK_INTERVAL == 0) checkCancelled()
                val second = group.first.progressMs / 1_000
                val best =
                    seconds.getOrPut(second) {
                        PriorityQueue(MAX_PER_SECOND, worstFirstOrder)
                    }
                if (best.size < MAX_PER_SECOND) {
                    best.add(group)
                } else if (priorityOrder.compare(group, best.peek()) < 0) {
                    best.poll()
                    best.add(group)
                }
            }
        }
        val selected = ArrayList<Group>(seconds.size * MAX_PER_SECOND)
        seconds.values.forEach { selected.addAll(it) }
        selected.sortWith(timelineOrder)
        return selected.map { group ->
            if (group.count == 1) group.first
            else group.first.copy(content = "${group.first.content} x${group.count}")
        }
    }

    private const val CANCELLATION_CHECK_INTERVAL = 128
}
