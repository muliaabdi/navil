import CoreLocation
import UIKit
import XCTest
@testable import Navil

final class NavilParityTests: XCTestCase {

    func testValhallaMotorRequestDisablesTollsAndHighways() {
        let origin = CLLocationCoordinate2D(latitude: -6.9175, longitude: 107.6191)
        let dest = CLLocationCoordinate2D(latitude: -6.9024, longitude: 107.6188)
        let req = ValhallaRouter.buildRequestObject(from: origin, to: dest, mode: .motor, avoidTolls: false)

        XCTAssertEqual(req["costing"] as? String, "motor_scooter")
        let opts = (req["costing_options"] as? [String: Any])?["motor_scooter"] as? [String: Any]
        XCTAssertEqual(opts?["use_tolls"] as? Double, 0.0)
        XCTAssertEqual(opts?["use_highways"] as? Double, 0.0)
        XCTAssertEqual(opts?["use_primary"] as? Double, 0.7)
        XCTAssertEqual(opts?["top_speed"] as? Int, 70)
    }

    func testValhallaCarRequestHonorsAvoidTollsAndViaPoints() {
        let origin = CLLocationCoordinate2D(latitude: -6.2000, longitude: 106.8166)
        let via = CLLocationCoordinate2D(latitude: -6.5971, longitude: 106.8060)
        let dest = CLLocationCoordinate2D(latitude: -6.9175, longitude: 107.6191)

        let avoidReq = ValhallaRouter.buildRequestObject(
            from: origin,
            to: dest,
            mode: .car,
            avoidTolls: true,
            viaPoints: [via]
        )
        XCTAssertEqual(avoidReq["costing"] as? String, "auto")
        let avoidAuto = (avoidReq["costing_options"] as? [String: Any])?["auto"] as? [String: Any]
        XCTAssertEqual(avoidAuto?["use_tolls"] as? Double, 0.0)
        XCTAssertEqual(avoidAuto?["toll_booth_penalty"] as? Double, 3600.0)
        XCTAssertEqual(avoidAuto?["use_highways"] as? Double, 0.35)

        let locations = avoidReq["locations"] as? [[String: Any]]
        XCTAssertEqual(locations?.count, 3)
        XCTAssertEqual(locations?[1]["type"] as? String, "break")

        let allowReq = ValhallaRouter.buildRequestObject(from: origin, to: dest, mode: .car, avoidTolls: false)
        let allowAuto = (allowReq["costing_options"] as? [String: Any])?["auto"] as? [String: Any]
        XCTAssertEqual(allowAuto?["use_tolls"] as? Double, 0.85)
        XCTAssertEqual(allowAuto?["use_highways"] as? Double, 1.0)
    }

    func testValhallaWalkRequestUsesPedestrianProfile() {
        let origin = CLLocationCoordinate2D(latitude: -6.9175, longitude: 107.6191)
        let dest = CLLocationCoordinate2D(latitude: -6.9147, longitude: 107.6098)
        let req = ValhallaRouter.buildRequestObject(from: origin, to: dest, mode: .walk)

        XCTAssertEqual(req["costing"] as? String, "pedestrian")
        let ped = (req["costing_options"] as? [String: Any])?["pedestrian"] as? [String: Any]
        XCTAssertEqual(ped?["walking_speed"] as? Double, 5.1)
        XCTAssertEqual(ped?["use_ferry"] as? Double, 0.0)
    }

