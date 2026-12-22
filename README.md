<div align="center">
  <img src="ios/Assets.xcassets/AppIcon.appiconset/AppIcon-1024.png" width="96" height="96" alt="Ikon Navil" />

  <h1>Navil</h1>

  <p>
    Navigasi belok-demi-belok dengan peta heading-up <code>192x490</code> untuk <strong>Xiaomi Smart Band 9</strong>.
  </p>

  <p>
    <img src="https://img.shields.io/badge/Mi%20Band%209-Vela%20RPK%20v0.8.2-0F766E?style=flat-square" alt="Vela RPK v0.8.2" />
    <img src="https://img.shields.io/badge/Android-Kotlin%20%7C%20SPP%20ch.5-18181B?style=flat-square" alt="Android Kotlin SPP" />
    <img src="https://img.shields.io/badge/iOS%2018-SwiftUI%20%7C%20BLE%20V2-18181B?style=flat-square" alt="iOS 18 SwiftUI BLE V2" />
    <img src="https://img.shields.io/badge/License-MIT-71717A?style=flat-square" alt="MIT License" />
  </p>

  <p>
    <a href="#ringkasan-platform">Platform</a> ·
    <a href="#cara-connect-dan-pakai-di-android">Android</a> ·
    <a href="#build-dan-install-ios-18-sidestore">iOS 18</a> ·
    <a href="#troubleshooting-android">Troubleshooting</a> ·
    <a href="#struktur-proyek">Struktur</a> ·
    <a href="#keamanan">Keamanan</a>
  </p>
</div>

---

## Ringkasan Platform

Navil memadukan Quick App Xiaomi Vela di gelang dengan aplikasi companion di ponsel. Semua routing dan peta memakai layanan publik tanpa API key (Nominatim, OSRM, OpenStreetMap, dan fallback ArcGIS World Street Map).

```mermaid
flowchart LR
  A["Android (Kotlin)"] -- "SPP RFCOMM ch.5" --> C["Xiaomi Smart Band 9<br/>Navil RPK 192x490"]
  B["iOS 18 (SwiftUI)"] -- "BLE V2 (005E / 005F)" --> C
  D["Nominatim · OSRM · OSM Tiles"] --> A
  D --> B
```

| Komponen | Direktori | Transport | Versi / Build |
| :--- | :--- | :--- | :--- |
| Android companion | `android/` | Classic BT SPP (channel 5) | `gradle assembleDebug` |
| iOS 18 companion | `ios/`, `project.yml` | BLE V2 (`005E` / `005F`) | `Navil-0.5.0-unsigned.ipa` (GitHub Actions) |
| Vela Quick App | `band-app/` | `system.interconnect` | `v0.8.2` (`aiot build`) |

## Kemampuan Saat Ini

- Peta raster heading-up `192x490` dari tile OpenStreetMap (fallback ArcGIS World Street Map, tanpa API key) dengan garis rute biru-putih dan panah arah selalu menghadap atas.
- HUD langsung di band: badge kecepatan (`km/h`), jam kompak membulat di atas, kartu instruksi di bawah dengan 7 ikon panah PNG (`36x36`), jarak, dan nama jalan.
- Layar band tetap menyala saat Navil aktif (`system.brightness`) dan bergetar ketika jarak ke belokan `<= 50 m`.
- Pembaruan HUD otomatis setiap 2 detik; peta raster dikirim ulang saat mulai navigasi, posisi bergeser `>= 35 m`, atau setiap 25 detik. Koneksi SPP otomatis dilepas saat menekan **Stop**.
- Pilihan rute **Motor** dan **Mobil** menggunakan Nominatim dan OSRM tanpa API key.

## Cara Connect dan Pakai di Android

### 1. Build dan install APK

