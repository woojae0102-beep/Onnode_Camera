package com.onnode.depthpoc.measure

enum class MeasurementStatus {
    INSUFFICIENT_DEPTH,
    TRACKING_LOST,
    BOX_NOT_DETECTED,
    INSUFFICIENT_BOX_POINTS,
    PLANE_DETECTION_FAILED,
    INSUFFICIENT_VIEW_COVERAGE,
    INSUFFICIENT_SURFACE_COVERAGE,
    UNSTABLE_DIMENSIONS,
    LOW_CONFIDENCE,
    MEASUREMENT_READY,
    INTRINSICS_UNAVAILABLE,
    COORDINATE_MAPPING_FAILED,
    DEPTH_TIMESTAMP_MISMATCH,
    /** Frame or depth timestamp missing/zero — cannot verify pose sync. */
    TIMESTAMP_UNVERIFIABLE,
    CAMERA_AXIS_VALIDATION_FAILED,
    TARGET_AMBIGUOUS,
    HEIGHT_AXIS_UNRESOLVED,
    SESSION_CONTAMINATED,
    ACCUMULATING,
    /** Session invalidated (e.g. tracking lost); prior cloud must not finalize. */
    SESSION_INVALID,
    /** Internal/candidate — never a final READY from submodules. */
    CANDIDATE_ONLY
}

/**
 * Coarse measurement-session lifecycle (extends status; does not replace MeasurementStatus).
 */
enum class MeasurementSessionPhase {
    IDLE,
    COLLECTING,
    TRACKING_INVALID,
    READY,
    FAILED,
    COMPLETED
}
