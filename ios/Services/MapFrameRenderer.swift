import Foundation
import ImageIO
import MapKit
import UIKit

/// Offscreen dark segment map for the Mi Band 9 display.
@MainActor
enum MapFrameRenderer {
    static let bandSize = CGSize(width: 192, height: 490)
    private static let snapshotTimeout: TimeInterval = 4

    /// Renders a zoomed-in dark-mode segment map matching Concept C Tactile Bento Stack (unified 176x176 exact 16px MCU square).
    static func renderDarkSegmentMap(
        center: CLLocationCoordinate2D,
        headingDegrees: CLLocationDirection,
        route: NavRoute?,
        orientation: String = BandOrientation.portrait,
        landscape: Bool = false,
        jpegQuality: CGFloat = 0.64,
        zoom: Int = NavilConstants.bandMapZoomDefault,
        panOffsetX: CGFloat = 0,
        panOffsetY: CGFloat = 0
    ) async -> Data? {
        let drawSize = CGSize(width: 176, height: 176)
        // The rider sits below the middle so more of the road ahead shows: render a taller
        // snapshot centred on the rider, then keep only its top `drawSize` part.
        let puck = CGPoint(x: drawSize.width / 2, y: 120)
        let snapshotSize = CGSize(width: drawSize.width, height: puck.y * 2)
        let options = MKMapSnapshotter.Options()
        options.size = snapshotSize
        options.scale = 1.0
        let config = MKStandardMapConfiguration(elevationStyle: .flat, emphasisStyle: .muted)
        config.pointOfInterestFilter = .excludingAll
        config.showsTraffic = false
        options.preferredConfiguration = config
        options.traitCollection = UITraitCollection(userInterfaceStyle: .dark)
        let cameraDistance: CLLocationDistance = switch zoom {
        case ...16: 650
        case 18...: 200
        default: 360
        }
        options.camera = MKMapCamera(
            lookingAtCenter: center,
            fromDistance: cameraDistance,
            pitch: 0,
            heading: headingDegrees
        )

        // The band keeps its previous map rather than receiving a blank one.
        guard let snapshot = await takeSnapshot(options) else { return nil }

        let format = UIGraphicsImageRendererFormat()
        format.scale = 1.0
        format.opaque = true
        // Force 8-bit standard range so Display P3 iPhones never emit wide-gamut buffers or ICC profiles.
        format.preferredRange = .standard
        let baseImg = UIGraphicsImageRenderer(size: drawSize, format: format).image { ctx in
            let cg = ctx.cgContext
            cg.setFillColor(UIColor(red: 24/255, green: 34/255, blue: 48/255, alpha: 1.0).cgColor)
            cg.fill(CGRect(origin: .zero, size: drawSize))
            cg.saveGState()
            cg.translateBy(x: panOffsetX, y: panOffsetY)
            snapshot.image.draw(in: CGRect(origin: .zero, size: snapshotSize))
            if let poly = route?.polyline, poly.pointCount >= 2 {
                let pts = poly.points()
                let path = UIBezierPath()
                for i in 0..<poly.pointCount {
                    let p = snapshot.point(for: pts[i].coordinate)
                    if i == 0 { path.move(to: p) } else { path.addLine(to: p) }
                }
                path.lineJoinStyle = .round
                path.lineCapStyle = .round
                cg.setStrokeColor(UIColor(red: 59/255, green: 130/255, blue: 246/255, alpha: 0.49).cgColor)
                cg.setLineWidth(14)
                cg.addPath(path.cgPath); cg.strokePath()
                cg.setStrokeColor(UIColor(red: 96/255, green: 165/255, blue: 250/255, alpha: 1.0).cgColor)
                cg.setLineWidth(8)
                cg.addPath(path.cgPath); cg.strokePath()
                cg.setStrokeColor(UIColor(red: 1, green: 1, blue: 1, alpha: 0.96).cgColor)
                cg.setLineWidth(3)
                cg.addPath(path.cgPath); cg.strokePath()
                let screen = (0..<poly.pointCount).map { snapshot.point(for: pts[$0].coordinate) }
                drawTurnArrows(cg, along: screen, rider: puck)
            }
            drawRider(cg, at: puck)
            cg.restoreGState()
            // Subtle dark vignettes for square tile contrast
            let colors = [UIColor(red: 15/255, green: 20/255, blue: 28/255, alpha: 0.34).cgColor, UIColor.clear.cgColor] as CFArray
            if let grad = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(), colors: colors, locations: [0, 1]) {
                cg.drawLinearGradient(grad, start: .zero, end: CGPoint(x: 0, y: 18), options: [])
                cg.drawLinearGradient(grad, start: CGPoint(x: 0, y: drawSize.height), end: CGPoint(x: 0, y: drawSize.height - 20), options: [])
            }
        }

        let rotationRadians: CGFloat
        if orientation != BandOrientation.portrait {
            rotationRadians = BandOrientation.mapRotationRadians(for: orientation)
        } else if landscape {
            rotationRadians = .pi / 2
        } else {
            rotationRadians = 0
        }

