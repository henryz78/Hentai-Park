import Foundation

extension ProgressSession {
    public func editStoredFavoriteCategories(_ work: LibraryWork, added: [Int64], removed: [Int64]) async throws {
        try await run { store, _ in try store.editFavoriteCategories(source: work.source, work: work.workId, added: added, removed: removed) }
        await Self.favoritesChanged([work.libraryID])
    }
    public func setStoredFavorite(_ work: LibraryWork, enabled: Bool) async throws {
        try await run { store, _ in try store.setStoredFavorite(source: work.source, work: work.workId, enabled: enabled) }
        await Self.favoritesChanged([work.libraryID])
    }

    /// 历史菜单复用书目快照，避免为判断原站互动额外请求详情。
    public func storedInteractionAvailable(_ work: LibraryWork) async throws -> Bool {
        try await run { store, _ in
            guard let raw = try store.storedWork(source: work.source, work: work.workId) else { return false }
            let item = try JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any]
            return item?["interactionAvailable"] as? Bool != false
        }
    }

    public func storedAuthors(_ work: LibraryWork) async throws -> [String] {
        try await run { store, _ in
            guard let raw = try store.storedWork(source: work.source, work: work.workId) else { return [] }
            let values = try JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String:Any]
            return values?["authors"] as? [String] ?? []
        }
    }

    public func blockHistoryWork(_ work: LibraryWork, author: String? = nil) async throws -> LibraryBlockUndo? {
        try await blockSiteWork(source: work.source, workId: work.workId, title: work.title, author: author)
    }

    public func blockSiteWork(source: String, workId: String, title: String, author: String? = nil) async throws -> LibraryBlockUndo? {
        let undo = try await run { store, _ in
            try AppleContentRules.write {
                try store.blockLibraryItemWithUndo(source: source, work: workId, title: title, author: author)
            }
        }
        if let undo { await Self.blockRulesChanged(id: undo.ruleId(), author: undo.isAuthor()) }
        return undo
    }

    public func undoLibraryBlock(_ undo: LibraryBlockUndo) async throws -> Bool {
        let restored = try await run { store, _ in
            try AppleContentRules.write { try store.undoLibraryBlock(undo: undo) }
        }
        if restored { await Self.blockRulesChanged(id: undo.ruleId(), author: undo.isAuthor()) }
        return restored
    }

    public func workCardHistoryByWork() async throws -> [LibraryWorkID: WorkCardHistory] {
        try await run { store, _ in
            var result = [LibraryWorkID: WorkCardHistory]()
            for entry in try store.workCardHistory() {
                result[LibraryWorkID(source: entry.history.source, work: entry.history.work)] = entry
            }
            return result
        }
    }

    public func workCardStatuses(source: String, works: [String], includeHistory: Bool) async throws -> [String: WorkCardStatus] {
        guard !works.isEmpty else { return [:] }
        return try await run { store, _ in
            var result = [String: WorkCardStatus]()
            for entry in try store.workCardStatuses(source: source, works: works, includeHistory: includeHistory) {
                result[entry.work] = entry
            }
            return result
        }
    }

    public struct StoredCoverDescriptor: Sendable {
        public let address: String
        public let blurred: Bool
        public let coverAspect: Double?
    }

    public func storedCovers(for works: [LibraryWork]) async throws -> [LibraryWorkID: StoredCoverDescriptor] {
        guard !works.isEmpty else { return [:] }
        let targets = works.filter { $0.source != "local" && $0.media != "bundle" }.map { ($0.source, $0.workId) }
        guard !targets.isEmpty else { return [:] }
        return try await run { store, _ in
            var result = [LibraryWorkID: StoredCoverDescriptor]()
            for (source, workId) in targets {
                guard let raw = try? store.storedWork(source: source, work: workId),
                      let row = try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any],
                      let address = row["cover"] as? String, address.utf8.count <= 16384, !address.contains("\\"),
                      !address.unicodeScalars.contains(where: { CharacterSet.controlCharacters.contains($0) || CharacterSet.whitespacesAndNewlines.contains($0) }),
                      let c = URLComponents(string: address), c.scheme?.lowercased() == "https",
                      c.user == nil, c.password == nil, c.host?.isEmpty == false else { continue }
                let rawAspect = (row["coverAspect"] as? NSNumber)?.doubleValue
                let aspect = rawAspect.flatMap { $0.isFinite && $0 > 0 ? $0 : nil }
                result[LibraryWorkID(source: source, work: workId)] = StoredCoverDescriptor(
                    address: address,
                    blurred: row["coverBlurred"] as? Bool == true,
                    coverAspect: aspect
                )
            }
            return result
        }
    }

    public func changeSiteWorkFavorite(
        _ library: SourceLibrary, site: InstalledSite, item: SiteWork,
        favorite: Bool, categories: [Int64]? = nil
    ) async throws -> FavoriteUndo {
        let root = directory
        let undo = try await run { store, request in
            let service = try library.service(directory: root, request: request)
            let raw = try service.sourceManifest(source: site.key, request: request)
            guard let manifest = try JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any],
                  let siteMedia = manifest["type"] as? String,
                  let domain = manifest["category"] as? String
            else { throw SiteReadError.malformed }
            var summary: [String: Any] = [
                "id": item.id,
                "title": item.title,
                "mediaKind": item.mediaKind ?? siteMedia,
                "contentDomain": domain,
            ]
            if let allowed = item.interactionAvailable { summary["interactionAvailable"] = allowed }
            if let cover = item.cover, !cover.isEmpty { summary["cover"] = cover }
            if let aspect = item.coverAspect { summary["coverAspect"] = aspect }
            if let blurred = item.coverBlurred { summary["coverBlurred"] = blurred }
            if let subtitle = item.subtitle, !subtitle.isEmpty { summary["subtitle"] = subtitle }
            if let authors = item.authors, !authors.isEmpty { summary["authors"] = authors }
            if let tags = item.tags, !tags.isEmpty { summary["tags"] = tags }
            if let uploaded = item.uploaded, !uploaded.isEmpty { summary["uploaded"] = uploaded }
            let json = String(decoding: try JSONSerialization.data(withJSONObject: summary), as: UTF8.self)
            return try store.changeFavoriteWithUndo(source: site.key, summary: json, favorite: favorite, categories: categories)
        }
        await Self.favoritesChanged([LibraryWorkID(source: site.key, work: item.id)])
        return undo
    }

    public func undoFavoriteChange(_ undo: FavoriteUndo) async throws -> Bool {
        let restored = try await run { store, _ in try store.undoFavorite(change: undo) }
        if restored {
            await Self.favoritesChanged([LibraryWorkID(source: undo.source, work: undo.work)])
        }
        return restored
    }

    public func hiddenHistoryIDs(_ rows: [LibraryWork]) async throws -> Set<LibraryWorkID> {
        let file = directory.appendingPathComponent("park/settings.json")
        return try await run { store, _ in
            let data: Data
            do { data = try Data(contentsOf: file) } catch let error as CocoaError where error.code == .fileReadNoSuchFile { return [] }
            struct AuthorRule: Decodable { let works: [String] }
            struct Rules: Decodable { let blockedWorks: [String:String]?; let blockedAuthors: [String:AuthorRule]? }
            let rules = try JSONDecoder().decode(Rules.self, from: data)
            guard rules.blockedWorks?.isEmpty == false || rules.blockedAuthors?.isEmpty == false else { return [] }
            var hidden = Set<LibraryWorkID>()
            let authorWorks = Set((rules.blockedAuthors ?? [:]).values.flatMap(\.works))
            for row in rows where row.historyMs != nil {
                let uid = row.source + ":" + row.workId
                if rules.blockedWorks?[uid] != nil || authorWorks.contains(uid) {
                    hidden.insert(row.libraryID)
                } else if let authors = rules.blockedAuthors, !authors.isEmpty,
                          let raw = try store.storedWork(source: row.source, work: row.workId) {
                    let meta = try JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String:Any]
                    let names = meta?["authors"] as? [String] ?? []
                    if names.contains(where: { authors[row.source + ":" + $0.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()] != nil }) {
                        hidden.insert(row.libraryID)
                    }
                }
            }
            return hidden
        }
    }

    public struct SiteFolder: Identifiable, Decodable, Sendable {
        public let id: String
        public let name: String
    }

    public func siteFavoriteFolders(_ library: SourceLibrary, site: InstalledSite,
                                    confirmation: ManualRead? = nil) async throws -> [SiteFolder] {
        guard site.favoriteFolders else { return [] }
        let raw = try await siteRead(library, site: site.key, method: .favoriteFolders,
                                     arguments: "[]", confirmation: confirmation)
        let folders = try JSONDecoder().decode([SiteFolder].self, from: Data(raw.utf8))
        var seen = Set<String>()
        guard folders.allSatisfy({
            !$0.id.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && $0.id.utf8.count <= 512
                && !$0.name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && seen.insert($0.id).inserted
        }) else { throw SiteReadError.malformed }
        return folders
    }

    public func siteFavorites(_ library: SourceLibrary, site: InstalledSite,
                              folder: String?, page: Int, cursor: String?,
                              confirmation: ManualRead? = nil) async throws -> SiteWorkPage {
        guard site.favorites else { throw SourceFailure.Unsupported }
        var options: [String: Any] = ["page": page]
        options["folder"] = folder
        options["cursor"] = cursor
        let arguments = try JSONSerialization.data(withJSONObject: [options])
        let raw = try await siteRead(library, site: site.key, method: .favorites,
                                     arguments: String(decoding: arguments, as: UTF8.self), confirmation: confirmation)
        return try await decodeSitePage(raw, source: site.key, cursor: cursor, strictCursor: true)
    }

    public struct Interaction: Identifiable, Decodable, Sendable {
        public let type: String
        public let value: PluginOptionValue?
        public let canUnset: Bool?
        public var id: String { type }
    }

    public func siteInteractions(_ library: SourceLibrary, work: LibraryWork, change: SitePreference? = nil) async throws -> [Interaction] {
        let root = directory
        return try await run { _, request in
            let response = try library.service(directory: root, request: request).siteInteractions(source: work.source,
                work: work.workId, change: change, request: request)
            return try JSONDecoder().decode([Interaction].self, from: Data(response.utf8))
        }
    }
}

extension ProgressSession {
    public struct TimedMessage: Decodable, Identifiable, Sendable {
        public let id: String
        public let text: String
        public let time: Double
        public let lane: Int
    }

    public func supportsTimedMessages(_ library: SourceLibrary, source: String) async throws -> Bool {
        let root = directory
        return try await run { _, request in
            let raw = try library.service(directory: root, request: request).sourceManifest(source: source, request: request)
            let row = try JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any]
            let caps = row?["capabilities"] as? [String: Any]
            return caps?["danmaku"] as? Bool == true
        }
    }

    public func timedMessages(_ library: SourceLibrary, key: ChapterKey) async throws -> [TimedMessage] {
        struct ResultPage: Decodable { let items: [TimedMessage] }
        let options: [String: Any] = ["episodeId": key.chapterId, "context": [String: String]()]
        let arguments = try JSONSerialization.data(withJSONObject: [key.workId, options] as [Any])
        let raw = try await siteRead(library, site: key.source, method: .danmaku,
                                     arguments: String(decoding: arguments, as: UTF8.self), confirmation: nil)
        return try JSONDecoder().decode(ResultPage.self, from: Data(raw.utf8)).items
    }
}
