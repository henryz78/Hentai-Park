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

    func clearAll() {
        let defaults = UserDefaults.standard
        for name in defaults.dictionaryRepresentation().keys where name.hasPrefix(prefix) {
            defaults.removeObject(forKey: name)
        }
    }

    func clear(site: String) { UserDefaults.standard.removeObject(forKey: key(site)) }

    func load(site: String, identity: String) -> [SiteWork] {
        guard !Task.isCancelled,
              let data = UserDefaults.standard.data(forKey: key(site)),
              data.count <= 1_048_576,
              let record = try? JSONDecoder().decode(HomePreviewRecord<SiteWork>.self, from: data),
              record.identity == identity,
              (0...900).contains(Date().timeIntervalSince(record.savedAt)),
              record.items.count <= 40,
              record.items.allSatisfy({ !$0.id.isEmpty }),
              Set(record.items.map { $0.id }).count == record.items.count else { return [] }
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
        guard let data = try? JSONEncoder().encode(HomePreviewRecord(savedAt: Date(), identity: identity, items: items)),
              data.count <= 1_048_576 else { clear(site: site); return }
        UserDefaults.standard.set(data, forKey: key(site))
    }
}
