package com.earthpanda.qishuimusictv

import android.content.Context
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView

/** Shared loading indicator for data requests and playback preparation. */
internal class LoadingView(context: Context, sizePt: Int = 32) : FrameLayout(context) {
    private val icon = ImageView(context).apply {
        setImageResource(R.drawable.ic_loading_ring)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val rotation = ObjectAnimator.ofFloat(icon, View.ROTATION, 0f, 360f).apply {
        duration = 800
        interpolator = LinearInterpolator()
        repeatCount = ValueAnimator.INFINITE
    }

    init {
        contentDescription = "正在加载"
        isFocusable = false
        val cardSize = if (sizePt >= 32) sizePt + 32 else sizePt + 8
        val card = FrameLayout(context).apply { background = context.shape(Color.rgb(38, 38, 38)) }
        card.addView(icon, LayoutParams(context.pt(sizePt), context.pt(sizePt), Gravity.CENTER))
        addView(card, LayoutParams(context.pt(cardSize), context.pt(cardSize), Gravity.CENTER))
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (isShown && !rotation.isStarted) rotation.start()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible && isAttachedToWindow) {
            if (!rotation.isStarted) rotation.start()
        } else {
            rotation.cancel()
            icon.rotation = 0f
        }
    }

    override fun onDetachedFromWindow() {
        rotation.cancel()
        icon.rotation = 0f
        super.onDetachedFromWindow()
    }
}
