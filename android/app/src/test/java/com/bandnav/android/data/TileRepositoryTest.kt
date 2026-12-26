package com.bandnav.android.data

import com.bandnav.android.service.MapFrameRenderer
import com.bandnav.android.service.TileHttpResponse
import com.bandnav.android.service.TileRepository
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
    fun tilesComeOnlyFromOpenStreetMap() {
        assertEquals("https://tile.openstreetmap.org/17/104437/67710.png", TileRepository.tileUrl(17, 104437, 67710))
        assertNull(TileRepository.getOrFetchTileBytes(20, 0, 0, allowNetwork = true))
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
    fun banResponseStopsRequestsForFiveMinutes() {
        var calls = 0
        TileRepository.httpFetcher = {
            calls++
            TileHttpResponse(429, null)
        }

        assertNull(TileRepository.getOrFetchTileBytes(17, 104437, 67710, allowNetwork = true))
        nowMs += 120_000L
        assertNull(TileRepository.getOrFetchTileBytes(17, 104438, 67710, allowNetwork = true))
        assertEquals(1, calls)

        nowMs += 180_001L
        assertNull(TileRepository.getOrFetchTileBytes(17, 104439, 67710, allowNetwork = true))
        assertEquals(2, calls)
    }

    @Test
    fun staleTileIsRefreshedAndKeptWhenRefreshFails() {
        val old = validPngBytes(150)
        val file = TileRepository.tileFile(17, 104437, 67710)
        file.parentFile?.mkdirs()
        file.writeBytes(old)
        nowMs = file.lastModified() + 31L * 24 * 60 * 60_000
        var calls = 0
        TileRepository.httpFetcher = {
            calls++
            TileHttpResponse(500, null)
        }

        assertArrayEquals(old, TileRepository.getOrFetchTileBytes(17, 104437, 67710, allowNetwork = true))
        assertEquals(1, calls)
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
