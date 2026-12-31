import ParkCore
import SwiftUI

// One per window route. A draft is never submitted or added to history on return.
@MainActor final class LibrarySearchDraft {
  var query = ""
  var domain = ""
  var hidePreviews = false

  // Retain route identifiers only. Results, unfiltered previews and cursors stay in the view.
  struct Visit {
    let term: String
    let domain: String?
    let included: Set<String>
    let site: String
    let expanded: Bool
    var work: String?
  }
  private(set) var visit: Visit?
  let detail = LibraryDetailPath()

  func remember(term: String, domain: String?, included: Set<String>, group: String?,
                selection: (site: String, work: String)?, allowed: Bool) {
    guard allowed, !term.isEmpty, let site = selection?.site ?? group, included.contains(site),
          group == nil || group == site else { forgetVisit(); return }
    visit = Visit(term: term, domain: domain, included: included, site: site,
                  expanded: group != nil, work: selection?.work)
  }

  func resume(input: String, domain: String?, included: Set<String>) -> Visit? {
    guard let visit, visit.term == input, visit.domain == domain, visit.included == included else { return nil }
    return visit
  }

  func closeWork() {
    detail.clear()
    if visit?.expanded == true { visit?.work = nil } else { visit = nil }
  }

  func forgetVisit() {
    detail.clear()
    visit = nil
  }
}

@MainActor struct AggregateSearchPage: View {
  let session: ProgressSession
  let locale: String
  let incognito: Bool
  let tr: (String) -> String
  let back: () -> Void
  var initialKeyword = ""
  var category: String? = nil
  var preferred: String? = nil
  var metadataOnly = false
  var libraryDraft: LibrarySearchDraft? = nil
  var focusOnOpen = false
  @State private var didFocusOnOpen = false
  @State private var didRestoreDraft = false
  @State private var restoringDomain: String?
  @StateObject private var translationPage = TranslationPage()
  @State private var history: [String] = []
  @State private var historyError = false
  @State private var historyEpoch=UUID()
  @State private var initialConsumed=false
  @State private var selectedDomain = ""
  @State private var availableDomains: [String] = []
  private var domain: String? { category ?? (selectedDomain.isEmpty ? nil : selectedDomain) }
  private var historyScope: [String] { domain.map { ["domain",$0] } ?? ["all"] }

  @State private var scope: SearchScope?
  @State private var query = ""
  @State private var term = ""
  @State private var revision = 0
  @State private var reload = 0
  @State private var active: AggregateSearch?
  @State private var rows: [SiteSearchSection] = []
  @State private var group: String?
  @State private var selected: (site: InstalledSite, item: SiteWork)?
  @State private var suggestedRoute:(site:InstalledSite,word:String)?
  private struct WorkChoice:Identifiable{
    let site:InstalledSite
    let work:String
    var id:[String]{[site.key,work]}
  }
  @State private var direct:WorkChoice?
  @State private var links: [WorkChoice] = []
  @State private var linkInput = ""
  @State private var identifiers: [String: String] = [:]
  @State private var matchedKey: [String] = []
  @State private var referenceError = false
  @State private var receivedSnapshot = false
  @State private var showFailures = false
  private var input: String { query.trimmingCharacters(in: .whitespacesAndNewlines) }
  private var referenceKey: [String] {
    guard !metadataOnly, let scope, !input.isEmpty, input.utf8.count <= 32768,
          input.utf8.contains(where: { (48...57).contains($0) }), !input.contains("://") else { return [] }
    return [input, domain ?? ""] + scope.included.map(\.key)
  }
  private var matches: [String: String] {
    !matchedKey.isEmpty && matchedKey == referenceKey ? identifiers : [:]
  }
  @State private var suggestions:[String:[SiteQuerySuggestion]]=[:]
  @State private var suggestionsFor:[String]=[]
  @FocusState private var queryFocused:Bool
  @Environment(\.onlineSearchSuggestions) private var suggestionsEnabled
  @State private var composing = false
  private var suggestionSites:[InstalledSite]{
    guard let scope,!metadataOnly else{return []}
    return scope.included.filter(\.searchSuggestions)
  }
  private var suggestionKey: [String] {
    guard suggestedRoute == nil, selected == nil, group == nil, direct == nil else { return [] }
    return SearchSuggestionInput.key(query, locale: locale, sites: suggestionSites.map(\.key),
      enabled: suggestionsEnabled, incognito: incognito, focused: queryFocused, composing: composing)
  }
  @State private var choosing = false
  @State private var excluded = Set<String>()
  @State private var saving = false
  @State private var revealBlocked=false
  @State private var hidePreviews=false
  private var previewsAvailable: Bool {
    scope?.included.contains { (group == nil || group == $0.key) && $0.previewContent } == true
  }
  @State private var translatePrompt=false
  @State private var translatedWords:[String]=[]
  @State private var confirmReveal=false
  @State private var status: String?
  @StateObject private var suggestionPrompt = SitePrompt()

