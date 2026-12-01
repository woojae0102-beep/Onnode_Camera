import ARKit
import SceneKit
import SwiftUI

/// Camera feed (ARSCNView) + optional depth heatmap overlay.
struct DepthPreviewView: UIViewRepresentable {
    @ObservedObject var controller: ARSessionController

    func makeUIView(context: Context) -> ARSCNView {
        let view = ARSCNView(frame: .zero)
        view.session = controller.session
        view.automaticallyUpdatesLighting = false
        view.scene = SCNScene()
        return view
    }

    func updateUIView(_ uiView: ARSCNView, context: Context) {
        // Depth overlay is drawn via SwiftUI Image in ContentView companion;
        // keep ARSCNView bound to the shared session for camera preview.
    }
}

struct DepthHeatmapOverlay: View {
    let image: UIImage?

    var body: some View {
        Group {
            if let image {
                Image(uiImage: image)
                    .resizable()
                    .opacity(0.65)
            } else {
                Color.black.opacity(0.25)
            }
        }
        .allowsHitTesting(false)
    }
}
