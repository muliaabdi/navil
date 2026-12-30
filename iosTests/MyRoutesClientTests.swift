import CoreLocation
import XCTest
@testable import Navil

final class MyRoutesClientTests: XCTestCase {

    func testDecodeWeatherResponse() throws {
        let json = """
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
                "current": {
                  "time": "2026-12-29T11:00",
                  "temperature": 27,
                  "conditionLabel": "Hujan Ringan",
                  "icon": "rain"
                },
                "alert": {
                  "key": "rain-risk",
                  "title": "Potensi Hujan",
                  "body": "Peluang hujan sedang."
                }
              },
              "arrivalWeather": {
                "hourLabel": "11:00",
                "temperature": 26,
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
            "headline": "Hujan ringan di rute",
            "advisory": null,
            "maxRainProbability": 65,
            "activeAlerts": [
              {
                "key": "rain-risk",
                "title": "Potensi Hujan",
                "body": "Peluang hujan sedang."
              }
            ]
          }
        }
        """.data(using: .utf8)!

        let response = try MyRoutesClient.decodeWeather(json)
        XCTAssertTrue(response.ok)
        XCTAssertEqual(response.checkpoints.count, 1)
        XCTAssertEqual(response.checkpoints[0].role, "origin")
        XCTAssertEqual(response.checkpoints[0].arrivalWeather?.precipitationProbability, 65)
        XCTAssertEqual(response.checkpoints[0].displayTemperature, 26)
        XCTAssertEqual(response.checkpoints[0].forecast?.alert?.title, "Potensi Hujan")
        XCTAssertEqual(response.summary?.overallSeverity, "rain")
    }

    func testDecodeFloodResponseAndNearbyFilter() throws {
        let json = """
        {
          "ok": true,
          "fetchedAt": "2026-12-29T04:00:00.000Z",
          "stations": [
            {
              "id": "st-near",
              "name": "Pos Dayeuhkolot",
              "river": "Citarum",
              "area": "Kab. Bandung",
              "lat": -6.9180,
              "lng": 107.6195,
              "cm": 540,
              "deltaCm": 15,
              "status": "waspada",
              "thresholds": [
                { "label": "waspada", "cm": 500 },
                { "label": "siaga", "cm": 600 }
              ],
              "readAt": "2026-12-29T03:58:00.000Z",
              "owner": "BBWS Citarum"
            },
            {
              "id": "st-far",
              "name": "Pos Jauh",
              "river": null,
              "area": "Kab. Bandung Barat",
              "lat": -6.8000,
              "lng": 107.4000,
              "cm": 120,
              "deltaCm": null,
              "status": "normal",
              "thresholds": [],
              "readAt": "2026-12-29T03:58:00.000Z",
              "owner": "BBWS Citarum"
            }
          ]
        }
        """.data(using: .utf8)!

        let response = try MyRoutesClient.decodeFlood(json)
        XCTAssertTrue(response.ok)
        XCTAssertEqual(response.stations.count, 2)
        XCTAssertTrue(response.stations[0].isAlertStatus)
        XCTAssertNil(response.stations[1].river)
        XCTAssertNil(response.stations[1].deltaCm)

        let routeCoords = [
            CLLocationCoordinate2D(latitude: -6.9175, longitude: 107.6191),
            CLLocationCoordinate2D(latitude: -6.9100, longitude: 107.6191)
        ]
        let nearby = MyRoutesClient.filterNearbyFloodStations(response.stations, along: routeCoords)
        XCTAssertEqual(nearby.map(\.id), ["st-near"])
        XCTAssertLessThan(nearby[0].distanceMeters, 1_000)
    }

