package com.bandnav.android.data

import com.bandnav.android.BuildConfig
import com.bandnav.android.model.GeoCoord
import com.bandnav.android.model.PlaceResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

internal object HttpJsonClient {
    fun get(urlString: String, timeoutMs: Int = 10_000): String {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("User-Agent", "BandNav-Android/0.1.0 (https://github.com/bandnav)")
        }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code")
            }
            body
        } finally {
            conn.disconnect()
        }
    }
}

class GeocodingService(private val tomtomKey: String = BuildConfig.TOMTOM_API_KEY) {
    suspend fun search(query: String, bias: GeoCoord?): List<PlaceResult> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()

        if (tomtomKey.isNotEmpty()) {
            val found = runCatching { searchTomTom(trimmed, bias) }.getOrNull()
            if (!found.isNullOrEmpty()) return@withContext found
        }
        searchNominatim(trimmed, bias)
    }

    private fun searchTomTom(query: String, bias: GeoCoord?): List<PlaceResult> {
        // URLEncoder emits "+" for spaces, which a path segment would keep literally.
        val encoded = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
        val position = bias?.let { "&lat=${it.latitude}&lon=${it.longitude}" }.orEmpty()
        val url = "https://api.tomtom.com/search/2/search/$encoded.json?key=$tomtomKey&limit=8$position"
        val results = JSONObject(HttpJsonClient.get(url)).getJSONArray("results")
        return buildList(results.length()) {
            for (i in 0 until results.length()) {
                val obj = results.getJSONObject(i)
                val position = obj.optJSONObject("position") ?: continue
                val address = obj.optJSONObject("address")?.optString("freeformAddress").orEmpty()
                val name = obj.optJSONObject("poi")?.optString("name").orEmpty()
                    .ifBlank { address.substringBefore(",") }
                add(
                    PlaceResult(
                        name = name,
                        subtitle = address,
                        coord = GeoCoord(position.getDouble("lat"), position.getDouble("lon"))
                    )
                )
            }
        }
    }

    private fun searchNominatim(query: String, bias: GeoCoord?): List<PlaceResult> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val viewbox = bias?.let {
            val dLat = 0.25
            val dLon = 0.25
            "&viewbox=${it.longitude - dLon},${it.latitude + dLat},${it.longitude + dLon},${it.latitude - dLat}"
        }.orEmpty()

        val url = "https://nominatim.openstreetmap.org/search?format=jsonv2&limit=8&q=$encoded$viewbox"
        val array = JSONArray(HttpJsonClient.get(url))
        return buildList(array.length()) {
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val lat = obj.optDouble("lat", Double.NaN)
                val lon = obj.optDouble("lon", Double.NaN)
                if (lat.isNaN() || lon.isNaN()) continue
                val displayName = obj.optString("display_name")
                val shortName = obj.optString("name").ifBlank {
                    displayName.substringBefore(",").ifBlank { "Lokasi" }
                }
                add(
                    PlaceResult(
                        name = shortName,
                        subtitle = displayName,
                        coord = GeoCoord(lat, lon)
                    )
                )
            }
        }
    }
}
