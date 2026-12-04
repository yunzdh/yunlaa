package com.example.cloudbrowser

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.webkit.WebView
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.min

/**
 * 承载 WebView 的手势容器，提供三类手势：
 *
 *  1. 从左边缘向右滑  → 后退
 *  2. 从右边缘向左滑  → 前进
 *  3. 页面已在顶部时下拉 → 刷新
 *
 * 设计要点：
 *  - 只在边缘区、或页面确实处于顶部时才拦截，不抢 WebView 的正常滚动。
 *  - 一旦判定不是我们的手势，立刻把后续事件让给子 View，避免页面卡住。
 *  - 横滑过程中会平移 WebView 给一点跟随感，松手后弹性回位。
 */
class GestureFrameLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    interface Listener {
        fun onSwipeBack()
        fun onSwipeForward()
        fun onPullRefresh()

        /** 下拉进度，0f..1f，用于驱动指示器 */
        fun onPullProgress(fraction: Float)

        /** 手势结束但未触发动作，用于收起指示器 */
        fun onGestureCancelled()
    }

    var listener: Listener? = null

    /** 由 Activity 在页面状态变化时同步 */
    var canSwipeBack: Boolean = false
    var canSwipeForward: Boolean = false

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val edgeWidth = dp(48)
    private val pullThreshold = dp(72)

    private var downX = 0f
    private var downY = 0f
    private var resolved = false
    private var mode = NONE

    private companion object {
        const val NONE = 0
        const val BACK = 1
        const val FORWARD = 2
        const val REFRESH = 3
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun webView(): WebView? {
        // 多标签页时所有 WebView 都是子 View，只有可见的那个才是当前标签
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c is WebView && c.visibility == android.view.View.VISIBLE) return c
        }
        return null
    }

    private fun pageAtTop(): Boolean {
        val w = webView() ?: return true
        return !w.canScrollVertically(-1)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                resolved = false
                mode = NONE
            }

            MotionEvent.ACTION_MOVE -> {
                if (resolved) return mode != NONE

                val dx = ev.x - downX
                val dy = ev.y - downY

                if (abs(dx) > touchSlop && abs(dx) > abs(dy) * 1.5f) {
                    // 横向手势：只有从边缘起手才算
                    if (downX <= edgeWidth && canSwipeBack) {
                        mode = BACK
                        resolved = true
                        return true
                    }
                    if (downX >= width - edgeWidth && canSwipeForward) {
                        mode = FORWARD
                        resolved = true
                        return true
                    }
                    resolved = true
                    return false
                }

                if (dy > touchSlop * 2 && abs(dy) > abs(dx) * 1.5f) {
                    // 纵向手势：只有在页面顶部往下拉才是刷新
                    if (pageAtTop()) {
                        mode = REFRESH
                        resolved = true
                        return true
                    }
                    resolved = true
                    return false
                }

                if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                    // 斜着动，判不出意图，让给子 View
                    resolved = true
                    return false
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                resolved = false
                mode = NONE
            }
        }
        return false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                when (mode) {
                    BACK -> {
                        val dx = ev.x - downX
                        val offset = dx.coerceIn(0f, width * 0.45f)
                        webView()?.translationX = offset * 0.55f
                    }

                    FORWARD -> {
                        val dx = downX - ev.x
                        val offset = dx.coerceIn(0f, width * 0.45f)
                        webView()?.translationX = -offset * 0.55f
                    }

                    REFRESH -> {
                        val dy = ev.y - downY
                        val fraction = (dy / (pullThreshold * 2.2f)).coerceIn(0f, 1f)
                        listener?.onPullProgress(fraction)
                    }

                    else -> return super.onTouchEvent(ev)
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                val dx = ev.x - downX
                val dy = ev.y - downY
                when (mode) {
                    BACK -> {
                        settleBack()
                        if (dx > width * 0.18f) listener?.onSwipeBack()
                    }

                    FORWARD -> {
                        settleBack()
                        if (-dx > width * 0.18f) listener?.onSwipeForward()
                    }

                    REFRESH -> {
                        if (dy > pullThreshold) listener?.onPullRefresh()
                        else listener?.onGestureCancelled()
                    }
                }
                mode = NONE
                resolved = false
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                if (mode == BACK || mode == FORWARD) settleBack()
                if (mode == REFRESH) listener?.onGestureCancelled()
                mode = NONE
                resolved = false
                return true
            }
        }
        return super.onTouchEvent(ev)
    }

    private fun settleBack() {
        val w = webView() ?: return
        w.animate().translationX(0f).setDuration(140).start()
    }
}
