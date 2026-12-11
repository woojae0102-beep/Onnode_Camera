package com.onnode.depthpoc.corner

import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * PHASE 8-A / 8-A.1 — RGB 2D box-face 4-corner detector.
 *
 * Uses OpenCV (`org.opencv:opencv:4.10.0`) on Android devices when native libraries load
 * via [OpenCvRuntime], and falls back to an equivalent pure-Kotlin Canny + Contour + RDP
 * pipeline on JVM unit tests. Both backends share [QuadCandidateEvaluator] and [CornerOrderNormalizer].
 */
object BoxCornerDetector {

    private const val MAX_PROCESS_DIM = 400
    private const val MIN_LUMA_STDDEV = 12.0

    fun isOpenCvAvailable(): Boolean = OpenCvRuntime.ensureInitialized().nativeLibraryLoaded

    fun detect(
        snapshot: RgbFrameSnapshot,
        forcePureKotlin: Boolean = false
    ): CornerDetectionResult {
        val t0 = System.nanoTime()
        if (snapshot.width <= 0 || snapshot.height <= 0 ||
            snapshot.luma.size < snapshot.width * snapshot.height
        ) {
            return CornerDetectionResult(
                detectionStatus = CornerDetectionStatus.IMAGE_UNAVAILABLE,
                detectedRectangles = emptyList(),
                selectedRectangle = null,
                rejectionReason = "empty_or_invalid_snapshot",
                processingTimeMs = (System.nanoTime() - t0) / 1e6,
                backendUsed = CornerBackend.UNAVAILABLE.name,
                sessionId = snapshot.sessionId,
                sourceFrameTimestamp = snapshot.frameTimestampNs,
                imageTimestampNs = snapshot.imageTimestampNs,
                imageWidth = snapshot.width,
                imageHeight = snapshot.height,
                rotationDegrees = snapshot.rotationDegrees
            )
        }

        val rtStatus = OpenCvRuntime.ensureInitialized()
        val useOpenCv = !forcePureKotlin && rtStatus.nativeLibraryLoaded
        return try {
            if (useOpenCv) {
                detectWithOpenCv(snapshot, t0)
            } else {
                detectWithPureKotlin(snapshot, t0)
            }
        } catch (e: Throwable) {
            val totalMs = (System.nanoTime() - t0) / 1e6
            CornerDetectionResult(
                detectionStatus = CornerDetectionStatus.ERROR,
                detectedRectangles = emptyList(),
                selectedRectangle = null,
                rejectionReason = e.message ?: e.javaClass.simpleName,
                processingTimeMs = totalMs,
                backendUsed = if (useOpenCv) CornerBackend.OPENCV.name else CornerBackend.PURE_KOTLIN.name,
                sessionId = snapshot.sessionId,
                sourceFrameTimestamp = snapshot.frameTimestampNs,
                imageTimestampNs = snapshot.imageTimestampNs,
                imageWidth = snapshot.width,
                imageHeight = snapshot.height,
                rotationDegrees = snapshot.rotationDegrees,
                timings = CornerDetectionTimings(totalMs = totalMs)
            )
        }
    }

