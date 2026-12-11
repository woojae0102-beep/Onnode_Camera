package com.onnode.depthpoc.fusion

import com.onnode.depthpoc.corner.CornerDetectionResult
import com.onnode.depthpoc.corner.CornerDetectionStatus
import com.onnode.depthpoc.measure.MeasurementOutcome
import com.onnode.depthpoc.measure.MeasurementStatus
import com.onnode.depthpoc.measure.Point3f

/**
 * PHASE 8-B / 8-B.1 — Independent RGB-D Fusion Adapter with verified fallback execution
 * to the existing Depth measurement pipeline.
 *
 * Guarantees:
 * - Never modifies or weakens [com.onnode.depthpoc.measure.MeasurementEngine] READY gates.
 * - Whenever any RGB-D prerequisite fails (OpenCV init, RGB corner detection, session/frame sync,
 *   coordinate mapping, depth sampling, 3D geometry, confidence), RGB-D fusion aborts cleanly
 *   and invokes [depthFallbackProvider] (or uses [depthEngineOutcome]) to preserve the existing
 *   Depth result intact.
 * - Enforces active-session consistency on BOTH RGB-D inputs and Depth fallback outcomes so
 *   stale post-Reset or cross-session results are NEVER surfaced as READY.
 */
object RgbdMeasurementAdapter {

