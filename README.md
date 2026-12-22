# Navil

Aplikasi navigasi turn-by-turn + peta heading-up `192x490` langsung di **Xiaomi Smart Band 9** (Xiaomi Vela Quick App `.rpk`), dengan aplikasi companion **Android** (Kotlin, SPP RFCOMM channel 5) dan **iOS 18** (SwiftUI, BLE V2 / SideStore).

## Fitur Utama

- **Peta Heading-Up `192x490`:** Render tile OpenStreetMap (fallback ArcGIS World Street Map, tanpa API key) dengan polyline rute biru-putih dan panah arah selalu menghadap atas.
- **HUD Real-Time:** Badge kecepatan (`km/h`), jam kompak membulat di atas, kartu instruksi belok di bawah dengan 7 ikon panah PNG (`36x36`), jarak, dan nama jalan.
- **Always-On & Getar Otomatis:** Layar Mi Band tetap menyala saat Navil aktif (`system.brightness`) dan bergetar saat mendekati belokan (`<= 50 m`).
- **Auto-Stream & Auto-Release:** Update HUD tiap 2 detik, peta raster otomatis saat mulai / geser `>= 35 m` / tiap 25 detik, dan otomatis melepas koneksi SPP saat menekan **Stop**.
- **Mode Kendaraan:** Pilihan rute **Motor** dan **Mobil** via Nominatim + OSRM (tanpa API key).

## Cara Connect & Pakai via Android

### 1. Build & Install APK

