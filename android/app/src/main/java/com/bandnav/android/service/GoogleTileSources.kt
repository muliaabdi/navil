package com.bandnav.android.service

import org.osmdroid.tileprovider.tilesource.OnlineTileSourceBase
import org.osmdroid.util.MapTileIndex

object GoogleTileSources {
    private val BASE_URLS = arrayOf(
        "https://mt0.google.com/vt/",
        "https://mt1.google.com/vt/",
        "https://mt2.google.com/vt/",
        "https://mt3.google.com/vt/"
    )

    // Native Google Maps Night Mode palette (#242f3e land, #38414e/#746855 roads, #17263c water).
    const val NIGHT_APISTYLE =
        "s.t%3A0%7Cs.e%3Ag%7Cp.c%3A%23ff242f3e%2C" +
            "s.t%3A0%7Cs.e%3Al.t.s%7Cp.c%3A%23ff242f3e%2C" +
            "s.t%3A0%7Cs.e%3Al.t.f%7Cp.c%3A%23ff746855%2C" +
            "s.t%3A3%7Cs.e%3Ag%7Cp.c%3A%23ff38414e%2C" +
            "s.t%3A3%7Cs.e%3Ag.s%7Cp.c%3A%23ff212a37%2C" +
            "s.t%3A3%7Cs.e%3Al.t.f%7Cp.c%3A%23ff9ca5b3%2C" +
            "s.t%3A3.1%7Cs.e%3Ag%7Cp.c%3A%23ff746855%2C" +
            "s.t%3A6%7Cs.e%3Ag%7Cp.c%3A%23ff17263c%2C" +
            "s.t%3A2%7Cs.e%3Ag%7Cp.c%3A%23ff1b2634"

    // POI-free Night Mode variant for the compact 192x345 Mi Band 9 HUD segment.
    const val NIGHT_NO_POI_APISTYLE =
        "s.t%3A0%7Cs.e%3Ag%7Cp.c%3A%23ff242f3e%2C" +
            "s.t%3A0%7Cs.e%3Al.t.s%7Cp.c%3A%23ff242f3e%2C" +
            "s.t%3A0%7Cs.e%3Al.t.f%7Cp.c%3A%23ff746855%2C" +
            "s.t%3A2%7Cp.v%3Aoff%2C" +
            "s.t%3A3%7Cs.e%3Ag%7Cp.c%3A%23ff38414e%2C" +
            "s.t%3A3%7Cs.e%3Ag.s%7Cp.c%3A%23ff212a37%2C" +
            "s.t%3A3%7Cs.e%3Al.t.f%7Cp.c%3A%23ff9ca5b3%2C" +
            "s.t%3A3.1%7Cs.e%3Ag%7Cp.c%3A%23ff746855%2C" +
            "s.t%3A6%7Cs.e%3Ag%7Cp.c%3A%23ff17263c"

    fun bandDarkTileUrl(z: Int, x: Int, y: Int): String {
        val sub = (x + y) and 3
        return "https://mt$sub.google.com/vt/lyrs=m&x=$x&y=$y&z=$z&apistyle=$NIGHT_NO_POI_APISTYLE"
    }

    val DAY: OnlineTileSourceBase = object : OnlineTileSourceBase(
        "GoogleMaps-Day", 0, 20, 256, ".png", BASE_URLS
    ) {
        override fun getTileURLString(pMapTileIndex: Long): String {
            val z = MapTileIndex.getZoom(pMapTileIndex)
            val x = MapTileIndex.getX(pMapTileIndex)
            val y = MapTileIndex.getY(pMapTileIndex)
            return "${baseUrl}lyrs=m&x=$x&y=$y&z=$z"
        }
    }

    val NIGHT: OnlineTileSourceBase = object : OnlineTileSourceBase(
        "GoogleMaps-Night", 0, 20, 256, ".png", BASE_URLS
    ) {
        override fun getTileURLString(pMapTileIndex: Long): String {
            val z = MapTileIndex.getZoom(pMapTileIndex)
            val x = MapTileIndex.getX(pMapTileIndex)
            val y = MapTileIndex.getY(pMapTileIndex)
            return "${baseUrl}lyrs=m&x=$x&y=$y&z=$z&apistyle=$NIGHT_APISTYLE"
        }
    }
}
