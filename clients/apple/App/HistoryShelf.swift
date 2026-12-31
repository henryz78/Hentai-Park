import ParkCore
import SwiftUI

@MainActor struct HistoryRowMenu: ViewModifier {
    @Environment(\.windowToasts) private var toasts
    let enabled: Bool
    let work: LibraryWork
    let session: ProgressSession?
    let offersInteractions: Bool
    let tr: (String) -> String
    let detail: () -> Void
    @State private var removal: LibraryWork?
    @State private var historyChanged = false
    @State private var categories = false
    @State private var authors = false
    @State private var interactions = false
    @State private var allowsInteraction = false
    @State private var failed = false
    @State private var busy = false
    @ViewBuilder func body(content: Content) -> some View {
        if enabled, let session {
            content.contextMenu {
                Button(tr("详情"), action: detail)
                if offersInteractions && allowsInteraction { Button(tr("原站互动")) { interactions = true } }
                Button(tr(work.favorite ? "取消应用内收藏" : "应用内收藏")) {
                    run { try await session.setStoredFavorite(work, enabled: !work.favorite) }
                }
                if work.favorite { Button(tr("设置分类")) { categories = true } }
                Button(tr("屏蔽作品")) {
                    let epoch = toasts?.epoch
                    run {
                        let undo = try await session.blockHistoryWork(work)
                        guard epoch == toasts?.epoch else { return }
                        toasts?.offerBlock(undo, work: work.libraryID, title: work.title, session: session, tr: tr)
                    }
                }
                Button(tr("屏蔽作者")) { authors = true }
                Button(tr("移除记录"), role: .destructive) { removal = work }
            }.disabled(busy)
            .task(id: offersInteractions) {
                guard offersInteractions else { return }
                do { allowsInteraction = try await session.storedInteractionAvailable(work) }
                catch { if !Task.isCancelled { failed = true } }
            }
            .alert(tr("移除记录"), isPresented: Binding(get: { removal != nil }, set: { if !$0 { removal = nil } }),
                   presenting: removal) { snapshot in
                Button(tr("取消"), role: .cancel) {}
                Button(tr("移除记录"), role: .destructive) {
                    guard HistoryVisible.unchanged([snapshot], current: [work]) else {
                        historyChanged = true
                        return
                    }
                    run {
                        do { try await session.removeHistory([snapshot]) }
                        catch StorageError.Conflict { historyChanged = true }
                    }
                }
            } message: { snapshot in
                Text(HistoryVisible.removalLabel(snapshot) + "\n" + tr("从继续阅读与历史中移除，章节的已读状态会保留。"))
            }
            .alert(tr("历史记录已变化，本次未删除。请核对后重试。"), isPresented: $historyChanged) { Button(tr("确定")) {} }
            .alert(tr("操作失败，请重试"), isPresented: $failed) { Button(tr("确定")) {} }
            .parkSheet(isPresented: $categories) { DownloadCategorySheet(work: work, session: session, tr: tr, favoriteOnly: true) }
            .parkSheet(isPresented: $authors) { HistoryAuthors(work: work,session: session,tr: tr) }
            .parkSheet(isPresented: $interactions) {
                if let library = InstalledSources.library { HistorySiteInteractions(work: work,session: session,library: library,tr: tr) }
            }
        } else { content }
    }
    private func run(_ action: @escaping () async throws -> Void) {
        guard !busy else { return }
        busy = true
        Task {
            defer { busy = false }
            do { try await action() } catch { failed = true }
        }
    }
}

@MainActor private struct HistoryAuthors: View {
    @Environment(\.windowToasts) private var toasts
    let work: LibraryWork
    let session: ProgressSession
    let tr: (String)->String
    @Environment(\.dismiss) private var dismiss
    @StateObject private var prompt = SitePrompt()
    @State private var authors: [String]?
    @State private var chosen: String?
    @State private var failed = false
    @State private var busy = false
    @State private var revision = 0
    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(tr("屏蔽作者")).font(.headline)
            Text(work.title)
            if let authors {
                if authors.isEmpty { Text(tr("本站未提供作者信息")) }
                else {
                    Picker(tr("作者"), selection: $chosen) {
                        ForEach(authors,id: \.self) { Text($0).tag(Optional($0)) }
                    }
                }
            } else if !failed { ProgressView() }
            if failed { Button(tr("操作失败，请重试")) { revision += 1 } }
            HStack {
                Button(tr("取消")) { dismiss() }.keyboardShortcut(.cancelAction)
                Spacer()
                Button(tr("确定")) {
                    guard let chosen, !busy else { return }
                    let epoch = toasts?.epoch
                    busy = true
                    Task {
                        defer { busy = false }
                        do {
                            let undo = try await session.blockHistoryWork(work, author: chosen)
                            guard epoch == toasts?.epoch else { return }
                            toasts?.offerBlock(undo, work: work.libraryID, title: chosen, session: session, tr: tr)
                            dismiss()
                        } catch { if epoch == toasts?.epoch { failed = true } }
                    }
                }.keyboardShortcut(.defaultAction).disabled(chosen == nil)
            }
        }.padding().disabled(busy).interactiveDismissDisabled(busy)
        .task(id: revision) {
            failed = false
            do {
                var values = try await session.storedAuthors(work)
                if values.isEmpty, let library = InstalledSources.library,
                   let site = try await session.installedSites(library).first(where: { $0.key == work.source }), site.detail {
                    let item = try await prompt.perform { try await session.siteDetail(library,site:work.source,id:work.workId,confirmation:$0) }
                    values = item.authors ?? []
                }
                try Task.checkCancellation()
                var seen = Set<String>()
                authors = values.map { $0.trimmingCharacters(in:.whitespacesAndNewlines) }.filter { !$0.isEmpty && seen.insert($0).inserted }
                chosen = authors?.first
            } catch { if !Task.isCancelled { failed = true } }
        }.siteConfirmation(prompt,tr:tr)
    }
}

