package com.roy233.tvcast.feature.danmaku.domain

/** Deterministic projection of source comments onto a bounded display timeline. */
object DanmakuTimelinePolicy {
    const val MERGE_WINDOW_MS = 15_000L
    const val MAX_PER_SECOND = 8

    fun project(items: List<DanmakuItem>): List<DanmakuItem> {
        val groups = LinkedHashMap<Pair<Long, String>, MutableList<DanmakuItem>>()
        items.sortedWith(compareBy<DanmakuItem> { it.progressMs }.thenBy { it.id }).forEach { item
            ->
            if (item.progressMs >= 0) {
                groups
                    .getOrPut(item.progressMs.toLong() / MERGE_WINDOW_MS to item.content) {
                        ArrayList()
                    }
                    .add(item)
            }
        }
        val merged =
            groups.values.map { group ->
                val first = group.first()
                if (group.size == 1) first
                else first.copy(content = "${first.content} x${group.size}")
            }
        return merged
            .groupBy { it.progressMs / 1000 }
            .values
            .flatMap { second ->
                second
                    .sortedWith(
                        compareByDescending<DanmakuItem> { it.weight }
                            .thenBy { it.progressMs }
                            .thenBy { it.id },
                    )
                    .take(MAX_PER_SECOND)
            }
            .sortedWith(compareBy<DanmakuItem> { it.progressMs }.thenBy { it.id })
    }
}
