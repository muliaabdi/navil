import SwiftUI

/// App colors; same values as Android's values/colors.xml and values-night/colors.xml.
struct NavilPalette {
    static let darkModeKey = "app_dark_mode"

    let isDark: Bool

    var pageBg: Color { pick(dark: 0x09090B, light: 0xFFFFFF) }
    var surface: Color { pick(dark: 0x121215, light: 0xFFFFFF) }
    var surfaceMuted: Color { pick(dark: 0x18181B, light: 0xF4F4F5) }
    var border: Color { pick(dark: 0x27272A, light: 0xE4E4E7) }
    var ink: Color { pick(dark: 0xF4F4F5, light: 0x18181B) }
    var onInk: Color { pick(dark: 0x09090B, light: 0xFFFFFF) }
    var muted: Color { pick(dark: 0xA1A1AA, light: 0x71717A) }
    var teal: Color { pick(dark: 0x14B8A6, light: 0x0F766E) }
    var tealSoft: Color { pick(dark: 0x112E2B, light: 0xE6F4F2) }

    /// Colors of the on-screen band mock, which is dark in both themes.
    static let bandBg = Color(hex: 0x09090B)
    static let bandCard = Color(hex: 0x18181B)
    static let bandMint = Color(hex: 0x5EEAD4)

    private func pick(dark: UInt32, light: UInt32) -> Color {
        Color(hex: isDark ? dark : light)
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
