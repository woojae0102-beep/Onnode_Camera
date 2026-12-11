package com.onnode.depthpoc.devicevalidation

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Frame
import com.google.ar.core.Session
import com.google.ar.core.exceptions.CameraNotAvailableException
import com.google.ar.core.exceptions.UnavailableApkTooOldException
import com.google.ar.core.exceptions.UnavailableArcoreNotInstalledException
import com.google.ar.core.exceptions.UnavailableDeviceNotCompatibleException
import com.google.ar.core.exceptions.UnavailableSdkTooOldException
import com.google.ar.core.exceptions.UnavailableUserDeclinedInstallationException
import com.onnode.depthpoc.ar.BackgroundRenderer
import java.util.concurrent.atomic.AtomicLong
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * PHASE 8-D.1 — Standalone Diagnostic ARCore Session Controller & GL Renderer.
 *
 * Completely independent of production [com.onnode.depthpoc.ar.ArCoreSessionManager] and
 * [com.onnode.depthpoc.ui.MainActivity]:
 * - Guards Camera Permission before touching ARCore Session.
 * - Handles ARCore unsupported / Play Services for AR missing / install required without crashing.
 * - Prevents duplicate Session creation across re-entry / repeated onResume.
 * - Safely handles pause / resume / close lifecycle transitions.
 * - Calls `session.update()` ONCE per GL frame and passes the live [Frame] directly to
 *   [DeviceFrameCapture] without conflicting with production DepthAcquisition.
 */
enum class DiagnosticArCoreState {
    IDLE,
    PERMISSION_REQUIRED,
    PERMISSION_DENIED,
    CHECKING_AVAILABILITY,
    ARCORE_INSTALL_REQUIRED,
    ARCORE_UNSUPPORTED,
    SESSION_READY,
    SESSION_RESUMED,
    SESSION_PAUSED,
    SESSION_ERROR,
    SESSION_CLOSED
}

enum class ArAvailabilityProbe {
    SUPPORTED_INSTALLED,
    SUPPORTED_NOT_INSTALLED,
    SUPPORTED_APK_TOO_OLD,
    UNSUPPORTED_DEVICE,
    TRANSIENT_CHECKING,
    UNKNOWN_ERROR
}

enum class ArInstallProbe {
    INSTALLED,
    INSTALL_REQUESTED,
    FAILED
}

data class DiagnosticSessionCreateResult(
    val ok: Boolean,
    val depthModeSupported: Boolean = false,
    val arCoreSessionId: Long = -1L,
    val errorCode: String = "NONE",
    val errorMessage: String? = null
)

/**
 * Abstract bridge over ARCore SDK calls so lifecycle, permission, unsupported device,
 * duplicate session prevention, pause/resume, and close can be deterministically unit-tested.
 */
interface DiagnosticArCoreBridge {
    fun hasCameraPermission(): Boolean
    fun checkArCoreAvailability(): ArAvailabilityProbe
    fun requestArCoreInstall(userRequested: Boolean): Pair<ArInstallProbe, String?>
    fun createAndConfigureSession(): DiagnosticSessionCreateResult
    fun resumeSession(): String? // null = ok, non-null = error message
    fun pauseSession()
    fun closeSession()
    fun hasActiveSession(): Boolean
}

data class DiagnosticArCoreSnapshot(
    val state: DiagnosticArCoreState,
    val cameraPermissionGranted: Boolean,
    val availability: ArAvailabilityProbe,
    val depthSupported: Boolean,
    val sessionCreatedCount: Int,
    val activeSessionId: Long,
    val lastError: String?
)

/**
 * Stateful, thread-safe ARCore lifecycle controller owned exclusively by [DeviceValidationDebugActivity].
 */
