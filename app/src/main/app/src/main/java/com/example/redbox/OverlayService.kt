package com.example.redbox

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.TextView
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import kotlin.math.abs

class OverlayService : Service() {

    private lateinit var wm: WindowManager
    private lateinit var boxView: BoxView
    private lateinit var button: TextView
    private lateinit var buttonLp: WindowManager.LayoutParams

    private var projection: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var detector: ObjectDetector? = null

    private val thread = HandlerThread("redbox-detect").apply { start() }
    private val bg = Handler(thread.looper)
    private val ui = Handler(Looper.getMainLooper())

    @Volatile private var active = false
    private var lastFrame = 0L
    private var started = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (started) return START_NOT_STICKY
        val code = intent?.getIntExtra("code", 0) ?: 0
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
            intent?.getParcelableExtra("data", Intent::class.java) else legacyData(intent)
        if (data == null) { stopSelf(); return START_NOT_STICKY }
        started = true

        startAsForeground()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager

        detector = ObjectDetector.createFromOptions(
            this,
            ObjectDetector.ObjectDetectorOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath("model.tflite").build())
                .setRunningMode(RunningMode.IMAGE)
                .setMaxResults(8)
                .setScoreThreshold(0.35f)
                .setCategoryAllowlist(listOf("person"))
                .build()
        )

        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = mpm.getMediaProjection(code, data)
        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { ui.post { stopSelf() } }
        }, ui)

        addBoxOverlay()
        addButton()
        buildCapture()
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION")
    private fun legacyData(i: Intent?): Intent? = i?.getParcelableExtra("data")

    private fun startAsForeground() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel("redbox", "RedBox", NotificationManager.IMPORTANCE_LOW))
        val n: Notification = Notification.Builder(this, "redbox")
            .setContentTitle("RedBox চালু আছে")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .build()
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(1, n)
    }

    private fun overlayParams(w: Int, h: Int, flags: Int) =
        WindowManager.LayoutParams(w, h, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, flags, PixelFormat.TRANSLUCENT)

    private fun addBoxOverlay() {
        boxView = BoxView(this)
        val lp = overlayParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        )
        if (Build.VERSION.SDK_INT >= 28)
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        wm.addView(boxView, lp)
    }

    private fun addButton() {
        val size = (56 * resources.displayMetrics.density).toInt()
        button = TextView(this).apply {
            text = "OFF"
            setTextColor(Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
        }
        paintButton()
        buttonLp = overlayParams(size, size, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24; y = 300
        }
        var sx = 0; var sy = 0; var tx = 0f; var ty = 0f
        var moved = false; var downAt = 0L
        button.setOnTouchListener { v, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    sx = buttonLp.x; sy = buttonLp.y; tx = e.rawX; ty = e.rawY
                    moved = false; downAt = SystemClock.uptimeMillis()
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - tx).toInt(); val dy = (e.rawY - ty).toInt()
                    if (abs(dx) > 12 || abs(dy) > 12) moved = true
                    if (moved) { buttonLp.x = sx + dx; buttonLp.y = sy + dy; wm.updateViewLayout(v, buttonLp) }
                }
                MotionEvent.ACTION_UP -> if (!moved) {
                    if (SystemClock.uptimeMillis() - downAt > 1000) stopSelf() else toggle()
                }
            }
            true
        }
        wm.addView(button, buttonLp)
    }

    private fun paintButton() {
        button.text = if (active) "ON" else "OFF"
        button.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (active) 0xCC008800.toInt() else 0xCC333333.toInt())
        }
    }

    private fun toggle() {
        active = !active
        paintButton()
        // OFF হলে স্ক্রিন ক্যাপচার পুরো থামে, ON হলে আবার চালু হয়
        vd?.surface = if (active) reader?.surface else null
        if (!active) boxView.setBoxes(emptyList(), 1, 1)
    }

    private fun buildCapture() {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm)
        // মডেল নিজে ৩২০px-এ কাজ করে, তাই এর চেয়ে বড় ছবি নেওয়ার দরকার নেই
        val scale = 320f / maxOf(dm.widthPixels, dm.heightPixels)
        val w = (dm.widthPixels * scale).toInt().coerceAtLeast(2)
        val h = (dm.heightPixels * scale).toInt().coerceAtLeast(2)
        reader?.close()
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        r.setOnImageAvailableListener({ onFrame(it) }, bg)
        reader = r
        val d = vd
        if (d == null) {
            vd = projection?.createVirtualDisplay(
                "redbox", w, h, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                if (active) r.surface else null, null, null
            )
        } else {
            d.resize(w, h, dm.densityDpi)
            d.surface = if (active) r.surface else null
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (started) ui.postDelayed({ buildCapture() }, 300)
    }

    private fun onFrame(r: ImageReader) {
        val img = try { r.acquireLatestImage() } catch (e: Exception) { null } ?: return
        try {
            val now = SystemClock.uptimeMillis()
            // প্রতি ২০০ms-এ একবার, মানে সেকেন্ডে ৫ বার
            if (!active || now - lastFrame < 200) return
            lastFrame = now
            val p = img.planes[0]
            val w = img.width
            val h = img.height
            val pad = (p.rowStride - p.pixelStride * w) / p.pixelStride
            val full = Bitmap.createBitmap(w + pad, h, Bitmap.Config.ARGB_8888)
            full.copyPixelsFromBuffer(p.buffer)
            val bmp = if (pad > 0) Bitmap.createBitmap(full, 0, 0, w, h) else full
            val res = detector?.detect(BitmapImageBuilder(bmp).build())
            val boxes: List<RectF> = res?.detections()?.map { RectF(it.boundingBox()) } ?: emptyList()
            ui.post { if (active) boxView.setBoxes(boxes, w, h) }
        } catch (e: Exception) {
            // skip this frame
        } finally {
            img.close()
        }
    }

    override fun onDestroy() {
        active = false
        try { wm.removeView(button) } catch (e: Exception) {}
        try { wm.removeView(boxView) } catch (e: Exception) {}
        vd?.release()
        reader?.close()
        try { projection?.stop() } catch (e: Exception) {}
        detector?.close()
        thread.quitSafely()
        super.onDestroy()
    }
}
