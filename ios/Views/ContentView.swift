import SwiftUI

enum NavilTab: Hashable {
    case home
    case navigation
    case settings
}

struct ContentView: View {
    @State private var selectedTab: NavilTab = .home

    var body: some View {
        TabView(selection: $selectedTab) {
            BandHomeTabView { tab in
                selectedTab = tab
            }
            .tag(NavilTab.home)
            .tabItem {
                Label("Band", systemImage: "applewatch.radiowaves.left.and.right")
            }

            NavigationTabView()
                .tag(NavilTab.navigation)
                .tabItem {
                    Label("Navigasi", systemImage: "map.fill")
                }

            BandSetupTabView()
                .tag(NavilTab.settings)
                .tabItem {
                    Label("Pengaturan", systemImage: "gearshape.fill")
                }
        }
        .tint(Color(red: 0x0F / 255, green: 0x76 / 255, blue: 0x6E / 255))
    }
}