    func testValhallaMultiLegResponseStitchesShapesAndSkipsIntermediateArrive() throws {
        let leg1Shape = encodePolyline6([
            CLLocationCoordinate2D(latitude: -6.917500, longitude: 107.619100),
            CLLocationCoordinate2D(latitude: -6.915000, longitude: 107.619100)
        ])
        let leg2Shape = encodePolyline6([
            CLLocationCoordinate2D(latitude: -6.915000, longitude: 107.619100),
            CLLocationCoordinate2D(latitude: -6.915000, longitude: 107.622000)
        ])
        let payload: [String: Any] = [
            "trip": [
                "summary": ["length": 1.45, "time": 210.0],
                "legs": [
                    [
                        "shape": leg1Shape,
                        "maneuvers": [
                            ["type": 1, "length": 0.85, "begin_shape_index": 0, "street_names": ["Jl. Asia Afrika"]],
                            ["type": 4, "length": 0.0, "begin_shape_index": 1]
                        ]
                    ],
                    [
                        "shape": leg2Shape,
                        "maneuvers": [
                            ["type": 10, "length": 0.60, "begin_shape_index": 0, "street_names": ["Jl. Braga"]],
                            ["type": 4, "length": 0.0, "begin_shape_index": 1]
                        ]
                    ]
                ]
            ]
        ]
        let json = try JSONSerialization.data(withJSONObject: payload)
        let route = try ValhallaRouter.parseResponse(json, destinationName: "Gedung Sate")

        XCTAssertEqual(route.polyline.pointCount, 3)
        XCTAssertEqual(route.steps.count, 3)
        XCTAssertEqual(route.steps[0].maneuver, .straight)
        XCTAssertEqual(route.steps[1].maneuver, .turnRight)
        XCTAssertEqual(route.steps[1].streetName, "Jl. Braga")
        XCTAssertEqual(route.steps[1].endCoordinate.latitude, -6.915000, accuracy: 1e-5)
        XCTAssertEqual(route.steps[2].maneuver, .arrive)
        XCTAssertEqual(route.steps[2].streetName, "Gedung Sate")
        XCTAssertEqual(route.totalDistanceMeters, 1450.0, accuracy: 0.1)
        XCTAssertEqual(route.totalDurationSeconds, 210.0, accuracy: 0.1)
    }

    func testPhotonParserReadsGeoJsonLonLatAndBuildsSubtitle() {
        let json = Data("""
        {
          "features": [
            {
              "geometry": { "coordinates": [107.6188, -6.9024] },
              "properties": {
                "name": "Gedung Sate",
                "street": "Jl. Diponegoro",
                "housenumber": "22",
                "city": "Bandung",
                "state": "West Java",
                "country": "Indonesia"
              }
            },
            {
              "geometry": { "coordinates": [200.0, 95.0] },
              "properties": { "name": "Invalid" }
            }
          ]
        }
        """.utf8)

        let results = PhotonSearch.parsePhotonJSON(json)
        XCTAssertEqual(results.count, 1)
        XCTAssertEqual(results[0].name, "Gedung Sate")
        XCTAssertEqual(results[0].subtitle, "Jl. Diponegoro 22, Bandung, West Java, Indonesia")
        XCTAssertEqual(results[0].latitude, -6.9024, accuracy: 1e-6)
        XCTAssertEqual(results[0].longitude, 107.6188, accuracy: 1e-6)
    }

    func testNominatimParserHandlesStringCoordinatesAndFallbackTitle() {
        let json = Data("""
        [
          {
            "lat": "-6.175392",
            "lon": "106.827153",
            "name": "",
            "display_name": "Monumen Nasional, Gambir, Central Jakarta, Indonesia"
          }
        ]
        """.utf8)

        let results = PhotonSearch.parseNominatimJSON(json)
        XCTAssertEqual(results.count, 1)
        XCTAssertEqual(results[0].name, "Monumen Nasional")
        XCTAssertEqual(results[0].latitude, -6.175392, accuracy: 1e-6)
        XCTAssertEqual(results[0].longitude, 106.827153, accuracy: 1e-6)

        let url = PhotonSearch.buildNominatimURL(
            query: "Monas",
            near: CLLocationCoordinate2D(latitude: -6.2, longitude: 106.8),
            countryCodes: "id"
        )
        XCTAssertEqual(url?.host, "nominatim.openstreetmap.org")
        XCTAssertTrue(url?.query?.contains("countrycodes=id") == true)
    }

    func testCompassSmoothingWrapsAcrossNorth() {
        let forward = CompassMath.smoothAzimuthDegrees(current: 355.0, target: 5.0, alpha: 0.5)
        XCTAssertEqual(forward, 0.0, accuracy: 1e-6)

        let backward = CompassMath.smoothAzimuthDegrees(current: 5.0, target: 355.0, alpha: 0.8)
        XCTAssertEqual(backward, 357.0, accuracy: 1e-6)

        XCTAssertEqual(CompassMath.angularDeltaDegrees(355.0, 5.0), 10.0, accuracy: 1e-6)
        XCTAssertEqual(CompassMath.angularDeltaDegrees(10.0, 350.0), 20.0, accuracy: 1e-6)
    }

