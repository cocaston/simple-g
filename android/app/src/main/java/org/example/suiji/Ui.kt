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
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import kotlin.math.roundToInt

internal object Palette {
    var night = false
    private fun color(day: Long, dark: Long) = (if (night) dark else day).toInt()

    val background get() = color(0xFFFAF8F4, 0xFF191715)
    val paper get() = color(0xFFFFFFFF, 0xFF26221F)
    val primary get() = color(0xFF2D2926, 0xFF734B33)
    val onPrimary = Color.WHITE
    val ink get() = color(0xFF262320, 0xFFF4EDE5)
    val muted get() = color(0xFF625B53, 0xFFC8BBAE)
    val line get() = color(0xFFECE5DA, 0xFF4C4138)
    val light get() = color(0xFFF3E8D9, 0xFF3D322B)
    val green get() = color(0xFF166456, 0xFF8BD2B5)
    val amber get() = color(0xFF895028, 0xFFF5B98D)
    val softAmber get() = color(0xFFFFF0D9, 0xFF493527)
    val accent get() = color(0xFF875030, 0xFFF0B284)
    val soft get() = color(0xFFF6F2EB, 0xFF302A25)
    val onDark = 0xFFFBE7C7.toInt()
    val hero get() = color(0xFFF8E6C8, 0xFF352A22)
    val heroHighlight get() = color(0xFFEFD7B2, 0xFF594434)
    val heroMuted get() = color(0xFF68523F, 0xFFDFBEA0)
    val incomeFill get() = color(0xFFE1F0E9, 0xFF284239)
    val marker get() = color(0xFFF0C36D, 0xFF77532E)
    val updateDot get() = color(0xFFD52E3B, 0xFFFF6269)
}

internal enum class AppFont(val title: String) {
    SYSTEM("系统默认"), SERIF("衬线"), RUI_LONG("瑞龙行楷"),
}

internal object AppTypography {
    var font = AppFont.SYSTEM
    var ruiLong: Typeface? = null
    var large = false

    fun scaled(size: Float) = if (large) size * 1.2f else size

    fun typeface(style: Int = Typeface.NORMAL, medium: Boolean = false): Typeface {
        if (font == AppFont.RUI_LONG) ruiLong?.let {
            return Typeface.create(it, if (medium) Typeface.BOLD else style)
        }
        val serif = font == AppFont.SERIF
        val family = when {
            serif -> "serif"
            medium -> "sans-serif-medium"
            else -> "sans-serif"
        }
        return Typeface.create(family, if (serif && medium) Typeface.BOLD else style)
    }
}

internal fun Context.dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()
internal fun Context.textDp(value: Int) = dp(AppTypography.scaled(value.toFloat()).roundToInt())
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
        applyAppTypography(size, bold)
        setTextColor(color)
        setLineSpacing(dp(2).toFloat(), 1f)
    }

internal fun TextView.applyAppTypography(size: Float, bold: Boolean = false) {
    textSize = AppTypography.scaled(size)
    if (bold || AppTypography.font != AppFont.SYSTEM) typeface = AppTypography.typeface(medium = bold)
}

internal fun TextView.autoSizeAppText(minimum: Int, maximum: Int) {
    setAutoSizeTextTypeUniformWithConfiguration(
        AppTypography.scaled(minimum.toFloat()).roundToInt(),
        AppTypography.scaled(maximum.toFloat()).roundToInt(), 1, TypedValue.COMPLEX_UNIT_SP,
    )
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
    return RippleDrawable(ColorStateList.valueOf(when {
        lightInk -> 0x38FFFFFF
        Palette.night -> 0x36F0B284
        else -> 0x24895028
    }),
        fill, rectangle(Color.WHITE, radius))
}

