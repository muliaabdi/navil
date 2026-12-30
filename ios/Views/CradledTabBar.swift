import SwiftUI

/// Floating rounded pill tab bar with a smooth dynamically sliding cubic-Bezier concave cradle
/// around an elevated circular primary FAB displaying the active tab icon in white.
/// Mirrors Android's `CradledNavBarView.kt` (no dot underneath).
struct CradledTabBar: View {
    @Binding var selection: NavilTab
    let palette: NavilPalette

    @State private var indicatorPos: CGFloat = 0

    private let barHeight: CGFloat = 64
    private let barRadius: CGFloat = 32
    private let fabSize: CGFloat = 56
    private let fabGap: CGFloat = 6
    private let barHorizontalPadding: CGFloat = 24
    private let containerHeight: CGFloat = 86
    private let barBottomPad: CGFloat = 4

    var body: some View {
        GeometryReader { proxy in
            let totalWidth = proxy.size.width
            let barWidth = max(0, totalWidth - barHorizontalPadding * 2)
            let barTop = containerHeight - barHeight - barBottomPad
            let barCenterY = barTop + barHeight * 0.5 - 2
            let notchRadius = fabSize * 0.5 + fabGap
            let shoulder = notchRadius * 1.38
            let minOffset = min(barRadius + shoulder, barWidth * 0.30)
            let leftCx = barHorizontalPadding + minOffset
            let rightCx = totalWidth - barHorizontalPadding - minOffset
            let midCx = totalWidth * 0.5
            let activeCx = leftCx + (rightCx - leftCx) * min(max(indicatorPos, 0), 1)
            let fabCenterY = barTop + 38 - fabSize * 0.5

            ZStack(alignment: .topLeading) {
                CradledBarShape(
                    indicatorPos: indicatorPos,
                    barHeight: barHeight,
                    barRadius: barRadius,
                    fabSize: fabSize,
                    fabGap: fabGap,
                    horizontalInset: barHorizontalPadding,
                    bottomPad: barBottomPad
                )
                .fill(palette.surface)
                .overlay(
                    CradledBarShape(
                        indicatorPos: indicatorPos,
                        barHeight: barHeight,
                        barRadius: barRadius,
                        fabSize: fabSize,
                        fabGap: fabGap,
                        horizontalInset: barHorizontalPadding,
                        bottomPad: barBottomPad
                    )
                    .stroke(palette.border, lineWidth: 1)
                )
                .shadow(
                    color: Color.black.opacity(palette.isDark ? 0.40 : 0.14),
                    radius: 12,
                    x: 0,
                    y: 4
                )

                tabButton(tab: .home, icon: "applewatch.radiowaves.left.and.right", label: "Band")
                    .position(x: leftCx, y: barCenterY)

                tabButton(tab: .navigation, icon: "map.fill", label: "Navigate")
                    .position(x: midCx, y: barCenterY)

                tabButton(tab: .settings, icon: "gearshape.fill", label: "Settings")
                    .position(x: rightCx, y: barCenterY)

                Button {
                    select(selection)
                } label: {
                    Image(systemName: iconName(for: selection))
                        .font(.system(size: 22, weight: .semibold))
                        .foregroundStyle(Color.white)
                        .frame(width: fabSize, height: fabSize)
                        .background(palette.primary, in: Circle())
                        .shadow(
                            color: palette.primary.opacity(palette.isDark ? 0.35 : 0.30),
                            radius: 8,
                            x: 0,
                            y: 4
                        )
                }
                .buttonStyle(.plain)
                .accessibilityLabel(accessibilityLabel(for: selection))
                .position(x: activeCx, y: fabCenterY)
            }
        }
        .frame(height: containerHeight)
        .onAppear {
            indicatorPos = pos(for: selection)
        }
        .onChange(of: selection) { _, newValue in
            withAnimation(.easeInOut(duration: 0.26)) {
                indicatorPos = pos(for: newValue)
            }
        }
    }

