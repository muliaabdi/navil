# Navil Technical Gap & Refactor Backlog

Daftar utang teknis dan perbaikan arsitektur untuk dikerjakan setelah fitur inti stabil di perangkat. Semua temuan berdasarkan kondisi repo per commit `554894a` (~5.614 baris kode).

## Prioritas Tinggi

- [ ] **Hapus dead code `NearbyRoadsService`**
  - `android/app/src/main/java/com/bandnav/android/data/NearbyRoadsService.kt` (60 baris) sisa eksperimen peta vektor.
  - Masih diinstansiasi di `android/app/src/main/java/com/bandnav/android/ui/NavigationFragment.kt:34`, tetapi tidak pernah dipanggil.
- [ ] **Tambah unit test untuk `MiWearProtocol` (Android & iOS)**
  - Saat ini belum ada automated test untuk framing `A5A5`, CRC-16/ARC, Protobuf minimal, `HKDF-SHA256`, `AES-128-CTR/CCM`, `Mass` blob, dan auth step (`seq=0`, `seq=1`, `txSeq=2`).
  - Pakai test vector bersama antara Kotlin (`MiWearProtocol.kt`, 438 baris) dan Swift (`MiWearProtocol.swift`, 427 baris) untuk menjaga paritas protokol.

## Prioritas Menengah

- [ ] **Pecah `MiBandSppClient.kt` (812 baris)**
  - File terlalu besar karena menggabungkan socket lifecycle, reader thread/auto-ACK, 3-step auth, decoder battery/device info/app list, installer `.rpk`, dan streaming HUD/frame peta.
  - Usulan pemecahan:
    - `MiBandSppTransport`: socket RFCOMM ch.5, `connectMutex`, `writeLock`, reader thread, auto-ACK, session config.
    - `MiBandAuthHandler`: 3-step handshake dan key derivation.
    - `MiBandRpkInstaller`: `installRpk()`, `uninstallRpk()`, `listApps()`.
    - `MiBandNavStreamer`: `sendNavVector()`, `sendNavFrame()` (`jb`/`jc` double-buffer).
- [ ] **Pindahkan logika streaming dari `NavigationFragment.kt` (400 baris)**
  - Loop auto-stream HUD (2 detik), throttling peta raster (`>= 35 m` / 25 detik), `isSendingMap` mutex, dan pemanggilan `MapFrameRenderer` sebaiknya berada di `NavigationRepository` atau `ViewModel` agar tahan perubahan konfigurasi dan lebih mudah diuji.
- [ ] **Rapihkan `MiBandBLEManager.swift` (468 baris)**
  - Pisahkan delegate `CBCentralManager`/`CBPeripheral` dan logika auth/command streaming agar lebih ramping dan setara strukturnya dengan Android.
- [ ] **Verifikasi kompilasi iOS end-to-end di iPhone**
  - Commit `775c2e4` memperbaiki `CoreLocation` authorization & transient error (`locationUnknown`, `headingFailure`) di `ios/Services/NavigationEngine.swift`. Perlu diuji lewat manual **Actions > Build iOS IPA** dan install SideStore.

## Prioritas Rendah

- [ ] **Konsistensi namespace & penamaan**
  - Android masih memakai package `com.bandnav.android`. Jika suatu saat ingin migrasi ke `com.navil.android`, lakukan bertahap.
  - **Catatan penting:** jangan ubah `package` (`com.bandnav.band`) di `band-app/src/manifest.json` karena akan memutus pembaruan in-place pada Xiaomi Smart Band 9.
- [ ] **Komentar kode & audit `antislop-code`**
  - Jalankan review komentar di seluruh `android/`, `ios/`, dan `band-app/` untuk membuang komentar berlebih yang hanya mengulang nama fungsi, sekaligus menjaga catatan penting terkait quirk hardware Mi Band 9.