  private func leaveResults() {
    if group != nil { group = nil } else { back() }
  }

  private var searchHeader: some View {
    HStack(spacing: 8) {
      Button(action: leaveResults) {
        Label(tr("返回"), systemImage: "chevron.backward").labelStyle(.iconOnly)
      }.buttonStyle(ParkCircleGlassButtonStyle())
      if let group, let row = rows.first(where: { $0.id == group }) {
        Text(row.site.name ?? row.id).font(.headline)
      } else {
        ParkSearchCapsule(text: $query, placeholder: tr(metadataOnly ? "搜索作品资料" : "搜索"),
          clearLabel: tr("清空"), accessibilityID: "aggregate-keyword", focus: $queryFocused,
          clearID: metadataOnly ? "reference-clear-search" : nil, onClear: {
            if metadataOnly { initialConsumed = true; resetResults() }
          }, onSubmit: { submit() })
          .modifier(SearchComposition(focused: queryFocused, marked: $composing))
          .submitLabel(.search)
          #if os(macOS)
          .task {
            guard focusOnOpen, !didFocusOnOpen else { return }
            await Task.yield()
            guard !Task.isCancelled else { return }
            didFocusOnOpen = true
            queryFocused = true
          }
          #endif
        Button { submit() } label: {
          Label(tr("搜索"), systemImage: "arrow.up").labelStyle(.iconOnly)
        }.buttonStyle(ParkCircleGlassButtonStyle())
          .accessibilityIdentifier("aggregate-submit").disabled(scope == nil)
      }
    }.parkGlassGroup().padding(.horizontal, 16).padding(.top, 8)
  }

  private var scopeCaption: String {
    let count = scope?.included.count ?? 0
    return tr("参与搜索的站点") + " · " + String(count) + "/" + String(scope?.sites.count ?? 0)
  }

  private var visibilityMenu: some View {
    Menu {
      Button(tr(revealBlocked ? "隐藏被过滤内容" : "显示被过滤内容")) {
        if revealBlocked { setReveal(false) } else { confirmReveal = true }
      }
      if previewsAvailable {
        Button(tr(hidePreviews ? "显示预览内容" : "隐藏预览内容")) { hidePreviews.toggle() }
      }
    } label: {
      Label(tr("筛选"), systemImage: "slider.horizontal.3")
    }
    .disabled(scope == nil)
    .accessibilityLabel(Text(tr("筛选")))
    .accessibilityIdentifier("aggregate-result-visibility")
  }

  private var searchTools: some View {
    ParkAdaptiveToolbar { compact in
        if group == nil {
          if category == nil && !metadataOnly && !availableDomains.isEmpty {
            Menu {
              Picker(tr("内容分类"), selection: $selectedDomain) {
                Text(tr("全部分类")).tag("")
                ForEach(availableDomains,id: \.self) { value in Text(tr(appleCategoryOptions.first { $0.id == value }?.label ?? value)).tag(value) }
              }
              .pickerStyle(.inline)
            } label: {
              let label = appleCategoryOptions.first { $0.id == selectedDomain }?.label ?? selectedDomain
              ParkFilterLabel(title: tr(selectedDomain.isEmpty ? "全部分类" : label))
          }.parkFilterAction().accessibilityIdentifier("aggregate-domain")
          }
          if preferred == nil {
            Button { excluded = scope?.excluded ?? []; choosing = true } label: {
              let count = String(scope?.included.count ?? 0)
              Label(compact ? count : tr("站点") + " · " + count, systemImage: "globe")
            }.parkFilterAction().disabled(scope?.sites.isEmpty != false)
              .accessibilityLabel(Text(scopeCaption))
          }
        }
        if !metadataOnly {
          if group != nil {
            visibilityMenu.labelStyle(.titleAndIcon).buttonStyle(ParkGlassPillButtonStyle())
          } else {
            HStack(spacing: 8) {
              visibilityMenu.labelStyle(.iconOnly).buttonStyle(ParkCircleGlassButtonStyle(size: 34))
              Button { queryFocused = false; translatePrompt = true } label: {
                Label(tr("多语言搜索"), systemImage: "character.bubble").labelStyle(.iconOnly)
              }.buttonStyle(ParkCircleGlassButtonStyle())
                .disabled(scope == nil || query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
              if #available(iOS 16.0, macOS 13.0, *) {
                PasteButton(payloadType: String.self) { values in
                  guard let text = values.first?.trimmingCharacters(in: .whitespacesAndNewlines), !text.isEmpty else { return }
                  query = text
                  submit()
                }.labelStyle(.iconOnly).disabled(scope == nil)
              }
            }
          }
        }
    }.padding(.horizontal, 16).padding(.vertical, 3)
  }