    private func tabButton(tab: NavilTab, icon: String, label: String) -> some View {
        Button {
            select(tab)
        } label: {
            Image(systemName: icon)
                .font(.system(size: 21, weight: .medium))
                .foregroundStyle(palette.muted)
                .frame(width: 48, height: 48)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .opacity(selection == tab ? 0 : 1)
        .accessibilityLabel(label)
    }

    private func select(_ tab: NavilTab) {
        withAnimation(.easeInOut(duration: 0.26)) {
            selection = tab
            indicatorPos = pos(for: tab)
        }
    }

    private func pos(for tab: NavilTab) -> CGFloat {
        switch tab {
        case .home: return 0
        case .navigation: return 0.5
        case .settings: return 1
        }
    }

    private func iconName(for tab: NavilTab) -> String {
        switch tab {
        case .home: return "applewatch.radiowaves.left.and.right"
        case .navigation: return "map.fill"
        case .settings: return "gearshape.fill"
        }
    }

    private func accessibilityLabel(for tab: NavilTab) -> String {
        switch tab {
        case .home: return "Band"
        case .navigation: return "Navigate"
        case .settings: return "Settings"
        }
    }
}

private struct CradledBarShape: Shape {
    var indicatorPos: CGFloat
    let barHeight: CGFloat
    let barRadius: CGFloat
    let fabSize: CGFloat
    let fabGap: CGFloat
    let horizontalInset: CGFloat
    let bottomPad: CGFloat

    var animatableData: CGFloat {
        get { indicatorPos }
        set { indicatorPos = newValue }
    }

    func path(in rect: CGRect) -> Path {
        var path = Path()
        let left = rect.minX + horizontalInset
        let right = rect.maxX - horizontalInset
        let bottom = rect.maxY - bottomPad
        let top = bottom - barHeight
        let barWidth = max(0, right - left)
        let r = min(barRadius, barHeight * 0.5)

        let notchRadius = fabSize * 0.5 + fabGap
        let notchDepth = notchRadius * 0.86
        let shoulder = notchRadius * 1.38
        let minOffset = min(r + shoulder, barWidth * 0.30)
        let leftCx = left + minOffset
        let rightCx = right - minOffset
        let cx = leftCx + (rightCx - leftCx) * min(max(indicatorPos, 0), 1)

        // Clamp notch span inside flat top edge so rounded pill corners never kink.
        let flatLeft = left + r
        let flatRight = right - r
        let notchLeft = max(cx - shoulder, flatLeft)
        let notchRight = min(cx + shoulder, flatRight)

        path.move(to: CGPoint(x: flatLeft, y: top))
        if notchLeft > flatLeft {
            path.addLine(to: CGPoint(x: notchLeft, y: top))
        }
        path.addCurve(
            to: CGPoint(x: cx, y: top + notchDepth),
            control1: CGPoint(x: notchLeft + (cx - notchLeft) * 0.34, y: top),
            control2: CGPoint(x: cx - notchRadius * 0.88, y: top + notchDepth)
        )
        path.addCurve(
            to: CGPoint(x: notchRight, y: top),
            control1: CGPoint(x: cx + notchRadius * 0.88, y: top + notchDepth),
            control2: CGPoint(x: notchRight - (notchRight - cx) * 0.34, y: top)
        )
        if notchRight < flatRight {
            path.addLine(to: CGPoint(x: flatRight, y: top))
        }
        path.addQuadCurve(to: CGPoint(x: right, y: top + r), control: CGPoint(x: right, y: top))
        path.addLine(to: CGPoint(x: right, y: bottom - r))
        path.addQuadCurve(to: CGPoint(x: right - r, y: bottom), control: CGPoint(x: right, y: bottom))
        path.addLine(to: CGPoint(x: flatLeft, y: bottom))
        path.addQuadCurve(to: CGPoint(x: left, y: bottom - r), control: CGPoint(x: left, y: bottom))
        path.addLine(to: CGPoint(x: left, y: top + r))
        path.addQuadCurve(to: CGPoint(x: flatLeft, y: top), control: CGPoint(x: left, y: top))
        path.closeSubpath()
        return path
    }
}
