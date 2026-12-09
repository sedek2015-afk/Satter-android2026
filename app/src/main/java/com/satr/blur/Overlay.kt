package com.satr.blur

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager

object Screen {
    /** Full physical display size in pixels (including status/navigation bars). */
    @Suppress("DEPRECATION")
    fun realSize(ctx: Context): Point {
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds; Point(b.width(), b.height())
        } else {
            val p = Point(); wm.defaultDisplay.getRealSize(p); p
        }
    }
}

/** Transparent full-screen view that draws the latest blur layer, mapped onto the physical screen. */
@SuppressLint("ViewConstructor")
class OverlayView(ctx: Context) : View(ctx) {
    private var bmp: Bitmap? = null
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val loc = IntArray(2)
    private val dst = Rect()

    /** Must be called on the UI thread. */
    fun setFrame(b: Bitmap?) {
        val old = bmp
        bmp = b
        invalidate()
        if (old != null && old !== b) old.recycle()
    }

    override fun onDraw(canvas: Canvas) {
        val b = bmp ?: return
        if (b.isRecycled) return
        getLocationOnScreen(loc)
        val size = Screen.realSize(context)
        dst.set(-loc[0], -loc[1], -loc[0] + size.x, -loc[1] + size.y)
        canvas.drawBitmap(b, null, dst, paint)
    }
}

/** Builds overlay windows. Accessibility overlays are preferred: touches pass through and they are "trusted". */
object OverlayFactory {
    fun params(ctx: Context, type: Int): WindowManager.LayoutParams {
        val size = Screen.realSize(ctx)
        return WindowManager.LayoutParams(
            size.x, size.y, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0; y = 0
            if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode =
                if (Build.VERSION.SDK_INT >= 30) WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            title = "SatrOverlay"
        }
    }

    fun canUseAppOverlay(ctx: Context) = Settings.canDrawOverlays(ctx)
}
