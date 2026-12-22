import Foundation
import MapKit
import UIKit

/// Renders a 192x490 navigation frame matching the Xiaomi Mi Band 9 display:
/// - Top clock
/// - Blue speed bubble (km/h)
/// - Dark map with blue route polyline and white border
/// - White circle with blue heading arrow
/// - Bottom dark overlay card with turn icon, distance, and street name
@MainActor
enum MapFrameRenderer {
    static let bandSize = CGSize(width: 192, height: 490)

    static func renderFrame(
        center: CLLocationCoordinate2D,
        headingDegrees: CLLocationDirection,
        speedKmh: Int,
        route: MKRoute?,
        step: NavStepInfo?
    ) async -> UIImage {
        let baseMap = await captureSnapshot(center: center, headingDegrees: headingDegrees)

        let format = UIGraphicsImageRendererFormat()
        format.scale = 1.0
        format.opaque = true
        let renderer = UIGraphicsImageRenderer(size: bandSize, format: format)

        return renderer.image { ctx in
            let cg = ctx.cgContext
            let rect = CGRect(origin: .zero, size: bandSize)

            // 1. Background map snapshot
            if let snapshot = baseMap {
                snapshot.image.draw(in: rect)
                drawRouteOverlay(cg: cg, snapshot: snapshot, route: route)
            } else {
                UIColor(red: 0.08, green: 0.14, blue: 0.12, alpha: 1.0).setFill()
                cg.fill(rect)
            }

            // 2. Top subtle gradient + clock
            drawClock(in: cg)

            // 3. Speed badge (left side)
            drawSpeedBadge(cg: cg, speedKmh: speedKmh)

            // 4. Navigation heading marker (centered below middle, like the reference photo)
            drawUserMarker(cg: cg, at: CGPoint(x: bandSize.width * 0.5, y: bandSize.height * 0.64))

            // 5. Bottom turn card
            drawBottomCard(cg: cg, step: step)
        }
    }

    /// Renders a zoomed-in dark-mode segment map behind the large turn arrow (portrait 192x345 / landscape 192x224).
    static func renderDarkSegmentMap(
        center: CLLocationCoordinate2D,
        headingDegrees: CLLocationDirection,
        route: MKRoute?,
        landscape: Bool = false,
        jpegQuality: CGFloat = 0.36
    ) async -> Data? {
        let drawSize = landscape ? CGSize(width: 224, height: 192) : CGSize(width: 192, height: 345)
        let options = MKMapSnapshotter.Options()
        options.size = drawSize
        options.scale = 1.0
        options.mapType = .mutedStandard
        options.showsBuildings = false
        options.traitCollection = UITraitCollection(userInterfaceStyle: .dark)
        options.camera = MKMapCamera(
            lookingAtCenter: center,
            fromDistance: 360,
            pitch: 0,
            heading: headingDegrees
        )

        let snapshot: MKMapSnapshotter.Snapshot? = await withCheckedContinuation { cont in
            MKMapSnapshotter(options: options).start { snap, _ in
                cont.resume(returning: snap)
            }
        }

        let format = UIGraphicsImageRendererFormat()
        format.scale = 1.0
        format.opaque = true
        let baseImg = UIGraphicsImageRenderer(size: drawSize, format: format).image { ctx in
            let cg = ctx.cgContext
            let rect = CGRect(origin: .zero, size: drawSize)
            if let snapshot {
                snapshot.image.draw(in: rect)
                if let poly = route?.polyline, poly.pointCount >= 2 {
                    let pts = poly.points()
                    let path = UIBezierPath()
                    for i in 0..<poly.pointCount {
                        let p = snapshot.point(for: pts[i].coordinate)
                        if i == 0 { path.move(to: p) } else { path.addLine(to: p) }
                    }
                    path.lineJoinStyle = .round
                    path.lineCapStyle = .round
                    cg.setStrokeColor(UIColor(red: 15/255, green: 118/255, blue: 110/255, alpha: 0.47).cgColor)
                    cg.setLineWidth(14)
                    cg.addPath(path.cgPath); cg.strokePath()
                    cg.setStrokeColor(UIColor(red: 20/255, green: 184/255, blue: 166/255, alpha: 1.0).cgColor)
                    cg.setLineWidth(8)
                    cg.addPath(path.cgPath); cg.strokePath()
                    cg.setStrokeColor(UIColor(red: 204/255, green: 251/255, blue: 241/255, alpha: 0.88).cgColor)
                    cg.setLineWidth(3)
                    cg.addPath(path.cgPath); cg.strokePath()
                }
            } else {
                UIColor(red: 13/255, green: 17/255, blue: 23/255, alpha: 1.0).setFill()
                cg.fill(rect)
            }
            // Subtle dark vignettes for high turn-arrow contrast
            let colors = [UIColor(red: 9/255, green: 9/255, blue: 11/255, alpha: 0.65).cgColor, UIColor.clear.cgColor] as CFArray
            if let grad = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(), colors: colors, locations: [0, 1]) {
                cg.drawLinearGradient(grad, start: .zero, end: CGPoint(x: 0, y: 54), options: [])
                cg.drawLinearGradient(grad, start: CGPoint(x: 0, y: drawSize.height), end: CGPoint(x: 0, y: drawSize.height - 60), options: [])
            }
        }

