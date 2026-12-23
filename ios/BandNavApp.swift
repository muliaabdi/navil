import SwiftUI

@main
struct BandNavApp: App {
    @Environment(\.scenePhase) private var scenePhase
    @StateObject private var navEngine = NavigationEngine()
    @StateObject private var bleManager = MiBandBLEManager()

    var body: some Scene {
        WindowGroup {
            ContentView()
                .environmentObject(navEngine)
                .environmentObject(bleManager)
                .onAppear {
                    navEngine.requestLocationPermission()
                }
                .onChange(of: scenePhase) { _, phase in
                    // .inactive is transient (notification shade, app switcher), so ignore it.
                    if phase != .inactive {
                        navEngine.setForeground(phase == .active)
                    }
                }
                .task {
                    await BandStreamController(navEngine: navEngine, bleManager: bleManager).run()
                }
        }
    }
}
