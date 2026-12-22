# BandNav

iOS 18 -> Xiaomi Mi Band 9 live map navigation prototype (compiled to unsigned `.ipa` via GitHub Actions for SideStore).

## Structure

- `project.yml` — XcodeGen specification (iOS 18.0, Swift 5.10)
- `.github/workflows/build-ios.yml` — Unsigned `.ipa` CI build (`macos-latest`, Xcode 16)
- `ios/` — Native SwiftUI app:
  - `Models/NavModels.swift` — Route, step, speed, band pairing models
  - `Services/MiFitnessKeyReader.swift` — Reads `encryptKey` / MAC from user-selected `Mi Fitness` folder (read-only, never stored or uploaded)
  - `Services/MiBandBLEManager.swift` — `CoreBluetooth` scanner & connection manager (Xiaomi Protobuf auth handshake placeholder)
  - `Services/NavigationEngine.swift` — `CoreLocation` + `MKDirections` + `MKLocalSearch`
  - `Services/MapFrameRenderer.swift` — Offscreen `192x490` renderer matching Mi Band 9 layout (speed badge, route polyline, arrow, bottom card)
  - `Views/` — Search, route preview, live `192x490` band frame preview, and Mi Band setup
- `band-app/` — Xiaomi Vela Quick App (`.rpk`) skeleton for displaying live navigation frames on Mi Band 9

## Build IPA via GitHub Actions

1. Create a GitHub repository and push this folder to `main`.
2. Open **Actions -> Build iOS IPA** (runs automatically on push to `main`, or trigger via **Run workflow**).
3. Download artifact `BandNav-iOS-IPA` (`BandNav-0.1.0-unsigned.ipa`).
4. Install on iPhone SE 2020 (iOS 18) via **SideStore**.

## Notes

- **Phase 1 (current scaffold):**
  - Search destination & calculate route (`MapKit`)
  - Live GPS speed (`km/h`), heading, distance to next turn, street name
  - Real-time `192x490` map frame preview rendered on iPhone
  - Read `Mi Fitness` folder (`On My iPhone/Mi Fitness`) for Xiaomi pairing info
  - `CoreBluetooth` scan & connect to Mi Band 9
- **Phase 2 (next milestone):**
  - Implement full Xiaomi Protobuf auth handshake (reference: Gadgetbridge `xiaomi` protocol)
  - Implement frame streaming over BLE / Vela Interconnect to `band-app`
  - Package & sideload `band-app` (`.rpk`) onto Mi Band 9
