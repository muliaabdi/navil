package com.bandnav.android.service

import org.osmdroid.tileprovider.tilesource.OnlineTileSourceBase
import org.osmdroid.util.MapTileIndex

object GoogleTileSources {
    private val VOYAGER_BASE_URLS = arrayOf(
        "https://a.basemaps.cartocdn.com/rastertiles/voyager/",
        "https://b.basemaps.cartocdn.com/rastertiles/voyager/",
        "https://c.basemaps.cartocdn.com/rastertiles/voyager/",
        "https://d.basemaps.cartocdn.com/rastertiles/voyager/"
    )

    private val DARK_BASE_URLS = arrayOf(
        "https://a.basemaps.cartocdn.com/rastertiles/dark_all/",
        "https://b.basemaps.cartocdn.com/rastertiles/dark_all/",
        "https://c.basemaps.cartocdn.com/rastertiles/dark_all/",
        "https://d.basemaps.cartocdn.com/rastertiles/dark_all/"
    )

    private const val ATTRIBUTION = "© OpenStreetMap contributors, © CARTO"

    val DAY: OnlineTileSourceBase = object : OnlineTileSourceBase(
        "Navil-CartoVoyager", 0, 20, 256, ".png", VOYAGER_BASE_URLS, ATTRIBUTION
    ) {
        override fun getTileURLString(pMapTileIndex: Long): String {
            val z = MapTileIndex.getZoom(pMapTileIndex)
            val x = MapTileIndex.getX(pMapTileIndex)
            val y = MapTileIndex.getY(pMapTileIndex)
            return "$baseUrl$z/$x/$y.png"
        }
    }

    val NIGHT: OnlineTileSourceBase = object : OnlineTileSourceBase(
        "Navil-CartoDark", 0, 20, 256, ".png", DARK_BASE_URLS, ATTRIBUTION
    ) {
        override fun getTileURLString(pMapTileIndex: Long): String {
            val z = MapTileIndex.getZoom(pMapTileIndex)
            val x = MapTileIndex.getX(pMapTileIndex)
            val y = MapTileIndex.getY(pMapTileIndex)
            return "$baseUrl$z/$x/$y.png"
        }
    }
}
