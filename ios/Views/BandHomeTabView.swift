import SwiftUI
import CoreLocation

struct BandHomeTabView: View {
    @EnvironmentObject private var navEngine: NavigationEngine
    @EnvironmentObject private var bleManager: MiBandBLEManager
    let onOpenTab: (NavilTab) -> Void

    @AppStorage("hud_without_route") private var hudWithoutRoute: Bool = false
    @State private var previewImage: UIImage?
    @State private var showHowToConnect: Bool = false

    private let ink = Color(red: 0x18 / 255, green: 0x18 / 255, blue: 0x1B / 255)
    private let muted = Color(red: 0x71 / 255, green: 0x71 / 255, blue: 0x7A / 255)
    private let surfaceMuted = Color(red: 0xF4 / 255, green: 0xF4 / 255, blue: 0xF5 / 255)
    private let border = Color(red: 0xE4 / 255, green: 0xE4 / 255, blue: 0xE7 / 255)
    private let teal = Color(red: 0x0F / 255, green: 0x76 / 255, blue: 0x6E / 255)
    private let tealSoft = Color(red: 0xE6 / 255, green: 0xF4 / 255, blue: 0xF2 / 255)

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                // Header
                HStack(spacing: 10) {
                    Image(systemName: "location.north.fill")
                        .font(.system(size: 14, weight: .bold))
                        .foregroundStyle(.white)
                        .frame(width: 28, height: 28)
                        .background(ink, in: RoundedRectangle(cornerRadius: 8))

                    Text("Navil")
                        .font(.title2.bold())
                        .foregroundStyle(ink)

                    Spacer()

                    Text(bleManager.isAuthenticated ? "Terhubung" : "Terputus")
                        .font(.caption.bold())
                        .foregroundStyle(bleManager.isAuthenticated ? teal : muted)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 6)
                        .background(surfaceMuted, in: RoundedRectangle(cornerRadius: 16))
                        .overlay(
                            RoundedRectangle(cornerRadius: 16)
                                .stroke(border, lineWidth: 1)
                        )
                }

                // Device row
                HStack(alignment: .center, spacing: 12) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(bleManager.connectedDeviceName ?? bleManager.pairingInfo?.deviceName ?? "Xiaomi Smart Band 9")
                            .font(.headline)
                            .foregroundStyle(ink)

                        Text(deviceSubtitle)
                            .font(.subheadline)
                            .foregroundStyle(muted)
                            .lineLimit(1)
                    }

                    Spacer()

                    Button {
                        if bleManager.isAuthenticated {
                            bleManager.disconnect()
                        } else if bleManager.pairingInfo != nil {
                            bleManager.connectDirectly()
                        } else {
                            onOpenTab(.settings)
                        }
                    } label: {
                        Text(bleManager.isAuthenticated ? "Putus" : "Connect")
                            .font(.subheadline.bold())
                            .foregroundStyle(bleManager.isAuthenticated ? ink : .white)
                            .padding(.horizontal, 20)
                            .frame(height: 44)
                            .background(bleManager.isAuthenticated ? surfaceMuted : teal, in: Capsule())
                    }
                }

                // HUD without route toggle
                HStack(spacing: 12) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text("HUD tanpa rute")
                            .font(.subheadline.bold())
                            .foregroundStyle(ink)
                        Text("Tampilkan kecepatan dan peta saat berkendara")
                            .font(.caption)
                            .foregroundStyle(muted)
                    }

                    Spacer()

                    Toggle("", isOn: $hudWithoutRoute)
                        .labelsHidden()
                        .tint(teal)
                }
                .padding(.horizontal, 16)
                .padding(.vertical, 12)
                .background(surfaceMuted, in: RoundedRectangle(cornerRadius: 16))
                .overlay(
                    RoundedRectangle(cornerRadius: 16)
                        .stroke(border, lineWidth: 1)
                )

                // Split: pill preview (left) + 2x2 tiles (right)
                HStack(alignment: .top, spacing: 12) {
                    // Pill-shaped Mi Band 9 mockup
                    Button {
                        Task { await refreshPreview() }
                    } label: {
                        ZStack {
                            RoundedRectangle(cornerRadius: 44)
                                .fill(ink)
                                .overlay(
                                    RoundedRectangle(cornerRadius: 44)
                                        .stroke(Color(white: 0.16), lineWidth: 3)
                                )

                            if let image = previewImage {
                                Image(uiImage: image)
                                    .resizable()
                                    .scaledToFill()
                                    .frame(width: 106, height: 258)
                                    .clipShape(RoundedRectangle(cornerRadius: 39))
                            } else {
                                ProgressView()
                                    .tint(.white)
                            }
                        }
                        .frame(width: 116, height: 268)
                    }
                    .buttonStyle(.plain)

                    // 2x2 tiles
                    VStack(spacing: 10) {
                        HStack(spacing: 10) {
                            tileCard(
                                icon: "battery.100",
                                iconTint: ink,
                                iconBg: border,
                                label: "Status",
                                value: bleManager.isAuthenticated ? "Aktif" : "-"
                            )

                            Button {
                                onOpenTab(.navigation)
                            } label: {
                                tileCard(
                                    icon: "map",
                                    iconTint: teal,
                                    iconBg: tealSoft,
                                    label: "Layar",
                                    value: "192x490"
                                )
                            }
                            .buttonStyle(.plain)
                        }

                        HStack(spacing: 10) {
                            tileCard(
                                icon: "square.grid.2x2",
                                iconTint: teal,
                                iconBg: tealSoft,
                                label: "Koneksi",
                                value: "BLE V2"
                            )

                            tileCard(
                                icon: "info.circle",
                                iconTint: ink,
                                iconBg: border,
                                label: "Versi",
                                value: "Navil 0.8.2"
                            )
                        }
                    }
                    .frame(height: 268)
                }

                // Action rows
                VStack(spacing: 10) {
                    Button {
                        onOpenTab(.settings)
                    } label: {
                        actionRow(
                            icon: "folder.badge.gearshape",
                            tint: teal,
                            title: bleManager.pairingInfo == nil ? "Pilih Folder Mi Fitness" : "Kelola Koneksi & Log"
                        )
                    }
                    .buttonStyle(.plain)

                    Button {
                        showHowToConnect = true
                    } label: {
                        actionRow(
                            icon: "questionmark.circle",
                            tint: ink,
                            title: "Cara connect Mi Band 9"
                        )
                    }
                    .buttonStyle(.plain)
                }

                Text("Pilih folder Mi Fitness sekali di tab Pengaturan agar Navil otomatis terhubung ke Mi Band 9 tanpa input MAC atau token.")
                    .font(.caption)
                    .foregroundStyle(muted)
            }
            .padding(16)
        }
        .background(Color.white)
        .task {
            await refreshPreview()
        }
        .onChange(of: navEngine.userLocation?.coordinate.latitude) { _, _ in
            Task { await refreshPreview() }
        }
        .alert("Cara connect Mi Band 9", isPresented: $showHowToConnect) {
            Button("Tutup", role: .cancel) {}
        } message: {
            Text(
                "1. Pastikan Mi Band 9 sudah terpasang di aplikasi Mi Fitness.\n" +
                    "2. Buka tab Pengaturan, lalu pilih folder Files > On My iPhone > Mi Fitness.\n" +
                    "3. Kembali ke tab Band dan ketuk Connect.\n" +
                    "4. Buka Navil di band, lalu pilih tujuan di tab Navigasi."
            )
        }
    }

    private var deviceSubtitle: String {
        if bleManager.isAuthenticated, let mac = bleManager.pairingInfo?.macAddress {
            return "Terhubung · \(mac)"
        }
        if let mac = bleManager.pairingInfo?.macAddress {
            return "Tersimpan · \(mac)"
        }
        return bleManager.connectionStatus
    }

    private func tileCard(
        icon: String,
        iconTint: Color,
        iconBg: Color,
        label: String,
        value: String
    ) -> some View {
        VStack(alignment: .leading) {
            Image(systemName: icon)
                .font(.system(size: 14, weight: .semibold))
                .foregroundStyle(iconTint)
                .frame(width: 34, height: 34)
                .background(iconBg, in: Circle())

            Spacer()

            Text(label)
                .font(.caption)
                .foregroundStyle(muted)

            Text(value)
                .font(.subheadline.bold())
                .foregroundStyle(ink)
                .lineLimit(1)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .leading)
        .padding(12)
        .background(surfaceMuted, in: RoundedRectangle(cornerRadius: 16))
        .overlay(
            RoundedRectangle(cornerRadius: 16)
                .stroke(border, lineWidth: 1)
        )
    }

    private func actionRow(icon: String, tint: Color, title: String) -> some View {
        HStack(spacing: 12) {
            Image(systemName: icon)
                .font(.system(size: 16, weight: .semibold))
                .foregroundStyle(tint)
                .frame(width: 24)

            Text(title)
                .font(.subheadline.bold())
                .foregroundStyle(tint)

            Spacer()

            Image(systemName: "chevron.right")
                .font(.caption.bold())
                .foregroundStyle(muted)
        }
        .padding(.horizontal, 16)
        .frame(height: 52)
        .background(Color.white, in: RoundedRectangle(cornerRadius: 14))
        .overlay(
            RoundedRectangle(cornerRadius: 14)
                .stroke(border, lineWidth: 1)
        )
    }

    private func refreshPreview() async {
        let center = navEngine.userLocation?.coordinate
            ?? CLLocationCoordinate2D(latitude: -6.9175, longitude: 107.6191)
        let img = await MapFrameRenderer.renderFrame(
            center: center,
            headingDegrees: navEngine.headingDegrees,
            speedKmh: navEngine.speedKmh,
            route: navEngine.activeRoute,
            step: navEngine.currentStep
        )
        previewImage = img
    }
}
