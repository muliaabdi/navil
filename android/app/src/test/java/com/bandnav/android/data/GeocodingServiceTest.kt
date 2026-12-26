package com.bandnav.android.data

import com.bandnav.android.model.GeoCoord
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class GeocodingServiceTest {

    @Test
    fun compliantUserAgentIdentifiesNavilWithoutFakeBrowserPrefix() {
        assertEquals("Navil-Android/0.9.31 (+https://github.com/bandnav)", HttpJsonClient.USER_AGENT)
        assertFalse(HttpJsonClient.USER_AGENT.startsWith("Mozilla/"))
    }

    @Test
    fun parsesPhotonGeoJsonAndFormatsDistinctAddressParts() {
        val photonJson = """
            {
              "type": "FeatureCollection",
              "features": [
                {
                  "type": "Feature",
                  "geometry": {"type": "Point", "coordinates": [106.827153, -6.175392]},
                  "properties": {
                    "name": "Monumen Nasional",
                    "street": "Jalan Medan Merdeka",
                    "housenumber": "1",
                    "district": "Gambir",
                    "city": "Jakarta",
                    "country": "Indonesia"
                  }
                },
                {
                  "type": "Feature",
                  "geometry": {"type": "Point", "coordinates": [106.8456, -6.2088]},
                  "properties": {
                    "name": "Jakarta",
                    "city": "Jakarta",
                    "state": "DKI Jakarta",
                    "country": "Indonesia"
                  }
                },
                {
                  "type": "Feature",
                  "geometry": {"type": "Point", "coordinates": [107.6191, -6.9175]},
                  "properties": {}
                }
              ]
            }
        """.trimIndent()

        val places = GeocodingService.parsePhotonJson(photonJson)
        assertEquals(3, places.size)

        assertEquals("Monumen Nasional", places[0].name)
        assertEquals("Jalan Medan Merdeka 1, Gambir, Jakarta, Indonesia", places[0].subtitle)
        assertEquals(-6.175392, places[0].coord.latitude, 1e-6)
        assertEquals(106.827153, places[0].coord.longitude, 1e-6)

        assertEquals("Jakarta", places[1].name)
        assertEquals("DKI Jakarta, Indonesia", places[1].subtitle)

        assertEquals("Location", places[2].name)
        assertEquals("Location", places[2].subtitle)
    }

    @Test
    fun parsesNominatimJsonV2WithEnglishLocationFallback() {
        val nominatimJson = """
            [
              {
                "lat": "-6.1753924",
                "lon": "106.8271528",
                "name": "Monas",
                "display_name": "Monas, Gambir, Jakarta Pusat, DKI Jakarta, Indonesia"
              },
              {
                "lat": "-6.21462",
                "lon": "106.84513",
                "name": "",
                "display_name": ""
              }
            ]
        """.trimIndent()

        val places = GeocodingService.parseNominatimJson(nominatimJson)
        assertEquals(2, places.size)
        assertEquals("Monas", places[0].name)
        assertEquals("Monas, Gambir, Jakarta Pusat, DKI Jakarta, Indonesia", places[0].subtitle)
        assertEquals(-6.1753924, places[0].coord.latitude, 1e-6)
        assertEquals(106.8271528, places[0].coord.longitude, 1e-6)

        assertEquals("Location", places[1].name)
        assertEquals("Location", places[1].subtitle)
    }

    @Test
    fun searchUsesPhotonWithBiasFirstThenFallsBackToNominatimIdThenGlobal() = runTest {
        val bias = GeoCoord(-6.2088, 106.8456)
        val requestedUrls = ArrayList<String>()

        val photonService = GeocodingService { url ->
            requestedUrls.add(url)
            """
            {
              "type": "FeatureCollection",
              "features": [{
                "type": "Feature",
                "geometry": {"type": "Point", "coordinates": [106.8227, -6.1931]},
                "properties": {"name": "Bundaran HI", "city": "Jakarta"}
              }]
            }
            """.trimIndent()
        }

        val primary = photonService.search("Bundaran HI", bias)
        assertEquals(1, primary.size)
        assertEquals("Bundaran HI", primary[0].name)
        assertEquals(1, requestedUrls.size)
        assertTrue(requestedUrls[0].startsWith("https://photon.komoot.io/api/?q=Bundaran+HI&limit=8"))
        assertTrue(requestedUrls[0].contains("&lat=-6.2088&lon=106.8456"))

        requestedUrls.clear()
        val fallbackService = GeocodingService { url ->
            requestedUrls.add(url)
            when {
                url.contains("photon.komoot.io") -> throw IOException("Photon down")
                url.contains("countrycodes=id") -> "[]"
                else -> """[{"lat":"35.6812","lon":"139.7671","name":"Tokyo Station","display_name":"Tokyo Station, Japan"}]"""
            }
        }

        val fallback = fallbackService.search("Tokyo Station", bias = null)
        assertEquals(3, requestedUrls.size)
        assertTrue(requestedUrls[0].contains("photon.komoot.io"))
        assertTrue(requestedUrls[1].contains("nominatim.openstreetmap.org") && requestedUrls[1].contains("countrycodes=id"))
        assertTrue(requestedUrls[2].contains("nominatim.openstreetmap.org") && !requestedUrls[2].contains("countrycodes=id"))
        assertEquals(1, fallback.size)
        assertEquals("Tokyo Station", fallback[0].name)
    }
}
