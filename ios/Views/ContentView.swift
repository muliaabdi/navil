import SwiftUI

enum NavilTab: Hashable {
    case home
    case navigation
    case settings
}

struct ContentView: View {
    @AppStorage("app_dark_mode") private var appDarkMode: Bool = false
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
                    Label("Navigate", systemImage: "map.fill")
                }

            BandSetupTabView()
                .tag(NavilTab.settings)
                .tabItem {
                    Label("Settings", systemImage: "gearshape.fill")
                }
        }
        .tint(Color(red: 0x0F / 255, green: 0x76 / 255, blue: 0x6E / 255))
        .preferredColorScheme(appDarkMode ? .dark : .light)
    }
}