    func testBandScreenSleepPolicyRespectsGraceAndWakeConditions() {
        var policy = BandScreenSleepPolicy()
        let t0 = Date(timeIntervalSince1970: 1_000)

        // Grace window keeps display awake initially on a long straight road.
        XCTAssertFalse(policy.shouldSleep(
            now: t0,
            autoScreenOff: true,
            distanceToTurnMeters: 500,
            maneuverKey: "TURN_RIGHT",
            isArrival: false,
            isOffRoute: false,
            vibrateMode: nil
        ))
        XCTAssertFalse(policy.shouldSleep(
            now: t0.addingTimeInterval(9.5),
            autoScreenOff: true,
            distanceToTurnMeters: 420,
            maneuverKey: "TURN_RIGHT",
            isArrival: false,
            isOffRoute: false,
            vibrateMode: nil
        ))

        // Sleeps once 10 s grace elapses while still > 200 m from turn.
        XCTAssertTrue(policy.shouldSleep(
            now: t0.addingTimeInterval(10.0),
            autoScreenOff: true,
            distanceToTurnMeters: 400,
            maneuverKey: "TURN_RIGHT",
            isArrival: false,
            isOffRoute: false,
            vibrateMode: nil
        ))

        // Wakes immediately at <= 200 m before turn.
        let tTurn = t0.addingTimeInterval(25.0)
        XCTAssertFalse(policy.shouldSleep(
            now: tTurn,
            autoScreenOff: true,
            distanceToTurnMeters: 120,
            maneuverKey: "TURN_RIGHT",
            isArrival: false,
            isOffRoute: false,
            vibrateMode: nil
        ))

        // Maneuver change onto a new long segment resets the 10 s grace timer.
        XCTAssertFalse(policy.shouldSleep(
            now: tTurn.addingTimeInterval(12.0),
            autoScreenOff: true,
            distanceToTurnMeters: 600,
            maneuverKey: "TURN_LEFT",
            isArrival: false,
            isOffRoute: false,
            vibrateMode: nil
        ))
        XCTAssertTrue(policy.shouldSleep(
            now: tTurn.addingTimeInterval(22.0),
            autoScreenOff: true,
            distanceToTurnMeters: 500,
            maneuverKey: "TURN_LEFT",
            isArrival: false,
            isOffRoute: false,
            vibrateMode: nil
        ))

        // Off-route, vibration, arrival, or disabled toggle wakes immediately.
        XCTAssertFalse(policy.shouldSleep(
            now: tTurn.addingTimeInterval(23.0),
            autoScreenOff: true,
            distanceToTurnMeters: 500,
            maneuverKey: "TURN_LEFT",
            isArrival: false,
            isOffRoute: true,
            vibrateMode: nil
        ))
        XCTAssertFalse(policy.shouldSleep(
            now: tTurn.addingTimeInterval(40.0),
            autoScreenOff: false,
            distanceToTurnMeters: 500,
            maneuverKey: "TURN_LEFT",
            isArrival: false,
            isOffRoute: false,
            vibrateMode: nil
        ))
    }

    @MainActor
    func testTurnProgressAndStreamerPayloadContract() {
        var progress = TurnProgressPolicy()
        XCTAssertEqual(progress.progress(stepKey: "1_TURN_RIGHT_Braga", remainingMeters: 200), 5)
        XCTAssertEqual(progress.progress(stepKey: "1_TURN_RIGHT_Braga", remainingMeters: 100), 50)
        XCTAssertEqual(progress.progress(stepKey: "1_TURN_RIGHT_Braga", remainingMeters: 0), 100)

        XCTAssertEqual(
            HudFormatter.formatStatus(
                etaSeconds: 840, remainingMeters: 4200, isOffRoute: false, offRouteMeters: 0,
                now: Date(timeIntervalSince1970: 0), timeZone: TimeZone(secondsFromGMT: 0)!
            ),
            "00:14 · 4.2 km"
        )
        XCTAssertEqual(
            HudFormatter.formatStatus(etaSeconds: 840, remainingMeters: 4200, isOffRoute: true, offRouteMeters: 62),
            "Off route · 62 m"
        )

        let payload = MiBandNavStreamer.buildVectorPayload(
            speedKmh: 38,
            distance: "180 m",
            street: "Jl. Braga",
            maneuver: "TURN_LEFT",
            vibrate: false,
            orientation: "portrait",
            statusText: "6m · 1.8 km",
            progress: 45,
            sleep: true,
            offRoute: false
        )
        XCTAssertEqual(payload["statusText"] as? String, "6m · 1.8 km")
        XCTAssertEqual(payload["progress"] as? Int, 45)
        XCTAssertEqual(payload["sleep"] as? Bool, true)
        XCTAssertEqual(payload["offRoute"] as? Bool, false)
    }