private extension Notification.Name {
    static let parkSiteFavoriteChanged = Notification.Name("ParkSiteFavoriteChanged")
}

// 两个入口共用同一条规则。未声明 canUnset 的旧插件仍可取消收藏。
private enum SiteFavoriteState: Equatable {
    case loading, signedOut, failed, unsaved, removable, readOnly

    init(_ item: ProgressSession.Interaction?) {
        guard let item, item.type == "favorite", case .flag(let saved) = item.value else {
            self = .failed
            return
        }
        self = saved ? (item.canUnset == false ? .readOnly : .removable) : .unsaved
    }

    var saved: Bool { self == .removable || self == .readOnly }

    func allows(_ change: SitePreference) -> Bool {
        switch change {
        case .favorite(let enabled): return enabled ? self == .unsaved : self == .removable
        case .favoriteIn: return self == .unsaved || saved
        default: return false
        }
    }
}

@MainActor struct SiteFavoriteButton: View {
    let work: LibraryWork
    let site: InstalledSite
    let session: ProgressSession
    let library: SourceLibrary
    let tr: (String) -> String
    let login: () -> Void

    @State private var state = SiteFavoriteState.loading
    @State private var revision = 0
    @State private var writing = false
    @State private var confirming = false
    @State private var folders: [ProgressSession.SiteFolder] = []
    @State private var choosing = false
    @StateObject private var prompt = SitePrompt()

    var body: some View {
        Button {
            guard !writing else { return }
            switch state {
            case .signedOut: login()
            case .failed: reload()
            case .unsaved where site.favoriteTarget:
                let epoch = revision
                state = .loading
                Task { await chooseFolder(epoch: epoch) }
            case .unsaved, .removable: confirming = true
            case .readOnly, .loading: break
            }
        } label: {
            if writing || state == .loading {
                HStack { ProgressView().controlSize(.small); Text(tr("站点收藏")) }
            } else if state == .signedOut {
                Label(tr("站点收藏") + " · " + tr("去登录"), systemImage: "person.crop.circle")
            } else if state == .failed {
                Label(tr("站点收藏") + " · " + tr("重试"), systemImage: "arrow.clockwise")
            } else if state == .readOnly {
                Label(tr("原站收藏") + " · " + tr("已收藏"), systemImage: "heart.fill")
            } else {
                Label(tr(state == .removable ? "取消原站收藏" : "站点收藏"),
                      systemImage: state.saved ? "heart.fill" : "heart")
            }
        }
        .disabled(writing || state == .loading || state == .readOnly)
        .confirmationDialog(tr(state.saved ? "取消原站收藏" : "原站收藏"), isPresented: $confirming, titleVisibility: .visible) {
            if state == .removable {
                Button(tr("取消原站收藏"), role: .destructive) { update(.favorite(enabled: false)) }
            } else if state == .unsaved {
                Button(tr("原站收藏")) { update(.favorite(enabled: true)) }
            }
            Button(tr("取消"), role: .cancel) {}
        } message: { Text((site.name ?? site.key) + " · " + work.title) }
        .confirmationDialog(tr("选择原站收藏夹"), isPresented: $choosing, titleVisibility: .visible) {
            Button(tr("默认")) { update(.favorite(enabled: true)) }
            ForEach(folders) { folder in
                Button(folder.name) { update(.favoriteIn(folder: folder.id)) }
            }
            Button(tr("取消"), role: .cancel) {}
        }
        .siteConfirmation(prompt, tr: tr)
        .task(id: revision) { if !writing { await perform(nil, epoch: revision) } }
        .onReceive(NotificationCenter.default.publisher(for: .parkSiteAccountChanged)) { event in
            if event.object as? String == work.source { reload() }
        }
        .onReceive(NotificationCenter.default.publisher(for: .parkSiteFavoriteChanged)) { event in
            if event.object as? LibraryWorkID == work.libraryID, !writing { reload() }
        }
    }

    private func reload() {
        confirming = false
        choosing = false
        folders = []
        state = .loading
        revision += 1
    }

    private func chooseFolder(epoch: Int) async {
        guard epoch == revision else { return }
        do {
            let result = try await prompt.perform {
                try await session.siteFavoriteFolders(library, site: site, confirmation: $0)
            }
            guard epoch == revision else { return }
            folders = result
            state = .unsaved
            choosing = true
        } catch {
            guard epoch == revision else { return }
            if case SourceFailure.LoginRequired = error { state = .signedOut }
            else { state = .failed }
        }
    }

