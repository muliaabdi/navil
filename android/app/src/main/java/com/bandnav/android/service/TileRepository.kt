package com.bandnav.android.service

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import com.bandnav.android.data.HttpJsonClient
import com.bandnav.android.model.GeoCoord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.LinkedHashMap
import java.util.LinkedHashSet
import java.util.concurrent.Semaphore
import kotlin.coroutines.coroutineContext
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

internal data class TileKey(val z: Int, val x: Int, val y: Int)

internal data class TileHttpResponse(val statusCode: Int, val bytes: ByteArray?)

object TileRepository {
    const val USER_AGENT = HttpJsonClient.USER_AGENT
    private const val OSM_PRIMARY_HOST = "tile.openstreetmap.org"
    private const val OSM_BAN_COOLDOWN_MS = 5 * 60_000L
    private const val IO_FAILURE_COOLDOWN_MS = 30_000L
    private const val TILE_TIMEOUT_MS = 5_000
    private const val MIN_VALID_IMAGE_BYTES = 100
    private const val MAX_MEMORY_BITMAPS = 96
    private const val PREFETCH_DELAY_MS = 75L
    private const val CORRIDOR_STEP_METERS = 150.0
    // Zoom 17 is what the band renderer draws, so it is planned first.
    private val CORRIDOR_ZOOMS = listOf(17, 16, 15)
    private const val MAX_PREFETCH_TILES = 1_500
    private const val MAX_DISK_BYTES = 200L * 1024 * 1024

    private val BAN_HTTP_CODES = setOf(403, 418, 429)
    private val CARTO_SUBDOMAINS = charArrayOf('a', 'b', 'c', 'd')

    private val networkSemaphore = Semaphore(4, true)

    @Volatile
    private var diskRoot: File = File(System.getProperty("java.io.tmpdir"), "navil_offline_tiles")

    @Volatile
    internal var clock: () -> Long = System::currentTimeMillis

    @Volatile
    private var osmBanBreaker = HostCircuitBreaker(
        failureThreshold = 1,
        cooldownMs = OSM_BAN_COOLDOWN_MS,
        clock = { clock() }
    )

    @Volatile
    private var ioBreaker = HostCircuitBreaker(
        failureThreshold = 2,
        cooldownMs = IO_FAILURE_COOLDOWN_MS,
        clock = { clock() }
    )

    @Volatile
    internal var httpFetcher: (String) -> TileHttpResponse = ::defaultHttpFetch