    private fun detectWithOpenCv(snapshot: RgbFrameSnapshot, t0: Long): CornerDetectionResult {
        val origW = snapshot.width
        val origH = snapshot.height
        val tPre0 = System.nanoTime()
        val (workLuma, workW, workH, scaleToOrig) = downsampleIfNeeded(snapshot.luma, origW, origH)

        val stdDev = lumaStdDev(workLuma)
        if (stdDev < MIN_LUMA_STDDEV) {
            val totalMs = (System.nanoTime() - t0) / 1e6
            return CornerDetectionResult(
                detectionStatus = CornerDetectionStatus.LOW_CONTRAST,
                detectedRectangles = emptyList(),
                selectedRectangle = null,
                rejectionReason = "luma_stddev_too_low(${"%.1f".format(stdDev)})",
                processingTimeMs = totalMs,
                backendUsed = CornerBackend.OPENCV.name,
                sessionId = snapshot.sessionId,
                sourceFrameTimestamp = snapshot.frameTimestampNs,
                imageTimestampNs = snapshot.imageTimestampNs,
                imageWidth = origW,
                imageHeight = origH,
                rotationDegrees = snapshot.rotationDegrees,
                timings = CornerDetectionTimings(
                    preprocessMs = (System.nanoTime() - tPre0) / 1e6,
                    totalMs = totalMs
                )
            )
        }

        val gray = Mat(workH, workW, CvType.CV_8UC1)
        val blurred = Mat()
        val edges = Mat()
        val dilated = Mat()
        val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))
        val hierarchy = Mat()
        val contours = ArrayList<MatOfPoint>()
        try {
            gray.put(0, 0, workLuma)
            Imgproc.GaussianBlur(gray, blurred, Size(5.0, 5.0), 0.0)
            val tPre1 = System.nanoTime()

            val median = lumaMedian(workLuma).toDouble()
            val low = max(20.0, median * 0.45)
            val high = max(low * 2.0, min(220.0, median * 1.25))
            Imgproc.Canny(blurred, edges, low, high)
            val tCanny1 = System.nanoTime()

            val edgeBytes = ByteArray(workW * workH)
            edges.get(0, 0, edgeBytes)
            val edgeMap = BooleanArray(workW * workH) { edgeBytes[it] != 0.toByte() }

            Imgproc.dilate(edges, dilated, kernel)
            Imgproc.findContours(
                dilated,
                contours,
                hierarchy,
                Imgproc.RETR_LIST,
                Imgproc.CHAIN_APPROX_SIMPLE
            )

            val accepted = ArrayList<DetectedRectangle>()
            var lastReject: String? = null
            var hadQuadCandidate = false

            for (c in contours) {
                val cArea = Imgproc.contourArea(c)
                if (cArea < workW * workH * 0.025) continue
                val pts2f = MatOfPoint2f(*c.toArray())
                val approx = MatOfPoint2f()
                try {
                    val peri = Imgproc.arcLength(pts2f, true)
                    if (peri <= 0.0) continue
                    val contourPairs = c.toArray().map { it.x.toFloat() to it.y.toFloat() }
                    for (epsFactor in doubleArrayOf(0.02, 0.03, 0.045)) {
                        Imgproc.approxPolyDP(pts2f, approx, epsFactor * peri, true)
                        val arr = approx.toArray()
                        if (arr.size == 4) {
                            hadQuadCandidate = true
                            val quad = arr.map { it.x.toFloat() to it.y.toFloat() }
                            val eval = QuadCandidateEvaluator.evaluate(
                                rawCorners = quad,
                                contourPoints = contourPairs,
                                contourArea = cArea,
                                edgeMap = edgeMap,
                                luma = workLuma,
                                imageWidth = workW,
                                imageHeight = workH,
                                scaleToOriginal = scaleToOrig,
                                sourceFrameTimestamp = snapshot.frameTimestampNs,
                                imageTimestampNs = snapshot.imageTimestampNs,
                                origWidth = origW,
                                origHeight = origH,
                                rotationDegrees = snapshot.rotationDegrees
                            )
                            if (eval.accepted && eval.rectangle != null) {
                                accepted.add(eval.rectangle)
                                break
                            } else {
                                lastReject = eval.rejectionReason
                            }
                        }
                    }
                } finally {
                    pts2f.release()
                    approx.release()
                }
            }
            val tContour1 = System.nanoTime()

            return buildFinalResult(
                accepted = accepted,
                hadQuadCandidate = hadQuadCandidate,
                lastReject = lastReject,
                t0 = t0,
                backend = CornerBackend.OPENCV.name,
                snapshot = snapshot,
                preprocessMs = (tPre1 - tPre0) / 1e6,
                cannyMs = (tCanny1 - tPre1) / 1e6,
                contourMs = (tContour1 - tCanny1) / 1e6
            )
        } finally {
            contours.forEach { it.release() }
            hierarchy.release()
            kernel.release()
            dilated.release()
            edges.release()
            blurred.release()
            gray.release()
        }
    }

    private fun detectWithPureKotlin(snapshot: RgbFrameSnapshot, t0: Long): CornerDetectionResult {
        val origW = snapshot.width
        val origH = snapshot.height
        val tPre0 = System.nanoTime()
        val (workLuma, workW, workH, scaleToOrig) = downsampleIfNeeded(snapshot.luma, origW, origH)

        val stdDev = lumaStdDev(workLuma)
        if (stdDev < MIN_LUMA_STDDEV) {
            val totalMs = (System.nanoTime() - t0) / 1e6
            return CornerDetectionResult(
                detectionStatus = CornerDetectionStatus.LOW_CONTRAST,
                detectedRectangles = emptyList(),
                selectedRectangle = null,
                rejectionReason = "luma_stddev_too_low(${"%.1f".format(stdDev)})",
                processingTimeMs = totalMs,
                backendUsed = CornerBackend.PURE_KOTLIN.name,
                sessionId = snapshot.sessionId,
                sourceFrameTimestamp = snapshot.frameTimestampNs,
                imageTimestampNs = snapshot.imageTimestampNs,
                imageWidth = origW,
                imageHeight = origH,
                rotationDegrees = snapshot.rotationDegrees,
                timings = CornerDetectionTimings(
                    preprocessMs = (System.nanoTime() - tPre0) / 1e6,
                    totalMs = totalMs
                )
            )
        }

        // 1. Gaussian blur (5x5)
        val blurred = gaussianBlur5x5(workLuma, workW, workH)
        val tPre1 = System.nanoTime()

        // 2. Canny edge detection (Sobel + NMS + Hysteresis)
        val edgeMap = cannyEdges(blurred, workW, workH)
        val tCanny1 = System.nanoTime()

        // 3. Connected components on dilated edge map to bridge 1px gaps
        val dilated = dilate3x3(edgeMap, workW, workH)
        val components = extractEdgeComponents(dilated, workW, workH)

        val accepted = ArrayList<DetectedRectangle>()
        var lastReject: String? = null
        var hadQuadCandidate = false

        for (comp in components) {
            if (comp.size < 24) continue
            val hull = convexHull(comp)
            if (hull.size < 4) continue
            val hullArea = QuadCandidateEvaluator.polygonArea(hull)
            if (hullArea < workW * workH * 0.025) continue

            val peri = closedPerimeter(hull)
            for (epsFactor in floatArrayOf(0.02f, 0.03f, 0.045f, 0.06f)) {
                val approx = approxClosedPolygon(hull, epsFactor * peri)
                if (approx.size == 4) {
                    hadQuadCandidate = true
                    val eval = QuadCandidateEvaluator.evaluate(
                        rawCorners = approx,
                        contourPoints = hull,
                        contourArea = hullArea,
                        edgeMap = edgeMap,
                        luma = workLuma,
                        imageWidth = workW,
                        imageHeight = workH,
                        scaleToOriginal = scaleToOrig,
                        sourceFrameTimestamp = snapshot.frameTimestampNs,
                        imageTimestampNs = snapshot.imageTimestampNs,
                        origWidth = origW,
                        origHeight = origH,
                        rotationDegrees = snapshot.rotationDegrees
                    )
                    if (eval.accepted && eval.rectangle != null) {
                        accepted.add(eval.rectangle)
                        break
                    } else {
                        lastReject = eval.rejectionReason
                    }
                }
            }
        }
        val tContour1 = System.nanoTime()

        return buildFinalResult(
            accepted = accepted,
            hadQuadCandidate = hadQuadCandidate,
            lastReject = lastReject,
            t0 = t0,
            backend = CornerBackend.PURE_KOTLIN.name,
            snapshot = snapshot,
            preprocessMs = (tPre1 - tPre0) / 1e6,
            cannyMs = (tCanny1 - tPre1) / 1e6,
            contourMs = (tContour1 - tCanny1) / 1e6
        )
    }

    private fun buildFinalResult(
        accepted: List<DetectedRectangle>,
        hadQuadCandidate: Boolean,
        lastReject: String?,
        t0: Long,
        backend: String,
        snapshot: RgbFrameSnapshot,
        preprocessMs: Double = 0.0,
        cannyMs: Double = 0.0,
        contourMs: Double = 0.0
    ): CornerDetectionResult {
        val deduped = deduplicateRectangles(accepted)
        val sorted = deduped.sortedByDescending { rect ->
            // Prefer higher confidence and larger box-face area over small internal shapes
            rect.confidence * 0.75 + min(1.0, rect.boundingArea / (snapshot.width.toDouble() * snapshot.height * 0.4)) * 0.25
        }
        val selected = sorted.firstOrNull()
        val status = when {
            selected != null -> CornerDetectionStatus.DETECTED
            hadQuadCandidate -> CornerDetectionStatus.REJECTED_GEOMETRY
            else -> CornerDetectionStatus.NO_CANDIDATE
        }
        val totalMs = (System.nanoTime() - t0) / 1e6
        return CornerDetectionResult(
            detectionStatus = status,
            detectedRectangles = sorted,
            selectedRectangle = selected,
            rejectionReason = if (selected != null) null else (lastReject ?: "no_quad_candidate"),
            processingTimeMs = totalMs,
            backendUsed = backend,
            sessionId = snapshot.sessionId,
            sourceFrameTimestamp = snapshot.frameTimestampNs,
            imageTimestampNs = snapshot.imageTimestampNs,
            imageWidth = snapshot.width,
            imageHeight = snapshot.height,
            rotationDegrees = snapshot.rotationDegrees,
            timings = CornerDetectionTimings(
                preprocessMs = preprocessMs,
                cannyMs = cannyMs,
                contourMs = contourMs,
                totalMs = totalMs
            )
        )
    }

    private fun deduplicateRectangles(rects: List<DetectedRectangle>): List<DetectedRectangle> {
        if (rects.size <= 1) return rects
        val out = ArrayList<DetectedRectangle>()
        for (r in rects.sortedByDescending { it.confidence }) {
            val dup = out.any { existing ->
                val dist = (0 until 4).map { i ->
                    hypot(
                        r.corners[i].x - existing.corners[i].x,
                        r.corners[i].y - existing.corners[i].y
                    )
                }.average()
                dist < max(r.imageWidth, r.imageHeight) * 0.04
            }
            if (!dup) out.add(r)
        }
        return out
    }

    private data class WorkImage(
        val luma: ByteArray,
        val width: Int,
        val height: Int,
        val scaleToOriginal: Float
    )

    private fun downsampleIfNeeded(luma: ByteArray, w: Int, h: Int): WorkImage {
        val maxDim = max(w, h)
        if (maxDim <= MAX_PROCESS_DIM) {
            return WorkImage(luma, w, h, 1f)
        }
        val scale = maxDim.toFloat() / MAX_PROCESS_DIM.toFloat()
        val nw = (w / scale).toInt().coerceAtLeast(32)
        val nh = (h / scale).toInt().coerceAtLeast(32)
        val out = ByteArray(nw * nh)
        for (y in 0 until nh) {
            val sy = (y * scale).toInt().coerceIn(0, h - 1)
            val srcRow = sy * w
            val dstRow = y * nw
            for (x in 0 until nw) {
                val sx = (x * scale).toInt().coerceIn(0, w - 1)
                out[dstRow + x] = luma[srcRow + sx]
            }
        }
        return WorkImage(out, nw, nh, scale)
    }

    private fun lumaStdDev(luma: ByteArray): Double {
        if (luma.isEmpty()) return 0.0
        var sum = 0.0
        for (b in luma) sum += (b.toInt() and 0xFF)
        val mean = sum / luma.size
        var sq = 0.0
        for (b in luma) {
            val d = (b.toInt() and 0xFF) - mean
            sq += d * d
        }
        return sqrt(sq / luma.size)
    }

    private fun lumaMedian(luma: ByteArray): Int {
        val hist = IntArray(256)
        for (b in luma) hist[b.toInt() and 0xFF]++
        val half = luma.size / 2
        var acc = 0
        for (i in 0 until 256) {
            acc += hist[i]
            if (acc >= half) return i
        }
        return 128
    }

    // --- Pure-Kotlin Canny + Contour + Hull + RDP helpers ---

    private fun gaussianBlur5x5(src: ByteArray, w: Int, h: Int): FloatArray {
        val k = intArrayOf(1, 4, 6, 4, 1)
        val tmp = FloatArray(w * h)
        val out = FloatArray(w * h)
        // Horizontal pass
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var s = 0f
                for (dx in -2..2) {
                    val nx = (x + dx).coerceIn(0, w - 1)
                    s += (src[row + nx].toInt() and 0xFF) * k[dx + 2]
                }
                tmp[row + x] = s / 16f
            }
        }
        // Vertical pass
        for (y in 0 until h) {
            for (x in 0 until w) {
                var s = 0f
                for (dy in -2..2) {
                    val ny = (y + dy).coerceIn(0, h - 1)
                    s += tmp[ny * w + x] * k[dy + 2]
                }
                out[y * w + x] = s / 16f
            }
        }
        return out
    }

    private fun cannyEdges(img: FloatArray, w: Int, h: Int): BooleanArray {
        val mag = FloatArray(w * h)
        val dir = ByteArray(w * h)
        var maxMag = 0f

        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val tl = img[(y - 1) * w + (x - 1)]
                val tc = img[(y - 1) * w + x]
                val tr = img[(y - 1) * w + (x + 1)]
                val ml = img[y * w + (x - 1)]
                val mr = img[y * w + (x + 1)]
                val bl = img[(y + 1) * w + (x - 1)]
                val bc = img[(y + 1) * w + x]
                val br = img[(y + 1) * w + (x + 1)]

                val gx = -tl + tr - 2f * ml + 2f * mr - bl + br
                val gy = -tl - 2f * tc - tr + bl + 2f * bc + br
                val m = hypot(gx, gy)
                mag[y * w + x] = m
                if (m > maxMag) maxMag = m

                var angle = atan2(gy.toDouble(), gx.toDouble()) * 180.0 / PI
                if (angle < 0) angle += 180.0
                dir[y * w + x] = when {
                    angle < 22.5 || angle >= 157.5 -> 0
                    angle < 67.5 -> 1
                    angle < 112.5 -> 2
                    else -> 3
                }.toByte()
            }
        }

        if (maxMag < 15f) return BooleanArray(w * h)

        // Non-Maximum Suppression
        val nms = FloatArray(w * h)
        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val idx = y * w + x
                val m = mag[idx]
                if (m <= 0f) continue
                val (n1, n2) = when (dir[idx].toInt()) {
                    0 -> mag[idx - 1] to mag[idx + 1]
                    1 -> mag[(y - 1) * w + (x + 1)] to mag[(y + 1) * w + (x - 1)]
                    2 -> mag[(y - 1) * w + x] to mag[(y + 1) * w + x]
                    else -> mag[(y - 1) * w + (x - 1)] to mag[(y + 1) * w + (x + 1)]
                }
                if (m >= n1 && m >= n2) nms[idx] = m
            }
        }

        val high = max(35f, maxMag * 0.22f)
        val low = high * 0.45f
        val out = BooleanArray(w * h)
        val queue = IntArray(w * h)
        var head = 0
        var tail = 0

        for (i in nms.indices) {
            if (nms[i] >= high) {
                out[i] = true
                queue[tail++] = i
            }
        }
        while (head < tail) {
            val idx = queue[head++]
            val x = idx % w
            val y = idx / w
            for (dy in -1..1) {
                val ny = y + dy
                if (ny <= 0 || ny >= h - 1) continue
                for (dx in -1..1) {
                    val nx = x + dx
                    if (nx <= 0 || nx >= w - 1) continue
                    val nIdx = ny * w + nx
                    if (!out[nIdx] && nms[nIdx] >= low) {
                        out[nIdx] = true
                        queue[tail++] = nIdx
                    }
                }
            }
        }
        return out
    }

    private fun dilate3x3(src: BooleanArray, w: Int, h: Int): BooleanArray {
        val out = BooleanArray(w * h)
        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                if (src[y * w + x]) {
                    for (dy in -1..1) {
                        val row = (y + dy) * w
                        out[row + x - 1] = true
                        out[row + x] = true
                        out[row + x + 1] = true
                    }
                }
            }
        }
        return out
    }

    private fun extractEdgeComponents(
        edges: BooleanArray,
        w: Int,
        h: Int
    ): List<List<Pair<Float, Float>>> {
        val visited = BooleanArray(w * h)
        val queue = IntArray(w * h)
        val components = ArrayList<List<Pair<Float, Float>>>()

        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val start = y * w + x
                if (!edges[start] || visited[start]) continue
                var head = 0
                var tail = 0
                visited[start] = true
                queue[tail++] = start
                val pts = ArrayList<Pair<Float, Float>>()
                while (head < tail) {
                    val cur = queue[head++]
                    val cx = cur % w
                    val cy = cur / w
                    pts.add(cx.toFloat() to cy.toFloat())
                    for (dy in -1..1) {
                        val ny = cy + dy
                        if (ny < 0 || ny >= h) continue
                        for (dx in -1..1) {
                            val nx = cx + dx
                            if (nx < 0 || nx >= w) continue
                            val nIdx = ny * w + nx
                            if (edges[nIdx] && !visited[nIdx]) {
                                visited[nIdx] = true
                                queue[tail++] = nIdx
                            }
                        }
                    }
                }
                if (pts.size >= 24) components.add(pts)
            }
        }
        return components
    }

    /** Andrew's monotone chain convex hull (returns vertices in order without duplicate endpoint). */
    private fun convexHull(points: List<Pair<Float, Float>>): List<Pair<Float, Float>> {
        if (points.size <= 3) return points
        val sorted = points.sortedWith(compareBy<Pair<Float, Float>> { it.first }.thenBy { it.second })
        fun cross(o: Pair<Float, Float>, a: Pair<Float, Float>, b: Pair<Float, Float>): Float =
            (a.first - o.first) * (b.second - o.second) - (a.second - o.second) * (b.first - o.first)

        val lower = ArrayList<Pair<Float, Float>>()
        for (p in sorted) {
            while (lower.size >= 2 && cross(lower[lower.size - 2], lower[lower.size - 1], p) <= 0f) {
                lower.removeAt(lower.size - 1)
            }
            lower.add(p)
        }
        val upper = ArrayList<Pair<Float, Float>>()
        for (i in sorted.indices.reversed()) {
            val p = sorted[i]
            while (upper.size >= 2 && cross(upper[upper.size - 2], upper[upper.size - 1], p) <= 0f) {
                upper.removeAt(upper.size - 1)
            }
            upper.add(p)
        }
        lower.removeAt(lower.size - 1)
        upper.removeAt(upper.size - 1)
        lower.addAll(upper)
        return lower
    }

    private fun closedPerimeter(poly: List<Pair<Float, Float>>): Float {
        var p = 0f
        for (i in poly.indices) {
            val a = poly[i]
            val b = poly[(i + 1) % poly.size]
            p += hypot(b.first - a.first, b.second - a.second)
        }
        return p
    }

    /** Closed-polygon Ramer-Douglas-Peucker approximation. */
    private fun approxClosedPolygon(
        poly: List<Pair<Float, Float>>,
        epsilon: Float
    ): List<Pair<Float, Float>> {
        if (poly.size <= 4) return poly
        // Find the two farthest vertices to split the closed ring cleanly
        var idxA = 0
        var idxB = poly.size / 2
        var bestDist = -1f
        for (i in poly.indices) {
            val j = (i + poly.size / 2) % poly.size
            val d = hypot(poly[i].first - poly[j].first, poly[i].second - poly[j].second)
            if (d > bestDist) {
                bestDist = d
                idxA = i
                idxB = j
            }
        }
        val half1 = ArrayList<Pair<Float, Float>>()
        var k = idxA
        while (true) {
            half1.add(poly[k])
            if (k == idxB) break
            k = (k + 1) % poly.size
        }
        val half2 = ArrayList<Pair<Float, Float>>()
        k = idxB
        while (true) {
            half2.add(poly[k])
            if (k == idxA) break
            k = (k + 1) % poly.size
        }
        val r1 = rdpOpen(half1, epsilon)
        val r2 = rdpOpen(half2, epsilon)
        val combined = ArrayList<Pair<Float, Float>>(r1.size + r2.size)
        combined.addAll(r1.dropLast(1))
        combined.addAll(r2.dropLast(1))
        return combined
    }

    private fun rdpOpen(pts: List<Pair<Float, Float>>, eps: Float): List<Pair<Float, Float>> {
        if (pts.size <= 2) return pts
        val a = pts.first()
        val b = pts.last()
        var maxDist = -1f
        var maxIdx = 0
        for (i in 1 until pts.size - 1) {
            val d = perpDist(pts[i], a, b)
            if (d > maxDist) {
                maxDist = d
                maxIdx = i
            }
        }
        return if (maxDist > eps) {
            val left = rdpOpen(pts.subList(0, maxIdx + 1), eps)
            val right = rdpOpen(pts.subList(maxIdx, pts.size), eps)
            left.dropLast(1) + right
        } else {
            listOf(a, b)
        }
    }

    private fun perpDist(p: Pair<Float, Float>, a: Pair<Float, Float>, b: Pair<Float, Float>): Float {
        val dx = b.first - a.first
        val dy = b.second - a.second
        val denom = hypot(dx, dy)
        if (denom < 1e-6f) return hypot(p.first - a.first, p.second - a.second)
        return abs(dy * p.first - dx * p.second + b.first * a.second - b.second * a.first) / denom
    }
}
