# Navil

Aplikasi navigasi belok-demi-belok dengan peta heading-up `192x490` untuk **Xiaomi Smart Band 9**. Proyek ini terdiri dari Quick App Xiaomi Vela (`.rpk`), aplikasi companion Android (Kotlin via SPP RFCOMM channel 5), dan aplikasi companion iOS 18 (SwiftUI via BLE V2).

## Ringkasan Platform

| Komponen | Direktori | Transport | Build |
| :--- | :--- | :--- | :--- |
| Android companion | `android/` | Classic BT SPP (channel 5) | `gradle assembleDebug` |
| iOS 18 companion | `ios/`, `project.yml` | BLE V2 (`005E` / `005F`) | GitHub Actions (`Navil-0.5.0-unsigned.ipa`) |
| Vela Quick App | `band-app/` | `system.interconnect` | `aiot build` (`v0.8.2`) |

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

Mi Band 9 hanya menerima satu sesi Bluetooth SPP aktif dalam satu waktu. Sebelum memasang `.rpk` atau memulai navigasi, pastikan Mi Fitness tidak berjalan di latar belakang (force-stop, nonaktifkan sementara, atau uninstall di perangkat Android yang dipakai untuk Navil).

### 3. Pairing dan autentikasi di aplikasi Navil

1. Buka **Navil**, lalu izinkan akses Lokasi dan Bluetooth (Perangkat di sekitar).
2. Buka tab **Band**:
   - Tempel `authKey` 32-hex, lalu ketuk **Validasi**.
   - Ketuk **Scan BLE** (filter layanan Xiaomi `FE95`, `FEE0`, `FEE1` aktif otomatis), lalu pilih **Xiaomi Smart Band 9**. Alamat MAC disimpan lokal di `SharedPreferences` (`MODE_PRIVATE`).
   - Ketuk **Auth SPP** dan tunggu sampai status terhubung muncul bersama info baterai, versi firmware, dan daftar `.rpk`.

Langkah ini cukup dilakukan sekali. Saat aplikasi dibuka kembali, Navil mencoba terhubung otomatis memakai MAC dan `authKey` yang tersimpan.

### 4. Build dan install Quick App (`.rpk`)

Build paket `.rpk`:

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

### Troubleshooting Android

- **`RPK error: Broken pipe`**: tutup paksa Mi Fitness di Android dan pastikan tidak ada perangkat lain yang memegang koneksi aktif ke band, lalu ulangi **Install RPK**.
- **`SPP connect gagal`**: matikan Bluetooth sementara di ponsel lain (misalnya iPhone) yang terpasang ke band, restart Mi Band 9, lalu ketuk **Auth SPP** lagi.
- **Ikon launcher di band masih ikon lama setelah update `.rpk`**: Mi Band 9 menyimpan cache ikon berdasarkan package ID (`com.bandnav.band`). Restart Mi Band 9 sekali untuk memuat ikon baru.

## Build dan Install iOS 18 (SideStore)

Workflow `.github/workflows/build-ios.yml` tidak berjalan pada setiap push ke `main` agar tidak memboroskan menit build macOS. File `.ipa` hanya dibuat saat dibutuhkan:

1. Jalankan manual lewat **Actions > Build iOS IPA > Run workflow** di GitHub, atau push tag versi `v*` (contoh: `git tag v0.5.1 && git push origin v0.5.1`).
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

Jangan ubah nilai `package` (`com.bandnav.band`) di `band-app/src/manifest.json` karena akan memutus pembaruan in-place pada band.

## Keamanan

- `authKey` dan `encryptKey` hanya disimpan lokal di perangkat (`SharedPreferences` `MODE_PRIVATE` di Android, security-scoped bookmark di iOS) dan tidak dikirim ke server lain.
- Jangan commit `authKey`, `local.properties`, file `.apk`, atau folder `tools/` ke repositori.
