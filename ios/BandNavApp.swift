import SwiftUI

@main
struct BandNavApp: App {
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
                .task {
                    await BandStreamController(navEngine: navEngine, bleManager: bleManager).run()
                }
        }
    }
}
