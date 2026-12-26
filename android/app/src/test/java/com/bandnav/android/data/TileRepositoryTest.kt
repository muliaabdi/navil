package com.bandnav.android.data

import com.bandnav.android.model.GeoCoord
import com.bandnav.android.service.MapFrameRenderer
import com.bandnav.android.service.TileHttpResponse
import com.bandnav.android.service.TileRepository
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class TileRepositoryTest {

    private lateinit var tempDir: File
    private var nowMs: Long = 1_000_000L

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("navil_tiles_test").toFile()
        nowMs = 1_000_000L
        MapFrameRenderer.isOnline = { true }
        TileRepository.resetForTest(tempDir) { nowMs }
    }

    @After
    fun tearDown() {
        MapFrameRenderer.isOnline = { true }
        tempDir.deleteRecursively()
    }

    @Test
    fun validatesPngAndJpegMagicHeadersAndMinimumByteSize() {
        val validPng = validPngBytes(140)
        val validJpeg = validJpegBytes(140)
        val tinyPng = validPngBytes(48)
        val htmlError = "<html><body>429 Too Many Requests</body></html>"
            .padEnd(160, ' ')
            .toByteArray(Charsets.UTF_8)

        assertTrue(TileRepository.isValidImageBytes(validPng))
        assertTrue(TileRepository.isValidImageBytes(validJpeg))
        assertFalse(TileRepository.isValidImageBytes(tinyPng))
        assertFalse(TileRepository.isValidImageBytes(htmlError))
        assertFalse(TileRepository.isValidImageBytes(null))
    }

    @Test
    fun candidateMirrorsFollowOrderAndRespectOsmZoom19Cap() {
        val z17 = TileRepository.candidateUrls(17, 104437, 67710)
        assertEquals(4, z17.size)
        assertEquals("https://tile.openstreetmap.org/17/104437/67710.png", z17[0])
        assertTrue(z17[1].matches(Regex("https://[abcd]\\.basemaps\\.cartocdn\\.com/rastertiles/voyager/17/104437/67710\\.png")))
        assertEquals("https://tile.openstreetmap.de/17/104437/67710.png", z17[2])
        assertEquals(
            "https://server.arcgisonline.com/ArcGIS/rest/services/World_Street_Map/MapServer/tile/17/67710/104437",
            z17[3]
        )

        val z20 = TileRepository.candidateUrls(20, 835496, 541680)
        assertEquals(3, z20.size)
        assertFalse(z20.any { it.contains("tile.openstreetmap.org") })
        assertTrue(z20[0].contains("basemaps.cartocdn.com/rastertiles/voyager/20/"))
    }

    @Test
    fun deletesCorruptDiskTileAndPersistsFetchedTileForOfflineReads() {
        val corruptFile = TileRepository.tileFile(17, 104437, 67710)
        corruptFile.parentFile?.mkdirs()
        corruptFile.writeBytes("corrupt".toByteArray())
        assertTrue(corruptFile.exists())

        assertNull(TileRepository.getOrFetchTileBytes(17, 104437, 67710, allowNetwork = false))
        assertFalse(corruptFile.exists())

        val expectedPng = validPngBytes(180)
        var networkCalls = 0
        TileRepository.httpFetcher = {
            networkCalls++
            TileHttpResponse(200, expectedPng)
        }

        val fetched = TileRepository.getOrFetchTileBytes(17, 104437, 67710, allowNetwork = true)
        assertNotNull(fetched)
        assertArrayEquals(expectedPng, fetched)
        assertEquals(1, networkCalls)
        assertTrue(corruptFile.isFile)

        val offlineHit = TileRepository.getOrFetchTileBytes(17, 104437, 67710, allowNetwork = false)
        assertArrayEquals(expectedPng, offlineHit)
        assertEquals(1, networkCalls)
    }

    @Test
    fun osmCircuitBreakerCoolsDownFiveMinutesOnHttp403Or429Or418() {
        val requestedUrls = ArrayList<String>()
        val png = validPngBytes(150)

        TileRepository.httpFetcher = { url ->
            requestedUrls.add(url)
            if (url.contains("tile.openstreetmap.org")) {
                TileHttpResponse(429, null)
            } else {
                TileHttpResponse(200, png)
            }
        }

        val first = TileRepository.getOrFetchTileBytes(17, 104437, 67710, allowNetwork = true)
        assertNotNull(first)
        assertEquals(2, requestedUrls.size)
        assertTrue(requestedUrls[0].contains("tile.openstreetmap.org"))
        assertTrue(requestedUrls[1].contains("basemaps.cartocdn.com"))

        requestedUrls.clear()
        nowMs += 120_000L
        val second = TileRepository.getOrFetchTileBytes(17, 104438, 67710, allowNetwork = true)
        assertNotNull(second)
        assertEquals(1, requestedUrls.size)
        assertFalse(requestedUrls[0].contains("tile.openstreetmap.org"))
        assertTrue(requestedUrls[0].contains("basemaps.cartocdn.com"))

        requestedUrls.clear()
        nowMs += 180_001L
        val third = TileRepository.getOrFetchTileBytes(17, 104439, 67710, allowNetwork = true)
        assertNotNull(third)
        assertTrue(requestedUrls[0].contains("tile.openstreetmap.org"))
    }

    @Test
    fun corridorPrefetchPlans3x3NeighborhoodAndSkipsAlreadyCachedTiles() = runTest {
        val geometry = listOf(
            GeoCoord(-6.2088, 106.8456),
            GeoCoord(-6.1950, 106.8350)
        )
        val planned = TileRepository.planCorridorTiles(
            geometry = geometry,
            zooms = listOf(15, 16, 17),
            maxTiles = 30
        )
        assertEquals(30, planned.size)
        assertEquals(30, planned.toSet().size)
        assertTrue(planned.any { it.z == 15 })
        assertTrue(planned.any { it.z == 16 })
        assertTrue(planned.any { it.z == 17 })

        val smallPlan = TileRepository.planCorridorTiles(
            geometry = listOf(GeoCoord(-6.2088, 106.8456)),
            zooms = listOf(17),
            maxTiles = 9
        )
        assertEquals(9, smallPlan.size)

        val preCached = smallPlan.first()
        val cachedFile = TileRepository.tileFile(preCached.z, preCached.x, preCached.y)
        cachedFile.parentFile?.mkdirs()
        cachedFile.writeBytes(validPngBytes(128))

        var fetchedCount = 0
        TileRepository.httpFetcher = {
            fetchedCount++
            TileHttpResponse(200, validPngBytes(128))
        }

        TileRepository.prefetchRouteCorridor(
            geometry = listOf(GeoCoord(-6.2088, 106.8456)),
            zooms = listOf(17),
            maxTiles = 9
        )
        assertEquals(8, fetchedCount)
    }

    private fun validPngBytes(size: Int): ByteArray = ByteArray(size).apply {
        val header = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
        )
        System.arraycopy(header, 0, this, 0, header.size)
    }

    private fun validJpegBytes(size: Int): ByteArray = ByteArray(size).apply {
        this[0] = 0xFF.toByte()
        this[1] = 0xD8.toByte()
        this[2] = 0xFF.toByte()
    }
}
