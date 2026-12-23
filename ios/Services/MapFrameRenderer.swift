import Foundation
import MapKit
import UIKit

/// Offscreen dark segment map for the Mi Band 9 display.
@MainActor
enum MapFrameRenderer {
    static let bandSize = CGSize(width: 192, height: 490)

    /// Renders a zoomed-in dark-mode segment map behind the large turn arrow (portrait 192x345 / landscape 192x224).
    static func renderDarkSegmentMap(
        center: CLLocationCoordinate2D,
        headingDegrees: CLLocationDirection,
        route: NavRoute?,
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
}
