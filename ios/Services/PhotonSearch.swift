import CoreLocation
import Foundation
import MapKit

struct SearchedPlace: Equatable {
    let name: String
    let subtitle: String
    let latitude: Double
    let longitude: Double

    func toMapItem() -> MKMapItem {
        let coordinate = CLLocationCoordinate2D(latitude: latitude, longitude: longitude)
        let address: [String: Any]? = subtitle.isEmpty ? nil : ["Street": subtitle]
        let item = MKMapItem(placemark: MKPlacemark(coordinate: coordinate, addressDictionary: address))
        item.name = name
        return item
    }
}

/// Keyless autocomplete via Photon with Nominatim (Indonesia-first, then global) fallback.
enum PhotonSearch {
    private struct PhotonResponse: Decodable {
        struct Feature: Decodable {
            struct Geometry: Decodable {
                let coordinates: [Double]
            }
            struct Properties: Decodable {
                let name: String?
                let street: String?
                let housenumber: String?
                let locality: String?
                let district: String?
                let city: String?
                let state: String?
                let country: String?
            }
            let geometry: Geometry
            let properties: Properties
        }
        let features: [Feature]
    }

    private struct NominatimItem: Decodable {
        let lat: Double
        let lon: Double
        let name: String?
        let displayName: String?

        enum CodingKeys: String, CodingKey {
            case lat, lon, name
            case displayName = "display_name"
        }

        init(from decoder: Decoder) throws {
            let container = try decoder.container(keyedBy: CodingKeys.self)
            self.lat = try Self.decodeCoordinate(from: container, forKey: .lat)
            self.lon = try Self.decodeCoordinate(from: container, forKey: .lon)
            self.name = try container.decodeIfPresent(String.self, forKey: .name)
            self.displayName = try container.decodeIfPresent(String.self, forKey: .displayName)
        }

        private static func decodeCoordinate(
            from container: KeyedDecodingContainer<CodingKeys>,
            forKey key: CodingKeys
        ) throws -> Double {
            if let num = try? container.decode(Double.self, forKey: key) {
                return num
            }
            let str = try container.decode(String.self, forKey: key)
            guard let parsed = Double(str) else {
                throw DecodingError.dataCorruptedError(forKey: key, in: container, debugDescription: "Invalid coordinate")
            }
            return parsed
        }
    }

    static func search(_ query: String, near: CLLocationCoordinate2D?) async -> [MKMapItem]? {
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }

        if let url = buildPhotonURL(query: trimmed, near: near),
           let data = await fetch(url: url) {
            let places = parsePhotonJSON(data)
            if !places.isEmpty {
                return places.map { $0.toMapItem() }
            }
        }

        // nil means the last service was unreachable, an empty list means nothing matched.
        var lastResult: [MKMapItem]?
        for countryCodes in ["id", nil] as [String?] {
            lastResult = nil
            if let url = buildNominatimURL(query: trimmed, near: near, countryCodes: countryCodes),
               let data = await fetch(url: url) {
                let places = parseNominatimJSON(data).map { $0.toMapItem() }
                if !places.isEmpty {
                    return places
                }
                lastResult = places
            }
        }
        return lastResult
    }

    static func buildPhotonURL(query: String, near: CLLocationCoordinate2D?) -> URL? {
        guard var components = URLComponents(string: "https://photon.komoot.io/api/") else { return nil }
        var items = [
            URLQueryItem(name: "q", value: query),
            URLQueryItem(name: "limit", value: "8")
        ]
        if let near {
            items.append(URLQueryItem(name: "lat", value: String(near.latitude)))
            items.append(URLQueryItem(name: "lon", value: String(near.longitude)))
        }
        components.queryItems = items
        return components.url
    }

    static func buildNominatimURL(query: String, near: CLLocationCoordinate2D?, countryCodes: String?) -> URL? {
        guard var components = URLComponents(string: "https://nominatim.openstreetmap.org/search") else { return nil }
        var items = [
            URLQueryItem(name: "format", value: "jsonv2"),
            URLQueryItem(name: "limit", value: "8"),
            URLQueryItem(name: "q", value: query)
        ]
        if let countryCodes, !countryCodes.isEmpty {
            items.append(URLQueryItem(name: "countrycodes", value: countryCodes))
        }
        if let near {
            let box = "\(near.longitude - 0.25),\(near.latitude + 0.25),\(near.longitude + 0.25),\(near.latitude - 0.25)"
            items.append(URLQueryItem(name: "viewbox", value: box))
        }
        components.queryItems = items
        return components.url
    }

    static func parsePhotonJSON(_ data: Data) -> [SearchedPlace] {
        guard let decoded = try? JSONDecoder().decode(PhotonResponse.self, from: data) else { return [] }
        return decoded.features.compactMap { feature in
            guard feature.geometry.coordinates.count >= 2 else { return nil }
            // GeoJSON orders coordinates as [longitude, latitude].
            let lon = feature.geometry.coordinates[0]
            let lat = feature.geometry.coordinates[1]
            guard (-90.0...90.0).contains(lat), (-180.0...180.0).contains(lon) else { return nil }

            let props = feature.properties
            let streetLine = [props.street, props.housenumber]
                .compactMap { $0?.trimmingCharacters(in: .whitespacesAndNewlines) }
                .filter { !$0.isEmpty }
                .joined(separator: " ")
            let rawName = props.name?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            let title = [rawName, streetLine, props.locality, props.district, props.city]
                .compactMap { $0?.trimmingCharacters(in: .whitespacesAndNewlines) }
                .first { !$0.isEmpty } ?? "Location"

            var seen = Set([title])
            var parts: [String] = []
            for candidate in [streetLine, props.locality, props.district, props.city, props.state, props.country] {
                guard let text = candidate?.trimmingCharacters(in: .whitespacesAndNewlines),
                      !text.isEmpty,
                      seen.insert(text).inserted else { continue }
                parts.append(text)
            }
            return SearchedPlace(
                name: title,
                subtitle: parts.joined(separator: ", "),
                latitude: lat,
                longitude: lon
            )
        }
    }

    static func parseNominatimJSON(_ data: Data) -> [SearchedPlace] {
        guard let items = try? JSONDecoder().decode([NominatimItem].self, from: data) else { return [] }
        return items.compactMap { item in
            guard (-90.0...90.0).contains(item.lat), (-180.0...180.0).contains(item.lon) else { return nil }
            let display = item.displayName?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            let rawName = item.name?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            let firstSegment = display.split(separator: ",").first.map {
                $0.trimmingCharacters(in: .whitespacesAndNewlines)
            } ?? ""
            let title = !rawName.isEmpty ? rawName : (!firstSegment.isEmpty ? firstSegment : "Location")
            return SearchedPlace(name: title, subtitle: display, latitude: item.lat, longitude: item.lon)
        }
    }

    private static func fetch(url: URL) async -> Data? {
        var request = URLRequest(url: url, timeoutInterval: 10)
        request.setValue(NavilConstants.httpUserAgent, forHTTPHeaderField: "User-Agent")
        guard let (data, response) = try? await URLSession.shared.data(for: request),
              let status = (response as? HTTPURLResponse)?.statusCode,
              (200...299).contains(status) else {
            return nil
        }
        return data
    }
}