    fun fuseWithFallback(
        packet: RgbDepthFramePacket?,
        rgbDetection: CornerDetectionResult?,
        depthEngineOutcome: MeasurementOutcome? = null,
        openCvReady: Boolean = true,
        overrideWorldPoints: List<Point3f>? = null,
        activeSessionId: Long? = null,
        lastAcceptedFrameSequence: Long = 0L,
        latestFrameTimestampNs: Long = 0L,
        depthFallbackProvider: (() -> MeasurementOutcome?)? = null,
        mappingVerificationState: MappingVerificationState = MappingVerificationState.DEVICE_UNVERIFIED,
        requireDeviceVerifiedMapping: Boolean = false,
        accumulatedFrameCount: Int = 1,
        requireTopPlaneForTwoPlanes: Boolean = false
    ): RgbdFusionResult {
        val t0 = System.nanoTime()
        val rgbStatus = rgbDetection?.detectionStatus ?: CornerDetectionStatus.IMAGE_UNAVAILABLE

        fun fallback(
            syncStatus: SynchronizationStatus,
            mappingStatus: CoordinateMappingStatus,
            samplingStatus: DepthSamplingStatus,
            geomStatus: GeometryEstimationStatus,
            mappingComparison: CoordinateMappingComparison? = null,
            surfaceType: SurfaceObservationType = SurfaceObservationType.NONE,
            validPx: Int = 0,
            invalidPx: Int = 0,
            outlierRatio: Float = 0f,
            medianMm: Float? = null,
            stdMm: Float? = null,
            depthSpanMm: Float? = null,
            outerRingCount: Int = 0,
            bgBleedRatio: Float = 0f,
            depthFrameSkewNs: Long = -1L,
            planeCount: Int = 0,
            topPlane: Boolean = false,
            reason: String
        ): RgbdFusionResult {
            // Explicitly invoke fallback provider when supplied (proves real fallback execution path)
            val fallbackInvoked = depthFallbackProvider != null
            val rawDepthOutcome = if (depthFallbackProvider != null) {
                try {
                    depthFallbackProvider.invoke()
                } catch (_: Throwable) {
                    null
                }
            } else {
                depthEngineOutcome
            }

            // Session-guard the fallback Depth outcome so stale/reset outcomes cannot leak through
            val depthSessionValid = rawDepthOutcome != null &&
                rawDepthOutcome.alignmentStatus != "STALE_SESSION" &&
                (activeSessionId == null || rawDepthOutcome.sessionId == activeSessionId)
            val validDepthOutcome = if (depthSessionValid) rawDepthOutcome else null

            val elapsedMs = (System.nanoTime() - t0) / 1e6
            val depthReady = validDepthOutcome?.status == MeasurementStatus.MEASUREMENT_READY &&
                validDepthOutcome.dimensions != null
            val finalDims = if (depthReady) validDepthOutcome?.dimensions else null
            val depthConf = validDepthOutcome?.confidence?.score ?: 0f

            val diag = RgbdDiagnostics(
                sessionId = activeSessionId ?: packet?.sessionId ?: (rgbDetection?.sessionId ?: 0L),
                rgbFrameId = packet?.rgbFrameId ?: 0L,
                depthFrameId = packet?.depthFrameId ?: 0L,
                rgbFrameTimestamp = packet?.rgbImageTimestampNs ?: (rgbDetection?.imageTimestampNs ?: 0L),
                depthFrameTimestamp = packet?.depthImageTimestampNs ?: 0L,
                frameTimestamp = packet?.frameTimestampNs ?: (rgbDetection?.sourceFrameTimestamp ?: 0L),
                timestampDifferenceNs = if (packet != null && packet.rgbImageTimestampNs > 0L && packet.depthImageTimestampNs > 0L) {
                    kotlin.math.abs(packet.rgbImageTimestampNs - packet.depthImageTimestampNs)
                } else {
                    -1L
                },
                depthFrameSkewNs = depthFrameSkewNs,
                frameSequence = packet?.frameSequence ?: 0L,
                rgbResolution = if (packet != null) "${packet.rgbWidth}x${packet.rgbHeight}" else "N/A",
                depthResolution = if (packet != null) "${packet.depthWidth}x${packet.depthHeight}" else "N/A",
                cameraIntrinsics = packet?.depthIntrinsics,
                mappingStatus = mappingStatus,
                mappingComparison = mappingComparison,
                validDepthPixelCount = validPx,
                invalidDepthPixelCount = invalidPx,
                outlierRatio = outlierRatio,
                medianDepthMm = medianMm,
                depthStdDevMm = stdMm,
                depthSpanMm = depthSpanMm,
                outerRingSampleCount = outerRingCount,
                backgroundBleedRatio = bgBleedRatio,
                geometryStatus = geomStatus,
                surfaceObservationType = surfaceType,
                fusionProcessingTimeMs = elapsedMs,
                confidence = depthConf,
                failureReason = reason
            )
            return RgbdFusionResult(
                measurementMethod = if (validDepthOutcome != null) MeasurementMethod.DEPTH_FALLBACK else MeasurementMethod.DEPTH_ONLY,
                rgbDetectionStatus = rgbStatus,
                depthSamplingStatus = samplingStatus,
                synchronizationStatus = syncStatus,
                geometryStatus = geomStatus,
                confidence = depthConf,
                validPointCount = validDepthOutcome?.pointCloudCount ?: validPx,
                outlierRatio = outlierRatio,
                estimatedDimensions = finalDims,
                ready = depthReady,
                lwhComputed = depthReady && finalDims != null,
                planeCount = validDepthOutcome?.planeCount ?: planeCount,
                topPlaneDetected = topPlane,
                depthFallbackUsed = true,
                depthFallbackInvoked = fallbackInvoked || validDepthOutcome != null,
                failureReason = reason,
                diagnostics = diag
            )
        }

        // 1. OpenCV runtime readiness check
        if (!openCvReady) {
            return fallback(
                SynchronizationStatus.NOT_SYNCHRONIZED,
                CoordinateMappingStatus.INVALID_CORNERS,
                DepthSamplingStatus.DEPTH_UNAVAILABLE,
                GeometryEstimationStatus.INSUFFICIENT_GEOMETRY,
                reason = "fallback: OpenCV runtime unavailable"
            )
        }

        // 2. RGB detection session guard (reject post-Reset stale worker result early)
        if (activeSessionId != null && rgbDetection != null && rgbDetection.sessionId != activeSessionId) {
            return fallback(
                SynchronizationStatus.SESSION_MISMATCH,
                CoordinateMappingStatus.INVALID_CORNERS,
                DepthSamplingStatus.DEPTH_UNAVAILABLE,
                GeometryEstimationStatus.INSUFFICIENT_GEOMETRY,
                reason = "fallback: stale RGB detection session=${rgbDetection.sessionId} active=$activeSessionId"
            )
        }

        // 3. RGB corner detection check
        val rect = rgbDetection?.selectedRectangle
        if (rgbDetection == null ||
            rgbDetection.detectionStatus != CornerDetectionStatus.DETECTED ||
            rect == null ||
            rect.corners.size != 4
        ) {
            return fallback(
                SynchronizationStatus.NOT_SYNCHRONIZED,
                CoordinateMappingStatus.INVALID_CORNERS,
                DepthSamplingStatus.DEPTH_UNAVAILABLE,
                GeometryEstimationStatus.INSUFFICIENT_GEOMETRY,
                reason = "fallback: RGB corner detection failed (${rgbDetection?.rejectionReason ?: rgbStatus.name})"
            )
        }

        // 4. Packet existence
        if (packet == null) {
            return fallback(
                SynchronizationStatus.NOT_SYNCHRONIZED,
                CoordinateMappingStatus.INVALID_CORNERS,
                DepthSamplingStatus.DEPTH_UNAVAILABLE,
                GeometryEstimationStatus.INSUFFICIENT_GEOMETRY,
                reason = "fallback: RGB-D frame packet missing"
            )
        }

        // 5. Frame synchronization check (session, monotonic seq, same frameId, skew, age)
        val sync = RgbdFrameSynchronizer.verify(
            packet = packet,
            activeSessionId = activeSessionId,
            lastAcceptedFrameSequence = lastAcceptedFrameSequence,
            latestFrameTimestampNs = latestFrameTimestampNs
        )
        if (!sync.synchronized) {
            return fallback(
                sync.status,
                CoordinateMappingStatus.INVALID_CORNERS,
                DepthSamplingStatus.DEPTH_UNAVAILABLE,
                GeometryEstimationStatus.INSUFFICIENT_GEOMETRY,
                depthFrameSkewNs = sync.depthFrameDiffNs,
                reason = "fallback: sync failed (${sync.reason})"
            )
        }

        // 6. Coordinate mapping check (with dual-path comparison diagnostics)
        val mapRes = RgbdCoordinateMapper.mapRgbCornersToDepth(
            rgbCorners = rect.corners,
            packet = packet,
            verificationState = mappingVerificationState,
            requireDeviceVerification = requireDeviceVerifiedMapping
        )
        if (!mapRes.ok) {
            return fallback(
                sync.status,
                mapRes.status,
                DepthSamplingStatus.INVALID_REGION,
                GeometryEstimationStatus.INSUFFICIENT_GEOMETRY,
                mappingComparison = mapRes.comparison,
                depthFrameSkewNs = sync.depthFrameDiffNs,
                reason = "fallback: coordinate mapping failed (${mapRes.reason})"
            )
        }

        // 7. RGB box region depth sampling
        val sampleRes = RgbdDepthSampler.sampleBoxRegion(
            depthCorners = mapRes.depthCorners,
            depthMmRowMajor = packet.depthMmRowMajor,
            depthWidth = packet.depthWidth,
            depthHeight = packet.depthHeight
        )
        if (!sampleRes.ok) {
            val mappedGeomStatus = when (sampleRes.status) {
                DepthSamplingStatus.INVALID_DEPTH,
                DepthSamplingStatus.DEPTH_UNAVAILABLE -> GeometryEstimationStatus.INVALID_DEPTH
                DepthSamplingStatus.BACKGROUND_CONTAMINATED -> GeometryEstimationStatus.BACKGROUND_CONTAMINATED
                else -> GeometryEstimationStatus.INSUFFICIENT_GEOMETRY
            }
            return fallback(
                sync.status,
                mapRes.status,
                sampleRes.status,
                mappedGeomStatus,
                mappingComparison = mapRes.comparison,
                validPx = sampleRes.validPixelCount,
                invalidPx = sampleRes.invalidPixelCount,
                outlierRatio = sampleRes.outlierRatio,
                medianMm = sampleRes.medianDepthMm,
                stdMm = sampleRes.depthStdDevMm,
                depthSpanMm = sampleRes.depthSpanMm,
                outerRingCount = sampleRes.outerRingSampleCount,
                bgBleedRatio = sampleRes.backgroundBleedRatio,
                depthFrameSkewNs = sync.depthFrameDiffNs,
                reason = "fallback: depth sampling failed (${sampleRes.reason})"
            )
        }

        // 8. 3D geometry estimation
        val validRatio = sampleRes.validRatio
        val kDepth = packet.depthIntrinsics
        val geomRes = if (overrideWorldPoints != null) {
            RgbdGeometryEstimator.estimateFromWorldPoints(
                worldPoints = overrideWorldPoints,
                validDepthRatio = validRatio,
                accumulatedFrameCount = accumulatedFrameCount,
                requireTopPlaneForTwoPlanes = requireTopPlaneForTwoPlanes
            )
        } else if (kDepth != null) {
            RgbdGeometryEstimator.estimate(
                pixels = sampleRes.inlierPixels,
                depthIntrinsics = kDepth,
                cameraToWorldMatrix4x4 = packet.cameraToWorldMatrix4x4,
                validDepthRatio = validRatio,
                frameId = packet.depthFrameId,
                depthWidth = packet.depthWidth,
                depthHeight = packet.depthHeight,
                accumulatedFrameCount = accumulatedFrameCount,
                requireTopPlaneForTwoPlanes = requireTopPlaneForTwoPlanes
            )
        } else {
            RgbdGeometryEstimator.GeometryResult(
                false, GeometryEstimationStatus.INVALID_DEPTH,
                null, 0f, 0, 0, false, SurfaceObservationType.NONE, 0f,
                "depth intrinsics missing"
            )
        }

        if (!geomRes.ok || geomRes.dimensions == null) {
            return fallback(
                sync.status,
                mapRes.status,
                sampleRes.status,
                geomRes.status,
                mappingComparison = mapRes.comparison,
                surfaceType = geomRes.surfaceObservationType,
                validPx = sampleRes.validPixelCount,
                invalidPx = sampleRes.invalidPixelCount,
                outlierRatio = sampleRes.outlierRatio,
                medianMm = sampleRes.medianDepthMm,
                stdMm = sampleRes.depthStdDevMm,
                depthSpanMm = sampleRes.depthSpanMm,
                outerRingCount = sampleRes.outerRingSampleCount,
                bgBleedRatio = sampleRes.backgroundBleedRatio,
                depthFrameSkewNs = sync.depthFrameDiffNs,
                planeCount = geomRes.planeCount,
                topPlane = geomRes.topPlaneDetected,
                reason = "fallback: geometry failed (${geomRes.reason})"
            )
        }

        // All gates passed — RGB-D FUSED READY
        val elapsedMs = (System.nanoTime() - t0) / 1e6
        val diag = RgbdDiagnostics(
            sessionId = packet.sessionId,
            rgbFrameId = packet.rgbFrameId,
            depthFrameId = packet.depthFrameId,
            rgbFrameTimestamp = packet.rgbImageTimestampNs,
            depthFrameTimestamp = packet.depthImageTimestampNs,
            frameTimestamp = packet.frameTimestampNs,
            timestampDifferenceNs = sync.rgbDepthDiffNs,
            depthFrameSkewNs = sync.depthFrameDiffNs,
            frameSequence = packet.frameSequence,
            rgbResolution = "${packet.rgbWidth}x${packet.rgbHeight}",
            depthResolution = "${packet.depthWidth}x${packet.depthHeight}",
            cameraIntrinsics = packet.depthIntrinsics,
            mappingStatus = mapRes.status,
            mappingComparison = mapRes.comparison,
            validDepthPixelCount = sampleRes.validPixelCount,
            invalidDepthPixelCount = sampleRes.invalidPixelCount,
            outlierRatio = sampleRes.outlierRatio,
            medianDepthMm = sampleRes.medianDepthMm,
            depthStdDevMm = sampleRes.depthStdDevMm,
            depthSpanMm = sampleRes.depthSpanMm,
            outerRingSampleCount = sampleRes.outerRingSampleCount,
            backgroundBleedRatio = sampleRes.backgroundBleedRatio,
            geometryStatus = geomRes.status,
            surfaceObservationType = geomRes.surfaceObservationType,
            fusionProcessingTimeMs = elapsedMs,
            confidence = geomRes.confidence,
            failureReason = null
        )
        return RgbdFusionResult(
            measurementMethod = MeasurementMethod.RGBD_FUSED,
            rgbDetectionStatus = rgbStatus,
            depthSamplingStatus = sampleRes.status,
            synchronizationStatus = sync.status,
            geometryStatus = geomRes.status,
            confidence = geomRes.confidence,
            validPointCount = geomRes.validPointCount,
            outlierRatio = sampleRes.outlierRatio,
            estimatedDimensions = geomRes.dimensions,
            ready = true,
            lwhComputed = true,
            planeCount = geomRes.planeCount,
            topPlaneDetected = geomRes.topPlaneDetected,
            depthFallbackUsed = false,
            depthFallbackInvoked = false,
            failureReason = null,
            diagnostics = diag
        )
    }
}