  // A numeric ID is a possible shortcut, not proof that a site has this work.
  private var identifierMenu: some View {
    let ids = matches
    let sites = (scope?.included ?? []).filter { ids[$0.key] != nil }
    let byDomain = Dictionary(grouping: sites) { $0.category ?? "" }
    return Menu {
      if sites.count > 6 && byDomain.count > 1 {
        ForEach(byDomain.keys.sorted(), id: \.self) { key in
          let title = appleCategoryOptions.first { $0.id == key }?.label ?? key
          Menu(tr(title.isEmpty ? "其他" : title)) {
            shortcuts(byDomain[key] ?? [], ids: ids)
          }
        }
      } else {
        shortcuts(sites, ids: ids)
      }
    } label: {
      HStack {
        Label(tr("直达作品"), systemImage: "arrow.up.forward.square")
        Spacer()
        Text(input).lineLimit(1).foregroundStyle(.secondary)
        Image(systemName: "chevron.down").font(.caption)
      }.font(.subheadline).contentShape(Rectangle())
    }.buttonStyle(.plain)
  }

  @ViewBuilder private func shortcuts(_ sites: [InstalledSite], ids: [String: String]) -> some View {
    ForEach(sites) { site in
      if let id = ids[site.key] {
        Button {
          queryFocused = false
          direct = WorkChoice(site: site, work: id)
        } label: {
          Text((site.name ?? site.key) + " · " + id)
        }
      }
    }
  }

  private struct ResultGroup: Identifiable {
    let row: SiteSearchSection
    let items: [SiteWork]
    let rank: Int
    var id: String { row.id }
  }

  private var resultGroups: [ResultGroup] {
    let ids = matches
    let sections = rows.compactMap { row -> ResultGroup? in
      guard group == nil || group == row.id else { return nil }
      let visible = hidePreviews && row.site.previewContent ? row.items.filter { !$0.onlyPreviews } : row.items
      guard !visible.isEmpty || group != nil else { return nil }
      let target = ids[row.id] ?? term
      let terms = row.terms.isEmpty ? [term] : row.terms
      func rank(_ item: SiteWork) -> Int {
        if item.id == target || terms.contains(where: {
          item.workCode?.caseInsensitiveCompare($0) == .orderedSame || item.title.caseInsensitiveCompare($0) == .orderedSame
        }) { return 0 }
        if terms.contains(where: { word in
          item.title.localizedCaseInsensitiveContains(word) ||
            item.tags?.contains(where: { $0.localizedCaseInsensitiveContains(word) }) == true
        }) { return 1 }
        return 2
      }
      let ranked = visible.map { (item: $0, rank: rank($0)) }.sorted { $0.rank < $1.rank }
      return ResultGroup(row: row, items: ranked.map(\.item), rank: ranked.first?.rank ?? 3)
    }
    return sections.sorted { $0.rank < $1.rank }
  }

  @ViewBuilder private var results: some View {
    let sections = resultGroups
    let busy = rows.filter(\.busy).count
    let shown = Set(sections.map(\.id))
    let failures = rows.filter { $0.error != nil && !shown.contains($0.id) }
    let more = rows.filter { !$0.busy && $0.error == nil && $0.hasNext && !shown.contains($0.id) }
    if !receivedSnapshot || (group == nil && busy > 0) {
      HStack(spacing: 10) {
        ProgressView()
        Text(!receivedSnapshot ? tr("加载中…") : tr("已完成 {done}/{total} 个站点")
          .replacingOccurrences(of: "{done}", with: String(rows.count - busy))
          .replacingOccurrences(of: "{total}", with: String(rows.count)))
          .font(.subheadline).foregroundStyle(.secondary)
      }.listRowBackground(Color.clear)
    }
    ForEach(sections) { section in
      SearchResultSection(session: session, locale: locale, translationPage: translationPage, section: section.row, items: section.items,
        compact: group == nil && rows.count > 1, metadataOnly: metadataOnly, tr: tr,
        open: { selected = (section.row.site, $0) },
        expand: { group = section.id }, more: { requestMore(section.id) })
    }
    if group == nil {
      if receivedSnapshot && busy == 0 && sections.isEmpty && failures.isEmpty && more.isEmpty {
        let hidden = rows.reduce(0) { $0 + $1.items.count }
        if hidden > 0 {
          Button(tr("已隐藏 {count} 部").replacingOccurrences(of: "{count}", with: String(hidden))) {
            hidePreviews = false
          }
        } else {
          Text(tr(rows.isEmpty ? "这个范围没有可搜索的站点" : "没有找到相关作品"))
            .foregroundStyle(.secondary)
        }
      }
      if !more.isEmpty {
        Menu {
          ForEach(more) { row in
            Button(row.site.name ?? row.id) { requestMore(row.id) }
          }
        } label: {
          Label(tr("加载更多"), systemImage: "arrow.down.circle")
        }
      }
      if !failures.isEmpty {
        DisclosureGroup(isExpanded: $showFailures) {
          ForEach(failures) { row in
            if let error = row.error {
              HStack {
                VStack(alignment: .leading) {
                  Text(row.site.name ?? row.id)
                  Text(tr(siteMessage(error))).font(.caption).foregroundStyle(.secondary)
                }
                Spacer()
                Button(tr("重试")) { requestMore(row.id) }.buttonStyle(.borderless)
              }
            }
          }
        } label: {
          Label(tr("{count} 个站点搜索失败").replacingOccurrences(of: "{count}", with: String(failures.count)),
                systemImage: "exclamationmark.circle").font(.subheadline)
        }
      }
    }
  }

