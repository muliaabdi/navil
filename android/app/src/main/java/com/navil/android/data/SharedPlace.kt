package com.navil.android.data

import com.navil.android.model.GeoCoord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLDecoder

/** A destination shared from another app: an exact point, or a query to search for. */
data class SharedPlace(val name: String?, val coord: GeoCoord?)

object SharedPlaceParser {
    private const val NUMBER = """-?\d+(?:\.\d+)?"""
    private val link = Regex("""https://\S+""")
    // "!3d…!4d…" is the pin itself. "@lat,lng" is only the camera, used strictly as fallback.
    private val pin = Regex("""(?:!3d|%213d)($NUMBER)(?:!4d|%214d)($NUMBER)""")
    private val atCoord = Regex("""@($NUMBER),\s*($NUMBER)""")
    private val centerCoord = Regex("""(?:^|[?&])(?:center|ll|sll)=($NUMBER)(?:%2[cC]|,)\+?($NUMBER)""")
    private val latLng = Regex("""^($NUMBER),\s*\+?($NUMBER)$""")
    private val queryKeys = listOf("q", "query", "destination", "daddr", "ll", "center", "sll")
    // Never trust unpinned staticmap?center= from Google Maps HTML shell: it reflects requester IP/viewport.
    private val htmlMarkers = Regex("""[?&]markers=(?:[^&"']*?(?:%7[cC]|\|))?($NUMBER)(?:%2[cC]|,)\s*\+?($NUMBER)""")
    private val htmlLl = Regex("""[?&](?:ll|sll)=($NUMBER)(?:%2[cC]|,)\s*\+?($NUMBER)""")

    fun findLink(text: String): String? = link.find(text)?.value?.trimEnd('.', ',', ';', ')', '>')

    fun isMapsLink(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        if (uri.scheme?.lowercase() != "https") return false
        val host = uri.host?.lowercase() ?: return false
        return host == "maps.app.goo.gl" || host == "goo.gl" ||
            Regex("""(www\.|maps\.)?google(\.com?)?\.[a-z]{2,3}""").matches(host)
    }

    fun parseLink(url: String): SharedPlace = parseLink(url, allowCameraFallback = false)

    internal fun parseLink(url: String, allowCameraFallback: Boolean): SharedPlace {
        val uri = runCatching { URI(url) }.getOrNull() ?: return SharedPlace(null, null)
        val segments = uri.rawPath.orEmpty().split('/').map(::decode)
        val query = uri.rawQuery.orEmpty().split('&')
            .filter { it.isNotEmpty() }
            .associate { it.substringBefore('=') to decode(it.substringAfter('=', "")) }
        val candidates = queryKeys.mapNotNull { query[it] } +
            listOfNotNull(segmentAfter(segments, "place"), segmentAfter(segments, "search"))

        val exactCoord = pin.find(url)?.let(::toCoord)
            ?: candidates.firstNotNullOfOrNull { latLng.find(it)?.let(::toCoord) }
            ?: centerCoord.find(url)?.let(::toCoord)
        val coord = exactCoord ?: if (allowCameraFallback) atCoord.find(url)?.let(::toCoord) else null
        val name = candidates.firstOrNull { it.isNotBlank() && !latLng.matches(it) }
        return SharedPlace(name, coord)
    }

    internal fun parseCameraCoord(url: String): GeoCoord? = atCoord.find(url)?.let(::toCoord)

    internal fun parseHtmlCoords(html: String): GeoCoord? {
        val normalized = html
            .replace("&amp;", "&")
            .replace("\\u003d", "=", ignoreCase = true)
            .replace("\\u0026", "&", ignoreCase = true)
        return pin.find(normalized)?.let(::toCoord)
            ?: htmlMarkers.find(normalized)?.let(::toCoord)
            ?: htmlLl.find(normalized)?.let(::toCoord)
    }

    private fun segmentAfter(segments: List<String>, marker: String): String? =
        segments.indexOf(marker).takeIf { it >= 0 }?.let { segments.getOrNull(it + 1) }

