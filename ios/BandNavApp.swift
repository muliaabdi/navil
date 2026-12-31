import SwiftUI

@main
struct BandNavApp: App {
    @Environment(\.scenePhase) private var scenePhase
    @StateObject private var navEngine = NavigationEngine()
    @StateObject private var bleManager = MiBandBLEManager()
    @StateObject private var streamController = BandStreamController()

    var body: some Scene {
        WindowGroup {
            ContentView()
                .environmentObject(navEngine)
                .environmentObject(bleManager)
                .onAppear {
                    navEngine.requestLocationPermission()
                    streamController.startIfNeeded(navEngine: navEngine, bleManager: bleManager)
                }
                .onChange(of: scenePhase) { _, phase in
                    // .inactive is transient (notification shade, app switcher), so ignore it.
                    if phase != .inactive {
                        navEngine.setForeground(phase == .active)
                    }
                }
        }
    }
}
