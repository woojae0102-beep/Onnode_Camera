package com.onnode.depthpoc.devicevalidation

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.max
import kotlin.math.min

/**
 * PHASE 8-D.1 — Strict validator & axis normalizer for user-entered physical box ground truth.
 *
 * Rules:
 * - Only accepts explicit user-entered measurements (NEVER fabricates or estimates defaults).
 * - W, L, H must be strictly positive finite numbers in millimeters.
 * - Normalizes horizontal edges so widthMm <= lengthMm; heightMm remains the World +Y vertical axis.
 * - measurementMethod is required; measurementRepeatCount must be >= 1.
 */
object GroundTruthValidator {

    data class ValidationResult(
        val ok: Boolean,
        val record: GroundTruthBoxRecord?,
        val errors: List<String>
    )

    fun validateAndNormalize(
        boxId: String,
        boxType: String,
        widthMmRaw: String,
        lengthMmRaw: String,
        heightMmRaw: String,
        measurementMethod: String,
        repeatCountRaw: String,
        notes: String? = null,
        measuredAtIso: String = nowUtcIso()
    ): ValidationResult {
        val errors = ArrayList<String>()

        val idTrim = boxId.trim()
        if (idTrim.isEmpty()) errors.add("Box ID is required")

        val typeTrim = boxType.trim()
        if (typeTrim.isEmpty()) errors.add("Box Type is required")

        val wVal = widthMmRaw.trim().toFloatOrNull()
        if (wVal == null || !wVal.isFinite() || wVal <= 0f) {
            errors.add("Width (mm) must be a positive finite number")
        }

        val lVal = lengthMmRaw.trim().toFloatOrNull()
        if (lVal == null || !lVal.isFinite() || lVal <= 0f) {
            errors.add("Length (mm) must be a positive finite number")
        }

        val hVal = heightMmRaw.trim().toFloatOrNull()
        if (hVal == null || !hVal.isFinite() || hVal <= 0f) {
            errors.add("Height (mm) must be a positive finite number")
        }

        val methodTrim = measurementMethod.trim()
        if (methodTrim.isEmpty()) {
            errors.add("Measurement Method is required (e.g. TAPE_MEASURE)")
        }

        val repeatVal = repeatCountRaw.trim().toIntOrNull()
        if (repeatVal == null || repeatVal < 1) {
            errors.add("Repeat Count must be an integer >= 1")
        }

        if (errors.isNotEmpty()) {
            return ValidationResult(ok = false, record = null, errors = errors)
        }

        val normW = min(wVal!!, lVal!!)
        val normL = max(wVal, lVal)
        val normH = hVal!!

        val rec = GroundTruthBoxRecord(
            boxId = idTrim,
            boxType = typeTrim,
            widthMm = normW,
            lengthMm = normL,
            heightMm = normH,
            measurementMethod = methodTrim,
            measuredAt = measuredAtIso.ifBlank { nowUtcIso() },
            measurementRepeatCount = repeatVal!!,
            notes = notes?.trim()?.takeIf { it.isNotEmpty() },
            axisConvention = "H = world +Y vertical axis; W <= L among horizontal base edges (mm)"
        )
        return ValidationResult(ok = true, record = rec, errors = emptyList())
    }

    fun nowUtcIso(nowMs: Long = System.currentTimeMillis()): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date(nowMs))
    }
}
