package com.satr.blur

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Foreground service: captures the screen (MediaProjection), runs the models on-device,
 * and sends the blur layer to the overlay. Nothing leaves the phone — the app has no INTERNET permission.
 */
class CaptureService : Service() {

    companion object {
        const val ACTION_START = "com.satr.blur.START"
        const val ACTION_STOP = "com.satr.blur.STOP"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        private const val CHANNEL = "satr"
        private const val NOTIF_ID = 7
        private const val CAPTURE_WIDTH = 720   // analysis resolution (portrait width)

        @Volatile var instance: CaptureService? = null
        @Volatile var running = false
        @Volatile var lastMs = 0L
        @Volatile var lastTargets = 0
        const val EXTRA_FROM_SCREEN = "fromScreen"

        // Recent screen frames (one every ~0.7 s, last ~3 s) for "Satter missed this": when the user taps the
        // notification action, the newest frames show the notification shade, so the label screen offers
        // these earlier frames. Kept in memory only; nothing is saved unless the user labels a face.
        private val recent = ArrayDeque<Pair<Long, Bitmap>>()
        fun recentFrames(): List<Bitmap> = synchronized(recent) { recent.map { it.second.copy(Bitmap.Config.ARGB_8888, false) } }
        private fun remember(frame: Bitmap) = synchronized(recent) {
            val now = SystemClock.uptimeMillis()
            if (recent.isNotEmpty() && now - recent.last().first < 700) return
            recent.addLast(now to frame.copy(Bitmap.Config.ARGB_8888, false))
            while (recent.size > 5) recent.removeFirst().second.recycle()
        }
        private fun forget() = synchronized(recent) { recent.forEach { it.second.recycle() }; recent.clear() }
    }

