import SwiftUI

/// PoC-only UI. Independent from OnNode Logistics OS design system.
struct ContentView: View {
    @StateObject private var controller = ARSessionController()

    var body: some View {
        ZStack(alignment: .bottom) {
            DepthPreviewView(controller: controller)
                .ignoresSafeArea()

            DepthHeatmapOverlay(image: controller.depthImage)
                .ignoresSafeArea()

            VStack(alignment: .leading, spacing: 6) {
                Text("PHASE 2: Depth 획득 검증만. L/W/H 미계산.")
                    .font(.caption2)
                    .foregroundColor(.orange)

                Text(controller.capabilityLine)
                    .font(.system(.caption, design: .monospaced))
                Text(controller.trackingLine)
                    .font(.system(.caption, design: .monospaced))
                Text(controller.depthLine)
                    .font(.system(.caption, design: .monospaced))
                Text(controller.statsLine)
                    .font(.system(.caption, design: .monospaced))

                Button("결과 저장") {
                    controller.saveResult()
                }
                .buttonStyle(.borderedProminent)
            }
            .padding()
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Color.black.opacity(0.72))
        }
        .onAppear { controller.start() }
        .onDisappear { controller.stop() }
        .alert("저장됨", isPresented: $controller.showSavedAlert) {
            Button("OK", role: .cancel) {}
        } message: {
            Text(controller.lastSavedPath ?? "")
        }
    }
}
