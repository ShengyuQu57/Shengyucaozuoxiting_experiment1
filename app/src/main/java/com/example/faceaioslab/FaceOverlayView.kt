package com.example.faceaioslab

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/** 叠加在 PreviewView 之上，专门用来画人脸框 + 文字 */
class FaceOverlayView(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    private val boxPaint = Paint().apply {
        color = Color.GREEN
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }
    private val textPaint = Paint().apply {
        color = Color.GREEN
        textSize = 40f
    }
    private var faces: List<RectF> = emptyList()
    private var label: String = ""

    fun updateFaces(newFaces: List<RectF>, newLabel: String) {
        faces = newFaces
        label = newLabel
        invalidate()   // 触发重绘
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        for (r in faces) {
            canvas.drawRect(r, boxPaint)
        }
        if (label.isNotEmpty()) {
            canvas.drawText(label, 20f, height - 60f, textPaint)
        }
    }
}
