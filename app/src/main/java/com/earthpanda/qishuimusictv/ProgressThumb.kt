package com.earthpanda.qishuimusictv

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable

/** A fixed-size thumb keeps its circular bounds while focus changes its visual size. */
internal class ProgressThumb(context: Context) : Drawable() {
    private val size = context.pt(18)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var focused = false

    override fun isStateful() = true
    override fun onStateChange(state: IntArray): Boolean {
        val next = state.contains(android.R.attr.state_focused)
        if (focused == next) return false
        focused = next
        invalidateSelf()
        return true
    }

    override fun draw(canvas: Canvas) {
        paint.color = if (focused) ACCENT else Color.WHITE
        val radius = minOf(bounds.width(), bounds.height()) * if (focused) 0.42f else 0.20f
        canvas.drawCircle(bounds.exactCenterX(), bounds.exactCenterY(), radius, paint)
    }

    override fun getIntrinsicWidth() = size
    override fun getIntrinsicHeight() = size
    override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
    @Deprecated("Deprecated in Android")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
