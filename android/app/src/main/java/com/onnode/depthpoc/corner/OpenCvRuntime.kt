package com.onnode.depthpoc.corner

import org.opencv.android.OpenCVLoader
import org.opencv.core.Core
import java.util.concurrent.atomic.AtomicBoolean

/**
 * PHASE 8-A.1 — Explicit one-time OpenCV Android Native runtime initializer and diagnostics.
 *
 * Guarantees:
 * - Calls [OpenCVLoader.initLocal] at most once per process (no repeated initialization).
 * - Never throws out to caller; initialization failure cannot crash the app or disturb Depth.
 * - Never reports [CornerBackend.OPENCV] unless native library loading actually succeeded.
 */
object OpenCvRuntime {

    data class Status(
        val initialized: Boolean,
        val nativeLibraryLoaded: Boolean,
        val openCvVersion: String,
        val initDurationMs: Double,
        val initError: String?,
        val activeBackend: CornerBackend
    )

    private val attempted = AtomicBoolean(false)

    @Volatile
    private var cachedStatus: Status = Status(
        initialized = false,
        nativeLibraryLoaded = false,
        openCvVersion = "N/A",
        initDurationMs = 0.0,
        initError = "not_initialized",
        activeBackend = CornerBackend.UNAVAILABLE
    )

    fun ensureInitialized(allowPureKotlinFallback: Boolean = true): Status {
        if (attempted.compareAndSet(false, true)) {
            val t0 = System.nanoTime()
            var loaded = false
            var version = "N/A"
            var err: String? = null
            try {
                loaded = OpenCVLoader.initLocal()
                if (loaded) {
                    version = try {
                        Core.VERSION
                    } catch (_: Throwable) {
                        "unknown"
                    }
                } else {
                    err = "OpenCVLoader.initLocal() returned false"
                }
            } catch (t: Throwable) {
                loaded = false
                err = "${t.javaClass.simpleName}: ${t.message ?: "native load failed"}"
            }
            val elapsedMs = (System.nanoTime() - t0) / 1e6
            val backend = when {
                loaded -> CornerBackend.OPENCV
                allowPureKotlinFallback -> CornerBackend.PURE_KOTLIN
                else -> CornerBackend.UNAVAILABLE
            }
            cachedStatus = Status(
                initialized = loaded,
                nativeLibraryLoaded = loaded,
                openCvVersion = version,
                initDurationMs = elapsedMs,
                initError = err,
                activeBackend = backend
            )
        }
        return cachedStatus
    }

    fun currentStatus(): Status = cachedStatus
}
