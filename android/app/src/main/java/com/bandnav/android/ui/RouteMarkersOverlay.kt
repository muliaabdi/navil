package com.bandnav.android.ui

import android.graphics.Canvas
import android.graphics.Point
import android.graphics.PointF
import com.bandnav.android.model.GeoCoord
import com.bandnav.android.service.MapFrameRenderer
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.Projection
import org.osmdroid.views.overlay.Overlay

/** Turn arrows and the rider marker on the phone map, drawn like the band frame. */
class RouteMarkersOverlay(
    private val route: List<GeoCoord>,
    private val rider: GeoCoord?,
    private val headingDegrees: Float,
    private val scale: Float
) : Overlay() {
    override fun draw(canvas: Canvas, projection: Projection) {
        val riderAt = rider?.let { projection.toScreen(it) } ?: return
        canvas.save()
        canvas.scale(scale, scale)
        if (route.size > 1) {
            MapFrameRenderer.drawTurnArrows(canvas, route.map { projection.toScreen(it) }, riderAt)
        }
        // The phone map is north-up, unlike the heading-up band frame.
        canvas.rotate(headingDegrees, riderAt.x, riderAt.y)
        MapFrameRenderer.drawRider(canvas, riderAt.x, riderAt.y)
        canvas.restore()
    }

    private fun Projection.toScreen(coord: GeoCoord): PointF {
        val pixel = toPixels(GeoPoint(coord.latitude, coord.longitude), Point())
        return PointF(pixel.x / scale, pixel.y / scale)
    }
}
