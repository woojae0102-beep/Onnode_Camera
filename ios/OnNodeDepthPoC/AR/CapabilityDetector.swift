import ARKit
import Foundation

enum CapabilityFlag: String, CaseIterable {
    case ARKIT_SUPPORTED
    case ARKIT_UNSUPPORTED
    case LIDAR_SUPPORTED
    case LIDAR_UNSUPPORTED
    case SCENE_DEPTH_SUPPORTED
    case SMOOTHED_DEPTH_SUPPORTED
    case DEPTH_DATA_AVAILABLE
    case DEPTH_DATA_UNAVAILABLE
    case TRACKING_LIMITED
    case TRACKING_NORMAL
    case SESSION_ERROR
}

struct CapabilityReport {
    var flags: Set<CapabilityFlag>
    var sceneDepthSupported: Bool
    var smoothedSceneDepthSupported: Bool
    var notes: String

    var summaryLine: String {
        let flagStr = flags.map(\.rawValue).sorted().joined(separator: ",")
        return "sceneDepth=\(sceneDepthSupported) smoothed=\(smoothedSceneDepthSupported) [\(flagStr)]"
    }
}

/// Distinguishes ARKit support from LiDAR Scene Depth support.
/// Never assumes Depth from iPhone model name alone.
enum CapabilityDetector {
    static func probe() -> CapabilityReport {
        var flags = Set<CapabilityFlag>()
        var notes = ""

        guard ARWorldTrackingConfiguration.isSupported else {
            flags.insert(.ARKIT_UNSUPPORTED)
            flags.insert(.LIDAR_UNSUPPORTED)
            return CapabilityReport(
                flags: flags,
                sceneDepthSupported: false,
                smoothedSceneDepthSupported: false,
                notes: "ARWorldTrackingConfiguration unsupported"
            )
        }
        flags.insert(.ARKIT_SUPPORTED)

        let scene = ARWorldTrackingConfiguration.supportsFrameSemantics(.sceneDepth)
        let smoothed = ARWorldTrackingConfiguration.supportsFrameSemantics(.smoothedSceneDepth)

        if scene {
            flags.insert(.SCENE_DEPTH_SUPPORTED)
            flags.insert(.LIDAR_SUPPORTED)
        } else {
            flags.insert(.LIDAR_UNSUPPORTED)
            notes = "sceneDepth unsupported — likely no LiDAR or OS/API limitation"
        }
        if smoothed {
            flags.insert(.SMOOTHED_DEPTH_SUPPORTED)
        }

        return CapabilityReport(
            flags: flags,
            sceneDepthSupported: scene,
            smoothedSceneDepthSupported: smoothed,
            notes: notes
        )
    }
}
