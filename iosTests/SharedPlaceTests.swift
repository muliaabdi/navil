import XCTest
@testable import Navil

/// Same cases as android/app/src/test/.../data/SharedPlaceTest.kt.
final class SharedPlaceTests: XCTestCase {

    func testPrefersPinOverCamera() {
        let place = SharedPlaceParser.parseLink(
            "https://www.google.com/maps/place/Monumen+Nasional/@-6.2,106.9,17z/data=!3d-6.1753924!4d106.8271528"
        )
        XCTAssertEqual(place.name, "Monumen Nasional")
        XCTAssertEqual(place.coordinate?.latitude, -6.1753924)
        XCTAssertEqual(place.coordinate?.longitude, 106.8271528)
    }

    func testReadsCoordinateSearch() {
        let place = SharedPlaceParser.parseLink("https://www.google.com/maps/search/-6.1753924,+106.8271528")
        XCTAssertNil(place.name)
        XCTAssertEqual(place.coordinate?.latitude, -6.1753924)
    }

    func testFollowsShortLinkAndKeepsSharedTitle() async {
        let resolver = SharedPlaceResolver { _ in "https://maps.google.com/maps?q=Jl.+Medan+Merdeka&ftid=0x2e:0x3d" }
        let place = await resolver.resolve("Monas\nhttps://maps.app.goo.gl/abc")
        XCTAssertEqual(place.name, "Monas")
        XCTAssertNil(place.coordinate)
    }

    func testDoesNotRequestForeignHosts() async {
        let resolver = SharedPlaceResolver { link in
            XCTFail("requested \(link)")
            return nil
        }
        let place = await resolver.resolve("https://example.com/?q=-6.1,106.8")
        XCTAssertNil(place.name)
        XCTAssertNil(place.coordinate)
    }
}
