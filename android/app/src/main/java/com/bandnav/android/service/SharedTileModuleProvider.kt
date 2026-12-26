package com.bandnav.android.service

import android.graphics.drawable.Drawable
import org.osmdroid.tileprovider.MapTileProviderArray
import org.osmdroid.tileprovider.modules.CantContinueException
import org.osmdroid.tileprovider.modules.MapTileModuleProviderBase
import org.osmdroid.tileprovider.tilesource.BitmapTileSourceBase
import org.osmdroid.tileprovider.tilesource.ITileSource
import org.osmdroid.tileprovider.tilesource.XYTileSource
import org.osmdroid.tileprovider.util.SimpleRegisterReceiver
import org.osmdroid.util.MapTileIndex
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.CopyrightOverlay
import java.io.ByteArrayInputStream

class SharedTileModuleProvider(
    initialTileSource: ITileSource = SOURCE
) : MapTileModuleProviderBase(4, 32) {

    @Volatile
    private var tileSource: ITileSource = initialTileSource

    override fun getName(): String = "NavilSharedTileCache"

    override fun getThreadGroupName(): String = "navil-shared-tiles"

    // Report offline-capable so osmdroid keeps querying the shared disk cache in Airplane mode.
    override fun getUsesDataConnection(): Boolean = false

    override fun getMinimumZoomLevel(): Int = tileSource.minimumZoomLevel

    override fun getMaximumZoomLevel(): Int = tileSource.maximumZoomLevel

    override fun setTileSource(pTileSource: ITileSource) {
        tileSource = pTileSource
    }

    override fun getTileLoader(): TileLoader = Loader()

    private inner class Loader : TileLoader() {
        override fun loadTile(pMapTileIndex: Long): Drawable? {
            val source = tileSource
            val z = MapTileIndex.getZoom(pMapTileIndex)
            val x = MapTileIndex.getX(pMapTileIndex)
            val y = MapTileIndex.getY(pMapTileIndex)
            val bytes = TileRepository.getOrFetchTileBytes(
                z = z,
                x = x,
                y = y,
                allowNetwork = MapFrameRenderer.isOnline()
            ) ?: return null

            return try {
                ByteArrayInputStream(bytes).use { stream -> source.getDrawable(stream) }
            } catch (lowMem: BitmapTileSourceBase.LowMemoryException) {
                throw CantContinueException(lowMem)
            } catch (_: Exception) {
                null
            }
        }
    }

    companion object {
        /** Zoom range and attribution only; tile URLs come from [TileRepository]. */
        private val SOURCE = XYTileSource(
            "NavilShared", 0, 20, 256, ".png", arrayOf(""),
            "© OpenStreetMap contributors, © CARTO"
        )

        fun attachTo(mapView: MapView, darkMode: Boolean) {
            val context = mapView.context.applicationContext
            mapView.tileProvider = MapTileProviderArray(
                SOURCE,
                SimpleRegisterReceiver(context),
                arrayOf<MapTileModuleProviderBase>(SharedTileModuleProvider())
            )
            mapView.overlayManager.tilesOverlay.setColorFilter(
                if (darkMode) TileRepository.createDarkColorFilter() else null
            )
            mapView.overlays.add(CopyrightOverlay(mapView.context))
        }
    }
}