    private val bitmapCache = object : LinkedHashMap<String, Bitmap>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>?): Boolean =
            size > MAX_MEMORY_BITMAPS
    }

    fun init(context: Context) {
        setDiskRoot(File(context.filesDir, "offline_tiles"))
    }

    internal fun setDiskRoot(dir: File) {
        dir.mkdirs()
        diskRoot = dir
    }

    internal fun resetForTest(dir: File, testClock: () -> Long = System::currentTimeMillis) {
        clock = testClock
        osmBanBreaker = HostCircuitBreaker(
            failureThreshold = 1,
            cooldownMs = OSM_BAN_COOLDOWN_MS,
            clock = { clock() }
        )
        ioBreaker = HostCircuitBreaker(
            failureThreshold = 2,
            cooldownMs = IO_FAILURE_COOLDOWN_MS,
            clock = { clock() }
        )
        httpFetcher = ::defaultHttpFetch
        synchronized(bitmapCache) { bitmapCache.clear() }
        setDiskRoot(dir)
    }

    /** Deletes the oldest tiles until the cache fits in [maxBytes]. */
    fun trimDiskCache(maxBytes: Long = MAX_DISK_BYTES) {
        val files = diskRoot.walkTopDown().filter { it.isFile }.toList()
        var total = files.sumOf { it.length() }
        for (file in files.sortedBy { it.lastModified() }) {
            if (total <= maxBytes) return
            val size = file.length()
            if (file.delete()) total -= size
        }
    }

    fun createDarkColorFilter(): ColorMatrixColorFilter = ColorMatrixColorFilter(
        ColorMatrix(
            floatArrayOf(
                -0.70f, -0.05f, -0.03f, 0f, 210f,
                -0.04f, -0.70f, -0.04f, 0f, 218f,
                -0.03f, -0.05f, -0.66f, 0f, 224f,
                 0.00f,  0.00f,  0.00f, 1f,   0f
            )
        )
    )

    fun getOrFetchTileBytes(
        z: Int,
        x: Int,
        y: Int,
        allowNetwork: Boolean = MapFrameRenderer.isOnline(),
        bulk: Boolean = false
    ): ByteArray? {
        if (z < 0 || z > 20) return null
        val n = 1 shl z
        if (y < 0 || y >= n) return null
        val wrappedX = ((x % n) + n) % n

        readValidDiskTile(z, wrappedX, y)?.let { return it }
        if (!allowNetwork) return null

        networkSemaphore.acquire()
        return try {
            readValidDiskTile(z, wrappedX, y)?.let { return it }
            fetchFromMirrorsAndPersist(z, wrappedX, y, bulk)
        } finally {
            networkSemaphore.release()
        }
    }

    fun getOrFetchTileBitmap(
        z: Int,
        x: Int,
        y: Int,
        allowNetwork: Boolean = MapFrameRenderer.isOnline()
    ): Bitmap? {
        if (z < 0 || z > 20) return null
        val n = 1 shl z
        if (y < 0 || y >= n) return null
        val wrappedX = ((x % n) + n) % n
        val cacheKey = "$z/$wrappedX/$y"

        synchronized(bitmapCache) {
            val cached = bitmapCache[cacheKey]
            if (cached != null && !cached.isRecycled) return cached
            if (cached != null) bitmapCache.remove(cacheKey)
        }

        val bytes = getOrFetchTileBytes(z, wrappedX, y, allowNetwork) ?: return null
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        if (decoded == null) {
            tileFile(z, wrappedX, y).delete()
            return null
        }
        synchronized(bitmapCache) {
            bitmapCache[cacheKey] = decoded
        }
        return decoded
    }

    suspend fun prefetchRouteCorridor(
        geometry: List<GeoCoord>,
        zooms: List<Int> = CORRIDOR_ZOOMS,
        maxTiles: Int = MAX_PREFETCH_TILES
    ) = withContext(Dispatchers.IO) {
        val planned = planCorridorTiles(geometry, zooms, maxTiles)
        for (tile in planned) {
            coroutineContext.ensureActive()
            if (readValidDiskTile(tile.z, tile.x, tile.y) != null) continue
            if (!MapFrameRenderer.isOnline()) break
            getOrFetchTileBytes(tile.z, tile.x, tile.y, allowNetwork = true, bulk = true)
            delay(PREFETCH_DELAY_MS)
        }
    }

    internal fun planCorridorTiles(
        geometry: List<GeoCoord>,
        zooms: List<Int> = CORRIDOR_ZOOMS,
        maxTiles: Int = MAX_PREFETCH_TILES
    ): List<TileKey> {
        if (geometry.isEmpty() || zooms.isEmpty() || maxTiles <= 0) return emptyList()
        val validZooms = zooms.filter { it in 0..20 }
        if (validZooms.isEmpty()) return emptyList()

        val sampledPoints = samplePolyline(geometry)
        val result = LinkedHashSet<TileKey>(maxTiles)
        val neighborOffsets = intArrayOf(0, -1, 1)

        for (pt in sampledPoints) {
            for (z in validZooms) {
                val n = 1 shl z
                val cx = lonToTileX(pt.longitude, n)
                val cy = latToTileY(pt.latitude, n)
                // Add center tile before surrounding ring so tight maxTiles budgets keep the centerline.
                for (dx in neighborOffsets) {
                    for (dy in neighborOffsets) {
                        val ty = cy + dy
                        if (ty < 0 || ty >= n) continue
                        val tx = ((cx + dx) % n + n) % n
                        result.add(TileKey(z, tx, ty))
                        if (result.size >= maxTiles) return result.toList()
                    }
                }
            }
        }
        return result.toList()
    }

    internal fun candidateUrls(z: Int, x: Int, y: Int): List<String> = buildList(4) {
        if (z <= 19) {
            add("https://tile.openstreetmap.org/$z/$x/$y.png")
        }
        val cartoSub = CARTO_SUBDOMAINS[(x + y).mod(CARTO_SUBDOMAINS.size)]
        add("https://$cartoSub.basemaps.cartocdn.com/rastertiles/voyager/$z/$x/$y.png")
        add("https://tile.openstreetmap.de/$z/$x/$y.png")
        // ArcGIS World_Street_Map addresses tiles as {z}/{y}/{x}.
        add("https://server.arcgisonline.com/ArcGIS/rest/services/World_Street_Map/MapServer/tile/$z/$y/$x")
    }

    internal fun isValidImageBytes(bytes: ByteArray?): Boolean {
        if (bytes == null || bytes.size < MIN_VALID_IMAGE_BYTES) return false
        val isPng = bytes[0] == 0x89.toByte() &&
            bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte() &&
            bytes[4] == 0x0D.toByte() &&
            bytes[5] == 0x0A.toByte() &&
            bytes[6] == 0x1A.toByte() &&
            bytes[7] == 0x0A.toByte()
        val isJpeg = bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xD8.toByte() &&
            bytes[2] == 0xFF.toByte()
        return isPng || isJpeg
    }

    internal fun tileFile(z: Int, x: Int, y: Int): File =
        File(diskRoot, "$z/$x/$y.png")

    private fun readValidDiskTile(z: Int, x: Int, y: Int): ByteArray? {
        val file = tileFile(z, x, y)
        if (!file.isFile) return null
        val bytes = runCatching { file.readBytes() }.getOrNull()
        if (isValidImageBytes(bytes)) return bytes
        file.delete()
        return null
    }

    private fun fetchFromMirrorsAndPersist(z: Int, x: Int, y: Int, bulk: Boolean): ByteArray? {
        for (url in candidateUrls(z, x, y)) {
            val host = URL(url).host
            // The OSM tile usage policy forbids bulk prefetching.
            if (bulk && host == OSM_PRIMARY_HOST) continue
            if (host == OSM_PRIMARY_HOST && !osmBanBreaker.allows(host)) continue
            if (!ioBreaker.allows(host)) continue

            val response = try {
                httpFetcher(url)
            } catch (_: IOException) {
                ioBreaker.recordFailure(host)
                continue
            }

            if (response.statusCode in BAN_HTTP_CODES) {
                if (host == OSM_PRIMARY_HOST) {
                    osmBanBreaker.recordFailure(host)
                } else {
                    ioBreaker.recordFailure(host)
                }
                continue
            }

            val bytes = response.bytes
            if (response.statusCode == 200 && isValidImageBytes(bytes) && bytes != null) {
                ioBreaker.recordSuccess(host)
                if (host == OSM_PRIMARY_HOST) osmBanBreaker.recordSuccess(host)
                persistAtomically(tileFile(z, x, y), bytes)
                return bytes
            }
        }
        return null
    }

    private fun persistAtomically(target: File, bytes: ByteArray) {
        runCatching {
            val parent = target.parentFile ?: return
            if (!parent.exists()) parent.mkdirs()
            val tmp = File(parent, "${target.name}.${Thread.currentThread().id}.tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(target)) {
                target.writeBytes(bytes)
                tmp.delete()
            }
        }
    }

    private fun defaultHttpFetch(urlString: String): TileHttpResponse {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = TILE_TIMEOUT_MS
            readTimeout = TILE_TIMEOUT_MS
            setRequestProperty("User-Agent", USER_AGENT)
        }
        return try {
            val code = conn.responseCode
            val bytes = if (code == 200) conn.inputStream.use { it.readBytes() } else null
            TileHttpResponse(code, bytes)
        } finally {
            conn.disconnect()
        }
    }

    private fun samplePolyline(geometry: List<GeoCoord>): List<GeoCoord> {
        if (geometry.size <= 1) return geometry
        return buildList {
            add(geometry[0])
            for (i in 1 until geometry.size) {
                val a = geometry[i - 1]
                val b = geometry[i]
                val dist = haversineMeters(a, b)
                val steps = max(1, ceil(dist / CORRIDOR_STEP_METERS).toInt())
                for (step in 1..steps) {
                    val t = step.toDouble() / steps.toDouble()
                    add(
                        GeoCoord(
                            latitude = a.latitude + (b.latitude - a.latitude) * t,
                            longitude = a.longitude + (b.longitude - a.longitude) * t
                        )
                    )
                }
            }
        }
    }

    private fun haversineMeters(a: GeoCoord, b: GeoCoord): Double {
        val r = 6_371_000.0
        val dLat = Math.toRadians(b.latitude - a.latitude)
        val dLon = Math.toRadians(b.longitude - a.longitude)
        val sinLat = sin(dLat * 0.5)
        val sinLon = sin(dLon * 0.5)
        val h = sinLat * sinLat +
            cos(Math.toRadians(a.latitude)) * cos(Math.toRadians(b.latitude)) * sinLon * sinLon
        return 2.0 * r * atan2(sqrt(h), sqrt((1.0 - h).coerceAtLeast(0.0)))
    }

    private fun lonToTileX(lon: Double, n: Int): Int =
        floor((lon + 180.0) / 360.0 * n).toInt().coerceIn(0, n - 1)

    private fun latToTileY(lat: Double, n: Int): Int {
        val latRad = lat.coerceIn(-85.0511, 85.0511) * PI / 180.0
        val mercY = (1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0
        return floor(mercY * n).toInt().coerceIn(0, n - 1)
    }
}
