import Foundation
import ParkCore

private struct HomePreviewCacheEntry: Encodable, Sendable {
    let id: String
    let title: String
    let cover: String?
    let coverBlurred: Bool
    let coverAspect: Double?
    let authors: [String]?
    let mediaKind: String?
    let badge: String?
    let badgeColor: String?
    let uploaded: String?
}

private struct HomePreviewRecord<Item: Sendable>: Sendable {
    let savedAt: Date
    let identity: String
    let items: [Item]
}

extension HomePreviewRecord: Decodable where Item: Decodable {}
extension HomePreviewRecord: Encodable where Item: Encodable {}

// Keep the existing on-disk projection. Decode the entire batch once, away from
// the main actor. A cached preview never supplies a detail or a paging cursor.
actor HomePreviewCache {
    static let shared = HomePreviewCache()
    private let prefix = "hentai-park.home-preview."

    private func key(_ site: String) -> String {
        prefix + site.addingPercentEncoding(withAllowedCharacters: .alphanumerics)!
    }

    func clear(site: String) { UserDefaults.standard.removeObject(forKey: key(site)) }

    func load(site: String, identity: String) -> [SiteWork] {
        guard !Task.isCancelled,
              let data = UserDefaults.standard.data(forKey: key(site)),
              let record = try? JSONDecoder().decode(HomePreviewRecord<SiteWork>.self, from: data),
              record.identity == identity,
              Date().timeIntervalSince(record.savedAt) <= 15 * 60 else { return [] }
        return Array(record.items.prefix(40))
    }

    func save(works: [SiteWork], site: String, identity: String) {
        guard !Task.isCancelled else { return }
        let items = works.prefix(40).map {
            HomePreviewCacheEntry(id: $0.id, title: $0.title, cover: $0.cover,
                coverBlurred: $0.coverBlurred == true, coverAspect: $0.coverAspect, authors: $0.authors,
                mediaKind: $0.mediaKind, badge: $0.badge,
                badgeColor: $0.badgeColor, uploaded: $0.uploaded)
        }
        guard let data = try? JSONEncoder().encode(HomePreviewRecord(savedAt: Date(), identity: identity, items: items)) else { return }
        UserDefaults.standard.set(data, forKey: key(site))
    }
}