  @ViewBuilder private var resumeActions: some View {
    if !incognito, !metadataOnly, !composing, term.isEmpty, !queryFocused,
       let scope, let visit = libraryDraft?.resume(input: input, domain: domain, included: Set(scope.included.map(\.key))),
       let site = scope.included.first(where: { $0.key == visit.site }) {
      let name = site.name ?? site.key
      if let work = visit.work, site.detail {
        Button {
          direct = WorkChoice(site: site, work: work)
        } label: {
          Label(tr("返回上次打开的作品 · {site}").replacingOccurrences(of: "{site}", with: name),
                systemImage: "book")
        }
      }
      if visit.expanded {
        Button {
          submit(resuming: visit.site)
        } label: {
          Label(tr("重新搜索并展开“{site}”的结果").replacingOccurrences(of: "{site}", with: name),
                systemImage: "arrow.clockwise")
        }
      }
    }
  }

  private func requestMore(_ id: String) {
    guard let batch = active else { return }
    Task { await batch.more(site: id) }
  }

  var body: some View {
    Group {
      if let direct,let library=InstalledSources.library {
        SiteDetails(session: session, library: library, site: direct.site, workId: direct.work, preview: nil,
                    locale: locale, incognito: incognito, tr: tr, libraryPath: libraryDraft?.detail) {
          libraryDraft?.closeWork()
          self.direct = nil
        }
      }else if let target=suggestedRoute,let library=InstalledSources.library {
        SourceResults(session:session,library:library,site:target.site,locale:locale,incognito:incognito,tr:tr,
                      startingTag:DetailSearchTag(name:target.word),close:{suggestedRoute=nil})
          .id([target.site.key,target.word])
      }else if let selected, let library = InstalledSources.library {
        if metadataOnly {
          ReferenceDetailPage(session: session, library: library, site: selected.site, id: selected.item.id, locale:locale,incognito:incognito,domain:domain,tr: tr) { self.selected = nil }
        } else { SiteDetails(session: session, library: library, site: selected.site, workId: selected.item.id,
                    preview: selected.item, locale: locale, incognito: incognito, tr: tr,
                    libraryPath: libraryDraft?.detail) {
          libraryDraft?.closeWork()
          self.selected = nil
        } }
      } else {
        VStack(alignment: .leading, spacing: 10) {
          searchHeader
          if !metadataOnly || (category == nil && group == nil) { searchTools }
          if historyError && !incognito {
            HStack {Text(tr("保存失败，请重试"));Button(tr("重试")){editHistory(.read)}}.padding(.horizontal)
          }
          if let status {
            Text(tr(status)).padding(.horizontal)
            if scope == nil { Button(tr("重试")) { reload += 1 } }
            else if referenceError{Button(tr("重试")){statusReset();revision+=1}}
          } else if scope == nil { ProgressView() }
          List {
            resumeActions
            if group == nil, let scope, scope.included.isEmpty {
              if scope.sites.isEmpty {
                Text(tr("暂无可用的搜索站点")).foregroundStyle(.secondary)
                Button(tr("刷新")) { reload += 1 }
              } else {
                Text(tr("没有可参与本次聚合搜索的站点，请重新选择范围。")).foregroundStyle(.secondary)
                Button(scopeCaption) { excluded = scope.excluded; choosing = true }
              }
            }
            if group == nil {
              if !links.isEmpty {
                Section(header: Text(tr("选择作品"))) {
                  ForEach(links) { hit in
                    Button { queryFocused = false; direct = hit } label: {
                      Label((hit.site.name ?? hit.site.key) + " · " + hit.work, systemImage: "link")
                        .multilineTextAlignment(.leading)
                    }.buttonStyle(.plain)
                  }
                }
              } else if !matches.isEmpty {
                identifierMenu
              }
            }
            if links.isEmpty && !suggestionKey.isEmpty && suggestionsFor==suggestionKey {
              ForEach(suggestionSites){source in
                if let words=suggestions[source.key],!words.isEmpty{
                  Section(header:Text(source.name ?? source.key)){
                    ForEach(words,id:\.keyword){suggestion in
                      ParkResultLink(title: suggestion.label, subtitle: suggestion.subtitle, icon: "magnifyingglass") {
                        queryFocused=false;suggestions=[:];suggestedRoute=(source,suggestion.keyword)
                      }
                    }
                  }
                }
              }
            }
            if group == nil && !incognito && !metadataOnly && query.isEmpty && !history.isEmpty {
              Section(header: Text(tr("搜索历史"))) {
                ForEach(history,id: \.self) { word in
                  HStack {
                    Button { query = word; submit() } label: {
                      HStack(spacing: 10) {
                        Image(systemName: "clock").font(.subheadline).foregroundStyle(.secondary)
                        Text(word).font(.subheadline).lineLimit(2).multilineTextAlignment(.leading)
                      }.frame(maxWidth: .infinity, alignment: .leading).contentShape(Rectangle())
                    }.accessibilityLabel(Text(word))
                    Button(role: .destructive) { editHistory(.remove(term: word)) } label: {
                      Image(systemName: "trash").font(.subheadline).foregroundStyle(.secondary).frame(width: 44, height: 44).contentShape(Rectangle()).accessibilityLabel(tr("删除") + " " + word)
                    }
                  }.buttonStyle(.plain)
                }
                Button(tr("清空"),role: .destructive) { editHistory(.clear) }
              }
            }
            if !term.isEmpty && term == input && !referenceError && scope?.included.isEmpty == false {
              results
            }
          }.id(revision).parkPageSurface()
        }.parkPageSurface()
        #if os(macOS)
        .libraryPageCommands(search: group == nil ? { queryFocused = true } : nil, back: leaveResults)
        #endif
      }
    }.onAppear {
      guard !incognito, !didRestoreDraft, let libraryDraft else { return }
      didRestoreDraft = true
      query = libraryDraft.query
      hidePreviews = libraryDraft.hidePreviews
      if category == nil && selectedDomain != libraryDraft.domain {
        restoringDomain = libraryDraft.domain
        selectedDomain = libraryDraft.domain
      }
    }.onDisappear {
      guard !incognito, didRestoreDraft, let libraryDraft else { return }
      if !composing { libraryDraft.query = query }
      libraryDraft.domain = selectedDomain
      libraryDraft.hidePreviews = hidePreviews
      if !term.isEmpty, let scope {
        libraryDraft.remember(term: term, domain: domain, included: Set(scope.included.map(\.key)), group: group,
                              selection: selected.map { (site: $0.site.key, work: $0.item.id) },
                              allowed: !composing && term == input && !revealBlocked && translatedWords.isEmpty)
      }
    }.onChange(of: selectedDomain) { value in
      scope = nil
      revealBlocked = false
      if restoringDomain != value {
        libraryDraft?.forgetVisit()
        hidePreviews = false
        query = ""
      }
      restoringDomain = nil
      resetResults()
      history = []
      reload += 1
    }.onChange(of: query) { _ in
      if let visit = libraryDraft?.visit, visit.term != input { libraryDraft?.forgetVisit() }
      if status == "账号或站点设置已改变，请重新检查" { statusReset() }
      if !term.isEmpty && term != input { resetResults() }
      if !links.isEmpty && linkInput != input { links = [] }
    }.task(id: referenceKey) {
      let key = referenceKey
      matchedKey = []
      identifiers = [:]
      guard let word = key.first, let scope else { return }
      do { try await Task.sleep(nanoseconds: 180_000_000) } catch { return }
      let result = await scope.identifiers(for: word)
      guard !Task.isCancelled, key == referenceKey else { return }
      identifiers = result
      matchedKey = key
    }.task(id:suggestionKey){
      let key=suggestionKey;suggestions=[:];suggestionsFor=key
      guard key.count>2,let library=InstalledSources.library,let word=key.first else{return}
      do{try await Task.sleep(nanoseconds:300_000_000)}catch{return}
      guard !Task.isCancelled, key == suggestionKey else { return }
      let sites=suggestionSites
      // At most four active suggestion requests. One failing site does not remove another's rows.
      for i in stride(from:0,to:sites.count,by:4){
        await withTaskGroup(of:(String,[SiteQuerySuggestion]).self){g in
          for source in sites[i..<min(i+4,sites.count)]{
            g.addTask{[session,locale] in
              let value=(try? await suggestionPrompt.perform { ticket in
                try await session.querySuggestions(library,site:source,keyword:word,locale:locale,
                  confirmation: ticket)
              }) ?? []
              return (source.key,value)
            }
          }
          for await (source,value) in g{
            guard !Task.isCancelled,key==suggestionKey else{g.cancelAll();return}
            suggestions[source]=value
          }
        }
        if Task.isCancelled || key != suggestionKey{return}
      }
    }.onReceive(NotificationCenter.default.publisher(for: .parkSiteAccountChanged)) { event in
      guard let source = event.object as? String else { return }
      if libraryDraft?.visit?.site == source { libraryDraft?.forgetVisit() }
      guard scope?.included.contains(where: { $0.key == source }) == true else { return }
      // Keep the local query. Old account results must not be saved as a
      // return destination or submitted again by this notification.
      if selected?.site.key == source || direct?.site.key == source { libraryDraft?.detail.clear() }
      suggestions[source] = nil
      revealBlocked = false
      confirmReveal = false
      if !term.isEmpty || !links.isEmpty {
        resetResults()
        status = "账号或站点设置已改变，请重新检查"
      }
    }.onChange(of:incognito){_ in
      libraryDraft?.forgetVisit()
      historyEpoch=UUID();history=[];historyError=false;initialConsumed=true
      queryFocused=false;suggestions=[:];suggestedRoute=nil;selected=nil
      links=[];matchedKey=[];identifiers=[:];direct=nil;statusReset()
      translatedWords=[];translatePrompt=false
      revealBlocked=false;hidePreviews=false
      query="";term="";rows=[];group=nil;revision+=1;reload+=1
    }.task(id: reload) {
      do {
        guard let library = InstalledSources.library else { throw SiteReadError.malformed }
        let next = try await session.searchScope(library, category: domain, preferred: preferred, metadataOnly: metadataOnly)
        try Task.checkCancellation()
        if category == nil && !metadataOnly {
          let all: SearchScope
          if domain == nil { all = next }
          else { all = try await session.searchScope(library, preferred: preferred) }
          try Task.checkCancellation()
          let available = Set(all.sites.compactMap(\.category))
          let known = appleCategoryOptions.map(\.id)
          availableDomains = known.filter(available.contains) + available.subtracting(known).sorted()
        }
        scope = next
        if !metadataOnly && !incognito {
          let key=historyScope, stamp=historyEpoch
          do {
            let saved=try await session.searchHistory(key)
            try Task.checkCancellation()
            if stamp==historyEpoch && key==historyScope {history=saved;historyError=false}
          }catch {
            try Task.checkCancellation()
            if stamp==historyEpoch && key==historyScope {historyError=true}
          }
        }
        if !initialConsumed && !initialKeyword.isEmpty && term.isEmpty { initialConsumed=true;query = initialKeyword; submit() }
        status = nil
      } catch { if !Task.isCancelled { status = "站点加载失败，请重试" } }
    }.task(id: revision) {
      guard let library = InstalledSources.library, let scope, !scope.included.isEmpty, !term.isEmpty else { return }
      if !metadataOnly {
        let word = term
        // Pure manifest lookup happens before an ordinary search can transmit a recognized work URL.
        do {
          let matches=try await session.recognizedSearchWorks(library,keyword:word,category:domain,linksOnly:true)
          try Task.checkCancellation();guard term == word && input == word else { return }
          if !matches.isEmpty{
            active=nil;rows=[];term="";group=nil
            let found=matches.map{WorkChoice(site:$0.0,work:$0.1)}
            if found.count == 1 { direct = found[0] } else { links = found; linkInput = word }
            return
          }
        }catch {if !Task.isCancelled{referenceError=true;status="站点加载失败，请重试"};return}
      }
      let settings = try? await session.privacySettings()
      guard !Task.isCancelled else { return }
      let automatic = !metadataOnly && !incognito && settings?.incognito != true && settings?.autoTranslateSearch == true
      let batch = AggregateSearch(session: session, library: library, keyword: term, scope: scope,revealBlocked:revealBlocked && !metadataOnly,translatedKeywords:translatedWords, autoTranslate:automatic)
      active = batch
      await batch.start()
      for await snapshot in batch.updates {
        guard !Task.isCancelled, active === batch else { break }
        receivedSnapshot = true
        rows = snapshot
      }
      await batch.close()
      if active === batch { active = nil }
    }
    .alert(tr("内容已屏蔽"),isPresented:$confirmReveal){
      Button(tr("取消"),role:.cancel){};Button(tr("继续")){setReveal(true)}
    }
    .parkSheet(isPresented: $choosing) {
      VStack(alignment: .leading) {
        let sites = scope?.sites ?? []
        let count = sites.filter { !excluded.contains($0.key) }.count
        Text(tr("参与搜索的站点") + " · " + String(count) + "/" + String(sites.count)).font(.headline)
        List(sites) { site in
          Toggle(site.name ?? site.key, isOn: Binding(get: { !excluded.contains(site.key) }, set: { include in
            if include { excluded.remove(site.key) } else { excluded.insert(site.key) }
          }))
        }
        if let status { Text(tr(status)) }
        HStack {
          Button(tr("取消")) { choosing = false }
          Spacer()
          Button(tr("应用")) {
            guard !saving, count > 0 else { return }
            saving = true
            Task {
              defer { saving = false }
              do {
                guard let library = InstalledSources.library else { throw SiteReadError.malformed }
                try await session.setSearchExcluded(excluded)
                scope = try await session.searchScope(library,category: domain,preferred: preferred,metadataOnly: metadataOnly)
                status = nil
                choosing = false
                if term.isEmpty && !input.isEmpty { submit() } else { restartSearch() }
              } catch { status = "保存失败，请重试" }
            }
          }.disabled(count == 0 || excluded == scope?.excluded)
        }
      }.padding().disabled(saving).interactiveDismissDisabled(saving)
    }
    .parkSheet(isPresented:$translatePrompt){
      SearchTranslationPanel(session:session,library:InstalledSources.library,original:query.trimmingCharacters(in:.whitespacesAndNewlines),tr:tr,
                             close:{translatePrompt=false},accepted:{words in translatePrompt=false;submit(translations:words)})
    }
    .siteConfirmation(suggestionPrompt, tr: tr)
  }