    private func update(_ change: SitePreference) {
        guard !writing, state.allows(change) else { return }
        let epoch = revision
        writing = true
        Task { await perform(change, epoch: epoch) }
    }

    private func perform(_ change: SitePreference?, epoch: Int) async {
        defer {
            if change != nil {
                writing = false
                if epoch != revision { reload() }
            }
        }
        guard epoch == revision, !Task.isCancelled else { return }
        if let change, !state.allows(change) { return }
        do {
            let rows = try await session.siteInteractions(library, work: work, change: change)
            guard !Task.isCancelled, epoch == revision else { return }
            state = SiteFavoriteState(rows.first { $0.type == "favorite" })
            guard state != .failed else { return }
            if change != nil {
                NotificationCenter.default.post(name: .parkSiteFavoriteChanged, object: work.libraryID,
                                                userInfo: ["source": work.source])
            }
        } catch {
            guard !Task.isCancelled, epoch == revision else { return }
            if case SourceFailure.LoginRequired = error { state = .signedOut }
            else { state = .failed }
        }
    }
}

@MainActor struct HistorySiteInteractions: View {
    @StateObject private var prompt = SitePrompt()
    let work: LibraryWork
    let session: ProgressSession
    let library: SourceLibrary
    let tr: (String)->String
    @Environment(\.dismiss) private var dismiss
    @State private var interactions: [ProgressSession.Interaction]?
    @State private var error: String?
    @State private var busy = false
    @State private var rating = 3.0
    @State private var siteName = ""
    @State private var pendingChange: SitePreference?
    @State private var pendingLabel = ""
    @State private var confirmingChange = false
    @State private var target: InstalledSite?
    @State private var folders: [ProgressSession.SiteFolder] = []
    @State private var choosing = false
    @State private var folderError = false
    @State private var reload = 0
    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(tr("原站互动")).font(.headline)
            Text((siteName.isEmpty ? work.source : siteName) + " · " + work.title)
            Text(tr("使用当前登录账号，保存到原站用于表达喜好")).font(.footnote)
            if let interactions {
                ForEach(interactions) { item in
                    if item.type == "rating" {
                        Stepper(value:$rating,in:0.5...5,step:0.5) { Text(tr("原站评分") + " · " + String(rating)) }
                        Button(tr("原站评分")) {
                            propose(.rating(stars: rating), label: tr("原站评分") + " · " + String(rating))
                        }
                    } else if item.type == "favorite", let target {
                        let favorite = SiteFavoriteState(item)
                        Button { choosing = true } label: {
                            Label(tr("原站收藏"), systemImage: favorite.saved ? "heart.fill" : "heart")
                        }
                            .confirmationDialog(tr("选择原站收藏夹"), isPresented: $choosing, titleVisibility: .visible) {
                                if favorite == .unsaved {
                                    Button(tr("默认")) { update(.favorite(enabled: true)) }
                                }
                                ForEach(folders) { folder in
                                    Button(folder.name) { update(.favoriteIn(folder: folder.id)) }
                                }
                                if favorite == .removable {
                                    Button(tr("取消原站收藏"), role: .destructive) { update(.favorite(enabled: false)) }
                                }
                                Button(tr("取消"), role: .cancel) {}
                            }
                            .task(id: reload) {
                                folderError = false
                                do {
                                    let response = try await prompt.perform {
                                        try await session.siteFavoriteFolders(library, site: target, confirmation: $0)
                                    }
                                    try Task.checkCancellation()
                                    folders = response
                                } catch { if !Task.isCancelled { folderError = true } }
                            }
                            .disabled(folders.isEmpty && favorite == .readOnly)
                        if folderError {
                            Button(tr("操作失败，请重试")) { reload += 1 }
                        }
                    } else {
                        let active = item.value == .flag(true)
                        Toggle(tr(item.type == "like" ? "原站点赞" : "原站收藏"), isOn: Binding(get: { active },set: { on in
                            if item.type == "like" {
                                propose(.like(enabled: on), label: tr(on ? "原站点赞" : "取消点赞"))
                            } else {
                                propose(.favorite(enabled: on), label: tr(on ? "原站收藏" : "取消原站收藏"))
                            }
                        })).disabled(item.type == "favorite" ? SiteFavoriteState(item) == .readOnly : active && item.canUnset == false)
                    }
                }
            } else if error == nil { ProgressView() }
            if let error {
                Text(tr(error))
                if error != "本站未提供原站互动" { Button(tr("重试")) { reload += 1 } }
            }
            Button(tr("完成")) { dismiss() }.keyboardShortcut(.cancelAction)
        }.padding().disabled(busy).interactiveDismissDisabled(busy)
        .task(id: reload) { await perform(nil) }
        .confirmationDialog(pendingLabel, isPresented: $confirmingChange, titleVisibility: .visible) {
            Button(tr("确定")) {
                if let change = pendingChange { update(change) }
                pendingChange = nil
            }
            Button(tr("取消"), role: .cancel) { pendingChange = nil }
        } message: { Text((siteName.isEmpty ? work.source : siteName) + " · " + work.title) }
        .siteConfirmation(prompt, tr: tr)
        .onReceive(NotificationCenter.default.publisher(for: .parkSiteAccountChanged)) { event in
            if event.object as? String == work.source {
                interactions = nil
                choosing = false
                folders = []
                dismiss()
            }
        }
    }
    private func propose(_ change: SitePreference, label: String) {
        guard !busy else { return }
        pendingChange = change
        pendingLabel = label
        confirmingChange = true
    }
    private func update(_ change: SitePreference) { guard !busy else { return }; Task { await perform(change) } }
    private func perform(_ change: SitePreference?) async {
        guard !busy else { return }
        if let change {
            switch change {
            case .favorite, .favoriteIn:
                let favorite = SiteFavoriteState(interactions?.first { $0.type == "favorite" })
                guard favorite.allows(change) else { return }
            default: break
            }
        }
        busy = true; error = nil
        defer { busy = false }
        do {
            if change == nil {
                let sites = try await session.installedSites(library)
                let site = sites.first { $0.key == work.source }
                siteName = site?.name ?? work.source
                target = site?.favoriteTarget == true ? site : nil
            }
            let next = try await session.siteInteractions(library,work:work,change:change)
            try Task.checkCancellation()
            interactions = next
            if let change {
                switch change {
                case .favorite, .favoriteIn:
                    NotificationCenter.default.post(name: .parkSiteFavoriteChanged, object: work.libraryID,
                                                    userInfo: ["source": work.source])
                default: break
                }
            }
            if case .number(let value) = next.first(where: { $0.type == "rating" })?.value { rating = NSDecimalNumber(decimal:value).doubleValue }
        } catch SourceFailure.Unsupported { self.error = "本站未提供原站互动" }
        catch SourceFailure.LoginRequired {
            folders = []
            interactions = nil
            self.error = "登录后可使用原站收藏"
        }
        catch { if !Task.isCancelled { self.error = "操作失败，请重试" } }
    }
}

