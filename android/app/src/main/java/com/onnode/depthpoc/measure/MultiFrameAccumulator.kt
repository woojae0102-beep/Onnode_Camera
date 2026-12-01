package com.onnode.depthpoc.measure

/**
 * Accumulates world points for a single static measurement session.
 * [mergedPoints] prefers newest frames under [maxPoints] while keeping older observations
 * via per-frame quotas + voxel dedup (avoids oldest-first fill that drops the latest frame).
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
        val cleaned = worldPoints.filter { p ->
            p.x.isFinite() && p.y.isFinite() && p.z.isFinite()
        }
        if (cleaned.isEmpty()) {
            rejectedFrames++
            return false
        }
        val c = centroid(cleaned)
        val sc = sessionCentroid
        if (sc != null && c.distanceTo(sc) > MeasurementConfig.maxSessionCentroidDriftM) {
            contaminationResets++
            frames.clear()
            sessionCentroid = null
            acceptedFrames = 0
        }
        val deduped = voxelDedup(cleaned, MeasurementConfig.voxelSizeM)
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
    fun snapshotFrameIds(): List<Long> = frames.map { it.frameId }

    /**
     * Newest-first fair merge under [maxPoints].
     * Each frame gets a base quota; leftover capacity fills from newest remaining unique voxels.
     */
    @Synchronized
    fun mergedPoints(): List<Point3f> {
        if (frames.isEmpty()) return emptyList()
        val n = frames.size
        val baseQuota = (maxPoints / n).coerceAtLeast(1)
        val seen = HashSet<Long>()
        val out = ArrayList<Point3f>(maxPoints.coerceAtMost(maxPoints))
        val inv = 1f / MeasurementConfig.voxelSizeM.coerceAtLeast(1e-4f)

        fun voxelKey(p: Point3f): Long {
            val ix = kotlin.math.floor(p.x * inv).toLong()
            val iy = kotlin.math.floor(p.y * inv).toLong()
            val iz = kotlin.math.floor(p.z * inv).toLong()
            return (ix * 73856093L) xor (iy * 19349663L) xor (iz * 83492791L)
        }

        fun tryAdd(p: Point3f): Boolean {
            if (out.size >= maxPoints) return false
            if (!p.x.isFinite() || !p.y.isFinite() || !p.z.isFinite()) return false
            val key = voxelKey(p)
            if (!seen.add(key)) return false
            out.add(p)
            return true
        }

        // Pass 1: newest → oldest, take up to baseQuota unique voxels per frame
        for (fi in frames.indices.reversed()) {
            val pts = frames.elementAt(fi).points
            var taken = 0
            for (p in pts) {
                if (taken >= baseQuota) break
                if (out.size >= maxPoints) return out
                if (tryAdd(p)) taken++
            }
        }
        // Pass 2: fill remainder newest-first
        if (out.size < maxPoints) {
            for (fi in frames.indices.reversed()) {
                for (p in frames.elementAt(fi).points) {
                    if (out.size >= maxPoints) return out
                    tryAdd(p)
                }
            }
        }
        return out
    }

    @Synchronized
    fun averageValidRatio(): Float {
        if (frames.isEmpty()) return 0f
        return frames.map { it.validDepthRatio }.average().toFloat()
    }

    fun voxelDedup(points: List<Point3f>, voxel: Float): List<Point3f> {
        if (points.isEmpty()) return points
        val seen = HashSet<Long>()
        val out = ArrayList<Point3f>(points.size)
        val inv = 1f / voxel.coerceAtLeast(1e-4f)
        for (p in points) {
            if (!p.x.isFinite() || !p.y.isFinite() || !p.z.isFinite()) continue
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
