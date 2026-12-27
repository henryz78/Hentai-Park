import ParkCore
import SwiftUI

@MainActor struct HistoryRowMenu: ViewModifier {
    let enabled: Bool
    let work: LibraryWork
    let session: ProgressSession?
    let offersInteractions: Bool
    let tr: (String) -> String
    let detail: () -> Void
    @State private var removing = false
    @State private var categories = false
    @State private var authors = false
    @State private var interactions = false
    @State private var failed = false
    @State private var busy = false
    @ViewBuilder func body(content: Content) -> some View {
        if enabled, let session {
            content.contextMenu {
                Button(tr("详情"), action: detail)
                if offersInteractions { Button(tr("原站互动")) { interactions = true } }
                Button(tr(work.favorite ? "取消应用内收藏" : "应用内收藏")) {
                    run { try await session.setStoredFavorite(work, enabled: !work.favorite) }
                }
                if work.favorite { Button(tr("设置分类")) { categories = true } }
                Button(tr("屏蔽作品")) { run { try await session.blockHistoryWork(work) } }
                Button(tr("屏蔽作者")) { authors = true }
                Button(tr("移除记录"), role: .destructive) { removing = true }
            }.disabled(busy)
            .alert(tr("移除记录"), isPresented: $removing) {
                Button(tr("取消"), role: .cancel) {}
                Button(tr("移除记录"), role: .destructive) { run { try await session.removeHistory([work]) } }
            } message: { Text(work.title + "\n" + tr("从继续阅读与历史中移除，章节的已读状态会保留。")) }
            .alert(tr("操作失败，请重试"), isPresented: $failed) { Button(tr("确定")) {} }
            .sheet(isPresented: $categories) { DownloadCategorySheet(work: work, session: session, tr: tr, favoriteOnly: true) }
            .sheet(isPresented: $authors) { HistoryAuthors(work: work,session: session,tr: tr) }
            .sheet(isPresented: $interactions) {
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
                    guard let chosen else { return }
                    busy = true
                    Task {
                        defer { busy = false }
                        do { try await session.blockHistoryWork(work, author: chosen); dismiss() } catch { failed = true }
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
    @State private var target: InstalledSite?
    @State private var folders: [ProgressSession.SiteFolder] = []
    @State private var choosing = false
    @State private var folderError = false
    @State private var reload = 0
    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(tr("原站互动")).font(.headline); Text(work.title)
            if let interactions {
                ForEach(interactions) { item in
                    if item.type == "rating" {
                        Stepper(value:$rating,in:0.5...5,step:0.5) { Text(tr("原站评分") + " · " + String(rating)) }
                        Button(tr("原站评分")) { update(.rating(stars: rating)) }
                    } else if item.type == "favorite", let target {
                        Button { choosing = true } label: {
                            Label(tr("原站收藏"), systemImage: item.value == .flag(true) ? "heart.fill" : "heart")
                        }
                            .confirmationDialog(tr("选择原站收藏夹"), isPresented: $choosing, titleVisibility: .visible) {
                                ForEach(folders) { folder in
                                    Button(folder.name) { update(.favoriteIn(folder: folder.id)) }
                                }
                                if item.value == .flag(true) && item.canUnset != false {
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
                                    folderError = response.isEmpty
                                } catch { if !Task.isCancelled { folderError = true } }
                            }
                            .disabled(folders.isEmpty && (item.value != .flag(true) || item.canUnset == false))
                        if folderError {
                            Button(tr("操作失败，请重试")) { reload += 1 }
                        } else if folders.isEmpty { ProgressView() }
                    } else {
                        let active = item.value == .flag(true)
                        Toggle(tr(item.type == "like" ? "原站点赞" : "原站收藏"), isOn: Binding(get: { active },set: { on in
                            update(item.type == "like" ? .like(enabled:on) : .favorite(enabled:on))
                        })).disabled(active && item.canUnset == false)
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
        .siteConfirmation(prompt, tr: tr)
        .onReceive(NotificationCenter.default.publisher(for: .parkSiteAccountChanged)) { event in
            if event.object as? String == work.source { dismiss() }
        }
    }
    private func update(_ change: SitePreference) { guard !busy else { return }; Task { await perform(change) } }
    private func perform(_ change: SitePreference?) async {
        guard !busy else { return }
        busy = true; error = nil
        defer { busy = false }
        do {
            if change == nil {
                let sites = try await session.installedSites(library)
                target = sites.first { $0.key == work.source && $0.favoriteTarget }
            }
            let next = try await session.siteInteractions(library,work:work,change:change)
            try Task.checkCancellation()
            interactions = next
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

@MainActor struct SiteFavoritesEntry: View {
    let session: ProgressSession
    let library: SourceLibrary
    let locale: String
    let incognito: Bool
    let tr: (String) -> String
    @State private var sites: [InstalledSite] = []
    @State private var selected: InstalledSite?
    @State private var revision = 0
    @State private var failed = false
    @State private var loaded = false

    var body: some View {
        Group {
            if failed {
                Button(tr("站点加载失败，请重试")) { revision += 1 }
            } else if !loaded {
                ProgressView()
            } else if !sites.isEmpty {
                Menu(tr("站点收藏")) {
                    ForEach(sites) { site in
                        Button(site.name ?? site.key) { selected = site }
                    }
                }
            } else { EmptyView() }
        }
        .sheet(item: $selected) { site in
            SiteFavoritesSheet(session: session, library: library, site: site,
                               locale: locale, incognito: incognito, tr: tr)
        }
        .onReceive(NotificationCenter.default.publisher(for: .parkHomeSiteVisibilityChanged)) { _ in
            selected = nil
            revision += 1
        }
        .onReceive(NotificationCenter.default.publisher(for: .parkSiteOrderChanged)) { _ in
            selected = nil
            revision += 1
        }
        .task(id: revision) {
            do {
                let result = try await session.installedSites(library)
                try Task.checkCancellation()
                sites = result.filter { $0.favorites && $0.detail }
                failed = false
                loaded = true
            } catch { if !Task.isCancelled { failed = true } }
        }
    }
}

@MainActor private struct SiteFavoritesSheet: View {
    @StateObject private var prompt = SitePrompt()
    let session: ProgressSession
    let library: SourceLibrary
    let site: InstalledSite
    let locale: String
    let incognito: Bool
    let tr: (String) -> String
    @Environment(\.dismiss) private var dismiss
    @State private var folders: [ProgressSession.SiteFolder] = []
    @State private var folder: String?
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

    var body: some View {
        VStack {
            HStack {
                Button(tr("返回")) { dismiss() }
                Text(site.name ?? site.key).font(.headline)
                Spacer()
                Button { request() } label: { Label(tr("刷新"), systemImage: "arrow.clockwise") }
                    .disabled(loading)
            }.padding(.horizontal)
            List {
                Picker(tr("站点收藏"), selection: $folder) {
                    Text(tr("全部收藏")).tag(String?.none)
                    ForEach(folders) { Text($0.name).tag(Optional($0.id)) }
                }.pickerStyle(.menu).disabled(folders.isEmpty)
                ForEach(items) { item in
                    Button { selected = item } label: {
                        ParkResultPreview(session: session, site: site, item: item, tr: tr) {
                            RemoteText(original: item.title, dictionary: nil, session: session, library: library,
                                       locale: locale, page: translationPage)
                        }.contentShape(Rectangle())
                    }.buttonStyle(.plain)
                }
                if loading {
                    if !items.isEmpty { ProgressView().frame(maxWidth: .infinity) }
                } else if let error {
                    Text(tr(error))
                    if error == "登录后可使用原站收藏" {
                        Button(tr("去登录")) { login = true }
                    }
                    Button(tr("重试")) { request(append: append) }
                } else if next {
                    Button(tr("加载更多")) { request(append: true) }
                } else if items.isEmpty { Text(tr("暂无内容")) }
            }.parkPageLoading(loading && items.isEmpty)
        }
        .onChange(of: folder) { _ in
            clearPage()
            request()
        }
        .sheet(item: $selected) { work in
            SiteDetails(session: session, library: library, site: site, workId: work.id, preview: work,
                        locale: locale, incognito: incognito, tr: tr, close: { selected = nil })
        }
        .sheet(isPresented: $login) {
            SiteSettingsPage(session: session, library: library, site: site, locale: locale,
                             tr: tr, signedIn: { login = false })
        }
        .onReceive(NotificationCenter.default.publisher(for: .parkSiteAccountChanged)) { event in
            guard event.object as? String == site.key else { return }
            selected = nil
            folders = []
            folder = nil
            clearPage()
            request()
        }
        .task(id: revision) { await load() }
        .siteConfirmation(prompt, tr: tr)
    }

    private func clearPage() {
        items = []
        page = 0
        next = false
        cursor = nil
    }

    private func request(append: Bool = false) {
        self.append = append
        loading = true
        error = nil
        revision += 1
    }

    private func load() async {
        let epoch = revision
        let number = append ? page + 1 : 1
        let current = folder
        defer { if epoch == revision { loading = false } }
        do {
            if !append {
                let result = try await prompt.perform {
                    try await session.siteFavoriteFolders(library, site: site, confirmation: $0)
                }
                guard epoch == revision, !Task.isCancelled else { return }
                folders = result
                if let current, !result.contains(where: { $0.id == current }) {
                    folder = nil
                    return
                }
            }
            let nextCursor = append ? cursor : nil
            let result = try await prompt.perform {
                try await session.siteFavorites(library, site: site, folder: current,
                                                page: number, cursor: nextCursor, confirmation: $0)
            }
            guard epoch == revision, !Task.isCancelled else { return }
            var merged = append ? items : []
            var seen = Set(merged.map(\.id))
            merged.append(contentsOf: result.items.filter { seen.insert($0.id).inserted })
            items = merged
            cursor = result.cursor
            next = result.hasNext
            page = number
        } catch {
            guard epoch == revision, !Task.isCancelled else { return }
            if case SourceFailure.LoginRequired = error { self.error = "登录后可使用原站收藏" }
            else { self.error = "站点加载失败，请重试" }
        }
    }
}

enum HistoryVisible {
    static func filter(_ works: [LibraryWork], source: String?, query: String) -> [LibraryWork] {
        let term = query.trimmingCharacters(in: .whitespacesAndNewlines)
        return works.filter { (source == nil || $0.source == source) && (term.isEmpty || $0.title.localizedCaseInsensitiveContains(term)) }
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

    private var scoped: [LibraryWork] {
        HistoryVisible.filter(domainWorks, source: source, query: "")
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

    private func propose(_ rows: [LibraryWork]) {
        guard !rows.isEmpty else { return }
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
                            }.buttonStyle(ParkGlassPillButtonStyle()).disabled(ids.isEmpty)
                            let count = selected.intersection(ids).count
                            Button(tr("删除") + " · " + String(count), role: .destructive) {
                                propose(visible.filter { selected.contains($0.libraryID) })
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
                                Button(tr("清空历史"), role: .destructive) { propose(scoped) }.disabled(scoped.isEmpty)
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
                    if loading { ProgressView().frame(maxWidth: .infinity, maxHeight: .infinity) }
                    else if visible.isEmpty {
                        ParkEmptyStateView(icon: "clock", title: tr("没有匹配的记录"))
                        Spacer()
                    }
                    else if grid {
                        ScrollView {
                            LazyVGrid(columns: [GridItem(.adaptive(minimum: textSize.isAccessibilityCategory ? 220 : 140), alignment: .topLeading)], alignment: .leading, spacing: 14) {
                                ForEach(visible, id: \.libraryID) { work in row(work) }
                            }
                        }
                    } else {
                        List(visible, id: \.libraryID) { work in row(work) }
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
        .alert(tr(selecting ? "删除选中的历史记录？" : "清空历史记录？"), isPresented: $confirming) {
            Button(tr("取消"), role: .cancel) { removal.removeAll() }
            Button(tr("删除"), role: .destructive) {
                let snapshot = removal
                let valid = selecting ? visible.filter { selected.contains($0.libraryID) } : scoped
                guard !snapshot.isEmpty, Set(valid.map(\.libraryID)) == Set(snapshot.map(\.libraryID)) else {
                    removal.removeAll()
                    failed = true
                    return
                }
                busy = true
                Task {
                    defer { busy = false; removal.removeAll() }
                    do { try await session.removeHistory(snapshot); clearSelection() }
                    catch { failed = true }
                }
            }
        } message: {
            let count = tr("{value0} 部作品").replacingOccurrences(of: "{value0}", with: String(removal.count))
            let hint = !selecting && !query.isEmpty ? tr("清空范围不受搜索词限制。") + "\n" : ""
            Text(count + "\n" + hint + tr("从继续阅读与历史中移除，章节的已读状态会保留。"))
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
