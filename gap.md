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

## Swarm v0.9.31 (2026-12-26): Belum Selesai

Swarm terhenti karena kuota model habis (reset sekitar 2026-12-26 19:45 UTC). Tidak ada branch yang sudah direview, di-merge ke `main`, atau lolos build. Semua status di bawah belum diverifikasi.

### Status per branch

| Branch | Lokasi | Status |
| :--- | :--- | :--- |
| `swarm/band-rpk` | commit `27b55be`, worktree swarm | Dikomit. Belum direview. RPK `0.9.31` (versionCode `57`, 56.785 B) sudah disalin ke `android/.../assets/navil.rpk` dan `ios/Resources/navil.rpk`. Belum diuji di Mi Band 9. |
| `swarm/android-ux-battery` | commit `6f6484a`, worktree swarm | Dikomit. Belum direview. Gradle `testDebugUnitTest assembleDebug` belum terbukti hijau. |
| `swarm/tiles-routing` | worktree swarm, **belum dikomit** | File sudah diubah tetapi belum ada commit, belum ada bukti build/test. Lihat daftar di bawah. |
| `swarm/ios-parity` | **belum dikomit**, perubahan ada di working tree `/home/muliaabdi/Projects/band-nav`, yang sedang checkout branch ini (bukan `main`) | Belum dikompilasi (butuh macOS). Worker berjalan di workspace utama, jadi `git checkout main` akan membawa perubahan yang belum dikomit. Komit dulu atau stash. |

### Belum dikerjakan sama sekali

- **Review `verifier`**: tidak ada branch yang diperiksa (kontrak JSON `sleep` / `statusText` / `progress` / `offRoute` antara band-app, Android, dan iOS belum dicocokkan).
- **Merge empat branch ke `main`** dan penyelesaian konflik.
- **Penyambungan antar-slice** yang sengaja ditunda ke verifier:
  - `TileRepository.init(this)` di `BandNavApplication.onCreate()`.
  - `NavigationFragment.setupMap()` pakai `SharedTileModuleProvider.attachTo(mapView, darkMode)`, bukan `GoogleTileSources`.
  - `NavigationRepository` memanggil `TileRepository.prefetchRouteCorridor(route.geometry)` di `repoScope` (batalkan job lama saat rute baru atau stop).
  - `BandPreferences.avoidTolls` diteruskan ke `RoutingService.calculateRoute(..., avoidTolls, viaPoints)`. Preferensi `avoidTolls` belum ada di `BandPreferences`.
- **Verifikasi bersih**: `git grep` tidak boleh menemukan `mt0..3.google.com` atau `TOMTOM_API_KEY` di repo.
- **README.md**: versi `v0.9.31` dan daftar fitur (Photon, Valhalla POST, cache tile bersama, kompas, auto screen-off, ETA/progress di HUD) belum diperbarui.

### Detail `swarm/tiles-routing` (belum dikomit)

Sudah diubah di worktree: `build.gradle.kts`, `GeocodingService.kt`, `RoutingService.kt`, `ValhallaRoute.kt`, `GoogleTileSources.kt`, `MapFrameRenderer.kt`, `ValhallaRouteTest.kt`. File baru: `TileRepository.kt`, `SharedTileModuleProvider.kt`, `GeocodingServiceTest.kt`, `TileRepositoryTest.kt`.

Yang masih harus dipastikan:
- Kompilasi dan semua unit test lolos.
- `HttpJsonClient.postJson` ada dan dipakai Valhalla.
- Motor tidak pernah jatuh ke OSRM mobil.
- `MapFrameRenderer` tetap menghasilkan frame `192x345` / `224x192` dengan JPEG `<= BandConstants.MAP_MAX_BYTES`.
- Tidak ada referensi `mt*.google.com` tersisa, dan `local.properties` tidak ikut komit.

### Detail `swarm/ios-parity` (belum dikomit)

Perubahan di working tree: `ios/Services/{BandStreamController,MiBandBLEManager,MiBandNavStreamer,NavRoute,NavigationEngine,NavilConstants,OsrmRouter}.swift`, `ios/Views/{BandHomeTabView,NavigationTabView}.swift`, `project.yml`, `.github/workflows/build-ios.yml`. `TomTomSearch.swift` dihapus (staged). File baru: `NavPolicies.swift`, `PhotonSearch.swift`, `iosTests/NavilParityTests.swift`.

Yang masih harus dipastikan:
- Compile dan test di macOS (`xcodegen generate`, lalu `xcodebuild test`). Belum pernah dikompilasi di Linux maupun macOS.
- Tidak ada `TOMTOM_API_KEY` / `TomTomApiKey` tersisa di `ios/`, `project.yml`, dan workflow.
- Teks `NS*UsageDescription` dan UI di `ios/Views/` sudah bahasa Inggris semua.
- Kunci JSON `sleep` / `statusText` / `progress` / `offRoute` identik dengan `band-app`.
- `BandStreamController` benar-benar melewati `sendDarkMapIfNeeded()` selama sleep dan memaksa refresh saat bangun.
- Langkah test di `build-ios.yml` jalan.

### Cara melanjutkan

1. Setelah kuota pulih, komit dulu perubahan `ios-parity` di working tree utama (atau stash) supaya `main` bisa di-checkout lagi.
2. Minta `tiles-routing` mengomit hasilnya dan memperbaiki apa pun yang gagal build.
3. Jalankan `verifier`: review keempat branch, merge ke `main`, sambungkan seam di atas, lalu `gradle -p android testDebugUnitTest assembleDebug`.
4. Perbarui README, lalu centang item Backlog Aktif yang sudah tertutup (Google tile, TomTom, server rute, teks UI Indonesia).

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
