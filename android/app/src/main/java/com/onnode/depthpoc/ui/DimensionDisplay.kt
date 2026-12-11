package com.onnode.depthpoc.ui

import com.onnode.depthpoc.measure.MeasurementOutcome
import com.onnode.depthpoc.measure.MeasurementStatus
import java.util.Locale
import kotlin.math.round

/**
 * READY-only dimension presentation helpers.
 *
 * Display conversion: cm = mm / 10, shown with **1 decimal place**
 * (round half-up via [round] on cm×10).
 * CBM uses engine [com.onnode.depthpoc.measure.BoxDimensions.cbm] — no UI recalculation.
 */
object DimensionDisplay {

    fun mmToCm(mm: Float): Float = mm / 10f

    /** One decimal place for UI (e.g. 401 mm → 40.1 cm). */
    fun formatCm(mm: Float): String {
        val cm = mmToCm(mm)
        val rounded = round(cm * 10f) / 10f
        return String.format(Locale.US, "%.1f", rounded)
    }

    fun formatCbm(cbm: Double): String =
        String.format(Locale.US, "%.4f", cbm)

    /**
     * Returns user-facing dimension lines only when READY + dims + current session.
     * Otherwise null (caller shows guidance, not numbers).
     */
    fun readyDisplayOrNull(
        outcome: MeasurementOutcome?,
        currentSessionId: Long,
        sessionValid: Boolean
    ): ReadyLines? {
        if (outcome == null) return null
        if (!sessionValid) return null
        if (outcome.sessionId != currentSessionId) return null
        if (outcome.alignmentStatus == "STALE_SESSION") return null
        if (outcome.status != MeasurementStatus.MEASUREMENT_READY) return null
        val d = outcome.dimensions ?: return null
        if (d.widthMm <= 0f || d.lengthMm <= 0f || d.heightMm <= 0f || d.cbm <= 0.0) return null
        return ReadyLines(
            widthCm = formatCm(d.widthMm),
            lengthCm = formatCm(d.lengthMm),
            heightCm = formatCm(d.heightMm),
            cbm = formatCbm(d.cbm),
            widthMm = d.widthMm,
            lengthMm = d.lengthMm,
            heightMm = d.heightMm,
            cbmRaw = d.cbm
        )
    }

    data class ReadyLines(
        val widthCm: String,
        val lengthCm: String,
        val heightCm: String,
        val cbm: String,
        val widthMm: Float,
        val lengthMm: Float,
        val heightMm: Float,
        val cbmRaw: Double
    ) {
        fun userSummary(): String =
            "가로 ${widthCm} cm · 세로 ${lengthCm} cm · 높이 ${heightCm} cm\nCBM ${cbm} m³"
    }
}
