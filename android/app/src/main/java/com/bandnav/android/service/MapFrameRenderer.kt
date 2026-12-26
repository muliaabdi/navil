package com.bandnav.android.service

import com.bandnav.android.BandConstants
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import com.bandnav.android.model.GeoCoord
import com.bandnav.android.model.RouteData
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.tan

data class RenderedFrame(
    val bitmap: Bitmap,
    val jpegBytes: ByteArray
)

/** Offscreen renderer for the dark map segment shown behind the turn arrow on Mi Band 9. */
object MapFrameRenderer {
    private const val BAND_WIDTH = 192
    private val tileCache = ConcurrentHashMap<String, Bitmap>()
    private val breaker = HostCircuitBreaker()

    /** Set by the application; false skips tile downloads and draws the route on a plain background. */
    @Volatile
    var isOnline: () -> Boolean = { true }

    /**
     * Renders a zoomed-in dark-mode segment map behind the large turn arrow:
     * - Portrait: 192x345 (heading-up, anchor slightly below arrow center).
     * - Landscape: 192x224 (drawn horizontal 224x192, rotated -90deg CW for band hardware).
     * Uses Google night tiles (fallback OSM, then ArcGIS, colour-inverted), glowing teal route,
     * and top/bottom dark vignettes for high AMOLED arrow contrast.
     */
    fun renderDarkSegmentMap(
        center: GeoCoord,
        headingDegrees: Float,
        route: RouteData?,
        landscape: Boolean = false,
        jpegQuality: Int = 46
    ): RenderedFrame {
        val drawW = if (landscape) 224 else BAND_WIDTH
        val drawH = if (landscape) BAND_WIDTH else 345
        val anchorX = drawW * 0.5f
        // The rider sits below the middle so more of the road ahead shows.
        val anchorY = if (landscape) 132f else 236f
        val zoom = 17

        val bitmap = Bitmap.createBitmap(drawW, drawH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(24, 34, 48))

        val n = 1 shl zoom
        val scale = 256.0 * n
        val centerPxX = (center.longitude + 180.0) / 360.0 * scale
        val centerPxY = mercatorY(center.latitude) * scale
        val centerTileX = floor(centerPxX / 256.0).toInt()
        val centerTileY = floor(centerPxY / 256.0).toInt()

        canvas.save()
        canvas.translate(anchorX, anchorY)
        canvas.rotate(-headingDegrees)
        val rawPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        val fallbackDarkMatrix = android.graphics.ColorMatrix(floatArrayOf(
            -0.68f,  0.0f,  0.0f, 0f, 200f,
             0.0f,  -0.68f, 0.0f, 0f, 205f,
             0.0f,   0.0f, -0.62f, 0f, 208f,
             0.0f,   0.0f,  0.0f, 1f,   0f
        ))
        val fallbackDarkPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = android.graphics.ColorMatrixColorFilter(fallbackDarkMatrix)
        }
        for (dx in -1..1) {
            for (dy in -1..1) {
                val tx = centerTileX + dx
                val ty = centerTileY + dy
                if (ty < 0 || ty >= n) continue
                val wrappedX = ((tx % n) + n) % n
                val left = (tx * 256.0 - centerPxX).toFloat()
                val top = (ty * 256.0 - centerPxY).toFloat()
                val googleDark = fetchGoogleDarkTile(zoom, wrappedX, ty)
                if (googleDark != null) {
                    canvas.drawBitmap(googleDark, left, top, rawPaint)
                } else {
                    val osmTile = fetchTile(zoom, wrappedX, ty) ?: continue
                    canvas.drawBitmap(osmTile, left, top, fallbackDarkPaint)
                }
            }
        }
        canvas.restore()
        // Light dark wash so the white turn arrow & teal route line pop cleanly on AMOLED.
        canvas.drawColor(Color.argb(45, 9, 12, 18))

