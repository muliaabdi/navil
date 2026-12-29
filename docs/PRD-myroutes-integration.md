# PRD: Integrasi MyRoutes ke Navil (Android & iOS)

- **Status:** Draft Siap Implementasi (Revisi Ruang Lingkup: Phone-Only)
- **Target Repo:** `band-nav` (`/home/muliaabdi/Projects/band-nav`) dan `myroutes` (`/home/muliaabdi/www/myroutes`)
- **Platform Dalam Lingkup:** Android (`com.navil.android`) dan iOS (SwiftUI)
- **Di Luar Lingkup:** Mi Band 9 HUD / RPK (`band-app/`, `navil.rpk`, `MapFrameRenderer`, `MiBandNavStreamer`) — tidak ada perubahan sama sekali
- **Referensi Audit:** Audit `band-nav` (#3) dan audit kontrak API `myroutes` (#4)

---

## 1. Ringkasan, Tujuan, Non-Goals, dan Anti-Goals

### 1.1 Ringkasan

Navil saat ini memakai Valhalla dan OSRM publik langsung dari perangkat mobile tanpa informasi lalu lintas waktu nyata, prakiraan cuaca sepanjang rute, pantauan tinggi muka air (TMA) sungai/banjir, maupun lapisan CCTV jalan raya. Backend MyRoutes sudah menyediakan lima endpoint relevan (`/api/route`, `/api/flood`, `/api/weather`, `/api/cctvs`, `/api/proxy-stream`), tetapi `/api/route` belum mengirim struktur `maneuver` lengkap yang dibutuhkan navigasi turn-by-turn Navil, dan `/api/proxy-stream` masih berupa open proxy tanpa host allowlist.

Dokumen ini menetapkan spesifikasi integrasi bertahap untuk menampilkan seluruh fitur MyRoutes **khusus di aplikasi HP (Android & iOS)** secara aman, hemat kuota, dan kompatibel ke belakang:

1. **Opsi 1 — Cuaca & Banjir:** Integrasi `POST /api/weather` dan `GET /api/flood` (filter radius `< 1 km` dari rute aktif).
2. **Opsi 2 — Rute Lalu Lintas Langsung & `maneuver` Terstruktur:** Perluasan kontrak `GET|POST /api/route` dengan `maneuver` lengkap, instruksi TomTom `coded`/`tagged`, dan `trafficSegments`.
3. **Opsi 3 — Lapisan Peta CCTV:** Integrasi `GET /api/cctvs` dan `GET|OPTIONS /api/proxy-stream` dengan allowlist host wajib terhadap SSRF.

### 1.2 Tujuan (Goals)

- **G1 — Kesiapan Medan di Aplikasi HP:** Menampilkan strip cuaca rute (`origin`, `waypoint`, `midpoint`, `destination`) serta status TMA sungai wilayah Bandung Raya (`< 1 km` dari rute) lewat chip overlay dan bottom sheet tanpa mengganggu fokus navigasi.
- **G2 — Navigasi Lalu Lintas Akurat:** Menyajikan warna kemacetan per segmen, estimasi waktu tiba (ETA) berbasis lalu lintas langsung (TomTom/Mapbox), dan pemetaan `maneuver` turn-by-turn terstruktur yang tetap kompatibel dengan 14 `TurnManeuver` eksisting.
- **G3 — Visibilitas Titik CCTV Secara Aman:** Menampilkan penanda CCTV di peta mobile dan pratinjau stream/snapshot di HP dengan proteksi SSRF, rate-limiting, dan caching yang ketat.
- **G4 — Paritas Android & iOS:** Menjamin perilaku API, cache, tema, radius kontrol/kartu, 4 layer chips, filter banjir `< 1 km`, dan konten sheet konsisten antara Android dan iOS.
- **G5 — Degradasi Halus (Graceful Fallback):** Jika MyRoutes atau upstream pihak ketiga gagal, navigasi turn-by-turn tetap berjalan memakai fallback Valhalla/OSRM yang sudah ada di Navil.

### 1.3 Non-Goals (Out of Scope)

- **NG1 — Mi Band 9 HUD / RPK Tidak Diubah Sama Sekali:** Seluruh file di `band-app/`, aset `navil.rpk`, `MapFrameRenderer.{kt,swift}`, dan `MiBandNavStreamer.{kt,swift}` **tidak disentuh** pada iterasi ini. Tidak ada penambahan `statusText` cuaca/banjir, badge ikon baru, perubahan layout Portrait/Landscape `192x490`, maupun baking layer traffic/banjir/CCTV ke frame JPEG Mi Band 9.
- **NG2:** Tidak memindahkan penyimpanan riwayat perjalanan (`TripHistoryManager`), favorit (`SavedPlacesStore`), atau perekaman GPX ke backend MyRoutes.
- **NG3:** Tidak mengganti mekanisme autentikasi/pairing BLE Mi Band 9 atau protokol chunking JPEG (`type: "jb"` / `"jc"`).
- **NG4:** Tidak menambahkan dukungan mode `BIKE`, `HIKE`, atau `WALK` ke `POST /api/route` MyRoutes pada rilis ini; MyRoutes hanya mendukung `motorcycle` dan `car`.
- **NG5:** Tidak membangun akun pengguna / login penuh pada MyRoutes untuk iterasi integrasi awal ini.

### 1.4 Anti-Goals

- **AG1 — Jangan Ekspos Open Proxy:** Dilarang merilis fitur pemutaran CCTV mobile sebelum `/api/proxy-stream` memiliki host allowlist yang tervalidasi.
- **AG2 — Jangan Polling Agresif:** Dilarang memanggil `POST /api/weather`, `GET /api/flood`, atau `GET|POST /api/route` pada setiap tick GPS atau tanpa batas cache/throttle di sisi klien.
- **AG3 — Jangan Sentuh Alur Band Eksisting:** Pemetaan `TurnManeuver` baru tidak boleh menambah enum baru yang memutus kompatibilitas `velaKey` yang sudah dipakai Mi Band 9.

---

## 2. Arsitektur Integrasi

Navil Android dan iOS bertindak sebagai klien HTTP ke MyRoutes API. Seluruh lapisan MyRoutes (cuaca, banjir, traffic segments, CCTV) hanya dirender di layar HP. Jalur pengiriman turn-by-turn ke Mi Band 9 tetap memakai pipeline eksisting tanpa perubahan.

```mermaid
flowchart LR
    subgraph Client["Aplikasi HP Navil (band-nav)"]
        AND["Navil Android (osmdroid)<br/>WeatherFloodService / RoutingService / CctvService"]
        IOS["Navil iOS (MapKit)<br/>WeatherFloodService / OsrmRouter / CctvService"]
        BAND["Mi Band 9 (tidak diubah)<br/>tetap menerima vec/jb/jc eksisting"]
    end

    subgraph MyRoutes["Backend MyRoutes (Next.js App Router)"]
        API_R["GET|POST /api/route<br/>LRU 90s"]
        API_W["POST /api/weather<br/>LRU 120s per sel 1.1km"]
        API_F["GET /api/flood<br/>s-maxage=120, swr=60"]
        API_C["GET /api/cctvs<br/>Redis + fallback file"]
        API_P["GET|OPTIONS /api/proxy-stream<br/>SSRF Allowlist Wajib"]
    end

    subgraph Upstream["Upstream Pihak Ketiga & Fallback"]
        TT["TomTom Traffic API<br/>(TOMTOM_API_KEY)"]
        MB["Mapbox Traffic API<br/>(MAPBOX_API_KEY)"]
        VH["Valhalla Publik<br/>valhalla1.openstreetmap.de"]
        OSRM["OSRM Publik<br/>router.project-osrm.org"]
        QM["Quakemon Weather<br/>gempa.ndav.my.id"]
        TR["Trafik Live Flood<br/>trafik.live/river-data/live.json"]
        CAM["Host CCTV Allowlist<br/>trafik.live / pelindung.bandung.go.id / cctv.bandungkab.go.id"]
    end

    AND -->|"kontrak eksisting (unchanged)"| BAND
    IOS -->|"kontrak eksisting (unchanged)"| BAND

    AND --> API_R
    IOS --> API_R
    AND --> API_W
    IOS --> API_W
    AND --> API_F
    IOS --> API_F
    AND --> API_C
    IOS --> API_C
    AND --> API_P
    IOS --> API_P

    API_R -->|"1. prioritas"| TT
    API_R -->|"2. fallback"| MB
    API_R -->|"3. fallback"| VH
    API_R -->|"4. fallback"| OSRM

    API_W --> QM
    API_F --> TR
    API_P --> CAM

    AND -.->|"fallback langsung saat MyRoutes down"| VH
    AND -.->|"fallback langsung"| OSRM
    IOS -.->|"fallback langsung saat MyRoutes down"| VH
    IOS -.->|"fallback langsung"| OSRM
```

---

## 3. Spesifikasi Kontrak API

### 3.1 Option 1 — Cuaca Rute (`POST /api/weather`)

Catatan: Endpoint ini juga mendukung `GET ?city=<slug>` atau `GET ?lat&lon&name` (`Cache-Control: public, s-maxage=120, stale-while-revalidate=60`), tetapi klien Navil menggunakan `POST` agar dapat mengirim 1–6 checkpoint rute dalam satu permintaan.

**Request (`POST /api/weather`):**
- Batas checkpoint: `1..6` item wajib. Input tidak valid mengembalikan `400 { ok: false, error }`.
- Upstream: `https://gempa.ndav.my.id/api/weather/forecast` (timeout `8s`). Error upstream mengembalikan `502 { ok: false, error }`.
- Saat ini belum ada header `Cache-Control` pada metode `POST`; klien wajib melakukan caching lokal.

```json
{
  "checkpoints": [
    {
      "id": "origin",
      "role": "origin",
      "label": "Titik Awal",
      "lat": -6.9175,
      "lng": 107.6191,
      "etaMinutes": 0
    },
    {
      "id": "dest",
      "role": "destination",
      "label": "Tujuan",
      "lat": -6.8611,
      "lng": 107.5939,
      "etaMinutes": 24
    }
  ]
}
```

Nilai `role` yang didukung: `"origin" | "waypoint" | "midpoint" | "destination"`.

**Response 200 (`RouteWeatherBatchResponse`):**

```json
{
  "ok": true,
  "fetchedAt": "2026-12-29T04:00:00.000Z",
  "checkpoints": [
    {
      "id": "origin",
      "role": "origin",
      "label": "Titik Awal",
      "lat": -6.9175,
      "lng": 107.6191,
      "etaMinutes": 0,
      "forecast": {
        "location": {
          "name": "Bandung",
          "admin1": "Jawa Barat",
          "latitude": -6.9175,
          "longitude": 107.6191
        },
        "timezoneAbbreviation": "WIB",
        "current": {
          "time": "2026-12-29T11:00",
          "temperature": 27,
          "apparentTemperature": 29,
          "humidity": 76,
          "precipitation": 0.2,
          "weatherCode": 61,
          "cloudCover": 80,
          "pressure": 1011,
          "windSpeed": 12,
          "windDirection": 240,
          "isDay": true,
          "conditionLabel": "Hujan Ringan",
          "icon": "rain",
          "windCompass": "BD"
        },
        "hourly": [
          {
            "time": "2026-12-29T11:00",
            "hourLabel": "11:00",
            "temperature": 27,
            "precipitationProbability": 65,
            "weatherCode": 61,
            "isDay": true,
            "conditionLabel": "Hujan Ringan",
            "icon": "rain"
          }
        ],
        "daily": [
          {
            "date": "2026-12-29",
            "dayLabel": "Selasa",
            "dateLabel": "29 Des",
            "weatherCode": 61,
            "tempMax": 29,
            "tempMin": 21,
            "precipitationProbabilityMax": 80,
            "conditionLabel": "Hujan Ringan",
            "icon": "rain"
          }
        ],
        "alert": {
          "key": "rain-risk",
          "title": "Potensi Hujan",
          "body": "Peluang hujan sedang di sepanjang koridor utara."
        }
      },
      "arrivalWeather": {
        "hourLabel": "11:00",
        "temperature": 27,
        "precipitationProbability": 65,
        "conditionLabel": "Hujan Ringan",
        "icon": "rain",
        "isDay": true
      },
      "severity": "rain"
    }
  ],
  "summary": {
    "overallSeverity": "rain",
    "headline": "Hujan ringan di titik keberangkatan dan tujuan",
    "advisory": null,
    "maxRainProbability": 65,
    "activeAlerts": [
      {
        "key": "rain-risk",
        "title": "Potensi Hujan",
        "body": "Peluang hujan sedang di sepanjang koridor utara."
      }
    ]
  }
}
```

Nilai `severity` dan `overallSeverity`: `"normal" | "rain" | "severe"`. Field `forecast.alert` dan `summary.advisory` dapat bernilai `null`.

### 3.2 Option 1 — Banjir / Tinggi Muka Air (`GET /api/flood`)

- **Request:** Tanpa parameter query. Wilayah hardcoded `"bandungRaya"` dengan batas koordinat `-7.3..-6.6, 107.3..108.1`.
- **Upstream:** `https://trafik.live/river-data/live.json` (timeout `10s`).
- **Headers:** `Cache-Control: public, s-maxage=120, stale-while-revalidate=60`.
- **Error:** `502 { ok: false, error }`.
- **Aturan Filter Klien (Android & iOS):** Saat rute aktif, pos TMA disaring dengan jarak tegak lurus `< 1 km` dari polyline rute untuk badge peringatan rute; seluruh pos tetap tersedia di sheet Banjir.

**Response 200 (`FloodResponse`):**

```json
{
  "ok": true,
  "fetchedAt": "2026-12-29T04:00:00.000Z",
  "stations": [
    {
      "id": "st-01",
      "name": "Pos Dayeuhkolot",
      "river": "Citarum",
      "area": "Kab. Bandung",
      "lat": -6.9881,
      "lng": 107.6285,
      "cm": 540,
      "deltaCm": 15,
      "status": "waspada",
      "thresholds": [
        { "label": "waspada", "cm": 500 },
        { "label": "siaga", "cm": 600 },
        { "label": "bahaya", "cm": 700 }
      ],
      "readAt": "2026-12-29T03:58:00.000Z",
      "owner": "BBWS Citarum"
    }
  ]
}
```

Nilai `status`: `"none" | "normal" | "stale" | "waspada" | "siaga" | "bahaya"`. Field `river` dan `deltaCm` dapat bernilai `null`.

### 3.3 Option 2 — Rute Lalu Lintas & `maneuver` Terstruktur (`GET|POST /api/route`)

- **Request GET:** `?originLat&originLng&destLat&destLng&travelMode=motorcycle|car` (default preset koordinat Bandung; tidak mendukung `waypoints`).
- **Request POST:**
  ```json
  {
    "origin": { "lat": -6.9175, "lng": 107.6191 },
    "destination": { "lat": -6.8611, "lng": 107.5939 },
    "waypoints": [{ "lat": -6.8901, "lng": 107.6102 }],
    "travelMode": "motorcycle"
  }
  ```
- **Error:** `500 { error }`. (Disarankan menambah validasi `400` untuk koordinat invalid pada implementasi Phase 2.)
- **Rantai Fallback:** `tomtom-traffic` -> `mapbox-traffic` -> `valhalla` -> `osrm-calibrated`.

**Response 200 (`MultiRouteResponse`) — Saat Ini (Before):**

```json
{
  "summary": {
    "origin": { "lat": -6.9175, "lng": 107.6191 },
    "destination": { "lat": -6.8611, "lng": 107.5939 },
    "distance": { "text": "8.4 km", "meters": 8400 },
    "duration": { "text": "24 mnt", "seconds": 1440 },
    "startAddress": "",
    "endAddress": ""
  },
  "coordinates": [{ "lat": -6.9175, "lng": 107.6191 }],
  "steps": [
    {
      "instruction": "Belok kiri ke Jl. Ir. H. Juanda",
      "roadName": "Jl. Ir. H. Juanda",
      "distance": { "text": "350 m", "meters": 350 },
      "duration": { "text": "1 mnt", "seconds": 60 }
    }
  ],
  "trafficSegments": [
    {
      "coordinates": [{ "lat": -6.9175, "lng": 107.6191 }],
      "congestion": "moderate",
      "color": "#eab308",
      "distance": 420,
      "duration": 95
    }
  ],
  "travelMode": "motorcycle",
  "engine": "tomtom-traffic",
  "hasLiveTraffic": true,
  "typicalDurationSeconds": 1200,
  "routes": [
    {
      "id": "route-0",
      "index": 0,
      "viaSummary": "Jl. Ir. H. Juanda",
      "isFastest": true,
      "deltaSeconds": 0,
      "deltaText": "",
      "labelAnchor": { "lat": -6.8901, "lng": 107.6102 },
      "summary": {},
      "coordinates": [],
      "steps": [],
      "trafficSegments": [],
      "travelMode": "motorcycle",
      "engine": "tomtom-traffic",
      "hasLiveTraffic": true,
      "typicalDurationSeconds": 1200
    }
  ]
}
```

**Before/After Diff `RouteStepItem` (`src/lib/routing.ts`):**

Saat ini `RouteStepItem` hanya mengirim `{ instruction, roadName?, distance, duration }` dan membuang seluruh metadata belokan pada ketiga engine (TomTom, Valhalla, OSRM). Perubahan aditif berikut wajib menjaga kompatibilitas ke belakang:

```diff
 {
   "instruction": "Belok kiri ke Jl. Ir. H. Juanda",
   "roadName": "Jl. Ir. H. Juanda",
   "distance": { "text": "350 m", "meters": 350 },
   "duration": { "text": "1 mnt", "seconds": 60 },
+  "maneuver": {
+    "type": "turn",
+    "modifier": "left",
+    "bearing_before": 12,
+    "bearing_after": 282,
+    "exit": null
+  },
+  "location": { "lat": -6.9012, "lng": 107.6134 },
+  "bearing": 282,
+  "exit": null
 }
```

Rincian perubahan engine di `myroutes/src/lib/routing.ts`:

| Engine | Kekurangan Saat Ini | Perubahan Wajib |
|---|---|---|
| **TomTom (`fetchTomTomTrafficRoutes`)** | Memakai `instructionsType=text` sehingga tidak ada kode maneuver; tidak memetakan `maneuver`, `location`, `bearing`, `exit`; **tidak mengisi `trafficSegments`**. | Ubah `instructionsType=coded` atau `tagged` (agar mendapat kode instruksi terstruktur + teks); deklarasikan tipe `TomTomInstruction` lengkap; petakan ke `maneuver.{type,modifier}`, `location`, `bearing`, `exit`; isi `trafficSegments` dari section/traffic delay TomTom (warna `#22c55e`, `#eab308`, `#f97316`, `#dc2626`). |
| **Mapbox** | Field `maneuver` hanya dipakai untuk membangun teks; `bearing` dan `exit` tidak diteruskan. | Teruskan `maneuver.type`, `maneuver.modifier`, `bearing_before`, `bearing_after`, `location`, dan `exit` ke `RouteStepItem`. |
| **Valhalla** | Tipe `ValhallaManeuver` belum mendeklarasikan kode maneuver numerik, `exit`, dan koordinat titik belokan. | Deklarasikan field `type`, `begin_shape_index`, `roundabout_exit_count` dan petakan ke `maneuver.{type,modifier}`, `location` (dari index polyline), `exit`. |
| **OSRM** | `OSRMStep.maneuver.{type,modifier,location}` sudah ada pada respons, tetapi dibuang setelah membentuk `instruction`. | Teruskan `type`, `modifier`, `bearing_before`, `bearing_after`, `location: { lat: loc[1], lng: loc[0] }`, dan `exit` (bila ada). |

### 3.4 Option 3 — Daftar CCTV (`GET /api/cctvs`)

- **Request:** Tanpa parameter query.
- **Sumber:** Redis (`cctv:trafik_list` + `cctv:status`, timeout `150ms` + backoff `60s`), fallback ke `public/cctvs.json` atau `src/data/cctvs.json`.
- **Headers saat ini:** `Cache-Control: no-store, max-age=0` (disarankan dioptimasi di Phase 3, lihat Bagian 7).

**Response 200:**

```json
{
  "source": "redis+status",
  "count": 1,
  "data": [
    {
      "id": "bdg-dago-01",
      "groupId": "dago",
      "name": "Simpang Dago",
      "area": "Bandung",
      "owner": "Dishub Kota Bandung",
      "angleLabel": "Arah Selatan",
      "lat": -6.8851,
      "lng": 107.6135,
      "streamUrl": "https://pelindung.bandung.go.id/...",
      "streamType": "hls",
      "sourceUrl": "https://pelindung.bandung.go.id",
      "region": "bandung",
      "online": true
    }
  ]
}
```

Catatan parsing di klien: `lat` dan `lng` bertipe `number | string`, sehingga model Android/iOS wajib mengonversi aman (`toDoubleOrNull()` / `Double(str)`). Nilai `streamType`: `"hls" | "frame" | "image"`.

### 3.5 Option 3 — Proxy Stream CCTV (`GET|OPTIONS /api/proxy-stream?url=<encoded>`)

- Menulis ulang URI segmen `.m3u8` ke `/api/proxy-stream?url=...`, menambahkan header `Referer`/`Origin` untuk `trafik.live` dan `pelindung.bandung.go.id`, serta auto-repair token kedaluwarsa untuk `cctv.bandungkab.go.id`.
- Mengalirkan biner segmen TS atau frame gambar secara langsung.
- **Perilaku Error Saat Ini:**
  - `400`: query `url` kosong.
  - **Upstream `404` mengembalikan HTTP `200` JSON** `{ error: "Stream not available", message, url, status: 404 }` — klien **wajib** memeriksa `Content-Type` JSON dan field `status`/`error` atau endpoint perlu diseragamkan ke `404`/`502` di Phase 3.
  - Status non-OK lain diteruskan apa adanya; timeout mengembalikan `504` (`12s` Bandung Kab / `30s` lainnya); exception mengembalikan `500`.
- **Headers:** `Access-Control-Allow-Origin: *`, `Cache-Control: no-cache, no-store, must-revalidate`.
- **Wajib Phase 3 (SSRF Gate):** Tambahkan allowlist host ketat sebelum digunakan dari Navil mobile (rincian di Bagian 7.3).

---

## 4. Perubahan Model Data

### 4.1 Android (`com.navil.android`)

**File `NavModels.kt`:**
- Tambah model baru:
  - `WeatherSeverity` (`NORMAL`, `RAIN`, `SEVERE`), `RouteWeatherCheckpoint`, `RouteWeatherSummary`, `FloodStation`, `FloodStatus` (`NONE`, `NORMAL`, `STALE`, `WASPADA`, `SIAGA`, `BAHAYA`).
  - `TrafficSegment` (`coordinates: List<GeoCoord>`, `congestion: String`, `colorHex: String`, `distanceMeters: Double`, `durationSeconds: Double`).
  - `CctvCamera` (`id`, `groupId`, `name`, `area`, `owner`, `angleLabel`, `lat: Double`, `lng: Double`, `streamUrl`, `streamType`, `online: Boolean?`).
- Perluas `TurnManeuver` (14 nilai eksisting tetap dipertahankan agar kompatibel dengan Mi Band 9 tanpa perubahan apa pun):
  - Tambah helper `fromMyRoutes(type: String?, modifier: String?, exit: Int?)` yang memetakan `maneuver.type` + `maneuver.modifier` ke 14 enum eksisting (`STRAIGHT`, `TURN_LEFT`, `TURN_RIGHT`, `SLIGHT_LEFT`, `SLIGHT_RIGHT`, `SHARP_LEFT`, `SHARP_RIGHT`, `KEEP_LEFT`, `KEEP_RIGHT`, `FORK_LEFT`, `FORK_RIGHT`, `ROUNDABOUT`, `U_TURN`, `ARRIVE`), dengan fallback ke `fromOsrm(type, modifier)`.
- Perluas `RouteData`:
  - `trafficSegments: List<TrafficSegment> = emptyList()`
  - `engine: String? = null` (`"tomtom-traffic" | "mapbox-traffic" | "valhalla" | "osrm-calibrated"`)
  - `hasLiveTraffic: Boolean = false`
  - `typicalDurationSeconds: Double? = null`
- Perluas `NavUiState`:
  - `routeWeather: RouteWeatherSummary? = null`
  - `floodStations: List<FloodStation> = emptyList()`
  - `nearbyFloodStations: List<FloodStation> = emptyList()` (hasil filter `< 1 km` dari polyline rute)
  - `cctvCameras: List<CctvCamera> = emptyList()`
  - `selectedCctv: CctvCamera? = null`
  - `showTrafficLayer: Boolean`, `showWeatherLayer: Boolean`, `showFloodLayer: Boolean`, `showCctvLayer: Boolean`

**File `TravelMode.kt`:**
- Tambah pemetaan `toMyRoutesMode(): String?`: `MOTOR -> "motorcycle"`, `CAR -> "car"`, selain itu (`BIKE`, `HIKE`, `WALK`) mengembalikan `null` (tetap lewat Valhalla/OSRM langsung).

**File `BandPreferences.kt`:**
- Preferensi baru (disimpan di `SharedPreferences`):
  - `myRoutesBaseUrl: String` (default konfigurasi produksi, dapat dioverride untuk staging/dev)
  - `useLiveTraffic: Boolean = true`
  - `showTrafficLayer: Boolean = true`
  - `showWeatherLayer: Boolean = true`
  - `showFloodLayer: Boolean = true`
  - `showCctvLayer: Boolean = false` (default off agar hemat data/baterai dan tidak memenuhi peta)

### 4.2 iOS (SwiftUI)

**File `ios/Models/NavModels.swift`:**
- Tambah struct `Codable`: `RouteWeatherSummary`, `RouteWeatherCheckpoint`, `FloodStation`, `FloodStatus`, `TrafficSegment`, `CctvCamera` (custom decoder untuk `lat`/`lng` bertipe `Double` atau `String`).
- Tambah factory `TurnManeuver.fromMyRoutes(type: String?, modifier: String?, exit: Int?)` yang tetap memetakan ke 14 case eksisting dan `velaKey` yang tidak berubah.

**File `ios/Services/NavRoute.swift`:**
- Perluas `NavRoute`:
  - `trafficSegments: [TrafficSegment] = []`
  - `engine: String? = nil`
  - `hasLiveTraffic: Bool = false`
  - `typicalDurationSeconds: TimeInterval? = nil`

**Preferensi iOS (`BandHomeTabView.swift` / `BandSetupTabView.swift`):**
- Gunakan `@AppStorage` dengan key paritas Android: `myRoutesBaseUrl`, `useLiveTraffic`, `showTrafficLayer`, `showWeatherLayer`, `showFloodLayer`, `showCctvLayer`.

---

## 5. Desain UX & Token Tema (Mobile)

### 5.1 Token Tema (Paritas Android & iOS)

Seluruh komponen baru wajib memakai token warna dari audit #3 (`colors.xml`, `values-night/colors.xml`, `themes.xml`, dan `NavilTheme.swift`):

| Token | Light Mode | Dark Mode | Penggunaan Integrasi MyRoutes |
|---|---|---|---|
| `bg` | `#F4F4F5` (iOS `pageBg #FFFFFF`) | `#09090B` | Latar sheet & kartu pengaturan |
| `surface` | `#FFFFFF` | `#121215` | Kartu overlay chip, strip cuaca rute, bottom sheet banjir/CCTV |
| `surfaceMuted` | `#F4F4F5` | `#18181B` | Latar chip non-aktif, area loading snapshot |
| `border` | `#E4E4E7` | `#27272A` | Garis tepi `NavilHairline` / `bg_card_hairline` |
| `ink` | `#18181B` | `#F4F4F5` | Teks utama, nama pos sungai & kamera CCTV |
| `muted` | `#52525B` (iOS `#71717A`) | `#A1A1AA` | Label sekunder, timestamp `readAt`, sumber data |
| `teal` | `#0F766E` | `#14B8A6` | Status aktif toggle layer, rute normal/lancar |
| `tealSoft` | `#E6F4F2` | `#112E2B` | Latar pill aktif layer chip |
| `warning` | `#B45309` | `#FBBF24` (iOS `#F59E0B`) | Status `rain`, banjir `waspada`, traffic sedang |
| `danger` | `#DC2626` | `#DC2626` | Status `severe`, banjir `siaga`/`bahaya`, traffic macet |
| `dangerText` | `#B91C1C` | `#F87171` | Teks badge peringatan pada kartu terang/gelap |

Radius mengikuti `NavilRadius`: kontrol/chip `12dp/pt`, kartu/sheet `16dp/pt`.

**Skema warna `trafficSegments` (dari `/api/route`):**
- Lancar: `#22C55E`
- Sedang: `#EAB308`
- Padat: `#F97316`
- Macet total: mengikuti token `danger` `#DC2626`

### 5.2 Empat Layer Chips, Strip Cuaca Rute, & Bottom Sheets

- **4 Layer Chips Horizontal:** Tepat di bawah kotak pencarian & 5 pill `TravelMode` (`fragment_navigation.xml` / `NavigationTabView.swift`), tampilkan baris chip horizontal (dapat di-scroll pada layar sempit):
  1. **Chip `Traffic`:** Toggle layer polyline kemacetan + menampilkan delta ETA (`+6 mnt`) bila `hasLiveTraffic == true`.
  2. **Chip `Cuaca`:** Toggle strip cuaca rute + menampilkan ringkasan ikon cuaca tujuan & suhu.
  3. **Chip `Banjir`:** Toggle marker pos TMA sungai di peta + badge angka/merah bila ada pos `waspada`/`siaga`/`bahaya` dalam radius `< 1 km` dari rute; tap membuka **Sheet Banjir**.
  4. **Chip `CCTV`:** Toggle marker kamera CCTV di peta (default off).
- **Strip Cuaca Rute:** Baris kartu ringkas (`surface`, radius `16`) di atas area kontrol bawah atau tepat di bawah chip saat rute aktif dan layer `Cuaca` menyala. Menampilkan checkpoint berurutan (`origin` -> `midpoint` -> `destination`) dengan ikon kondisi, suhu, peluang hujan (`arrivalWeather.precipitationProbability`), dan warna status (`normal` / `rain` / `severe`).
- **Sheet Banjir:** Daftar kartu pos TMA Bandung Raya (pos `< 1 km` dari rute dikelompokkan di atas dengan badge jarak, diikuti pos lain wilayah Bandung Raya). Setiap kartu menampilkan `name`, `river`, `area`, `cm`, `deltaCm`, `status`, ambang `thresholds`, `readAt`, dan `owner`.
- **Sheet CCTV:** Dibuka saat pengguna mengetuk marker CCTV di peta. Menampilkan nama kamera, `area`, `angleLabel`, status `online`/offline, serta pemutar stream/snapshot yang mengambil data dari `/api/proxy-stream?url=<encoded>`. Jika status `404` atau offline, tampilkan state kosong dengan tombol "Coba Lagi" dan tautan `sourceUrl`.
- **Pengaturan:** Toggle `Lalu Lintas Langsung` dan URL `myRoutesBaseUrl` diletakkan di `fragment_band_home.xml` / `fragment_band_setup.xml` (Android) dan `BandHomeTabView.swift` / `BandSetupTabView.swift` (iOS).

---

## 6. Matriks Paritas Android vs iOS

### 6.1 Komponen yang 100% Seragam

| Aspek | Kontrak Seragam (Android & iOS) |
|---|---|
| **Kontrak API & Cache TTL** | Request/response identik untuk `/api/route`, `/api/weather`, `/api/flood`, `/api/cctvs`, `/api/proxy-stream`; TTL cache client identik (Bagian 7.1). |
| **Token Tema Light/Dark** | Seluruh hex token (`bg`, `surface`, `surfaceMuted`, `border`, `ink`, `muted`, `teal`, `tealSoft`, `warning`, `danger`, `dangerText`) & warna traffic segments (`#22C55E`, `#EAB308`, `#F97316`, `#DC2626`). |
| **Radius Sudut** | `control = 12` (`dp`/`pt`) untuk chip/tombol, `card = 16` (`dp`/`pt`) untuk strip/kartu/sheet. |
| **4 Layer Chips** | Urutan dan label identik: `Traffic`, `Cuaca`, `Banjir`, `CCTV` (default `CCTV` off). |
| **Strip Cuaca Rute** | Menampilkan urutan checkpoint (`origin`, `midpoint`, `destination`) dengan ikon kondisi, suhu, peluang hujan tiba, dan indikator `severity`. |
| **Isi Sheet Banjir & CCTV** | Struktur informasi, pengelompokan pos `< 1 km` dari rute, status `none..bahaya`, fallback offline/404 CCTV, tombol "Coba Lagi", dan kredit sumber data identik. |
| **`TravelMode` & `TurnManeuver`** | `MOTOR`/`CAR` -> `motorcycle`/`car`; `BIKE`/`HIKE`/`WALK` tetap bypass MyRoutes. 14 enum `TurnManeuver` & pemetaan `fromMyRoutes` identik. |
| **Radius Filter Banjir** | Ambang `< 1 km` dari polyline rute aktif untuk badge peringatan pada chip `Banjir` dan grup prioritas di sheet Banjir. |
| **Fallback Otomatis Valhalla/OSRM** | Saat `/api/route` timeout/5xx atau mode non-motor/mobil, otomatis jatuh ke Valhalla/OSRM lokal tanpa memutus sesi navigasi. |

### 6.2 Perbedaan Tipis Native

| Komponen | Android (`com.navil.android`) | iOS (SwiftUI) |
|---|---|---|
| **Engine Peta** | `org.osmdroid.views.MapView` (`Polyline`, `Marker`, `RouteMarkersOverlay.kt`) | `MapKit` SwiftUI (`Map`, `MapPolyline`, `Annotation`) |
| **Komponen Sheet** | `BottomSheetDialogFragment` (Material 3) | SwiftUI `.sheet` |
| **Playback CCTV** | `Media3 ExoPlayer` untuk `streamType: "hls"` atau polling frame snapshot untuk `"frame"`/`"image"` | `AVPlayer` native untuk `hls` atau pemuatan gambar/polling snapshot untuk `"frame"`/`"image"` |
| **Penyimpanan Lokal & Cache** | `SharedPreferences` (`BandPreferences.kt`) + file cache lokal | `@AppStorage` + `URLCache` |

---

## 7. Caching, Rate-Limiting, Fallback & Keamanan

### 7.1 Matriks Caching Server & Client

| Endpoint | Cache Server Saat Ini | Rekomendasi Server | Cache & Throttle Client (Android & iOS) |
|---|---|---|---|
| `GET\|POST /api/route` | LRU in-memory `90s` (`max 120`) | Pertahankan; idealnya pindahkan ke Redis jika multi-instance. | Cache per koordinat dibulatkan 4 desimal (`~11m`) + `travelMode` selama `60–90s`. Re-fetch hanya saat rute berubah, `isOffRoute`, atau refresh manual. |
| `GET /api/flood` | `s-maxage=120, swr=60` | Pertahankan. | Poll setiap `120–180s` hanya saat layar peta aktif atau navigasi berjalan. Jangan poll di background saat idle. |
| `POST /api/weather` | LRU in-memory `120s` per sel 2 desimal (`~1.1km`, `max 160`) | Tambah header cache/deduplikasi jika memungkinkan; pertahankan batas `1..6` checkpoint. | Cache per rute/sel selama `180–300s`. Panggil ulang hanya saat rute baru dibuat, reroute signifikan, atau setiap `>= 5 menit`. |
| `GET /api/cctvs` | `no-store, max-age=0` (kena Redis/disk tiap request) | Pisahkan cache daftar statis (`s-maxage=600, swr=300`) dari status online (`s-maxage=60`). | Cache daftar kamera `10–30 menit` di disk/memori; perbarui status `online` setiap `60–120s` **hanya saat layer CCTV aktif**. |
| `GET\|OPTIONS /api/proxy-stream` | `no-cache, no-store, must-revalidate` | Wajib tetap `no-store`. | Jangan cache video HLS; hanya buka stream saat Sheet CCTV terbuka dan langsung batalkan saat sheet ditutup. |

### 7.2 Strategi Fallback & Resiliensi

- **Rute (`/api/route`):** Server menjalankan rantai `TomTom -> Mapbox -> Valhalla -> OSRM`. Di sisi klien, jika `/api/route` gagal (timeout, HTTP `5xx`, atau jaringan MyRoutes bermasalah), Navil langsung fallback ke klien Valhalla/OSRM yang sudah ada di `RoutingService.kt` / `OsrmRouter.swift` (dengan circuit breaker pola `HostCircuitBreaker.kt`).
- **Cuaca & Banjir:** Kegagalan `/api/weather` atau `/api/flood` (termasuk `502` dari `gempa.ndav.my.id` atau `trafik.live` yang tanpa SLA) **tidak boleh** memblokir atau membatalkan navigasi aktif. Tampilkan indikator *stale* dengan data cache terakhir atau sembunyikan strip/badge sementara.
- **Travel Mode Non-Motor/Mobil:** Permintaan `BIKE`, `HIKE`, `WALK` langsung menuju Valhalla/OSRM Navil tanpa memukul MyRoutes.
- **Toleransi Skema:** Jika respons `/api/route` belum memuat `maneuver` (mis. saat masa transisi backend), klien mem-fallback ke parser lokal/OSRM lama atau teks `instruction`.

### 7.3 Keamanan, SSRF Allowlist, CORS, & Kuota

1. **SSRF Host Allowlist Wajib pada `/api/proxy-stream` (Blocker Rilis Phase 3):**
   - Saat ini `/api/proxy-stream` menerima parameter `url` apa saja -> risiko SSRF ke jaringan internal/metadata cloud dan amplifikasi bandwidth.
   - Wajib validasi sebelum `fetch()`:
     - Hanya izinkan skema `https://` (atau `http://` jika memang ada host resmi dalam allowlist yang belum HTTPS).
     - Tolak alamat IP privat/loopback/link-local/metadata (`127.0.0.0/8`, `10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`, `169.254.0.0/16`, `::1`, `localhost`).
     - Wajib cocok dengan **allowlist hostname resmi**, minimal mencakup `trafik.live`, `pelindung.bandung.go.id`, `cctv.bandungkab.go.id`, plus hostname lain yang benar-benar ada pada data `cctvs.json` / Redis saat audit implementasi.
     - Validasi ulang URL tujuan setiap kali mengikuti HTTP redirect (`redirect: "manual"` atau cek ulang sebelum follow) dan setiap URI segmen `.m3u8` yang di-rewrite.
     - Kembalikan `403 Forbidden` jika host di luar allowlist.
2. **Standarisasi HTTP Status `/api/proxy-stream`:**
   - Ubah perilaku upstream `404` yang saat ini mengembalikan HTTP `200` JSON menjadi HTTP `404` atau `502` JSON konsisten, agar klien Android/iOS tidak salah memperlakukan respons error sebagai stream valid.
3. **CORS (`next.config.js`):**
   - Klien native Android/iOS tidak diblokir CORS, namun WebView/browser client akan gagal memanggil `/api/route`, `/api/flood`, `/api/weather`, dan `/api/cctvs` karena header CORS global belum dikonfigurasi.
   - Tambahkan konfigurasi header CORS eksplisit hanya untuk origin terpercaya di `next.config.js` (hindari `*` untuk endpoint yang berbiaya kuota jika diakses dari browser).
4. **Mitigasi Tanpa Auth & Kuota Upstream:**
   - Seluruh 5 endpoint saat ini publik tanpa autentikasi; `TOMTOM_API_KEY` dan `MAPBOX_*` memiliki kuota berbayar, sementara `valhalla1.openstreetmap.de` dan `router.project-osrm.org` memiliki batas fair-use ketat.
   - Terapkan rate-limiting per-IP (di edge/middleware atau Redis) pada `/api/route` dan `/api/proxy-stream`, serta pertimbangkan header app-key / token sederhana (dikenali rate-limiter) bagi klien Navil sebelum trafik publik meningkat.

---

## 8. Rencana Rilis Bertahap

### Phase 1 — Weather & Flood (Mobile Only)

- **Lingkup:** `POST /api/weather` dan `GET /api/flood` di Android & iOS, chip `Cuaca` & `Banjir`, strip cuaca rute, filter banjir `< 1 km` dari rute, marker banjir di peta mobile, dan Sheet Banjir.
- **Perubahan MyRoutes:** Opsional/minimal (tidak memblokir), hanya verifikasi respons stabil dan pertimbangan header cache.
- **Perubahan Mi Band 9 / RPK:** **Tidak ada.**

### Phase 2 — Route `maneuver` Terstruktur & Live Traffic (Mobile Only)

- **Lingkup:**
  - `myroutes`: perluas `RouteStepItem` (`maneuver.type`, `maneuver.modifier`, `bearing_before`, `bearing_after`, `bearing`, `location`, `exit`), ubah TomTom `instructionsType` ke `coded` atau `tagged`, dan isi `trafficSegments` dari TomTom.
  - `band-nav`: integrasi `GET|POST /api/route` untuk `MOTOR`/`CAR`, mapping `TurnManeuver.fromMyRoutes`, chip `Traffic`, render segmen polyline berwarna di `osmdroid` / `MapKit`, dan delta ETA di UI HP.
- **Fallback:** Tetap ke Valhalla/OSRM lokal jika MyRoutes error atau mode non-motor/mobil.
- **Perubahan Mi Band 9 / RPK:** **Tidak ada.**

### Phase 3 — CCTV Map Layer & Security Hardening (Mobile Only)

- **Lingkup Wajib (Gate Rilis):**
  - Hardening `myroutes`: SSRF host allowlist pada `/api/proxy-stream`, tolak IP privat/redirect ilegal, perbaiki HTTP `200` pada upstream `404`, tambah rate-limiting per-IP pada `/api/route` & `/api/proxy-stream`, serta konfigurasi CORS di `next.config.js` dan optimasi cache `/api/cctvs`.
  - `band-nav`: `CctvService` Android/iOS, chip `CCTV` (default off), marker kamera di peta mobile, dan Sheet CCTV (`Media3 ExoPlayer` / polling frame snapshot di Android; `AVPlayer` native di iOS).
- **Perubahan Mi Band 9 / RPK:** **Tidak ada.**

---

## 9. Kriteria Penerimaan & Rencana Uji

### Checklist Phase 1 (Weather & Flood)
- [ ] `POST /api/weather` mengirim 1–6 checkpoint rute (tidak pernah >6) dan menampilkan strip cuaca rute (`origin`, `midpoint`, `destination`) dengan `severity` (`normal|rain|severe`) serta `arrivalWeather`.
- [ ] Re-POST cuaca tidak terjadi saat perangkat hanya bergeser `< 1 km` dalam rentang `< 180s`.
- [ ] `GET /api/flood` dipolling minimal tiap `120–180s` saat aktif, berhenti saat idle/background, dan menyaring pos TMA `< 1 km` dari rute untuk badge chip `Banjir` dan grup prioritas di Sheet Banjir.
- [ ] Saat `gempa.ndav.my.id` atau `trafik.live` mengembalikan `502` / timeout, navigasi tetap berjalan tanpa crash atau dialog error yang memblokir.
- [ ] Paritas tema Light/Dark, radius `12`/`16`, dan konten Sheet Banjir cocok di Android dan iOS.
- [ ] Tidak ada perubahan pada `band-app/`, `navil.rpk`, `MapFrameRenderer`, atau `MiBandNavStreamer`.

### Checklist Phase 2 (Route `maneuver` + Live Traffic)
- [ ] Respons `/api/route` menyertakan `maneuver.type`, `maneuver.modifier`, `location`, `bearing`, dan `exit` (jika bundaran) pada engine `tomtom-traffic`, `mapbox-traffic`, `valhalla`, dan `osrm-calibrated`.
- [ ] Engine `tomtom-traffic` memakai `instructionsType=coded`/`tagged` dan mengisi `trafficSegments` dengan koordinat + kode warna valid (`#22C55E`, `#EAB308`, `#F97316`, `#DC2626`).
- [ ] Seluruh `TurnManeuver` dari `fromMyRoutes` memetakan benar ke 14 enum eksisting (termasuk `roundaboutExit`) sehingga alur Mi Band 9 eksisting tetap utuh tanpa perubahan kode band.
- [ ] Mode `BIKE`, `HIKE`, dan `WALK` tetap dirutekan lewat Valhalla/OSRM tanpa memanggil MyRoutes.
- [ ] Mematikan koneksi atau memaksa `500` pada `/api/route` memicu fallback otomatis ke Valhalla/OSRM lokal tanpa memutus sesi navigasi.
- [ ] Segmen polyline berwarna dan delta ETA tampil selaras di `osmdroid` (Android) dan `MapKit` (iOS).

### Checklist Phase 3 (CCTV Layer + Security Hardening)
- [ ] Request ke `/api/proxy-stream?url=http://127.0.0.1/...`, `http://169.254.169.254/...`, atau domain di luar allowlist mengembalikan `403 Forbidden`.
- [ ] Upstream `404` pada `/api/proxy-stream` tidak lagi mengembalikan HTTP `200` (dan ditangani eksplisit tanpa crash di ExoPlayer/`AVPlayer`).
- [ ] Redirect ke host di luar allowlist diblokir.
- [ ] Daftar CCTV di-cache `10–30 menit`; `lat`/`lng` berupa string maupun angka keduanya ter-parse tanpa gagal.
- [ ] Membuka Sheet CCTV memutar HLS/snapshot secara native (Android: `Media3 ExoPlayer` / polling frame; iOS: `AVPlayer`), dan menutup sheet langsung menghentikan koneksi stream.
- [ ] Rate-limiter membatasi request berlebih ke `/api/route` dan `/api/proxy-stream` tanpa memblokir penggunaan normal Navil.

---

## 10. Daftar File yang Akan Disentuh

> **Catatan:** File di `band-app/`, aset `navil.rpk`, `MapFrameRenderer.{kt,swift}`, dan `MiBandNavStreamer.{kt,swift}` **sengaja tidak dimasukkan** karena tidak berubah.

### 10.1 Repo `band-nav` (`/home/muliaabdi/Projects/band-nav`)

**Android (`android/app/src/main/java/com/navil/android/...` & `res/...`):**
- `data/WeatherFloodService.kt` *(baru — Phase 1)*
- `data/CctvService.kt` *(baru — Phase 3)*
- `data/RoutingService.kt` *(ubah — Phase 2: klien `/api/route` + fallback Valhalla/OSRM)*
- `data/ValhallaRoute.kt` *(ubah — Phase 2: fallback tetap kompatibel)*
- `model/NavModels.kt` *(ubah — Phase 1–3: model cuaca, banjir, traffic, CCTV, `TurnManeuver.fromMyRoutes`, `RouteData`, `NavUiState`)*
- `model/TravelMode.kt` *(ubah — Phase 2: `toMyRoutesMode()`)*
- `service/BandPreferences.kt` *(ubah — Phase 1–3: toggle 4 layer + `useLiveTraffic` + `myRoutesBaseUrl`)*
- `service/NavigationRepository.kt` *(ubah — Phase 1–3: orkestrasi fetch, filter banjir `< 1 km`, cache, state)*
- `ui/NavigationFragment.kt` *(ubah — Phase 1–3: 4 layer chips, strip cuaca rute, polyline traffic, `BottomSheetDialogFragment` Banjir & CCTV)*
- `ui/RouteMarkersOverlay.kt` *(ubah — Phase 1 & 3: marker banjir & CCTV di `osmdroid`)*
- `res/layout/fragment_navigation.xml` *(ubah — Phase 1–3: baris 4 layer chips & strip cuaca rute)*
- `res/layout/fragment_band_home.xml` *(ubah — Phase 1–3: toggle fitur)*
- `res/layout/fragment_band_setup.xml` *(ubah — Phase 1–3: konfigurasi opsional `myRoutesBaseUrl`)*

**iOS (`ios/...`):**
- `Services/WeatherFloodService.swift` *(baru — Phase 1)*
- `Services/CctvService.swift` *(baru — Phase 3)*
- `Models/NavModels.swift` *(ubah — Phase 1–3: struct Codable & `TurnManeuver.fromMyRoutes`)*
- `Services/NavRoute.swift` *(ubah — Phase 2: `trafficSegments`, `engine`, `hasLiveTraffic`, `typicalDurationSeconds`)*
- `Services/OsrmRouter.swift` *(ubah — Phase 2: integrasi `/api/route` + fallback Valhalla/OSRM)*
- `Services/NavigationEngine.swift` *(ubah — Phase 1–3: orkestrasi cuaca, banjir `< 1 km`, traffic, CCTV)*
- `Views/NavigationTabView.swift` *(ubah — Phase 1–3: 4 layer chips, strip cuaca rute, `MapPolyline` traffic, `Annotation` CCTV, `.sheet` Banjir & CCTV)*
- `Views/BandHomeTabView.swift` *(ubah — Phase 1–3: `@AppStorage` toggle)*
- `Views/BandSetupTabView.swift` *(ubah — Phase 1–3: konfigurasi `myRoutesBaseUrl`)*

### 10.2 Repo `myroutes` (`/home/muliaabdi/www/myroutes`)

- `src/lib/routing.ts` *(ubah — Phase 2: `RouteStepItem` lengkap dengan `maneuver`, `location`, `bearing`, `exit`; TomTom `coded`/`tagged` + `trafficSegments`; tipe `ValhallaManeuver` & `TomTomInstruction`)*
- `src/app/api/route/route.ts` *(ubah — Phase 2 & 3: validasi input `400`, rate-limiting)*
- `src/app/api/proxy-stream/route.ts` *(ubah — Phase 3: SSRF host allowlist wajib, proteksi redirect, perbaikan status `404` -> non-200, rate-limiting)*
- `src/app/api/cctvs/route.ts` *(ubah — Phase 3: header cache daftar statis vs status online)*
- `src/app/api/weather/route.ts` *(ubah opsional — Phase 1: penyempurnaan header/deduplikasi POST)*
- `next.config.js` *(ubah — Phase 3: konfigurasi header CORS terkontrol)*