        let finalImg: UIImage
        if rotationRadians != 0 {
            let outSize = CGSize(width: drawSize.height, height: drawSize.width)
            finalImg = UIGraphicsImageRenderer(size: outSize, format: format).image { ctx in
                let cg = ctx.cgContext
                cg.translateBy(x: outSize.width / 2, y: outSize.height / 2)
                cg.rotate(by: rotationRadians)
                baseImg.draw(at: CGPoint(x: -drawSize.width / 2, y: -drawSize.height / 2))
            }
        } else {
            finalImg = baseImg
        }
        var quality = min(max(jpegQuality, 0.24), 0.82)
        var jpeg = encodeBaselineJpeg(finalImg, quality: quality)
        while let data = jpeg, data.count > NavilConstants.mapMaxBytes, quality > 0.08 {
            quality = max(0.08, quality - 0.06)
            jpeg = encodeBaselineJpeg(finalImg, quality: quality)
            if quality <= 0.08 { break }
        }
        return jpeg
    }

    /// Encodes an 8-bit baseline JFIF without Display P3 `ICC_PROFILE` (`APP2`) or `Exif` (`APP1`) segments,
    /// matching Android Skia's bare JPEG stream for Vela FW 2.3.98's embedded decoder.
    static func encodeBaselineJpeg(_ image: UIImage, quality: CGFloat) -> Data? {
        renderJpeg(image, quality: quality).map(stripJpegMetadata)
    }

    private static func renderJpeg(_ image: UIImage, quality: CGFloat) -> Data? {
        let width = Int(image.size.width.rounded())
        let height = Int(image.size.height.rounded())
        guard width > 0, height > 0 else { return nil }
        let colorSpace = CGColorSpaceCreateDeviceRGB()
        let bitmapInfo = CGImageAlphaInfo.noneSkipLast.rawValue
        guard let ctx = CGContext(
            data: nil,
            width: width,
            height: height,
            bitsPerComponent: 8,
            bytesPerRow: width * 4,
            space: colorSpace,
            bitmapInfo: bitmapInfo
        ) else {
            return image.jpegData(compressionQuality: quality)
        }
        if let cg = image.cgImage, image.imageOrientation == .up {
            ctx.draw(cg, in: CGRect(x: 0, y: 0, width: width, height: height))
        } else {
            UIGraphicsPushContext(ctx)
            ctx.translateBy(x: 0, y: CGFloat(height))
            ctx.scaleBy(x: 1, y: -1)
            image.draw(in: CGRect(x: 0, y: 0, width: width, height: height))
            UIGraphicsPopContext()
        }
        guard let strippedImage = ctx.makeImage() else {
            return image.jpegData(compressionQuality: quality)
        }
        let out = NSMutableData()
        guard let dest = CGImageDestinationCreateWithData(out, "public.jpeg" as CFString, 1, nil) else {
            return image.jpegData(compressionQuality: quality)
        }
        let props: [CFString: Any] = [
            kCGImageDestinationLossyCompressionQuality: min(max(quality, 0.05), 1.0)
        ]
        CGImageDestinationAddImage(dest, strippedImage, props as CFDictionary)
        guard CGImageDestinationFinalize(dest) else {
            return image.jpegData(compressionQuality: quality)
        }
        return out as Data
    }

    /// Drops `APP1`...`APP15` segments; ImageIO can emit `Exif`/`ICC_PROFILE` even when none is requested.
    private static func stripJpegMetadata(_ jpeg: Data) -> Data {
        let bytes = [UInt8](jpeg)
        guard bytes.count > 4, bytes[0] == 0xFF, bytes[1] == 0xD8 else { return jpeg }
        var out = Data([0xFF, 0xD8])
        var i = 2
        // 0xDA (start of scan) begins the entropy-coded data, which is copied verbatim.
        while i + 3 < bytes.count, bytes[i] == 0xFF, bytes[i + 1] != 0xDA {
            let end = i + 2 + (Int(bytes[i + 2]) << 8 | Int(bytes[i + 3]))
            guard end <= bytes.count else { return jpeg }
            if !(0xE1...0xEF).contains(bytes[i + 1]) {
                out.append(contentsOf: bytes[i..<end])
            }
            i = end
        }
        out.append(contentsOf: bytes[i...])
        return out
    }

    @MainActor
    private final class SnapshotRequest {
        private let snapshotter: MKMapSnapshotter
        private var pending: CheckedContinuation<MKMapSnapshotter.Snapshot?, Never>?
        private var timeoutTask: Task<Void, Never>?

        init(options: MKMapSnapshotter.Options) {
            self.snapshotter = MKMapSnapshotter(options: options)
        }

        func start(timeout: TimeInterval) async -> MKMapSnapshotter.Snapshot? {
            if Task.isCancelled { return nil }
            return await withCheckedContinuation { cont in
                pending = cont
                snapshotter.start(with: .main) { [weak self] snapshot, _ in
                    MainActor.assumeIsolated {
                        self?.finish(snapshot)
                    }
                }
                timeoutTask = Task { @MainActor [weak self] in
                    try? await Task.sleep(nanoseconds: UInt64(timeout * 1_000_000_000))
                    guard !Task.isCancelled else { return }
                    self?.cancel()
                }
            }
        }

        func cancel() {
            snapshotter.cancel()
            finish(nil)
        }

        private func finish(_ snapshot: MKMapSnapshotter.Snapshot?) {
            timeoutTask?.cancel()
            timeoutTask = nil
            pending?.resume(returning: snapshot)
            pending = nil
        }
    }

    /// A cancelled snapshotter may never call back, so timeout and cancellation resume the caller itself.
    private static func takeSnapshot(_ options: MKMapSnapshotter.Options) async -> MKMapSnapshotter.Snapshot? {
        let request = SnapshotRequest(options: options)
        return await withTaskCancellationHandler {
            await request.start(timeout: snapshotTimeout)
        } onCancel: {
            Task { @MainActor in
                request.cancel()
            }
        }
    }

    /// White arrows that follow the route through the next two turns ahead of the rider.
    private static func drawTurnArrows(_ cg: CGContext, along points: [CGPoint], rider: CGPoint) {
        var lengths: [CGFloat] = [0]
        for i in 1..<points.count {
            lengths.append(lengths[i - 1] + hypot(points[i].x - points[i - 1].x, points[i].y - points[i - 1].y))
        }
        func point(at s: CGFloat) -> CGPoint {
            guard let i = lengths.firstIndex(where: { $0 >= s }), i > 0 else {
                return s <= 0 ? points[0] : points[points.count - 1]
            }
            let span = lengths[i] - lengths[i - 1]
            let t = span > 0 ? (s - lengths[i - 1]) / span : 0
            return CGPoint(x: points[i - 1].x + (points[i].x - points[i - 1].x) * t,
                           y: points[i - 1].y + (points[i].y - points[i - 1].y) * t)
        }
        let riderAt = points.indices.min {
            hypot(points[$0].x - rider.x, points[$0].y - rider.y) < hypot(points[$1].x - rider.x, points[$1].y - rider.y)
        } ?? 0

        var drawnUpTo = lengths[riderAt]
        var drawn = 0
        for i in points.indices.dropFirst().dropLast() where drawn < 2 && lengths[i] > drawnUpTo {
            let s = lengths[i]
            let before = point(at: s - 14), corner = points[i], after = point(at: s + 14)
            let turn = atan2(after.y - corner.y, after.x - corner.x) - atan2(corner.y - before.y, corner.x - before.x)
            guard abs(atan2(sin(turn), cos(turn))) > .pi / 5 else { continue }

            let start = s - 26, end = s + 22
            var shaft = [point(at: start)]
            shaft += points.indices.filter { lengths[$0] > start && lengths[$0] < end }.map { points[$0] }
            shaft.append(point(at: end))
            let tip = shaft[shaft.count - 1]
            let neck = point(at: end - 6)
            let angle = atan2(tip.y - neck.y, tip.x - neck.x)
            func head(_ distance: CGFloat, _ offset: CGFloat) -> CGPoint {
                CGPoint(x: tip.x + distance * cos(angle + offset), y: tip.y + distance * sin(angle + offset))
            }

            let line = UIBezierPath()
            line.move(to: shaft[0])
            shaft.dropFirst().forEach { line.addLine(to: $0) }
            let arrowHead = UIBezierPath()
            arrowHead.move(to: head(10, 0))
            arrowHead.addLine(to: head(9, .pi * 0.62))
            arrowHead.addLine(to: head(9, -.pi * 0.62))
            arrowHead.close()

            cg.setLineJoin(.round)
            cg.setLineCap(.round)
            // Dark outline first, then white on top, so the arrow reads against the blue route.
            for (color, width, outline) in [(UIColor(red: 15/255, green: 23/255, blue: 42/255, alpha: 1), CGFloat(8), CGFloat(3)),
                                            (UIColor.white, CGFloat(4), CGFloat(0))] {
                cg.setStrokeColor(color.cgColor)
                cg.setFillColor(color.cgColor)
                cg.setLineWidth(width)
                cg.addPath(line.cgPath); cg.strokePath()
                if outline > 0 {
                    cg.setLineWidth(outline)
                    cg.addPath(arrowHead.cgPath); cg.drawPath(using: .fillStroke)
                } else {
                    cg.addPath(arrowHead.cgPath); cg.fillPath()
                }
            }
            drawnUpTo = end + 8
            drawn += 1
        }
    }

    /// Rider marker. The map is heading-up, so it always points to the top.
    private static func drawRider(_ cg: CGContext, at p: CGPoint) {
        cg.setFillColor(UIColor.white.cgColor)
        cg.fillEllipse(in: CGRect(x: p.x - 12, y: p.y - 12, width: 24, height: 24))
        cg.setFillColor(UIColor(red: 22/255, green: 104/255, blue: 243/255, alpha: 1).cgColor)
        cg.move(to: CGPoint(x: p.x, y: p.y - 8))
        cg.addLine(to: CGPoint(x: p.x + 7, y: p.y + 7))
        cg.addLine(to: CGPoint(x: p.x, y: p.y + 3))
        cg.addLine(to: CGPoint(x: p.x - 7, y: p.y + 7))
        cg.closePath()
        cg.fillPath()
    }
}
