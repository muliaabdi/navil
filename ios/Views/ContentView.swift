import SwiftUI

enum NavilTab: Hashable {
    case home
    case navigation
    case settings
}

struct ContentView: View {
    @AppStorage(NavilPalette.darkModeKey) private var appDarkMode: Bool = false
    @EnvironmentObject private var navEngine: NavigationEngine
    @State private var selectedTab: NavilTab = .home

    private var palette: NavilPalette { NavilPalette(isDark: appDarkMode) }

    var body: some View {
        ZStack(alignment: .bottom) {
            TabView(selection: $selectedTab) {
                BandHomeTabView { tab in
                    selectedTab = tab
                }
                .tag(NavilTab.home)
                .toolbar(.hidden, for: .tabBar)

                NavigationTabView()
                    .tag(NavilTab.navigation)
                    .toolbar(.hidden, for: .tabBar)

                BandSetupTabView()
                    .tag(NavilTab.settings)
                    .toolbar(.hidden, for: .tabBar)
            }
            .toolbar(.hidden, for: .tabBar)

            CradledTabBar(selection: $selectedTab, palette: palette)
                .padding(.bottom, 4)
        }
        .background(palette.pageBg.ignoresSafeArea())
        .tint(palette.primary)
        .preferredColorScheme(appDarkMode ? .dark : .light)
        // Sent by the share extension: navil://share?text=...
        .onOpenURL { url in
            guard url.scheme == "navil", url.host == "share",
                  let text = URLComponents(url: url, resolvingAgainstBaseURL: false)?
                      .queryItems?.first(where: { $0.name == "text" })?.value
            else { return }
            selectedTab = .navigation
            Task { await navEngine.searchSharedPlace(text) }
        }
    }
}
