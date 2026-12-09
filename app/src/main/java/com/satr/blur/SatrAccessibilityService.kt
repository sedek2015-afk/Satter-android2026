package com.satr.blur

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent

/**
 * Hosts the blur overlay above every app (TYPE_ACCESSIBILITY_OVERLAY: touches pass through,
 * no "display over other apps" permission, not subject to the 80% opacity limit of normal overlays).
 * It does NOT read screen content — capture is done by MediaProjection in CaptureService.
 */
class SatrAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile var instance: SatrAccessibilityService? = null
        @Volatile var fgPackage: String? = null
        @Volatile var fgClass: String? = null
        @Volatile var lastScroll = 0L

        fun isEnabled(ctx: Context): Boolean {
            val me = ComponentName(ctx, SatrAccessibilityService::class.java).flattenToString()
            val list = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            return list.split(':').any { it.equals(me, ignoreCase = true) }
        }
    }

    private var overlay: OverlayView? = null

    override fun onServiceConnected() {
        instance = this
        try {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            val v = OverlayView(this)
            wm.addView(v, OverlayFactory.params(this, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY))
            overlay = v
            Log.i(SatrEngine.TAG, "accessibility overlay attached")
        } catch (t: Throwable) { Log.e(SatrEngine.TAG, "overlay failed", t) }
    }

    /** Thread-safe: hands the bitmap to the UI thread. Passing null clears the overlay. */
    fun show(b: Bitmap?) {
        val v = overlay
        if (v == null) { b?.recycle(); return }
        v.post { v.setFrame(b) }
    }

    fun relayout() {
        val v = overlay ?: return
        v.post {
            runCatching {
                (getSystemService(WINDOW_SERVICE) as WindowManager)
                    .updateViewLayout(v, OverlayFactory.params(this, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY))
            }
        }
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        e ?: return
        when (e.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                fgPackage = e.packageName?.toString(); fgClass = e.className?.toString()
            }
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                lastScroll = System.currentTimeMillis()
                CaptureService.instance?.requestFrameSoon()
            }
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        overlay?.let { runCatching { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(it) } }
        overlay = null; instance = null
        super.onDestroy()
    }
}