    @MainActor
    func testBandOrientationLeftAndRightLandscapeParity() {
        XCTAssertFalse(BandOrientation.isLandscape(BandOrientation.portrait))
        XCTAssertTrue(BandOrientation.isLandscape(BandOrientation.landscapeLeft))
        XCTAssertTrue(BandOrientation.isLandscape(BandOrientation.landscapeRight))
        XCTAssertFalse(BandOrientation.isLandscapeRight(BandOrientation.landscapeLeft))
        XCTAssertTrue(BandOrientation.isLandscapeRight(BandOrientation.landscapeRight))

        XCTAssertEqual(BandOrientation.value(forHand: BandOrientation.handLeft), "landscape")
        XCTAssertEqual(BandOrientation.value(forHand: BandOrientation.handRight), "landscape_right")
        XCTAssertEqual(BandOrientation.hand(forOrientation: "landscape"), BandOrientation.handLeft)
        XCTAssertEqual(BandOrientation.hand(forOrientation: "landscape_right"), BandOrientation.handRight)
        XCTAssertEqual(
            BandOrientation.hand(forOrientation: "portrait", fallback: BandOrientation.handRight),
            BandOrientation.handRight
        )

        XCTAssertEqual(BandOrientation.shortLabel("portrait"), "Port.")
        XCTAssertEqual(BandOrientation.shortLabel("landscape"), "Land. L")
        XCTAssertEqual(BandOrientation.shortLabel("landscape_right"), "Land. R")

        XCTAssertEqual(Double(BandOrientation.mapRotationRadians(for: "portrait")), 0.0, accuracy: 1e-6)
        XCTAssertEqual(Double(BandOrientation.mapRotationRadians(for: "landscape")), .pi / 2, accuracy: 1e-6)
        XCTAssertEqual(Double(BandOrientation.mapRotationRadians(for: "landscape_right")), -.pi / 2, accuracy: 1e-6)

        let portPan = BandOrientation.mapPanDelta(dx: 30, dy: -20, orientation: "portrait")
        XCTAssertEqual(portPan.dx, 30)
        XCTAssertEqual(portPan.dy, -20)

        let leftPan = BandOrientation.mapPanDelta(dx: 30, dy: -20, orientation: "landscape")
        XCTAssertEqual(leftPan.dx, -20)
        XCTAssertEqual(leftPan.dy, -30)

        let rightPan = BandOrientation.mapPanDelta(dx: 30, dy: -20, orientation: "landscape_right")
        XCTAssertEqual(rightPan.dx, 20)
        XCTAssertEqual(rightPan.dy, 30)

        let rightPayload = MiBandNavStreamer.buildVectorPayload(
            speedKmh: 42,
            distance: "120 m",
            street: "Jl. Asia Afrika",
            maneuver: "TURN_RIGHT",
            vibrate: false,
            orientation: BandOrientation.landscapeRight
        )
        XCTAssertEqual(rightPayload["orientation"] as? String, "landscape_right")
    }

    func testTotalNavigationAndVibrationLeadIsStrictlyTwoSeconds() {
        XCTAssertEqual(NavilConstants.lookaheadSeconds, 2.0, accuracy: 1e-6)
        XCTAssertEqual(NavilConstants.vibrateLeadSeconds, 0.0, accuracy: 1e-6)
        XCTAssertEqual(
            NavilConstants.lookaheadSeconds + NavilConstants.vibrateLeadSeconds,
            2.0,
            accuracy: 1e-6
        )
    }

