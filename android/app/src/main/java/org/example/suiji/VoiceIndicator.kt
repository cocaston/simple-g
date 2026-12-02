package org.example.suiji

import android.animation.ValueAnimator
import android.view.Gravity
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import kotlin.math.abs
import kotlin.math.sin

internal class VoiceIndicator(private val host: FrameLayout) {
    private val context = host.context
    private val title = context.label("正在准备录音…", 18f, Palette.paper, true).apply { gravity = Gravity.CENTER }
    private val hint = context.label("松开后确认文字", 13f, Palette.onDark).apply { gravity = Gravity.CENTER }
    private val bars = mutableListOf<View>()
    private val waveform = context.row().apply {
        gravity = Gravity.CENTER
        repeat(15) { index ->
            val bar = View(context).apply {
                background = context.rectangle(if (index % 3 == 0) Palette.marker else Palette.onDark, 4)
                scaleY = .15f
            }
            bars.add(bar)
            addView(bar, LinearLayout.LayoutParams(context.dp(4), -1).apply {
                marginStart = context.dp(3)
                marginEnd = context.dp(3)
            })
        }
    }
    private val overlay = FrameLayout(context).apply {
        setBackgroundColor(0x55000000)
        // The original press still belongs to the record button. Extra touches stay on the overlay.
        isClickable = true
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        val panel = context.column().apply {
            gravity = Gravity.CENTER
            background = context.rectangle(Palette.dark, 24)
            setPadding(context.dp(12), context.dp(20), context.dp(12), context.dp(20))
            addView(title)
            space(12)
            addView(waveform, LinearLayout.LayoutParams(-1, context.dp(60)))
            space(12)
            addView(hint)
        }
        addView(panel, FrameLayout.LayoutParams(
            minOf(context.dp(256), (context.resources.displayMetrics.widthPixels - context.dp(32)).coerceAtLeast(1)),
            -2, Gravity.CENTER))
    }
    private var loudness = 0f
    private val animator = ValueAnimator.ofFloat(0f, (2 * Math.PI).toFloat()).apply {
        duration = 1200
        interpolator = LinearInterpolator()
        repeatCount = ValueAnimator.INFINITE
        addUpdateListener { frame -> update(frame.animatedValue as Float) }
    }

    fun show() {
        host.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        if (ValueAnimator.areAnimatorsEnabled()) animator.start() else update(0f)
    }

    fun listening() { title.text = "正在录音" }

    fun level(level: Float) {
        loudness = loudness * .35f + level * .65f
        if (!animator.isRunning) update(0f)
    }

    fun finishing() {
        animator.cancel()
        title.text = "正在转写…"
        hint.text = "在本机处理"
        update(0f)
    }

    fun failed() {
        animator.cancel()
        title.text = "录音未开始"
        hint.text = "松开后可编辑文字"
    }

    fun hide() {
        animator.cancel()
        host.removeView(overlay)
    }

    private fun update(phase: Float) {
        bars.forEachIndexed { index, bar ->
            val taper = 1f - abs(index - 7) * .105f
            val ripple = .25f + .75f * abs(sin(phase + index * .62f))
            bar.scaleY = (.11f + taper * ripple * (.32f + loudness * .57f)).coerceAtMost(1f)
        }
    }
}
