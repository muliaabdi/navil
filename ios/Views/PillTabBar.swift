import SwiftUI

/// Floating pill tab bar: icon + label per tab, with a solid ink pill that slides behind
/// the active tab. Mirrors Android's `PillNavBarView.kt`.
struct PillTabBar: View {
    @Binding var selection: NavilTab
    let palette: NavilPalette

    @Namespace private var indicator

    var body: some View {
        HStack(spacing: 0) {
            tabButton(tab: .home, icon: "applewatch.radiowaves.left.and.right", label: "Band")
            tabButton(tab: .navigation, icon: "map.fill", label: "Navigate")
            tabButton(tab: .settings, icon: "gearshape.fill", label: "Settings")
        }
        .padding(8)
        .frame(height: 64)
        .background(palette.navBarFill, in: Capsule())
        .overlay(Capsule().strokeBorder(palette.navBarRing, lineWidth: 4))
        .shadow(color: Color.black.opacity(palette.isDark ? 0.40 : 0.14), radius: 12, x: 0, y: 4)
        .padding(.horizontal, 20)
        .padding(.vertical, 4)
        // Covers selection changes made outside the bar (home shortcuts, share links).
        .animation(.easeInOut(duration: 0.26), value: selection)
    }

    private func tabButton(tab: NavilTab, icon: String, label: String) -> some View {
        let isActive = selection == tab
        return Button {
            selection = tab
        } label: {
            HStack(spacing: 6) {
                Image(systemName: icon)
                    .font(.system(size: 16, weight: .semibold))
                Text(label)
                    .font(.system(size: 15, weight: .semibold))
                    .lineLimit(1)
                    .minimumScaleFactor(0.8)
            }
            .foregroundStyle(isActive ? palette.onInk : palette.ink)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background {
                if isActive {
                    Capsule()
                        .fill(palette.ink)
                        .matchedGeometryEffect(id: "activeTab", in: indicator)
                }
            }
            .contentShape(Capsule())
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(isActive ? .isSelected : [])
    }
}