    func testDarkMapSyncPolicyHonorsPostUploadCooldownEvenWhenForced() {
        var policy = DarkMapSyncPolicy()
        let t0 = Date(timeIntervalSince1970: 1_000)
        let loc0 = CLLocation(latitude: -6.91750, longitude: 107.61910)
        let locMoved = CLLocation(latitude: -6.91737, longitude: 107.61910) // ~14.5 m

        // Initial frame is immediately due.
        XCTAssertTrue(policy.shouldSend(
            now: t0,
            location: loc0,
            headingDegrees: 0,
            routeId: nil,
            maneuver: "STRAIGHT",
            orientation: BandOrientation.landscapeLeft
        ))
        // Upload finishes 1.4 s later; cooldown starts from completion, not render start.
        let tUploaded = t0.addingTimeInterval(1.4)
        policy.recordSent(
            at: tUploaded,
            location: loc0,
            headingDegrees: 0,
            routeId: nil,
            maneuver: "STRAIGHT",
            orientation: BandOrientation.landscapeLeft
        )

        // Visibility/pan forceNext() must respect the 1.8 s post-upload cooldown.
        policy.forceNext()
        XCTAssertFalse(policy.shouldSend(
            now: tUploaded.addingTimeInterval(0.9),
            location: locMoved,
            headingDegrees: 0,
            routeId: nil,
            maneuver: "STRAIGHT",
            orientation: BandOrientation.landscapeLeft
        ))
        XCTAssertTrue(policy.shouldSend(
            now: tUploaded.addingTimeInterval(1.81),
            location: locMoved,
            headingDegrees: 0,
            routeId: nil,
            maneuver: "STRAIGHT",
            orientation: BandOrientation.landscapeLeft
        ))

        // Maneuver changes also respect the 1.8 s post-upload flash cooldown, whereas orientation refreshes immediately.
        let tSecond = tUploaded.addingTimeInterval(1.8)
        policy.recordSent(
            at: tSecond,
            location: locMoved,
            headingDegrees: 0,
            routeId: nil,
            maneuver: "STRAIGHT",
            orientation: BandOrientation.landscapeLeft
        )
        XCTAssertFalse(policy.shouldSend(
            now: tSecond.addingTimeInterval(0.4),
            location: locMoved,
            headingDegrees: 0,
            routeId: nil,
            maneuver: "TURN_RIGHT",
            orientation: BandOrientation.landscapeLeft
        ))
        XCTAssertTrue(policy.shouldSend(
            now: tSecond.addingTimeInterval(1.81),
            location: locMoved,
            headingDegrees: 0,
            routeId: nil,
            maneuver: "TURN_RIGHT",
            orientation: BandOrientation.landscapeLeft
        ))
        policy.recordSent(
            at: tSecond.addingTimeInterval(1.8),
            location: locMoved,
            headingDegrees: 0,
            routeId: nil,
            maneuver: "TURN_RIGHT",
            orientation: BandOrientation.landscapeLeft
        )
        XCTAssertTrue(policy.shouldSend(
            now: tSecond.addingTimeInterval(2.0),
            location: locMoved,
            headingDegrees: 0,
            routeId: nil,
            maneuver: "TURN_RIGHT",
            orientation: BandOrientation.landscapeRight
        ))
    }

    @MainActor
    func testBaselineJpegStripsDisplayP3IccAndExifMetadata() {
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1.0
        format.opaque = true
        let img = UIGraphicsImageRenderer(size: CGSize(width: 176, height: 176), format: format).image { ctx in
            UIColor(red: 0.1, green: 0.15, blue: 0.22, alpha: 1.0).setFill()
            ctx.fill(CGRect(x: 0, y: 0, width: 176, height: 176))
        }
        guard let jpeg = MapFrameRenderer.encodeBaselineJpeg(img, quality: 0.64) else {
            return XCTFail("Expected baseline JPEG bytes")
        }
        XCTAssertGreaterThan(jpeg.count, 100)
        XCTAssertLessThanOrEqual(jpeg.count, NavilConstants.mapMaxBytes)
        XCTAssertEqual(jpeg[0], 0xFF)
        XCTAssertEqual(jpeg[1], 0xD8)
        XCTAssertNil(jpeg.range(of: Data("ICC_PROFILE".utf8)))
        XCTAssertNil(jpeg.range(of: Data("Exif".utf8)))
    }

    private func encodePolyline6(_ coords: [CLLocationCoordinate2D]) -> String {
        var out = ""
        var prevLat = 0
        var prevLon = 0

        func appendValue(_ delta: Int) {
            var v = delta < 0 ? ~(delta << 1) : (delta << 1)
            while v >= 0x20 {
                let charCode = (0x20 | (v & 0x1f)) + 63
                out.unicodeScalars.append(UnicodeScalar(charCode)!)
                v >>= 5
            }
            out.unicodeScalars.append(UnicodeScalar(v + 63)!)
        }

        for coord in coords {
            let lat = Int((coord.latitude * 1e6).rounded())
            let lon = Int((coord.longitude * 1e6).rounded())
            appendValue(lat - prevLat)
            appendValue(lon - prevLon)
            prevLat = lat
            prevLon = lon
        }
        return out
    }
}
