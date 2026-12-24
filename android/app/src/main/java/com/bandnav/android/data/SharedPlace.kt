package com.bandnav.android.data

import com.bandnav.android.model.GeoCoord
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
    // "!3d…!4d…" is the pin itself. "@lat,lng" is only the camera, so it is ignored.
    private val pin = Regex("""!3d($NUMBER)!4d($NUMBER)""")
    private val latLng = Regex("""^($NUMBER),\s*\+?($NUMBER)$""")
    private val queryKeys = listOf("q", "query", "destination", "daddr")

    fun findLink(text: String): String? = link.find(text)?.value

    fun isMapsLink(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        if (uri.scheme != "https") return false
        val host = uri.host ?: return false
        return host == "maps.app.goo.gl" || host == "goo.gl" ||
            Regex("""(www\.|maps\.)?google(\.com?)?\.[a-z]{2,3}""").matches(host)
    }

    fun parseLink(url: String): SharedPlace {
        val uri = runCatching { URI(url) }.getOrNull() ?: return SharedPlace(null, null)
        val segments = uri.rawPath.orEmpty().split('/').map(::decode)
        val query = uri.rawQuery.orEmpty().split('&')
            .map { it.substringBefore('=') to decode(it.substringAfter('=', "")) }
            .toMap()
        val candidates = queryKeys.mapNotNull { query[it] } +
            listOfNotNull(segmentAfter(segments, "place"), segmentAfter(segments, "search"))

        val coord = pin.find(url)?.let(::toCoord)
            ?: candidates.firstNotNullOfOrNull { latLng.find(it)?.let(::toCoord) }
        val name = candidates.firstOrNull { it.isNotBlank() && !latLng.matches(it) }
        return SharedPlace(name, coord)
    }

    private fun segmentAfter(segments: List<String>, marker: String): String? =
        segments.indexOf(marker).takeIf { it >= 0 }?.let { segments.getOrNull(it + 1) }

    private fun decode(value: String): String =
        runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value).trim()

    private fun toCoord(match: MatchResult): GeoCoord? {
        val (lat, lng) = match.destructured
        return GeoCoord(lat.toDouble(), lng.toDouble())
            .takeIf { it.latitude in -90.0..90.0 && it.longitude in -180.0..180.0 }
    }
}

class SharedPlaceResolver(private val redirectOf: (String) -> String? = ::httpRedirect) {
    suspend fun resolve(sharedText: String): SharedPlace = withContext(Dispatchers.IO) {
        // Google Maps puts the place name on the line above the link.
        val title = sharedText.lineSequence().map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("https://") }
        var url = SharedPlaceParser.findLink(sharedText)
        var place = SharedPlace(null, null)
        var hops = 0
        while (url != null && SharedPlaceParser.isMapsLink(url)) {
            val found = SharedPlaceParser.parseLink(url)
            place = SharedPlace(found.name ?: place.name, found.coord)
            if (place.coord != null || hops++ == MAX_REDIRECTS) break
            url = redirectOf(url)
        }
        place.copy(name = title ?: place.name)
    }

    private companion object {
        const val MAX_REDIRECTS = 5
    }
}

private fun httpRedirect(url: String): String? {
    val conn = URI(url).toURL().openConnection() as HttpURLConnection
    return try {
        conn.instanceFollowRedirects = false
        conn.connectTimeout = 10_000
        conn.readTimeout = 10_000
        conn.getHeaderField("Location")?.let { URI(url).resolve(it).toString() }
    } finally {
        conn.disconnect()
    }
}
