package org.example.suiji

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout

internal enum class LedgerIcon {
    MENU, BACK, CLOSE, TRASH, DOWN, RIGHT, ADD, SEARCH, CHART, CALENDAR, BOOK, SYNC, TAG, SETTINGS, SUN, MOON, PERSON, COPY,
    FOOD, COFFEE, BAG, BUS, HOME, MUSIC, HEALTH, WALLET, SWAP, MORE, NOTE, ERASE,
    GIFT, PLANE, SHIRT, PHONE, PET, SPORT, LIGHTNING, CYCLE, FLOWER, CAMERA, BRIEFCASE, COIN, VOICE, KEYBOARD,
    LIST, CLOCK, PENCIL, CHECKBOX, CHECKED, LEFT, CHECK, BELL, BELL_OFF, CALENDAR_OFF, FLAG, HISTORY,
}

internal val categoryIconLibrary = linkedMapOf(
    LedgerIcon.TAG to "通用", LedgerIcon.FOOD to "餐饮", LedgerIcon.COFFEE to "饮品",
    LedgerIcon.BAG to "购物", LedgerIcon.BUS to "交通", LedgerIcon.HOME to "居住",
    LedgerIcon.MUSIC to "娱乐", LedgerIcon.HEALTH to "医疗", LedgerIcon.WALLET to "钱包",
    LedgerIcon.GIFT to "礼物", LedgerIcon.PLANE to "旅行", LedgerIcon.SHIRT to "衣物",
    LedgerIcon.PHONE to "数码", LedgerIcon.PET to "宠物", LedgerIcon.SPORT to "运动",
    LedgerIcon.LIGHTNING to "水电", LedgerIcon.CYCLE to "骑行", LedgerIcon.FLOWER to "园艺",
    LedgerIcon.CAMERA to "摄影", LedgerIcon.BRIEFCASE to "工作", LedgerIcon.COIN to "理财",
    LedgerIcon.BOOK to "学习",
)

internal fun categoryColors(icon: LedgerIcon): Pair<Int, Int> = when (icon) {
    LedgerIcon.FOOD, LedgerIcon.COFFEE, LedgerIcon.LIGHTNING -> 0xFF864927.toInt() to 0xFFFFEBD7.toInt()
    LedgerIcon.BUS, LedgerIcon.PLANE, LedgerIcon.CYCLE, LedgerIcon.PHONE -> 0xFF315F80.toInt() to 0xFFE7F0FA.toInt()
    LedgerIcon.MUSIC, LedgerIcon.CAMERA, LedgerIcon.BOOK -> 0xFF644785.toInt() to 0xFFF1E8FA.toInt()
    LedgerIcon.BAG, LedgerIcon.SHIRT, LedgerIcon.GIFT, LedgerIcon.HEALTH -> 0xFF884653.toInt() to 0xFFF8E8EA.toInt()
    LedgerIcon.WALLET, LedgerIcon.COIN, LedgerIcon.SPORT, LedgerIcon.FLOWER -> Palette.green to Palette.incomeFill
    LedgerIcon.HOME, LedgerIcon.BRIEFCASE, LedgerIcon.PET -> 0xFF775728.toInt() to 0xFFF6ECCF.toInt()
    else -> Palette.muted to Palette.soft
}

internal fun Category.shortName() = childName.ifBlank { parentName.ifBlank { name } }

internal fun categoryIcon(category: Category?, kind: String): LedgerIcon {
    if (kind == "transfer") return LedgerIcon.SWAP
    if (category != null) categoryIconLibrary.keys.firstOrNull { it.name == category.icon }?.let { return it }
    if (kind == "income") return LedgerIcon.WALLET
    return when (category?.id) {
        "food", "snack" -> LedgerIcon.FOOD
        "drink" -> LedgerIcon.COFFEE
        "grocery", "clothes", "digital" -> LedgerIcon.BAG
        "bus", "taxi" -> LedgerIcon.BUS
        "house" -> LedgerIcon.HOME
        "fun" -> LedgerIcon.MUSIC
        "health" -> LedgerIcon.HEALTH
        else -> LedgerIcon.TAG
    }
}

internal fun Context.iconBadge(icon: LedgerIcon, tint: Int, fill: Int, size: Int, radius: Int = 13) =
    FrameLayout(this).apply {
        background = rectangle(fill, radius)
        addView(IconView(context, icon, tint), FrameLayout.LayoutParams(dp(size), dp(size), Gravity.CENTER))
    }

