package com.onnode.depthpoc.ui

import com.onnode.depthpoc.measure.BoxDimensionCalculator
import com.onnode.depthpoc.measure.BoxDimensions
import com.onnode.depthpoc.measure.ConfidenceBreakdown
import com.onnode.depthpoc.measure.MeasurementEngine
import com.onnode.depthpoc.measure.MeasurementOutcome
import com.onnode.depthpoc.measure.MeasurementSessionPhase
import com.onnode.depthpoc.measure.MeasurementStatus
import com.onnode.depthpoc.measure.MeasurementConfig
import com.onnode.depthpoc.measure.MeasurementMathTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class UserMeasurementUiTest {

    private fun readyOutcome(
        sessionId: Long,
        w: Float = 400f,
        l: Float = 300f,
        h: Float = 250f
    ): MeasurementOutcome {
        val cbm = BoxDimensionCalculator.cbmFromMm(w, l, h)
        return MeasurementOutcome(
            status = MeasurementStatus.MEASUREMENT_READY,
            dimensions = BoxDimensions(
                widthMm = w, lengthMm = l, heightMm = h, cbm = cbm,
                heightAxisResolved = true, orientationNote = "test",
                extentsM = floatArrayOf(w / 1000f, l / 1000f, h / 1000f)
            ),
            candidateDimensions = null,
            confidence = ConfidenceBreakdown(0.9f, emptyMap(), "test"),
            frameCount = 5,
            validFrameCount = 5,
            pointCloudCount = 500,
            boxPointCount = 200,
            planeCount = 3,
            boxDetected = true,
            intrinsics = null,
            depthValidRatio = 0.8f,
            dimensionVariance = 0.01f,
            planeSummaries = emptyList(),
            alignmentStatus = "ACCUMULATED_WORLD",
            processingTimeMs = 12.0,
            errorCode = "NONE",
            failureReason = null,
            sessionId = sessionId,
            sessionPhase = MeasurementSessionPhase.READY
        )
    }

    @Test
    fun readyOnly_showsDims_whenSessionMatches() {
        val o = readyOutcome(7L)
        val lines = DimensionDisplay.readyDisplayOrNull(o, 7L, sessionValid = true)
        assertNotNull(lines)
        assertEquals("40.0", lines!!.widthCm)
        assertEquals("30.0", lines.lengthCm)
        assertEquals("25.0", lines.heightCm)
        assertEquals(DimensionDisplay.formatCbm(o.dimensions!!.cbm), lines.cbm)
    }

    @Test
    fun nonReady_hidesDims() {
        val o = readyOutcome(1L).copy(
            status = MeasurementStatus.ACCUMULATING,
            dimensions = null
        )
        assertNull(DimensionDisplay.readyDisplayOrNull(o, 1L, true))
    }

    @Test
    fun previousSession_ready_notShown() {
        val o = readyOutcome(1L)
        assertNull(DimensionDisplay.readyDisplayOrNull(o, currentSessionId = 2L, sessionValid = true))
    }

    @Test
    fun staleAlignment_hidesDims() {
        val o = readyOutcome(1L).copy(alignmentStatus = "STALE_SESSION")
        assertNull(DimensionDisplay.readyDisplayOrNull(o, 1L, true))
    }

    @Test
    fun sessionInvalid_hidesDims() {
        val o = readyOutcome(1L)
        assertNull(DimensionDisplay.readyDisplayOrNull(o, 1L, sessionValid = false))
    }

    @Test
    fun cmConversion_oneDecimal() {
        assertEquals("40.1", DimensionDisplay.formatCm(401f))
        assertEquals("12.3", DimensionDisplay.formatCm(123f))
        assertEquals(40.1f, DimensionDisplay.mmToCm(401f), 1e-4f)
    }

    @Test
    fun cbmDisplay_matchesEngineCalculator() {
        val w = 400f; val l = 300f; val h = 250f
        val cbm = BoxDimensionCalculator.cbmFromMm(w, l, h)
        val o = readyOutcome(3L, w, l, h)
        assertEquals(cbm, o.dimensions!!.cbm, 1e-12)
        val lines = DimensionDisplay.readyDisplayOrNull(o, 3L, true)!!
        assertEquals(DimensionDisplay.formatCbm(cbm), lines.cbm)
        assertEquals(cbm, lines.cbmRaw, 1e-12)
    }

    @Test
    fun userStatus_mapsReadyAndLost() {
        assertEquals(
            "측정이 완료되었습니다",
            UserStatusMapper.forMeasurementStatus(MeasurementStatus.MEASUREMENT_READY)
        )
        assertEquals(
            "카메라를 천천히 움직여 다시 인식해주세요",
            UserStatusMapper.forMeasurementStatus(MeasurementStatus.TRACKING_LOST)
        )
        assertEquals(
            "측정할 박스 하나만 화면에 담아주세요",
            UserStatusMapper.forMeasurementStatus(MeasurementStatus.TARGET_AMBIGUOUS)
        )
    }

    @Test
    fun reset_clearsCloudAndBlocksPriorReadyPersist() {
        val prevMin = MeasurementConfig.minFramesForMeasurement
        val prevConf = MeasurementConfig.minConfidenceForReady
        MeasurementConfig.minFramesForMeasurement = 3
        MeasurementConfig.minConfidenceForReady = 0.05f
        try {
            val engine = MeasurementEngine()
            val pts = MeasurementMathTest.synthesizeBoxPoints(
                0.4f, 0.3f, 0.25f, 0f, 0f, Random(77), assignUv = true
            )
            repeat(5) { engine.ingestWorldForTest(pts) }
            val first = engine.measure()
            val sid = first.sessionId
            engine.startNewSession()
            engine.startNewSession() // consecutive reset
            assertTrue(engine.sessionId != sid)
            assertEquals(0, engine.acceptedFrames())
            assertNull(engine.lastReadyOutcome)
            assertFalse(engine.canPersistFinalDimensions(first))
            assertNull(
                DimensionDisplay.readyDisplayOrNull(
                    first, engine.currentSessionId(), engine.sessionValid
                )
            )
        } finally {
            MeasurementConfig.minFramesForMeasurement = prevMin
            MeasurementConfig.minConfidenceForReady = prevConf
        }
    }

    @Test
    fun trackingLost_blocksPersistOfPriorReady() {
        val prevMin = MeasurementConfig.minFramesForMeasurement
        val prevConf = MeasurementConfig.minConfidenceForReady
        MeasurementConfig.minFramesForMeasurement = 3
        MeasurementConfig.minConfidenceForReady = 0.05f
        try {
            val engine = MeasurementEngine()
            val pts = MeasurementMathTest.synthesizeBoxPoints(
                0.4f, 0.3f, 0.25f, 0f, 0f, Random(78), assignUv = true
            )
            repeat(5) { engine.ingestWorldForTest(pts) }
            val ready = engine.measure()
            engine.onTrackingInvalid("PAUSED")
            assertFalse(engine.sessionValid)
            assertFalse(engine.canPersistFinalDimensions(ready))
            assertNull(
                DimensionDisplay.readyDisplayOrNull(
                    ready, engine.currentSessionId(), engine.sessionValid
                )
            )
        } finally {
            MeasurementConfig.minFramesForMeasurement = prevMin
            MeasurementConfig.minConfidenceForReady = prevConf
        }
    }

    @Test
    fun saveGate_requiresReadySessionMatch() {
        val engine = MeasurementEngine()
        engine.startNewSession()
        val foreign = readyOutcome(engine.sessionId + 99)
        assertFalse(engine.canPersistFinalDimensions(foreign))
        val notReady = readyOutcome(engine.sessionId).copy(
            status = MeasurementStatus.LOW_CONFIDENCE,
            dimensions = null
        )
        assertFalse(engine.canPersistFinalDimensions(notReady))
    }

    @Test
    fun userGuide_trackingPaused_overridesAccumulating() {
        val msg = UserStatusMapper.userGuide(
            trackingState = "PAUSED",
            depthAvailable = true,
            engineStatus = MeasurementStatus.ACCUMULATING,
            live = null,
            liveIsCurrentSession = false,
            capabilityBlocker = null
        )
        assertEquals("카메라를 천천히 움직여 다시 인식해주세요", msg)
    }
}