internal fun Context.button(value: String, primary: Boolean = false, action: () -> Unit) =
    label(value, 14f, if (primary) Palette.onPrimary else Palette.ink, true).apply {
        gravity = Gravity.CENTER
        minHeight = dp(48)
        minWidth = dp(48)
        setPadding(dp(13), dp(6), dp(13), dp(6))
        background = actionSurface(if (primary) Palette.primary else Palette.light, 13, lightInk = primary)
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

internal class TrendChart(context: Context, private val points: List<ChartPoint>, private val lineKind: String? = null) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        contentDescription = points.joinToString("；") {
            when (lineKind) {
                "income" -> "${it.label} 收入 ${money(it.income)} 元"
                "expense" -> "${it.label} 净支出 ${money(it.expense)} 元"
                else -> "${it.label} 收入 ${money(it.income)} 元，净支出 ${money(it.expense)} 元"
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (points.isEmpty()) return
        val floor = height.toFloat() - context.textDp(23)
        val top = context.textDp(14).toFloat()
        val right = width.toFloat() - context.dp(4)
        val chartHeight = floor - top
        val values = points.flatMap { listOf(it.income, it.expense) }
        val high = maxOf(BigInteger.ZERO, values.max())
        val low = minOf(BigInteger.ZERO, values.min())
        val span = high - low
        val range = span.toDouble()
        fun y(amount: BigInteger) = if (range == 0.0) floor
            else floor - chartHeight * ((amount - low).toDouble() / range).toFloat()

        val step = if (points.size <= 12) 1 else 5
        paint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP,
            AppTypography.scaled(if (points.size <= 12) 9f else 10f), resources.displayMetrics)
        paint.typeface = AppTypography.typeface()
        val ticks = (0..3).map { low + span * BigInteger.valueOf(it.toLong()) / BigInteger.valueOf(3) }
            .distinct().map { it to chartAmount(it) }
        val left = ticks.maxOf { (_, text) -> paint.measureText(text) } + context.dp(7)
        val slot = (right - left) / points.size
        if (slot <= 0 || chartHeight <= 0) return
        val zero = y(BigInteger.ZERO)
        paint.textAlign = Paint.Align.RIGHT
        paint.strokeWidth = context.dp(1).toFloat()
        ticks.forEach { (amount, text) ->
            val ordinate = y(amount)
            paint.color = Palette.line
            canvas.drawLine(left, ordinate, right, ordinate, paint)
            paint.color = Palette.muted
            canvas.drawText(text, left - context.dp(5), ordinate - (paint.ascent() + paint.descent()) / 2, paint)
        }
        if (low.signum() < 0 && high.signum() > 0) {
            paint.color = Palette.muted
            canvas.drawLine(left, zero, right, zero, paint)
        }

        var previousY = 0f
        points.forEachIndexed { index, point ->
            val x = left + slot * (index + 0.5f)
            if (lineKind == null) {
                val barWidth = (slot * .27f).coerceAtMost(context.dp(12).toFloat())
                val gap = (slot * .09f).coerceAtMost(context.dp(3).toFloat())
                fun bar(amount: BigInteger, left: Float, right: Float, color: Int) {
                    if (amount.signum() == 0) return
                    val end = y(amount)
                    paint.color = color
                    val radius = barWidth / 3
                    canvas.drawRoundRect(left, minOf(zero, end), right, maxOf(zero, end), radius, radius, paint)
                }
                bar(point.income, x - gap - barWidth, x - gap, Palette.green)
                bar(point.expense, x + gap, x + gap + barWidth, Palette.amber)
            } else {
                val income = lineKind == "income"
                val ordinate = y(if (income) point.income else point.expense)
                paint.color = if (income) Palette.green else Palette.amber
                paint.strokeWidth = context.dp(2).toFloat()
                if (index > 0) canvas.drawLine(x - slot, previousY, x, ordinate, paint)
                canvas.drawCircle(x, ordinate, context.dp(2).toFloat(), paint)
                previousY = ordinate
            }
            if (index % step == 0) {
                paint.color = Palette.muted
                paint.textAlign = Paint.Align.CENTER
                canvas.drawText(point.label, x, height - context.dp(6).toFloat(), paint)
            }
        }
    }
}

private fun chartAmount(cents: BigInteger): String {
    val yuan = BigDecimal(cents, 2)
    val absolute = yuan.abs()
    val (places, suffix) = when {
        absolute >= BigDecimal.valueOf(100_000_000) -> 8 to "亿元"
        absolute >= BigDecimal.valueOf(10_000) -> 4 to "万元"
        else -> 0 to "元"
    }
    return yuan.movePointLeft(places).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString() + suffix
}

internal class CategoryDonut(context: Context, private val slices: List<Pair<Float, Int>>) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    override fun onDraw(canvas: Canvas) {
        val radius = minOf(width, height) * .46f
        val x = width / 2f
        val y = height / 2f
        val bounds = RectF(x - radius, y - radius, x + radius, y + radius)
        var angle = -90f
        slices.forEach { (fraction, color) ->
            val arc = fraction * 360f
            paint.color = color
            canvas.drawArc(bounds, angle, arc, true, paint)
            angle += arc
        }
        paint.color = Palette.paper
        canvas.drawCircle(x, y, radius * .64f, paint)
    }
}
