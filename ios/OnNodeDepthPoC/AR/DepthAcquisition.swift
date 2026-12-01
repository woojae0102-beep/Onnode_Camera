import ARKit
import CoreVideo
import Foundation
import UIKit

struct CameraPoseSnapshot {
    let matrix4x4: [Float]
    let tx: Float
    let ty: Float
    let tz: Float
}

struct DepthFrameStats {
    let width: Int
    let height: Int
    let provider: String
    let timestamp: TimeInterval
    let trackingState: String
    let validPixelRatio: Float
    let processingTimeMs: Double
    let cameraPose: CameraPoseSnapshot?
    let intrinsics: (fx: Float, fy: Float, cx: Float, cy: Float, w: Int, h: Int)?
    let depthAvailable: Bool
    let errorCode: String
    let confidenceHistogram: [String: Int]?
}

struct DepthAcquisitionResult {
    let stats: DepthFrameStats
    let vizImage: UIImage?
}

/// Reads ARFrame.sceneDepth / smoothedSceneDepth via CVPixelBuffer lock/unlock.
/// Depth values are meters (Float32) per ARKit documentation.
/// sceneDepth == nil must NOT be treated as acquisition success.
enum DepthAcquisition {
    static func acquire(
        from frame: ARFrame,
        preferSmoothed: Bool
    ) -> DepthAcquisitionResult {
        let t0 = CFAbsoluteTimeGetCurrent()
        let tracking = trackingLabel(frame.camera.trackingState)
        let pose = pose(from: frame.camera.transform)
        let intr = intrinsics(from: frame)

        let depthData: ARDepthData?
        let provider: String
        if preferSmoothed, let smoothed = frame.smoothedSceneDepth {
            depthData = smoothed
            provider = "ARKIT_SMOOTHED_SCENE_DEPTH"
        } else if let scene = frame.sceneDepth {
            depthData = scene
            provider = "ARKIT_SCENE_DEPTH"
        } else if let smoothed = frame.smoothedSceneDepth {
            depthData = smoothed
            provider = "ARKIT_SMOOTHED_SCENE_DEPTH"
        } else {
            depthData = nil
            provider = "NONE"
        }

        guard let depth = depthData else {
            let ms = (CFAbsoluteTimeGetCurrent() - t0) * 1000
            return DepthAcquisitionResult(
                stats: DepthFrameStats(
                    width: 0,
                    height: 0,
                    provider: provider,
                    timestamp: frame.timestamp,
                    trackingState: tracking,
                    validPixelRatio: 0,
                    processingTimeMs: ms,
                    cameraPose: pose,
                    intrinsics: intr,
                    depthAvailable: false,
                    errorCode: "DEPTH_DATA_UNAVAILABLE",
                    confidenceHistogram: nil
                ),
                vizImage: nil
            )
        }

        let map = depth.depthMap
        CVPixelBufferLockBaseAddress(map, .readOnly)
        defer { CVPixelBufferUnlockBaseAddress(map, .readOnly) }

        let width = CVPixelBufferGetWidth(map)
        let height = CVPixelBufferGetHeight(map)
        guard let base = CVPixelBufferGetBaseAddress(map) else {
            let ms = (CFAbsoluteTimeGetCurrent() - t0) * 1000
            return DepthAcquisitionResult(
                stats: DepthFrameStats(
                    width: width,
                    height: height,
                    provider: provider,
                    timestamp: frame.timestamp,
                    trackingState: tracking,
                    validPixelRatio: 0,
                    processingTimeMs: ms,
                    cameraPose: pose,
                    intrinsics: intr,
                    depthAvailable: false,
                    errorCode: "SESSION_ERROR",
                    confidenceHistogram: nil
                ),
                vizImage: nil
            )
        }

        let ptr = base.assumingMemoryBound(to: Float32.self)
        let total = width * height
        var valid = 0
        var pixels = [UInt8](repeating: 0, count: total * 4)

        for i in 0..<total {
            let meters = ptr[i]
            let o = i * 4
            if meters.isFinite && meters > 0 {
                valid += 1
                let t = max(0, min(1, (meters - 0.2) / (4.0 - 0.2)))
                pixels[o] = UInt8((1 - t) * 255)     // B
                pixels[o + 1] = UInt8((1 - abs(t - 0.5) * 2) * 200) // G
                pixels[o + 2] = UInt8(t * 255)       // R
                pixels[o + 3] = 255
            } else {
                pixels[o] = 0x20
                pixels[o + 1] = 0x20
                pixels[o + 2] = 0x20
                pixels[o + 3] = 255
            }
        }

        var confHist: [String: Int]? = nil
        if let conf = depth.confidenceMap {
            confHist = confidenceHistogram(conf)
        }

        let ratio = total > 0 ? Float(valid) / Float(total) : 0
        let ms = (CFAbsoluteTimeGetCurrent() - t0) * 1000
        let image = imageFromBGRA(pixels: pixels, width: width, height: height)

        return DepthAcquisitionResult(
            stats: DepthFrameStats(
                width: width,
                height: height,
                provider: provider,
                timestamp: frame.timestamp,
                trackingState: tracking,
                validPixelRatio: ratio,
                processingTimeMs: ms,
                cameraPose: pose,
                intrinsics: intr,
                depthAvailable: true,
                errorCode: "NONE",
                confidenceHistogram: confHist
            ),
            vizImage: image
        )
    }

