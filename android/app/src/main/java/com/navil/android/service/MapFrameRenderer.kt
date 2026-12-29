package com.navil.android.service

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import com.navil.android.BandConstants
import com.navil.android.model.GeoCoord
import com.navil.android.model.RouteData
import java.io.ByteArrayOutputStream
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
    private val lastQualityByConfig = ConcurrentHashMap<Pair<Boolean, Int>, Int>()

    /** Set by the application; false skips network tile downloads and renders from disk cache or plain canvas. */
    @Volatile
    var isOnline: () -> Boolean = { true }

    /**
     * Renders a zoomed-in dark-mode segment map behind the turn arrow:
     * - Portrait: 192x266 (matches band-app middle map slot, heading-up, rider anchor below center).
     * - Landscape: 192x208 (drawn horizontal 208x192, rotated 90deg CW for band hardware).
     */
    fun renderDarkSegmentMap(
        center: GeoCoord,
        headingDegrees: Float,
        route: RouteData?,
        landscape: Boolean = false,
        jpegQuality: Int = 52,
        zoom: Int = BandConstants.BAND_MAP_ZOOM_DEFAULT,
        onTileNeeded: (z: Int, x: Int, y: Int) -> Unit = { _, _, _ -> }
    ): RenderedFrame {
        val drawW = if (landscape) 208 else BAND_WIDTH
        val drawH = if (landscape) BAND_WIDTH else 266
        val anchorX = drawW * 0.5f
        // Place the rider below the vertical midpoint so more upcoming road stays visible.
        val anchorY = if (landscape) 132f else 182f
        val safeZoom = zoom.coerceIn(BandConstants.BAND_MAP_ZOOM_MIN, BandConstants.BAND_MAP_ZOOM_MAX)

        val bitmap = Bitmap.createBitmap(drawW, drawH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(24, 34, 48))

        val n = 1 shl safeZoom
        val scale = 256.0 * n
        val centerPxX = (center.longitude + 180.0) / 360.0 * scale
        val centerPxY = mercatorY(center.latitude) * scale
        val centerTileX = floor(centerPxX / 256.0).toInt()
        val centerTileY = floor(centerPxY / 256.0).toInt()

        canvas.save()
        canvas.translate(anchorX, anchorY)
        canvas.rotate(-headingDegrees)
        val darkTilePaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = TileRepository.createDarkColorFilter()
        }
        val allowNet = isOnline()
        for (dx in -1..1) {
            for (dy in -1..1) {
                val tx = centerTileX + dx
                val ty = centerTileY + dy
                if (ty < 0 || ty >= n) continue
                val wrappedX = ((tx % n) + n) % n
                if (allowNet && TileRepository.needsFetch(safeZoom, wrappedX, ty)) onTileNeeded(safeZoom, wrappedX, ty)
                // Cache only: a download here would delay the frame by seconds on a weak signal.
                val tile = TileRepository.getOrFetchTileBitmap(
                    z = safeZoom,
                    x = wrappedX,
                    y = ty,
                    allowNetwork = false
                ) ?: continue
                val left = (tx * 256.0 - centerPxX).toFloat()
                val top = (ty * 256.0 - centerPxY).toFloat()
                canvas.drawBitmap(tile, left, top, darkTilePaint)
            }
        }
        canvas.restore()
        // Dim tile labels slightly so the white turn arrow and teal route line stay legible on AMOLED.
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
                    style = Paint.Style.STROKE; color = Color.argb(120, 22, 104, 243); strokeWidth = 14f
                    strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND
                })
                canvas.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE; color = Color.rgb(59, 130, 246); strokeWidth = 8f
                    strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND
                })
                canvas.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE; color = Color.argb(225, 191, 219, 254); strokeWidth = 3f
                    strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND
                })
                drawTurnArrows(canvas, screen, PointF(anchorX, anchorY))
            }
        }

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
            val m = Matrix().apply { postRotate(90f) }
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, m, true).also {
                bitmap.recycle()
            }
        } else {
            bitmap
        }

        val out = ByteArrayOutputStream()
        val configKey = landscape to safeZoom
        val requestedQuality = jpegQuality.coerceIn(28, 80)
        var quality = lastQualityByConfig[configKey]?.coerceAtMost(requestedQuality) ?: requestedQuality
        finalBmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
        while (out.size() > BandConstants.MAP_MAX_BYTES && quality > 5) {
            quality -= 5
            out.reset()
            finalBmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
        }
        lastQualityByConfig[configKey] = quality.coerceIn(5, requestedQuality)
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
            // Dark outline first, then white on top, so the arrow reads against the blue route.
            paint.color = Color.rgb(15, 23, 42)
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
        paint.color = Color.rgb(22, 104, 243)
        canvas.drawPath(Path().apply {
            moveTo(x, y - 8f)
            lineTo(x + 7f, y + 7f)
            lineTo(x, y + 3f)
            lineTo(x - 7f, y + 7f)
            close()
        }, paint)
    }

    private fun mercatorY(latDeg: Double): Double {
        val latRad = latDeg.coerceIn(-85.0511, 85.0511) * PI / 180.0
        return (1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0
    }
}