  private func setReveal(_ flag:Bool){
    guard revealBlocked != flag else{return}
    revealBlocked = flag
    restartSearch()
  }

  private func editHistory(_ edit: KeywordHistoryEdit) {
    guard !incognito && !metadataOnly else{return}
    let key=historyScope, stamp=historyEpoch
    Task {
      do {
        let saved = try await session.searchHistory(key,edit: edit)
        if stamp==historyEpoch && key == historyScope { history = saved; historyError = false }
      } catch { if stamp==historyEpoch && key == historyScope { historyError = true } }
    }
  }

  private func submit(translations: [String] = [], resuming site: String? = nil) {
    guard !composing, let scope else { return }
    guard !scope.included.isEmpty else {
      if !scope.sites.isEmpty { excluded = scope.excluded; choosing = true }
      return
    }
    libraryDraft?.forgetVisit()
    statusReset()
    translatedWords=translations
    queryFocused=false;suggestions=[:]
    group = nil
    term = query.trimmingCharacters(in: .whitespacesAndNewlines)
    if !metadataOnly && !incognito && !term.isEmpty { editHistory(.remember(term: term)) }
    restartSearch()
    if let site, scope.included.contains(where: { $0.key == site }) { group = site }
  }

  private func resetResults() {
    term = ""
    translatedWords = []
    statusReset()
    restartSearch()
  }

