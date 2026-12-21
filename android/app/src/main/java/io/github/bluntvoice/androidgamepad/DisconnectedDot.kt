package io.github.bluntvoice.androidgamepad

import android.app.Application
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.widget.TextView
import java.lang.ref.WeakReference

/** The accessibility window and its service context cannot survive unbinding. */
internal class DisconnectedDot {
    // WindowManager owns the attached view. Do not keep its window context alive after removal.
    private var dot = WeakReference<TextView>(null)

    fun setRecovering(busy: Boolean) {
        val button = dot.get() ?: return
        button.isEnabled = !busy
        button.text = if (busy) "恢复中" else "恢复"
        button.contentDescription = if (busy) "正在恢复手柄输入" else "恢复无障碍手柄输入"
        val indicator = button.compoundDrawablesRelative[0] as GradientDrawable
        indicator.setColor(if (busy) PanelStatus.PAUSED.color else PanelStatus.REPAIR.color)
    }

    fun show(app: Application, bounds: Rect) {
        if (dot.get()?.isAttachedToWindow == true) return
        try {
            if (!Settings.canDrawOverlays(app)) return
            val display = app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY) ?: return
            val context = app.createWindowContext(display, LayoutParams.TYPE_APPLICATION_OVERLAY, null)
            val windows = context.getSystemService(WindowManager::class.java)
            val density = context.resources.displayMetrics.density
            fun dp(size: Int) = (size * density).toInt()
            val view = TextView(context).apply {
                minHeight = dp(48)
                minWidth = dp(88)
                gravity = Gravity.CENTER
                textSize = 14f
                setTextColor(Color.WHITE)
                setPadding(dp(12), 0, dp(12), 0)
                compoundDrawablePadding = dp(6)
                val indicator = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setSize(dp(8), dp(8))
                    setColor(PanelStatus.REPAIR.color)
                }
                setCompoundDrawablesRelativeWithIntrinsicBounds(indicator, null, null, null)
                background = GradientDrawable().apply {
                    setColor(0xF225303E.toInt())
                    cornerRadius = dp(24).toFloat()
                }
                filterTouchesWhenObscured = true
                isFocusable = true
                setOnClickListener { GameSession.recoverInput() }
            }
            dot = WeakReference(view)
            setRecovering(GameSession.recoveryInProgress.value)
            view.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
            val screen = windows.maximumWindowMetrics.bounds
            val params = LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, LayoutParams.TYPE_APPLICATION_OVERLAY,
                LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_NOT_TOUCH_MODAL or LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                title = "安卓手柄控制台无障碍恢复"
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                val travel = ((screen.width() - view.measuredWidth) / 2).coerceAtLeast(0)
                x = (bounds.centerX() - screen.centerX()).coerceIn(-travel, travel)
                y = (bounds.centerY() - view.measuredHeight / 2)
                    .coerceIn(0, (screen.height() - view.measuredHeight).coerceAtLeast(0))
            }
            windows.addView(view, params)
        } catch (failure: RuntimeException) {
            dot.clear()
            Log.w("GamepadSession", "Cannot show disconnect indicator", failure)
        }
    }

    fun hide() {
        val view = dot.get() ?: return
        dot.clear()
        try {
            view.context.getSystemService(WindowManager::class.java).removeViewImmediate(view)
        } catch (failure: RuntimeException) {
            Log.w("GamepadSession", "Cannot remove disconnect indicator", failure)
        }
    }
}
