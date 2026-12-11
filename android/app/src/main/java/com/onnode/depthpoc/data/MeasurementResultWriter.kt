package com.onnode.depthpoc.data

import android.content.Context
import android.os.Build
import com.google.gson.GsonBuilder
import com.onnode.depthpoc.ar.CapabilityFlag
import com.onnode.depthpoc.ar.CapabilityReport
import com.onnode.depthpoc.ar.DepthFrameStats
import com.onnode.depthpoc.fusion.RgbdFusionResult
import com.onnode.depthpoc.measure.MeasurementOutcome
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

class MeasurementResultWriter(private val context: Context) {

    private val gson = GsonBuilder().serializeNulls().setPrettyPrinting().create()

    fun build(
        stats: DepthFrameStats?,
        capability: CapabilityReport?,
        successCount: Int,
        failureCount: Int,
        depthModeEnabled: Boolean,
        scenario: String = "CAPABILITY_PROBE",
        notes: String? = null,
        measurement: MeasurementOutcome? = null,
        rgbdFusion: RgbdFusionResult? = null
    ): MeasurementResult {
        val pose = stats?.cameraPose?.let {
            CameraPoseDto(
                tx = it.tx, ty = it.ty, tz = it.tz,
                qx = it.qx, qy = it.qy, qz = it.qz, qw = it.qw,
                matrix_4x4 = it.matrix4x4.toList()
            )
        }

        val depthSupported = capability?.depthModeSupported == true
        val depthAvailable = stats?.depthAvailable == true

        val intrinsics = measurement?.intrinsics?.let {
            CameraIntrinsicsDto(
                fx = it.fx,
                fy = it.fy,
                cx = it.cx,
                cy = it.cy,
                image_width = it.imageWidth,
                image_height = it.imageHeight
            )
        }

        val ready = measurement?.status == com.onnode.depthpoc.measure.MeasurementStatus.MEASUREMENT_READY
        val dims = if (ready) measurement?.dimensions else null
        val candidate = measurement?.candidateDimensions
        val lwh = ready && dims != null
        val arcoreAvailable = capability?.flags?.contains(CapabilityFlag.ARCORE_SUPPORTED) == true

        val confMeta = ConfidenceMetadataDto(
            platform_native = buildMap {
                put("raw_depth_image_available", stats?.rawDepthTried == true)
                put("raw_depth_confidence_available", stats?.confidenceTried == true)
                put("pixel_format", stats?.pixelFormat ?: "N/A")
                put("row_stride", stats?.rowStride ?: 0)
                put("pixel_stride", stats?.pixelStride ?: 0)
                put("measurement_confidence_components", measurement?.confidence?.components)
                put("intrinsics_scaled_to_depth", measurement?.intrinsics?.scaledToDepthImage)
            },
            notes = listOfNotNull(
                "Android native confidence/raw depth flags only. Do not equate with iOS confidenceMap.",
                measurement?.confidence?.notes,
                "confidence_score is algorithm quality, not physical mm accuracy."
            ).joinToString(" ")
        )

        val errorCode = when {
            measurement != null && measurement.errorCode != "NONE" -> mapError(measurement.errorCode)
            stats?.errorCode != null -> stats.errorCode
            capability?.flags?.any { it.name.contains("UNSUPPORTED") } == true ->
                capability.flags.first { it.name.contains("UNSUPPORTED") }.name
            else -> "NONE"
        }

        return MeasurementResult(
            test_id = "android-${UUID.randomUUID()}",
            manufacturer = Build.MANUFACTURER,
            device_model = Build.MODEL,
            os_version = "Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})",
            sdk_version = "ARCore-1.47.0",
            depth_provider = if (depthSupported) "ARCORE_DEPTH" else "NONE",
            depth_mode = when {
                depthModeEnabled -> "AUTOMATIC"
                depthSupported -> "AVAILABLE_BUT_DISABLED"
                else -> "DISABLED"
            },
            depth_supported = depthSupported,
            depth_available = depthAvailable,
            depth_width = stats?.width?.takeIf { it > 0 },
            depth_height = stats?.height?.takeIf { it > 0 },
            timestamp = isoNow(),
            tracking_state = mapTracking(stats?.trackingState),
            camera_pose = pose,
            camera_intrinsics = intrinsics,
            valid_pixel_ratio = stats?.validPixelRatio,
            confidence_metadata = confMeta,
            frame_acquisition_success_count = successCount,
            frame_acquisition_failure_count = failureCount,
            processing_time_ms = measurement?.processingTimeMs ?: stats?.processingTimeMs,
            error_code = errorCode,
            test_condition = TestConditionDto(
                scenario = scenario,
                marker_attached = false,
                notes = notes ?: capability?.notes
            ),
            platform_capability_flags = mapOf(
                "flags" to (capability?.flags?.map { it.name } ?: emptyList()),
                "arcore_availability" to (capability?.arCoreAvailability ?: "UNKNOWN"),
                "depth_mode_supported" to (capability?.depthModeSupported ?: false)
            ),
            lwh_computed = lwh,
            algorithm_version = measurement?.algorithmVersion,
            measurement_status = measurement?.status?.name,
            box_detected = measurement?.boxDetected,
            frame_count = measurement?.frameCount,
            valid_frame_count = measurement?.validFrameCount,
            point_cloud_count = measurement?.pointCloudCount,
            plane_count = measurement?.planeCount,
            box_orientation = (dims ?: candidate)?.orientationNote,
            width_mm = dims?.widthMm,
            length_mm = dims?.lengthMm,
            height_mm = dims?.heightMm,
            cbm = dims?.cbm,
            candidate_width_mm = if (!lwh) candidate?.widthMm?.takeIf { it > 0f } else null,
            candidate_length_mm = if (!lwh) candidate?.lengthMm?.takeIf { it > 0f } else null,
            candidate_height_mm = if (!lwh) candidate?.heightMm?.takeIf { it > 0f } else null,
            failure_reason = measurement?.failureReason,
            timestamp_mismatch_count = measurement?.timestampMismatchCount,
            timestamp_unverifiable_count = measurement?.timestampUnverifiableCount,
            measurement_session_id = measurement?.sessionId,
            measurement_session_phase = measurement?.sessionPhase?.name,
            confidence_score = measurement?.confidence?.score,
            depth_valid_ratio = measurement?.depthValidRatio,
            plane_detection_results = measurement?.planeSummaries,
            multi_frame_alignment_status = measurement?.alignmentStatus,
            dimension_variance = measurement?.dimensionVariance,
            arcore_available = arcoreAvailable,
            assumed_cuboid = measurement?.assumedCuboid,
            rgbd_fusion_metadata = rgbdFusion?.toMetadataMap()
        )
    }

    fun writeToAppFiles(result: MeasurementResult): File {
        val dir = File(context.getExternalFilesDir(null), "test-results")
        if (!dir.exists()) dir.mkdirs()
        val file = File(dir, "${result.test_id}.json")
        file.writeText(gson.toJson(result))
        return file
    }

    private fun mapTracking(raw: String?): String {
        return when (raw) {
            "TRACKING" -> "TRACKING"
            "PAUSED" -> "PAUSED"
            "STOPPED" -> "TRACKING_LOST"
            null -> "UNKNOWN"
            else -> raw
        }
    }

    /** Map engine statuses into existing contract error_code enum. */
    private fun mapError(code: String): String {
        return when (code) {
            "TRACKING_LOST" -> "TRACKING_LOST"
            "DEPTH_DATA_UNAVAILABLE", "INSUFFICIENT_DEPTH" -> "DEPTH_DATA_UNAVAILABLE"
            "SESSION_ERROR", "INTRINSICS_UNAVAILABLE" -> "SESSION_ERROR"
            else -> "UNKNOWN"
        }
    }

    private fun isoNow(): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date())
    }
}