@MainActor struct SiteFavoritesShelf: View {
    @StateObject private var prompt = SitePrompt()
    let session: ProgressSession
    let library: SourceLibrary
    let site: InstalledSite
    let locale: String
    let incognito: Bool
    let tr: (String) -> String
    @ObservedObject var options: ShelfOptions
    @ObservedObject var origin: ShelfSources
    @ObservedObject var visit: SiteShelfVisit
    let width: CGFloat
    @State private var resumeID: String?
    @State private var locating = false
    @State private var missingPosition = false
    @State private var refreshFolders = true
    @State private var folders: [ProgressSession.SiteFolder] = []
    private var folder: String? { visit.folder }
    @State private var items: [SiteWork] = []
    @State private var selected: SiteWork?
    @State private var page = 0
    @State private var cursor: String?
    @State private var next = false
    @State private var revision = 0
    @State private var append = false
    @State private var loading = true
    @State private var error: String?
    @State private var login = false
    @StateObject private var translationPage = TranslationPage()

    private var visible: [SiteWork] {
        let term = origin.query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !term.isEmpty else { return items }
        return items.filter {
            $0.title.localizedCaseInsensitiveContains(term) ||
                $0.subtitle?.localizedCaseInsensitiveContains(term) == true
        }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: ParkGap.s) {
            if site.favoriteFolders {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: ParkGap.s) {
                        ParkFilterPill(label: tr("全部收藏"), selected: folder == nil) {
                            chooseFolder(nil)
                        }
                        ForEach(folders) { entry in
                            ParkFilterPill(label: entry.name, selected: folder == entry.id) {
                                chooseFolder(entry.id)
                            }
                        }
                    }
                    .padding(.horizontal, ParkGap.page)
                }
            }
            ScrollView {
                let matches = visible
                positionActions
                results(matches)
                if !locating { footer(empty: matches.isEmpty) }
            }
            .restoringSiteFavorites(visit, enabled: !incognito && !items.isEmpty && resumeID == nil)
            .id(folder)
            .id(origin.query)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
        .onChange(of: origin.refresh) { _ in request() }
        .onChange(of: origin.query) { _ in cancelPosition() }
        .parkSheet(item: $selected) { work in
            SiteDetails(session: session, library: library, site: site, workId: work.id, preview: work,
                        locale: locale, incognito: incognito, tr: tr, close: { selected = nil })
        }
        .parkSheet(isPresented: $login) {
            SiteSettingsPage(session: session, library: library, site: site, locale: locale,
                             tr: tr, signedIn: { login = false })
        }
        .onReceive(NotificationCenter.default.publisher(for: .parkSiteFavoriteChanged)) { event in
            if event.userInfo?["source"] as? String == site.key { request() }
        }
        .onReceive(NotificationCenter.default.publisher(for: .parkSiteAccountChanged)) { event in
            guard event.object as? String == site.key else { return }
            // The window replaces the visit even if this shelf is offscreen.
            selected = nil
            folders = []
            clearPage()
            revision += 1
            loading = false
        }
        .task(id: revision) { if loading { await load() } }
        .siteConfirmation(prompt, tr: tr)
    }

    @ViewBuilder private func results(_ matches: [SiteWork]) -> some View {
        if !matches.isEmpty {
            ShelfLayout(options: options, containerWidth: width) {
                ForEach(matches) { item in
                    Button { selected = item } label: {
                        ParkResultPreview(session: session, site: site, item: item, tr: tr,
                                          gridAspect: options.grid ? ParkAspect.portrait : nil) {
                            RemoteText(original: item.title, dictionary: nil, session: session,
                                       library: library, locale: locale, page: translationPage)
                                .frame(maxWidth: .infinity, minHeight: options.grid ? 36 : 0, alignment: .topLeading)
                        }
                        .padding(.vertical, options.grid ? 0 : ParkGap.s)
                        .contentShape(Rectangle())
                    }.buttonStyle(.plain)
                    .id(item.id)
                    .background(LibraryRowMarker(area: .siteFavorites, section: item.id))
                    if !options.grid { Divider() }
                }
            }
        }
    }

    @ViewBuilder private var positionActions: some View {
        if resumeID != nil && (!loading || locating) {
            VStack(spacing: ParkGap.s) {
                if locating && loading {
                    ProgressView(tr("正在查找上次浏览的作品 · 第 {value0} 页")
                        .replacingOccurrences(of: "{value0}", with: String(page + 1)))
                    Button(tr("停止")) { cancelPosition() }
                } else {
                    if locating, let error { Text(tr(error)) }
                    Button(tr("查找上次浏览的作品（最多再加载 5 页）")) {
                        request(append: true, locating: true)
                    }
                    Button(tr("取消")) { cancelPosition() }
                }
            }
            .frame(maxWidth: .infinity)
            .padding(ParkGap.m)
        } else if missingPosition {
            Text(tr("未找到上次浏览的作品，已保留加载的收藏"))
                .foregroundColor(.secondary)
                .padding(ParkGap.m)
        }
    }

    private func footer(empty: Bool) -> some View {
        VStack(spacing: ParkGap.m) {
            if loading {
                ProgressView()
            } else if let error {
                Text(tr(error))
                if error == "登录后可使用原站收藏" {
                    Button(tr("去登录")) { login = true }
                }
                Button(tr("重试")) { request(append: append) }
            } else {
                if empty {
                    ParkEmptyStateView(icon: "heart", title: tr(items.isEmpty ? "暂无内容" : "没有符合条件的作品"))
                }
                if next { Button(tr("加载更多")) { request(append: true) } }
            }
        }
        .frame(maxWidth: .infinity)
        .padding(.vertical, ParkGap.l)
    }

    private func chooseFolder(_ id: String?) {
        guard folder != id else { return }
        visit.choose(id)
        clearPage()
        request(refreshFolders: false)
    }

    private func cancelPosition() {
        if locating && loading {
            revision += 1
            loading = false
        }
        if locating { error = nil }
        if resumeID != nil { visit.filterChanged() }
        resumeID = nil
        locating = false
        missingPosition = false
    }

    private func clearPage() {
        cancelPosition()
        items = []
        page = 0
        next = false
        cursor = nil
    }

    private func request(append: Bool = false, refreshFolders: Bool = true, locating: Bool = false) {
        if locating {
            guard append, !loading, next, let resumeID, resumeID == visit.previousWork,
                  !incognito, origin.visit === visit else { return }
        } else if resumeID != nil || missingPosition { cancelPosition() }
        self.locating = locating
        self.refreshFolders = refreshFolders
        self.append = append
        loading = true
        error = nil
        revision += 1
    }

    private func load() async {
        let epoch = revision
        guard origin.visit === visit, origin.selected == site.key else { return }
        if !site.favoriteFolders { visit.choose(nil) }
        defer { if epoch == revision && !Task.isCancelled { loading = false } }
        do {
            if !append && refreshFolders && site.favoriteFolders {
                let result = try await prompt.perform {
                    try await session.siteFavoriteFolders(library, site: site, confirmation: $0)
                }
                guard origin.visit === visit, epoch == revision, !Task.isCancelled else { return }
                folders = result
                let previous = folder
                visit.reconcile(result.map(\.id))
                if folder != previous { clearPage() }
            }
            // A return visit only loads page one. Search later pages solely on
            // request, using fresh cursors and a bounded number of round trips.
            let current = folder
            let target = locating ? resumeID : (page == 0 && !incognito ? visit.previousWork : nil)
            for _ in 0..<(locating ? 5 : 1) {
                let number = append ? page + 1 : 1
                let nextCursor = append ? cursor : nil
                let result = try await prompt.perform { confirmation in
                    guard origin.visit === visit, epoch == revision, !Task.isCancelled, current == folder,
                          !locating || (target != nil && target == visit.previousWork) else { throw CancellationError() }
                    return try await session.siteFavorites(library, site: site, folder: current,
                                                           page: number, cursor: nextCursor, confirmation: confirmation)
                }
                guard origin.visit === visit, epoch == revision, !Task.isCancelled, current == folder else { return }
                if locating && target != visit.previousWork { cancelPosition(); return }
                var merged = append ? items : []
                var seen = Set(merged.map(\.id))
                let previousCount = seen.count
                merged.append(contentsOf: result.items.filter { seen.insert($0.id).inserted })
                items = merged
                cursor = result.cursor
                next = result.hasNext
                page = number
                guard let target, target == visit.previousWork else { break }
                if seen.contains(target) || !next {
                    if !visible.contains(where: { $0.id == target }) {
                        visit.filterChanged()
                        missingPosition = true
                    }
                    resumeID = nil
                    break
                }
                resumeID = target
                if seen.count == previousCount { break }
            }
            locating = false
        } catch {
            guard origin.visit === visit, epoch == revision, !Task.isCancelled else { return }
            if case SourceFailure.LoginRequired = error {
                clearPage()
                folders = []
                visit.choose(nil)
                visit.filterChanged()
                origin.query = ""
                append = false
                self.error = "登录后可使用原站收藏"
            } else { self.error = "站点加载失败，请重试" }
        }
    }
}

