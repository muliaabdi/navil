package com.bandnav.android.service

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import com.bandnav.android.data.HttpJsonClient
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.LinkedHashMap
import java.util.concurrent.Semaphore

internal data class TileHttpResponse(val statusCode: Int, val bytes: ByteArray?)

/**
 * OpenStreetMap tiles only, fetched on demand. The OSM tile policy forbids prefetching and offline
 * packs, and the keyless alternatives either require a key or forbid app use.
 */
object TileRepository {
    const val USER_AGENT = HttpJsonClient.USER_AGENT
    private const val TILE_HOST = "tile.openstreetmap.org"
    private const val BAN_COOLDOWN_MS = 5 * 60_000L
    private const val IO_FAILURE_COOLDOWN_MS = 30_000L
    private const val TILE_TIMEOUT_MS = 5_000
    private const val MIN_VALID_IMAGE_BYTES = 100
    private const val MAX_MEMORY_BITMAPS = 96
    private const val MAX_ZOOM = 19
    private const val MAX_DISK_BYTES = 200L * 1024 * 1024
    // The policy asks clients to keep tiles at least 7 days.
    private const val REFRESH_AFTER_MS = 30L * 24 * 60 * 60_000
    private const val CACHE_DIR = "osm_tiles"
    // Holds watermarked tiles from mirrors that now require a key.
    private const val LEGACY_CACHE_DIR = "offline_tiles"

    private val BAN_HTTP_CODES = setOf(403, 418, 429)

    private val networkSemaphore = Semaphore(4, true)

    @Volatile
    private var diskRoot: File = File(System.getProperty("java.io.tmpdir"), "navil_osm_tiles")

    @Volatile
    internal var clock: () -> Long = System::currentTimeMillis

    @Volatile
    private var banBreaker = HostCircuitBreaker(
        failureThreshold = 1,
        cooldownMs = BAN_COOLDOWN_MS,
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
        setDiskRoot(File(context.filesDir, CACHE_DIR))
    }

    internal fun setDiskRoot(dir: File) {
        dir.mkdirs()
        diskRoot = dir
    }

    internal fun resetForTest(dir: File, testClock: () -> Long = System::currentTimeMillis) {
        clock = testClock
        banBreaker = HostCircuitBreaker(
            failureThreshold = 1,
            cooldownMs = BAN_COOLDOWN_MS,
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

    fun deleteLegacyCache(context: Context) {
        File(context.filesDir, LEGACY_CACHE_DIR).deleteRecursively()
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
        allowNetwork: Boolean = MapFrameRenderer.isOnline()
    ): ByteArray? {
        if (z < 0 || z > MAX_ZOOM) return null
        val n = 1 shl z
        if (y < 0 || y >= n) return null
        val wrappedX = ((x % n) + n) % n

        val cached = readValidDiskTile(z, wrappedX, y)
        if (!allowNetwork || (cached != null && !isStale(tileFile(z, wrappedX, y)))) return cached

        networkSemaphore.acquire()
        return try {
            fetchAndPersist(z, wrappedX, y) ?: cached
        } finally {
            networkSemaphore.release()
        }
    }

    fun needsFetch(z: Int, x: Int, y: Int): Boolean {
        val file = tileFile(z, x, y)
        return !file.isFile || isStale(file)
    }

    /** Returns true when a tile that was not cached before is now available. */
    fun fetchTiles(tiles: List<Triple<Int, Int, Int>>): Boolean {
        var added = false
        for ((z, x, y) in tiles) {
            val wasCached = tileFile(z, x, y).isFile
            if (getOrFetchTileBytes(z, x, y) != null && !wasCached) added = true
        }
        return added
    }

    fun getOrFetchTileBitmap(
        z: Int,
        x: Int,
        y: Int,
        allowNetwork: Boolean = MapFrameRenderer.isOnline()
    ): Bitmap? {
        if (z < 0 || z > MAX_ZOOM) return null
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

    internal fun tileUrl(z: Int, x: Int, y: Int): String = "https://$TILE_HOST/$z/$x/$y.png"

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

    private fun isStale(file: File): Boolean = clock() - file.lastModified() > REFRESH_AFTER_MS

    private fun readValidDiskTile(z: Int, x: Int, y: Int): ByteArray? {
        val file = tileFile(z, x, y)
        if (!file.isFile) return null
        val bytes = runCatching { file.readBytes() }.getOrNull()
        if (isValidImageBytes(bytes)) return bytes
        file.delete()
        return null
    }

    private fun fetchAndPersist(z: Int, x: Int, y: Int): ByteArray? {
        if (!banBreaker.allows(TILE_HOST) || !ioBreaker.allows(TILE_HOST)) return null

        val response = try {
            httpFetcher(tileUrl(z, x, y))
        } catch (_: IOException) {
            ioBreaker.recordFailure(TILE_HOST)
            return null
        }

        if (response.statusCode in BAN_HTTP_CODES) {
            banBreaker.recordFailure(TILE_HOST)
            return null
        }
        val bytes = response.bytes
        if (response.statusCode != 200 || bytes == null || !isValidImageBytes(bytes)) return null
        ioBreaker.recordSuccess(TILE_HOST)
        banBreaker.recordSuccess(TILE_HOST)
        persistAtomically(tileFile(z, x, y), bytes)
        return bytes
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
}