    private fun decode(value: String): String =
        runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value).trim()

    private fun toCoord(match: MatchResult): GeoCoord? {
        val (lat, lng) = match.destructured
        return runCatching { GeoCoord(lat.toDouble(), lng.toDouble()) }.getOrNull()
            ?.takeIf { it.latitude in -90.0..90.0 && it.longitude in -180.0..180.0 }
    }
}

class SharedPlaceResolver(
    private val redirectOf: (String) -> String? = ::httpRedirect,
    private val bodyOf: (String) -> String? = ::httpBody,
    private val browserCoordOf: (suspend (String) -> GeoCoord?)? = null
) {
    constructor(redirectOf: (String) -> String?) : this(
        redirectOf = redirectOf,
        bodyOf = { null },
        browserCoordOf = null
    )

    suspend fun resolve(sharedText: String): SharedPlace = withContext(Dispatchers.IO) {
        // Google Maps puts the place name on the line above the link.
        val title = sharedText.lineSequence().map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("https://") }
        var url = SharedPlaceParser.findLink(sharedText)
        var lastMapsUrl: String? = null
        var fallbackCameraCoord: GeoCoord? = null
        var place = SharedPlace(null, null)
        var hops = 0
        while (url != null && SharedPlaceParser.isMapsLink(url)) {
            lastMapsUrl = url
            val found = SharedPlaceParser.parseLink(url, allowCameraFallback = false)
            if (fallbackCameraCoord == null) {
                fallbackCameraCoord = SharedPlaceParser.parseCameraCoord(url)
            }
            place = SharedPlace(found.name ?: place.name, found.coord)
            if (place.coord != null || hops++ == MAX_REDIRECTS) break
            url = redirectOf(url)
        }
        val resolvedCoord = place.coord
            ?: fallbackCameraCoord
            ?: lastMapsUrl?.let { target ->
                runCatching { bodyOf(target) }.getOrNull()?.let(SharedPlaceParser::parseHtmlCoords)
            }
            ?: lastMapsUrl?.let { target ->
                browserCoordOf?.let { resolver ->
                    try {
                        resolver(target)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                }
            }
        place.copy(name = title ?: place.name, coord = resolvedCoord)
    }
}

private fun httpRedirect(url: String): String? {
    val conn = URI(url).toURL().openConnection() as HttpURLConnection
    return try {
        conn.instanceFollowRedirects = false
        conn.connectTimeout = 10_000
        conn.readTimeout = 10_000
        conn.setRequestProperty("User-Agent", "Mozilla/5.0")
        conn.getHeaderField("Location")?.let { URI(url).resolve(it).toString() }
    } finally {
        conn.disconnect()
    }
}

private fun httpBody(url: String): String? {
    var currentUrl = url
    for (hop in 0..MAX_REDIRECTS) {
        if (!SharedPlaceParser.isMapsLink(currentUrl)) return null
        val conn = URI(currentUrl).toURL().openConnection() as HttpURLConnection
        val nextUrl = try {
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 10_000
            conn.readTimeout = 10_000
            conn.setRequestProperty("User-Agent", "Mozilla/5.0")
            val code = conn.responseCode
            if (code in 300..399) {
                if (hop == MAX_REDIRECTS) return null
                conn.getHeaderField("Location")?.let { URI(currentUrl).resolve(it).toString() }
                    ?: return null
            } else {
                return conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                    val buffer = CharArray(MAX_HTML_BYTES)
                    var total = 0
                    while (total < MAX_HTML_BYTES) {
                        val read = reader.read(buffer, total, MAX_HTML_BYTES - total)
                        if (read <= 0) break
                        total += read
                    }
                    if (total > 0) String(buffer, 0, total) else null
                }
            }
        } finally {
            conn.disconnect()
        }
        currentUrl = nextUrl
    }
    return null
}

private const val MAX_REDIRECTS = 5
private const val MAX_HTML_BYTES = 256 * 1024
