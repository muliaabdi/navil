import CoreLocation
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

    func testIsMapsLinkIgnoresCase() {
        XCTAssertTrue(SharedPlaceParser.isMapsLink("HTTPS://Maps.App.Goo.GL/9kEe3Q"))
        XCTAssertTrue(SharedPlaceParser.isMapsLink("https://WWW.Google.COM/maps/place/Monas"))
        XCTAssertFalse(SharedPlaceParser.isMapsLink("https://Example.COM/maps"))
    }

    func testFindLinkTrimsTrailingPunctuation() {
        XCTAssertEqual(
            SharedPlaceParser.findLink("Check this (https://maps.app.goo.gl/abc123)."),
            "https://maps.app.goo.gl/abc123"
        )
        XCTAssertEqual(
            SharedPlaceParser.findLink("HTTPS://maps.app.goo.gl/xyz789,"),
            "HTTPS://maps.app.goo.gl/xyz789"
        )
    }

    func testFollowsShortLinkToPinCoordinate() async {
        let resolver = SharedPlaceResolver { link in
            XCTAssertEqual(link, "https://maps.app.goo.gl/9kEe3Q")
            return "https://www.google.com/maps/place/Monumen+Nasional/@-6.2,106.9,17z/data=!3d-6.1753924!4d106.8271528"
        }
        let place = await resolver.resolve("https://maps.app.goo.gl/9kEe3Q")
        XCTAssertEqual(place.name, "Monumen Nasional")
        XCTAssertEqual(place.coordinate?.latitude, -6.1753924)
        XCTAssertEqual(place.coordinate?.longitude, 106.8271528)
    }

    func testParsesPercentEncodedPinAndPrefersOverCamera() {
        let place = SharedPlaceParser.parseLink(
            "https://www.google.com/maps/place/Hap+Hap+Sports/@-6.99,107.55,17z/data=%213d-6.9812345%214d107.5612345"
        )
        XCTAssertEqual(place.name, "Hap Hap Sports")
        XCTAssertEqual(place.coordinate?.latitude, -6.9812345)
        XCTAssertEqual(place.coordinate?.longitude, 107.5612345)
    }

    func testParsesCoordinateFromLLAndCenterParams() {
        let fromLL = SharedPlaceParser.parseLink("https://maps.google.com/?q=Hap+Hap+Sports&ll=-6.981,107.561")
        XCTAssertEqual(fromLL.name, "Hap Hap Sports")
        XCTAssertEqual(fromLL.coordinate?.latitude, -6.981)
        XCTAssertEqual(fromLL.coordinate?.longitude, 107.561)

        let fromCenter = SharedPlaceParser.parseLink("https://www.google.com/maps?center=-6.982,+107.562")
        XCTAssertNil(fromCenter.name)
        XCTAssertEqual(fromCenter.coordinate?.latitude, -6.982)
        XCTAssertEqual(fromCenter.coordinate?.longitude, 107.562)
    }

    func testFallsBackToCameraCoordinateWhenNoPin() {
        let place = SharedPlaceParser.parseLink(
            "https://www.google.com/maps/place/Hap+Hap+Sports/@-6.9812345,107.5612345,17z"
        )
        XCTAssertEqual(place.name, "Hap Hap Sports")
        XCTAssertEqual(place.coordinate?.latitude, -6.9812345)
        XCTAssertEqual(place.coordinate?.longitude, 107.5612345)

        let strict = SharedPlaceParser.parseLink(
            "https://www.google.com/maps/place/Hap+Hap+Sports/@-6.9812345,107.5612345,17z",
            allowCameraFallback: false
        )
        XCTAssertEqual(strict.name, "Hap Hap Sports")
        XCTAssertNil(strict.coordinate)
    }

    func testResolverPrefersLaterRedirectPinOverEarlierCamera() async {
        let hops = [
            "https://maps.app.goo.gl/abc": "https://www.google.com/maps/place/Monas/@-6.2,106.9,17z",
            "https://www.google.com/maps/place/Monas/@-6.2,106.9,17z": "https://www.google.com/maps/place/Monumen+Nasional/@-6.2,106.9,17z/data=!3d-6.1753924!4d106.8271528"
        ]
        let resolver = SharedPlaceResolver(
            redirect: { hops[$0] },
            fetchHTML: { _ in nil }
        )
        let place = await resolver.resolve("Monas\nhttps://maps.app.goo.gl/abc")
        XCTAssertEqual(place.name, "Monas")
        XCTAssertEqual(place.coordinate?.latitude, -6.1753924)
        XCTAssertEqual(place.coordinate?.longitude, 106.8271528)
    }

    func testResolverFallsBackToCameraCoordFromUrlAndPinnedHtmlCoordsWhenPinMissing() async {
        let atResolver = SharedPlaceResolver(
            redirect: { _ in "https://www.google.com/maps/place/Apotek+Djaja/@-6.92123,107.60123,17z" },
            fetchHTML: { _ in nil }
        )
        let atPlace = await atResolver.resolve("Apotek Djaja\nhttps://maps.app.goo.gl/abc")
        XCTAssertEqual(atPlace.name, "Apotek Djaja")
        XCTAssertEqual(atPlace.coordinate?.latitude, -6.92123)
        XCTAssertEqual(atPlace.coordinate?.longitude, 107.60123)

        let htmlMarkersResolver = SharedPlaceResolver(
            redirect: { _ in "https://maps.google.com/maps?q=Apotek+Djaja&ftid=0x2e:0x3d" },
            fetchHTML: { _ in #"<meta content="https://maps.google.com/maps/api/staticmap?center=-7.0051545%2C107.5639296&amp;zoom=17&amp;markers=-6.92123%2C107.60123" itemprop="image">"# }
        )
        let htmlPlace = await htmlMarkersResolver.resolve("Apotek Djaja\nhttps://maps.app.goo.gl/xyz")
        XCTAssertEqual(htmlPlace.name, "Apotek Djaja")
        XCTAssertEqual(htmlPlace.coordinate?.latitude, -6.92123)
        XCTAssertEqual(htmlPlace.coordinate?.longitude, 107.60123)
    }

    func testIgnoresUnpinnedStaticmapIpCenterInGoogleMapsHTML() async {
        // Sanitized pattern returned by https://maps.app.goo.gl/ohyuujNAYJ2WMuLk9 -> Apotek Djaja
        let html = #"""
        <!DOCTYPE html><html itemscope="" itemtype="http://schema.org/Place" lang="id"><head>
        <link href="/maps/preview/place?authuser=0&amp;hl=id&amp;gl=id&amp;q=Apotek+Djaja%2C+Jl.+Pasirkoja+No.74%2C+Cibadak%2C+Kec.+Astanaanyar%2C+Kota+Bandung%2C+Jawa+Barat+40242&amp;pb=%211m15%211s0x2e68e620463437e3%3A0xaf4dbb56bac9a051%212sApotek+Djaja%213m12%211m3%211d15840.139775828873%212d107.56392960000001%213d-7.005154500000001%212m3" as="fetch" rel="preload">
        <meta content="Google Maps" property="og:title">
        <meta content="https://maps.google.com/maps/api/staticmap?center=-7.0051545%2C107.5639296&amp;zoom=15&amp;size=900x900&amp;language=en&amp;sensor=false" itemprop="image">
        <meta content="https://maps.google.com/maps/api/staticmap?center=-7.0051545%2C107.5639296&amp;zoom=15&amp;size=900x900&amp;language=en&amp;sensor=false" property="og:image">
        <script>window.APP_INITIALIZATION_STATE=[[[15840.139775828873,107.56392960000001,-7.005154500000001],[0,0,0],[1024,768],13.1]];</script>
        </head></html>
        """#
        let resolver = SharedPlaceResolver(
            redirect: { _ in
                "https://www.google.com/maps/place/Apotek+Djaja,+Jl.+Pasirkoja+No.74,+Cibadak,+Kec.+Astanaanyar,+Kota+Bandung,+Jawa+Barat+40242/data=!4m2!3m1!1s0x2e68e620463437e3:0xaf4dbb56bac9a051!18m1!1e1?utm_source=mstt_1"
            },
            fetchHTML: { _ in html }
        )
        let place = await resolver.resolve("Apotek Djaja\nhttps://maps.app.goo.gl/ohyuujNAYJ2WMuLk9")
        XCTAssertEqual(place.name, "Apotek Djaja")
        XCTAssertNil(place.coordinate)
        XCTAssertNil(SharedPlaceParser.parseHTML(html).place.coordinate)
    }

    func testHTMLFallbackExtractsMarkersCoordinate() async {
        let html = #"""
        <html><head>
        <meta property="og:image" content="https://maps.google.com/maps/api/staticmap?center=-7.0051545%2C107.5639296&amp;markers=color:red%7C-6.98123%2C107.56123&amp;zoom=17" />
        </head></html>
        """#
        let resolver = SharedPlaceResolver(
            redirect: { _ in nil },
            fetchHTML: { _ in html }
        )
        let place = await resolver.resolve("https://maps.app.goo.gl/9kEe3Q")
        XCTAssertEqual(place.coordinate?.latitude, -6.98123)
        XCTAssertEqual(place.coordinate?.longitude, 107.56123)
    }

    func testFallbackQueriesSimplifiesIndonesianAddress() {
        let raw = "Hap Hap Sports, Jl.Gandasoli Cikambuy RT.01/05 Gandasri Katapang, Banyusari, Kec. Katapang, Kabupaten Bandung, Jawa Barat 40971"
        let queries = PhotonSearch.fallbackQueries(for: raw)
        XCTAssertEqual(queries.first, raw)
        XCTAssertTrue(queries.contains("Hap Hap Sports, Bandung"))
        XCTAssertTrue(queries.contains("Hap Hap Sports"))
        XCTAssertLessThanOrEqual(queries.count, 4)
    }

    func testBrowserCoordInvokedWhenRedirectAndHTMLMissAndFetchNotDuplicated() async {
        var fetchCalls: [String] = []
        var browserCalls: [String] = []
        let expected = CLLocationCoordinate2D(latitude: -6.1753924, longitude: 106.8271528)
        let resolver = SharedPlaceResolver(
            redirect: { _ in nil },
            fetchHTML: { link in
                fetchCalls.append(link)
                return nil
            },
            browserCoord: { link in
                browserCalls.append(link)
                return expected
            }
        )
        let place = await resolver.resolve("Apotek Djaja\nhttps://maps.app.goo.gl/cid")
        XCTAssertEqual(fetchCalls, ["https://maps.app.goo.gl/cid"])
        XCTAssertEqual(browserCalls, ["https://maps.app.goo.gl/cid"])
        XCTAssertEqual(place.name, "Apotek Djaja")
        XCTAssertEqual(place.coordinate?.latitude, expected.latitude)
        XCTAssertEqual(place.coordinate?.longitude, expected.longitude)
    }

    func testBrowserCoordSkippedWhenPinCameraOrHTMLHits() async {
        let pinResolver = SharedPlaceResolver(
            redirect: { _ in "https://www.google.com/maps/place/Monas/@-6.2,106.9,17z/data=!3d-6.1753924!4d106.8271528" },
            fetchHTML: { _ in nil },
            browserCoord: { _ in
                XCTFail("should not invoke browserCoord when pin hits")
                return nil
            }
        )
        let pinPlace = await pinResolver.resolve("https://maps.app.goo.gl/pin")
        XCTAssertEqual(pinPlace.coordinate?.latitude, -6.1753924)

        let cameraResolver = SharedPlaceResolver(
            redirect: { _ in "https://www.google.com/maps/place/Apotek/@-6.92,107.60,17z" },
            fetchHTML: { _ in nil },
            browserCoord: { _ in
                XCTFail("should not invoke browserCoord when camera hits")
                return nil
            }
        )
        let cameraPlace = await cameraResolver.resolve("https://maps.app.goo.gl/cam")
        XCTAssertEqual(cameraPlace.coordinate?.latitude, -6.92)

        let htmlResolver = SharedPlaceResolver(
            redirect: { _ in nil },
            fetchHTML: { _ in #"<meta property="og:image" content="https://maps.google.com/maps/api/staticmap?markers=-6.98123%2C107.56123" />"# },
            browserCoord: { _ in
                XCTFail("should not invoke browserCoord when HTML hits")
                return nil
            }
        )
        let htmlPlace = await htmlResolver.resolve("https://maps.app.goo.gl/html")
        XCTAssertEqual(htmlPlace.coordinate?.latitude, -6.98123)
    }

    func testBrowserCoordSkippedWhenNoMapsLink() async {
        let resolver = SharedPlaceResolver(
            redirect: { _ in nil },
            fetchHTML: { _ in nil },
            browserCoord: { _ in
                XCTFail("should not invoke browserCoord without Maps link")
                return nil
            }
        )
        let foreign = await resolver.resolve("https://example.com/?q=-6.1,106.8")
        XCTAssertNil(foreign.coordinate)
        let plain = await resolver.resolve("just plain text")
        XCTAssertNil(plain.coordinate)
    }
}
