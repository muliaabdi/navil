import SwiftUI

/// App colors matching Android's values/colors.xml and values-night/colors.xml.
struct NavilPalette {
    static let darkModeKey = "app_dark_mode"

    let isDark: Bool

    var pageBg: Color { pick(dark: 0x09090B, light: 0xF3F4F6) }
    var surface: Color { pick(dark: 0x151518, light: 0xFFFFFF) }
    var surfaceMuted: Color { pick(dark: 0x1E1E22, light: 0xEBECEF) }
    var border: Color { pick(dark: 0x27272A, light: 0xE5E7EB) }
    var ink: Color { pick(dark: 0xF4F4F5, light: 0x0B0B0D) }
    var onInk: Color { pick(dark: 0x09090B, light: 0xFFFFFF) }
    var muted: Color { pick(dark: 0xA1A1AA, light: 0x6B7280) }

    var navBarFill: Color { pick(dark: 0x151518, light: 0xF4F4F5) }
    var navBarRing: Color { pick(dark: 0x27272A, light: 0xFFFFFF) }

    var primary: Color { pick(dark: 0x3B82F6, light: 0x1668F3) }
    var onPrimary: Color { Color.white }
    var primarySoft: Color { pick(dark: 0x10203F, light: 0xEBF2FF) }
    var turnBannerBg: Color { Color(hex: 0x0B0B0D) }
    var onTurnBanner: Color { Color.white }
    var success: Color { pick(dark: 0x22C55E, light: 0x16A34A) }
    var onSuccess: Color { pick(dark: 0x09090B, light: 0xFFFFFF) }
    var successSoft: Color { pick(dark: 0x102E1C, light: 0xDCFCE7) }
    var warning: Color { pick(dark: 0xFB923C, light: 0xF97316) }
    var warningSoft: Color { pick(dark: 0x2A1B10, light: 0xFFF7ED) }

    /// High-contrast active mode/filter pill colors for both light and dark modes.
    var activeModePillBg: Color { pick(dark: 0xF4F4F5, light: 0x0B0B0D) }
    var activeModePillFg: Color { pick(dark: 0x0B0B0D, light: 0xFFFFFF) }

    /// Legacy aliases kept so existing views compile unchanged.
    var teal: Color { primary }
    var tealSoft: Color { primarySoft }
    var onTeal: Color { onPrimary }

    var danger: Color { Color(hex: 0xDC2626) }
    var dangerText: Color { pick(dark: 0xF87171, light: 0xB91C1C) }
    var dangerSoft: Color { pick(dark: 0x2B1416, light: 0xFEF2F2) }

    /// Colors of the on-screen band mock, kept dark in both themes.
    static let bandBg = Color(hex: 0x09090B)
    static let bandCard = Color(hex: 0x18181B)
    static let bandMint = Color(hex: 0x5EEAD4)

    private func pick(dark: UInt32, light: UInt32) -> Color {
        Color(hex: isDark ? dark : light)
    }
}

enum NavilRadius {
    static let control: CGFloat = 16
    static let card: CGFloat = 24
    static let pill: CGFloat = 999
    static let sheet: CGFloat = 28
}

enum NavilLayout {
    /// Bottom scroll/sheet clearance for floating PillTabBar (bar height 64 plus breathing room).
    static let tabBarClearance: CGFloat = 90
}

struct NavilHairline: View {
    let palette: NavilPalette

    var body: some View {
        Rectangle()
            .fill(palette.border)
            .frame(height: 0.5)
    }
}

struct NavilSectionHeader: View {
    let title: String
    let palette: NavilPalette
    var trailing: String? = nil

    var body: some View {
        HStack(alignment: .firstTextBaseline) {
            Text(title)
                .font(.footnote.weight(.semibold))
                .foregroundStyle(palette.muted)
            Spacer()
            if let trailing {
                Text(trailing)
                    .font(.caption.monospacedDigit())
                    .foregroundStyle(palette.muted)
            }
        }
        .padding(.horizontal, 4)
        .padding(.top, 4)
    }
}

struct NavilRow<Content: View>: View {
    let palette: NavilPalette
    var showsDivider: Bool = true
    @ViewBuilder let content: () -> Content

    var body: some View {
        VStack(spacing: 0) {
            content()
                .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
                .padding(.vertical, 8)
            if showsDivider {
                NavilHairline(palette: palette)
            }
        }
    }
}

struct NavilCardModifier: ViewModifier {
    let palette: NavilPalette
    var muted: Bool = false
    var bordered: Bool = true
    var elevated: Bool = false

