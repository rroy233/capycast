package com.roy233.tvcast.feature.danmaku.presentation

import android.content.Context
import android.graphics.Color
import android.os.SystemClock
import android.view.View
import com.roy233.tvcast.core.diagnostics.LogHub
import com.roy233.tvcast.feature.danmaku.domain.AiShieldLevel
import com.roy233.tvcast.feature.danmaku.domain.DanmakuAiShield
import com.roy233.tvcast.feature.danmaku.domain.DanmakuItem
import com.roy233.tvcast.feature.danmaku.domain.DanmakuRenderer
import com.roy233.tvcast.feature.danmaku.domain.DanmakuSettings
import com.roy233.tvcast.feature.danmaku.domain.MediaClock
import java.util.concurrent.atomic.AtomicLong
import master.flame.danmaku.controller.DrawHandler
import master.flame.danmaku.danmaku.model.BaseDanmaku
import master.flame.danmaku.danmaku.model.DanmakuTimer
import master.flame.danmaku.danmaku.model.Duration
import master.flame.danmaku.danmaku.model.FBDanmaku
import master.flame.danmaku.danmaku.model.FTDanmaku
import master.flame.danmaku.danmaku.model.IDanmakus
import master.flame.danmaku.danmaku.model.IDisplayer
import master.flame.danmaku.danmaku.model.L2RDanmaku
import master.flame.danmaku.danmaku.model.R2LDanmaku
import master.flame.danmaku.danmaku.model.android.DanmakuContext
import master.flame.danmaku.danmaku.model.android.Danmakus
import master.flame.danmaku.danmaku.parser.BaseDanmakuParser
import master.flame.danmaku.danmaku.util.DanmakuUtils
import master.flame.danmaku.ui.widget.DanmakuView

/**
 * DFM 适配层。
 *
 * 负责创建 [DanmakuView]、注入 [MediaDanmakuTimer]、把 [DanmakuItem] 转成 DFM 的
 * [BaseDanmaku]，并应用显示设置。布局、碰撞、绘制全部交给 DFM。
 */
