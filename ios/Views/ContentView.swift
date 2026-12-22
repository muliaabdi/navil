import SwiftUI

struct ContentView: View {
    var body: some View {
        TabView {
            NavigationTabView()
                .tabItem {
                    Label("Navigasi", systemImage: "map.fill")
                }

            BandSetupTabView()
                .tabItem {
                    Label("Mi Band 9", systemImage: "applewatch.radiowaves.left.and.right")
                }
        }
    }
}
