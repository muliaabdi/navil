import CoreLocation
import MapKit

enum TomTomSearch {
    private struct Response: Decodable {
        struct Result: Decodable {
            struct Poi: Decodable { let name: String }
            struct Address: Decodable { let freeformAddress: String? }
            struct Position: Decodable { let lat: Double; let lon: Double }
            let poi: Poi?
            let address: Address?
            let position: Position
        }
        let results: [Result]
    }

    private static var apiKey: String {
        let key = Bundle.main.object(forInfoDictionaryKey: "TomTomApiKey") as? String ?? ""
        return key.hasPrefix("$(") ? "" : key
    }

    /// Returns nil when there is no key or the request fails, so the caller can fall back.
    static func search(_ query: String, near: CLLocationCoordinate2D?) async -> [MKMapItem]? {
        let key = apiKey
        let allowed = CharacterSet.alphanumerics
        guard !key.isEmpty,
              let encoded = query.addingPercentEncoding(withAllowedCharacters: allowed),
              var components = URLComponents(string: "https://api.tomtom.com/search/2/search/\(encoded).json")
        else { return nil }
        var items = [URLQueryItem(name: "key", value: key), URLQueryItem(name: "limit", value: "8")]
        if let near {
            items.append(URLQueryItem(name: "lat", value: String(near.latitude)))
            items.append(URLQueryItem(name: "lon", value: String(near.longitude)))
        }
        components.queryItems = items
        guard let url = components.url,
              let (data, response) = try? await URLSession.shared.data(from: url),
              (response as? HTTPURLResponse)?.statusCode == 200,
              let decoded = try? JSONDecoder().decode(Response.self, from: data)
        else { return nil }

        return decoded.results.map { result in
            let coordinate = CLLocationCoordinate2D(latitude: result.position.lat, longitude: result.position.lon)
            let address = result.address?.freeformAddress
            let placemark = MKPlacemark(coordinate: coordinate, addressDictionary: address.map { ["Street": $0] })
            let item = MKMapItem(placemark: placemark)
            item.name = result.poi?.name ?? address
            return item
        }
    }
}
