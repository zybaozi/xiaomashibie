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

    // 微调偏移（叠加层原点校正后的手动微调，自动保存）
    private lateinit var prefs: android.content.SharedPreferences
    private var shiftX = 0f
    private var shiftY = 0f
    private var step = 30f
    private var lastResult: Solver.Result? = null
    private var adjustRow: LinearLayout? = null
    private var offsetText: android.widget.TextView? = null
    private var settingsBtn: Button? = null
    // 双黄蛋模式：每行/每列/每种颜色各 2 只（否则各 1 只）
    private var doubleMode = false
    private var modeBtn: Button? = null
    private var recBtn: Button? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val metric = resources.displayMetrics
        dpi = metric.densityDpi
        prefs = getSharedPreferences("overlay", MODE_PRIVATE)
        shiftX = prefs.getFloat("shiftX", 0f)
        shiftY = prefs.getFloat("shiftY", 0f)
        doubleMode = prefs.getBoolean("doubleMode", false)
        step = prefs.getFloat("step", screenW / 40f)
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
            orientation = LinearLayout.VERTICAL
            setPadding(12, 12, 12, 12)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0x66222222)
                cornerRadius = 24f
            }
        }
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val bRec = Button(this).apply { text = "识别" }
        val bClear = Button(this).apply { text = "清空" }
        val bSet = Button(this).apply { text = "设置" }
        row1.addView(bRec)
        row1.addView(bClear)
        row1.addView(bSet)
        panelLayout.addView(row1)

        // 第二行：识别模式开关（单黄蛋 / 双黄蛋），常显
        val rowMode = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val bMode = Button(this).apply {
            setOnClickListener { toggleMode() }
        }
        rowMode.addView(bMode, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        panelLayout.addView(rowMode)

        // 第三行：上下左右微调 + 归零 + 收起（默认收起）
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
        }
        fun arrow(label: String, dx: Float, dy: Float): Button =
            Button(this).apply {
                text = label
                setOnClickListener { nudge(dx, dy) }
            }
        row2.addView(arrow("↑", 0f, -1f))
        row2.addView(arrow("↓", 0f, 1f))
        row2.addView(arrow("←", -1f, 0f))
        row2.addView(arrow("→", 1f, 0f))
        val txt = android.widget.TextView(this).apply {
            text = offsetLabel()
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
            minWidth = 120
        }
        offsetText = txt
        row2.addView(txt)
        row2.addView(Button(this).apply {
            text = "归零"
            setOnClickListener {
                shiftX = 0f; shiftY = 0f; saveShift(); renderResult()
                txt.text = offsetLabel()
            }
        })
        row2.addView(Button(this).apply {
            text = "收起"
            setOnClickListener {
                row2.visibility = View.GONE
                bSet.text = "设置"
            }
        })
        adjustRow = row2
        panelLayout.addView(row2)

        bRec.setOnClickListener { onRecognize() }
        bClear.setOnClickListener {
            lastResult = null
            markerView?.points = FloatArray(0)
            markerView?.invalidate()
        }
        bSet.setOnClickListener {
            if (row2.visibility == View.GONE) {
                row2.visibility = View.VISIBLE
                bSet.text = "收起"
            } else {
                row2.visibility = View.GONE
                bSet.text = "设置"
            }
        }
        settingsBtn = bSet
        recBtn = bRec
        modeBtn = bMode
        updateModeUi()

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
            if (v is android.view.ViewGroup) { hitChild(v as LinearLayout, rawX, rawY); continue }
            val loc = IntArray(2)
            v.getLocationOnScreen(loc)
            if (rawX >= loc[0] && rawX <= loc[0] + v.width &&
                rawY >= loc[1] && rawY <= loc[1] + v.height) {
                v.performClick()
                return
            }
        }
    }

    /** 切换 单黄蛋(1只/行·列·色) / 双黄蛋(2只/行·列·色) 识别模式，模式自动保存 */
    private fun toggleMode() {
        doubleMode = !doubleMode
        prefs.edit().putBoolean("doubleMode", doubleMode).apply()
        updateModeUi()
        // 换模式后旧标记已不代表当前规则，清掉避免误读
        lastResult = null
        markerView?.points = FloatArray(0)
        markerView?.invalidate()
        toast(if (doubleMode) "已切换：双黄蛋模式（每行/列/色各 2 只）"
              else "已切换：普通模式（每行/列/色各 1 只）")
    }

    private fun updateModeUi() {
        modeBtn?.apply {
            text = if (doubleMode) "双黄蛋：开（2只）" else "双黄蛋：关（1只）"
            setTextColor(if (doubleMode) 0xFFD32F2F.toInt() else 0xFF9E9E9E.toInt())
        }
        recBtn?.text = if (doubleMode) "识别·双" else "识别"
    }

    private fun onRecognize() {
        val img = reader?.acquireLatestImage()
        if (img == null) {
            toast("屏幕帧未就绪，请稍后重试")
            return
        }
        val bmp = imageToBitmap(img)
        img.close()
        val dbl = doubleMode
        toast(if (dbl) "识别中（双黄蛋）…" else "识别中…")
        Thread {
            val result = Solver.solve(bmp, dbl)
            bmp.recycle()
            main.post {
                if (result == null) {
                    toast(if (dbl) "识别失败：双黄蛋模式未找到棋盘或无解，可试试关掉双黄蛋"
                          else "识别失败：未找到棋盘或无解")
                } else {
                    lastResult = result
                    step = result.radius / 0.30f / 4f   // 步长 = 1/4 格距
                    prefs.edit().putFloat("step", step).apply()
                    renderResult()
                    val tag = if (dbl) "双黄蛋模式 " else ""
                    toast("已标记 ${result.points.size} 只（$tag${result.n}×${result.n}）\n" +
                          result.mapText)
                }
            }
        }.start()
    }

    /** 把最近一次求解结果画到叠加层：
     *  屏幕坐标 - 叠加层原点偏移（状态栏等）- 用户微调偏移 */
    private fun renderResult() {
        val mv = markerView ?: return
        val result = lastResult
        if (result == null) {
            mv.points = FloatArray(0)
            mv.invalidate()
            return
        }
        val loc = IntArray(2)
        mv.getLocationOnScreen(loc)   // 悬浮窗原点在屏幕上的位置
        val pts = FloatArray(result.points.size * 2)
        result.points.forEachIndexed { i, rc ->
            pts[i * 2] = result.xs[rc[1]] - loc[0] + shiftX
            pts[i * 2 + 1] = result.ys[rc[0]] - loc[1] + shiftY
        }
        mv.radius = result.radius
        mv.points = pts
        mv.invalidate()
    }

    private fun offsetLabel(): String =
        String.format("dx=%.0f\ndy=%.0f", shiftX, shiftY)

    private fun saveShift() {
        prefs.edit().putFloat("shiftX", shiftX)
            .putFloat("shiftY", shiftY)
            .putFloat("step", step).apply()
    }

    private fun nudge(dx: Float, dy: Float) {
        shiftX += dx * step
        shiftY += dy * step
        saveShift()
        offsetText?.text = offsetLabel()
        renderResult()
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
