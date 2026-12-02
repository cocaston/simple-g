package org.example.suiji

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import java.math.BigInteger

internal object Palette {
    val background = 0xFFFAF8F4.toInt()
    val paper = Color.WHITE
    val dark = 0xFF2D2926.toInt()
    val ink = 0xFF262320.toInt()
    val muted = 0xFF625B53.toInt()
    val line = 0xFFECE5DA.toInt()
    val light = 0xFFF3E8D9.toInt()
    val green = 0xFF166456.toInt()
    val amber = 0xFF895028.toInt()
    val softAmber = 0xFFFFF0D9.toInt()
    val accent = 0xFF875030.toInt()
    val soft = 0xFFF6F2EB.toInt()
    val onDark = 0xFFFBE7C7.toInt()
    val hero = 0xFFF8E6C8.toInt()
    val heroHighlight = 0xFFEFD7B2.toInt()
    val heroMuted = 0xFF68523F.toInt()
    val incomeFill = 0xFFE1F0E9.toInt()
    val marker = 0xFFF0C36D.toInt()
}

internal fun Context.dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()
internal fun Context.rectangle(color: Int, radius: Int = 18, border: Int? = null) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = dp(radius).toFloat()
    if (border != null) setStroke(dp(1), border)
}

internal fun Context.column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
internal fun Context.row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
internal fun Context.label(value: String, size: Float = 14f, color: Int = Palette.ink, bold: Boolean = false) =
    TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        setLineSpacing(dp(2).toFloat(), 1f)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

internal fun TextView.useFixedWidthNumbers() {
    fontFeatureSettings = "'tnum'"
}

internal fun TextView.asHeading() = apply {
    if (Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
}

internal fun View.asButton(action: () -> Unit) {
    isFocusable = true
    setOnClickListener { action() }
    accessibilityDelegate = object : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            info.className = android.widget.Button::class.java.name
        }
    }
}

internal fun Context.actionSurface(color: Int, radius: Int, border: Int? = null, lightInk: Boolean = false): RippleDrawable {
    val focus = if (lightInk) Palette.onDark else Palette.accent
    val fill = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), rectangle(color, radius, focus))
        addState(intArrayOf(), rectangle(color, radius, border))
    }
    return RippleDrawable(ColorStateList.valueOf(if (lightInk) 0x38FFFFFF else 0x24895028),
        fill, rectangle(Color.WHITE, radius))
}

internal fun Context.button(value: String, primary: Boolean = false, action: () -> Unit) =
    label(value, 14f, if (primary) Palette.paper else Palette.dark, true).apply {
        gravity = Gravity.CENTER
        minHeight = dp(48)
        minWidth = dp(48)
        setPadding(dp(13), dp(6), dp(13), dp(6))
        background = actionSurface(if (primary) Palette.dark else Palette.light, 13, lightInk = primary)
        asButton(action)
    }

internal fun LinearLayout.space(height: Int) {
    addView(View(context), LinearLayout.LayoutParams(1, context.dp(height)))
}

internal fun Context.card() = column().apply {
    background = rectangle(Palette.paper, 20, Palette.line)
    setPadding(dp(16), dp(14), dp(16), dp(14))
}

internal data class ChartPoint(val label: String, val income: BigInteger, val expense: BigInteger)

internal class TrendChart(context: Context, private val points: List<ChartPoint>) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        contentDescription = points.joinToString("；") {
            "${it.label} 收入 ${money(it.income)} 元，支出 ${money(it.expense)} 元"
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (points.isEmpty()) return
        val floor = height.toFloat() - context.dp(23)
        val top = context.dp(12).toFloat()
        val pad = context.dp(7).toFloat()
        val slot = (width - 2 * pad) / points.size
        val chartHeight = floor - top
        val values = points.flatMap { listOf(it.income, it.expense) }
        val positive = maxOf(BigInteger.ZERO, values.max()).toDouble()
        val negative = minOf(BigInteger.ZERO, values.min()).abs().toDouble()
        val range = positive + negative
        val zero = if (range == 0.0) floor else top + chartHeight * (positive / range).toFloat()
        paint.color = Palette.line
        paint.strokeWidth = context.dp(1).toFloat()
        repeat(4) { index ->
            val y = floor - chartHeight * index / 3
            canvas.drawLine(pad, y, width - pad, y, paint)
        }
        val step = if (points.size <= 12) 1 else 5
        points.forEachIndexed { index, point ->
            val x = pad + slot * (index + 0.5f)
            val barWidth = (slot * .27f).coerceAtMost(context.dp(12).toFloat())
            val gap = (slot * .09f).coerceAtMost(context.dp(3).toFloat())
            fun bar(amount: BigInteger, left: Float, right: Float, color: Int) {
                if (range == 0.0 || amount.signum() == 0) return
                val end = zero - chartHeight * (amount.toDouble() / range).toFloat()
                paint.color = color
                val rect = RectF(left, minOf(zero, end), right, maxOf(zero, end))
                val radius = barWidth / 3
                canvas.drawRoundRect(rect, radius, radius, paint)
            }
            bar(point.income, x - gap - barWidth, x - gap, Palette.green)
            bar(point.expense, x + gap, x + gap + barWidth, Palette.amber)
            if (index % step == 0) {
                paint.color = Palette.muted
                paint.textSize = context.dp(if (points.size <= 12) 9 else 10).toFloat()
                paint.textAlign = Paint.Align.CENTER
                canvas.drawText(point.label, x, height - context.dp(6).toFloat(), paint)
            }
        }
    }
}
