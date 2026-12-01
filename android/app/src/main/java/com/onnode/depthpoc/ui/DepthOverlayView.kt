package com.onnode.depthpoc.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

/**
 * Renders depth visualization: near/far color map; dark gray = invalid pixels.
 */
class DepthOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    @Volatile
    private var bitmap: Bitmap? = null
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 28f
    }
    private var statusText: String = "Depth Heatmap: 대기"
    private var legendText: String = "가까움=파랑  멈=빨강  무효=어두운색"

    fun updateDepth(width: Int, height: Int, argb: IntArray?, status: String) {
        statusText = status
        if (argb == null || width <= 0 || height <= 0) {
            bitmap = null
            postInvalidate()
            return
        }
        // Reuse bitmap when size unchanged (same heatmap path; avoids per-frame alloc)
        val existing = bitmap
        val bmp = if (existing != null && existing.width == width && existing.height == height &&
            !existing.isRecycled
        ) {
            existing
        } else {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        }
        bmp.setPixels(argb, 0, width, 0, 0, width, height)
        bitmap = bmp
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = bitmap
        if (bmp != null) {
            canvas.drawBitmap(bmp, null, canvas.clipBounds, paint)
        } else {
            canvas.drawColor(0x66202428)
        }
        canvas.drawText(statusText, 24f, 48f, labelPaint)
        canvas.drawText(legendText, 24f, 84f, labelPaint)
    }
}