        val geom = route?.geometry?.takeIf { it.size >= 2 }
        if (geom != null) {
            val path = Path()
            var started = false
            val rad = -headingDegrees * PI / 180.0
            val cosR = cos(rad)
            val sinR = sin(rad)
            val screen = ArrayList<PointF>(geom.size)
            for (pt in geom) {
                val dx = (pt.longitude + 180.0) / 360.0 * scale - centerPxX
                val dy = mercatorY(pt.latitude) * scale - centerPxY
                val rx = dx * cosR - dy * sinR
                val ry = dx * sinR + dy * cosR
                val px = (anchorX + rx).toFloat()
                val py = (anchorY + ry).toFloat()
                screen.add(PointF(px, py))
                if (!started) {
                    path.moveTo(px, py)
                    started = true
                } else {
                    path.lineTo(px, py)
                }
            }
            if (started) {
                canvas.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE; color = Color.argb(120, 15, 118, 110); strokeWidth = 14f
                    strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND
                })
                canvas.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE; color = Color.rgb(20, 184, 166); strokeWidth = 8f
                    strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND
                })
                canvas.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE; color = Color.argb(225, 204, 251, 241); strokeWidth = 3f
                    strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND
                })
                drawTurnArrows(canvas, screen, PointF(anchorX, anchorY))
            }
        }

        // Top & bottom subtle vignette so the white turn arrow stays crisp.
        val vigPaint = Paint()
        for (y in 0 until 54) {
            val a = (165 * (1f - y / 54f)).toInt()
            vigPaint.color = Color.argb(a, 9, 9, 11)
            canvas.drawLine(0f, y.toFloat(), drawW.toFloat(), y.toFloat(), vigPaint)
        }
        for (y in (drawH - 60) until drawH) {
            val a = (180 * ((y - (drawH - 60)) / 60f)).toInt()
            vigPaint.color = Color.argb(a, 9, 9, 11)
            canvas.drawLine(0f, y.toFloat(), drawW.toFloat(), y.toFloat(), vigPaint)
        }

        drawRider(canvas, anchorX, anchorY)

        val finalBmp = if (landscape) {
            val m = android.graphics.Matrix().apply { postRotate(90f) }
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, m, true).also {
                bitmap.recycle()
            }
        } else {
            bitmap
        }

        val out = ByteArrayOutputStream()
        var quality = jpegQuality.coerceIn(28, 80)
        finalBmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
        while (out.size() > BandConstants.MAP_MAX_BYTES && quality > 5) {
            quality -= 5
            out.reset()
            finalBmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
        }
        return RenderedFrame(bitmap = finalBmp, jpegBytes = out.toByteArray())
    }

    /** White arrows that follow the route through the next two turns ahead of the rider. */
    internal fun drawTurnArrows(canvas: Canvas, points: List<PointF>, rider: PointF) {
        val lengths = FloatArray(points.size)
        for (i in 1 until points.size) {
            lengths[i] = lengths[i - 1] + hypot(points[i].x - points[i - 1].x, points[i].y - points[i - 1].y)
        }
        fun pointAt(s: Float): PointF {
            val i = lengths.indexOfFirst { it >= s }
            if (i <= 0) return if (s <= 0f) points.first() else points.last()
            val span = lengths[i] - lengths[i - 1]
            val t = if (span > 0f) (s - lengths[i - 1]) / span else 0f
            val a = points[i - 1]
            val b = points[i]
            return PointF(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t)
        }
        val riderAt = points.indices.minByOrNull { hypot(points[it].x - rider.x, points[it].y - rider.y) } ?: 0

        var drawnUpTo = lengths[riderAt]
        var drawn = 0
        for (i in 1 until points.size - 1) {
            val s = lengths[i]
            if (drawn >= 2) break
            if (s <= drawnUpTo) continue
            val before = pointAt(s - 14f)
            val corner = points[i]
            val after = pointAt(s + 14f)
            val turn = atan2(after.y - corner.y, after.x - corner.x) -
                atan2(corner.y - before.y, corner.x - before.x)
            if (abs(atan2(sin(turn), cos(turn))) <= PI / 5) continue

            val start = s - 26f
            val end = s + 22f
            val shaft = mutableListOf(pointAt(start))
            points.indices.filter { lengths[it] > start && lengths[it] < end }.forEach { shaft.add(points[it]) }
            shaft.add(pointAt(end))
            val tip = shaft.last()
            val neck = pointAt(end - 6f)
            val angle = atan2(tip.y - neck.y, tip.x - neck.x)

            val line = Path().apply {
                moveTo(shaft[0].x, shaft[0].y)
                shaft.drop(1).forEach { lineTo(it.x, it.y) }
            }
            val head = Path().apply {
                moveTo(tip.x + 10f * cos(angle), tip.y + 10f * sin(angle))
                for (side in listOf(0.62f, -0.62f)) {
                    val a = angle + side * PI.toFloat()
                    lineTo(tip.x + 9f * cos(a), tip.y + 9f * sin(a))
                }
                close()
            }
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                strokeJoin = Paint.Join.ROUND
                strokeCap = Paint.Cap.ROUND
            }
            // Dark outline first, then white on top, so the arrow reads against the teal route.
            paint.color = Color.rgb(4, 47, 46)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 8f
            canvas.drawPath(line, paint)
            paint.style = Paint.Style.FILL_AND_STROKE
            paint.strokeWidth = 3f
            canvas.drawPath(head, paint)
            paint.color = Color.WHITE
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 4f
            canvas.drawPath(line, paint)
            paint.style = Paint.Style.FILL
            canvas.drawPath(head, paint)

            drawnUpTo = end + 8f
            drawn++
        }
    }

    /** Rider marker pointing to the top of the canvas. */
    internal fun drawRider(canvas: Canvas, x: Float, y: Float) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        canvas.drawCircle(x, y, 12f, paint)
        paint.color = Color.rgb(15, 118, 110)
        canvas.drawPath(Path().apply {
            moveTo(x, y - 8f)
            lineTo(x + 7f, y + 7f)
            lineTo(x, y + 3f)
            lineTo(x - 7f, y + 7f)
            close()
        }, paint)
    }

    private fun fetchGoogleDarkTile(z: Int, x: Int, y: Int): Bitmap? =
        cachedTile("gdark_$z/$x/$y", GoogleTileSources.bandDarkTileUrl(z, x, y), timeoutMs = 4_000)

    /** OpenStreetMap first, then ArcGIS World_Street_Map (note the {z}/{y}/{x} order). */
    private fun fetchTile(z: Int, x: Int, y: Int): Bitmap? {
        val key = "$z/$x/$y"
        return cachedTile(key, "https://tile.openstreetmap.org/$z/$x/$y.png", timeoutMs = 5_000)
            ?: cachedTile(
                key,
                "https://server.arcgisonline.com/ArcGIS/rest/services/World_Street_Map/MapServer/tile/$z/$y/$x",
                timeoutMs = 5_000
            )
    }

    /** Serves from cache even when offline; only a cache miss touches the network. */
    private fun cachedTile(key: String, url: String, timeoutMs: Int): Bitmap? {
        tileCache[key]?.let { return it }
        if (!isOnline()) return null
        val target = URL(url)
        if (!breaker.allows(target.host)) return null
        val bmp = try {
            val conn = (target.openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                setRequestProperty("User-Agent", "Mozilla/5.0 Navil/0.9.30")
            }
            try {
                val ok = conn.responseCode == 200
                val decoded = if (ok) BitmapFactory.decodeStream(conn.inputStream) else null
                breaker.recordSuccess(target.host)
                decoded
            } finally {
                conn.disconnect()
            }
        } catch (e: IOException) {
            breaker.recordFailure(target.host)
            null
        }
        if (bmp != null) {
            if (tileCache.size > 48) tileCache.clear()
            tileCache[key] = bmp
        }
        return bmp
    }

    private fun mercatorY(latDeg: Double): Double {
        val latRad = latDeg.coerceIn(-85.0511, 85.0511) * PI / 180.0
        return (1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0
    }
}
