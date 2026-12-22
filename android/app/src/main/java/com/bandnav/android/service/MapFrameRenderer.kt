package com.bandnav.android.service

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.bandnav.android.model.GeoCoord
import com.bandnav.android.model.NavStep
import com.bandnav.android.model.RouteData
import com.bandnav.android.model.TurnManeuver
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tan

data class RenderedFrame(
    val bitmap: Bitmap,
    val jpegBytes: ByteArray
)

/**
 * Pure offscreen 192x490 renderer matching the Xiaomi Mi Band 9 HUD layout:
 * top clock, left blue speed badge, heading-up route polyline, white/blue puck,
 * and bottom dark turn card (arrow + distance + street name).
 */
object MapFrameRenderer {
    const val BAND_WIDTH = 192
    const val BAND_HEIGHT = 490
    private const val TILE_ZOOM = 17.0
    private const val USER_ANCHOR_X = BAND_WIDTH * 0.5f
    private const val USER_ANCHOR_Y = BAND_HEIGHT * 0.64f
    private val tileCache = ConcurrentHashMap<String, Bitmap>()

    /**
     * Renders a zoomed-in dark-mode segment map behind the large turn arrow:
     * - Portrait: 192x345 (heading-up, anchor slightly below arrow center).
     * - Landscape: 192x224 (drawn horizontal 224x192, rotated -90deg CW for band hardware).
     * Uses Carto Dark Matter tiles (fallback ArcGIS World_Dark_Gray_Base), glowing teal route,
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
        val anchorY = if (landscape) drawH * 0.62f else 220f
        val zoom = 17

        val bitmap = Bitmap.createBitmap(drawW, drawH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(13, 17, 23))

        val n = 1 shl zoom
        val scale = 256.0 * n
        val centerPxX = (center.longitude + 180.0) / 360.0 * scale
        val centerPxY = mercatorY(center.latitude) * scale
        val centerTileX = floor(centerPxX / 256.0).toInt()
        val centerTileY = floor(centerPxY / 256.0).toInt()

        canvas.save()
        canvas.translate(anchorX, anchorY)
        canvas.rotate(-headingDegrees)
        val darkMatrix = android.graphics.ColorMatrix(floatArrayOf(
            -0.68f,  0.0f,  0.0f, 0f, 200f,
             0.0f,  -0.68f, 0.0f, 0f, 205f,
             0.0f,   0.0f, -0.62f, 0f, 208f,
             0.0f,   0.0f,  0.0f, 1f,   0f
        ))
        val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = android.graphics.ColorMatrixColorFilter(darkMatrix)
        }
        for (dx in -1..1) {
            for (dy in -1..1) {
                val tx = centerTileX + dx
                val ty = centerTileY + dy
                if (ty < 0 || ty >= n) continue
                val wrappedX = ((tx % n) + n) % n
                val tile = fetchTile(zoom, wrappedX, ty) ?: continue
                val left = (tx * 256.0 - centerPxX).toFloat()
                val top = (ty * 256.0 - centerPxY).toFloat()
                canvas.drawBitmap(tile, left, top, tilePaint)
            }
        }
        canvas.restore()
        // Subtle cool-dark slate wash to unify roads/blocks with the #09090B AMOLED UI.
        canvas.drawColor(Color.argb(95, 10, 14, 20))

        val geom = route?.geometry?.takeIf { it.size >= 2 }
        if (geom != null) {
            val path = Path()
            var started = false
            val rad = -headingDegrees * PI / 180.0
            val cosR = cos(rad)
            val sinR = sin(rad)
            for (pt in geom) {
                val dx = (pt.longitude + 180.0) / 360.0 * scale - centerPxX
                val dy = mercatorY(pt.latitude) * scale - centerPxY
                val rx = dx * cosR - dy * sinR
                val ry = dx * sinR + dy * cosR
                val px = (anchorX + rx).toFloat()
                val py = (anchorY + ry).toFloat()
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

        val finalBmp = if (landscape) {
            val m = android.graphics.Matrix().apply { postRotate(90f) }
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, m, true).also {
                bitmap.recycle()
            }
        } else {
            bitmap
        }

        val out = ByteArrayOutputStream()
        finalBmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(28, 80), out)
        return RenderedFrame(bitmap = finalBmp, jpegBytes = out.toByteArray())
    }

    /**
     * Renders a pure heading-up background map image (OSM tiles + blue-white route polyline)
     * without HUD text overlays — used by `navil-v0.7.0.rpk` (`internal://files/nav.jpg`).
     */
    fun renderMapBackgroundOnly(
        center: GeoCoord,
        headingDegrees: Float,
        route: RouteData?,
        jpegQuality: Int = 48
    ): RenderedFrame {
        val bitmap = Bitmap.createBitmap(BAND_WIDTH, BAND_HEIGHT, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(20, 38, 30))

        drawOsmTilesRotated(canvas, center, headingDegrees)

        // Subtle dark tint so white-bordered route & white HUD stay crisp on AMOLED
        canvas.drawColor(Color.argb(45, 10, 22, 18))

        val routeGeom = route?.geometry?.takeIf { it.size >= 2 }
        if (routeGeom != null) {
            drawRoute(canvas, center, headingDegrees, routeGeom)
        } else {
            // Clean default turn preview when no route is active
            val p = Path().apply {
                moveTo(96f, 330f)
                lineTo(96f, 190f)
                lineTo(185f, 190f)
            }
            canvas.drawPath(p, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE; color = Color.WHITE; strokeWidth = 14f
                strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND
            })
            canvas.drawPath(p, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE; color = Color.rgb(20, 92, 245); strokeWidth = 9f
                strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND
            })
        }

        // Fixed upward-pointing user puck at (96, 314) — always points UP in heading-up mode.
        drawUserMarker(canvas, USER_ANCHOR_X, USER_ANCHOR_Y)

        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(25, 85), out)
        return RenderedFrame(bitmap = bitmap, jpegBytes = out.toByteArray())
    }

    private fun drawOsmTilesRotated(canvas: Canvas, center: GeoCoord, headingDegrees: Float) {
        val zoom = TILE_ZOOM.toInt()
        val n = 1 shl zoom
        val scale = 256.0 * n
        val centerPxX = (center.longitude + 180.0) / 360.0 * scale
        val centerPxY = mercatorY(center.latitude) * scale
        val centerTileX = floor(centerPxX / 256.0).toInt()
        val centerTileY = floor(centerPxY / 256.0).toInt()

        canvas.save()
        canvas.translate(USER_ANCHOR_X, USER_ANCHOR_Y)
        canvas.rotate(-headingDegrees)

        val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG)
        for (dx in -1..1) {
            for (dy in -2..1) {
                val tx = centerTileX + dx
                val ty = centerTileY + dy
                if (ty < 0 || ty >= n) continue
                val wrappedX = ((tx % n) + n) % n
                val tile = fetchTile(zoom, wrappedX, ty) ?: continue
                val left = (tx * 256.0 - centerPxX).toFloat()
                val top = (ty * 256.0 - centerPxY).toFloat()
                canvas.drawBitmap(tile, left, top, tilePaint)
            }
        }
        canvas.restore()
    }

    private fun fetchTile(z: Int, x: Int, y: Int): Bitmap? {
        val key = "$z/$x/$y"
        tileCache[key]?.let { return it }
        // Free, zero-API-key tile providers (verified HTTP 200):
        // Primary: OpenStreetMap (green parks, detailed roads & labels matching reference photo).
        // Fallback: ArcGIS World_Dark_Gray_Base (note {z}/{y}/{x} order).
        val urls = listOf(
            "https://tile.openstreetmap.org/$z/$x/$y.png",
            "https://server.arcgisonline.com/ArcGIS/rest/services/World_Street_Map/MapServer/tile/$z/$y/$x"
        )
        for (urlStr in urls) {
            val bmp = runCatching {
                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5_000
                    readTimeout = 5_000
                    setRequestProperty("User-Agent", "Mozilla/5.0 Navil/0.7.1")
                }
                try {
                    if (conn.responseCode != 200) return@runCatching null
                    BitmapFactory.decodeStream(conn.inputStream)
                } finally {
                    conn.disconnect()
                }
            }.getOrNull()
            if (bmp != null) {
                if (tileCache.size > 48) tileCache.clear()
                tileCache[key] = bmp
                return bmp
            }
        }
        return null
    }

    fun render(
        center: GeoCoord,
        headingDegrees: Float,
        speedKmh: Int,
        route: RouteData?,
        step: NavStep?,
        jpegQuality: Int = 40
    ): RenderedFrame {
        val bitmap = Bitmap.createBitmap(BAND_WIDTH, BAND_HEIGHT, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        // 1. Dark map-like backdrop
        canvas.drawColor(Color.rgb(18, 34, 28))
        drawSubtleGrid(canvas)

        // 2. Route polyline (white outline + blue core)
        route?.let { drawRoute(canvas, center, headingDegrees, it.geometry) }

        // 3. Top clock bar
        drawClock(canvas)

        // 4. Speed badge
        drawSpeedBadge(canvas, speedKmh)

        // 5. Heading marker puck
        drawUserMarker(canvas, USER_ANCHOR_X, USER_ANCHOR_Y)

        // 6. Bottom turn card
        drawBottomCard(canvas, step)

        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(20, 95), out)
        return RenderedFrame(bitmap = bitmap, jpegBytes = out.toByteArray())
    }

    private fun drawSubtleGrid(canvas: Canvas) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(35, 180, 210, 195)
            strokeWidth = 2f
        }
        var x = 0f
        while (x <= BAND_WIDTH) {
            canvas.drawLine(x, 0f, x, BAND_HEIGHT.toFloat(), paint)
            x += 32f
        }
        var y = 0f
        while (y <= BAND_HEIGHT) {
            canvas.drawLine(0f, y, BAND_WIDTH.toFloat(), y, paint)
            y += 32f
        }
    }

    private fun drawRoute(
        canvas: Canvas,
        center: GeoCoord,
        headingDegrees: Float,
        geometry: List<GeoCoord>
    ) {
        if (geometry.size < 2) return
        val path = Path()
        geometry.forEachIndexed { idx, coord ->
            val (px, py) = projectToBand(coord, center, headingDegrees)
            if (idx == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }

        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.WHITE
            strokeWidth = 14f
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }
        val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.rgb(20, 92, 245)
            strokeWidth = 9f
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }
        canvas.drawPath(path, borderPaint)
        canvas.drawPath(path, corePaint)
    }

    /**
     * Projects any polyline into heading-up screen coordinates (192x490) centered at the
     * upward-pointing user puck (96, 314). Reused for both route and surrounding OSM roads.
     */
    fun projectPolyline(
        center: GeoCoord,
        headingDegrees: Float,
        geometry: List<GeoCoord>,
        maxPoints: Int = 12
    ): List<Pair<Int, Int>> {
        if (geometry.size < 2) return emptyList()
        val visible = geometry.map { projectToBand(it, center, headingDegrees) }
            .filter { (x, y) -> x in -80f..272f && y in -80f..570f }
            .map { (x, y) -> x.toInt() to y.toInt() }
        if (visible.size <= maxPoints) return visible
        val step = (visible.size - 1).toDouble() / (maxPoints - 1)
        return List(maxPoints) { idx -> visible[(idx * step).toInt().coerceIn(0, visible.lastIndex)] }
    }

    /**
     * Projects the active route polyline into compact integer screen coordinates (192x490)
     * for lightweight vector rendering on Mi Band 9 (heading-up: arrow always points UP).
     */
    fun projectRoutePoints(
        center: GeoCoord,
        headingDegrees: Float,
        route: RouteData?,
        maxPoints: Int = 14
    ): List<Pair<Int, Int>> {
        val geom = route?.geometry
        if (geom.isNullOrEmpty() || geom.size < 2) {
            return listOf(96 to 330, 96 to 190, 185 to 190)
        }
        return projectPolyline(center, headingDegrees, geom, maxPoints)
            .ifEmpty { listOf(96 to 330, 96 to 190, 185 to 190) }
    }

    private fun projectToBand(
        point: GeoCoord,
        center: GeoCoord,
        headingDegrees: Float
    ): Pair<Float, Float> {
        val scale = 256.0 * 2.0.pow(TILE_ZOOM)
        val cx = (center.longitude + 180.0) / 360.0 * scale
        val cy = mercatorY(center.latitude) * scale
        val dx = (point.longitude + 180.0) / 360.0 * scale - cx
        val dy = mercatorY(point.latitude) * scale - cy

        val rad = (-headingDegrees * PI / 180.0)
        val rx = dx * cos(rad) - dy * sin(rad)
        val ry = dx * sin(rad) + dy * cos(rad)
        return Pair((USER_ANCHOR_X + rx).toFloat(), (USER_ANCHOR_Y + ry).toFloat())
    }

    private fun mercatorY(latDeg: Double): Double {
        val latRad = latDeg.coerceIn(-85.0511, 85.0511) * PI / 180.0
        return (1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0
    }

    private fun drawClock(canvas: Canvas) {
        val barPaint = Paint().apply { color = Color.argb(95, 0, 0, 0) }
        canvas.drawRect(0f, 0f, BAND_WIDTH.toFloat(), 48f, barPaint)

        val timeText = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 22f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText(timeText, BAND_WIDTH / 2f, 32f, textPaint)
    }

    private fun drawSpeedBadge(canvas: Canvas, speedKmh: Int) {
        val rect = RectF(10f, 126f, 58f, 174f)
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(242, 26, 84, 235)
        }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.5f
            color = Color.argb(200, 255, 255, 255)
        }
        canvas.drawOval(rect, fillPaint)
        canvas.drawOval(rect, strokePaint)

        val numPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 18f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val unitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(230, 255, 255, 255)
            textSize = 8f
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText(speedKmh.toString(), rect.centerX(), rect.top + 24f, numPaint)
        canvas.drawText("km/h", rect.centerX(), rect.top + 37f, unitPaint)
    }

    private fun drawUserMarker(canvas: Canvas, cx: Float, cy: Float) {
        val white = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        canvas.drawCircle(cx, cy, 18f, white)

        val arrow = Path().apply {
            moveTo(cx, cy - 10f)
            lineTo(cx + 8f, cy + 8f)
            lineTo(cx, cy + 4f)
            lineTo(cx - 8f, cy + 8f)
            close()
        }
        val blue = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(20, 92, 245) }
        canvas.drawPath(arrow, blue)
    }

    private fun drawBottomCard(canvas: Canvas, step: NavStep?) {
        val card = RectF(6f, BAND_HEIGHT - 122f, BAND_WIDTH - 6f, BAND_HEIGHT - 10f)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(205, 0, 0, 0) }
        canvas.drawRoundRect(card, 24f, 24f, bg)

        val maneuver = step?.maneuver ?: TurnManeuver.STRAIGHT
        val distance = step?.formattedDistance() ?: "-- m"
        val street = step?.streetName ?: "Pilih tujuan"

        drawManeuverArrow(canvas, maneuver, card.left + 32f, card.top + 31f)

        val distPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 26f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        canvas.drawText(distance, card.left + 58f, card.top + 41f, distPaint)

        val streetPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(242, 255, 255, 255)
            textSize = 13f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val layoutWidth = (card.width() - 24f).toInt()
        val staticLayout = StaticLayout.Builder
            .obtain(street, 0, street.length, streetPaint, layoutWidth)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setMaxLines(2)
            .build()
        canvas.save()
        canvas.translate(card.left + 12f, card.top + 58f)
        staticLayout.draw(canvas)
        canvas.restore()
    }

    private fun drawManeuverArrow(canvas: Canvas, maneuver: TurnManeuver, cx: Float, cy: Float) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 4f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val p = Path()
        when (maneuver) {
            TurnManeuver.TURN_RIGHT, TurnManeuver.SLIGHT_RIGHT -> {
                p.moveTo(cx - 8f, cy + 12f)
                p.lineTo(cx - 8f, cy - 2f)
                p.lineTo(cx + 10f, cy - 2f)
                p.moveTo(cx + 4f, cy - 9f)
                p.lineTo(cx + 11f, cy - 2f)
                p.lineTo(cx + 4f, cy + 5f)
            }
            TurnManeuver.TURN_LEFT, TurnManeuver.SLIGHT_LEFT -> {
                p.moveTo(cx + 8f, cy + 12f)
                p.lineTo(cx + 8f, cy - 2f)
                p.lineTo(cx - 10f, cy - 2f)
                p.moveTo(cx - 4f, cy - 9f)
                p.lineTo(cx - 11f, cy - 2f)
                p.lineTo(cx - 4f, cy + 5f)
            }
            TurnManeuver.U_TURN -> {
                p.moveTo(cx + 7f, cy + 12f)
                p.lineTo(cx + 7f, cy - 5f)
                p.lineTo(cx - 7f, cy - 5f)
                p.lineTo(cx - 7f, cy + 9f)
                p.moveTo(cx - 13f, cy + 3f)
                p.lineTo(cx - 7f, cy + 10f)
                p.lineTo(cx - 1f, cy + 3f)
            }
            else -> {
                p.moveTo(cx, cy + 12f)
                p.lineTo(cx, cy - 10f)
                p.moveTo(cx - 7f, cy - 3f)
                p.lineTo(cx, cy - 11f)
                p.lineTo(cx + 7f, cy - 3f)
            }
        }
        canvas.drawPath(p, paint)
    }
}
