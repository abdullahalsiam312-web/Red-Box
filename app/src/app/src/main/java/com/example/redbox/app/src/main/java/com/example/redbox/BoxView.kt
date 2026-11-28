package com.example.redbox

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

class BoxView(context: Context) : View(context) {
    private val paint = Paint().apply {
        color = Color.RED
        style = Paint.Style.STROKE
        strokeWidth = 6f
        isAntiAlias = true
    }
    private var boxes: List<RectF> = emptyList()
    private var iw = 1
    private var ih = 1

    fun setBoxes(b: List<RectF>, w: Int, h: Int) {
        boxes = b; iw = w; ih = h
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val sx = width.toFloat() / iw
        val sy = height.toFloat() / ih
        for (b in boxes) canvas.drawRect(b.left * sx, b.top * sy, b.right * sx, b.bottom * sy, paint)
    }
}