  private func restartSearch() {
    active = nil
    rows = []
    links = []
    group = nil
    receivedSnapshot = false
    showFailures = false
    revision += 1
  }

  private func statusReset() {
    if referenceError || status == "账号或站点设置已改变，请重新检查" {
      referenceError = false
      status = nil
    }
  }
}

// Keep a short preview per site. Expanding reuses the same page, cursor and filters.
@MainActor private struct SearchResultSection: View {
  let session: ProgressSession
  let locale: String
  @ObservedObject var translationPage: TranslationPage
  let section: SiteSearchSection
  let items: [SiteWork]
  let compact: Bool
  let metadataOnly: Bool
  let tr: (String) -> String
  let open: (SiteWork) -> Void
  let expand: () -> Void
  let more: () -> Void
  @Environment(\.sizeCategory) private var textSize

  private var site: InstalledSite { section.site }
  private var useGrid: Bool {
    !metadataOnly && !textSize.isAccessibilityCategory && site.browseLayout != "list"
      && site.mediaType != "novel" && site.mediaType != "article"
      && items.contains { !($0.cover ?? "").isEmpty }
  }

  var body: some View {
    let grid = useGrid
    let aspect = ParkAspect.batchAspect(for: items, mediaType: site.mediaType, category: site.category)
    let columns = aspect >= 1 ? 2 : 3
    let limit = compact ? (grid ? columns : 3) : items.count
    let preview = Array(items.prefix(limit))
    Section {
      if grid {
        LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 10, alignment: .top), count: columns), spacing: 12) {
          ForEach(preview) { item in
            result(item, grid: true, aspect: aspect)
          }
        }
      } else {
        ForEach(preview) { item in
          result(item, grid: false, aspect: ParkAspect.itemAspect(for: item, mediaType: site.mediaType, category: site.category))
        }
      }
      if compact && (items.count > limit || section.hasNext && section.error == nil && !section.busy) {
        Button(tr("查看全部结果"), action: expand)
          .accessibilityHint(site.name ?? site.key)
          .accessibilityIdentifier("results:" + section.id)
      }
      if section.busy {
        ProgressView()
      } else if let error = section.error {
        HStack {
          Text(tr(siteMessage(error))).font(.subheadline).foregroundStyle(.secondary)
          Spacer()
          Button(tr("重试"), action: more).buttonStyle(.borderless)
        }
      } else if !compact && section.hasNext {
        Button(tr("加载更多"), action: more)
      } else if items.isEmpty {
        Text(tr("没有找到相关作品")).foregroundStyle(.secondary)
      }
    } header: {
      HStack {
        ParkSiteBadge(name: site.name ?? site.key, colorHex: site.brandColor, size: 22)
        Text(site.name ?? site.key).font(.headline).foregroundStyle(.primary).lineLimit(2)
        Spacer(minLength: 4)
        if !items.isEmpty && !textSize.isAccessibilityCategory {
          Text(tr("已加载 {count} 部").replacingOccurrences(of: "{count}", with: String(items.count)))
            .font(.caption).foregroundStyle(.secondary)
        }
      }.textCase(nil)
    }
  }

  @ViewBuilder private func result(_ item: SiteWork, grid: Bool, aspect: CGFloat) -> some View {
    if metadataOnly ? site.metadataDetail : site.detail {
      Button { open(item) } label: {
        content(item, grid: grid, aspect: aspect).contentShape(Rectangle())
      }.buttonStyle(.plain)
    } else { content(item, grid: grid, aspect: aspect) }
  }

  private func content(_ item: SiteWork, grid: Bool, aspect: CGFloat) -> some View {
    ParkResultPreview(session: session, site: site, item: item, tr: tr, gridAspect: grid ? aspect : nil) {
      if let library = InstalledSources.library {
        RemoteText(original: item.title, dictionary: nil, session: session, library: library,
                   locale: locale, page: translationPage)
      } else { Text(item.title) }
    }
  }
}

