import CoreLocation

/// A destination shared from another app: an exact point, or a query to search for.
struct SharedPlace {
    var name: String?
    var coordinate: CLLocationCoordinate2D?
}

/// Mirrors android/app/src/main/java/com/bandnav/android/data/SharedPlace.kt.
enum SharedPlaceParser {
    private static let number = #"-?\d+(?:\.\d+)?"#
    private static let queryKeys = ["q", "query", "destination", "daddr"]

    static func findLink(_ text: String) -> String? {
        text.range(of: #"https://\S+"#, options: .regularExpression).map { String(text[$0]) }
    }

    static func isMapsLink(_ link: String) -> Bool {
        guard let url = URL(string: link), url.scheme == "https", let host = url.host else { return false }
        return host == "maps.app.goo.gl" || host == "goo.gl" ||
            host.range(of: #"^(www\.|maps\.)?google(\.com?)?\.[a-z]{2,3}$"#, options: .regularExpression) != nil
    }

    static func coordinate(_ text: String) -> CLLocationCoordinate2D? {
        match(#"^\s*(\#(number)),\s*\+?(\#(number))\s*$"#, in: text)
    }

    static func parseLink(_ link: String) -> SharedPlace {
        guard let components = URLComponents(string: link) else { return SharedPlace() }
        let segments = components.percentEncodedPath.components(separatedBy: "/").map(decode)
        var query: [String: String] = [:]
        for item in components.percentEncodedQueryItems ?? [] {
            query[item.name] = decode(item.value ?? "")
        }
        let candidates = queryKeys.compactMap { query[$0] } +
            ["place", "search"].compactMap { segment(after: $0, in: segments) }

        // "!3d…!4d…" is the pin itself. "@lat,lng" is only the camera, so it is ignored.
        let pin = match(#"!3d(\#(number))!4d(\#(number))"#, in: link)
        return SharedPlace(
            name: candidates.first { !$0.isEmpty && coordinate($0) == nil },
            coordinate: pin ?? candidates.lazy.compactMap(coordinate).first
        )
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

    var redirect: (String) async -> String? = SharedPlaceResolver.httpRedirect

    func resolve(_ sharedText: String) async -> SharedPlace {
        if let coordinate = SharedPlaceParser.coordinate(sharedText) {
            return SharedPlace(coordinate: coordinate)
        }
        // Google Maps puts the place name on the line above the link.
        let title = sharedText.components(separatedBy: .newlines)
            .map { $0.trimmingCharacters(in: .whitespaces) }
            .first { !$0.isEmpty && !$0.hasPrefix("https://") }
        var link = SharedPlaceParser.findLink(sharedText)
        var place = SharedPlace()
        var hops = 0
        while let current = link, SharedPlaceParser.isMapsLink(current) {
            let found = SharedPlaceParser.parseLink(current)
            place = SharedPlace(name: found.name ?? place.name, coordinate: found.coordinate)
            if place.coordinate != nil || hops == Self.maxRedirects { break }
            hops += 1
            link = await redirect(current)
        }
        place.name = title ?? place.name
        return place
    }

    private static func httpRedirect(_ link: String) async -> String? {
        guard let url = URL(string: link) else { return nil }
        let request = URLRequest(url: url, timeoutInterval: 10)
        guard let (_, response) = try? await URLSession.shared.data(for: request, delegate: RedirectBlocker()),
              let location = (response as? HTTPURLResponse)?.value(forHTTPHeaderField: "Location")
        else { return nil }
        return URL(string: location, relativeTo: url)?.absoluteString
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
