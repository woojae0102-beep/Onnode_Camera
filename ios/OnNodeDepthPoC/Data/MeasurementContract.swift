import Foundation

/// Mirrors shared/measurement_contract.json
struct MeasurementResult: Codable {
    let test_id: String
    let platform: String
    let manufacturer: String?
    let device_model: String
    let os_version: String
    let sdk_version: String?
    let depth_provider: String
    let depth_mode: String?
    let depth_supported: Bool
    let depth_available: Bool
    let depth_width: Int?
    let depth_height: Int?
    let timestamp: String
    let tracking_state: String
    let camera_pose: CameraPoseDto?
    let camera_intrinsics: CameraIntrinsicsDto?
    let valid_pixel_ratio: Float?
    let confidence_metadata: ConfidenceMetadataDto?
    let frame_acquisition_success_count: Int
    let frame_acquisition_failure_count: Int
    let processing_time_ms: Double?
    let error_code: String
    let test_condition: TestConditionDto
    let platform_capability_flags: [String: AnyCodable]?
    let lwh_computed: Bool
}

struct CameraPoseDto: Codable {
    let tx: Float
    let ty: Float
    let tz: Float
    let qx: Float?
    let qy: Float?
    let qz: Float?
    let qw: Float?
    let matrix_4x4: [Float]
}

struct CameraIntrinsicsDto: Codable {
    let fx: Float
    let fy: Float
    let cx: Float
    let cy: Float
    let image_width: Int
    let image_height: Int
}

struct ConfidenceMetadataDto: Codable {
    let platform_native: [String: AnyCodable]
    let notes: String
}

struct TestConditionDto: Codable {
    let scenario: String
    let distance_m: Double?
    let surface: String?
    let lighting: String?
    let marker_attached: Bool
    let notes: String?
}

/// Minimal type-erased Codable for nested JSON maps.
struct AnyCodable: Codable {
    let value: Any

    init(_ value: Any) { self.value = value }

    init(from decoder: Decoder) throws {
        let c = try decoder.singleValueContainer()
        if let v = try? c.decode(Bool.self) { value = v; return }
        if let v = try? c.decode(Int.self) { value = v; return }
        if let v = try? c.decode(Double.self) { value = v; return }
        if let v = try? c.decode(String.self) { value = v; return }
        if let v = try? c.decode([String: AnyCodable].self) {
            value = v.mapValues { $0.value }; return
        }
        if let v = try? c.decode([AnyCodable].self) {
            value = v.map { $0.value }; return
        }
        value = NSNull()
    }

    func encode(to encoder: Encoder) throws {
        var c = encoder.singleValueContainer()
        switch value {
        case let v as Bool: try c.encode(v)
        case let v as Int: try c.encode(v)
        case let v as Double: try c.encode(v)
        case let v as Float: try c.encode(v)
        case let v as String: try c.encode(v)
        case let v as [String: Any]:
            try c.encode(v.mapValues { AnyCodable($0) })
        case let v as [Any]:
            try c.encode(v.map { AnyCodable($0) })
        default:
            try c.encodeNil()
        }
    }
}