internal fun Context.iconAction(icon: LedgerIcon, title: String, visibleLabel: Boolean = true,
    filled: Boolean = false, configureIcon: IconView.() -> Unit = {}, action: () -> Unit,
) = row().apply {
    val tint = if (filled) Palette.onPrimary else Palette.ink
    val fill = when { filled -> Palette.primary; visibleLabel -> Palette.light; else -> Color.TRANSPARENT }
    background = actionSurface(fill, 14, lightInk = filled)
    minimumWidth = dp(48)
    minimumHeight = dp(48)
    gravity = Gravity.CENTER
    setPadding(dp(if (visibleLabel) 12 else 10), 0, dp(if (visibleLabel) 12 else 10), 0)
    addView(IconView(context, icon, tint).apply(configureIcon), LinearLayout.LayoutParams(dp(20), dp(20)))
    if (visibleLabel) addView(label(title, 14f, tint, true), LinearLayout.LayoutParams(-2, -2).apply {
        marginStart = dp(7)
    })
    contentDescription = title
    asButton(action)
}

internal class IconView(context: Context, private val icon: LedgerIcon, color: Int) : View(context) {
    var showUpdateDot = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeWidth = 1.65f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    override fun onDraw(canvas: Canvas) {
        val scale = minOf(width, height) / 24f
        canvas.save()
        canvas.translate((width - 24 * scale) / 2, (height - 24 * scale) / 2)
        canvas.scale(scale, scale)
        fun path(vararg xy: Int) {
            val shape = Path()
            shape.moveTo(xy[0].toFloat(), xy[1].toFloat())
            for (i in 2 until xy.size step 2) shape.lineTo(xy[i].toFloat(), xy[i + 1].toFloat())
            canvas.drawPath(shape, paint)
        }
        fun box(l: Int, t: Int, r: Int, b: Int, radius: Float = 2f) {
            canvas.drawRoundRect(l.toFloat(), t.toFloat(), r.toFloat(), b.toFloat(), radius, radius, paint)
        }
        fun circle(x: Int, y: Int, r: Float) = canvas.drawCircle(x.toFloat(), y.toFloat(), r, paint)
        when (icon) {
            LedgerIcon.MENU -> { path(4, 7, 20, 7); path(4, 12, 20, 12); path(4, 17, 15, 17) }
            LedgerIcon.BACK -> { path(11, 5, 4, 12, 11, 19); path(4, 12, 20, 12) }
            LedgerIcon.CLOSE -> { path(6, 6, 18, 18); path(6, 18, 18, 6) }
            LedgerIcon.TRASH -> {
                path(3, 6, 21, 6); path(9, 6, 9, 3, 15, 3, 15, 6)
                path(5, 6, 6, 21, 18, 21, 19, 6); path(10, 10, 10, 17); path(14, 10, 14, 17)
            }
            LedgerIcon.DOWN -> path(6, 9, 12, 15, 18, 9)
            LedgerIcon.LEFT -> path(15, 6, 9, 12, 15, 18)
            LedgerIcon.RIGHT -> path(9, 6, 15, 12, 9, 18)
            LedgerIcon.ADD -> { path(5, 12, 19, 12); path(12, 5, 12, 19) }
            LedgerIcon.SEARCH -> { circle(10, 10, 6f); path(15, 15, 21, 21) }
            LedgerIcon.CHART -> { path(4, 4, 4, 20, 21, 20); path(8, 16, 8, 12); path(13, 16, 13, 9); path(18, 16, 18, 5) }
            LedgerIcon.CALENDAR, LedgerIcon.CALENDAR_OFF -> {
                box(4, 5, 20, 21); path(4, 10, 20, 10); path(8, 3, 8, 7); path(16, 3, 16, 7)
                if (icon == LedgerIcon.CALENDAR) path(8, 15, 11, 15) else {
                    path(10, 13, 14, 17); path(14, 13, 10, 17)
                }
            }
            LedgerIcon.LIST -> { for (y in listOf(6, 12, 18)) { circle(4, y, .6f); path(9, y, 20, y) } }
            LedgerIcon.FLAG -> { path(5, 21, 5, 4, 18, 4, 16, 8, 18, 12, 5, 12) }
            LedgerIcon.CLOCK -> { circle(12, 12, 9f); path(12, 6, 12, 12, 16, 12) }
            LedgerIcon.HISTORY -> {
                canvas.drawArc(4f, 4f, 20f, 20f, 220f, 302f, false, paint)
                path(4, 4, 4, 9, 9, 9); path(12, 7, 12, 12, 15, 14)
            }
            LedgerIcon.BELL, LedgerIcon.BELL_OFF -> {
                canvas.drawPath(Path().apply {
                    moveTo(4f, 17f)
                    quadTo(6f, 14f, 6f, 12f)
                    lineTo(6f, 9f)
                    cubicTo(6f, 1f, 18f, 1f, 18f, 9f)
                    lineTo(18f, 12f)
                    quadTo(18f, 14f, 20f, 17f)
                    close()
                    moveTo(10f, 20f)
                    quadTo(12f, 23f, 14f, 20f)
                }, paint)
                if (icon == LedgerIcon.BELL_OFF) path(3, 3, 21, 21)
            }
            LedgerIcon.PENCIL -> { path(4, 20, 5, 15, 16, 4, 20, 8, 9, 19, 4, 20); path(14, 6, 18, 10) }
            LedgerIcon.CHECKBOX -> box(3, 3, 21, 21, 4f)
            LedgerIcon.CHECKED -> { box(3, 3, 21, 21, 4f); path(7, 12, 10, 15, 17, 8) }
            LedgerIcon.CHECK -> path(5, 12, 10, 17, 19, 7)
            LedgerIcon.BOOK -> { box(5, 3, 20, 21); path(8, 3, 8, 21); path(11, 8, 17, 8); path(11, 12, 16, 12); path(11, 16, 17, 16) }
            LedgerIcon.SYNC -> { path(3, 9, 7, 5, 16, 5, 20, 9); path(20, 4, 20, 9, 15, 9); path(21, 15, 17, 19, 8, 19, 4, 15); path(4, 20, 4, 15, 9, 15) }
            LedgerIcon.TAG -> { path(3, 4, 12, 4, 21, 13, 13, 21, 3, 11, 3, 4); circle(8, 8, .7f) }
            LedgerIcon.SETTINGS -> {
                path(9, 3, 15, 3, 16, 6, 19, 6, 22, 11, 20, 13, 21, 16, 18, 20, 15, 19,
                    13, 22, 8, 21, 7, 18, 4, 17, 2, 12, 4, 10, 4, 7, 8, 6, 9, 3)
                circle(12, 12, 3f)
            }
            LedgerIcon.SUN -> {
                circle(12, 12, 4f)
                path(12, 3, 12, 5); path(12, 19, 12, 21)
                path(3, 12, 5, 12); path(19, 12, 21, 12)
                path(6, 6, 7, 7); path(17, 17, 18, 18)
                path(6, 18, 7, 17); path(17, 7, 18, 6)
            }
            LedgerIcon.MOON -> canvas.drawPath(Path().apply {
                moveTo(20f, 15f)
                cubicTo(13f, 16f, 8f, 10f, 10f, 4f)
                cubicTo(5.5f, 5f, 3f, 9f, 4f, 14f)
                cubicTo(5.5f, 22f, 17f, 23f, 20f, 15f)
                close()
            }, paint)
            LedgerIcon.PERSON -> {
                circle(12, 8, 3.5f)
                canvas.drawArc(5f, 14f, 19f, 25f, 180f, 180f, false, paint)
            }
            LedgerIcon.COPY -> {
                path(16, 4, 5, 4, 5, 17)
                box(8, 7, 19, 21)
            }
            LedgerIcon.FOOD -> { path(4, 12, 20, 12, 18, 17, 15, 19, 9, 19, 6, 17, 4, 12); path(8, 21, 16, 21); path(8, 8, 10, 4); path(13, 8, 15, 4) }
            LedgerIcon.COFFEE -> { box(4, 7, 16, 18, 3f); canvas.drawArc(13f, 8f, 21f, 15f, -90f, 180f, false, paint); path(3, 21, 21, 21); path(9, 4, 13, 4) }
            LedgerIcon.BAG -> { box(5, 8, 19, 21); canvas.drawArc(8f, 3f, 16f, 12f, 180f, 180f, false, paint); path(8, 8, 8, 11); path(16, 8, 16, 11) }
            LedgerIcon.BUS -> { box(4, 4, 20, 18, 3f); path(4, 11, 20, 11); path(7, 18, 7, 21); path(17, 18, 17, 21); circle(8, 15, .7f); circle(16, 15, .7f) }
            LedgerIcon.HOME -> { path(3, 11, 12, 4, 21, 11); path(5, 10, 5, 20, 19, 20, 19, 10); path(10, 20, 10, 14, 14, 14, 14, 20) }
            LedgerIcon.MUSIC -> { path(10, 17, 10, 6, 19, 4, 19, 15); circle(7, 17, 3f); circle(16, 15, 3f) }
            LedgerIcon.HEALTH -> { box(3, 4, 21, 20, 4f); path(8, 12, 16, 12); path(12, 8, 12, 16) }
            LedgerIcon.WALLET -> { box(3, 5, 21, 19, 3f); box(14, 10, 21, 15); circle(17, 12, .5f) }
            LedgerIcon.SWAP -> { path(3, 8, 20, 8, 16, 4); path(21, 16, 4, 16, 8, 20) }
            LedgerIcon.MORE -> { circle(5, 12, .9f); circle(12, 12, .9f); circle(19, 12, .9f) }
            LedgerIcon.NOTE -> { path(6, 3, 18, 3, 18, 16, 13, 21, 6, 21, 6, 3); path(13, 21, 13, 16, 18, 16); path(9, 8, 15, 8); path(9, 12, 14, 12) }
            LedgerIcon.ERASE -> { path(2, 12, 8, 6, 21, 6, 21, 18, 8, 18, 2, 12); path(11, 9, 17, 15); path(11, 15, 17, 9) }
            LedgerIcon.GIFT -> { box(4, 9, 20, 20); path(3, 13, 21, 13); path(12, 20, 12, 9); circle(9, 6, 3f); circle(15, 6, 3f) }
            LedgerIcon.PLANE -> path(3, 13, 10, 11, 10, 5, 12, 2, 14, 5, 14, 11, 21, 13, 21, 15, 14, 14, 14, 19, 16, 21, 8, 21, 10, 19, 10, 14, 3, 15, 3, 13)
            LedgerIcon.SHIRT -> path(3, 8, 8, 4, 10, 6, 14, 6, 16, 4, 21, 8, 19, 12, 16, 11, 16, 20, 8, 20, 8, 11, 5, 12, 3, 8)
            LedgerIcon.PHONE -> { box(7, 3, 17, 21, 2f); path(10, 17, 14, 17) }
            LedgerIcon.PET -> { circle(5, 8, 1.7f); circle(10, 5, 1.7f); circle(14, 5, 1.7f); circle(19, 8, 1.7f); path(5, 17, 9, 11, 15, 11, 19, 17, 17, 20, 12, 18, 7, 20, 5, 17) }
            LedgerIcon.SPORT -> { circle(12, 12, 9f); path(4, 8, 20, 16); path(9, 4, 15, 20); path(4, 15, 7, 12, 9, 7); path(15, 17, 18, 13, 20, 10) }
            LedgerIcon.LIGHTNING -> path(13, 2, 5, 14, 11, 14, 10, 22, 19, 10, 13, 10, 13, 2)
            LedgerIcon.CYCLE -> { circle(5, 16, 4f); circle(19, 16, 4f); path(5, 16, 9, 8, 14, 16, 19, 16, 16, 5, 13, 5); path(7, 8, 11, 8) }
            LedgerIcon.FLOWER -> { circle(12, 9, 5f); circle(12, 9, 1.5f); path(12, 14, 12, 21); path(6, 16, 12, 20, 18, 16) }
            LedgerIcon.CAMERA -> { box(3, 6, 21, 19, 3f); circle(12, 12, 3.5f); path(9, 6, 10, 4, 14, 4, 15, 6) }
            LedgerIcon.BRIEFCASE -> { box(3, 7, 21, 20, 3f); path(8, 7, 8, 4, 16, 4, 16, 7); path(4, 12, 20, 12); path(12, 11, 12, 14) }
            LedgerIcon.COIN -> { circle(12, 12, 9f); path(8, 7, 12, 11, 16, 7); path(8, 12, 16, 12); path(8, 15, 16, 15); path(12, 11, 12, 18) }
            LedgerIcon.VOICE -> { path(4, 10, 4, 14); path(8, 7, 8, 17); path(12, 4, 12, 20); path(16, 7, 16, 17); path(20, 10, 20, 14) }
            LedgerIcon.KEYBOARD -> {
                box(2, 5, 22, 19, 3f)
                for (y in listOf(9, 12)) for (x in listOf(6, 10, 14, 18)) circle(x, y, .35f)
                path(8, 15, 16, 15)
            }
        }
        if (showUpdateDot) {
            val tint = paint.color
            paint.style = Paint.Style.FILL
            paint.color = Palette.updateDot
            canvas.drawCircle(20.3f, 3.7f, 3.2f, paint)
            paint.color = tint
            paint.style = Paint.Style.STROKE
        }
        canvas.restore()
    }
}
