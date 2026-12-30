import CoreLocation
#if canImport(WebKit)
import WebKit
#endif

/// A destination shared from another app: an exact point, or a query to search for.
struct SharedPlace {
    var name: String?
    var coordinate: CLLocationCoordinate2D?
}

/// Mirrors android/app/src/main/java/com/navil/android/data/SharedPlace.kt.
enum SharedPlaceParser {
    private static let number = #"-?\d+(?:\.\d+)?"#
    private static let nameQueryKeys = ["q", "query", "destination", "daddr"]
    private static let coordQueryKeys = ["q", "query", "destination", "daddr", "ll", "sll", "center"]

    static func findLink(_ text: String) -> String? {
        guard let range = text.range(of: #"https://\S+"#, options: [.regularExpression, .caseInsensitive]) else {
            return nil
        }
        var link = String(text[range])
        while let last = link.last, ".,;:!?)]}>\"'".contains(last) {
            link.removeLast()
        }
        return link.isEmpty ? nil : link
    }

    static func isMapsLink(_ link: String) -> Bool {
        guard let url = URL(string: link),
              url.scheme?.lowercased() == "https",
              let host = url.host?.lowercased()
        else { return false }
        return host == "maps.app.goo.gl" || host == "goo.gl" ||
            host.range(of: #"^(www\.|maps\.)?google(\.com?)?\.[a-z]{2,3}$"#, options: .regularExpression) != nil
    }

    static func coordinate(_ text: String) -> CLLocationCoordinate2D? {
        match(#"^\s*(\#(number)),\s*\+?(\#(number))\s*$"#, in: text)
    }

    static func parseLink(_ link: String, allowCameraFallback: Bool = true) -> SharedPlace {
        guard let components = URLComponents(string: link) else { return SharedPlace() }
        let segments = components.percentEncodedPath.components(separatedBy: "/").map(decode)
        var query: [String: String] = [:]
        for item in components.percentEncodedQueryItems ?? [] {
            query[item.name] = decode(item.value ?? "")
        }
        let pathCandidates = ["place", "search"].compactMap { segment(after: $0, in: segments) }
        let nameCandidates = nameQueryKeys.compactMap { query[$0] } + pathCandidates
        let coordCandidates = coordQueryKeys.compactMap { query[$0] } + pathCandidates

        let decodedLink = link.removingPercentEncoding ?? link
        // "!3d…!4d…" is the pin itself; prefer it over explicit params and "@lat,lng" camera fallback.
        let pin = match(#"!3d(\#(number))!4d(\#(number))"#, in: decodedLink)
            ?? match(#"!3d(\#(number))!4d(\#(number))"#, in: link)
        let explicit = coordCandidates.lazy.compactMap(coordinate).first
        let camera = allowCameraFallback ? parseCameraCoord(link) : nil
        return SharedPlace(
            name: nameCandidates.first { !$0.isEmpty && coordinate($0) == nil },
            coordinate: pin ?? explicit ?? camera
        )
    }

    static func parseCameraCoord(_ link: String) -> CLLocationCoordinate2D? {
        let decodedLink = link.removingPercentEncoding ?? link
        return match(#"@(\#(number)),\s*\+?(\#(number))"#, in: decodedLink)
    }

    static func parseHTML(_ html: String) -> (redirectURL: String?, place: SharedPlace) {
        let normalized = html
            .replacingOccurrences(of: "&amp;", with: "&")
            .replacingOccurrences(of: "\\u003d", with: "=", options: .caseInsensitive)
            .replacingOccurrences(of: "\\u0026", with: "&", options: .caseInsensitive)
        let decoded = normalized.removingPercentEncoding ?? normalized

        let redirectURL = firstCapture(
            pattern: #"http-equiv=["']?refresh["']?[^>]*content=["'][^"']*url=([^"'\s>]+)"#,
            in: normalized
        ) ?? firstCapture(
            pattern: #"property=["']og:url["'][^>]*content=["']([^"']+)["']"#,
            in: normalized
        ) ?? firstCapture(
            pattern: #"window\.location(?:\.href)?\s*=\s*["']([^"']+)["']"#,
            in: normalized
        )

        // Never trust unpinned staticmap?center= or bare @lat,lng from Google Maps HTML shell:
        // when the URL lacks a pin, Google returns the requester's IP/viewport center there.
        let coord = match(#"(?:!3d|%213d)(\#(number))(?:!4d|%214d)(\#(number))"#, in: decoded)
            ?? match(#"[?&]markers=(?:[^&"']*?(?:%7[Cc]|\|))?(\#(number))(?:,|%2[Cc])\s*\+?(\#(number))"#, in: decoded)
            ?? match(#"[?&](?:ll|sll)=(\#(number))(?:,|%2[Cc])\s*\+?(\#(number))"#, in: decoded)

        return (redirectURL.flatMap { isMapsLink($0) ? $0 : nil }, SharedPlace(name: nil, coordinate: coord))
    }

    private static func firstCapture(pattern: String, in text: String) -> String? {
        guard let regex = try? NSRegularExpression(pattern: pattern, options: .caseInsensitive),
              let found = regex.firstMatch(in: text, range: NSRange(text.startIndex..., in: text)),
              let range = Range(found.range(at: 1), in: text)
        else { return nil }
        return String(text[range])
    }

    private static func segment(after marker: String, in segments: [String]) -> String? {
        guard let index = segments.firstIndex(of: marker), index + 1 < segments.count else { return nil }
        return segments[index + 1]
    }

    private static func decode(_ value: String) -> String {
        let spaced = value.replacingOccurrences(of: "+", with: " ")
        return (spaced.removingPercentEncoding ?? spaced).trimmingCharacters(in: .whitespaces)
    }

    private static func match(_ pattern: String, in text: String) -> CLLocationCoordinate2D? {
        guard let regex = try? NSRegularExpression(pattern: pattern),
              let found = regex.firstMatch(in: text, range: NSRange(text.startIndex..., in: text)),
              let latRange = Range(found.range(at: 1), in: text),
              let lngRange = Range(found.range(at: 2), in: text),
              let lat = Double(text[latRange]),
              let lng = Double(text[lngRange]),
              (-90...90).contains(lat),
              (-180...180).contains(lng)
        else { return nil }
        return CLLocationCoordinate2D(latitude: lat, longitude: lng)
    }
}

struct SharedPlaceResolver {
    private static let maxRedirects = 5
    private static let maxHTMLBytes = 256 * 1024

    var redirect: (String) async -> String?
    private var fetchHTML: (String) async -> String?
    private var browserCoord: ((String) async -> CLLocationCoordinate2D?)?

    init() {
        self.redirect = Self.httpRedirect
        self.fetchHTML = Self.httpHTML
        #if canImport(WebKit)
        self.browserCoord = { link in await GoogleMapsWebViewResolver.resolve(link) }
        #else
        self.browserCoord = nil
        #endif
    }

    init(
        redirect: @escaping (String) async -> String?,
        fetchHTML: @escaping (String) async -> String? = { _ in nil },
        browserCoord: ((String) async -> CLLocationCoordinate2D?)? = nil
    ) {
        self.redirect = redirect
        self.fetchHTML = fetchHTML
        self.browserCoord = browserCoord
    }

    func resolve(_ sharedText: String) async -> SharedPlace {
        if let coordinate = SharedPlaceParser.coordinate(sharedText) {
            return SharedPlace(coordinate: coordinate)
        }
        // Google Maps puts the place name on the line above the link.
        let title = sharedText.components(separatedBy: .newlines)
            .map { $0.trimmingCharacters(in: .whitespaces) }
            .first { !$0.isEmpty && !$0.lowercased().hasPrefix("https://") }
        var link = SharedPlaceParser.findLink(sharedText)
        var lastMapsURL: String?
        var lastFetchedHTMLURL: String?
        var fallbackCameraCoord: CLLocationCoordinate2D?
        var place = SharedPlace()
        var hops = 0
        while let current = link, SharedPlaceParser.isMapsLink(current) {
            lastMapsURL = current
            let found = SharedPlaceParser.parseLink(current, allowCameraFallback: false)
            if fallbackCameraCoord == nil {
                fallbackCameraCoord = SharedPlaceParser.parseCameraCoord(current)
            }
            place = SharedPlace(name: found.name ?? place.name, coordinate: found.coordinate)
            if place.coordinate != nil || hops == Self.maxRedirects { break }
            hops += 1
            if let next = await redirect(current) {
                link = next
                continue
            }
            lastFetchedHTMLURL = current
            if let html = await fetchHTML(current) {
                let extracted = SharedPlaceParser.parseHTML(html)
                if let next = extracted.redirectURL, next != current {
                    link = next
                    continue
                }
                if fallbackCameraCoord == nil, let coord = extracted.place.coordinate {
                    fallbackCameraCoord = coord
                }
            }
            link = nil
        }
        if place.coordinate == nil {
            place.coordinate = fallbackCameraCoord
        }
        if place.coordinate == nil, let target = lastMapsURL, target != lastFetchedHTMLURL,
           let html = await fetchHTML(target) {
            place.coordinate = SharedPlaceParser.parseHTML(html).place.coordinate
        }
        if place.coordinate == nil, let target = lastMapsURL, let browserCoord {
            place.coordinate = await browserCoord(target)
        }
        place.name = title ?? place.name
        return place
    }

    private static func httpRedirect(_ link: String) async -> String? {
        guard let url = URL(string: link) else { return nil }
        var request = URLRequest(url: url, timeoutInterval: 10)
        request.setValue(NavilConstants.httpUserAgent, forHTTPHeaderField: "User-Agent")
        guard let (_, response) = try? await URLSession.shared.data(for: request, delegate: RedirectBlocker()),
              let location = (response as? HTTPURLResponse)?.value(forHTTPHeaderField: "Location")
        else { return nil }
        return URL(string: location, relativeTo: url)?.absoluteString
    }

    private static func httpHTML(_ link: String) async -> String? {
        guard let url = URL(string: link) else { return nil }
        var request = URLRequest(url: url, timeoutInterval: 10)
        request.setValue(NavilConstants.httpUserAgent, forHTTPHeaderField: "User-Agent")
        guard let (data, response) = try? await URLSession.shared.data(for: request, delegate: RedirectBlocker()),
              let http = response as? HTTPURLResponse,
              (200...299).contains(http.statusCode),
              !data.isEmpty
        else { return nil }
        let capped = data.prefix(Self.maxHTMLBytes)
        return String(data: capped, encoding: .utf8) ?? String(data: capped, encoding: .isoLatin1)
    }
}

/// Stops URLSession at each hop so only Google hosts are ever requested.
private final class RedirectBlocker: NSObject, URLSessionTaskDelegate {
    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest
    ) async -> URLRequest? {
        nil
    }
}

#if canImport(WebKit)
/// Fallback resolver for Google Maps links where exact `!3d…!4d…` pin coordinates
/// only appear after client-side JS rewrites the URL via `history.replaceState`.
@MainActor
private final class GoogleMapsWebViewResolver: NSObject, WKNavigationDelegate {
    private static let timeoutSeconds: TimeInterval = 12
    private static let pollIntervalSeconds: TimeInterval = 0.35
    private static var active: [ObjectIdentifier: GoogleMapsWebViewResolver] = [:]

    private var webView: WKWebView?
    private var continuation: CheckedContinuation<CLLocationCoordinate2D?, Never>?
    private var urlObservation: NSKeyValueObservation?
    private var pollTimer: Timer?
    private var timeoutTimer: Timer?
    private var finished = false

    deinit {
        urlObservation?.invalidate()
        pollTimer?.invalidate()
        timeoutTimer?.invalidate()
    }

    static func resolve(_ initialLink: String) async -> CLLocationCoordinate2D? {
        guard SharedPlaceParser.isMapsLink(initialLink), let url = URL(string: initialLink) else {
            return nil
        }
        let resolver = GoogleMapsWebViewResolver()
        return await withTaskCancellationHandler {
            await withCheckedContinuation { continuation in
                resolver.start(url: url, continuation: continuation)
            }
        } onCancel: {
            Task { @MainActor in
                resolver.finish(nil)
            }
        }
    }

    private func start(url: URL, continuation: CheckedContinuation<CLLocationCoordinate2D?, Never>) {
        guard !finished else {
            continuation.resume(returning: nil)
            return
        }
        self.continuation = continuation
        Self.active[ObjectIdentifier(self)] = self
        let config = WKWebViewConfiguration()
        config.websiteDataStore = .nonPersistent()
        let view = WKWebView(frame: .zero, configuration: config)
        view.navigationDelegate = self
        view.customUserAgent =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Mobile/15E148 Safari/604.1"
        self.webView = view

        urlObservation = view.observe(\.url, options: [.new]) { [weak self] _, change in
            guard let next = change.newValue ?? nil else { return }
            Task { @MainActor in
                self?.inspect(next.absoluteString)
            }
        }

        pollTimer = Timer.scheduledTimer(withTimeInterval: Self.pollIntervalSeconds, repeats: true) { [weak self] _ in
            Task { @MainActor in
                self?.pollLocation()
            }
        }
        timeoutTimer = Timer.scheduledTimer(withTimeInterval: Self.timeoutSeconds, repeats: false) { [weak self] _ in
            Task { @MainActor in
                self?.finish(nil)
            }
        }

        view.load(URLRequest(url: url))
    }

    private func pollLocation() {
        guard !finished, let webView else { return }
        if let current = webView.url?.absoluteString {
            inspect(current)
            if finished { return }
        }
        webView.evaluateJavaScript("window.location.href") { [weak self] value, _ in
            guard let href = value as? String else { return }
            Task { @MainActor in
                self?.inspect(href)
            }
        }
    }

    @discardableResult
    private func inspect(_ candidate: String) -> Bool {
        guard SharedPlaceParser.isMapsLink(candidate) else { return false }
        if !finished,
           let exact = SharedPlaceParser.parseLink(candidate, allowCameraFallback: false).coordinate {
            finish(exact)
        }
        return true
    }

    private func finish(_ coordinate: CLLocationCoordinate2D?) {
        guard !finished else { return }
        finished = true
        Self.active.removeValue(forKey: ObjectIdentifier(self))
        urlObservation?.invalidate()
        urlObservation = nil
        pollTimer?.invalidate()
        pollTimer = nil
        timeoutTimer?.invalidate()
        timeoutTimer = nil
        webView?.stopLoading()
        webView?.navigationDelegate = nil
        webView = nil
        continuation?.resume(returning: coordinate)
        continuation = nil
    }

    func webView(
        _ webView: WKWebView,
        decidePolicyFor navigationAction: WKNavigationAction,
        decisionHandler: @escaping (WKNavigationActionPolicy) -> Void
    ) {
        guard let next = navigationAction.request.url?.absoluteString else {
            decisionHandler(.cancel)
            return
        }
        decisionHandler(inspect(next) ? .allow : .cancel)
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        if let current = webView.url?.absoluteString {
            inspect(current)
        }
    }
}
#endif
