package com.bandnav.android.data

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
    const val USER_AGENT = "Navil-Android/0.9.31 (+https://github.com/bandnav)"

    fun get(urlString: String, timeoutMs: Int = 10_000): String {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "application/json")
        }
        return readResponse(conn)
    }

    fun postJson(urlString: String, jsonBody: String, timeoutMs: Int = 12_000): String {
        val payload = jsonBody.toByteArray(Charsets.UTF_8)
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            doOutput = true
            setFixedLengthStreamingMode(payload.size)
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
        }
        return try {
            conn.outputStream.use { it.write(payload) }
            readResponse(conn)
        } finally {
            conn.disconnect()
        }
    }

    private fun readResponse(conn: HttpURLConnection): String = try {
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

class GeocodingService(
    private val httpGet: (String) -> String = { HttpJsonClient.get(it) }
) {
    suspend fun search(query: String, bias: GeoCoord?): List<PlaceResult> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()

        val photonResults = runCatching { searchPhoton(trimmed, bias) }.getOrNull()
        if (!photonResults.isNullOrEmpty()) return@withContext photonResults

        val idResults = runCatching { searchNominatim(trimmed, bias, countryCodes = "id") }.getOrNull()
        if (!idResults.isNullOrEmpty()) return@withContext idResults

        searchNominatim(trimmed, bias, countryCodes = null)
    }

    private fun searchPhoton(query: String, bias: GeoCoord?): List<PlaceResult> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val biasParams = bias?.let { "&lat=${it.latitude}&lon=${it.longitude}" }.orEmpty()
        val url = "https://photon.komoot.io/api/?q=$encoded&limit=8$biasParams"
        return parsePhotonJson(httpGet(url))
    }

    private fun searchNominatim(query: String, bias: GeoCoord?, countryCodes: String?): List<PlaceResult> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val countryParam = countryCodes?.let { "&countrycodes=$it" }.orEmpty()
        val viewbox = bias?.let {
            val dLat = 0.25
            val dLon = 0.25
            "&viewbox=${it.longitude - dLon},${it.latitude + dLat},${it.longitude + dLon},${it.latitude - dLat}"
        }.orEmpty()
        val url = "https://nominatim.openstreetmap.org/search?format=jsonv2&limit=8$countryParam&q=$encoded$viewbox"
        return parseNominatimJson(httpGet(url))
    }

    companion object {
        internal fun parsePhotonJson(body: String): List<PlaceResult> {
            val features = JSONObject(body).optJSONArray("features") ?: return emptyList()
            return buildList(features.length()) {
                for (i in 0 until features.length()) {
                    val feature = features.optJSONObject(i) ?: continue
                    val coords = feature.optJSONObject("geometry")?.optJSONArray("coordinates") ?: continue
                    if (coords.length() < 2) continue
                    // GeoJSON stores coordinates as [longitude, latitude].
                    val lon = coords.optDouble(0, Double.NaN)
                    val lat = coords.optDouble(1, Double.NaN)
                    if (lat.isNaN() || lon.isNaN()) continue

                    val props = feature.optJSONObject("properties") ?: JSONObject()
                    val street = listOf(
                        props.optString("street").trim(),
                        props.optString("housenumber").trim()
                    ).filter { it.isNotEmpty() }.joinToString(" ")
                    val locality = props.optString("locality").trim()
                    val district = props.optString("district").trim()
                    val city = props.optString("city").trim()
                    val state = props.optString("state").trim()
                    val country = props.optString("country").trim()

                    val name = props.optString("name").trim()
                        .ifBlank { street }
                        .ifBlank { locality }
                        .ifBlank { district }
                        .ifBlank { city }
                        .ifBlank { "Location" }

                    val subtitleParts = LinkedHashSet<String>()
                    for (part in listOf(street, locality, district, city, state, country)) {
                        if (part.isNotEmpty() && !part.equals(name, ignoreCase = true)) {
                            subtitleParts.add(part)
                        }
                    }
                    val subtitle = if (subtitleParts.isEmpty()) name else subtitleParts.joinToString(", ")

                    add(PlaceResult(name = name, subtitle = subtitle, coord = GeoCoord(lat, lon)))
                }
            }
        }

        internal fun parseNominatimJson(body: String): List<PlaceResult> {
            val array = JSONArray(body)
            return buildList(array.length()) {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val lat = obj.optString("lat").toDoubleOrNull() ?: obj.optDouble("lat", Double.NaN)
                    val lon = obj.optString("lon").toDoubleOrNull() ?: obj.optDouble("lon", Double.NaN)
                    if (lat.isNaN() || lon.isNaN()) continue

                    val displayName = obj.optString("display_name").trim()
                    val shortName = obj.optString("name").trim().ifBlank {
                        displayName.substringBefore(",").trim().ifBlank { "Location" }
                    }
                    add(
                        PlaceResult(
                            name = shortName,
                            subtitle = displayName.ifBlank { shortName },
                            coord = GeoCoord(lat, lon)
                        )
                    )
                }
            }
        }
    }
}
