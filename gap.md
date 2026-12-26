# Navil Technical Gap & Refactor Backlog

Daftar temuan audit Clean Code, DRY, Scalability, Resilience, dan `antislop-code` (diperbarui 2026-12-26, `v0.9.31`).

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
- [x] Sumber tile Google diganti cache disk bersama + mirror tanpa key (Android).
- [x] TomTom diganti Photon + Nominatim (Android & iOS; iOS belum dikompilasi).
- [x] Valhalla POST untuk semua mode, BIKE/HIKE, rute alternatif, opsi hindari tol (iOS belum dikompilasi).
- [x] Auto screen-off, kompas, HUD jam tiba/progress/keluar rute (belum diuji di band).
- [x] Teks UI Android & iOS diseragamkan ke bahasa Inggris.
- [x] Input runner `macos-latest` / `macos-15-intel` di `build-ios.yml`. *Belum dijalankan.*
- [x] Komentar narasi dan versi usang dibersihkan; string log/error diseragamkan ke bahasa Inggris.

---

## Backlog Aktif

### Verifikasi

- [ ] **Compile & test iOS.** Perlu macOS: `xcodegen generate`, lalu `xcodebuild test -scheme Navil -destination 'platform=iOS Simulator,name=<simulator>'`. Target `NavilTests` (`iosTests/MiWearProtocolTests.swift`) belum pernah dijalankan, dan CI belum menjalankan test.
- [ ] **Uji di perangkat (Mi Band 9):** install RPK (Android & iOS), getar belokan (50 m sekali, <=30 m berulang), stream navigasi (termasuk dari tab lain dan layar terkunci), Free ride, preview peta, dan perilaku saat Wi-Fi tanpa internet.

### Prioritas Menengah

- [ ] **Kebijakan server publik.** Photon, Valhalla/OSRM FOSSGIS, serta tile OSM/Carto/ArcGIS tidak punya SLA dan punya batas pemakaian. Prefetch koridor sengaja tidak memakai `tile.openstreetmap.org`; ketentuan prefetch dan cache di Carto, openstreetmap.de, dan ArcGIS belum diverifikasi.
- [ ] **Cache tile bersama di iOS.** Peta band iOS masih memakai MapKit, jadi belum ada mode offline.

### Prioritas Rendah

- [ ] **Namespace Android (`com.bandnav.android` -> `com.navil.android`)**, opsional dan terpisah. Jangan pernah mengubah `package` (`com.bandnav.band`) di `band-app/src/manifest.json` agar update/uninstall RPK tidak putus.

---

## Quirk Mi Band 9 FW 2.3.98 (wajib dipertahankan)

- `REMOVE_APP` sebelum install `.rpk`.
- Jangan pakai `position: absolute` / `rgba()` di dalam `<stack>` Vela.
- URI unik `m_<tag>.jpg` untuk mem-bypass cache `<image>` Vela.
- Auth step 1/2 memakai `seq=0/1`.