    func testDecodeCctvsHandlesNumericAndStringCoordinates() throws {
        let json = """
        {
          "source": "redis+status",
          "count": 2,
          "data": [
            {
              "id": "cam-num",
              "name": "Simpang Dago",
              "area": "Bandung",
              "lat": -6.8851,
              "lng": 107.6135,
              "streamUrl": "https://pelindung.bandung.go.id/live.m3u8",
              "streamType": "hls",
              "online": true
            },
            {
              "id": "cam-str",
              "name": "Pasteur",
              "lat": "-6.8902",
              "lng": "107.5890",
              "streamUrl": "https://trafik.live/frame.jpg",
              "streamType": "frame",
              "online": false
            }
          ]
        }
        """.data(using: .utf8)!

        let cameras = try MyRoutesClient.decodeCctvs(json)
        XCTAssertEqual(cameras.count, 2)
        XCTAssertEqual(cameras[0].lat, -6.8851, accuracy: 1e-5)
        XCTAssertTrue(cameras[0].isHls)
        XCTAssertEqual(cameras[1].lat, -6.8902, accuracy: 1e-5)
        XCTAssertEqual(cameras[1].lng, 107.5890, accuracy: 1e-5)
        XCTAssertFalse(cameras[1].isHls)
    }

    func testDecodeRouteBuildsNavRouteWithManeuversAndTrafficSegments() throws {
        let json = """
        {
          "summary": {
            "origin": { "lat": -6.9175, "lng": 107.6191 },
            "destination": { "lat": -6.8611, "lng": 107.5939 },
            "distance": { "text": "8.4 km", "meters": 8400 },
            "duration": { "text": "24 mnt", "seconds": 1440 }
          },
          "coordinates": [
            { "lat": -6.9175, "lng": 107.6191 },
            { "lat": -6.9012, "lng": 107.6134 },
            { "lat": -6.8611, "lng": 107.5939 }
          ],
          "steps": [
            {
              "instruction": "Belok kiri ke Jl. Ir. H. Juanda",
              "roadName": "Jl. Ir. H. Juanda",
              "distance": { "text": "350 m", "meters": 350 },
              "duration": { "text": "1 mnt", "seconds": 60 },
              "maneuver": {
                "type": "turn",
                "modifier": "left",
                "bearingAfter": 282
              },
              "location": { "lat": -6.9012, "lng": 107.6134 }
            },
            {
              "instruction": "Keluar bundaran ke-2",
              "roadName": "Jl. Setiabudi",
              "distance": { "text": "1.2 km", "meters": 1200 },
              "duration": { "text": "3 mnt", "seconds": 180 },
              "maneuver": {
                "type": "roundabout",
                "exit": 2,
                "bearing_after": 350
              },
              "location": { "lat": -6.8611, "lng": 107.5939 }
            }
          ],
          "trafficSegments": [
            {
              "coordinates": [
                { "lat": -6.9175, "lng": 107.6191 },
                { "lat": -6.9012, "lng": 107.6134 }
              ],
              "congestion": "moderate",
              "color": "#eab308",
              "distance": 420,
              "duration": 95
            }
          ],
          "travelMode": "motorcycle",
          "engine": "tomtom-traffic",
          "hasLiveTraffic": true,
          "typicalDurationSeconds": 1200
        }
        """.data(using: .utf8)!

        let response = try MyRoutesClient.decodeRoute(json)
        let route = MyRoutesClient.buildNavRoute(from: response, destinationName: "Dago")
        XCTAssertNotNil(route)
        XCTAssertEqual(route?.steps.count, 2)
        XCTAssertEqual(route?.steps[0].maneuver, .turnLeft)
        XCTAssertEqual(route?.steps[0].streetName, "Jl. Ir. H. Juanda")
        XCTAssertEqual(route?.steps[1].maneuver, .roundabout)
        XCTAssertEqual(route?.steps[1].roundaboutExit, 2)
        XCTAssertEqual(route?.trafficSegments.count, 1)
        XCTAssertEqual(route?.trafficSegments[0].color, "#eab308")
        XCTAssertEqual(route?.engine, "tomtom-traffic")
        XCTAssertEqual(route?.hasLiveTraffic, true)
        XCTAssertEqual(route?.typicalDurationSeconds, 1200)
        XCTAssertEqual(response.steps[1].maneuver?.bearingAfter, 350)
    }

