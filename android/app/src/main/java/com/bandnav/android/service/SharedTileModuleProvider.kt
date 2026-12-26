package com.bandnav.android.service

import android.graphics.drawable.Drawable
import org.osmdroid.tileprovider.MapTileProviderArray
import org.osmdroid.tileprovider.modules.CantContinueException
import org.osmdroid.tileprovider.modules.MapTileModuleProviderBase
import org.osmdroid.tileprovider.tilesource.BitmapTileSourceBase
import org.osmdroid.tileprovider.tilesource.ITileSource
import org.osmdroid.tileprovider.util.SimpleRegisterReceiver
import org.osmdroid.util.MapTileIndex
import org.osmdroid.views.MapView
import java.io.ByteArrayInputStream

class SharedTileModuleProvider(
    initialTileSource: ITileSource = GoogleTileSources.DAY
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
        @JvmStatic
        fun attachTo(mapView: MapView, darkMode: Boolean) {
            val appContext = mapView.context.applicationContext
            TileRepository.init(appContext)

            val existing = mapView.tileProvider
            val alreadyAttached = existing is MapTileProviderArray &&
                existing.tileSource == GoogleTileSources.DAY &&
                existing.hasSharedProvider()

            if (!alreadyAttached) {
                val source = GoogleTileSources.DAY
                val module = SharedTileModuleProvider(source)
                mapView.tileProvider = InspectableArray(
                    source,
                    SimpleRegisterReceiver(appContext),
                    arrayOf(module)
                )
            }

            mapView.overlayManager.tilesOverlay.setColorFilter(
                if (darkMode) TileRepository.createDarkColorFilter() else null
            )
            mapView.invalidate()
        }

        private class InspectableArray(
            source: ITileSource,
            receiver: SimpleRegisterReceiver,
            providers: Array<MapTileModuleProviderBase>
        ) : MapTileProviderArray(source, receiver, providers) {
            fun containsShared(): Boolean = mTileProviderList.any { it is SharedTileModuleProvider }
        }

        private fun MapTileProviderArray.hasSharedProvider(): Boolean =
            this is InspectableArray && containsShared()
    }
}
