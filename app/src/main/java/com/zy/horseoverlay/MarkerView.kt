package com.zy.horseoverlay

import android.view.View

/** 全屏透明叠加层：不可触摸，只负责把小马标记画在屏幕坐标上 */
class MarkerView(context: android.content.Context) : View(context) {

    private val fill = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xD9E03C28.toInt()   // 半透明红
    }
    private val edge = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.WHITE
        style = android.graphics.Paint.Style.STROKE
    }

    var points: FloatArray = FloatArray(0)   // [x0,y0,x1,y1,...] 屏幕像素坐标
    var radius = 40f

    override fun onDraw(canvas: android.graphics.Canvas) {
        edge.strokeWidth = radius / 5f
        var i = 0
        while (i < points.size) {
            val x = points[i]; val y = points[i + 1]
            canvas.drawCircle(x, y, radius, fill)
            canvas.drawCircle(x, y, radius, edge)
            i += 2
        }
    }
}