class DfmDanmakuEngine(
    val view: DanmakuView,
    private val clock: MediaClock,
) : DanmakuRenderer {

    /** 供代码创建视图的便捷构造器。 */
    constructor(context: Context, clock: MediaClock) : this(DanmakuView(context), clock)

    private val mediaTimer = MediaDanmakuTimer(clock)
    private val danmakuContext = DanmakuContext.create()
    private val scrollDuration = Duration(BASE_SCROLL_MS)
    private val fixedDuration = Duration(FIXED_MS)

    private var settings = DanmakuSettings()
    private var contentHeightPx = 1080
    private var prepared = false
    private var dfmReady = false
    private var paused = false
    private val pending = ArrayDeque<DanmakuItem>()
    private var drainScheduled = false
    private val drainPending =
        object : Runnable {
            override fun run() {
                drainScheduled = false
                if (!prepared || !dfmReady || !settings.enabled) return
                val started = SystemClock.uptimeMillis()
                var processed = 0
                while (
                    pending.isNotEmpty() &&
                        processed < MAX_BATCH &&
                        SystemClock.uptimeMillis() - started < BATCH_BUDGET_MS
                ) {
                    addToView(pending.removeFirst())
                    processed++
                }
                val elapsed = SystemClock.uptimeMillis() - started
                if (elapsed > BATCH_BUDGET_MS) {
                    LogHub.w(
                        TAG,
                        "submission batch items=$processed elapsed=${elapsed}ms pending=${pending.size}",
                    )
                }
                schedulePending()
            }
        }
    private val drawingFinishedCount = AtomicLong()
    private val liveSubmittedCount = AtomicLong()
    private val liveShownCount = AtomicLong()
    /** 已提交给 DFM 的条目数。 */
    private val submittedTotal = AtomicLong()
    /** 真正开始显示的条目数；为 0 说明 DFM 没有绘制任何弹幕。 */
    private val shownTotal = AtomicLong()
    /** 提交后立即被判过期（出生即失效）的条目数。 */
    private val expiredAtAdd = AtomicLong()
    /** DFM 报告“当场弹幕全部结束”的次数。 */
    private val allFinishedTotal = AtomicLong()
    /** Completed draw tasks, independent of the number of new danmakus shown. */
    private val renderedFrames = AtomicLong()
    private val lastRenderedMediaMs = AtomicLong(-1L)
    @Volatile private var lastSubmittedTimeMs = -1L
    @Volatile private var lastShownTimeMs = -1L
    @Volatile private var liveTraceRoomId: Long? = null

    init {
        view.setBackgroundColor(Color.TRANSPARENT)
        view.isFocusable = false
        view.isClickable = false
        // 使用普通 DrawTask：CacheManagingDrawTask 只有在缓存队列真正构建后
        // 才回调 ready()；我们用空 parser 先 prepare，缓存模式会永远停在
        // dfmReady=false。禁用绘制缓存后 DrawTask.prepare() 同步 ready。
        view.enableDanmakuDrawingCache(false)
        view.setCallback(
            object : DrawHandler.Callback {
                override fun prepared() {
                    LogHub.d(TAG, "dfm callback prepared t=${view.currentTime}")
                    view.post {
                        if (!prepared) return@post
                        dfmReady = true
                        // start() 会清空 handler 队列，必须在 PREPARE 完成后再调用；
                        // 随后 resume() 才会真正进入 UPDATE 循环。
                        view.start(clock.nowMs())
                        if (!paused) view.resume() else view.pause()
                        flushPending()
                        LogHub.d(TAG, "dfm started t=${view.currentTime} pending=${pending.size}")
                    }
                }

                override fun updateTimer(timer: DanmakuTimer) = Unit

                override fun frameRendered(mediaTimeMs: Long) {
                    lastRenderedMediaMs.set(mediaTimeMs)
                    renderedFrames.incrementAndGet()
                }

                override fun danmakuShown(danmaku: BaseDanmaku) {
                    val shown = shownTotal.incrementAndGet()
                    if (shown == 1L) {
                        LogHub.d(TAG, "first shown itemTime=${danmaku.time} clock=${clock.nowMs()}")
                    }
                    if (liveTraceRoomId != null) {
                        lastShownTimeMs = danmaku.time
                        val count = liveShownCount.incrementAndGet()
                        LogHub.d(
                            TAG,
                            "shown count=$count itemTime=${danmaku.time} " + diagnosticState(),
                        )
                    }
                }

                override fun drawingFinished() {
                    allFinishedTotal.incrementAndGet()
                    if (liveTraceRoomId == null) return
                    val count = drawingFinishedCount.incrementAndGet()
                    if (count <= 3 || count % 100L == 0L) {
                        LogHub.d(TAG, "drawing finished count=$count " + diagnosticState())
                    }
                }
            },
        )
        danmakuContext.setDanmakuStyle(
            IDisplayer.DANMAKU_STYLE_STROKEN,
            view.resources.displayMetrics.density * STROKE_DP,
        )
        danmakuContext.setDanmakuTransparency(settings.opacity)
        danmakuContext.setScaleTextSize(settings.fontScale)
        danmakuContext.setMaximumVisibleSizeInScreen(settings.maxOnScreen)
        danmakuContext.preventOverlapping(
            mapOf(
                BaseDanmaku.TYPE_SCROLL_RL to true,
                BaseDanmaku.TYPE_SCROLL_LR to true,
                BaseDanmaku.TYPE_FIX_TOP to true,
                BaseDanmaku.TYPE_FIX_BOTTOM to true,
            ),
        )
        scrollDuration.setValue((settings.durationSec * 1000).toLong())
    }

    /**
     * 设置视频内容区高度，用于计算字号。
     *
     * @param heightPx 视频内容高度（不含黑边），单位像素。
     */
    override fun setContentHeight(heightPx: Int) {
        if (heightPx > 0) contentHeightPx = heightPx
    }

    /** 视图完成布局后调用；可重复调用，内部只 prepare 一次。 */
    override fun prepare() {
        if (prepared || view.width <= 0 || view.height <= 0) {
            LogHub.i(TAG, "prepare skip prepared=$prepared size=${view.width}x${view.height}")
            return
        }
        val parser = ListDanmakuParser(emptyList()).apply { setTimer(mediaTimer) }
        view.prepare(parser, danmakuContext)
        prepared = true
        LogHub.i(
            TAG,
            "prepare requested size=${view.width}x${view.height} pending=${pending.size} " +
                "t=${clock.nowMs()}",
        )
        if (!settings.enabled) view.visibility = View.GONE
    }

    /**
     * 追加一个分段的弹幕。
     *
     * @param items 原始条目。
     * @param level 智能云屏蔽档位。
     */
    override fun addSegment(items: List<DanmakuItem>, level: AiShieldLevel) {
        if (!settings.enabled) return
        val filtered = DanmakuAiShield.filter(items, level)
        val minTime = filtered.minOfOrNull { it.progressMs }
        val maxTime = filtered.maxOfOrNull { it.progressMs }
        val now = clock.nowMs()
        LogHub.d(
            TAG,
            "addSegment items=${items.size} filtered=${filtered.size} level=$level " +
                "minTime=${minTime ?: "none"} maxTime=${maxTime ?: "none"} " +
                "dueNow=${filtered.count { it.progressMs <= now }} " +
                diagnosticState(),
        )
        val accepted = filtered.take((MAX_PENDING - pending.size).coerceAtLeast(0))
        accepted.forEach(pending::addLast)
        if (accepted.size < filtered.size) {
            LogHub.w(
                TAG,
                "submission overflow accepted=${accepted.size} dropped=${filtered.size - accepted.size}",
            )
        }
        schedulePending()
    }

    /** 替换当前分段（设置变化/seek 后重建）。 */
    override fun replaceSegment(items: List<DanmakuItem>, level: AiShieldLevel) {
        cancelPending()
        if (prepared) view.removeAllDanmakus(true)
        addSegment(items, level)
        if (prepared && dfmReady) {
            view.seekTo(clock.nowMs())
            // DFM 的 seek 会结束更新循环；播放中的重建必须显式恢复。
            if (!paused) view.resume()
        }
    }

    /** 应用显示设置。 */
    override fun applySettings(newSettings: DanmakuSettings) {
        if (newSettings.opacity != settings.opacity) {
            danmakuContext.setDanmakuTransparency(newSettings.opacity)
        }
        if (newSettings.fontScale != settings.fontScale) {
            danmakuContext.setScaleTextSize(newSettings.fontScale)
        }
        if (newSettings.maxOnScreen != settings.maxOnScreen) {
            danmakuContext.setMaximumVisibleSizeInScreen(newSettings.maxOnScreen)
        }
        if (newSettings.durationSec != settings.durationSec) {
            scrollDuration.setValue((newSettings.durationSec * 1000).toLong())
        }
        if (newSettings.enabled != settings.enabled) {
            view.visibility = if (newSettings.enabled) View.VISIBLE else View.GONE
            if (!newSettings.enabled) cancelPending()
        }
        settings = newSettings
    }

    /** 暂停。 */
    override fun pause() {
        paused = true
        if (prepared) {
            LogHub.d(TAG, "pause t=${view.currentTime}")
            view.pause()
        }
    }

    /** 恢复。 */
    override fun resume() {
        paused = false
        if (prepared) {
            LogHub.d(TAG, "resume t=${view.currentTime} prepared=${view.isPrepared}")
            view.resume()
        }
    }

    /** 跳到指定媒体时间。 */
    override fun seekTo(mediaMs: Long) {
        if (prepared) {
            LogHub.d(TAG, "seekTo $mediaMs from t=${view.currentTime}")
            view.seekTo(mediaMs)
        }
    }

    /**
     * 开始新的媒体时间轴。DFM 的 removeAllDanmakus 只清空条目，保留上一会话的 渲染窗口起点；必须 seek 才能让从零计时的直播弹幕进入绘制窗口。
     * 调用方在时间轴重置后根据播放状态调用 resume 或 pause。
     */
    fun resetForSession(positionMs: Long) {
        LogHub.d(TAG, "reset session position=$positionMs " + diagnosticState())
        clear()
        if (prepared && dfmReady) seekTo(positionMs.coerceAtLeast(0L))
    }

    /** 清空屏幕上的弹幕与等待队列。 */
    override fun clear() {
        LogHub.d(TAG, "clear before " + diagnosticState())
        cancelPending()
        if (prepared) view.removeAllDanmakus(true)
        submittedTotal.set(0)
        shownTotal.set(0)
        expiredAtAdd.set(0)
        allFinishedTotal.set(0)
        renderedFrames.set(0)
        lastRenderedMediaMs.set(-1L)
        LogHub.d(TAG, "clear after " + diagnosticState())
    }

    /** 只在直播会话输出逐条渲染诊断，避免点播分段填满有限的日志缓冲区。 */
    fun setLiveTraceRoom(roomId: Long?) {
        liveTraceRoomId = roomId
        drawingFinishedCount.set(0)
        liveSubmittedCount.set(0)
        liveShownCount.set(0)
        lastSubmittedTimeMs = -1L
        lastShownTimeMs = -1L
    }

    /** 只记录时间轴和视图状态，不记录弹幕正文或用户信息。 */
    fun diagnosticState(): String =
        "liveRoom=${liveTraceRoomId ?: "none"} clock=${clock.nowMs()} " +
            "timer=${mediaTimer.currMillisecond} " +
            "viewTime=${view.currentTime} ready=$dfmReady prepared=$prepared " +
            "enginePaused=$paused viewPaused=${view.isPaused} " +
            "visible=${view.visibility} shown=${view.isShown} attached=${view.isAttachedToWindow} " +
            "alpha=${view.alpha} size=${view.width}x${view.height} pending=${pending.size} " +
            "submitted=${liveSubmittedCount.get()} shownCount=${liveShownCount.get()} " +
            "lastSubmitted=$lastSubmittedTimeMs lastShown=$lastShownTimeMs " +
            "frames=${renderedFrames.get()} lastFrameMedia=${lastRenderedMediaMs.get()}"

    /** 渲染器自检快照：时间轴、暂停状态与提交计数。 */
    override fun renderDiagnostics(): String =
        "clock=${clock.nowMs()} frozen=${clock.isFrozen} timer=${mediaTimer.currMillisecond} " +
            "viewTime=${view.currentTime} enginePaused=$paused viewPaused=${view.isPaused} " +
            "prepared=$prepared ready=$dfmReady pending=${pending.size} " +
            "submitted=${submittedTotal.get()} shown=${shownTotal.get()} " +
            "expiredAtAdd=${expiredAtAdd.get()} allFinished=${allFinishedTotal.get()} " +
            "frames=${renderedFrames.get()} lastFrameMedia=${lastRenderedMediaMs.get()} " +
            "visible=${view.visibility} attached=${view.isAttachedToWindow} " +
            "size=${view.width}x${view.height}"

    /** 释放 DFM 资源。 */
    override fun release() {
        if (prepared) {
            view.release()
            prepared = false
        }
        cancelPending()
    }

    private fun flushPending() {
        schedulePending()
    }

    private fun schedulePending() {
        if (pending.isEmpty() || drainScheduled || !prepared || !dfmReady || !settings.enabled)
            return
        drainScheduled = true
        view.postOnAnimation(drainPending)
    }

    private fun cancelPending() {
        pending.clear()
        view.removeCallbacks(drainPending)
        drainScheduled = false
    }

    private fun addToView(item: DanmakuItem) {
        val danmaku = toDfm(item)
        if (liveTraceRoomId != null) {
            LogHub.d(
                TAG,
                "submit itemTime=${item.progressMs} mode=${item.mode} " + diagnosticState(),
            )
        }
        view.addDanmaku(danmaku)
        submittedTotal.incrementAndGet()
        if (danmaku.isTimeOut) expiredAtAdd.incrementAndGet()
        if (liveTraceRoomId != null) {
            lastSubmittedTimeMs = item.progressMs.toLong()
            liveSubmittedCount.incrementAndGet()
            LogHub.d(
                TAG,
                "submitted itemTime=${item.progressMs} timedOut=${danmaku.isTimeOut} " +
                    diagnosticState(),
            )
        }
    }

    private fun toDfm(item: DanmakuItem): BaseDanmaku {
        val danmaku =
            when (item.mode) {
                4 -> FBDanmaku(fixedDuration)
                5 -> FTDanmaku(fixedDuration)
                6 -> L2RDanmaku(scrollDuration)
                else -> R2LDanmaku(scrollDuration)
            }
        danmaku.text = item.content
        danmaku.textSize = fontPx(item.fontSize)
        danmaku.textColor = 0xFF000000.toInt() or (item.color and 0xFFFFFF)
        danmaku.textShadowColor = if (isLight(item.color)) Color.BLACK else Color.WHITE
        danmaku.setTime(item.progressMs.toLong())
        DanmakuUtils.fillText(danmaku, item.content)
        return danmaku
    }

    private fun fontPx(fontSize: Int): Float {
        return (fontSize * contentHeightPx / REFERENCE_HEIGHT * BASE_FONT_FACTOR).coerceAtLeast(
            MIN_FONT_PX,
        )
    }

    private fun isLight(color: Int): Boolean {
        val red = (color shr 16) and 0xFF
        val green = (color shr 8) and 0xFF
        val blue = color and 0xFF
        return red * 0.299f + green * 0.587f + blue * 0.114f > 186f
    }

    private class ListDanmakuParser(
        private val items: List<BaseDanmaku>,
    ) : BaseDanmakuParser() {

        override fun parse(): IDanmakus {
            val result = Danmakus(IDanmakus.ST_BY_TIME)
            items.forEach { result.addItem(it) }
            return result
        }
    }

    private companion object {
        const val TAG = "DfmDanmaku"
        const val BASE_SCROLL_MS = 8_000L
        const val FIXED_MS = 4_000L
        const val REFERENCE_HEIGHT = 438f
        const val BASE_FONT_FACTOR = 0.8f
        const val MIN_FONT_PX = 12f
        const val STROKE_DP = 1.2f
        const val MAX_BATCH = 16
        const val BATCH_BUDGET_MS = 4L
        const val MAX_PENDING = 512
    }
}