@MainActor struct SearchTranslationPanel:View {
  let session:ProgressSession
  let library:SourceLibrary?
  let original:String?
  let tr:(String)->String
  let close:()->Void
  let accepted:([String])->Void
  private let languages=[("zh-CN","简体中文"),("zh-TW","繁體中文"),("en","English"),("ja","日本語"),("ko","한국어"),("es","Español"),("ru","Русский"),("ar","العربية")]
  @State private var selected=Set<String>()
  @State private var ready=false
  @State private var error:String?
  @State private var loadID=0
  @State private var operation:Task<Void,Never>?
  @State private var generation=UUID()
  var body:some View {
    VStack(alignment:.leading){
      HStack{Text(tr(original==nil ? "目标语言":"多语言搜索")).font(.headline);Spacer();Button(tr("取消")){cancel();close()}}
      if let original{
        Text(original).textSelection(.enabled)
        Text(tr("将关键词翻译为所选语言，同时搜索原词和译词并合并结果。")).font(.caption)
        Text(tr("内置翻译会将所选标题、简介、标签、评论、正文、字幕、弹幕及搜索词发送至 Google 翻译。若遇限流或连接故障，相关文字会发送至微软翻译。命中当前语言词包的内容、账号凭据、Cookie 和阅读记录不会发送。")).font(.caption).foregroundStyle(.secondary)
      }
      if ready {
        List{
          ForEach(languages.indices,id:\.self){i in
            let opt=languages[i]
            Toggle(opt.1,isOn:Binding(get:{selected.contains(opt.0)},set:{on in if on{selected.insert(opt.0)}else{selected.remove(opt.0)}}))
          }
        }.disabled(operation != nil)
        if let error {Text(tr(error)).foregroundStyle(.secondary)}
        Button(tr(original==nil ? "保存":"多语言搜索")){apply()}
          .disabled(operation != nil || (original != nil && (selected.isEmpty || original?.isEmpty==true || library==nil)))
        if operation != nil {ProgressView()}
      }else if let error { Text(tr(error));Button(tr("重试")){self.error=nil;loadID+=1} }
      else{ParkPageLoading()}
    }.padding().task(id:loadID){
      do{let words=try await session.searchTranslationTargets();try Task.checkCancellation();selected=Set(words);ready=true}
      catch{if !Task.isCancelled{self.error="保存失败，请重试"}}
    }.onDisappear{cancel()}
  }
  private func cancel(){generation=UUID();operation?.cancel();operation=nil}
  private func apply(){
    guard ready,operation==nil else{return}
    let targets=languages.map{$0.0}.filter(selected.contains)
    let ticket=UUID();generation=ticket;error=nil
    operation=Task{
      defer{if ticket==generation{operation=nil}}
      do{
        try await session.setSearchTranslationTargets(targets);try Task.checkCancellation()
        guard let original else{close();return}
        guard let library else{throw SiteReadError.malformed}
        var words:[String]=[]
        // A failed language does not discard other translations. Scope stays inside this sheet.
        for target in targets{
          try Task.checkCancellation()
          if let result=try? await session.translateTag(original,locale:target,library:library){
            let word=result.trimmingCharacters(in:.whitespacesAndNewlines)
            if !word.isEmpty{words.append(word)}
          }
        }
        try Task.checkCancellation()
        guard !words.isEmpty else{throw SiteReadError.malformed}
        var seen=Set([original.lowercased()])
        let unique=words.filter{seen.insert($0.lowercased()).inserted}
        if ticket==generation{accepted(unique)}
      }catch{if !Task.isCancelled,ticket==generation{self.error=original==nil ? "保存失败，请重试":"翻译失败，请重试"}}
    }
  }
}
