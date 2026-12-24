package com.bandnav.android.data

import com.bandnav.android.model.GeoCoord
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
        val resolver = SharedPlaceResolver { "https://maps.google.com/maps?q=Jl.+Medan+Merdeka&ftid=0x2e:0x3d" }
        val place = resolver.resolve("Monas\nhttps://maps.app.goo.gl/abc")
        assertEquals(SharedPlace("Monas", null), place)
    }

    @Test
    fun doesNotRequestForeignHosts() = runBlocking {
        val resolver = SharedPlaceResolver { error("requested $it") }
        val place = resolver.resolve("https://example.com/?q=-6.1,106.8")
        assertNull(place.coord)
        assertNull(place.name)
    }
}
