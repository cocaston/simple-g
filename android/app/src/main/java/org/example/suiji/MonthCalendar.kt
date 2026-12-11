package org.example.suiji

import android.content.Context
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import org.json.JSONObject
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth

internal fun monthWeeks(month: YearMonth, startOfWeek: DayOfWeek): List<List<LocalDate?>> {
    val offset = (month.atDay(1).dayOfWeek.value - startOfWeek.value + 7) % 7
    val days = month.lengthOfMonth()
    return List((offset + days + 6) / 7) { week ->
        List(7) { weekday ->
            val day = week * 7 + weekday - offset + 1
            if (day in 1..days) month.atDay(day) else null
        }
    }
}

internal fun Context.monthCalendar(
    month: YearMonth,
    totals: Map<String, JSONObject>,
    selected: LocalDate?,
    onSelect: (LocalDate?) -> Unit,
) = card().apply {
    background = rectangle(Palette.softAmber, 18, Palette.heroHighlight)
    setPadding(dp(6), dp(8), dp(6), dp(8))
    val weekdays = listOf("日", "一", "二", "三", "四", "五", "六")
    addView(row().apply {
        weekdays.forEach { day ->
            addView(label("周$day", 12f, Palette.muted, true).apply { gravity = Gravity.CENTER },
                LinearLayout.LayoutParams(0, dp(28), 1f))
        }
    })
    val today = LocalDate.now()
    monthWeeks(month, DayOfWeek.SUNDAY).forEach { week ->
        val days = row()
        week.forEach { day ->
            val cell = if (day != null) {
                calendarDay(day, day == today, day == selected, totals[day.toString()]) {
                    onSelect(if (day == selected) null else day)
                }
            } else View(context)
            days.addView(cell, LinearLayout.LayoutParams(0, textDp(48), 1f).apply {
                setMargins(dp(1), dp(1), dp(1), dp(1))
            })
        }
        addView(days)
    }
}

private fun Context.calendarDay(day: LocalDate, today: Boolean, selected: Boolean, total: JSONObject?,
    onClick: () -> Unit,
) = column().apply {
    val income = total?.exact("income") ?: BigInteger.ZERO
    val expense = total?.exact("expense") ?: BigInteger.ZERO
    gravity = Gravity.CENTER_HORIZONTAL
    setPadding(dp(1), dp(4), dp(1), dp(2))
    val fill = when {
        selected -> Palette.primary
        today -> Palette.hero
        total != null -> Palette.paper
        else -> Palette.background
    }
    background = actionSurface(fill, 9,
        if (today && !selected) Palette.accent else null, lightInk = selected)
    addView(label(if (today) "今天" else day.dayOfMonth.toString(), 13f,
        if (selected) Palette.onPrimary else if (today) Palette.amber else Palette.ink, true).apply {
        useFixedWidthNumbers()
        gravity = Gravity.CENTER
        includeFontPadding = false
        if (today) {
            setPadding(dp(1), 0, dp(1), dp(2))
            background = SketchUnderline(if (selected) 0xFFAD7940.toInt() else Palette.marker, dp(6).toFloat())
        }
    }, LinearLayout.LayoutParams(-2, -2))
    fun addAmount(value: String, color: Int) {
        addView(label(value, 10f, if (selected) Palette.onDark else color, true).apply {
            useFixedWidthNumbers()
            gravity = Gravity.CENTER
            isSingleLine = true
            autoSizeAppText(8, 10)
            includeFontPadding = false
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(-1, textDp(13)))
    }
    if (expense.signum() != 0) {
        addAmount((if (expense.signum() < 0) "+" else "−") + calendarMoney(expense.abs()), Palette.amber)
    }
    if (income.signum() != 0) addAmount("+" + calendarMoney(income.abs()), Palette.green)
    if (total != null && expense.signum() == 0 && income.signum() == 0) addAmount("·", Palette.muted)
    contentDescription = buildString {
        append("${day.monthValue}月${day.dayOfMonth}日")
        if (today) append("，今天")
        if (total != null) {
            append("，净支出 ${money(expense)} 元，收入 ${money(income)} 元")
        }
    }
    isSelected = selected
    asButton(onClick)
}

private fun calendarMoney(cents: BigInteger): String {
    val yuan = BigDecimal(cents, 2)
    return when {
        yuan >= BigDecimal("100000000") -> yuan.movePointLeft(8).setScale(1, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString() + "亿"
        yuan >= BigDecimal("10000") -> yuan.movePointLeft(4).setScale(1, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString() + "万"
        else -> yuan.stripTrailingZeros().toPlainString()
    }
}
