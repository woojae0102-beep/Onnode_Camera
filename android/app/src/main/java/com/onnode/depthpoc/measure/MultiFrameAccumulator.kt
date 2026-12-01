package com.onnode.depthpoc.measure

/**
 * Accumulates world points for a single static measurement session.
 */
class MultiFrameAccumulator(
    private val maxFrames: Int = MeasurementConfig.maxFrames,
    private val maxPoints: Int = MeasurementConfig.maxAccumulatedPoints
) {
    private val frames = ArrayDeque<FrameCloud>()
    private var sessionCentroid: Point3f? = null
    var acceptedFrames: Int = 0
        private set
    var rejectedFrames: Int = 0
        private set
    var discardedOldFrames: Int = 0
        private set
    var contaminationResets: Int = 0
        private set

    data class FrameCloud(
        val frameId: Long,
        val points: List<Point3f>,
        val validDepthRatio: Float,
        val centroid: Point3f
    )

    @Synchronized
    fun clear() {
        frames.clear()
        sessionCentroid = null
        acceptedFrames = 0
        rejectedFrames = 0
        discardedOldFrames = 0
        // keep contaminationResets as diagnostic across clears if desired — reset too
        contaminationResets = 0
    }

    @Synchronized
    fun softResetKeepCounters() {
        frames.clear()
        sessionCentroid = null
        acceptedFrames = 0
    }

    @Synchronized
    fun addFrame(frameId: Long, worldPoints: List<Point3f>, validDepthRatio: Float): Boolean {
        if (worldPoints.isEmpty()) {
            rejectedFrames++
            return false
        }
        val c = centroid(worldPoints)
        val sc = sessionCentroid
        if (sc != null && c.distanceTo(sc) > MeasurementConfig.maxSessionCentroidDriftM) {
            contaminationResets++
            frames.clear()
            sessionCentroid = null
            acceptedFrames = 0
            // fall through — start new session with this frame
        }
        val deduped = voxelDedup(worldPoints, MeasurementConfig.voxelSizeM)
        frames.addLast(FrameCloud(frameId, deduped, validDepthRatio, c))
        acceptedFrames = frames.size
        while (frames.size > maxFrames) {
            frames.removeFirst()
            discardedOldFrames++
            acceptedFrames = frames.size
        }
        sessionCentroid = centroid(frames.flatMap { it.points }.ifEmpty { deduped })
        return true
    }

    @Synchronized
    fun frameCount(): Int = frames.size

    @Synchronized
    fun mergedPoints(): List<Point3f> {
        val merged = ArrayList<Point3f>(maxPoints)
        for (f in frames) {
            for (p in f.points) {
                if (merged.size >= maxPoints) return voxelDedup(merged, MeasurementConfig.voxelSizeM)
                merged.add(p)
            }
        }
        return voxelDedup(merged, MeasurementConfig.voxelSizeM)
    }

    @Synchronized
    fun averageValidRatio(): Float {
        if (frames.isEmpty()) return 0f
        return frames.map { it.validDepthRatio }.average().toFloat()
    }

    @Synchronized
    fun lastDepthWidthHint(): Pair<Int, Int>? {
        // recover from any point with u/v — not stored; caller passes dimensions
        return null
    }

    fun voxelDedup(points: List<Point3f>, voxel: Float): List<Point3f> {
        if (points.isEmpty()) return points
        val seen = HashSet<Long>()
        val out = ArrayList<Point3f>(points.size)
        val inv = 1f / voxel.coerceAtLeast(1e-4f)
        for (p in points) {
            val ix = kotlin.math.floor(p.x * inv).toLong()
            val iy = kotlin.math.floor(p.y * inv).toLong()
            val iz = kotlin.math.floor(p.z * inv).toLong()
            val key = (ix * 73856093L) xor (iy * 19349663L) xor (iz * 83492791L)
            if (seen.add(key)) out.add(p)
        }
        return out
    }

    private fun centroid(pts: List<Point3f>): Point3f {
        var sx = 0f
        var sy = 0f
        var sz = 0f
        for (p in pts) {
            sx += p.x
            sy += p.y
            sz += p.z
        }
        val n = pts.size.toFloat().coerceAtLeast(1f)
        return Point3f(sx / n, sy / n, sz / n)
    }
}