```bash
cd android
gradle assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### 2. Ambil `authKey` (32-hex) Mi Band 9

`authKey` / `encryptKey` diperlukan sekali untuk autentikasi protokol Xiaomi vela-v5 (`HKDF-SHA256` / `AES-128-CCM`). Anda dapat mengambilnya melalui salah satu cara:

- **Token extractor:** jalankan tool ekstraksi token Xiaomi (mis. `Xiaomi-cloud-tokens-extractor` secara lokal) lalu salin nilai `key` / `authKey` 32 karakter hex milik Xiaomi Smart Band 9.
- **Sandbox Mi Fitness (iOS):** buka folder `Files -> On My iPhone -> Mi Fitness` dan salin `encryptKey` perangkat terkait.

> **Penting (Satu Sesi SPP):** Mi Band 9 hanya menerima **1 sesi Bluetooth SPP aktif**. Sebelum install `.rpk` atau mulai navigasi di Android, pastikan **Mi Fitness** tidak berjalan di background (force-stop, nonaktifkan sementara, atau uninstall di perangkat Android yang dipakai untuk Navil).

### 3. Pairing & Auth di Aplikasi Navil

1. Buka **Navil** -> berikan izin **Lokasi** dan **Bluetooth / Perangkat di sekitar**.
2. Masuk ke tab **Band**:
   - Paste **32-hex `authKey`** -> ketuk **Validasi**.
   - Ketuk **Scan BLE** (filter Xiaomi `FE95`/`FEE0`/`FEE1` aktif otomatis) -> pilih **Xiaomi Smart Band 9**. Alamat MAC akan tersimpan lokal otomatis (`SharedPreferences` `MODE_PRIVATE`).
   - Ketuk **Auth SPP** -> tunggu status terhubung (menampilkan baterai, firmware, dan daftar `.rpk`).
3. Cukup lakukan 1x. Saat aplikasi dibuka lagi, Navil mencoba auto-connect menggunakan MAC dan `authKey` tersimpan.

### 4. Install Quick App (`Navil`) ke Mi Band 9

Build `.rpk` (atau pakai file `.rpk` yang sudah ada di perangkat):

```bash
cd band-app
./node_modules/.bin/aiot build
```

Hasil build ada di `band-app/dist/com.bandnav.band.debug.0.8.2.rpk`. Salin ke `/sdcard/Download/` di HP/tablet, lalu di tab **Band** aplikasi Navil ketuk **Install RPK** dan pilih file tersebut.

### 5. Mulai Navigasi

1. Buka aplikasi **Navil** di Mi Band 9 (layar otomatis tetap menyala selama app terbuka).
2. Di tab **Navigasi** pada Android, pilih **Motor** / **Mobil**, isi titik **A** dan tujuan **B**, lalu mulai navigasi.
3. HUD dan peta heading-up akan mengalir otomatis ke band. Ketuk **Preview Band** jika ingin melihat/mengirim ulang frame secara manual.
4. Ketuk **Stop** saat selesai agar koneksi SPP otomatis dilepas.

### Troubleshooting Android

- **`RPK error: Broken pipe`:** Tutup/force-stop **Mi Fitness** di Android, pastikan tidak ada perangkat lain yang memegang koneksi aktif ke band, lalu ulangi **Install RPK**.
- **`SPP connect gagal`:** Matikan Bluetooth sementara di HP lain (mis. iPhone) yang terpasang ke band, restart **Mi Band 9**, lalu ketuk **Auth SPP** ulang.
- **Ikon launcher di band masih ikon lama setelah update `.rpk`:** Mi Band 9 men-cache ikon berdasarkan package ID (`com.bandnav.band`). Restart Mi Band 9 1x untuk menyegarkan ikon.

## Build & Install iOS 18 (SideStore)

1. Push repo ke branch `main` di GitHub (atau jalankan manual lewat **Actions -> Build iOS IPA -> Run workflow**).
2. Unduh artifact `Navil-iOS-IPA` berisi `Navil-0.5.0-unsigned.ipa`.
3. Install ke iPhone (iOS 18) menggunakan **SideStore**.
4. Di tab **Band** pada iOS, cukup pilih folder `On My iPhone/Mi Fitness` 1x (disimpan via security-scoped bookmark — tanpa input MAC/token manual).

## Struktur Proyek

- `android/` — Aplikasi companion Android (Kotlin):
  - `protocol/MiWearProtocol.kt` — Framing Xiaomi vela-v5 (`A5A5`, CRC-16/ARC), Protobuf minimal, `HKDF-SHA256`, `AES-128-CTR/CCM`, `RpkInstallRequest`, `DataUploadRequest`, `Mass` blob
  - `service/MiBandSppClient.kt` — Koneksi RFCOMM channel 5, 3-step auth, installer `.rpk`, streaming HUD & frame peta
  - `service/MiBandBleManager.kt` — Scanner BLE filter Xiaomi + log aktivitas
  - `service/MapFrameRenderer.kt` — Renderer peta raster `192x490` heading-up
  - `service/BandPreferences.kt` — Penyimpanan lokal MAC, nama perangkat, dan `authKey`
  - `data/` — Nominatim geocoding & OSRM routing (tanpa API key)
  - `ui/` — UI minimalis (`NavigationFragment`, `BandSetupFragment`, `MainActivity`)
- `band-app/` — Xiaomi Vela Quick App (`v0.8.2`, package `com.bandnav.band`, display name `Navil`)
  - Double-buffer `nav_a.jpg` / `nav_b.jpg`
  - Ikon panah PNG di `src/common/arrows/`
  - Jangan ubah `package` di `src/manifest.json` agar update in-place tetap kompatibel.
- `ios/` + `project.yml` — Aplikasi companion iOS 18 (SwiftUI, XcodeGen, BLE V2 `005E`/`005F`)
- `.github/workflows/build-ios.yml` — CI GitHub Actions untuk build unsigned `.ipa`

## Keamanan

- `authKey` / `encryptKey` hanya disimpan lokal di perangkat (`SharedPreferences` `MODE_PRIVATE` pada Android, security-scoped bookmark pada iOS) dan tidak pernah di-upload ke server mana pun.
- Jangan commit `authKey`, `local.properties`, file `.apk`, atau folder `tools/` ke repository.