        let finalImg: UIImage
        if landscape {
            let outSize = CGSize(width: drawSize.height, height: drawSize.width)
            finalImg = UIGraphicsImageRenderer(size: outSize, format: format).image { ctx in
                let cg = ctx.cgContext
                cg.translateBy(x: outSize.width / 2, y: outSize.height / 2)
                cg.rotate(by: .pi / 2)
                baseImg.draw(at: CGPoint(x: -drawSize.width / 2, y: -drawSize.height / 2))
            }
        } else {
            finalImg = baseImg
        }
        return finalImg.jpegData(compressionQuality: jpegQuality)
    }

    /// Projects active route polyline into compact integer screen coordinates (192x490)
    /// for native Vela div rendering on Mi Band 9 (single ~250B packet).
    static func projectRoutePoints(
        center: CLLocationCoordinate2D,
        headingDegrees: CLLocationDirection,
        route: MKRoute?,
        maxPoints: Int = 14
    ) -> [[Int]] {
        guard let polyline = route?.polyline, polyline.pointCount >= 2 else {
            return [[96, 330], [96, 190], [185, 190]]
        }
        let scale = 256.0 * pow(2.0, 17.0)
        func mercatorY(_ latDeg: Double) -> Double {
            let latRad = max(-85.0511, min(85.0511, latDeg)) * .pi / 180.0
            return (1.0 - log(tan(latRad) + 1.0 / cos(latRad)) / .pi) / 2.0
        }
        let cx = (center.longitude + 180.0) / 360.0 * scale
        let cy = mercatorY(center.latitude) * scale
        let rad = -headingDegrees * .pi / 180.0

        let raw = polyline.points()
        var visible: [[Int]] = []
        for i in 0..<polyline.pointCount {
            let c = raw[i].coordinate
            let dx = (c.longitude + 180.0) / 360.0 * scale - cx
            let dy = mercatorY(c.latitude) * scale - cy
            let rx = dx * cos(rad) - dy * sin(rad)
            let ry = dx * sin(rad) + dy * cos(rad)
            let px = Int(bandSize.width * 0.5 + rx)
            let py = Int(bandSize.height * 0.64 + ry)
            if (-120...312).contains(px) && (-120...610).contains(py) {
                visible.append([px, py])
            }
        }
        guard !visible.isEmpty else {
            return [[96, 330], [96, 190], [185, 190]]
        }
        if visible.count <= maxPoints { return visible }
        let step = Double(visible.count - 1) / Double(maxPoints - 1)
        return (0..<maxPoints).map { idx in
            visible[min(Int(Double(idx) * step), visible.count - 1)]
        }
    }

    private static func captureSnapshot(
        center: CLLocationCoordinate2D,
        headingDegrees: CLLocationDirection
    ) async -> MKMapSnapshotter.Snapshot? {
        let options = MKMapSnapshotter.Options()
        options.size = bandSize
        options.scale = 1.0
        options.mapType = .mutedStandard
        options.showsBuildings = false

        let camera = MKMapCamera(
            lookingAtCenter: center,
            fromDistance: 420,
            pitch: 0,
            heading: headingDegrees
        )
        options.camera = camera

        return await withCheckedContinuation { continuation in
            let snapshotter = MKMapSnapshotter(options: options)
            snapshotter.start { snapshot, _ in
                continuation.resume(returning: snapshot)
            }
        }
    }

    private static func drawRouteOverlay(
        cg: CGContext,
        snapshot: MKMapSnapshotter.Snapshot,
        route: MKRoute?
    ) {
        guard let polyline = route?.polyline, polyline.pointCount >= 2 else { return }

        let points = polyline.points()
        let path = UIBezierPath()
        for i in 0..<polyline.pointCount {
            let coord = points[i].coordinate
            let pt = snapshot.point(for: coord)
            if i == 0 {
                path.move(to: pt)
            } else {
                path.addLine(to: pt)
            }
        }

        cg.saveGState()
        path.lineJoinStyle = .round
        path.lineCapStyle = .round

        // Outer white stroke
        UIColor.white.setStroke()
        path.lineWidth = 14
        path.stroke()

        // Inner blue route line
        UIColor(red: 0.08, green: 0.36, blue: 0.96, alpha: 1.0).setStroke()
        path.lineWidth = 9
        path.stroke()
        cg.restoreGState()
    }

    private static func drawClock(in cg: CGContext) {
        let gradRect = CGRect(x: 0, y: 0, width: bandSize.width, height: 52)
        UIColor.black.withAlphaComponent(0.35).setFill()
        cg.fill(gradRect)

        let df = DateFormatter()
        df.dateFormat = "HH:mm"
        let timeStr = df.string(from: Date())
        let attrs: [NSAttributedString.Key: Any] = [
            .font: UIFont.systemFont(ofSize: 22, weight: .bold),
            .foregroundColor: UIColor.white
        ]
        let size = timeStr.size(withAttributes: attrs)
        timeStr.draw(
            at: CGPoint(x: (bandSize.width - size.width) / 2, y: 12),
            withAttributes: attrs
        )
    }

    private static func drawSpeedBadge(cg: CGContext, speedKmh: Int) {
        let badgeRect = CGRect(x: 10, y: 126, width: 48, height: 48)
        cg.saveGState()
        UIColor(red: 0.10, green: 0.33, blue: 0.92, alpha: 0.95).setFill()
        UIBezierPath(ovalIn: badgeRect).fill()
        UIColor.white.withAlphaComponent(0.8).setStroke()
        let border = UIBezierPath(ovalIn: badgeRect.insetBy(dx: 1, dy: 1))
        border.lineWidth = 1.5
        border.stroke()
        cg.restoreGState()

        let speedText = "\(speedKmh)"
        let numAttrs: [NSAttributedString.Key: Any] = [
            .font: UIFont.systemFont(ofSize: 18, weight: .bold),
            .foregroundColor: UIColor.white
        ]
        let unitAttrs: [NSAttributedString.Key: Any] = [
            .font: UIFont.systemFont(ofSize: 8, weight: .semibold),
            .foregroundColor: UIColor.white.withAlphaComponent(0.9)
        ]
        let numSize = speedText.size(withAttributes: numAttrs)
        let unitText = "km/h"
        let unitSize = unitText.size(withAttributes: unitAttrs)

        speedText.draw(
            at: CGPoint(x: badgeRect.midX - numSize.width / 2, y: badgeRect.minY + 9),
            withAttributes: numAttrs
        )
        unitText.draw(
            at: CGPoint(x: badgeRect.midX - unitSize.width / 2, y: badgeRect.minY + 29),
            withAttributes: unitAttrs
        )
    }

    private static func drawUserMarker(cg: CGContext, at point: CGPoint) {
        let r: CGFloat = 18
        let circle = CGRect(x: point.x - r, y: point.y - r, width: r * 2, height: r * 2)
        cg.saveGState()
        UIColor.white.setFill()
        UIBezierPath(ovalIn: circle).fill()

        // Upward blue arrow triangle
        let arrow = UIBezierPath()
        arrow.move(to: CGPoint(x: point.x, y: point.y - 10))
        arrow.addLine(to: CGPoint(x: point.x + 8, y: point.y + 8))
        arrow.addLine(to: CGPoint(x: point.x, y: point.y + 4))
        arrow.addLine(to: CGPoint(x: point.x - 8, y: point.y + 8))
        arrow.close()
        UIColor(red: 0.08, green: 0.36, blue: 0.96, alpha: 1.0).setFill()
        arrow.fill()
        cg.restoreGState()
    }

    private static func drawBottomCard(cg: CGContext, step: NavStepInfo?) {
        let cardRect = CGRect(x: 6, y: bandSize.height - 122, width: bandSize.width - 12, height: 112)
        let cardPath = UIBezierPath(roundedRect: cardRect, cornerRadius: 24)
        UIColor.black.withAlphaComponent(0.78).setFill()
        cardPath.fill()

        let maneuver = step?.maneuver ?? .straight
        let distance = step?.formattedDistance ?? "-- m"
        let street = step?.streetName ?? "Pilih tujuan"

        // Turn icon
        if let icon = UIImage(systemName: maneuver.systemImageName)?
            .withTintColor(.white, renderingMode: .alwaysOriginal) {
            icon.draw(in: CGRect(x: cardRect.minX + 16, y: cardRect.minY + 14, width: 34, height: 34))
        }

        // Distance label
        let distAttrs: [NSAttributedString.Key: Any] = [
            .font: UIFont.systemFont(ofSize: 28, weight: .bold),
            .foregroundColor: UIColor.white
        ]
        distance.draw(
            in: CGRect(x: cardRect.minX + 58, y: cardRect.minY + 16, width: cardRect.width - 68, height: 34),
            withAttributes: distAttrs
        )

        // Street name
        let paragraph = NSMutableParagraphStyle()
        paragraph.alignment = .center
        paragraph.lineBreakMode = .byTruncatingTail
        let streetAttrs: [NSAttributedString.Key: Any] = [
            .font: UIFont.systemFont(ofSize: 13, weight: .semibold),
            .foregroundColor: UIColor.white.withAlphaComponent(0.95),
            .paragraphStyle: paragraph
        ]
        street.draw(
            in: CGRect(x: cardRect.minX + 12, y: cardRect.minY + 58, width: cardRect.width - 24, height: 42),
            withAttributes: streetAttrs
        )
    }
}
