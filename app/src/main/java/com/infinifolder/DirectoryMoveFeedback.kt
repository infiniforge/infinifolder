package com.infinifolder

import android.animation.ValueAnimator
import android.view.View
import android.view.animation.LinearInterpolator
import java.util.WeakHashMap
import kotlin.math.PI
import kotlin.math.cos

/** Shared visual feedback for directories that receive a completed move. */
object DirectoryMoveFeedback {
    private val animations = WeakHashMap<View, ValueAnimator>()

    fun breathe(view: View?) {
        if (view == null || !view.isAttachedToWindow || view.width <= 0 || view.height <= 0) return
        animations[view]?.cancel()

        val baseScaleX = view.scaleX
        val baseScaleY = view.scaleY
        lateinit var animator: ValueAnimator
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1_080L
            interpolator = LinearInterpolator()
            addUpdateListener { value ->
                val progress = value.animatedValue as Float
                val pulse = ((1.0 - cos(progress * 4.0 * PI)) * 0.5 * 0.075).toFloat()
                view.scaleX = baseScaleX * (1f + pulse)
                view.scaleY = baseScaleY * (1f + pulse)
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private fun restoreScale() {
                    if (animations[view] === animator) {
                        view.scaleX = baseScaleX
                        view.scaleY = baseScaleY
                        animations.remove(view)
                    }
                }

                override fun onAnimationCancel(animation: android.animation.Animator) = restoreScale()
                override fun onAnimationEnd(animation: android.animation.Animator) = restoreScale()
            })
        }
        animations[view] = animator
        animator.start()
    }
}
