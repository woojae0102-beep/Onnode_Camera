import ARKit
import Combine
import Foundation
import UIKit

@MainActor
final class ARSessionController: NSObject, ObservableObject, ARSessionDelegate {
    @Published var capabilityLine = "capability: —"
    @Published var trackingLine = "tracking: —"
    @Published var depthLine = "depth: —"
    @Published var statsLine = "stats: —"
    @Published var depthImage: UIImage?
    @Published var showSavedAlert = false
    @Published var lastSavedPath: String?

    let session = ARSession()
    private(set) var capability: CapabilityReport?
    private(set) var lastStats: DepthFrameStats?
    private(set) var successCount = 0
    private(set) var failureCount = 0
    private var preferSmoothed = true
    private var frameCounter = 0

    func start() {
        let report = CapabilityDetector.probe()
        capability = report
        capabilityLine = "capability: \(report.summaryLine)"

        guard report.flags.contains(.ARKIT_SUPPORTED) else {
            depthLine = "depth: ARKIT_UNSUPPORTED"
            return
        }

        let config = ARWorldTrackingConfiguration()
        config.planeDetection = []

        if report.sceneDepthSupported {
            config.frameSemantics.insert(.sceneDepth)
        }
        if report.smoothedSceneDepthSupported {
            config.frameSemantics.insert(.smoothedSceneDepth)
        }

        if !report.sceneDepthSupported && !report.smoothedSceneDepthSupported {
            depthLine = "depth: SCENE_DEPTH_UNSUPPORTED (ARKit OK, LiDAR/SceneDepth 없음)"
        }

        session.delegate = self
        session.run(config, options: [.resetTracking, .removeExistingAnchors])
    }

    func stop() {
        session.pause()
    }

    func saveResult() {
        let writer = MeasurementResultWriter()
        let result = writer.build(
            stats: lastStats,
            capability: capability,
            successCount: successCount,
            failureCount: failureCount,
            scenario: "CAPABILITY_PROBE",
            notes: "Saved from iOS PoC. marker_attached=false. lwh_computed=false."
        )
        if let url = writer.writeToDocuments(result) {
            lastSavedPath = url.path
            showSavedAlert = true
        }
    }

    nonisolated func session(_ session: ARSession, didUpdate frame: ARFrame) {
        Task { @MainActor in
            self.handle(frame: frame)
        }
    }

    nonisolated func session(_ session: ARSession, didFailWithError error: Error) {
        Task { @MainActor in
            self.depthLine = "depth: SESSION_ERROR \(error.localizedDescription)"
            self.failureCount += 1
        }
    }

    private func handle(frame: ARFrame) {
        frameCounter += 1
        // Sample every other frame to reduce CPU on long runs
        guard frameCounter % 2 == 0 else { return }

        let result = DepthAcquisition.acquire(from: frame, preferSmoothed: preferSmoothed)
        lastStats = result.stats
        if result.stats.depthAvailable {
            successCount += 1
        } else {
            failureCount += 1
        }

        trackingLine = "tracking: \(result.stats.trackingState)"
        if result.stats.depthAvailable {
            depthLine = String(
                format: "depth: OK %@ %dx%d valid=%.3f",
                result.stats.provider,
                result.stats.width,
                result.stats.height,
                result.stats.validPixelRatio
            )
            depthImage = result.vizImage
        } else {
            depthLine = "depth: UNAVAILABLE err=\(result.stats.errorCode)"
        }
        statsLine = String(
            format: "stats: ok=%d fail=%d ms=%.1f",
            successCount,
            failureCount,
            result.stats.processingTimeMs
        )
    }
}
