# Navil Technical Gap & Refactor Backlog

Daftar temuan audit Clean Code, DRY, Scalability, Resilience, dan `antislop-code` (diperbarui pada `v0.9.30`, tanpa mengubah source code).

## Selesai Sebelumnya

- [x] **Hapus dead code `NearbyRoadsService`** (`NearbyRoadsService.kt` dan field tidak terpakai di `NavigationFragment.kt`).
- [x] **Unit test dasar `MiWearProtocolTest.kt` & `GoogleMapsNotificationListenerTest.kt` (Android)** (CRC-16/ARC, framing `A5A5`, Protobuf, `AES-128-CTR`, `HKDF-SHA256` + auth step 1/2, `Mass` blob, parser notifikasi Google Maps).
- [x] **Pecah `MiBandSppClient.kt` di Android** menjadi `MiBandSppTransport.kt`, `MiBandRpkInstaller.kt`, `MiBandNavStreamer.kt`, dan facade `MiBandSppClient.kt` (dengan `connectMutex`, `streamMutex`, serta `installRpkWithRetry`).
- [x] **App-scoped streaming & persistent tabs di Android** (`BandNavApplication` + `NavilForegroundService` + `MainActivity` `show`/`hide`).

---

## Backlog Aktif

### Prioritas Tinggi (Clean Code, DRY & Modularitas)

- [ ] **Pecah `ios/Services/MiBandBLEManager.swift` (`707` baris -> 3 modul terfokus)**
  - Saat ini satu file menggabungkan BLE lifecycle/GATT, 3-step auth, installer `.rpk`, dan streamer HUD/frame.
  - Ekstrak `MiBandRpkInstaller.swift` (upload `.rpk` via BLE V2 Mass channel `ch=2`, `REMOVE_APP`, retry) dan `MiBandNavStreamer.swift` (`sendVector`, `sendFrame` chunked `jb`/`jc`, `sendIdle`) agar simetris 1:1 dengan arsitektur Android.
- [ ] **Bersihkan dead legacy renderer di `MapFrameRenderer.kt` (`562` baris) & `MapFrameRenderer.swift` (`355` baris)**
  - Hapus method sisa layout lama `v0.4`–`v0.8` yang tidak lagi dipakai: `render()`, `drawClock()`, `drawSpeedBadge()`, `drawUserMarker()`, `drawBottomCard()`, `drawSubtleGrid()`, `projectPolyline()`, dan `projectRoutePoints()`.
  - Arahkan `NavigationFragment.showBandPreviewSheet()` (Android) dan `BandPreviewSheet` di `NavigationTabView.swift` (iOS) ke `renderDarkSegmentMap()`, lalu hapus `renderMapBackgroundOnly()`, `sendNavHud()`, dan `sendHud()`.
- [ ] **Hilangkan duplikasi baca asset RPK & pusatkan konstanta (DRY)**
  - Pindahkan pembacaan `assets.open("navil.rpk")` + pemanggilan `installRpkWithRetry(...)` yang duplikat di `BandHomeFragment.kt` dan `BandSetupFragment.kt` ke satu method `MiBandSppClient.installBundledRpk(prefs, onLog)`.
  - Konsolidasikan magic literal (`"com.bandnav.band"`, `"navil.rpk"`, threshold getar `50.0` / `25.0` m, threshold refresh peta `25` m / `15°` / `12` s, interval stream `1.5` s) ke `BandConstants` (Android) dan `NavilConstants` (iOS).
- [ ] **Pusatkan token warna Dark/Light di iOS (`NavilPalette`)**
  - Ekstrak ~60 baris properti warna `appDarkMode ? Color(...) : Color(...)` dari `BandHomeTabView.swift` serta warna/key `@AppStorage("app_dark_mode")` yang tersebar di `ContentView.swift` dan `BandSetupTabView.swift` ke satu `NavilTheme.swift` agar setara dengan `values/colors.xml` & `values-night/colors.xml` di Android.

### Prioritas Menengah (Scalability, Resilience & Testing)

- [ ] **Fast-fail offline guard pada `MapFrameRenderer.fetchTile()` (Android)**
  - Ketika tablet tersambung ke Wi-Fi tanpa internet (packet drop / captive portal), percobaan `3x3` tile × 2 URL dengan timeout `5_000 ms` dapat menahan `sendDarkMapIfNeeded()` sebelum `sendNavVector()`.
  - Tambahkan pengecekan `ConnectivityManager` (`NET_CAPABILITY_VALIDATED`) dan circuit-breaker singkat agar langsung skip download tile (tetap merender garis rute teal di atas background gelap) tanpa menunda update panah.
- [ ] **Ekstrak pure policy class & perluas unit test**
  - Pisahkan logika getar 2 tahap (`resolveVibrateMode`) dan penentu refresh dark map dari `BandNavApplication.kt` ke pure class yang diuji unit test JUnit (`TurnVibrationPolicyTest`, `DarkMapSyncPolicyTest`).
  - Tambahkan unit test untuk `buildRpkInstallRequest`, `buildDataUploadRequest`, dan `buildThirdPartyRemoveApp` di `MiWearProtocolTest.kt`.
  - Port seluruh test vector `MiWearProtocolTest` (termasuk `buildMassBlob` + CRC-32) ke target XCTest iOS (`MiWearProtocolTests.swift`).
- [ ] **Fallback runner macOS di `.github/workflows/build-ios.yml`**
  - `runs-on: macos-latest` (arm64) kadang gagal mendapatkan hosted runner saat trafik GitHub tinggi (`capacity constraints`). Pertimbangkan opsi input `workflow_dispatch` untuk memilih runner `macos-15-intel` atau `macos-latest`.

### Prioritas Rendah (Comment Hygiene, Lokalisasi Log & Namespace)

- [ ] **Audit komentar kode sesuai `antislop-code`**
  - Bersihkan komentar narasi langkah yang sudah jelas dari kode (`// Header`, `// Search bar`, `// 1. Update native HUD`) serta komentar usang yang masih menyebut `v0.4.0`, `v0.7.0`, `v0.9.0`, atau `Carto Dark Matter` di `MapFrameRenderer.kt`, `BandNavApplication.kt`, dan `MiBandBLEManager.swift`.
  - **Wajib dipertahankan (1-2 baris padat):** semua catatan quirk hardware Mi Band 9 FW `2.3.98` (`REMOVE_APP` sebelum install `.rpk`, larangan `position: absolute` & `rgba()` di dalam `<stack>` Vela, URI unik `m_<tag>.jpg` untuk mem-bypass cache bitmap `<image>` Vela, serta `seq=0/1` pada auth step 1/2).
- [ ] **Seragamkan bahasa log & pesan error internal ke bahasa Inggris**
  - Beberapa string log/status internal di `MiBandSppClient.kt`, `MiBandNavStreamer.kt`, `NavigationRepository.kt`, dan `MiBandBLEManager.swift` masih memakai bahasa Indonesia sementara seluruh UI aplikasi sudah berbahasa Inggris.
- [ ] **Konsistensi namespace Android (`com.bandnav.android` -> `com.navil.android`)**
  - Migrasi opsional secara terpisah jika diperlukan.
  - **Catatan penting:** jangan pernah mengubah nilai `package` (`com.bandnav.band`) di `band-app/src/manifest.json` agar mekanisme uninstall/update RPK ke Mi Band 9 tidak putus.
