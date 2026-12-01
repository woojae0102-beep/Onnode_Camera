package com.onnode.depthpoc.ar

/**
 * Runtime capability / session states.
 * ARCore support and Depth support are tracked separately.
 */
enum class CapabilityFlag {
    ARCORE_SUPPORTED,
    ARCORE_UNSUPPORTED,
    ARCORE_INSTALL_REQUIRED,
    DEPTH_SUPPORTED,
    DEPTH_UNSUPPORTED,
    DEPTH_DATA_AVAILABLE,
    DEPTH_DATA_UNAVAILABLE,
    TRACKING_LOST,
    SESSION_ERROR
}

data class CapabilityReport(
    val flags: Set<CapabilityFlag>,
    val arCoreAvailability: String,
    val depthModeSupported: Boolean,
    val notes: String = ""
) {
    fun summaryLine(): String {
        val flagStr = flags.sortedBy { it.name }.joinToString(",") { it.name }
        return "AR=$arCoreAvailability depthSupported=$depthModeSupported [$flagStr]"
    }
}
