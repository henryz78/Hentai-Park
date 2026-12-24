package com.hentaipark.hentai_park

import android.app.Activity
import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.toArgb

/** 视频菜单配色：底部弹层随应用主题，横屏全屏的右侧抽屉固定为暗色。 */
internal class VideoMenuColors(
    val surface: Int,
    val textPrimary: Int,
    val textSecondary: Int,
    val textHint: Int,
    val divider: Int,
    val accent: Int,
    val selection: Int,
    val onSelection: Int,
)

@Composable
internal fun rememberVideoMenuColors(): VideoMenuColors {
    val scheme = MaterialTheme.colorScheme
    return remember(scheme) {
        VideoMenuColors(
            surface = scheme.surfaceContainerHigh.toArgb(),
            textPrimary = scheme.onSurface.toArgb(),
            textSecondary = scheme.onSurfaceVariant.toArgb(),
            textHint = scheme.onSurfaceVariant.copy(alpha = 0.6f).toArgb(),
            divider = scheme.outlineVariant.toArgb(),
            accent = scheme.primary.toArgb(),
            selection = scheme.secondaryContainer.toArgb(),
            onSelection = scheme.onSecondaryContainer.toArgb(),
        )
    }
}

/**
 * 视频「更多」菜单：内联与竖屏全屏为底部弹层，横屏全屏为右侧抽屉。
 * 内容为倍速、清晰度、字幕、选集与详细信息；状态由 VideoControls 持有，这里只展示和回调。
 * 每次打开按当时状态新建。
 */