    private static func confidenceHistogram(_ buffer: CVPixelBuffer) -> [String: Int] {
        CVPixelBufferLockBaseAddress(buffer, .readOnly)
        defer { CVPixelBufferUnlockBaseAddress(buffer, .readOnly) }
        let w = CVPixelBufferGetWidth(buffer)
        let h = CVPixelBufferGetHeight(buffer)
        guard let base = CVPixelBufferGetBaseAddress(buffer) else {
            return [:]
        }
        // ARConfidenceLevel raw values typically UInt8
        let ptr = base.assumingMemoryBound(to: UInt8.self)
        var hist = ["low": 0, "medium": 0, "high": 0, "other": 0]
        for i in 0..<(w * h) {
            switch ptr[i] {
            case 0: hist["low", default: 0] += 1
            case 1: hist["medium", default: 0] += 1
            case 2: hist["high", default: 0] += 1
            default: hist["other", default: 0] += 1
            }
        }
        return hist
    }

    private static func trackingLabel(_ state: ARCamera.TrackingState) -> String {
        switch state {
        case .normal: return "TRACKING_NORMAL"
        case .limited: return "TRACKING_LIMITED"
        case .notAvailable: return "TRACKING_LOST"
        @unknown default: return "UNKNOWN"
        }
    }

    private static func pose(from transform: simd_float4x4) -> CameraPoseSnapshot {
        let c = transform.columns
        let m: [Float] = [
            c.0.x, c.0.y, c.0.z, c.0.w,
            c.1.x, c.1.y, c.1.z, c.1.w,
            c.2.x, c.2.y, c.2.z, c.2.w,
            c.3.x, c.3.y, c.3.z, c.3.w
        ]
        return CameraPoseSnapshot(matrix4x4: m, tx: c.3.x, ty: c.3.y, tz: c.3.z)
    }

    private static func intrinsics(from frame: ARFrame) -> (Float, Float, Float, Float, Int, Int) {
        let i = frame.camera.intrinsics
        let img = frame.camera.imageResolution
        return (i[0, 0], i[1, 1], i[2, 0], i[2, 1], Int(img.width), Int(img.height))
    }

    private static func imageFromBGRA(pixels: [UInt8], width: Int, height: Int) -> UIImage? {
        let data = Data(pixels)
        let cf = data as CFData
        guard let provider = CGDataProvider(data: cf) else { return nil }
        guard let cg = CGImage(
            width: width,
            height: height,
            bitsPerComponent: 8,
            bitsPerPixel: 32,
            bytesPerRow: width * 4,
            space: CGColorSpaceCreateDeviceRGB(),
            bitmapInfo: CGBitmapInfo(rawValue: CGImageAlphaInfo.premultipliedLast.rawValue),
            provider: provider,
            decode: nil,
            shouldInterpolate: false,
            intent: .defaultIntent
        ) else { return nil }
        return UIImage(cgImage: cg)
    }
}