enum HistoryVisible {
    static func removalLabel(_ work: LibraryWork) -> String {
        [work.title, work.source, work.libraryID.work].joined(separator: " · ")
    }
    static func removalPreview(_ snapshot: [LibraryWork]) -> String {
        var lines = snapshot.prefix(3).map(removalLabel)
        if snapshot.count > 3 { lines.append("…") }
        return lines.joined(separator: "\n")
    }
    static func filter(_ works: [LibraryWork], source: String?, query: String) -> [LibraryWork] {
        let term = query.trimmingCharacters(in: .whitespacesAndNewlines)
        return works.filter { (source == nil || $0.source == source) && (term.isEmpty || $0.title.localizedCaseInsensitiveContains(term)) }
    }
    static func canClear(query: String) -> Bool {
        query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }
    static func unchanged(_ snapshot: [LibraryWork], current: [LibraryWork]) -> Bool {
        guard !snapshot.isEmpty, snapshot.count == current.count else { return false }
        var times = [LibraryWorkID: Int64]()
        for work in current {
            guard let time = work.historyMs, times.updateValue(time, forKey: work.libraryID) == nil else { return false }
        }
        return snapshot.allSatisfy { work in
            guard let time = work.historyMs else { return false }
            return times.removeValue(forKey: work.libraryID) == time
        }
    }
    static func all(_ ids: Set<LibraryWorkID>, selected: Set<LibraryWorkID>) -> Bool {
        !ids.isEmpty && ids.isSubset(of: selected)
    }
    static func toggleAll(_ ids: Set<LibraryWorkID>, selected: Set<LibraryWorkID>) -> Set<LibraryWorkID> {
        all(ids, selected: selected) ? [] : ids
    }
}

