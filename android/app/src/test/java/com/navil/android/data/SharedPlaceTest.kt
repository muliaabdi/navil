package com.navil.android.data

import com.navil.android.model.GeoCoord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SharedPlaceTest {
    private val monas = GeoCoord(-6.1753924, 106.8271528)

    @Test
    fun prefersPinOverCamera() {
        val place = SharedPlaceParser.parseLink(
            "https://www.google.com/maps/place/Monumen+Nasional/@-6.2,106.9,17z/data=!3d-6.1753924!4d106.8271528"
        )
        assertEquals(SharedPlace("Monumen Nasional", monas), place)
    }

    @Test
    fun readsCoordinateSearch() {
        val place = SharedPlaceParser.parseLink("https://www.google.com/maps/search/-6.1753924,+106.8271528")
        assertEquals(SharedPlace(null, monas), place)
    }

    @Test
    fun followsShortLinkAndKeepsSharedTitle() = runBlocking {
        val resolver = SharedPlaceResolver(
            redirectOf = { "https://maps.google.com/maps?q=Jl.+Medan+Merdeka&ftid=0x2e:0x3d" },
            bodyOf = { null }
        )
        val place = resolver.resolve("Monas\nhttps://maps.app.goo.gl/abc")
        assertEquals(SharedPlace("Monas", null), place)
    }

    @Test
    fun doesNotRequestForeignHosts() = runBlocking {
        val resolver = SharedPlaceResolver(
            redirectOf = { error("requested $it") },
            bodyOf = { null }
        )
        val place = resolver.resolve("https://example.com/?q=-6.1,106.8")
        assertNull(place.coord)
        assertNull(place.name)
    }

    @Test
    fun fallsBackToCameraCoordFromUrlAndPinnedHtmlCoordsWhenPinMissing() = runBlocking {
        val atResolver = SharedPlaceResolver(
            redirectOf = { "https://www.google.com/maps/place/Apotek+Djaja/@-6.92123,107.60123,17z" },
            bodyOf = { null }
        )
        assertEquals(
            SharedPlace("Apotek Djaja", GeoCoord(-6.92123, 107.60123)),
            atResolver.resolve("Apotek Djaja\nhttps://maps.app.goo.gl/abc")
        )

        val htmlMarkersResolver = SharedPlaceResolver(
            redirectOf = { "https://maps.google.com/maps?q=Apotek+Djaja&ftid=0x2e:0x3d" },
            bodyOf = { """<meta content="https://maps.google.com/maps/api/staticmap?center=-7.0051545%2C107.5639296&amp;zoom=17&amp;markers=-6.92123%2C107.60123" itemprop="image">""" }
        )
        assertEquals(
            SharedPlace("Apotek Djaja", GeoCoord(-6.92123, 107.60123)),
            htmlMarkersResolver.resolve("Apotek Djaja\nhttps://maps.app.goo.gl/xyz")
        )
    }

    @Test
    fun ignoresUnpinnedStaticmapIpCenterInGoogleMapsHtml() = runBlocking {
        // Sanitized pattern returned by https://maps.app.goo.gl/ohyuujNAYJ2WMuLk9 -> Apotek Djaja
        val html = """
            <!DOCTYPE html><html itemscope="" itemtype="http://schema.org/Place" lang="id"><head>
            <link href="/maps/preview/place?authuser=0&amp;hl=id&amp;gl=id&amp;q=Apotek+Djaja%2C+Jl.+Pasirkoja+No.74%2C+Cibadak%2C+Kec.+Astanaanyar%2C+Kota+Bandung%2C+Jawa+Barat+40242&amp;pb=%211m15%211s0x2e68e620463437e3%3A0xaf4dbb56bac9a051%212sApotek+Djaja%213m12%211m3%211d15840.139775828873%212d107.56392960000001%213d-7.005154500000001%212m3" as="fetch" rel="preload">
            <meta content="Google Maps" property="og:title">
            <meta content="https://maps.google.com/maps/api/staticmap?center=-7.0051545%2C107.5639296&amp;zoom=15&amp;size=900x900&amp;language=en&amp;sensor=false" itemprop="image">
            <meta content="https://maps.google.com/maps/api/staticmap?center=-7.0051545%2C107.5639296&amp;zoom=15&amp;size=900x900&amp;language=en&amp;sensor=false" property="og:image">
            <script>window.APP_INITIALIZATION_STATE=[[[15840.139775828873,107.56392960000001,-7.005154500000001],[0,0,0],[1024,768],13.1]];</script>
            </head></html>
        """.trimIndent()
        val resolver = SharedPlaceResolver(
            redirectOf = {
                "https://www.google.com/maps/place/Apotek+Djaja,+Jl.+Pasirkoja+No.74,+Cibadak,+Kec.+Astanaanyar,+Kota+Bandung,+Jawa+Barat+40242/data=!4m2!3m1!1s0x2e68e620463437e3:0xaf4dbb56bac9a051!18m1!1e1?utm_source=mstt_1"
            },
            bodyOf = { html }
        )
        assertEquals(
            SharedPlace("Apotek Djaja", null),
            resolver.resolve("Apotek Djaja\nhttps://maps.app.goo.gl/ohyuujNAYJ2WMuLk9")
        )
        assertNull(SharedPlaceParser.parseHtmlCoords(html))
    }

    @Test
    fun parsesLlCenterAndSllParamsAndHtmlPinnedCoords() {
        assertEquals(monas, SharedPlaceParser.parseLink("https://maps.google.com/maps?ll=-6.1753924,106.8271528").coord)
        assertEquals(monas, SharedPlaceParser.parseLink("https://maps.google.com/maps?center=-6.1753924%2C106.8271528").coord)
        assertEquals(monas, SharedPlaceParser.parseLink("https://maps.google.com/maps?sll=-6.1753924,106.8271528").coord)
        assertEquals(
            monas,
            SharedPlaceParser.parseHtmlCoords(
                """<meta content="https://maps.google.com/maps?sll=-6.1753924%2C106.8271528&amp;z=17">"""
            )
        )
        assertEquals(
            monas,
            SharedPlaceParser.parseHtmlCoords(
                """<meta content="https://maps.google.com/maps/api/staticmap?center=-7.0051545%2C107.5639296&amp;markers=color:red%7C-6.1753924%2C106.8271528&amp;zoom=17">"""
            )
        )
        assertEquals(
            monas,
            SharedPlaceParser.parseHtmlCoords(
                """<a href="https://www.google.com/maps/place/Monas/data=%213d-6.1753924%214d106.8271528">"""
            )
        )
    }

    @Test
    fun isMapsLinkIgnoresCase() {
        assertTrue(SharedPlaceParser.isMapsLink("HTTPS://MAPS.APP.GOO.GL/abc123"))
        assertTrue(SharedPlaceParser.isMapsLink("https://WWW.Google.COM/maps/place/Monas"))
    }

    @Test
    fun browserCoordInvokedWhenRedirectAndHtmlMiss() = runBlocking {
        var calledWith: String? = null
        val resolver = SharedPlaceResolver(
            redirectOf = { "https://maps.google.com/maps?q=Apotek+Djaja&ftid=0x2e:0x3d" },
            bodyOf = { null },
            browserCoordOf = { url ->
                calledWith = url
                monas
            }
        )
        val place = resolver.resolve("Apotek Djaja\nhttps://maps.app.goo.gl/cid")
        assertEquals("https://maps.google.com/maps?q=Apotek+Djaja&ftid=0x2e:0x3d", calledWith)
        assertEquals(SharedPlace("Apotek Djaja", monas), place)
    }

    @Test
    fun browserCoordSkippedWhenPinCameraOrHtmlHits() = runBlocking {
        val pinResolver = SharedPlaceResolver(
            redirectOf = { "https://www.google.com/maps/place/Monas/@-6.2,106.9,17z/data=!3d-6.1753924!4d106.8271528" },
            bodyOf = { null },
            browserCoordOf = { fail("should not invoke browserCoordOf when pin hits"); null }
        )
        assertEquals(monas, pinResolver.resolve("https://maps.app.goo.gl/pin").coord)

        val cameraResolver = SharedPlaceResolver(
            redirectOf = { "https://www.google.com/maps/place/Apotek/@-6.92,107.60,17z" },
            bodyOf = { null },
            browserCoordOf = { fail("should not invoke browserCoordOf when camera hits"); null }
        )
        assertEquals(GeoCoord(-6.92, 107.60), cameraResolver.resolve("https://maps.app.goo.gl/cam").coord)

        val htmlResolver = SharedPlaceResolver(
            redirectOf = { "https://maps.google.com/maps?q=Monas&ftid=0x2e:0x3d" },
            bodyOf = { """<meta content="https://maps.google.com/maps?sll=-6.1753924%2C106.8271528">""" },
            browserCoordOf = { fail("should not invoke browserCoordOf when HTML hits"); null }
        )
        assertEquals(monas, htmlResolver.resolve("https://maps.app.goo.gl/html").coord)
    }

    @Test
    fun browserCoordSkippedWhenNoMapsLink() = runBlocking {
        val resolver = SharedPlaceResolver(
            redirectOf = { null },
            bodyOf = { null },
            browserCoordOf = { fail("should not invoke browserCoordOf without Maps link"); null }
        )
        assertNull(resolver.resolve("https://example.com/?q=-6.1,106.8").coord)
        assertNull(resolver.resolve("just plain text").coord)
    }

    @Test
    fun browserCoordExceptionReturnsNullPreservingTitle() = runBlocking {
        val resolver = SharedPlaceResolver(
            redirectOf = { "https://maps.google.com/maps?q=Monas&ftid=0x2e:0x3d" },
            bodyOf = { null },
            browserCoordOf = { throw IllegalStateException("webview crashed") }
        )
        assertEquals(SharedPlace("Monas", null), resolver.resolve("Monas\nhttps://maps.app.goo.gl/err"))
    }

    @Test
    fun browserCoordCancellationExceptionIsRethrown() = runBlocking {
        val resolver = SharedPlaceResolver(
            redirectOf = { "https://maps.google.com/maps?q=Monas&ftid=0x2e:0x3d" },
            bodyOf = { null },
            browserCoordOf = { throw CancellationException("cancelled") }
        )
        try {
            resolver.resolve("Monas\nhttps://maps.app.goo.gl/cancel")
            fail("expected CancellationException")
        } catch (_: CancellationException) {
            // expected
        }
    }
}