```bash
cd android
gradle assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### 2. Siapkan `authKey` (32-hex) Mi Band 9

`authKey` (juga disebut `encryptKey`) dipakai sekali untuk autentikasi protokol Xiaomi vela-v5 (`HKDF-SHA256` dan `AES-128-CCM`). Ambil nilainya lewat salah satu cara berikut:

- Jalankan tool ekstraksi token Xiaomi secara lokal (misalnya `Xiaomi-cloud-tokens-extractor`), lalu salin nilai `key` 32 karakter hex milik Xiaomi Smart Band 9.
- Atau salin `encryptKey` dari folder `Files > On My iPhone > Mi Fitness` jika band pernah di-pair di iPhone.

> **Satu sesi SPP:** Mi Band 9 hanya menerima satu sesi Bluetooth SPP aktif dalam satu waktu. Sebelum memasang `.rpk` atau memulai navigasi, pastikan Mi Fitness tidak berjalan di latar belakang (force-stop, nonaktifkan sementara, atau uninstall di perangkat Android yang dipakai untuk Navil).

### 3. Pairing dan autentikasi di aplikasi Navil

1. Buka **Navil**, lalu izinkan akses Lokasi dan Bluetooth (Perangkat di sekitar).
2. Buka tab **Band**:
   - Tempel `authKey` 32-hex, lalu ketuk **Validasi**.
   - Ketuk **Scan BLE** (filter layanan Xiaomi `FE95`, `FEE0`, `FEE1` aktif otomatis), lalu pilih **Xiaomi Smart Band 9**. Alamat MAC disimpan lokal di `SharedPreferences` (`MODE_PRIVATE`).
   - Ketuk **Auth SPP** dan tunggu sampai status terhubung muncul bersama info baterai, versi firmware, dan daftar `.rpk`.

Langkah ini cukup dilakukan sekali. Saat aplikasi dibuka kembali, Navil mencoba terhubung otomatis memakai MAC dan `authKey` yang tersimpan.

### 4. Build dan install Quick App (`.rpk`)

```bash
cd band-app
./node_modules/.bin/aiot build
```

Hasil build tersimpan di `band-app/dist/com.bandnav.band.debug.0.8.2.rpk`. Salin file tersebut ke `/sdcard/Download/` di ponsel atau tablet, lalu di tab **Band** aplikasi Navil ketuk **Install RPK** dan pilih file itu.

### 5. Mulai navigasi

1. Buka aplikasi **Navil** di Mi Band 9 (layar otomatis tetap menyala selama app aktif).
2. Di tab **Navigasi** pada Android, pilih **Motor** atau **Mobil**, isi titik **A** dan tujuan **B**, lalu mulai navigasi.
3. HUD dan peta heading-up dikirim otomatis ke band. Ketuk **Preview Band** untuk melihat atau mengirim ulang frame secara manual.
4. Ketuk **Stop** saat selesai agar koneksi SPP otomatis dilepas.

## Troubleshooting Android

| Gejala | Penanganan |
| :--- | :--- |
| `RPK error: Broken pipe` | Tutup paksa Mi Fitness di Android dan pastikan tidak ada perangkat lain yang memegang koneksi aktif ke band, lalu ulangi **Install RPK**. |
| `SPP connect gagal` | Matikan Bluetooth sementara di ponsel lain (misalnya iPhone) yang terpasang ke band, restart Mi Band 9, lalu ketuk **Auth SPP** lagi. |
| Ikon launcher masih ikon lama setelah update `.rpk` | Mi Band 9 menyimpan cache ikon berdasarkan package ID (`com.bandnav.band`). Restart Mi Band 9 sekali untuk memuat ikon baru. |

## Build dan Install iOS 18 (SideStore)

Workflow `.github/workflows/build-ios.yml` tidak berjalan pada setiap push ke `main` agar tidak memboroskan menit build macOS. File `.ipa` hanya dibuat saat dibutuhkan:

1. Jalankan manual lewat **Actions > Build iOS IPA > Run workflow** di GitHub, atau push tag versi `v*`:
   ```bash
   git tag v0.5.1 && git push origin v0.5.1
   ```
2. Unduh artifact `Navil-iOS-IPA` berisi `Navil-0.5.0-unsigned.ipa`.
3. Pasang ke iPhone (iOS 18) menggunakan **SideStore**.
4. Di tab **Band**, pilih folder `On My iPhone/Mi Fitness` sekali. Akses folder disimpan lewat security-scoped bookmark tanpa input MAC atau token manual.

## Struktur Proyek

| Path | Peran |
| :--- | :--- |
| `android/protocol/MiWearProtocol.kt` | Framing Xiaomi vela-v5 (`A5A5`, CRC-16/ARC), Protobuf minimal, `HKDF-SHA256`, `AES-128-CTR/CCM`, `RpkInstallRequest`, `DataUploadRequest`, `Mass` blob |
| `android/service/MiBandSppClient.kt` | Koneksi RFCOMM channel 5, autentikasi 3 langkah, installer `.rpk`, streaming HUD dan frame peta |
| `android/service/MiBandBleManager.kt` | Pemindai BLE berfilter Xiaomi dan ring-buffer log aktivitas |
| `android/service/MapFrameRenderer.kt` | Renderer peta raster `192x490` heading-up |
| `android/service/BandPreferences.kt` | Penyimpanan lokal MAC, nama perangkat, dan `authKey` |
| `android/data/` | Klien Nominatim dan OSRM tanpa API key |
| `android/ui/` | Antarmuka Android (`NavigationFragment`, `BandSetupFragment`, `MainActivity`) |
| `band-app/` | Xiaomi Vela Quick App (`v0.8.2`, package `com.bandnav.band`, nama tampilan `Navil`, double-buffer `nav_a.jpg` / `nav_b.jpg`, ikon panah di `src/common/arrows/`) |
| `ios/` dan `project.yml` | Aplikasi companion iOS 18 (SwiftUI, XcodeGen, BLE V2 `005E` / `005F`) |
| `.github/workflows/build-ios.yml` | Workflow GitHub Actions untuk build unsigned `.ipa` (manual atau tag `v*`) |

> Jangan ubah nilai `package` (`com.bandnav.band`) di `band-app/src/manifest.json` karena akan memutus pembaruan in-place pada band.

## Keamanan

- `authKey` dan `encryptKey` hanya disimpan lokal di perangkat (`SharedPreferences` `MODE_PRIVATE` di Android, security-scoped bookmark di iOS) dan tidak dikirim ke server lain.
- Jangan commit `authKey`, `local.properties`, file `.apk`, atau folder `tools/` ke repositori.

---

<div align="center">
  <img src="band-app/src/common/icon.png" width="28" height="28" alt="Ikon Band Navil" />
  <br />
  <sub>Navil · Lisensi <a href="LICENSE">MIT</a></sub>
</div>
