# Navil Technical Gap & Refactor Backlog

Daftar utang teknis dan perbaikan arsitektur. Diperbarui setelah refactor & rombak UI Mi Band 9 `v0.9.0` (2-segment: panah atas + kartu bawah).

## Prioritas Tinggi

- [x] **Hapus dead code `NearbyRoadsService`**
  - File `NearbyRoadsService.kt` dan field unused di `NavigationFragment.kt` sudah dihapus.
- [x] **Tambah unit test untuk `MiWearProtocol` (Android)**
  - `MiWearProtocolTest.kt` sudah ditambahkan dan lulus: CRC-16/ARC (`0xBB3D`), hex roundtrip, framing `A5A5` + garbage/tail, Protobuf roundtrip, `AES-128-CTR`, `HKDF-SHA256` + `HMAC` + auth step 1/2, dan `Mass` blob.
  - **Sisa:** port test vector yang sama ke target XCTest iOS (`MiWearProtocol.swift`) saat tersedia macOS/Xcode.

## Prioritas Menengah

- [x] **Pecah `MiBandSppClient.kt` (829 baris -> ~290 baris)**
  - Diekstrak menjadi:
    - `MiBandSppTransport.kt`: socket RFCOMM ch.5, `writeLock`, reader thread, auto-ACK, session sequence.
    - `MiBandRpkInstaller.kt`: `install()`, `uninstall()`, `waitForRpkApproval()`, `waitForDataUploadAck()`.
    - `MiBandNavStreamer.kt`: `sendHud()`, `sendVector()`, `sendFrame()`.
    - `MiBandSppClient.kt`: facade sesi + `connectMutex` + 3-step auth + probe/telemetry `StateFlow`.
- [ ] **Pindahkan logika streaming dari `NavigationFragment.kt` (~400 baris)**
  - Loop auto-stream HUD (2 detik), throttling peta raster, dan `isSendingMap` mutex sebaiknya dipindahkan ke `NavigationRepository` atau `ViewModel` agar tahan perubahan konfigurasi.
  - Karena UI Mi Band 9 `v0.9.0` kini fokus 2-segment (panah + kartu), pertimbangkan hanya mengirim JSON `vec`/`nav` ringan tanpa raster map saat `v0.9.0` sudah terpasang di band.
- [ ] **Rapihkan `MiBandBLEManager.swift` (~494 baris)**
  - Pisahkan delegate `CBCentralManager`/`CBPeripheral` dan logika auth/command streaming agar setara strukturnya dengan Android.
- [ ] **Verifikasi iOS end-to-end (manual authKey & launcher icon)**
  - Manual `authKey` di iOS sudah berhasil auth (`RpkList: com.bandnav.band`). Cek apakah Mi Fitness di iPhone menyembunyikan/membersihkan ikon launcher setelah sync.

## Prioritas Rendah

- [ ] **Konsistensi namespace & penamaan**
  - Android masih memakai package `com.bandnav.android`. Jika migrasi ke `com.navil.android`, lakukan bertahap.
  - **Catatan penting:** jangan ubah `package` (`com.bandnav.band`) di `band-app/src/manifest.json` karena akan memutus pembaruan in-place pada Xiaomi Smart Band 9.
- [ ] **Komentar kode & audit `antislop-code`**
  - Jalankan review komentar di seluruh `android/`, `ios/`, dan `band-app/` untuk membuang komentar berlebih, sekaligus menjaga catatan quirk hardware Mi Band 9.