    func testBuildNavRouteReturnsNilWhenManeuversMissing() throws {
        let json = """
        {
          "coordinates": [
            { "lat": -6.9175, "lng": 107.6191 },
            { "lat": -6.8611, "lng": 107.5939 }
          ],
          "steps": [
            {
              "instruction": "Lurus terus",
              "distance": { "text": "1 km", "meters": 1000 }
            }
          ]
        }
        """.data(using: .utf8)!

        let response = try MyRoutesClient.decodeRoute(json)
        XCTAssertNil(MyRoutesClient.buildNavRoute(from: response, destinationName: "Tujuan"))
    }

    func testTravelModeAndProxyStreamUrlHelpers() {
        XCTAssertEqual(MyRoutesClient.travelModeString(for: .motor), "motorcycle")
        XCTAssertEqual(MyRoutesClient.travelModeString(for: .car), "car")
        XCTAssertNil(MyRoutesClient.travelModeString(for: .bike))
        XCTAssertNil(MyRoutesClient.travelModeString(for: .walk))
        XCTAssertNil(MyRoutesClient.travelModeString(for: .hike))

        let proxy = MyRoutesClient.proxyStreamURL(for: "https://pelindung.bandung.go.id/live.m3u8")
        XCTAssertEqual(proxy?.host, "myroutes.muliaabdi.net")
        XCTAssertEqual(proxy?.path, "/api/proxy-stream")
        XCTAssertNil(MyRoutesClient.proxyStreamURL(for: "file:///etc/passwd"))
    }

    func testFilterCctvAlongRouteFiltersByCorridorKeepsOfflineAndSortsByRouteOrder() {
        // Straight north-south route ~1.1 km along lng 107.6191
        let route = [
            CLLocationCoordinate2D(latitude: -6.9200, longitude: 107.6191), // index 0
            CLLocationCoordinate2D(latitude: -6.9150, longitude: 107.6191), // index 1
            CLLocationCoordinate2D(latitude: -6.9100, longitude: 107.6191)  // index 2
        ]

        let nearEndOnline = MyRoutesCctvRecord(
            id: "cam-end-online",
            name: "Near End",
            lat: -6.9102,
            lng: 107.6198, // ~77 m east of route
            streamUrl: "https://example.com/end.m3u8",
            online: true
        )
        let nearStartOffline = MyRoutesCctvRecord(
            id: "cam-start-offline",
            name: "Near Start Offline",
            lat: -6.9198,
            lng: 107.6186, // ~55 m west of route
            streamUrl: "https://example.com/start.m3u8",
            online: false
        )
        let nearMidOnline = MyRoutesCctvRecord(
            id: "cam-mid-online",
            name: "Near Mid",
            lat: -6.9150,
            lng: 107.6203, // ~132 m east of route
            streamUrl: "https://example.com/mid.m3u8",
            online: true
        )
        let outsideCorridor = MyRoutesCctvRecord(
            id: "cam-outside",
            name: "Outside 180m",
            lat: -6.9150,
            lng: 107.6215, // ~265 m east of route
            streamUrl: "https://example.com/far.m3u8",
            online: true
        )

        let filtered = MyRoutesClient.filterCctvAlongRoute(
            [nearEndOnline, outsideCorridor, nearMidOnline, nearStartOffline],
            route: route
        )
        XCTAssertEqual(
            filtered.map(\.id),
            ["cam-start-offline", "cam-mid-online", "cam-end-online"]
        )
    }

    func testFilterCctvAlongRouteReturnsEmptyForEmptyOrSinglePointRoute() {
        let camera = MyRoutesCctvRecord(
            id: "cam-1",
            name: "Cam 1",
            lat: -6.9175,
            lng: 107.6191,
            streamUrl: "https://example.com/1.m3u8",
            online: true
        )

        XCTAssertTrue(MyRoutesClient.filterCctvAlongRoute([camera], route: []).isEmpty)
        XCTAssertTrue(
            MyRoutesClient.filterCctvAlongRoute(
                [camera],
                route: [CLLocationCoordinate2D(latitude: -6.9175, longitude: 107.6191)]
            ).isEmpty
        )
    }
}