class DiagnosticArCoreSessionController(
    private val bridge: DiagnosticArCoreBridge,
    private val onStateChanged: (DiagnosticArCoreSnapshot) -> Unit = {}
) {
    @Volatile var state: DiagnosticArCoreState = DiagnosticArCoreState.IDLE
        private set
    @Volatile var lastAvailability: ArAvailabilityProbe = ArAvailabilityProbe.TRANSIENT_CHECKING
        private set
    @Volatile var depthModeSupported: Boolean = false
        private set
    @Volatile var activeSessionId: Long = -1L
        private set
    @Volatile var lastError: String? = null
        private set

    private var installRequestedOnce = false
    private var sessionCreatedCount = 0
    private var permissionExplicitlyDenied = false

    fun snapshot(): DiagnosticArCoreSnapshot = DiagnosticArCoreSnapshot(
        state = state,
        cameraPermissionGranted = bridge.hasCameraPermission(),
        availability = lastAvailability,
        depthSupported = depthModeSupported,
        sessionCreatedCount = sessionCreatedCount,
        activeSessionId = activeSessionId,
        lastError = lastError
    )

    @Synchronized
    fun onCameraPermissionResult(granted: Boolean): DiagnosticArCoreSnapshot {
        if (!granted) {
            permissionExplicitlyDenied = true
            state = DiagnosticArCoreState.PERMISSION_DENIED
            lastError = "Camera permission denied by user; tap 'Request Camera Permission' to retry."
            val snap = snapshot()
            onStateChanged(snap)
            return snap
        }
        permissionExplicitlyDenied = false
        lastError = null
        return onResume()
    }

    @Synchronized
    fun onResume(): DiagnosticArCoreSnapshot {
        if (!bridge.hasCameraPermission()) {
            state = if (permissionExplicitlyDenied) {
                DiagnosticArCoreState.PERMISSION_DENIED
            } else {
                DiagnosticArCoreState.PERMISSION_REQUIRED
            }
            val snap = snapshot()
            onStateChanged(snap)
            return snap
        }

        // Prevent duplicate session creation if an active session already exists
        if (bridge.hasActiveSession()) {
            val resumeErr = bridge.resumeSession()
            if (resumeErr != null) {
                state = DiagnosticArCoreState.SESSION_ERROR
                lastError = resumeErr
            } else {
                state = DiagnosticArCoreState.SESSION_RESUMED
                lastError = null
            }
            val snap = snapshot()
            onStateChanged(snap)
            return snap
        }

        // Probe ARCore availability
        val avail = bridge.checkArCoreAvailability()
        lastAvailability = avail
        when (avail) {
            ArAvailabilityProbe.TRANSIENT_CHECKING -> {
                state = DiagnosticArCoreState.CHECKING_AVAILABILITY
                lastError = "Checking Google Play Services for AR availability..."
                val snap = snapshot()
                onStateChanged(snap)
                return snap
            }
            ArAvailabilityProbe.UNSUPPORTED_DEVICE -> {
                state = DiagnosticArCoreState.ARCORE_UNSUPPORTED
                lastError = "ARCore is not supported on this device."
                val snap = snapshot()
                onStateChanged(snap)
                return snap
            }
            ArAvailabilityProbe.UNKNOWN_ERROR -> {
                state = DiagnosticArCoreState.SESSION_ERROR
                lastError = "Unable to query ARCore availability."
                val snap = snapshot()
                onStateChanged(snap)
                return snap
            }
            ArAvailabilityProbe.SUPPORTED_NOT_INSTALLED,
            ArAvailabilityProbe.SUPPORTED_APK_TOO_OLD,
            ArAvailabilityProbe.SUPPORTED_INSTALLED -> {
                val (installStatus, installErr) = bridge.requestArCoreInstall(!installRequestedOnce)
                when (installStatus) {
                    ArInstallProbe.INSTALL_REQUESTED -> {
                        installRequestedOnce = true
                        state = DiagnosticArCoreState.ARCORE_INSTALL_REQUIRED
                        lastError = "Google Play Services for AR install/update requested."
                        val snap = snapshot()
                        onStateChanged(snap)
                        return snap
                    }
                    ArInstallProbe.FAILED -> {
                        state = DiagnosticArCoreState.ARCORE_INSTALL_REQUIRED
                        lastError = installErr ?: "Google Play Services for AR install failed."
                        val snap = snapshot()
                        onStateChanged(snap)
                        return snap
                    }
                    ArInstallProbe.INSTALLED -> Unit
                }
            }
        }

        // Create and configure independent diagnostic Session once
        val createRes = bridge.createAndConfigureSession()
        if (!createRes.ok) {
            state = DiagnosticArCoreState.SESSION_ERROR
            depthModeSupported = false
            lastError = "${createRes.errorCode}: ${createRes.errorMessage ?: "Session creation failed"}"
            val snap = snapshot()
            onStateChanged(snap)
            return snap
        }

        sessionCreatedCount++
        depthModeSupported = createRes.depthModeSupported
        activeSessionId = createRes.arCoreSessionId
        state = DiagnosticArCoreState.SESSION_READY

        val resumeErr = bridge.resumeSession()
        if (resumeErr != null) {
            state = DiagnosticArCoreState.SESSION_ERROR
            lastError = resumeErr
        } else {
            state = DiagnosticArCoreState.SESSION_RESUMED
            lastError = null
        }
        val snap = snapshot()
        onStateChanged(snap)
        return snap
    }

    @Synchronized
    fun onPause(): DiagnosticArCoreSnapshot {
        if (bridge.hasActiveSession()) {
            bridge.pauseSession()
            state = DiagnosticArCoreState.SESSION_PAUSED
        }
        val snap = snapshot()
        onStateChanged(snap)
        return snap
    }

    @Synchronized
    fun onDestroy(): DiagnosticArCoreSnapshot {
        if (bridge.hasActiveSession()) {
            bridge.closeSession()
        }
        activeSessionId = -1L
        depthModeSupported = false
        state = DiagnosticArCoreState.SESSION_CLOSED
        val snap = snapshot()
        onStateChanged(snap)
        return snap
    }
}