    func body(content: Content) -> some View {
        content
            .background(
                muted ? palette.surfaceMuted : palette.surface,
                in: RoundedRectangle(cornerRadius: NavilRadius.card, style: .continuous)
            )
            .overlay {
                if bordered {
                    RoundedRectangle(cornerRadius: NavilRadius.card, style: .continuous)
                        .stroke(palette.border, lineWidth: 1)
                }
            }
            .shadow(
                color: elevated ? Color.black.opacity(palette.isDark ? 0.35 : 0.10) : .clear,
                radius: elevated ? 10 : 0,
                x: 0,
                y: elevated ? 4 : 0
            )
    }
}

extension View {
    func navilCard(
        palette: NavilPalette,
        muted: Bool = false,
        bordered: Bool = true,
        elevated: Bool = false
    ) -> some View {
        modifier(NavilCardModifier(palette: palette, muted: muted, bordered: bordered, elevated: elevated))
    }
}

struct NavilPrimaryButtonStyle: ButtonStyle {
    let palette: NavilPalette
    var compact: Bool = false

    func makeBody(configuration: Configuration) -> some View {
        BodyView(configuration: configuration, palette: palette, compact: compact)
    }

    private struct BodyView: View {
        @Environment(\.isEnabled) private var isEnabled
        let configuration: Configuration
        let palette: NavilPalette
        let compact: Bool

        var body: some View {
            configuration.label
                .font((compact ? Font.caption : Font.subheadline).weight(.semibold))
                .foregroundStyle(palette.onPrimary)
                .padding(.horizontal, compact ? 14 : 18)
                .frame(minHeight: compact ? 40 : 46)
                .background(
                    palette.primary.opacity(isEnabled ? (configuration.isPressed ? 0.85 : 1.0) : 0.45),
                    in: Capsule()
                )
        }
    }
}

struct NavilSecondaryButtonStyle: ButtonStyle {
    let palette: NavilPalette
    var compact: Bool = false

    func makeBody(configuration: Configuration) -> some View {
        BodyView(configuration: configuration, palette: palette, compact: compact)
    }

    private struct BodyView: View {
        @Environment(\.isEnabled) private var isEnabled
        let configuration: Configuration
        let palette: NavilPalette
        let compact: Bool

        var body: some View {
            configuration.label
                .font((compact ? Font.caption : Font.subheadline).weight(.semibold))
                .foregroundStyle(palette.ink.opacity(isEnabled ? 1.0 : 0.45))
                .padding(.horizontal, compact ? 14 : 18)
                .frame(minHeight: compact ? 40 : 46)
                .background(
                    configuration.isPressed ? palette.border : palette.surfaceMuted,
                    in: Capsule()
                )
                .overlay(
                    Capsule()
                        .stroke(palette.border, lineWidth: 1)
                )
        }
    }
}

struct NavilDangerButtonStyle: ButtonStyle {
    let palette: NavilPalette
    var prominent: Bool = true
    var compact: Bool = false

    func makeBody(configuration: Configuration) -> some View {
        BodyView(configuration: configuration, palette: palette, prominent: prominent, compact: compact)
    }

    private struct BodyView: View {
        @Environment(\.isEnabled) private var isEnabled
        let configuration: Configuration
        let palette: NavilPalette
        let prominent: Bool
        let compact: Bool

        var body: some View {
            let fg: Color = prominent ? .white : palette.dangerText
            let bg: Color = prominent
                ? palette.danger.opacity(isEnabled ? (configuration.isPressed ? 0.85 : 1.0) : 0.45)
                : palette.dangerSoft.opacity(isEnabled ? (configuration.isPressed ? 0.75 : 1.0) : 0.5)
            return configuration.label
                .font((compact ? Font.caption : Font.subheadline).weight(.semibold))
                .foregroundStyle(fg)
                .padding(.horizontal, compact ? 14 : 18)
                .frame(minHeight: compact ? 40 : 46)
                .background(bg, in: Capsule())
                .overlay {
                    if !prominent {
                        Capsule()
                            .stroke(palette.danger.opacity(0.35), lineWidth: 1)
                    }
                }
        }
    }
}

private extension Color {
    init(hex: UInt32) {
        self.init(
            red: Double((hex >> 16) & 0xFF) / 255,
            green: Double((hex >> 8) & 0xFF) / 255,
            blue: Double(hex & 0xFF) / 255
        )
    }
}
