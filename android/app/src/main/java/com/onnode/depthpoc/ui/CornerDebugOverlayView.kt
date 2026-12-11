package com.onnode.depthpoc.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import com.onnode.depthpoc.corner.CornerDetectionResult
import com.onnode.depthpoc.corner.CornerDetectionStatus
import com.onnode.depthpoc.corner.RgbCoordinateMapper

/**
 * PHASE 8-A — Independent 2D RGB corner verification overlay.
 *
 * Verification-only debug overlay: draws detected 2D corners (0..3), quad edges,
 * confidence, and status on top of the camera preview. Does NOT claim 3D AR wireframe
 * alignment and does NOT alter BackgroundRenderer or DepthOverlayView.
 */
class CornerDebugOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    @Volatile
    private var result: CornerDetectionResult? = null

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.CYAN
        strokeWidth = 5f
        style = Paint.Style.STROKE
    }

    private val cornerFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.YELLOW
        style = Paint.Style.FILL
    }

    private val cornerStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        strokeWidth = 2.5f
        style = Paint.Style.STROKE
    }

    private val cornerLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.YELLOW
        textSize = 30f
        setShadowLayer(3f, 1f, 1f, Color.BLACK)
    }

    private val statusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.CYAN
        textSize = 26f
        setShadowLayer(3f, 1f, 1f, Color.BLACK)
    }

    fun updateResult(detection: CornerDetectionResult?) {
        result = detection
        postInvalidate()
    }

    fun clear() {
        result = null
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val r = result ?: return
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return

        val rect = r.selectedRectangle
        val statusLine = if (r.detectionStatus == CornerDetectionStatus.DETECTED && rect != null) {
            "RGB 2D Corner: DETECTED conf=${"%.2f".format(rect.confidence)} " +
                "(${r.backendUsed}, ${"%.1f".format(r.processingTimeMs)}ms)"
        } else {
            "RGB 2D Corner: ${r.detectionStatus.name} " +
                "(${r.rejectionReason ?: "none"})"
        }
        // Place below DepthOverlayView's two top-left lines (y=48, y=84) to avoid overlap
        canvas.drawText(statusLine, 24f, 120f, statusPaint)

        if (r.detectionStatus != CornerDetectionStatus.DETECTED || rect == null || rect.corners.size != 4) {
            return
        }

        val viewPts = rect.corners.map { c ->
            RgbCoordinateMapper.imageToView(
                imgX = c.x,
                imgY = c.y,
                imgWidth = rect.imageWidth,
                imgHeight = rect.imageHeight,
                rotationDegrees = rect.rotationDegrees,
                viewWidth = w,
                viewHeight = h
            )
        }

        for (i in 0 until 4) {
            val a = viewPts[i]
            val b = viewPts[(i + 1) % 4]
            canvas.drawLine(a.first, a.second, b.first, b.second, linePaint)
        }

        val cornerNames = arrayOf("0:TL", "1:TR", "2:BR", "3:BL")
        for (i in 0 until 4) {
            val (vx, vy) = viewPts[i]
            canvas.drawCircle(vx, vy, 11f, cornerFillPaint)
            canvas.drawCircle(vx, vy, 11f, cornerStrokePaint)
            canvas.drawText(cornerNames[i], vx + 14f, vy - 10f, cornerLabelPaint)
        }
    }
}
