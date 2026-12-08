package com.zy.horseoverlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Toast

/**
 * 悬浮窗服务：MediaProjection 截屏 → Solver 求解 → 透明叠加层画标记
 * 控制面板可拖动；长按面板退出服务
 */
class OverlayService : Service() {

    private lateinit var wm: WindowManager
    private var projection: MediaProjection? = null
    private var vdisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var markerView: MarkerView? = null
    private var panel: LinearLayout? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var screenW = 0
    private var screenH = 0
    private var dpi = 0
    private val main = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val metric = resources.displayMetrics
        dpi = metric.densityDpi
        // Context 没有 windowManager 属性（那是 Activity 的），Service 必须走 getSystemService
        @Suppress("DEPRECATION")
        val real = android.graphics.Point().also { wm.defaultDisplay.getRealSize(it) }
        screenW = real.x
        screenH = real.y
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || projection != null) return START_NOT_STICKY

        val channel = NotificationChannel("cap", "小马悬浮求解",
            NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        val notif = Notification.Builder(this, "cap")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("小马悬浮求解运行中")
            .setContentText("点按悬浮窗按钮进行识别")
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, notif,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, notif)
        }

        val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val data = intent.getParcelableExtra<Intent>("data")!!
        val code = intent.getIntExtra("code", 0)

        projection = mgr.getMediaProjection(code, data)
        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, main)

        reader = ImageReader.newInstance(screenW, screenH, PixelFormat.RGBA_8888, 2)
        vdisplay = projection!!.createVirtualDisplay(
            "HorseCap", screenW, screenH, dpi,
            DisplayManager_VD_FLAGS, reader!!.surface, null, main)

        addOverlay()
        addPanel()
        return START_NOT_STICKY
    }

    private fun addOverlay() {
        markerView = MarkerView(this)
        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT)
        wm.addView(markerView, p)
    }

    private fun addPanel() {
        val panelLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(12, 12, 12, 12)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0x66222222)
                cornerRadius = 24f
            }
        }
        val bRec = Button(this).apply { text = "识别" }
        val bClear = Button(this).apply { text = "清空" }
        panelLayout.addView(bRec)
        panelLayout.addView(bClear)

        bRec.setOnClickListener { onRecognize() }
        bClear.setOnClickListener {
            markerView?.points = FloatArray(0)
            markerView?.invalidate()
        }

        val pp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT)
        pp.gravity = Gravity.BOTTOM or Gravity.START
        pp.x = 40
        pp.y = 60

        // 拖动：按住面板空白处移动；松手未移动则回放按钮点击
        var downX = 0f; var downY = 0f
        var startX = 0; var startY = 0; var moved = false
        panelLayout.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY
                    startX = pp.x; startY = pp.y; moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (!moved && Math.hypot(dx.toDouble(), dy.toDouble()) > 15) moved = true
                    if (moved) {
                        pp.x = startX + dx.toInt()
                        pp.y = startY - dy.toInt()   // BOTTOM 重力 y 反向
                        wm.updateViewLayout(panelLayout, pp)
                    }
                    moved
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        hitChild(panelLayout, e.rawX, e.rawY)
                    }
                    true
                }
                else -> false
            }
        }

        // 长按面板退出
        panelLayout.setOnLongClickListener {
            stopSelf(); true
        }

        panelParams = pp
        panel = panelLayout
        wm.addView(panelLayout, pp)
    }

    private fun hitChild(parent: LinearLayout, rawX: Float, rawY: Float) {
        for (i in 0 until parent.childCount) {
            val v = parent.getChildAt(i)
            val loc = IntArray(2)
            v.getLocationOnScreen(loc)
            if (rawX >= loc[0] && rawX <= loc[0] + v.width &&
                rawY >= loc[1] && rawY <= loc[1] + v.height) {
                v.performClick()
                return
            }
        }
    }

    private fun onRecognize() {
        val img = reader?.acquireLatestImage()
        if (img == null) {
            toast("屏幕帧未就绪，请稍后重试")
            return
        }
        val bmp = imageToBitmap(img)
        img.close()
        toast("识别中…")
        Thread {
            val result = Solver.solve(bmp)
            bmp.recycle()
            main.post {
                if (result == null) {
                    toast("识别失败：未找到棋盘或无解")
                } else {
                    val pts = FloatArray(result.points.size * 2)
                    result.points.forEachIndexed { i, rc ->
                        pts[i * 2] = result.xs[rc[1]]
                        pts[i * 2 + 1] = result.ys[rc[0]]
                    }
                    markerView?.radius = result.radius
                    markerView?.points = pts
                    markerView?.invalidate()
                    toast("已标记 ${result.points.size} 匹小马\n" + result.mapText)
                }
            }
        }.start()
    }

    private fun imageToBitmap(img: Image): Bitmap {
        val plane = img.planes[0]
        val w = img.width
        val h = img.height
        val rowPad = plane.rowStride - plane.pixelStride * w
        val bmp = if (rowPad == 0) {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        } else {
            Bitmap.createBitmap(w + rowPad / plane.pixelStride, h, Bitmap.Config.ARGB_8888)
        }
        plane.buffer.rewind()
        bmp.copyPixelsFromBuffer(plane.buffer)
        return if (rowPad == 0) bmp else Bitmap.createBitmap(bmp, 0, 0, w, h).also {
            if (it != bmp) bmp.recycle()
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    override fun onDestroy() {
        try { markerView?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { panel?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { vdisplay?.release() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
        super.onDestroy()
    }

    companion object {
        // 注意：不能用 const val —— Java 静态 final 字段不是 Kotlin 编译期常量
        private val DisplayManager_VD_FLAGS =
            android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR
    }
}
