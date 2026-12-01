import Foundation
import UIKit

final class MeasurementResultWriter {
    func build(
        stats: DepthFrameStats?,
        capability: CapabilityReport?,
        successCount: Int,
        failureCount: Int,
        scenario: String,
        notes: String?
    ) -> MeasurementResult {
        let depthSupported = (capability?.sceneDepthSupported == true) ||
            (capability?.smoothedSceneDepthSupported == true)
        let provider = stats?.provider ?? (depthSupported ? "ARKIT_SCENE_DEPTH" : "NONE")

        var pose: CameraPoseDto? = nil
        if let p = stats?.cameraPose {
            pose = CameraPoseDto(
                tx: p.tx, ty: p.ty, tz: p.tz,
                qx: nil, qy: nil, qz: nil, qw: nil,
                matrix_4x4: p.matrix4x4
            )
        }

        var intr: CameraIntrinsicsDto? = nil
        if let i = stats?.intrinsics {
            intr = CameraIntrinsicsDto(
                fx: i.fx, fy: i.fy, cx: i.cx, cy: i.cy,
                image_width: i.w, image_height: i.h
            )
        }

        var native: [String: AnyCodable] = [:]
        if let hist = stats?.confidenceHistogram {
            native["confidence_histogram"] = AnyCodable(hist)
        }
        native["notes_unit"] = AnyCodable("ARKit depthMap values are meters (Float32)")

        let flags = capability?.flags.map(\.rawValue) ?? []

        return MeasurementResult(
            test_id: "ios-\(UUID().uuidString)",
            platform: "IOS",
            manufacturer: "Apple",
            device_model: UIDevice.current.model + " / " + deviceModelIdentifier(),
            os_version: "iOS \(UIDevice.current.systemVersion)",
            sdk_version: "ARKit",
            depth_provider: provider,
            depth_mode: depthModeString(capability),
            depth_supported: depthSupported,
            depth_available: stats?.depthAvailable ?? false,
            depth_width: (stats?.width ?? 0) > 0 ? stats?.width : nil,
            depth_height: (stats?.height ?? 0) > 0 ? stats?.height : nil,
            timestamp: isoNow(),
            tracking_state: stats?.trackingState ?? "UNKNOWN",
            camera_pose: pose,
            camera_intrinsics: intr,
            valid_pixel_ratio: stats?.validPixelRatio,
            confidence_metadata: ConfidenceMetadataDto(
                platform_native: native,
                notes: "iOS native confidenceMap histogram only. Do not equate with Android raw depth confidence."
            ),
            frame_acquisition_success_count: successCount,
            frame_acquisition_failure_count: failureCount,
            processing_time_ms: stats?.processingTimeMs,
            error_code: stats?.errorCode ?? "NONE",
            test_condition: TestConditionDto(
                scenario: scenario,
                distance_m: nil,
                surface: nil,
                lighting: nil,
                marker_attached: false,
                notes: notes ?? capability?.notes
            ),
            platform_capability_flags: [
                "flags": AnyCodable(flags),
                "scene_depth_supported": AnyCodable(capability?.sceneDepthSupported ?? false),
                "smoothed_scene_depth_supported": AnyCodable(capability?.smoothedSceneDepthSupported ?? false)
            ],
            lwh_computed: false
        )
    }

    func writeToDocuments(_ result: MeasurementResult) -> URL? {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
        guard let data = try? encoder.encode(result) else { return nil }
        let dir = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first!
        let outDir = dir.appendingPathComponent("test-results", isDirectory: true)
        try? FileManager.default.createDirectory(at: outDir, withIntermediateDirectories: true)
        let url = outDir.appendingPathComponent("\(result.test_id).json")
        do {
            try data.write(to: url)
            return url
        } catch {
            return nil
        }
    }

    private func depthModeString(_ c: CapabilityReport?) -> String {
        guard let c else { return "DISABLED" }
        var parts: [String] = []
        if c.sceneDepthSupported { parts.append("sceneDepth") }
        if c.smoothedSceneDepthSupported { parts.append("smoothedSceneDepth") }
        return parts.isEmpty ? "DISABLED" : parts.joined(separator: "+")
    }

    private func isoNow() -> String {
        let f = ISO8601DateFormatter()
        f.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        return f.string(from: Date())
    }

    private func deviceModelIdentifier() -> String {
        var systemInfo = utsname()
        uname(&systemInfo)
        let mirror = Mirror(reflecting: systemInfo.machine)
        let identifier = mirror.children.reduce("") { id, element in
            guard let value = element.value as? Int8, value != 0 else { return id }
            return id + String(UnicodeScalar(UInt8(value)))
        }
        return identifier
    }
}