/**
 * Real Android/ARCore SDK bridge + GLSurfaceView.Renderer owned solely by [DeviceValidationDebugActivity].
 */
class AndroidDiagnosticArCoreBridge(
    private val activity: Activity,
    private val onLiveFrame: (Frame, Long) -> Unit,
    private val onRuntimeError: (String) -> Unit
) : DiagnosticArCoreBridge, GLSurfaceView.Renderer {

    companion object {
        private const val TAG = "Phase8D1ArBridge"
        private val sessionIdSeq = AtomicLong(1000L)
    }

    private val lock = Any()
    @Volatile private var session: Session? = null
    @Volatile private var currentSessionId: Long = -1L
    @Volatile private var isResumed: Boolean = false
    @Volatile private var viewportWidth: Int = 0
    @Volatile private var viewportHeight: Int = 0
    private val backgroundRenderer = BackgroundRenderer()

    override fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(activity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    override fun checkArCoreAvailability(): ArAvailabilityProbe {
        return try {
            when (ArCoreApk.getInstance().checkAvailability(activity)) {
                ArCoreApk.Availability.SUPPORTED_INSTALLED -> ArAvailabilityProbe.SUPPORTED_INSTALLED
                ArCoreApk.Availability.SUPPORTED_NOT_INSTALLED -> ArAvailabilityProbe.SUPPORTED_NOT_INSTALLED
                ArCoreApk.Availability.SUPPORTED_APK_TOO_OLD -> ArAvailabilityProbe.SUPPORTED_APK_TOO_OLD
                ArCoreApk.Availability.UNSUPPORTED_DEVICE_NOT_CAPABLE -> ArAvailabilityProbe.UNSUPPORTED_DEVICE
                ArCoreApk.Availability.UNKNOWN_CHECKING -> ArAvailabilityProbe.TRANSIENT_CHECKING
                else -> ArAvailabilityProbe.UNKNOWN_ERROR
            }
        } catch (e: Exception) {
            Log.e(TAG, "checkAvailability failed", e)
            ArAvailabilityProbe.UNKNOWN_ERROR
        }
    }

    override fun requestArCoreInstall(userRequested: Boolean): Pair<ArInstallProbe, String?> {
        return try {
            when (ArCoreApk.getInstance().requestInstall(activity, userRequested)) {
                ArCoreApk.InstallStatus.INSTALLED -> ArInstallProbe.INSTALLED to null
                ArCoreApk.InstallStatus.INSTALL_REQUESTED -> ArInstallProbe.INSTALL_REQUESTED to null
            }
        } catch (e: UnavailableUserDeclinedInstallationException) {
            ArInstallProbe.FAILED to "User declined Google Play Services for AR install"
        } catch (e: UnavailableDeviceNotCompatibleException) {
            ArInstallProbe.FAILED to "Device is incompatible with ARCore"
        } catch (e: UnavailableArcoreNotInstalledException) {
            ArInstallProbe.FAILED to "Google Play Services for AR is not installed"
        } catch (e: UnavailableApkTooOldException) {
            ArInstallProbe.FAILED to "Please update Google Play Services for AR"
        } catch (e: UnavailableSdkTooOldException) {
            ArInstallProbe.FAILED to "App ARCore SDK is too old"
        } catch (e: Exception) {
            ArInstallProbe.FAILED to (e.message ?: e.javaClass.simpleName)
        }
    }

    override fun createAndConfigureSession(): DiagnosticSessionCreateResult {
        synchronized(lock) {
            if (session != null) {
                return DiagnosticSessionCreateResult(
                    ok = true,
                    depthModeSupported = try {
                        session!!.isDepthModeSupported(Config.DepthMode.AUTOMATIC)
                    } catch (_: Exception) {
                        false
                    },
                    arCoreSessionId = currentSessionId
                )
            }
            return try {
                val s = Session(activity)
                val cfg = Config(s)
                val depthSupported = s.isDepthModeSupported(Config.DepthMode.AUTOMATIC)
                cfg.depthMode = if (depthSupported) Config.DepthMode.AUTOMATIC else Config.DepthMode.DISABLED
                cfg.updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                s.configure(cfg)
                session = s
                currentSessionId = sessionIdSeq.incrementAndGet()
                DiagnosticSessionCreateResult(
                    ok = true,
                    depthModeSupported = depthSupported,
                    arCoreSessionId = currentSessionId
                )
            } catch (e: Exception) {
                Log.e(TAG, "Session creation failed", e)
                DiagnosticSessionCreateResult(
                    ok = false,
                    depthModeSupported = false,
                    arCoreSessionId = -1L,
                    errorCode = e.javaClass.simpleName,
                    errorMessage = e.message ?: "ARCore session error"
                )
            }
        }
    }

    override fun resumeSession(): String? {
        synchronized(lock) {
            val s = session ?: return "Session is null"
            return try {
                s.resume()
                isResumed = true
                null
            } catch (e: CameraNotAvailableException) {
                isResumed = false
                "CameraNotAvailable: ${e.message}"
            } catch (e: Exception) {
                isResumed = false
                "${e.javaClass.simpleName}: ${e.message}"
            }
        }
    }

    override fun pauseSession() {
        synchronized(lock) {
            isResumed = false
            try {
                session?.pause()
            } catch (e: Exception) {
                Log.w(TAG, "session.pause() error", e)
            }
        }
    }

    override fun closeSession() {
        synchronized(lock) {
            isResumed = false
            try {
                session?.close()
            } catch (e: Exception) {
                Log.w(TAG, "session.close() error", e)
            } finally {
                session = null
                currentSessionId = -1L
            }
        }
    }

    override fun hasActiveSession(): Boolean = session != null

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0.06f, 0.08f, 0.1f, 1f)
        backgroundRenderer.createOnGlThread()
        backgroundRenderer.lastError?.let { onRuntimeError("GL BackgroundRenderer: $it") }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewportWidth = width
        viewportHeight = height
        GLES20.glViewport(0, 0, width, height)
        synchronized(lock) {
            @Suppress("DEPRECATION")
            val rot = try { activity.windowManager.defaultDisplay.rotation } catch (_: Exception) { 0 }
            try {
                session?.setDisplayGeometry(rot, width, height)
            } catch (_: Exception) {}
        }
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        val s: Session
        val sid: Long
        synchronized(lock) {
            val cur = session
            if (cur == null || !isResumed) return
            s = cur
            sid = currentSessionId
        }
        try {
            val tex = backgroundRenderer.cameraTextureId()
            if (tex >= 0) {
                s.setCameraTextureName(tex)
            }
            if (viewportWidth > 0 && viewportHeight > 0) {
                @Suppress("DEPRECATION")
                val rot = try { activity.windowManager.defaultDisplay.rotation } catch (_: Exception) { 0 }
                s.setDisplayGeometry(rot, viewportWidth, viewportHeight)
            }
            val frame = s.update()
            backgroundRenderer.draw(frame)
            onLiveFrame(frame, sid)
        } catch (e: CameraNotAvailableException) {
            onRuntimeError("CameraNotAvailable in onDrawFrame: ${e.message}")
        } catch (e: Exception) {
            onRuntimeError("ARCore frame update error: ${e.message ?: e.javaClass.simpleName}")
        }
    }
}
