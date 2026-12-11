package com.onnode.depthpoc.devicevalidation

import com.onnode.depthpoc.fusion.ArCoreTransformSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * PHASE 8-D.1.2 — 10 Deterministic Race Condition & Finalization Barrier Tests (T01–T10).
 *
 * Uses explicit thread synchronization (`CountDownLatch`, `Semaphore`) to deterministically
 * reproduce concurrent Stop / Queue Drain / Finalization / Reset / Session Overlap / Export races.
 */
class FinalizationBarrierRaceAuditTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun makeFullYuvRgb(w: Int = 16, h: Int = 12, seed: Int = 1): RawRgbPlaneData {
        val yBuf = ByteBuffer.allocate(h * 20 + 8).apply {
            position(4)
            limit(4 + (h - 1) * 20 + w)
            for (i in position() until limit()) put(i, ((i * 7 + seed * 13) and 0xFF).toByte())
        }
        val cw = (w + 1) / 2
        val ch = (h + 1) / 2
        val uBuf = ByteBuffer.allocate(ch * 18 + 6).apply {
            position(2)
            limit(2 + (ch - 1) * 18 + (cw - 1) * 2 + 1)
            for (i in position() until limit()) put(i, ((i * 5 + seed * 19) and 0xFF).toByte())
        }
        val vBuf = ByteBuffer.allocate(ch * 18 + 6).apply {
            position(3)
            limit(3 + (ch - 1) * 18 + (cw - 1) * 2 + 1)
            for (i in position() until limit()) put(i, ((i * 11 + seed * 23) and 0xFF).toByte())
        }
        val yP = DeviceFrameCapture.extractRawPlane(yBuf, "Y", w, h, 20, 1)
        val uP = DeviceFrameCapture.extractRawPlane(uBuf, "U", cw, ch, 18, 2)
        val vP = DeviceFrameCapture.extractRawPlane(vBuf, "V", cw, ch, 18, 2)
        return RawRgbPlaneData(
            width = w, height = h, rowStride = 20, pixelStride = 1,
            pixelFormat = "YUV_420_888_FULL_YUV", convertedFromYuv = false,
            rawBytes = yP.rawBytes, yPlane = yP, uPlane = uP, vPlane = vP,
            yIncludesRowPadding = yP.includesRowPadding,
            yBufferPosition = yP.bufferPosition, yBufferLimit = yP.bufferLimit
        )
    }

    private fun makeRawDepth(w: Int = 8, h: Int = 6, seed: Int = 1): RawDepth16Data {
        val rowStride = 20
        val pixelStride = 2
        val buf = ByteBuffer.allocate(4 + h * rowStride).order(ByteOrder.LITTLE_ENDIAN)
        buf.position(4)
        buf.limit(4 + (h - 1) * rowStride + (w - 1) * pixelStride + 2)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val depthMm13 = 900 + seed * 40 + y * 30 + x * 7
                val conf3 = (x + y + seed) and 0x07
                buf.putShort(4 + y * rowStride + x * pixelStride, ((conf3 shl 13) or depthMm13).toShort())
            }
        }
        return DeviceFrameCapture.extractLosslessDepth16(buf, w, h, rowStride, pixelStride, ByteOrder.LITTLE_ENDIAN)
    }

    private fun makeFrame(sid: String, arSid: Long = 1001L, seq: Long = 1L): CapturedDeviceFrame {
        val rgb = makeFullYuvRgb(seed = seq.toInt())
        val depth = makeRawDepth(seed = seq.toInt())
        return CapturedDeviceFrame(
            validationSessionId = sid,
            sourceFrameId = seq,
            arCoreSessionId = arSid,
            frameSequence = seq,
            captureTimestampMs = 1_700_000_000_000L + seq * 33L,
            trackingState = "TRACKING",
            frameTimestampNs = CapturedField.acquired(10_000_000_000L + seq * 33_000_000L),
            rgbTimestampNs = CapturedField.acquired(10_001_000_000L + seq * 33_000_000L),
            depthTimestampNs = CapturedField.acquired(10_002_000_000L + seq * 33_000_000L),
            rgbImage = CapturedField.acquired(rgb),
            depth16Image = CapturedField.acquired(depth),
            cameraPose = CapturedField.acquired(
                CapturedPose(0.1f * seq, 0.2f, 0.3f, 0f, 0f, 0f, 1f, floatArrayOf(
                    1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0.1f * seq, 0.2f, 0.3f, 1f
                ))
            ),
            cameraIntrinsics = CapturedField.acquired(CapturedIntrinsics(500f, 500f, 320f, 240f, 640, 480, "camera")),
            imageIntrinsics = CapturedField.acquired(CapturedIntrinsics(500f, 500f, 320f, 240f, 640, 480, "image")),
            textureIntrinsics = CapturedField.acquired(CapturedIntrinsics(125f, 125f, 80f, 60f, 160, 120, "texture")),
            rgbResolution = rgb.width to rgb.height,
            depthResolution = depth.width to depth.height,
            rgbRowStride = rgb.rowStride,
            rgbPixelStride = rgb.pixelStride,
            depthRowStride = depth.rowStride,
            depthPixelStride = depth.pixelStride,
            arCoreTransformSample = ArCoreTransformSample(640, 480, 0f to 0f, 1f to 0f, 0f to 1f, 1f to 1f),
            verificationTag = CaptureVerificationTag.DEVICE_CAPTURED_UNVERIFIED
        )
    }

    // T01: Storage Worker가 첫 프레임 저장 중일 때 Stop 호출
    @Test
    fun t01_stopCalledWhileFirstFrameInFlight_drainsFirstFrameBeforeFinalize() {
        val frame1Entered = CountDownLatch(1)
        val allowFrame1Proceed = CountDownLatch(1)
        val finalizeStarted = CountDownLatch(1)
        val finalizeDone = CountDownLatch(1)
        val finOkRef = AtomicBoolean(false)

        val pipeline = DiagnosticCapturePipeline(
            onBeforeFrameWriteHook = { f ->
                if (f.frameSequence == 1L) {
                    frame1Entered.countDown()
                    allowFrame1Proceed.await(3, TimeUnit.SECONDS)
                }
            },
            onBeforeFinalizeHook = { _ ->
                finalizeStarted.countDown()
            }
        )
        val session = DeviceValidationSession()
        val sid = session.prepareSession(1001L)
        session.startCapture()
        val storage = DeviceCaptureStorage(tmp.newFolder("race_t01"))
        assertTrue(storage.openSession(sid).ok)
        val gen = pipeline.beginSession(session, storage, DevicePoseDiagnostic())

        try {
            assertTrue(pipeline.submitFrame(makeFrame(sid, 1001L, 1L), gen))
            assertTrue("Frame 1 did not reach storage worker", frame1Entered.await(2, TimeUnit.SECONDS))

            // Call Stop WHILE Frame 1 is paused before storage.writeFrame()
            assertTrue(
                pipeline.stopAndFinalize("Galaxy", "Android 14", "arm64-v8a", "4.10.0", null, "T01") { ok, _ ->
                    finOkRef.set(ok)
                    finalizeDone.countDown()
                }
            )

            // Finalization MUST NOT start while Frame 1 is still in-flight
            assertFalse("Finalization raced ahead of in-flight Frame 1!", finalizeStarted.await(150, TimeUnit.MILLISECONDS))

            // Release Frame 1 -> Frame 1 writes -> THEN Finalization runs
            allowFrame1Proceed.countDown()
            assertTrue(finalizeDone.await(3, TimeUnit.SECONDS))
            assertTrue(finOkRef.get())
            assertEquals(1, storage.storedFrames())
            assertEquals(ValidationSessionState.COMPLETED, session.state)
            assertTrue(pipeline.isExportAllowed(sid))

            val dir = storage.sessionDirectory()!!
            assertTrue(File(dir, "rgb/frame_000001_y.bin").exists())
            assertTrue(File(dir, "depth16/frame_000001.depth16.bin").exists())
            assertTrue(File(dir, "manifest.json").readText().contains(""""stored_frame_count": 1"""))
            val (shaOk, shaErrs) = DeviceCaptureStorage.verifyAllChecksums(dir)
            assertTrue("Checksums inconsistent after T01: $shaErrs", shaOk)
        } finally {
            allowFrame1Proceed.countDown()
            pipeline.shutdownAndAwait()
        }
    }

    // T02: 여러 프레임이 Queue에 대기 중일 때 Stop 호출 -> 모든 접수 프레임 저장 후 Finalize
    @Test
    fun t02_stopCalledWithMultipleFramesQueued_drainsAllQueuedFramesWithoutLoss() {
        val frame1Entered = CountDownLatch(1)
        val allowFrame1Proceed = CountDownLatch(1)
        val finalizeDone = CountDownLatch(1)
        val finOkRef = AtomicBoolean(false)

        val pipeline = DiagnosticCapturePipeline(
            maxQueueCapacity = 4,
            onBeforeFrameWriteHook = { f ->
                if (f.frameSequence == 1L) {
                    frame1Entered.countDown()
                    allowFrame1Proceed.await(3, TimeUnit.SECONDS)
                }
            }
        )
        val session = DeviceValidationSession()
        val sid = session.prepareSession(1001L)
        session.startCapture()
        val storage = DeviceCaptureStorage(tmp.newFolder("race_t02"))
        assertTrue(storage.openSession(sid).ok)
        val gen = pipeline.beginSession(session, storage, DevicePoseDiagnostic())

        try {
            assertTrue(pipeline.submitFrame(makeFrame(sid, 1001L, 1L), gen))
            assertTrue(frame1Entered.await(2, TimeUnit.SECONDS))

            // Queue 3 additional frames (2, 3, 4) while Frame 1 is held on Storage Worker
            assertTrue(pipeline.submitFrame(makeFrame(sid, 1001L, 2L), gen))
            assertTrue(pipeline.submitFrame(makeFrame(sid, 1001L, 3L), gen))
            assertTrue(pipeline.submitFrame(makeFrame(sid, 1001L, 4L), gen))
            assertEquals(3, pipeline.stats().queuedTasks)

            // Normal Stop while Frames 2, 3, 4 sit in bounded queue
            assertTrue(
                pipeline.stopAndFinalize("Galaxy", "Android 14", "arm64-v8a", "4.10.0", null, "T02") { ok, _ ->
                    finOkRef.set(ok)
                    finalizeDone.countDown()
                }
            )
            allowFrame1Proceed.countDown()

            assertTrue(finalizeDone.await(4, TimeUnit.SECONDS))
            assertTrue(finOkRef.get())
            assertEquals(4, storage.storedFrames())
            assertEquals(4L, session.capturedFrameCount)

            val dir = storage.sessionDirectory()!!
            for (seq in 1..4) {
                val s = "%06d".format(seq)
                assertTrue("Missing Y plane for frame $seq", File(dir, "rgb/frame_${s}_y.bin").exists())
                assertTrue("Missing depth16 for frame $seq", File(dir, "depth16/frame_${s}.depth16.bin").exists())
            }
            assertEquals(4, File(dir, "frames.jsonl").readLines().filter { it.isNotBlank() }.size)
            assertTrue(File(dir, "manifest.json").readText().contains(""""stored_frame_count": 4"""))
            val (shaOk, shaErrs) = DeviceCaptureStorage.verifyAllChecksums(dir)
            assertTrue("Checksums inconsistent after T02: $shaErrs", shaOk)
        } finally {
            allowFrame1Proceed.countDown()
            pipeline.shutdownAndAwait()
        }
    }

    // T03: Stop 직후 Finalization이 시작되어도 모든 접수된 프레임 저장 완료 후 종료되는지 (엄격 인과 순서 검증)
    @Test
    fun t03_causalOrdering_finalizationStrictlyStartsAfterAllAcceptedFrameWritesFinish() {
        val timeline = CopyOnWriteArrayList<String>()
        val perFrameGate = Semaphore(0)
        val frame1Entered = CountDownLatch(1)
        val finalizeDone = CountDownLatch(1)

        val pipeline = DiagnosticCapturePipeline(
            maxQueueCapacity = 4,
            onBeforeFrameWriteHook = { f ->
                timeline.add("WRITE_START_${f.frameSequence}")
                if (f.frameSequence == 1L) frame1Entered.countDown()
                perFrameGate.acquire()
            },
            onAfterFrameWriteHook = { f, _ ->
                timeline.add("WRITE_END_${f.frameSequence}")
            },
            onBeforeFinalizeHook = { _ ->
                timeline.add("FINALIZE_START")
            },
            onAfterFinalizeHook = { _, ok ->
                timeline.add("FINALIZE_END_$ok")
            }
        )
        val session = DeviceValidationSession()
        val sid = session.prepareSession(1001L)
        session.startCapture()
        val storage = DeviceCaptureStorage(tmp.newFolder("race_t03"))
        assertTrue(storage.openSession(sid).ok)
        val gen = pipeline.beginSession(session, storage, DevicePoseDiagnostic())

        try {
            assertTrue(pipeline.submitFrame(makeFrame(sid, 1001L, 1L), gen))
            assertTrue(frame1Entered.await(2, TimeUnit.SECONDS))
            assertTrue(pipeline.submitFrame(makeFrame(sid, 1001L, 2L), gen))
            assertTrue(pipeline.submitFrame(makeFrame(sid, 1001L, 3L), gen))

            assertTrue(
                pipeline.stopAndFinalize("Galaxy", "Android 14", "arm64-v8a", "4.10.0", null, "T03") { _, _ ->
                    finalizeDone.countDown()
                }
            )

            // Step through each frame write deterministically; Finalize MUST NOT enter until frame 3 ends
            perFrameGate.release(1)
            Thread.sleep(60)
            assertFalse("Finalize started after only Frame 1!", "FINALIZE_START" in timeline)

            perFrameGate.release(1)
            Thread.sleep(60)
            assertFalse("Finalize started after only Frame 2!", "FINALIZE_START" in timeline)

            perFrameGate.release(1)
            assertTrue(finalizeDone.await(3, TimeUnit.SECONDS))

            assertEquals(
                listOf(
                    "WRITE_START_1", "WRITE_END_1",
                    "WRITE_START_2", "WRITE_END_2",
                    "WRITE_START_3", "WRITE_END_3",
                    "FINALIZE_START", "FINALIZE_END_true"
                ),
                timeline.toList()
            )
        } finally {
            perFrameGate.release(10)
            pipeline.shutdownAndAwait()
        }
    }

    // T04: Stop 이후 새 프레임 제출 즉시 차단
    @Test
    fun t04_submitFrameAfterStop_blockedImmediatelyWhileInFlightDrains() {
        val frame1Entered = CountDownLatch(1)
        val allowFrame1Proceed = CountDownLatch(1)
        val finalizeDone = CountDownLatch(1)

        val pipeline = DiagnosticCapturePipeline(
            onBeforeFrameWriteHook = { f ->
                if (f.frameSequence == 1L) {
                    frame1Entered.countDown()
                    allowFrame1Proceed.await(3, TimeUnit.SECONDS)
                }
            }
        )
        val session = DeviceValidationSession()
        val sid = session.prepareSession(1001L)
        session.startCapture()
        val storage = DeviceCaptureStorage(tmp.newFolder("race_t04"))
        assertTrue(storage.openSession(sid).ok)
        val gen = pipeline.beginSession(session, storage, DevicePoseDiagnostic())

        try {
            assertTrue(pipeline.submitFrame(makeFrame(sid, 1001L, 1L), gen))
            assertTrue(frame1Entered.await(2, TimeUnit.SECONDS))

            assertTrue(
                pipeline.stopAndFinalize("Galaxy", "Android 14", "arm64-v8a", "4.10.0", null, "T04") { _, _ ->
                    finalizeDone.countDown()
                }
            )

            // New frames submitted right after Stop (even before drain finishes) MUST be rejected
            assertFalse(pipeline.submitFrame(makeFrame(sid, 1001L, 2L), gen))
            assertFalse(pipeline.submitFrame(makeFrame(sid, 1001L, 3L), gen))

            allowFrame1Proceed.countDown()
            assertTrue(finalizeDone.await(3, TimeUnit.SECONDS))
            assertEquals(1, storage.storedFrames())

            val snap = pipeline.sessionStats(sid)!!
            assertEquals(1L, snap.submittedFrames)
            assertEquals(1L, snap.writtenFrames)
            assertEquals(2L, snap.droppedStaleOrStopped)
            val manifest = File(storage.sessionDirectory(), "manifest.json").readText()
            assertTrue(manifest.contains(""""stored_frame_count": 1"""))
            assertTrue(manifest.contains(""""dropped_stale_or_stopped_count": 2"""))
        } finally {
            allowFrame1Proceed.countDown()
            pipeline.shutdownAndAwait()
        }
    }

    // T05: Queue Full로 거부된 프레임과 정상 접수 프레임 통계 정확 구분 및 일치
    @Test
    fun t05_queueFullDropsAndAcceptedFrames_reconciledExactlyInManifestAndSummaries() {
        val frame1Entered = CountDownLatch(1)
        val allowFrame1Proceed = CountDownLatch(1)
        val finalizeDone = CountDownLatch(1)

        val pipeline = DiagnosticCapturePipeline(
            maxQueueCapacity = 2,
            onBeforeFrameWriteHook = { f ->
                if (f.frameSequence == 1L) {
                    frame1Entered.countDown()
                    allowFrame1Proceed.await(3, TimeUnit.SECONDS)
                }
            }
        )
        val session = DeviceValidationSession()
        val sid = session.prepareSession(1001L)
        session.startCapture()
        val storage = DeviceCaptureStorage(tmp.newFolder("race_t05"))
        assertTrue(storage.openSession(sid).ok)
        val gen = pipeline.beginSession(session, storage, DevicePoseDiagnostic())

        try {
            assertTrue(pipeline.submitFrame(makeFrame(sid, 1001L, 1L), gen))  // executing on worker
            assertTrue(frame1Entered.await(2, TimeUnit.SECONDS))
            assertTrue(pipeline.submitFrame(makeFrame(sid, 1001L, 2L), gen))  // queue slot 1
            assertTrue(pipeline.submitFrame(makeFrame(sid, 1001L, 3L), gen))  // queue slot 2 (full)
            assertFalse(pipeline.submitFrame(makeFrame(sid, 1001L, 4L), gen)) // Queue Full drop #1
            assertFalse(pipeline.submitFrame(makeFrame(sid, 1001L, 5L), gen)) // Queue Full drop #2

            assertTrue(
                pipeline.stopAndFinalize("Galaxy", "Android 14", "arm64-v8a", "4.10.0", null, "T05") { _, _ ->
                    finalizeDone.countDown()
                }
            )
            allowFrame1Proceed.countDown()
            assertTrue(finalizeDone.await(3, TimeUnit.SECONDS))

            val snap = pipeline.sessionStats(sid)!!
            assertEquals(3L, snap.submittedFrames)
            assertEquals(3L, snap.writtenFrames)
            assertEquals(2L, snap.droppedQueueFull)
            assertEquals(0L, snap.droppedStaleOrStopped)
            assertEquals(3, storage.storedFrames())

            val dir = storage.sessionDirectory()!!
            val manifest = File(dir, "manifest.json").readText()
            val tsSummary = File(dir, "diagnostics/timestamp_summary.json").readText()
            assertTrue(manifest.contains(""""submitted_frame_count": 3"""))
            assertTrue(manifest.contains(""""stored_frame_count": 3"""))
            assertTrue(manifest.contains(""""dropped_queue_full_count": 2"""))
            assertTrue(manifest.contains(""""dropped_stale_or_stopped_count": 0"""))
            assertTrue(tsSummary.contains(""""frame_count": 3"""))
            assertTrue(tsSummary.contains(""""dropped_queue_full_count": 2"""))
        } finally {
            allowFrame1Proceed.countDown()
            pipeline.shutdownAndAwait()
        }
    }

    // T06: Storage 작업 실패 시 Finalization이 성공으로 위장하지 않는지
    @Test
    fun t06_storageWriteFailureDuringDrain_neverDisguisedAsSuccessfulFinalization() {
        val frame1Entered = CountDownLatch(1)
        val allowFrame1Proceed = CountDownLatch(1)
        val finalizeDone = CountDownLatch(1)
        val finOkRef = AtomicBoolean(true)
        val finResRef = AtomicReference<DeviceCaptureStorage.StorageWriteResult?>(null)

        val pipeline = DiagnosticCapturePipeline(
            onBeforeFrameWriteHook = { f ->
                if (f.frameSequence == 1L) {
                    frame1Entered.countDown()
                    allowFrame1Proceed.await(3, TimeUnit.SECONDS)
                }
            }
        )
        val session = DeviceValidationSession()
        val sid = session.prepareSession(1001L)
        session.startCapture()
        val storage = DeviceCaptureStorage(tmp.newFolder("race_t06"))
        assertTrue(storage.openSession(sid).ok)
        val dir = storage.sessionDirectory()!!
        val gen = pipeline.beginSession(session, storage, DevicePoseDiagnostic())

        try {
            assertTrue(pipeline.submitFrame(makeFrame(sid, 1001L, 1L), gen))
            assertTrue(frame1Entered.await(2, TimeUnit.SECONDS))

            // Sabotage frames.jsonl as a directory so writeFrame() throws IOException
            assertTrue(File(dir, "frames.jsonl").mkdirs())

            // Stop while Frame 1 is about to fail on disk write
            assertTrue(
                pipeline.stopAndFinalize("Galaxy", "Android 14", "arm64-v8a", "4.10.0", null, "T06") { ok, res ->
                    finOkRef.set(ok)
                    finResRef.set(res)
                    finalizeDone.countDown()
                }
            )
            allowFrame1Proceed.countDown()

            assertTrue(finalizeDone.await(3, TimeUnit.SECONDS))
            assertFalse("Finalization MUST fail when storage write failed", finOkRef.get())
            assertEquals("STORAGE_WRITE_FAILED", finResRef.get()?.errorCode)
            assertEquals(ValidationSessionState.FAILED, session.state)
            assertEquals(DiagnosticCapturePipeline.PipelineSessionPhase.FINALIZED_FAILED, pipeline.sessionPhase(sid))
            assertFalse(pipeline.isExportAllowed(sid))
            assertFalse(storage.isFinalized)
            assertFalse("checksums.sha256 must NOT be forged on failed session", File(dir, "checksums.sha256").exists())
            assertFalse("partial Y plane must be rolled back", File(dir, "rgb/frame_000001_y.bin").exists())
        } finally {
            allowFrame1Proceed.countDown()
            pipeline.shutdownAndAwait()
        }
    }

    // T07: Reset 도중 이전 세션 작업이 새 세션에 저장되지 않는지 + 무효화 드롭 추적
    @Test
    fun t07_resetInvalidatesPriorSessionJobs_zeroLeakIntoNewSessionAndCountsInvalidatedDrops() {
        val frameA1Entered = CountDownLatch(1)
        val allowFrameA1Proceed = CountDownLatch(1)
        val sessionBDone = CountDownLatch(1)

        val pipeline = DiagnosticCapturePipeline(
            maxQueueCapacity = 4,
            onBeforeFrameWriteHook = { f ->
                if (f.frameSequence == 101L) {
                    frameA1Entered.countDown()
                    allowFrameA1Proceed.await(3, TimeUnit.SECONDS)
                }
            }
        )

        val sessionA = DeviceValidationSession()
        val sidA = sessionA.prepareSession(1001L)
        sessionA.startCapture()
        val storageA = DeviceCaptureStorage(tmp.newFolder("race_t07_a"))
        assertTrue(storageA.openSession(sidA).ok)
        val genA = pipeline.beginSession(sessionA, storageA, DevicePoseDiagnostic())

        try {
            // Session A: Frame 101 in-flight, Frames 102 & 103 queued
            assertTrue(pipeline.submitFrame(makeFrame(sidA, 1001L, 101L), genA))
            assertTrue(frameA1Entered.await(2, TimeUnit.SECONDS))
            assertTrue(pipeline.submitFrame(makeFrame(sidA, 1001L, 102L), genA))
            assertTrue(pipeline.submitFrame(makeFrame(sidA, 1001L, 103L), genA))

            // Reset while Session A has 1 in-flight + 2 queued tasks
            pipeline.resetAndInvalidate()
            assertEquals(DiagnosticCapturePipeline.PipelineSessionPhase.INVALIDATED, pipeline.sessionPhase(sidA))

            // Immediately start Session B
            val sessionB = DeviceValidationSession()
            val sidB = sessionB.prepareSession(2002L)
            sessionB.startCapture()
            val storageB = DeviceCaptureStorage(tmp.newFolder("race_t07_b"))
            assertTrue(storageB.openSession(sidB).ok)
            val genB = pipeline.beginSession(sessionB, storageB, DevicePoseDiagnostic())

            assertTrue(pipeline.submitFrame(makeFrame(sidB, 2002L, 1L), genB))
            assertTrue(
                pipeline.stopAndFinalize("Galaxy", "Android 14", "arm64-v8a", "4.10.0", null, "T07-B") { ok, _ ->
                    if (ok) sessionBDone.countDown()
                }
            )

            // Now release Session A's blocked Frame 101
            allowFrameA1Proceed.countDown()
            assertTrue(sessionBDone.await(3, TimeUnit.SECONDS))

            // Session A's invalidated frames (2 queued + 1 aborted after hook) MUST be tracked & NEVER touch Session B
            val snapA = pipeline.sessionStats(sidA)!!
            assertEquals(3L, snapA.droppedInvalidated)
            assertEquals(0, storageA.storedFrames())

            // Session B MUST contain ONLY its own Frame 1
            assertEquals(1, storageB.storedFrames())
            val dirB = storageB.sessionDirectory()!!
            assertTrue(File(dirB, "rgb/frame_000001_y.bin").exists())
            assertFalse(File(dirB, "rgb/frame_000101_y.bin").exists())
            assertFalse(File(dirB, "rgb/frame_000102_y.bin").exists())
            assertFalse(File(dirB, "rgb/frame_000103_y.bin").exists())
            val manifestB = File(dirB, "manifest.json").readText()
            assertTrue(manifestB.contains(""""validation_session_id": "$sidB""""))
            assertTrue(manifestB.contains(""""stored_frame_count": 1"""))
            val (shaOkB, errsB) = DeviceCaptureStorage.verifyAllChecksums(dirB)
            assertTrue("Session B checksums failed: $errsB", shaOkB)
        } finally {
            allowFrameA1Proceed.countDown()
            pipeline.shutdownAndAwait()
        }
    }

    // T08: Session A 종료와 Session B 시작이 겹칠 때 파일 및 manifest 완전 분리
    @Test
    fun t08_overlappingSessionAStopAndSessionBStart_strictlyIsolatesFilesAndManifests() {
        val frameA1Entered = CountDownLatch(1)
        val allowFrameA1Proceed = CountDownLatch(1)
        val finalizeAEntered = CountDownLatch(1)
        val allowFinalizeAProceed = CountDownLatch(1)
        val doneA = CountDownLatch(1)
        val doneB = CountDownLatch(1)
        val okA = AtomicBoolean(false)
        val okB = AtomicBoolean(false)

        val sidARef = AtomicReference("")

        val pipeline = DiagnosticCapturePipeline(
            maxQueueCapacity = 6,
            onBeforeFrameWriteHook = { f ->
                if (f.validationSessionId == sidARef.get() && f.frameSequence == 1L) {
                    frameA1Entered.countDown()
                    allowFrameA1Proceed.await(3, TimeUnit.SECONDS)
                }
            },
            onBeforeFinalizeHook = { sid ->
                if (sid == sidARef.get()) {
                    finalizeAEntered.countDown()
                    allowFinalizeAProceed.await(3, TimeUnit.SECONDS)
                }
            }
        )

        val sessionA = DeviceValidationSession()
        val sidA = sessionA.prepareSession(1001L)
        sidARef.set(sidA)
        sessionA.startCapture()
        val storageA = DeviceCaptureStorage(tmp.newFolder("race_t08_a"))
        assertTrue(storageA.openSession(sidA).ok)
        val genA = pipeline.beginSession(sessionA, storageA, DevicePoseDiagnostic())

        try {
            // Session A submits A1 (blocked) + A2 (queued), then calls Normal Stop
            assertTrue(pipeline.submitFrame(makeFrame(sidA, 1001L, 1L), genA))
            assertTrue(frameA1Entered.await(2, TimeUnit.SECONDS))
            assertTrue(pipeline.submitFrame(makeFrame(sidA, 1001L, 2L), genA))
            assertTrue(
                pipeline.stopAndFinalize("Galaxy", "Android 14", "arm64-v8a", "4.10.0", null, "Session-A") { ok, _ ->
                    okA.set(ok)
                    doneA.countDown()
                }
            )

            // BEFORE Session A finishes draining or finalizing, Session B starts and captures B1, B2!
            val sessionB = DeviceValidationSession()
            val sidB = sessionB.prepareSession(2002L)
            sessionB.startCapture()
            val storageB = DeviceCaptureStorage(tmp.newFolder("race_t08_b"))
            assertTrue(storageB.openSession(sidB).ok)
            val genB = pipeline.beginSession(sessionB, storageB, DevicePoseDiagnostic())

            assertTrue(pipeline.submitFrame(makeFrame(sidB, 2002L, 1L), genB))
            assertTrue(pipeline.submitFrame(makeFrame(sidB, 2002L, 2L), genB))
            assertTrue(
                pipeline.stopAndFinalize("Galaxy", "Android 14", "arm64-v8a", "4.10.0", null, "Session-B") { ok, _ ->
                    okB.set(ok)
                    doneB.countDown()
                }
            )

            // Release Frame A1 -> A1 & A2 drain -> Session A enters Finalize (blocked)
            allowFrameA1Proceed.countDown()
            assertTrue(finalizeAEntered.await(3, TimeUnit.SECONDS))
            // Release Session A Finalize -> Session A finishes -> Session B finishes
            allowFinalizeAProceed.countDown()

            assertTrue(doneA.await(4, TimeUnit.SECONDS))
            assertTrue(doneB.await(4, TimeUnit.SECONDS))
            assertTrue(okA.get())
            assertTrue(okB.get())

            // Verify complete isolation of directories, frame counts, manifests, and checksums
            assertEquals(2, storageA.storedFrames())
            assertEquals(2, storageB.storedFrames())
            val dirA = storageA.sessionDirectory()!!
            val dirB = storageB.sessionDirectory()!!
            val manifestA = File(dirA, "manifest.json").readText()
            val manifestB = File(dirB, "manifest.json").readText()
            assertTrue(manifestA.contains(""""validation_session_id": "$sidA""""))
            assertTrue(manifestA.contains(""""stored_frame_count": 2"""))
            assertTrue(manifestA.contains(""""notes": "Session-A""""))
            assertTrue(manifestB.contains(""""validation_session_id": "$sidB""""))
            assertTrue(manifestB.contains(""""stored_frame_count": 2"""))
            assertTrue(manifestB.contains(""""notes": "Session-B""""))

            // Every line in frames.jsonl belongs strictly to its own session
            assertTrue(File(dirA, "frames.jsonl").readLines().filter { it.isNotBlank() }.all { it.contains(sidA) && !it.contains(sidB) })
            assertTrue(File(dirB, "frames.jsonl").readLines().filter { it.isNotBlank() }.all { it.contains(sidB) && !it.contains(sidA) })

            val (shaOkA, errsA) = DeviceCaptureStorage.verifyAllChecksums(dirA)
            val (shaOkB, errsB) = DeviceCaptureStorage.verifyAllChecksums(dirB)
            assertTrue("Session A checksums failed: $errsA", shaOkA)
            assertTrue("Session B checksums failed: $errsB", shaOkB)
        } finally {
            allowFrameA1Proceed.countDown()
            allowFinalizeAProceed.countDown()
            pipeline.shutdownAndAwait()
        }
    }

    // T09: Finalization 완료 전에 ZIP Export가 실행되지 않는지
    @Test
    fun t09_zipExportBlockedUntilFinalizationCompletes() {
        val finalizeEntered = CountDownLatch(1)
        val allowFinalizeProceed = CountDownLatch(1)
        val finalizeDone = CountDownLatch(1)

        val pipeline = DiagnosticCapturePipeline(
            onBeforeFinalizeHook = { _ ->
                finalizeEntered.countDown()
                allowFinalizeProceed.await(3, TimeUnit.SECONDS)
            }
        )
        val session = DeviceValidationSession()
        val sid = session.prepareSession(1001L)
        session.startCapture()
        val storage = DeviceCaptureStorage(tmp.newFolder("race_t09_cap"))
        val outDir = tmp.newFolder("race_t09_out")
        assertTrue(storage.openSession(sid).ok)
        val gen = pipeline.beginSession(session, storage, DevicePoseDiagnostic())

        try {
            assertTrue(pipeline.submitFrame(makeFrame(sid, 1001L, 1L), gen))
            // During CAPTURING, export MUST be blocked
            assertFalse(pipeline.isExportAllowed(sid))

            assertTrue(
                pipeline.stopAndFinalize("Galaxy", "Android 14", "arm64-v8a", "4.10.0", null, "T09") { _, _ ->
                    finalizeDone.countDown()
                }
            )
            assertTrue(finalizeEntered.await(2, TimeUnit.SECONDS))

            // While Finalization is in-progress (not yet completed), BOTH pipeline & exporter MUST block ZIP creation
            assertFalse(pipeline.isExportAllowed(sid))
            val earlyExportErr = AtomicReference<String?>(null)
            val acceptedEarly = pipeline.exportSession(sid, outDir) { res, _ ->
                earlyExportErr.set(res.errorCode)
            }
            assertFalse("Pipeline allowed export before finalization completed!", acceptedEarly)
            assertEquals("FINALIZATION_NOT_COMPLETE", earlyExportErr.get())

            val directEarly = DeviceCaptureExporter.exportSessionToZip(storage.sessionDirectory()!!, sid, outDir)
            assertFalse("Direct exporter allowed export without checksums/manifest!", directEarly.ok)
            assertEquals(0, outDir.listFiles()?.size ?: 0)

            // Release Finalization -> completes -> Export now allowed & succeeds
            allowFinalizeProceed.countDown()
            assertTrue(finalizeDone.await(3, TimeUnit.SECONDS))
            assertTrue(pipeline.isExportAllowed(sid))

            val exportDone = CountDownLatch(1)
            val expResRef = AtomicReference<DeviceCaptureExporter.ExportResult?>(null)
            val verResRef = AtomicReference<DeviceCaptureExporter.ZipVerificationResult?>(null)
            assertTrue(
                pipeline.exportSession(sid, outDir) { exp, ver ->
                    expResRef.set(exp)
                    verResRef.set(ver)
                    exportDone.countDown()
                }
            )
            assertTrue(exportDone.await(3, TimeUnit.SECONDS))
            assertTrue("Export failed after finalization: ${expResRef.get()?.errorMessage}", expResRef.get()?.ok == true)
            assertTrue("Verify failed after finalization: ${verResRef.get()?.errorMessage}", verResRef.get()?.ok == true)
        } finally {
            allowFinalizeProceed.countDown()
            pipeline.shutdownAndAwait()
        }
    }

    // T10: ZIP 내부 checksum이 실제 최종 저장 파일 전체와 일치하는지 (양방향 전수 검증 + 미등재 파일 검출)
    @Test
    fun t10_zipInnerChecksumsMatchAllFinalStoredFilesBidirectionally() {
        val frame1Entered = CountDownLatch(1)
        val allowFrame1Proceed = CountDownLatch(1)
        val finalizeDone = CountDownLatch(1)

        val pipeline = DiagnosticCapturePipeline(
            maxQueueCapacity = 2,
            onBeforeFrameWriteHook = { f ->
                if (f.frameSequence == 1L) {
                    frame1Entered.countDown()
                    allowFrame1Proceed.await(3, TimeUnit.SECONDS)
                }
            }
        )
        val session = DeviceValidationSession()
        val sid = session.prepareSession(1001L)
        session.startCapture()
        val storage = DeviceCaptureStorage(tmp.newFolder("race_t10_cap"))
        val outDir = tmp.newFolder("race_t10_out")
        assertTrue(storage.openSession(sid).ok)
        val gen = pipeline.beginSession(session, storage, DevicePoseDiagnostic())
        val gt = GroundTruthValidator.validateAndNormalize(
            "BOX-M-10", "MEDIUM", "350", "450", "280", "TAPE_MEASURE", "3", "T10"
        ).record!!

        try {
            // Submit 3 accepted frames + 1 Queue Full drop, then Stop with Drain Barrier
            assertTrue(pipeline.submitFrame(makeFrame(sid, 1001L, 1L), gen))
            assertTrue(frame1Entered.await(2, TimeUnit.SECONDS))
            assertTrue(pipeline.submitFrame(makeFrame(sid, 1001L, 2L), gen))
            assertTrue(pipeline.submitFrame(makeFrame(sid, 1001L, 3L), gen))
            assertFalse(pipeline.submitFrame(makeFrame(sid, 1001L, 4L), gen)) // Queue Full

            assertTrue(
                pipeline.stopAndFinalize("Galaxy", "Android 14", "arm64-v8a", "4.10.0", gt, "T10") { _, _ ->
                    finalizeDone.countDown()
                }
            )
            allowFrame1Proceed.countDown()
            assertTrue(finalizeDone.await(4, TimeUnit.SECONDS))

            val expDone = CountDownLatch(1)
            val expRef = AtomicReference<DeviceCaptureExporter.ExportResult?>(null)
            val verRef = AtomicReference<DeviceCaptureExporter.ZipVerificationResult?>(null)
            assertTrue(
                pipeline.exportSession(sid, outDir) { exp, ver ->
                    expRef.set(exp)
                    verRef.set(ver)
                    expDone.countDown()
                }
            )
            assertTrue(expDone.await(3, TimeUnit.SECONDS))

            val exp = expRef.get()!!
            val ver = verRef.get()!!
            assertTrue("Export failed: ${exp.errorMessage}", exp.ok)
            assertTrue("Verify failed: ${ver.errorMessage}", ver.ok)
            assertNotNull(exp.zipFile)
            assertTrue(ver.innerChecksumMismatches.isEmpty())
            assertTrue(ver.duplicateEntries.isEmpty())

            // Exact count check: every non-checksum file in ZIP == verifiedInnerFileCount
            // 3 frames * (Y + U + V + Depth16 + alignment) = 15 + manifest + frames.jsonl + ground_truth + pose_summary + timestamp_summary = 20 files + checksums.sha256 = 21 entries
            ZipFile(exp.zipFile!!).use { zf ->
                val allNames = zf.entries().asSequence().map { it.name }.toList()
                assertEquals(allNames.size - 1, ver.verifiedInnerFileCount)
                assertEquals(20, ver.verifiedInnerFileCount)
                assertEquals(21, allNames.size)
            }

            // Negative proof: an unlisted/orphan file written after checksums.sha256 MUST be caught!
            val orphanZip = File(outDir, "orphan_injected.zip")
            ZipFile(exp.zipFile!!).use { src ->
                ZipOutputStream(FileOutputStream(orphanZip)).use { zos ->
                    val en = src.entries()
                    while (en.hasMoreElements()) {
                        val e = en.nextElement()
                        zos.putNextEntry(ZipEntry(e.name))
                        src.getInputStream(e).use { it.copyTo(zos) }
                        zos.closeEntry()
                    }
                    // Inject an unlisted file NOT in checksums.sha256
                    zos.putNextEntry(ZipEntry("session_$sid/rgb/frame_000999_y.bin"))
                    zos.write(byteArrayOf(1, 2, 3, 4))
                    zos.closeEntry()
                }
            }
            val orphanVer = DeviceCaptureExporter.verifyExportedZip(orphanZip, sid)
            assertFalse("Unlisted orphan file in ZIP MUST fail verification!", orphanVer.ok)
            assertTrue(orphanVer.innerChecksumMismatches.any { it.contains("unlisted file in zip") })
        } finally {
            allowFrame1Proceed.countDown()
            pipeline.shutdownAndAwait()
        }
    }
}