@MainActor struct HistoryShelf: View {
    enum Scope: Hashable, Identifiable {
        case all, domain(String)
        var id: Self { self }
    }
    let session: ProgressSession
    let locale: String
    let incognito: Bool
    let tr: (String) -> String
    let resume: (LibraryWork, String) -> Void
    @Environment(\.dismiss) private var dismiss
    @Environment(\.sizeCategory) private var textSize
    @Environment(\.colorScheme) private var scheme
    @ObservedObject private var model: LibraryModel
    private var works: [LibraryWork] { (model.works ?? []).filter { $0.historyMs != nil } }
    @State private var positions = [LibraryWorkID: HistoryPosition]()
    @State private var scope: Scope
    @State private var source: String?
    @State private var sourceDomains = [String: String]()
    @State private var query = ""
    @State private var grid = false
    @State private var loading = true
    @State private var failed = false
    @State private var busy = false
    @State private var selecting = false
    @State private var selected = Set<LibraryWorkID>()
    @State private var target: LibraryWork?
    private enum RemovalScope { case single, selection, all }
    @State private var removalScope: RemovalScope = .all
    @State private var needsReview = false
    @State private var removal = [LibraryWork]()
    @State private var confirming = false
    @State private var revision = 0

    init(session: ProgressSession, model: LibraryModel, locale: String, incognito: Bool, tr: @escaping (String) -> String,
         scope: Scope = .all, resume: @escaping (LibraryWork, String) -> Void) {
        self.session = session
        self.model = model
        self.locale = locale
        self.incognito = incognito
        self.tr = tr
        self._scope = State(initialValue: scope)
        self.resume = resume
    }

    private func domain(_ work: LibraryWork) -> String? {
        sourceDomains[work.source] ?? appleCategoryOptions.first(where: { $0.id == work.contentDomain })?.id
    }

    private var domainWorks: [LibraryWork] {
        works.filter { work in
            switch scope {
            case .all: return true
            case .domain(let domain): return self.domain(work) == domain
            }
        }
    }

    private var scopeTitle: String {
        switch scope {
        case .all: return tr("全部域")
        case .domain(let id): return tr(appleCategoryOptions.first { $0.id == id }?.label ?? id)
        }
    }

    private var filtered: Bool {
        scope != .all || source != nil || !HistoryVisible.canClear(query: query)
    }

    private var visible: [LibraryWork] {
        HistoryVisible.filter(domainWorks, source: source, query: query)
    }

    private func clearSelection() {
        selected.removeAll()
        selecting = false
    }

    private func mark(_ work: LibraryWork) {
        selecting = true
        if !selected.insert(work.libraryID).inserted { selected.remove(work.libraryID) }
    }

