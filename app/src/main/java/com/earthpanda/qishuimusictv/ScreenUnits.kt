package com.earthpanda.qishuimusictv

import android.content.Context
import android.content.res.Resources
import android.util.TypedValue
import android.widget.TextView
import kotlin.math.roundToInt

/** A 1920 x 1080 reference frame maps to the configured design-point canvas. */
internal object ScreenUnits {
    fun adapt(resources: Resources): Resources {
        val metrics = resources.displayMetrics
        val shortSide = minOf(metrics.widthPixels, metrics.heightPixels)
        if (shortSide > 0) metrics.xdpi = shortSide * 72f / BuildConfig.DESIGN_HEIGHT
        return resources
    }
}

internal fun Context.pt(value: Int): Int = TypedValue.applyDimension(
    TypedValue.COMPLEX_UNIT_PT, value.toFloat(), resources.displayMetrics,
).roundToInt()

internal fun TextView.setTextPtSize(size: Float) = setTextSize(TypedValue.COMPLEX_UNIT_PT, size)
