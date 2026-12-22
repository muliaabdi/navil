package com.bandnav.android.data

import com.bandnav.android.model.GeoCoord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Fetches lightweight surrounding road geometries from OpenStreetMap Overpass API
 * for heading-up vector map context on Mi Band 9. Cached by distance to keep requests minimal.
 */
class NearbyRoadsService {
    private var lastFetchCoord: GeoCoord? = null
    private var cachedRoads: List<List<GeoCoord>> = emptyList()

    suspend fun getNearbyRoads(center: GeoCoord): List<List<GeoCoord>> = withContext(Dispatchers.IO) {
        val prev = lastFetchCoord
        if (prev != null && approxMeters(prev, center) < 80.0 && cachedRoads.isNotEmpty()) {
            return@withContext cachedRoads
        }

        val query = """
            [out:json][timeout:6];
            way["highway"~"primary|secondary|tertiary|residential|unclassified|service"](around:240,${center.latitude},${center.longitude});
            out geom 18;
        """.trimIndent()

        runCatching {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val url = "https://overpass-api.de/api/interpreter?data=$encoded"
            val root = JSONObject(HttpJsonClient.get(url, timeoutMs = 6_000))
            val elements = root.optJSONArray("elements") ?: return@runCatching emptyList()
            buildList {
                for (i in 0 until elements.length()) {
                    val geom = elements.getJSONObject(i).optJSONArray("geometry") ?: continue
                    if (geom.length() < 2) continue
                    val poly = buildList(geom.length()) {
                        for (j in 0 until geom.length()) {
                            val pt = geom.getJSONObject(j)
                            add(GeoCoord(pt.getDouble("lat"), pt.getDouble("lon")))
                        }
                    }
                    add(poly)
                }
            }
        }.onSuccess { roads ->
            if (roads.isNotEmpty()) {
                lastFetchCoord = center
                cachedRoads = roads
            }
        }.getOrDefault(cachedRoads)
    }

    private fun approxMeters(a: GeoCoord, b: GeoCoord): Double {
        val dLat = (a.latitude - b.latitude) * 111_320.0
        val dLon = (a.longitude - b.longitude) * 111_320.0 * kotlin.math.cos(Math.toRadians(a.latitude))
        return kotlin.math.sqrt(dLat * dLat + dLon * dLon)
    }
}