    private func propose(_ rows: [LibraryWork], scope: RemovalScope) {
        guard !rows.isEmpty else { return }
        needsReview = false
        removalScope = scope
        removal = rows
        confirming = true
    }

    var body: some View {
        Group {
            if let work = target {
                StoredSiteDetails(session: session, source: work.source, workId: work.workId, title: work.title,
                                  locale: locale, incognito: incognito, tr: tr, back: { target = nil })
            } else {
                VStack(alignment: .leading, spacing: 12) {
                    ParkSubpageHeader(title: tr("浏览历史"), backLabel: tr("返回"), back: { if selecting { clearSelection() } else { dismiss() } }) {
                        if selecting {
                            let ids = Set(visible.map(\.libraryID))
                            let complete = HistoryVisible.all(ids, selected: selected)
                            Button(tr(complete ? "取消全选" : "全选")) {
                                selected = HistoryVisible.toggleAll(ids, selected: selected)
                            }.buttonStyle(.borderless).disabled(ids.isEmpty)
                            let count = selected.intersection(ids).count
                            Button(tr("删除") + " · " + String(count), role: .destructive) {
                                propose(visible.filter { selected.contains($0.libraryID) }, scope: .selection)
                            }
                            .buttonStyle(ParkGlassPillButtonStyle())
                            .disabled(count == 0)
                        } else {
                            Menu {
                                Button(tr("批量选择")) { selecting = true }.disabled(visible.isEmpty)
                                Button(tr(grid ? "切换为列表" : "切换为网格")) {
                                    busy = true
                                    Task {
                                        defer { busy = false }
                                        do { try await session.setHistoryGrid(!grid); grid.toggle() }
                                        catch { failed = true }
                                    }
                                }
                                if HistoryVisible.canClear(query: query), !visible.isEmpty {
                                    Button(tr("清空历史") + " · " + String(visible.count), role: .destructive) {
                                        propose(visible, scope: .all)
                                    }
                                }
                            } label: {
                                Image(systemName: "ellipsis")
                            }
                            .accessibilityLabel(Text(tr("更多")))
                            .buttonStyle(ParkCircleGlassButtonStyle())
                        }
                    }
                    .padding(.horizontal, -16)
                    ParkSearchCapsule(text: $query, placeholder: tr("搜索历史"), clearLabel: tr("清空")) {}
                    HStack(spacing: 10) {
                        Picker(tr("内容范围"), selection: $scope) {
                            Text(tr("全部域")).tag(Scope.all)
                            ForEach(appleCategoryOptions.filter { option in
                                scope == .domain(option.id) || works.contains { domain($0) == option.id }
                            }) { option in
                                Text(tr(option.label)).tag(Scope.domain(option.id))
                            }
                        }.pickerStyle(.menu).onChange(of: scope) { _ in source = nil; clearSelection() }
                        Picker(tr("站点"), selection: $source) {
                            Text(tr("全部站点")).tag(String?.none)
                            ForEach(Array(Set(domainWorks.map(\.source))).sorted(), id: \.self) { key in
                                Text(key).tag(Optional(key))
                            }
                        }.pickerStyle(.menu).onChange(of: source) { _ in clearSelection() }
                        Spacer()
                    }
                    if failed { Button(tr("操作失败，请重试")) { revision += 1 }.buttonStyle(ParkGlassPillButtonStyle()) }
                    if needsReview { Text(tr("历史记录已变化，本次未删除。请核对后重试。")).font(.callout) }
                    if loading { ProgressView().frame(maxWidth: .infinity, maxHeight: .infinity) }
                    else if visible.isEmpty {
                        ScrollView {
                            ParkEmptyStateView(icon: "clock", title: tr(filtered ? "没有匹配的记录" : "暂无浏览记录"))
                            if filtered {
                                Button(tr("清除筛选")) {
                                    clearSelection()
                                    query = ""
                                    source = nil
                                    scope = .all
                                    needsReview = false
                                }.buttonStyle(ParkGlassPillButtonStyle())
                            }
                        }
                    }
                    else if grid {
                        ScrollView {
                            LazyVGrid(columns: [GridItem(.adaptive(minimum: textSize.isAccessibilityCategory ? 220 : 140), alignment: .topLeading)], alignment: .leading, spacing: 14) {
                                ForEach(visible, id: \.libraryID) { work in row(work) }
                            }
                        }
                    } else {
                        List(visible, id: \.libraryID) { work in
                            row(work)
                                .swipeActions(edge: .trailing, allowsFullSwipe: false) {
                                    if !selecting {
                                        Button(role: .destructive) { propose([work], scope: .single) } label: {
                                            Label(tr("移除记录"), systemImage: "trash")
                                        }
                                        if let chapter = ProgressSession.historyResumeChapter(work, positions[work.libraryID]) {
                                            Button { resume(work, chapter) } label: {
                                                Label(tr("继续"), systemImage: "play.fill")
                                            }
                                            .tint(.accentColor)
                                        }
                                    }
                                }
                        }
                        .parkPageSurface()
                    }
                }
                .padding()
                .parkPageSurface()
            }
        }
        #if os(macOS)
        .frame(minWidth: 420, idealWidth: 560, minHeight: 320, idealHeight: 440)
        #endif
        .disabled(busy)
        .interactiveDismissDisabled(selecting || busy || target != nil)
        .onChange(of: visible.map(\.libraryID)) { ids in selected.formIntersection(ids) }
        .task(id: [model.historyRevision, revision]) {
            do {
                let rows = works
                let savedPositions = try await session.historyPositionsByWork()
                let layout = try await session.historyGrid()
                var domains = [String: String]()
                if let library = InstalledSources.library, let sites = try? await session.installedSites(library) {
                    for site in sites { domains[site.key] = site.category }
                }
                try Task.checkCancellation()
                sourceDomains = domains; positions = savedPositions; grid = layout; failed = false
                selected.formIntersection(rows.map(\.libraryID))
            } catch { if !Task.isCancelled { failed = true } }
            if !Task.isCancelled { loading = false }
        }
        .alert(tr(removalScope == .all ? "清空历史记录？" : "删除选中的历史记录？"), isPresented: $confirming) {
            Button(tr("取消"), role: .cancel) { removal.removeAll() }
            Button(tr("删除"), role: .destructive) {
                let snapshot = removal
                let valid: [LibraryWork]
                switch removalScope {
                case .single: valid = visible.filter { $0.libraryID == snapshot.first?.libraryID }
                case .selection: valid = visible.filter { selected.contains($0.libraryID) }
                case .all: valid = HistoryVisible.canClear(query: query) ? visible : []
                }
                guard HistoryVisible.unchanged(snapshot, current: valid) else {
                    removal.removeAll()
                    clearSelection()
                    needsReview = true
                    return
                }
                busy = true
                Task {
                    defer { busy = false; removal.removeAll() }
                    do { try await session.removeHistory(snapshot); clearSelection() }
                    catch StorageError.Conflict { clearSelection(); needsReview = true }
                    catch { failed = true }
                }
            }
        } message: {
            let count = tr("{value0} 部作品").replacingOccurrences(of: "{value0}", with: String(removal.count))
            let range = [scopeTitle, source ?? tr("全部站点"), count].joined(separator: " · ")
            let summary = removalScope == .all ? range :
                tr("已选 {count}").replacingOccurrences(of: "{count}", with: String(removal.count))
            let preview = removalScope == .all ? "" : HistoryVisible.removalPreview(removal)
            Text([summary, tr("从继续阅读与历史中移除，章节的已读状态会保留。"), preview]
                .filter { !$0.isEmpty }.joined(separator: "\n"))
        }
    }

