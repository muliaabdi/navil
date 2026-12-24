import UIKit
import UniformTypeIdentifiers

/// Hands the shared Maps link to the app through the navil:// scheme.
final class ShareViewController: UIViewController {
    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        Task {
            if let url = Self.appURL(for: await sharedText()) {
                openContainingApp(url)
            }
            extensionContext?.completeRequest(returningItems: nil)
        }
    }

    private func sharedText() async -> String {
        var parts: [String] = []
        for item in extensionContext?.inputItems as? [NSExtensionItem] ?? [] {
            if let title = item.attributedContentText?.string {
                parts.append(title)
            }
            for provider in item.attachments ?? [] {
                if provider.hasItemConformingToTypeIdentifier(UTType.url.identifier),
                   let url = try? await provider.loadItem(forTypeIdentifier: UTType.url.identifier) as? URL {
                    parts.append(url.absoluteString)
                } else if provider.hasItemConformingToTypeIdentifier(UTType.plainText.identifier),
                          let text = try? await provider.loadItem(forTypeIdentifier: UTType.plainText.identifier) as? String {
                    parts.append(text)
                }
            }
        }
        return parts.joined(separator: "\n")
    }

    private static func appURL(for text: String) -> URL? {
        guard !text.isEmpty else { return nil }
        var components = URLComponents()
        components.scheme = "navil"
        components.host = "share"
        components.queryItems = [URLQueryItem(name: "text", value: text)]
        return components.url
    }

    // Extensions have no public API to open their app, and UIApplication.open is unavailable to
    // them at compile time, so find the application in the responder chain and call it at runtime.
    private func openContainingApp(_ url: URL) {
        typealias Open = @convention(c) (AnyObject, Selector, NSURL, NSDictionary, AnyObject?) -> Void
        let selector = NSSelectorFromString("openURL:options:completionHandler:")
        var responder: UIResponder? = self
        while let current = responder {
            if current.responds(to: selector), let implementation = current.method(for: selector) {
                let open = unsafeBitCast(implementation, to: Open.self)
                open(current, selector, url as NSURL, NSDictionary(), nil)
                return
            }
            responder = current.next
        }
    }
}
