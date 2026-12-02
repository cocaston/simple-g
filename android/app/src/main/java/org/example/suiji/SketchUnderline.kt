package org.example.suiji

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable

internal class SketchUnderline(color: Int, private val depth: Float) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeWidth = depth * .42f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val wave = Path()

    override fun draw(canvas: Canvas) {
        val inset = paint.strokeWidth / 2
        val left = bounds.left + inset
        val width = bounds.width() - 2 * inset
        if (width <= 0) return
        val base = bounds.bottom - depth / 2
        wave.rewind()
        wave.moveTo(left, base + depth * .12f)
        wave.cubicTo(left + width * .14f, base + depth * .04f, left + width * .22f, base - depth * .37f,
            left + width * .37f, base - depth * .24f)
        wave.cubicTo(left + width * .55f, base - depth * .10f, left + width * .57f, base + depth * .29f,
            left + width * .73f, base + depth * .17f)
        wave.cubicTo(left + width * .84f, base + depth * .08f, left + width * .92f, base - depth * .22f,
            left + width, base - depth * .32f)
        canvas.drawPath(wave, paint)
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
