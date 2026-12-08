package com.zy.horseoverlay

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var projectionMgr: MediaProjectionManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        projectionMgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 120, 48, 48)
        }
        val bOverlay = Button(this).apply { text = "1. 授予悬浮窗权限" }
        val bStart = Button(this).apply { text = "2. 启动悬浮窗（需授权录屏）" }
        root.addView(bOverlay)
        root.addView(bStart)
        setContentView(root)

        bOverlay.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")))
            } else {
                Toast.makeText(this, "悬浮窗权限已授予", Toast.LENGTH_SHORT).show()
            }
        }
        bStart.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "请先授予悬浮窗权限", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            // MediaProjection 每次会话都要弹系统授权框（Android 系统限制）
            startActivityForResult(projectionMgr.createScreenCaptureIntent(), 1000)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1000) {
            if (resultCode == RESULT_OK && data != null) {
                startForegroundService(
                    Intent(this, OverlayService::class.java)
                        .putExtra("code", resultCode)
                        .putExtra("data", data))
                finish()
            } else {
                Toast.makeText(this, "未授权录屏，无法截图", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