    private func row(_ work: LibraryWork) -> some View {
        let chapter = ProgressSession.historyResumeChapter(work, positions[work.libraryID])
        let aspect: CGFloat = (work.media == "video" && work.contentDomain != "shortvideo" && work.contentDomain != "aiDrama")
            ? ParkAspect.landscape : ParkAspect.portrait
        return HStack(spacing: 10) {
            Button {
                if selecting { mark(work) }
                else if (grid || work.source == "tavern-session"), let chapter { resume(work, chapter) }
                else { target = work }
            } label: {
                if grid {
                    VStack(alignment: .leading, spacing: 6) {
                        ZStack(alignment: .topLeading) {
                            DownloadArtwork(session: session, work: work, aspect: aspect)
                            if selecting {
                                ParkCoverSelection(selected: selected.contains(work.libraryID))
                                    .padding(6)
                            }
                        }
                        LibraryTitle(work: work, session: session, locale: locale).font(.subheadline.weight(.medium)).lineLimit(textSize.isAccessibilityCategory ? nil : 2).foregroundStyle(.primary)
                        Text(work.source).font(.caption2).foregroundStyle(.secondary).lineLimit(1)
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .contentShape(Rectangle())
                } else {
                    HStack(spacing: 12) {
                        if selecting {
                            Image(systemName: selected.contains(work.libraryID) ? "checkmark.circle.fill" : "circle")
                                .foregroundColor(selected.contains(work.libraryID) ? ParkPalette.defaultAccent(scheme) : .secondary)
                        }
                        DownloadArtwork(session: session, work: work, aspect: aspect)
                            .frame(width: aspect > 1 ? 88 : 54)
                        VStack(alignment: .leading, spacing: 4) {
                            LibraryTitle(work: work, session: session, locale: locale).font(.subheadline.weight(.medium)).lineLimit(textSize.isAccessibilityCategory ? nil : 2).foregroundStyle(.primary)
                            Text(work.source).font(.caption).foregroundStyle(.secondary).lineLimit(1)
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                    }
                    .contentShape(Rectangle())
                }
            }
            .buttonStyle(.plain)
            .accessibilityLabel(Text(work.title))
            .accessibilityAddTraits(selected.contains(work.libraryID) ? [.isSelected] : [])
            if !grid && !selecting, let chapter {
                Button { resume(work, chapter) } label: { Image(systemName: "play.circle") }
                    .buttonStyle(.borderless).accessibilityLabel(Text(tr("继续")))
            }
        }
        .contextMenu {
            Button(tr("批量选择")) { mark(work) }
            if !selecting && work.source != "tavern-session" { Button(tr("详情")) { target = work } }
        }
    }
}
