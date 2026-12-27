import ParkCore
import SwiftUI

@MainActor
final class LibraryModel: ObservableObject {
    @Published private(set) var works: [LibraryWork]?
    @Published private(set) var hiddenHistory = Set<LibraryWorkID>()
    @Published private(set) var failed = false
    @Published private(set) var generation = UUID()
    private(set) var historyRevision = 0
    private(set) var session: ProgressSession?
    private var requested = Set<LibraryWorkID>()
    private var full = true
    private var categories = false
    private var history = false

    // Keep the union until the same generation has installed both rows and stats.
    // A cancelled task hands its outstanding IDs to the next generation.
    func invalidate(_ ids: Set<LibraryWorkID>? = nil, categories: Bool = false, history: Bool = false) {
        if let ids, !ids.isEmpty { requested.formUnion(ids) } else { full = true }
        self.categories = self.categories || categories
        self.history = self.history || history
        generation = UUID()
    }

    func refresh(shelf: ShelfOptions) async {
        let current = generation
        failed = false
        do {
            let opened: ProgressSession
            if let session { opened = session }
            else {
                opened = try await ProgressSession.openApplicationLibrary()
                guard generation == current, !Task.isCancelled else { await opened.close(); return }
                session = opened
            }
            let scope = (full || works == nil || requested.isEmpty) ? nil : requested
            let rows: [LibraryWork]
            let hidden: Set<LibraryWorkID>
            if let scope {
                let patch = try await opened.librarySelection(scope)
                try Task.checkCancellation()
                let blocked = try await opened.hiddenHistoryIDs(patch)
                hidden = hiddenHistory.subtracting(scope).union(blocked)
                var byID = Dictionary(uniqueKeysWithValues: patch.map { ($0.libraryID, $0) })
                var merged = (works ?? []).compactMap { row in
                    scope.contains(row.libraryID) ? byID.removeValue(forKey: row.libraryID) : row
                }
                merged += patch.filter { byID[$0.libraryID] != nil }
                // The shared query orders the recent shelf by descending history time.
                if history { merged.sort { ($0.historyMs ?? .min) > ($1.historyMs ?? .min) } }
                rows = merged
            } else {
                rows = try await opened.libraryWorks()
                try Task.checkCancellation()
                hidden = try await opened.hiddenHistoryIDs(rows)
            }
            guard current == generation, !Task.isCancelled else { return }
            await shelf.refresh(opened, affected: scope, categoriesChanged: categories)
            guard current == generation, !Task.isCancelled else { return }
            if history || scope == nil { historyRevision &+= 1 }
            works = rows
            hiddenHistory = hidden
            requested.removeAll()
            full = false
            categories = false
            history = false
        } catch {
            if generation == current && !Task.isCancelled { failed = true }
        }
    }

    func close() {
        invalidate()
        let opened = session
        session = nil
        works = nil
        Task { await opened?.close() }
    }
}

@MainActor struct WindowLibraryRefresh: ViewModifier {
    @ObservedObject var model: LibraryModel
    let shelf: ShelfOptions
    let retry: Int

    func body(content: Content) -> some View {
        content
            .task(id: model.generation) { await model.refresh(shelf: shelf) }
            .onChange(of: retry) { _ in model.invalidate() }
            .onReceive(NotificationCenter.default.publisher(for: .parkDownloadsChanged)) { event in
                model.invalidate(event.object as? Set<LibraryWorkID>)
            }
            .onReceive(NotificationCenter.default.publisher(for: .parkFavoritesChanged)) { event in
                model.invalidate(event.object as? Set<LibraryWorkID>, categories: true)
            }
            .onReceive(NotificationCenter.default.publisher(for: .parkHistoryChanged)) { event in
                model.invalidate(event.object as? Set<LibraryWorkID>, history: true)
            }
            .onDisappear { model.close() }
    }
}

@MainActor final class ShelfOptions: ObservableObject {
    @Published var term = ""
    @Published var category: Int64?
    @Published var grid = true
    @Published var display = ShelfPreferences()
    @Published var stats: [String: FavoriteCardInfo] = [:]
    @Published var categories: [LibraryCategory] = []
    @Published var selected = Set<LibraryWorkID>()
    @Published var editingSelection = false
    @Published var selecting = false
    @Published var failed = false

    func refresh(_ session: ProgressSession, affected: Set<LibraryWorkID>? = nil, categoriesChanged: Bool = false) async {
        do {
            let info = try await session.favoriteStats(affected)
            try Task.checkCancellation()
            let groups = (affected == nil || categoriesChanged) ? try await session.shelfCategories() : nil
            if let affected {
                try Task.checkCancellation()
                var merged = stats
                for key in affected {
                    let uid = key.source + ":" + key.work
                    merged[uid] = info[uid]
                    if info[uid] == nil { selected.remove(key) }
                }
                stats = merged
            } else {
                let prefs = try await session.shelfPreferences()
                let layout = try await session.shelfGrid()
                try Task.checkCancellation()
                stats = info
                display = prefs
                grid = layout
            }
            if let groups { categories = groups }
            failed = false
        } catch { if !Task.isCancelled { failed = true } }
    }

    func rows(_ works: [LibraryWork]) -> [LibraryWork] {
        let sort = display.librarySort, ascending = display.librarySortAsc
        let sources = Set(display.libraryFilterSources)
        let categoryName = categories.first { $0.id == category }?.name
        func info(_ work: LibraryWork) -> FavoriteCardInfo? { stats[work.source + ":" + work.workId] }
        func rank(_ work: LibraryWork) -> Int64 {
            switch sort {
            case "read": return work.historyMs ?? 0
            case "updated": return info(work)?.updated ?? 0
            default: return info(work)?.added ?? 0
            }
        }
        return works.filter { work in
            work.favorite && (term.isEmpty || work.title.localizedCaseInsensitiveContains(term)) &&
                (category == nil || categoryName.map(work.categoryNames.contains) == true) &&
                (display.libraryFilterKind == "all" || work.media == display.libraryFilterKind) &&
                (sources.isEmpty || sources.contains(work.source)) &&
                (!display.libraryFilterUnread || (info(work)?.unread ?? 0) > 0) &&
                (!display.libraryFilterDownloaded || info(work)?.downloaded == true)
        }.sorted { a, b in
            let titles = a.title.localizedStandardCompare(b.title)
            if sort == "title", titles != .orderedSame { return ascending ? titles == .orderedAscending : titles == .orderedDescending }
            if sort != "title", rank(a) != rank(b) { return ascending ? rank(a) < rank(b) : rank(a) > rank(b) }
            if titles != .orderedSame { return titles == .orderedAscending }
            return (a.source, a.workId) < (b.source, b.workId)
        }
    }

    func setSelected(_ id: LibraryWorkID, to value: Bool) {
        guard !editingSelection else { return }
        selecting = true
        if value { selected.insert(id) } else { selected.remove(id) }
    }

    func finishSelection() {
        selecting = false
        selected.removeAll()
    }
}
