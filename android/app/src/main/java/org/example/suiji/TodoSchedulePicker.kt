package org.example.suiji

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth

internal data class TodoSchedule(val date: LocalDate?, val time: LocalTime?)

internal class TodoSchedulePicker(
    private val context: Context,
    private val initial: TodoSchedule,
) {
    private val today = LocalDate.now()
    private var date = initial.date
    private var month = YearMonth.from(date ?: today)
    private var reminding = initial.time != null && date != null
    private val calendar = context.column()
    private val navigation = context.row()
    private val shortcutRow = context.row()
    private val reminderToggle = context.row()
    private val timeFields = context.row()
    private val inactiveTime = context.label("—:—", 18f, Palette.muted)
    private val hour = numberField("小时")
    private val minute = numberField("分钟")
    private val weekdays = listOf("一", "二", "三", "四", "五", "六", "日")
    private val previous = context.iconAction(LedgerIcon.LEFT, "上个月", false) { moveMonth(-1) }
    private val next = context.iconAction(LedgerIcon.RIGHT, "下个月", false) { moveMonth(1) }
    private val monthTitle = context.row()

    val view = context.column().apply {
        addView(shortcutRow)
        space(4)
        addView(navigation)
        addView(context.row().apply {
            weekdays.forEach { day ->
                addView(context.label(day, 12f, Palette.muted).apply { gravity = Gravity.CENTER },
                    LinearLayout.LayoutParams(0, context.dp(28), 1f))
            }
        })
        addView(calendar)
        space(8)
        addView(View(context).apply { setBackgroundColor(Palette.line) }, LinearLayout.LayoutParams(-1, context.dp(1)))
        space(4)
        addView(context.row().apply {
            addView(reminderToggle)
            addView(timeFields)
            addView(inactiveTime.apply {
                gravity = Gravity.CENTER
                minimumHeight = context.dp(48)
                minimumWidth = context.dp(96)
                contentDescription = "设置提醒时间"
                asButton { toggleReminder() }
            })
        })
    }

    init {
        hour.id = View.generateViewId()
        minute.id = View.generateViewId()
        hour.nextFocusForwardId = minute.id
        hour.imeOptions = EditorInfo.IME_ACTION_NEXT
        minute.imeOptions = EditorInfo.IME_ACTION_DONE
        timeFields.addView(hour, LinearLayout.LayoutParams(context.dp(52), context.textDp(48)))
        timeFields.addView(context.label(":", 18f, Palette.muted).apply { gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(context.dp(12), -2))
        timeFields.addView(minute, LinearLayout.LayoutParams(context.dp(52), context.textDp(48)))
        initial.time?.let(::setTime)
        redraw()
    }

    fun selection(): TodoSchedule? {
        if (!reminding) return TodoSchedule(date, null)
        val hours = hour.text.toString().toIntOrNull()
        val minutes = minute.text.toString().toIntOrNull()
        if (hours == null || hours !in 0..23) {
            hour.error = "请输入 0–23"
            hour.requestFocus()
            return null
        }
        if (minutes == null || minutes !in 0..59) {
            minute.error = "请输入 0–59"
            minute.requestFocus()
            return null
        }
        val time = initial.time?.takeIf { it.hour == hours && it.minute == minutes } ?: LocalTime.of(hours, minutes)
        return TodoSchedule(date, time)
    }

    private fun select(day: LocalDate?) {
        date = day
        if (day == null) {
            reminding = false
            hideTimeKeyboard()
        } else {
            month = YearMonth.from(day)
        }
        redraw()
    }

    private fun setTime(time: LocalTime) {
        hour.setText(time.hour.toString().padStart(2, '0'))
        minute.setText(time.minute.toString().padStart(2, '0'))
    }

    private fun toggleReminder() {
        reminding = !reminding
        if (reminding) {
            if (date == null) {
                date = today
                month = YearMonth.from(today)
            }
            if (hour.length() == 0 && minute.length() == 0) {
                val time = if (date == today) {
                    LocalTime.now().withSecond(0).withNano(0)
                        .let { if (it.isAfter(LocalTime.of(23, 54))) LocalTime.of(23, 59) else it.plusMinutes(5) }
                } else LocalTime.of(9, 0)
                setTime(time)
            }
        } else {
            hideTimeKeyboard()
        }
        redraw()
    }

    private fun redraw(): Unit = with(context) {
        drawNavigation()
        shortcutRow.removeAllViews()
        listOf("今天" to today, "明天" to today.plusDays(1)).forEach { (caption, day) ->
            shortcutRow.addView(dateButton(caption, day, caption),
                LinearLayout.LayoutParams(dp(64), dp(48)).apply { marginEnd = dp(4) })
        }
        shortcutRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        shortcutRow.addView(
            iconAction(LedgerIcon.CALENDAR_OFF, "清除日期", false) { select(null) }.apply {
                isEnabled = date != null
                alpha = if (isEnabled) 1f else .35f
            },
        )
        calendar.removeAllViews()
        monthWeeks(month, DayOfWeek.MONDAY).forEach { week ->
            calendar.addView(row().apply {
                week.forEach { day ->
                    addView(if (day == null) View(context) else dateButton(
                        day.dayOfMonth.toString(), day,
                        "${day.year}年${day.monthValue}月${day.dayOfMonth}日" + if (day == today) "，今天" else "",
                    ), LinearLayout.LayoutParams(0, textDp(44), 1f).apply { setMargins(dp(1), 0, dp(1), 0) })
                }
            })
        }
        reminderToggle.removeAllViews()
        reminderToggle.addView(iconAction(
            if (reminding) LedgerIcon.BELL else LedgerIcon.BELL_OFF,
            if (reminding) "关闭提醒" else "开启提醒", false,
            filled = reminding,
        ) { toggleReminder() })
        timeFields.visibility = if (reminding) View.VISIBLE else View.GONE
        inactiveTime.visibility = if (reminding) View.GONE else View.VISIBLE
    }

    private fun dateButton(caption: String, day: LocalDate, description: String): TextView = with(context) {
        val selected = day == date
        label(caption, 15f, when {
            selected -> Palette.onPrimary
            day == today -> Palette.accent
            else -> Palette.ink
        }, selected || day == today).apply {
            gravity = Gravity.CENTER
            useFixedWidthNumbers()
            isSelected = selected
            contentDescription = description
            background = actionSurface(if (selected) Palette.primary else Color.TRANSPARENT, 9, lightInk = selected)
            asButton { select(day) }
        }
    }

    private fun drawNavigation(): Unit = with(context) {
        navigation.removeAllViews()
        monthTitle.removeAllViews()
        monthTitle.gravity = Gravity.CENTER
        monthTitle.background = actionSurface(Color.TRANSPARENT, 8)
        monthTitle.contentDescription = "${month.year}年${month.monthValue}月，跳转月份"
        monthTitle.addView(label("${month.year}年${month.monthValue}月", 16f, Palette.ink, true))
        monthTitle.addView(IconView(this, LedgerIcon.DOWN, Palette.muted), LinearLayout.LayoutParams(dp(16), dp(16)).apply {
            marginStart = dp(4)
        })
        monthTitle.asButton { jumpToMonth() }
        previous.isEnabled = month > FIRST_MONTH
        previous.alpha = if (previous.isEnabled) 1f else .35f
        next.isEnabled = month < LAST_MONTH
        next.alpha = if (next.isEnabled) 1f else .35f
        navigation.addView(previous)
        navigation.addView(monthTitle, LinearLayout.LayoutParams(0, dp(48), 1f))
        navigation.addView(next)
    }

    private fun moveMonth(step: Long) {
        month = month.plusMonths(step)
        redraw()
    }

    private fun jumpToMonth(): Unit = with(context) {
        navigation.removeAllViews()
        val year = numberField("年份", 4).apply { setText(month.year.toString()) }
        val monthNumber = numberField("月份").apply { setText(month.monthValue.toString()) }
        fun jump() {
            val y = year.text.toString().toIntOrNull()
            val m = monthNumber.text.toString().toIntOrNull()
            when {
                y == null || y !in 1..9999 -> { year.error = "请输入 1–9999"; year.requestFocus() }
                m == null || m !in 1..12 -> { monthNumber.error = "请输入 1–12"; monthNumber.requestFocus() }
                else -> {
                    hideKeyboard(year)
                    month = YearMonth.of(y, m)
                    redraw()
                }
            }
        }
        navigation.addView(iconAction(LedgerIcon.CLOSE, "取消跳转", false) {
            hideKeyboard(year)
            drawNavigation()
        })
        navigation.addView(year, LinearLayout.LayoutParams(0, textDp(48), 2f))
        navigation.addView(label("年", 14f, Palette.muted))
        navigation.addView(monthNumber, LinearLayout.LayoutParams(0, textDp(48), 1f))
        navigation.addView(label("月", 14f, Palette.muted))
        navigation.addView(iconAction(LedgerIcon.CHECK, "跳转月份", false) { jump() })
        monthNumber.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_DONE) { jump(); true } else false
        }
    }

    private fun numberField(name: String, digits: Int = 2) = EditText(context).apply {
        setSingleLine()
        inputType = InputType.TYPE_CLASS_NUMBER
        imeOptions = EditorInfo.IME_ACTION_DONE
        filters = arrayOf(InputFilter.LengthFilter(digits))
        contentDescription = name
        gravity = Gravity.CENTER
        setPadding(0, 0, 0, 0)
        applyAppTypography(18f)
        useFixedWidthNumbers()
        setTextColor(Palette.ink)
        backgroundTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()),
            intArrayOf(Palette.accent, Palette.line),
        )
        setSelectAllOnFocus(true)
    }

    private fun hideTimeKeyboard() {
        val field = if (hour.hasFocus()) hour else minute
        if (field.hasFocus()) hideKeyboard(field)
    }

    private fun hideKeyboard(field: View) {
        context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(field.windowToken, 0)
        field.clearFocus()
    }

    private companion object {
        val FIRST_MONTH: YearMonth = YearMonth.of(1, 1)
        val LAST_MONTH: YearMonth = YearMonth.of(9999, 12)
    }
}
