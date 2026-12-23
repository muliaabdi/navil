# Navil Technical Gap & Refactor Backlog

Daftar temuan audit Clean Code, DRY, Scalability, Resilience, dan `antislop-code` (diperbarui 2026-12-23, `v0.9.30`).

## Selesai

- [x] Hapus dead code `NearbyRoadsService`.
- [x] Unit test dasar `MiWearProtocolTest.kt` & `GoogleMapsNotificationListenerTest.kt` (Android).
- [x] Pecah `MiBandSppClient.kt` menjadi transport, RPK installer, nav streamer, dan facade.
- [x] App-scoped streaming & persistent tabs di Android.
- [x] Loop streaming iOS setingkat app (`BandStreamController.swift`), termasuk mode Free ride. *Belum dikompilasi.*
- [x] Pecah `MiBandBLEManager.swift` (+ `MiBandRpkInstaller.swift`, `MiBandNavStreamer.swift`). *Belum dikompilasi.*
- [x] Hapus legacy renderer di Android & iOS; preview memakai `renderDarkSegmentMap()`. Field `pts`/`roads` yang tidak pernah dibaca band app (beserta `projectRoutePoints()`) juga dihapus di Android & iOS.
- [x] `installBundledRpk()` tunggal; konstanta di `BandConstants.kt` / `NavilConstants.swift`.
- [x] `NavilPalette` di `ios/Views/NavilTheme.swift`. *Belum dikompilasi.*
- [x] Offline guard tile: `NET_CAPABILITY_VALIDATED` + `HostCircuitBreaker` per host.
- [x] `TurnVibrationPolicy` & `DarkMapSyncPolicy` sebagai pure class, plus unit test dan test builder protokol.
- [x] Input runner `macos-latest` / `macos-15-intel` di `build-ios.yml`. *Belum dijalankan.*
- [x] Komentar narasi dan versi usang dibersihkan; string log/error diseragamkan ke bahasa Inggris.

---

## Backlog Aktif

### Verifikasi

- [ ] **Compile & test iOS.** Perlu macOS: `xcodegen generate`, lalu `xcodebuild test -scheme Navil -destination 'platform=iOS Simulator,name=<simulator>'`. Target `NavilTests` (`iosTests/MiWearProtocolTests.swift`) belum pernah dijalankan, dan CI belum menjalankan test.
- [ ] **Uji di perangkat (Mi Band 9):** install RPK (Android & iOS), getar belokan (50 m sekali, <=30 m berulang), stream navigasi (termasuk dari tab lain dan layar terkunci), Free ride, preview peta, dan perilaku saat Wi-Fi tanpa internet.

### Prioritas Menengah

- [ ] **Sumber tile Google tanpa API key.** `GoogleTileSources.kt` mengambil tile langsung dari `mt*.google.com`. Ini melanggar ketentuan Google Maps dan aksesnya bisa diblokir kapan saja. Pilihan: Google Maps Platform resmi (API key) atau provider tile berlisensi.
- [ ] **Kebijakan tile OSM.** Fallback `tile.openstreetmap.org` punya usage policy (butuh User-Agent yang mengidentifikasi aplikasi, tidak untuk pemakaian berat). UA sekarang `Mozilla/5.0 Navil/...`.
- [ ] **Server rute publik.** `router.project-osrm.org` (mobil) dan `routing.openstreetmap.de` (jalan kaki) adalah server demo/komunitas tanpa SLA. Motor memakai `valhalla1.openstreetmap.de` (`motor_scooter`, sama dengan MyRoutes); tidak ada fallback, supaya motor tidak diam-diam diberi rute mobil.
- [ ] **TomTom Search.** Key dibaca dari `tomtom.apiKey` di `android/local.properties` (atau env `TOMTOM_API_KEY`; iOS: build setting `TOMTOM_API_KEY`, di CI lewat secret). Key tertanam di app, jadi jangan bagikan APK/IPA tanpa pembatasan key. Kuota dan ketentuan menampilkan hasil di peta non-TomTom belum diverifikasi.

### Prioritas Rendah

- [ ] **Teks UI yang masih berbahasa Indonesia**, misalnya tombol `Cari` di `fragment_navigation.xml` dan `NS*UsageDescription` di `project.yml`. Putuskan bahasa UI dulu.
- [ ] **Namespace Android (`com.bandnav.android` -> `com.navil.android`)**, opsional dan terpisah. Jangan pernah mengubah `package` (`com.bandnav.band`) di `band-app/src/manifest.json` agar update/uninstall RPK tidak putus.

---

## Quirk Mi Band 9 FW 2.3.98 (wajib dipertahankan)

- `REMOVE_APP` sebelum install `.rpk`.
- Jangan pakai `position: absolute` / `rgba()` di dalam `<stack>` Vela.
- URI unik `m_<tag>.jpg` untuk mem-bypass cache `<image>` Vela.
- Auth step 1/2 memakai `seq=0/1`.
