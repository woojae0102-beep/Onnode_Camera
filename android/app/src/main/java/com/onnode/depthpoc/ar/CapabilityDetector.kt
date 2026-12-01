package com.onnode.depthpoc.ar

import android.content.Context
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Session
import com.google.ar.core.exceptions.UnavailableException

/**
 * Distinguishes ARCore support from Depth API support.
 * Never assumes Depth from device model name alone.
 */
object CapabilityDetector {

    fun checkArCoreAvailability(context: Context): Pair<ArCoreApk.Availability, Set<CapabilityFlag>> {
        val availability = ArCoreApk.getInstance().checkAvailability(context)
        val flags = mutableSetOf<CapabilityFlag>()
        when {
            availability.isSupported -> flags += CapabilityFlag.ARCORE_SUPPORTED
            availability.isTransient -> flags += CapabilityFlag.ARCORE_INSTALL_REQUIRED
            availability == ArCoreApk.Availability.UNSUPPORTED_DEVICE_NOT_CAPABLE ->
                flags += CapabilityFlag.ARCORE_UNSUPPORTED
            availability == ArCoreApk.Availability.SUPPORTED_APK_TOO_OLD ||
                availability == ArCoreApk.Availability.SUPPORTED_NOT_INSTALLED ->
                flags += CapabilityFlag.ARCORE_INSTALL_REQUIRED
            else -> flags += CapabilityFlag.ARCORE_UNSUPPORTED
        }
        return availability to flags
    }

    /**
     * Must be called with a live [Session]. Uses
     * session.isDepthModeSupported(Config.DepthMode.AUTOMATIC).
     */
    fun checkDepthSupport(session: Session): Boolean {
        return session.isDepthModeSupported(Config.DepthMode.AUTOMATIC)
    }

    fun buildReport(context: Context, session: Session?): CapabilityReport {
        val (availability, baseFlags) = checkArCoreAvailability(context)
        val flags = baseFlags.toMutableSet()
        var depthSupported = false
        var notes = ""

        if (session != null) {
            try {
                depthSupported = checkDepthSupport(session)
                flags += if (depthSupported) {
                    CapabilityFlag.DEPTH_SUPPORTED
                } else {
                    CapabilityFlag.DEPTH_UNSUPPORTED
                }
            } catch (e: UnavailableException) {
                flags += CapabilityFlag.SESSION_ERROR
                notes = e.message ?: "UnavailableException"
            } catch (e: Exception) {
                flags += CapabilityFlag.SESSION_ERROR
                notes = e.message ?: e.javaClass.simpleName
            }
        } else if (CapabilityFlag.ARCORE_SUPPORTED !in flags &&
            CapabilityFlag.ARCORE_INSTALL_REQUIRED !in flags
        ) {
            flags += CapabilityFlag.DEPTH_UNSUPPORTED
            notes = "No session; depth probe skipped"
        }

        return CapabilityReport(
            flags = flags,
            arCoreAvailability = availability.name,
            depthModeSupported = depthSupported,
            notes = notes
        )
    }
}
