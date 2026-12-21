package com.hentaipark.hentai_park

import android.animation.ValueAnimator
import android.graphics.Rect
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.TouchDelegate
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator

/** 视频控制层的时长与曲线。系统关闭动画时直接落终态。 */
internal object VideoMotion {
    const val FAST = 140L
    const val QUICK = 180L
    const val STANDARD = 240L
    const val ICON_FAST = FAST * 8 / 5
    const val ICON_HALF = FAST * 4 / 5

    val EASE_OUT = PathInterpolator(0.2f, 0f, 0f, 1f)
    val EASE_IN = PathInterpolator(0.4f, 0f, 1f, 1f)

    val enabled: Boolean
        get() = Build.VERSION.SDK_INT < Build.VERSION_CODES.O || ValueAnimator.areAnimatorsEnabled()

    fun longPress(v: View) {
        v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }

    fun confirm(v: View) {
        v.performHapticFeedback(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) HapticFeedbackConstants.CONFIRM
            else HapticFeedbackConstants.CONTEXT_CLICK
        )
    }
}

/**
 * 把小图标按钮的命中区撑到 [minDp]，视觉尺寸不变。一个宿主只能挂一个 TouchDelegate，
 * 这里把多个按钮合成一个，并在布局变化时重算，隐藏的按钮不参与命中。
 */
internal object VideoTouchTargets {
    fun expand(host: ViewGroup, minDp: Int, vararg targets: View) {
        val min = (minDp * host.resources.displayMetrics.density).toInt()
        val rebuild = {
            val parts = ArrayList<TouchDelegate>(targets.size)
            for (t in targets) {
                if (t.visibility != View.VISIBLE || !t.isShown || t.width == 0 || t.height == 0) continue
                val r = Rect(0, 0, t.width, t.height)
                host.offsetDescendantRectToMyCoords(t, r)
                grow(r.left, r.right, min, host.width).let { (a, b) -> r.left = a; r.right = b }
                grow(r.top, r.bottom, min, host.height).let { (a, b) -> r.top = a; r.bottom = b }
                parts.add(TouchDelegate(r, t))
            }
            host.touchDelegate = if (parts.isEmpty()) null else Composite(host, parts)
        }
        host.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> rebuild() }
        if (host.isLaidOut) rebuild()
    }

    private fun grow(lo: Int, hi: Int, min: Int, limit: Int): Pair<Int, Int> {
        val need = min - (hi - lo)
        if (need <= 0) return lo to hi
        var a = lo - need / 2
        var b = hi + (need - need / 2)
        if (a < 0) { b -= a; a = 0 }
        if (b > limit) { a -= b - limit; b = limit }
        return a.coerceAtLeast(0) to b.coerceAtMost(limit)
    }

    /** 按下时逐个询问，认领者接收整串事件，拖出后松手不算点击。 */
    private class Composite(host: View, private val parts: List<TouchDelegate>) : TouchDelegate(Rect(), host) {
        private var captured: TouchDelegate? = null

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                captured = null
                for (p in parts) {
                    val copy = MotionEvent.obtain(event)
                    val hit = p.onTouchEvent(copy)
                    copy.recycle()
                    if (hit) { captured = p; return true }
                }
                return false
            }
            return captured?.onTouchEvent(event) ?: false
        }
    }
}

internal fun videoTime(ms: Long): String {
    val total = (ms.coerceAtLeast(0) / 1000)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}
