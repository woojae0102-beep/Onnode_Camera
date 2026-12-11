package com.onnode.depthpoc.multiframe

import com.onnode.depthpoc.measure.Point3f
import kotlin.math.floor

/**
 * PHASE 8-C — Voxel Grid deduplicator with surface-label preservation, TTL eviction, and memory cap.
 *
 * Reduces redundant observations on the same surface while avoiding merging distinct confirmed
 * surfaces (e.g., TOP vs SIDE) at box corners.
 * All defaults come from [MultiFrameConfig] ([UNCALIBRATED] initial values).
 */
class VoxelDeduplicator(
    private val config: MultiFrameConfig = MultiFrameConfig()
) {
    data class VoxelKey(
        val ix: Int,
        val iy: Int,
        val iz: Int,
        val surfaceBucket: SurfaceLabel
    )

    class VoxelCell(
        val key: VoxelKey,
        var sumX: Double,
        var sumY: Double,
        var sumZ: Double,
        var hitCount: Int,
        val sourceFrames: MutableSet<Long>,
        var lastObservedTimestampNs: Long,
        var confidenceSum: Double,
        var surfaceLabel: SurfaceLabel
    ) {
        val cx: Float get() = (sumX / hitCount).toFloat()
        val cy: Float get() = (sumY / hitCount).toFloat()
        val cz: Float get() = (sumZ / hitCount).toFloat()
        val sourceFrameCount: Int get() = sourceFrames.size
        val averageConfidence: Float get() = (confidenceSum / hitCount).toFloat()

        fun toPoint3f(): Point3f = Point3f(cx, cy, cz, frameId = sourceFrames.maxOrNull() ?: 0L)
    }

    private val voxels = LinkedHashMap<VoxelKey, VoxelCell>()
    private var evictedCount: Long = 0L

    fun reset() {
        voxels.clear()
        evictedCount = 0L
    }

    fun size(): Int = voxels.size
    fun evictedVoxelCount(): Long = evictedCount

    fun insert(points: List<AccumulatedWorldPoint>, currentTimestampNs: Long): Int {
        val invSize = 1f / config.voxelSizeM
        var insertedOrUpdated = 0
        for (ap in points) {
            val p = ap.worldPosition
            val ix = floor(p.x * invSize).toInt()
            val iy = floor(p.y * invSize).toInt()
            val iz = floor(p.z * invSize).toInt()
            val key = VoxelKey(ix, iy, iz, ap.surfaceLabel)
            val existing = voxels[key]
            if (existing != null) {
                existing.sumX += p.x
                existing.sumY += p.y
                existing.sumZ += p.z
                existing.hitCount++
                existing.sourceFrames.add(ap.sourceFrameSequence)
                if (ap.sourceTimestampNs > existing.lastObservedTimestampNs) {
                    existing.lastObservedTimestampNs = ap.sourceTimestampNs
                }
                existing.confidenceSum += ap.confidence
            } else {
                voxels[key] = VoxelCell(
                    key = key,
                    sumX = p.x.toDouble(),
                    sumY = p.y.toDouble(),
                    sumZ = p.z.toDouble(),
                    hitCount = 1,
                    sourceFrames = mutableSetOf(ap.sourceFrameSequence),
                    lastObservedTimestampNs = ap.sourceTimestampNs,
                    confidenceSum = ap.confidence.toDouble(),
                    surfaceLabel = ap.surfaceLabel
                )
            }
            insertedOrUpdated++
        }

        evictExpired(currentTimestampNs)
        enforceMaxVoxels()
        return insertedOrUpdated
    }

    fun evictExpired(currentTimestampNs: Long): Int {
        if (currentTimestampNs <= 0L) return 0
        val iter = voxels.entries.iterator()
        var removed = 0
        while (iter.hasNext()) {
            val e = iter.next()
            if (currentTimestampNs - e.value.lastObservedTimestampNs > config.frameTtlNs) {
                iter.remove()
                removed++
                evictedCount++
            }
        }
        return removed
    }

    private fun enforceMaxVoxels() {
        if (voxels.size <= config.maxVoxels) return
        val excess = voxels.size - config.maxVoxels
        // Evict oldest, lowest-support voxels first while keeping high-support box structure
        val victims = voxels.values
            .sortedWith(compareBy<VoxelCell> { it.lastObservedTimestampNs }.thenBy { it.hitCount })
            .take(excess)
        for (v in victims) {
            if (voxels.remove(v.key) != null) {
                evictedCount++
            }
        }
    }

    fun snapshotCells(): List<VoxelCell> = ArrayList(voxels.values)

    fun snapshotPoints(): List<Point3f> = voxels.values.map { it.toPoint3f() }

    /** Conservative JVM heap estimate (~128 bytes per VoxelKey + VoxelCell + HashSet entry). */
    fun estimatedMemoryUsageBytes(): Long = voxels.size.toLong() * 128L
}