    private lateinit var thread: HandlerThread
    private lateinit var handler: Handler
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread({ android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); r.run() }, "satr-infer")
    }
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var capW = 0; private var capH = 0
    private var engine: SatrEngine? = null
    private var processor: FrameProcessor? = null
    private var settings = Prefs.Settings()
    private var fallbackOverlay: OverlayView? = null

    @Volatile private var busy = false
    @Volatile private var pending = false
    private var pullScheduled = false
    private var lastStart = 0L
    @Volatile private var lastFull = 0L
    @Volatile private var lastProcMs = 0L

    private val prefListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        settings = Prefs.load(this); worker.execute { processor?.reset() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        thread = HandlerThread("satr-capture").also { it.start() }
        handler = Handler(thread.looper)
        settings = Prefs.load(this)
        Prefs.sp(this).registerOnSharedPreferenceChangeListener(prefListener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        startForegroundCompat()
        if (projection != null) return START_NOT_STICKY
        val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
                            else @Suppress("DEPRECATION") intent?.getParcelableExtra(EXTRA_DATA)
        if (data == null) { Log.e(SatrEngine.TAG, "no projection data"); stopSelf(); return START_NOT_STICKY }
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mpm.getMediaProjection(code, data)
        if (mp == null) { stopSelf(); return START_NOT_STICKY }
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { Log.i(SatrEngine.TAG, "projection stopped"); handler.post { stopSelf() } }
        }, handler)
        instance = this; running = true
        worker.execute {
            val e = SatrEngine(this)
            // load models one by one with a pause in between, so the UI never stalls behind a long load
            runCatching { listOf("person", "face", "gender", "nudity").forEach { e.warmup(listOf(it)); Thread.sleep(150) } }
                .onFailure { Log.e(SatrEngine.TAG, "warmup failed", it) }
            engine = e; processor = FrameProcessor(e)
            handler.post { setupDisplay() }
        }
        if (!SatrAccessibilityService.isEnabled(this) && OverlayFactory.canUseAppOverlay(this)) addFallbackOverlay()
        return START_NOT_STICKY
    }

    private fun startForegroundCompat() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "ستر", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 1, Intent(this, CaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val open = PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n: Notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_shield)
            .setContentTitle("ستر يعمل")
            .setContentText("التحليل على جهازك فقط — اضغط للإعدادات")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "إيقاف", stop).build())
            .addAction(Notification.Action.Builder(null, "📸 لم يُخفِ — أضف للتدريب", PendingIntent.getActivity(this, 3,
                Intent(this, LabelActivity::class.java).putExtra(EXTRA_FROM_SCREEN, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).build())
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(NOTIF_ID, n)
    }

    // ------------------------------------------------------------------ capture
    private fun captureSize(): Pair<Int, Int> {
        val s = Screen.realSize(this)
        val portraitW = min(s.x, s.y)
        val sc = min(1f, CAPTURE_WIDTH.toFloat() / portraitW)
        return Pair(max(2, (s.x * sc).roundToInt() and 1.inv()), max(2, (s.y * sc).roundToInt() and 1.inv()))
    }

    private fun setupDisplay() {
        val mp = projection ?: return
        val (w, h) = captureSize()
        capW = w; capH = h
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        r.setOnImageAvailableListener({ pending = true; schedulePull() }, handler)
        val old = reader
        reader = r
        val d = display
        if (d == null) {
            display = mp.createVirtualDisplay("satr", w, h, resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, handler)
        } else {
            // Android 14+: a projection may create only one virtual display — resize it instead
            d.resize(w, h, resources.displayMetrics.densityDpi); d.surface = r.surface
        }
        old?.close()
        Log.i(SatrEngine.TAG, "capturing ${w}x$h")
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        handler.post {
            val (w, h) = captureSize()
            if (w != capW || h != capH) { setupDisplay(); SatrAccessibilityService.instance?.relayout(); worker.execute { processor?.reset() } }
        }
    }

    fun requestFrameSoon() { handler.post { lastStart = 0; pending = true; schedulePull() } }

    private fun schedulePull() {
        if (busy || pullScheduled) return
        // cap the analysis duty cycle at ~40%: wait at least 1.5x the last frame's cost before the next one
        val period = max(1000L / max(1, settings.fps), lastProcMs * 3 / 2)
        val wait = max(0L, lastStart + period - SystemClock.uptimeMillis())
        pullScheduled = true
        handler.postDelayed({ pullScheduled = false; pull() }, wait)
    }

    private fun pull() {
        if (busy || !pending) return
        val r = reader ?: return
        val img = try { r.acquireLatestImage() } catch (t: Throwable) { null }
        if (img == null) { pending = false; return }
        pending = false
        val bmp = try { toBitmap(img) } finally { img.close() }
        busy = true; lastStart = SystemClock.uptimeMillis()
        worker.execute {
            val t0 = SystemClock.uptimeMillis()
            try { processFrame(bmp) } catch (t: Throwable) { Log.e(SatrEngine.TAG, "frame failed", t) }
            finally {
                lastProcMs = SystemClock.uptimeMillis() - t0
                bmp.recycle(); handler.post { busy = false; if (pending) schedulePull() }
            }
        }
    }

    private fun toBitmap(img: Image): Bitmap {
        val plane = img.planes[0]
        val rowPx = plane.rowStride / plane.pixelStride
        val full = Bitmap.createBitmap(rowPx, img.height, Bitmap.Config.ARGB_8888)
        full.copyPixelsFromBuffer(plane.buffer)
        if (rowPx == img.width) return full
        val crop = Bitmap.createBitmap(full, 0, 0, img.width, img.height)
        full.recycle(); return crop
    }

    private fun processFrame(frame: Bitmap) {
        val p = processor ?: return
        val s = settings
        // Don't hide our own screens (settings, models, labelling) — the demo screen is processed like any app
        val fg = SatrAccessibilityService.fgPackage
        val own = fg == packageName && SatrAccessibilityService.fgClass?.contains("DemoActivity") != true
        if (!s.anyTarget() || own) { deliver(null); p.reset(); return }
        if (fg != "com.android.systemui") remember(frame)     // not the notification shade
        val now = SystemClock.uptimeMillis()
        if (p.isStatic(frame) && now - lastFull < 4000) return      // nothing moved: keep the current overlay
        lastFull = now
        val res = p.process(frame, s, now)
        lastMs = res.ms; lastTargets = res.targets
        deliver(res.overlay)
        Log.d(SatrEngine.TAG, "frame ${frame.width}x${frame.height} targets=${res.targets} ms=${res.ms}")
    }

    private fun deliver(b: Bitmap?) {
        val acc = SatrAccessibilityService.instance
        if (acc != null) { acc.show(b); return }
        val v = fallbackOverlay
        if (v != null) v.post { v.setFrame(b) } else b?.recycle()
    }

    private fun addFallbackOverlay() {
        runCatching {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            val v = OverlayView(this)
            val lp = OverlayFactory.params(this, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
            lp.alpha = 0.8f   // Android 12+ blocks touches through app overlays above 80% opacity
            wm.addView(v, lp); fallbackOverlay = v
        }.onFailure { Log.e(SatrEngine.TAG, "fallback overlay failed", it) }
    }

    override fun onDestroy() {
        running = false; instance = null; forget()
        Prefs.sp(this).unregisterOnSharedPreferenceChangeListener(prefListener)
        deliver(null)
        fallbackOverlay?.let { v -> runCatching { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(v) } }
        fallbackOverlay = null
        runCatching { display?.release() }; runCatching { reader?.close() }; runCatching { projection?.stop() }
        display = null; reader = null; projection = null
        worker.execute { engine?.close(); engine = null; processor = null }
        worker.shutdown()
        thread.quitSafely()
        super.onDestroy()
    }
}
