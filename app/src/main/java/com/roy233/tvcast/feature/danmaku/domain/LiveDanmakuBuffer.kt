package com.roy233.tvcast.feature.danmaku.domain

/** Thread-safe bounded ingress; only the first item supplies a group's style. */
class LiveDanmakuBuffer(private val capacity: Int = 128) {
    private val groups = LinkedHashMap<String, Pair<DanmakuItem, Int>>()
    private var generation = 0L
    private var accepting = false
    private var scheduled = false
    private var epoch = 0L

    @Synchronized
    fun reset(session: Long, enabled: Boolean) {
        generation = session
        epoch++
        accepting = enabled
        groups.clear()
        scheduled = false
    }

    /** Returns a ticket only to the producer responsible for scheduling the next flush. */
    @Synchronized
    fun offer(session: Long, items: List<DanmakuItem>): Long? {
        if (!accepting || session != generation) return null
        for (item in items) {
            val previous = groups[item.content]
            if (previous != null) {
                groups[item.content] =
                    previous.first to
                        if (previous.second == Int.MAX_VALUE) Int.MAX_VALUE else previous.second + 1
            } else if (groups.size < capacity) {
                groups[item.content] = item to 1
            }
        }
        if (groups.isEmpty() || scheduled) return null
        scheduled = true
        return epoch
    }

    @Synchronized
    fun isCurrent(session: Long, ticket: Long): Boolean =
        accepting && generation == session && epoch == ticket && scheduled

    @Synchronized
    fun drain(session: Long, ticket: Long, positionMs: Int): List<DanmakuItem> {
        if (!isCurrent(session, ticket)) return emptyList()
        val items =
            groups.values.map { (item, count) ->
                item.copy(
                    progressMs = positionMs,
                    content = if (count > 1) "${item.content} x$count" else item.content,
                )
            }
        groups.clear()
        scheduled = false
        return items
            .sortedWith(compareByDescending<DanmakuItem> { it.weight }.thenBy { it.id })
            .take(DanmakuTimelinePolicy.MAX_PER_SECOND)
    }
}
