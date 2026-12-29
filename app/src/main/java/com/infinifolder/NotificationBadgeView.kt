package com.infinifolder

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import java.util.concurrent.Future

/** A separate overlay so notification updates do not replace artwork or restart the browser. */
internal class NotificationBadgeView(
    context: Context,
    private val launch: Boolean,
    private val uri: Uri,
    private val directory: Boolean,
) : TextView(context) {
    private var subscription: AutoCloseable? = null
    private var request: Future<*>? = null
    private var generation = 0L

    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()

    init {
        visibility = View.GONE
        textSize = 10f
        setTextColor(Color.WHITE)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        includeFontPadding = false
        minWidth = dp(17)
        setPadding(dp(4), 0, dp(4), 0)
        background = GradientDrawable().apply {
            setColor(0xFFD32F2F.toInt())
            cornerRadius = dp(9).toFloat()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        subscription = AppNotificationBadges.listen(::refresh)
        refresh()
    }

    override fun onDetachedFromWindow() {
        generation++
        request?.cancel(true)
        request = null
        subscription?.close()
        subscription = null
        super.onDetachedFromWindow()
    }

    private fun refresh() {
        request?.cancel(true)
        val current = ++generation
        request = AppNotificationBadges.loadCount(context.applicationContext, launch, uri, directory) { count ->
            if (current != generation) return@loadCount
            visibility = if (count > 0) View.VISIBLE else View.GONE
            text = if (count > 999) "999+" else count.toString()
            contentDescription = if (count > 0) "$count notifications" else null
        }
    }

    companion object {
        fun attach(frame: FrameLayout, uri: Uri, directory: Boolean, ownerPackage: String?) {
            if (!AppNotificationBadges.canBadge(frame.context, uri, directory)) return
            val view = NotificationBadgeView(frame.context, ownerPackage == LaunchProgramsBroker.CALLER, uri, directory)
            frame.addView(view, FrameLayout.LayoutParams(-2, view.dp(18), Gravity.TOP or Gravity.END))
        }
    }
}