internal class VideoMenu(
    private val activity: Activity,
    private val tr: (String) -> String,
    private val scheme: VideoMenuColors,
    private val actions: Actions,
) {
    class Actions(
        val showSpeed: Boolean,
        val showCaptions: Boolean,
        val speeds: FloatArray,
        val speed: () -> Float,
        val onSpeed: (Float) -> Unit,
        val quality: String?,
        val onQuality: (() -> Unit)?,
        val captionsAvailable: Boolean,
        val captionsOn: Boolean,
        val onCaptions: () -> Unit,
        val onEpisodes: (() -> Unit)?,
        val queue: Pair<String, () -> Unit>?,
        val danmakuOn: Boolean? = null,
        val onDanmakuToggle: (() -> Unit)? = null,
        val danmakuArea: String? = null,
        val onDanmakuArea: (() -> Unit)? = null,
        val recordLabel: String? = null,
        val recordEnabled: Boolean = true,
        val onRecord: (() -> Unit)? = null,
        val infoRows: List<Pair<String, String>>,
        val onDismiss: () -> Unit,
    )

    private class Palette(
        val textPrimary: Int, val textSecondary: Int, val textHint: Int,
        val icon: Int, val accent: Int, val divider: Int,
        val thumb: ColorStateList, val track: ColorStateList,
    )

    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()
    private var sheet: Dialog? = null
    private var popup: PopupWindow? = null
    private val speedViews = ArrayList<TextView>()

    fun dismiss() {
        sheet?.dismiss(); sheet = null
        popup?.dismiss(); popup = null
    }

    fun showBottomSheet() {
        val pal = palette(scheme.textPrimary, scheme.textSecondary, scheme.textHint, scheme.divider)
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(scheme.surface)
                val r = dp(20).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            setPadding(dp(20), dp(12), dp(20), dp(16))
        }
        root.addView(View(activity).apply {
            background = GradientDrawable().apply {
                setColor(scheme.textHint)
                cornerRadius = dp(2).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(4)).also {
                it.gravity = Gravity.CENTER_HORIZONTAL
                it.bottomMargin = dp(14)
            }
        })
        val maxH = activity.resources.displayMetrics.heightPixels * 3 / 4
        root.addView(object : ScrollView(activity) {
            override fun onMeasure(widthSpec: Int, heightSpec: Int) =
                super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST))
        }.apply {
            isVerticalScrollBarEnabled = false
            addView(buildColumn(pal, narrow = false) { dialog.dismiss() })
        })
        dialog.setContentView(root)
        dialog.window?.let { w ->
            w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            w.setGravity(Gravity.BOTTOM)
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            w.setDimAmount(0.32f)
            w.attributes = w.attributes.apply { windowAnimations = android.R.style.Animation_InputMethod }
            // 横屏沉浸时弹层不把系统栏拉出来。
            w.decorView.systemUiVisibility = activity.window.decorView.systemUiVisibility
        }
        root.setOnApplyWindowInsetsListener { v, insets ->
            @Suppress("DEPRECATION")
            v.setPadding(dp(20), dp(12), dp(20), dp(16) + insets.systemWindowInsetBottom)
            insets
        }
        dialog.setOnDismissListener { if (sheet === dialog) sheet = null; actions.onDismiss() }
        dialog.show()
        sheet = dialog
    }

    fun showSideDrawer(parent: View) {
        val pal = palette(0xFFFFFFFF.toInt(), 0xB3FFFFFF.toInt(), 0x80FFFFFF.toInt(), 0x24FFFFFF)
        val w = dp(320)
        val col = buildColumn(pal, narrow = true) { dismiss() }
        col.setPadding(dp(22), dp(20), dp(26), dp(20))
        val panel = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            setBackgroundColor(0xF2141414.toInt())
            addView(col)
        }
        val pop = PopupWindow(panel, w, ViewGroup.LayoutParams.MATCH_PARENT, true).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            isOutsideTouchable = true
            setOnDismissListener { if (popup === this) popup = null; actions.onDismiss() }
        }
        pop.showAtLocation(parent, Gravity.END, 0, 0)
        if (VideoMotion.enabled) {
            panel.translationX = w.toFloat()
            panel.animate().translationX(0f).setDuration(VideoMotion.STANDARD).setInterpolator(VideoMotion.EASE_OUT).start()
        }
        popup = pop
    }

    private fun palette(primary: Int, secondary: Int, hint: Int, divider: Int): Palette {
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        return Palette(
            textPrimary = primary, textSecondary = secondary, textHint = hint,
            icon = primary, accent = scheme.accent, divider = divider,
            thumb = ColorStateList(states, intArrayOf(scheme.accent, 0xFFEEEEEE.toInt())),
            track = ColorStateList(states, intArrayOf((scheme.accent and 0x00FFFFFF) or 0x80000000.toInt(), hint)),
        )
    }

    private fun ripple(pal: Palette) = RippleDrawable(
        ColorStateList.valueOf((pal.textPrimary and 0x00FFFFFF) or 0x1F000000), null, ColorDrawable(Color.WHITE)
    )

    private fun buildColumn(pal: Palette, narrow: Boolean, done: () -> Unit): LinearLayout {
        val col = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val list = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), 0, dp(4), 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val rows = ArrayList<View>()
        if (actions.showSpeed) rows.add(speedRow(pal, narrow))
        actions.onQuality?.let { cb ->
            rows.add(linkRow(pal, R.drawable.video_quality, tr("清晰度"), actions.quality) { done(); cb() })
        }
        if (actions.showCaptions) rows.add(toggleRow(pal, R.drawable.video_captions, tr("字幕"), actions.captionsAvailable,
            actions.captionsOn, tr("这个视频没有字幕"), actions.onCaptions))
        actions.onEpisodes?.let { cb ->
            rows.add(linkRow(pal, R.drawable.video_episodes, tr("选集"), null) { done(); cb() })
        }
        actions.queue?.let { (label, open) ->
            rows.add(linkRow(pal, R.drawable.video_episodes, label, null) { done(); open() })
        }
        if (actions.danmakuOn != null && actions.onDanmakuToggle != null) {
            rows.add(toggleRow(pal, R.drawable.video_captions, tr("直播弹幕"), true, actions.danmakuOn, "", actions.onDanmakuToggle))
        }
        actions.onDanmakuArea?.let { cb ->
            rows.add(linkRow(pal, R.drawable.tune, tr("弹幕显示区域"), actions.danmakuArea) { done(); cb() })
        }
        if (actions.recordLabel != null && actions.onRecord != null) {
            val row = linkRow(pal, R.drawable.record_action, actions.recordLabel, null) {
                if (actions.recordEnabled) { done(); actions.onRecord.invoke() }
            }
            if (!actions.recordEnabled) row.alpha = 0.4f
            rows.add(row)
        }
        rows.add(infoSection(pal))
        for ((i, v) in rows.withIndex()) {
            if (i > 0) list.addView(View(activity).apply {
                setBackgroundColor(pal.divider)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (density * 0.7f).toInt().coerceAtLeast(1))
            })
            list.addView(v)
        }
        col.addView(list)
        return col
    }

    /** 倍速：六档就地生效并刷新高亮，不收起菜单。窄版把档位放到标签下一行。 */
    private fun speedRow(pal: Palette, narrow: Boolean): View {
        speedViews.clear()
        val stacked = narrow || activity.resources.configuration.screenWidthDp < 420 ||
            activity.resources.configuration.fontScale > 1.2f
        val values = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val columns = if (stacked) 3 else actions.speeds.size
        lateinit var row: LinearLayout
        for ((i, s) in actions.speeds.withIndex()) {
            if (i % columns == 0) {
                row = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
                values.addView(row, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            } else row.addView(View(activity).apply {
                setBackgroundColor(pal.divider)
                layoutParams = LinearLayout.LayoutParams((density * 0.7f).toInt().coerceAtLeast(1), dp(10))
            })
            val tv = TextView(activity).apply {
                text = "${s}x"
                textSize = 12f
                gravity = Gravity.CENTER
                tag = s
                minimumHeight = dp(48)
                setPadding(0, dp(12), 0, dp(12))
                background = ripple(pal)
                setOnClickListener { actions.onSpeed(s); restyleSpeeds(pal) }
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            speedViews.add(tv)
            row.addView(tv)
        }
        restyleSpeeds(pal)
        val head = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(if (stacked) 40 else 48)
            addView(rowIcon(pal, R.drawable.video_speed))
            addView(rowLabel(pal, tr("倍速"), fill = false))
        }
        if (stacked) return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(head)
            addView(values, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        head.addView(values, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).also { it.marginStart = dp(10) })
        return head
    }

    private fun rowIcon(pal: Palette, res: Int) = ImageView(activity).apply {
        setImageResource(res)
        setColorFilter(pal.icon)
        layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
    }

    private fun rowLabel(pal: Palette, label: String, fill: Boolean) = TextView(activity).apply {
        text = label
        textSize = 14f
        setTextColor(pal.textPrimary)
        layoutParams = LinearLayout.LayoutParams(
            if (fill) 0 else ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, if (fill) 1f else 0f
        ).also { it.marginStart = dp(12) }
    }

    private fun restyleSpeeds(pal: Palette) {
        val cur = actions.speed()
        for (tv in speedViews) {
            val on = (tv.tag as? Float) == cur
            tv.isSelected = on
            tv.setTextColor(if (on) pal.accent else pal.textSecondary)
            tv.typeface = if (on) Typeface.create("sans-serif-medium", Typeface.NORMAL) else Typeface.DEFAULT
        }
    }

    /** 开关行：没有数据时置灰但仍可点，点击说明原因。 */
    private fun toggleRow(
        pal: Palette, icon: Int, label: String, enabled: Boolean, initial: Boolean,
        disabledHint: String, onToggle: () -> Unit,
    ): View {
        val sw = Switch(activity).apply {
            isChecked = enabled && initial
            isClickable = false
            isFocusable = false
            thumbTintList = pal.thumb
            trackTintList = pal.track
        }
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
        }
        row.addView(rowIcon(pal, icon))
        row.addView(rowLabel(pal, label, fill = true))
        row.addView(sw)
        row.isClickable = true
        if (enabled) {
            row.background = ripple(pal)
            row.setOnClickListener { sw.isChecked = !sw.isChecked; onToggle() }
        } else {
            row.alpha = 0.4f
            row.setOnClickListener { Toast.makeText(activity, disabledHint, Toast.LENGTH_SHORT).show() }
        }
        return row
    }

    private fun linkRow(pal: Palette, icon: Int, label: String, value: String?, onClick: () -> Unit): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            background = ripple(pal)
            isClickable = true
            setOnClickListener { onClick() }
        }
        row.addView(rowIcon(pal, icon))
        row.addView(rowLabel(pal, label, fill = true))
        if (!value.isNullOrBlank()) row.addView(TextView(activity).apply {
            text = value
            textSize = 13f
            maxLines = 1
            setTextColor(pal.textSecondary)
            setPadding(dp(8), 0, dp(4), 0)
        })
        row.addView(ImageView(activity).apply {
            setImageResource(R.drawable.video_chevron)
            setColorFilter(pal.textHint)
            layoutParams = LinearLayout.LayoutParams(dp(16), dp(16))
        })
        return row
    }

    private fun infoSection(pal: Palette): View {
        val box = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        box.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(44)
            addView(rowIcon(pal, R.drawable.video_info))
            addView(rowLabel(pal, tr("详细信息"), fill = false))
        })
        val indent = dp(16)
        val rows = actions.infoRows
        if (rows.isEmpty()) {
            box.addView(TextView(activity).apply {
                text = tr("播放就绪后可见详细信息")
                textSize = 12f
                setTextColor(pal.textHint)
                setPadding(indent, 0, 0, dp(10))
            })
            return box
        }
        for ((k, v) in rows) {
            val line = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(indent, dp(3), 0, dp(3))
            }
            line.addView(TextView(activity).apply {
                text = k
                textSize = 12f
                setTextColor(pal.textHint)
                minWidth = dp(78)
            })
            line.addView(TextView(activity).apply {
                text = v
                textSize = 12f
                setTextColor(pal.textSecondary)
                setPadding(dp(8), 0, 0, 0)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            box.addView(line)
        }
        box.addView(FrameLayout(activity), LinearLayout.LayoutParams(0, dp(4)))
        return box
    }
}
