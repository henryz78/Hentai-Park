import ParkCore
import SwiftUI
import ImageIO
#if os(macOS)
import AppKit
#else
import UIKit
#endif

extension Notification.Name {
  static let parkSiteOrderChanged = Notification.Name("ParkSiteOrderChanged")
}

@MainActor final class SiteDisplayOrder: ObservableObject {
  @Published private(set) var elapsed: [String: TimeInterval] = [:]
  @Published private(set) var measured = false

  func ordered(_ sites: [InstalledSite]) -> [InstalledSite] {
    guard measured else { return sites }
    return sites.enumerated().sorted { first, second in
      let a = elapsed[first.element.id] ?? .infinity, b = elapsed[second.element.id] ?? .infinity
      return a == b ? first.offset < second.offset : a < b
    }.map(\.element)
  }

  func clear() { elapsed = [:]; measured = false }

  func measure(_ session: ProgressSession, library: SourceLibrary) async throws {
    let sites = try await session.sites(library).filter { $0.unavailable != true && $0.entryFeed != nil }
    var result: [String: TimeInterval] = [:]
    await withTaskGroup(of: (String, TimeInterval?).self) { group in
      var remaining = sites.makeIterator()
      func submit(_ site: InstalledSite) {
        group.addTask {
          let start = ProcessInfo.processInfo.systemUptime
          let elapsed = await withTaskGroup(of: TimeInterval?.self) { probe in
            probe.addTask {
              do {
                _ = try await session.sitePage(library, site: site, keyword: "", page: 1, cursor: nil)
                return ProcessInfo.processInfo.systemUptime - start
              } catch { return nil }
            }
            probe.addTask { try? await Task.sleep(nanoseconds: 8_000_000_000); return nil }
            let first = await probe.next() ?? nil
            probe.cancelAll()
            return first
          }
          return (site.id, elapsed)
        }
      }
      for _ in 0..<6 { if let site = remaining.next() { submit(site) } }
      while let (id, time) = await group.next() {
        if let time { result[id] = time }
        if !Task.isCancelled, let site = remaining.next() { submit(site) }
      }
    }
    try Task.checkCancellation()
    elapsed = result
    measured = true
  }
}

enum InstalledSources {
  static let library: SourceLibrary? = {
    // SourceLibrary 在每次打开服务时创建缓存目录并读取资源，临时失败后仍可重试。
    guard let resources = Bundle.main.resourceURL?.appendingPathComponent("ParkSources", isDirectory: true),
      let cache = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first
    else { return nil }
    return SourceLibrary(resources: resources, cache: cache)
  }()
}

@MainActor struct SourceDirectory: View {
  @EnvironmentObject private var displayOrder: SiteDisplayOrder
  let session: ProgressSession
  let locale: String
  let incognito: Bool
  let tr: (String) -> String
  let close: () -> Void
  @State private var sites: [InstalledSite]?
  @State private var chosen: InstalledSite?
  @State private var managing = false
  @State private var options: InstalledSite?
  @State private var searchOnly = false
  @State private var hidden = Set<String>()
  @State private var failed = false
  @State private var retry = 0

  var body: some View {
    if managing, let library = InstalledSources.library {
      SiteOrderView(session: session, library: library, locale: locale, tr: tr) {
        managing = false
        retry += 1
      }
    } else if let chosen, let library = InstalledSources.library {
      SourceResults(
        session: session, library: library, site: chosen, locale: locale, incognito: incognito,
        tr: tr, startInSearch: searchOnly
      ) { self.chosen = nil; searchOnly = false }.id(chosen.id)
    } else {
      VStack(alignment: .leading, spacing: 0) {
        ParkSubpageHeader(title: tr("全部站点"), backLabel: tr("返回"), back: close) {
          Button(tr("站点管理")) { managing = true }
        }
        if failed {
          Button(tr("站点加载失败，请重试")) { retry += 1 }.padding()
        } else if let sites {
          if sites.isEmpty { ParkEmptyStateView(icon: "globe", title: tr("暂无内容")) }
          List(displayOrder.ordered(sites)) { site in
            Button {
              searchOnly = false; chosen = site
            } label: {
              VStack(alignment: .leading) {
                Text(site.name ?? site.key)
                if site.unavailable == true { Text(tr("站点加载失败，请重试")).font(.caption) }
              }
            }.contextMenu {
              Button(tr("站点设置")) { options = site }
              if site.search == true { Button(tr("搜索")) { searchOnly = true; chosen = site } }
              Toggle(tr("显示该站点的作品并自动加载"), isOn: Binding(get: { !hidden.contains(site.key) }, set: { value in
                Task {
                  do { hidden = Set(try await session.setHomeSite(site.key, visible: value)) }
                  catch { failed = true }
                }
              }))
            }
          }
        } else {
          ParkPageLoading()
        }
      }.onReceive(NotificationCenter.default.publisher(for: .parkHomeSiteVisibilityChanged)) { _ in
        retry += 1
      }.task(id: retry) {
        failed = false
        do {
          guard let library = InstalledSources.library else { throw CocoaError(.fileNoSuchFile) }
          sites = try await session.sites(library)
          hidden = Set(try await session.privacySettings().homeHiddenSources ?? [])
        } catch { if !Task.isCancelled { failed = true } }
      }.parkSheet(item: $options) { site in
        if let library = InstalledSources.library {
          SiteSettingsPage(session: session, library: library, site: site, locale: locale, tr: tr,
                           changed: { retry += 1 }, signedIn: { options = nil })
        }
      }
    }
  }
}

@MainActor struct ReferenceDirectory: View {
  let session: ProgressSession
  let library: SourceLibrary
  let domain: String
  let sites: [InstalledSite]
  let locale: String
  let incognito: Bool
  let tr: (String) -> String
  let back: () -> Void
  @State private var input = ""
  @State private var keyword: String?
  @State private var source: InstalledSite?

  var body: some View {
    if let keyword {
      AggregateSearchPage(session: session, locale: locale, incognito: incognito, tr: tr,
          back: { self.keyword = nil }, initialKeyword: keyword, category: domain, metadataOnly: true)
    } else if let source {
      SourceResults(session: session, library: library, site: source, locale: locale, incognito: incognito,
                    tr: tr, referenceDomain: domain) { self.source = nil }
    } else {
      VStack(alignment: .leading) {
        HStack { Button(tr("返回"), action: back); Text(tr("搜索作品资料")).font(.headline) }
        HStack {
          TextField(tr(domain == "jav" ? "搜索番号、作品名或演员" : "搜索作品名、标签或作者"), text: $input).onSubmit(submit)
            .accessibilityIdentifier("reference-keyword")
          Button(tr("搜索"), action: submit)
          if !input.isEmpty {Button(tr("清空")){input=""}}
        }
        List(sites) { site in Button(site.name ?? site.key) { source = site } }
      }.padding()
    }
  }

  private func submit() {
    let term = input.trimmingCharacters(in: .whitespacesAndNewlines)
    if !term.isEmpty { keyword = term }
  }
}

@MainActor struct ReferenceDetailPage: View {
  let session: ProgressSession
  let library: SourceLibrary
  let site: InstalledSite
  let id: String
  let locale:String
  let incognito:Bool
  let domain:String?
  let tr: (String) -> String
  let back: () -> Void
  @StateObject private var prompt = SitePrompt()
  @StateObject private var translationPage = TranslationPage()
  @State private var reference: ChartReference?
  @State private var failure: String?
  @State private var attempt = 0

  var body: some View {
    List {
      Button(tr("返回"), action: back)
      if let reference {
        RemoteText(original: reference.title, dictionary: nil, session: session, library: library, locale: locale, page: translationPage).font(.headline)
        ReferenceCodeActions(session:session,code:reference.code,domain:domain,locale:locale,incognito:incognito,tr:tr)
        if let description = reference.description { RemoteText(original: description, dictionary: nil, session: session, library: library, locale: locale, page: translationPage) }
        ReferenceResources(session:session,library:library,site:site,item:reference,locale:locale,translationPage:translationPage,tr:tr).id([site.key,reference.id])
      } else if let failure {
        Text(tr(failure)); Button(tr("重试")) { attempt += 1 }
      }
    }.parkPageLoading(reference == nil && failure == nil).task(id: attempt) {
      failure = nil
      do {
        let result = try await prompt.perform { ticket in
          try await session.referenceDetail(library, site: site, referenceID: id, confirmation: ticket)
        }
        try Task.checkCancellation()
        reference = result
      } catch { if !Task.isCancelled { failure = siteMessage(error) } }
    }.siteConfirmation(prompt, tr: tr)
  }
}

@MainActor struct ReferenceCodeActions:View {
  let session:ProgressSession
  let code:String?
  let domain:String?
  let locale:String
  let incognito:Bool
  let tr:(String)->String
  @State private var searching=false
  @State private var copied=false
  var body:some View {
    if let code=code?.trimmingCharacters(in:.whitespacesAndNewlines),!code.isEmpty {
      Text(code).textSelection(.enabled)
      Button(tr(copied ? "已复制":"复制编号")){
        #if os(iOS)
        UIPasteboard.general.string=code
        #elseif os(macOS)
        NSPasteboard.general.clearContents();NSPasteboard.general.setString(code,forType:.string)
        #endif
        copied=true
      }.accessibilityIdentifier("reference-copy-code")
      Button(tr("跨站查找版本")){searching=true}.accessibilityIdentifier("reference-find-code")
        .parkSheet(isPresented:$searching){
          AggregateSearchPage(session:session,locale:locale,incognito:incognito,tr:tr,back:{searching=false},initialKeyword:code,category:domain,metadataOnly:false)
        }
    }
  }
}

@MainActor struct ReferenceResources:View {
  let session:ProgressSession
  let library:SourceLibrary
  let site:InstalledSite
  let item:ChartReference
  let locale: String
  @ObservedObject var translationPage: TranslationPage
  @StateObject private var labels = TagLabels()
  let tr:(String)->String
  @Environment(\.openURL) private var openURL
  @State private var expanded=false
  @State private var attempt=0
  @State private var rows:[ChartReferenceMagnet]?
  @State private var failure:String?
  @State private var notice:String?
  @State private var copied:String?
  @State private var image:Selection?
  @StateObject private var prompt=SitePrompt()
  private struct Selection:Identifiable { let id:Int }

  var body:some View {
    Group {
      if !item.tags.isEmpty {
        VStack(alignment: .leading) {
          Text(tr("标签")).font(.headline)
          ForEach(item.tags.indices, id: \.self) { index in
            let name = item.tags[index]
            if labels.key == TagPackKey(source: site.key, locale: locale) {
              RemoteText(original: name, dictionary: labels.lookup(name, namespace: ""), session: session,
                         library: library, locale: locale, page: translationPage)
            } else { Text(name) }
          }
        }.loadTagLabels(labels, session: session, source: site.key, locale: locale)
      }
      if let url=item.originalURL {
        Button(tr("打开原站")){
          notice=nil
          openURL(url){ok in if !ok {notice="无法打开原站，请稍后重试"}}
        }.accessibilityIdentifier("reference-open-original")
      }
      if !item.imageURLs.isEmpty {
        DisclosureGroup(tr("预览图")){
          ForEach(item.imageURLs.indices,id:\.self){idx in
            Button(tr("预览图 {index}").replacingOccurrences(of:"{index}",with:String(idx+1))) {image=Selection(id:idx)}
          }
        }.parkSheet(item:$image){selection in
          ReferencePhoto(session:session,library:library,site:site.key,urls:item.imageURLs,start:selection.id,tr:tr,close:{image=nil})
        }
      }
      if site.metadataMagnets {
        DisclosureGroup(tr("磁链资源"),isExpanded:$expanded){
          if let failure {
            Text(tr(failure))
            Button(tr("重试")){self.failure=nil;attempt+=1}.accessibilityIdentifier("reference-retry-magnets")
          } else if let rows {
            if rows.isEmpty { Text(tr("暂无磁链资源")).foregroundStyle(.secondary) }
            ForEach(rows){row in
              VStack(alignment:.leading){
                Text(row.name).font(.headline)
                if !row.info.isEmpty { Text(row.info) }
                if !row.tags.isEmpty { Text(row.tags.joined(separator:" · ")).foregroundStyle(.secondary) }
                HStack {
                  Button(tr(copied==row.id ? "已复制":"复制磁链")){
                    #if os(macOS)
                    NSPasteboard.general.clearContents();NSPasteboard.general.setString(row.url.absoluteString,forType:.string)
                    #else
                    UIPasteboard.general.string=row.url.absoluteString
                    #endif
                    notice=nil;copied=row.id
                  }
                  Button(tr("打开磁链")){notice=nil;openURL(row.url){ok in if !ok {notice="无法打开磁链，请安装支持磁链的应用或复制链接"}}}
                }.buttonStyle(.borderless)
              }
            }
          } else { ProgressView() }
        }.task(id:expanded ? attempt : -1){
          guard expanded,rows==nil else{return}
          do{
            let value=try await prompt.perform{try await session.referenceMagnets(library,site:site,referenceID:item.id,confirmation:$0)}
            try Task.checkCancellation();rows=value;failure=nil
          }catch{if !Task.isCancelled {failure=siteMessage(error)}}
        }.siteConfirmation(prompt,tr:tr)
      }
      if let notice {Text(tr(notice)).foregroundStyle(.secondary)}
    }
  }
}

@MainActor private struct ReferencePhoto:View {
  let session:ProgressSession
  let library:SourceLibrary
  let site:String
  let urls:[URL]
  let tr:(String)->String
  let close:()->Void
  @State private var index:Int
  @State private var image:CGImage?
  @State private var failed=false
  @State private var attempt=0
  init(session:ProgressSession,library:SourceLibrary,site:String,urls:[URL],start:Int,tr:@escaping(String)->String,close:@escaping()->Void){
    self.session=session;self.library=library;self.site=site;self.urls=urls;self.tr=tr;self.close=close;_index=State(initialValue:start)
  }
  var body:some View{
    VStack{
      HStack(spacing: 10) {
        Button(action: close) { Image(systemName: "xmark") }
          .buttonStyle(ParkCircleGlassButtonStyle())
          .accessibilityLabel(tr("关闭"))
        Spacer(minLength: 0)
        ParkGalleryNavigation(index: index, count: urls.count, tr: tr, move: move)
      }
      .parkGlassGroup(spacing: 10)
      .padding(.horizontal, 16)
      .padding(.vertical, 8)
      if let image {
        ParkImageViewer(image: image, title: tr("图片预览"), tr: tr).id(index)
      } else if failed {
        Text(tr("图片加载失败"));Button(tr("重试")){failed=false;attempt+=1}
      }else{ParkPageLoading()}
    }.task(id:[index,attempt]){
      let requested=index
      guard urls.indices.contains(requested) else{failed=true;return}
      do{
        let asset=try await session.siteImage(library,site:site,address:urls[requested].absoluteString)
        let value=try await decodedPage(asset,maxSize:4096)
        try Task.checkCancellation();guard index==requested else{return};image=value
      }catch{if !Task.isCancelled && index==requested{failed=true}}
    }
  }
  private func move(_ off:Int){
    guard urls.indices.contains(index+off) else{return}
    image=nil;failed=false;index+=off
  }
}

private struct SiteListFilter: Equatable {
  var query = ""
  var category = ""
  var active: Bool { !query.isEmpty || !category.isEmpty }

  func matches(_ id: String, _ name: String, _ summary: String, _ domain: String, tr: (String) -> String) -> Bool {
    guard category.isEmpty || category == domain else { return false }
    guard !query.isEmpty else { return true }
    let term = query.trimmingCharacters(in: .whitespacesAndNewlines)
    let title = tr(appleCategoryOptions.first { $0.id == domain }?.label ?? domain)
    return term.isEmpty || [id, name, summary, domain, title].contains { $0.localizedCaseInsensitiveContains(term) }
  }
}

private struct SiteFilterBar: View {
  @Binding var filter: SiteListFilter
  let categories: [String]
  let tr: (String) -> String
  var body: some View {
    HStack {
      ParkSearchCapsule(text: $filter.query, placeholder: tr("搜索站点"), clearLabel: tr("清空"), onSubmit: {})
      Menu {
        Button(tr("全部分类")) { filter.category = "" }
        ForEach(Set(categories).sorted(), id: \.self) { id in
          Button(tr(appleCategoryOptions.first { $0.id == id }?.label ?? id)) { filter.category = id }
        }
      } label: {
        Text(filter.category.isEmpty ? tr("全部分类") :
          tr(appleCategoryOptions.first { $0.id == filter.category }?.label ?? filter.category))
      }
      .buttonStyle(ParkGlassPillButtonStyle())
    }.parkGlassGroup()
  }
}

private struct RepositoryReviewSheet: View {
  let batch: ProgressSession.SiteBatch
  let tr: (String) -> String
  let confirm: () -> Void
  @Environment(\.dismiss) private var dismiss

  private var skipped: some View {
    ForEach(batch.skippedNames.indices, id: \.self) { index in
      Text(verbatim: batch.skippedNames[index]).font(.callout)
    }
  }

  var body: some View {
    VStack(alignment: .leading, spacing: 12) {
      Text(tr("安装并检测") + " (\(batch.sites.count) / \(batch.indices.count))").font(.headline)
      List {
        Text(tr("只安装你信任的站点：站点脚本可以访问网络，并读取它所属站点的登录信息。")).font(.callout)
        Text(tr("仅检测已启用站点的默认列表。检测不会更改站点的启用状态。"))
          .font(.caption).foregroundStyle(.secondary)
        if batch.sites.isEmpty {
          Section(header: Text(tr("未完成") + " (\(batch.skippedNames.count))")) { skipped }
        } else if !batch.skippedNames.isEmpty {
          DisclosureGroup { skipped } label: {
            Text(tr("部分站点未通过检查") + " (\(batch.skippedNames.count))")
          }
        }
        ForEach(batch.sites) { item in
          VStack(alignment: .leading, spacing: 4) {
            Text(ProgressSession.RepositorySite.displayName(item.name, key: item.key, index: batch.indices[item.index]))
              .font(.headline)
            Text(item.key + " · " + (item.previous.map { $0 + " → " } ?? "") + item.version)
            Text(item.host).foregroundStyle(.secondary)
            Text(item.domains.joined(separator: ", ")).font(.caption)
            Text("SHA-256 " + item.sha256).font(.caption2.monospaced()).textSelection(.enabled)
          }
        }
      }
      HStack {
        Button(tr(batch.sites.isEmpty ? "返回" : "取消")) { dismiss() }.buttonStyle(ParkGlassPillButtonStyle())
        Spacer()
        if !batch.sites.isEmpty {
          Button(tr("信任并安装")) { dismiss(); confirm() }.buttonStyle(ParkPrimaryPillButtonStyle())
        }
      }.parkGlassGroup()
    }.padding()
    .parkSheetDetents(false)
    #if os(macOS)
    .frame(minWidth: 420, minHeight: 400)
    #endif
  }
}

private let siteStatuses = [
  ("", "全部状态"), ("available", "可用"), ("unavailable", "不可用"), ("attention", "需处理"),
  ("uncertain", "网络异常"), ("unsupported", "不支持检测"), ("unchecked", "未检测"),
  ("disabled", "已停用"), ("enabled", "已启用")
]

private extension ProgressSession.ManagedSite {
  var statusTitle: String { siteStatuses.first { $0.0 == availability }?.1 ?? "未检测" }
  func matchesStatus(_ status: String) -> Bool {
    switch status {
    case "": return true
    case "disabled": return !enabled
    case "enabled": return enabled
    default: return availability == status
    }
  }
}

@MainActor struct SiteOrderView: View {
  private enum Retry {
    case repository(String), preview, check([String])
  }
  @Environment(\.dynamicTypeSize) private var textSize
  @EnvironmentObject private var displayOrder: SiteDisplayOrder
  let session: ProgressSession
  let library: SourceLibrary
  let locale: String
  let tr: (String) -> String
  let back: () -> Void
  @State private var rows: [ProgressSession.ManagedSite] = []
  @State private var editingSite: ProgressSession.ManagedSite?
  @State private var busy = false
  @State private var editingInPlace = false
  @State private var failed = false
  @State private var confirm = false
  @State private var categories = false
  @State private var measuring = false
  @State private var selecting = false
  @State private var selected = Set<String>()
  @State private var removing = false
  @State private var updates: [ProgressSession.SiteUpdate] = []
  @State private var notice: String?
  @State private var adding = false
  @State private var address = ""
  @State private var repository: [ProgressSession.RepositorySite] = []
  @State private var review: ProgressSession.SiteBatch?
  @State private var applyingUpdates = false
  @State private var autoCheck = false
  @State private var pendingUpdate: ProgressSession.SiteUpdate?

  @State private var filter = SiteListFilter()
  @State private var importFilter = SiteListFilter()
  @State private var selection = Set<Int>()
  @State private var replacements = Set<String>()
  @State private var status = ""
  @State private var operation: Task<Void, Never>?
  @State private var operationTitle = ""
  @State private var batchRequest: Request?
  @State private var unfinished = Set<Int>()
  @State private var retry: Retry?
  @State private var checkedKeys = Set<String>()
  @State private var installedKeys = Set<String>()
  private var repositories: [String] { Set(rows.compactMap(\.repositoryURL)).sorted() }

  private var matching: [ProgressSession.ManagedSite] {
    rows.filter { filter.matches($0.id, $0.name, $0.summary, $0.category, tr: tr) }
  }
  private var visible: [ProgressSession.ManagedSite] { matching.filter { $0.matchesStatus(status) } }
  private var chosen: [ProgressSession.ManagedSite] { visible.filter { selected.contains($0.id) } }
  private var removable: [ProgressSession.ManagedSite] { chosen.filter(\.thirdParty) }
  private var linkKeys: [String] {
    let unlinked = Set(rows.filter { $0.thirdParty && $0.repositoryURL == nil }.map(\.id))
    return repository.filter { $0.linkVersion != nil }.compactMap(\.key).filter { unlinked.contains($0) }
  }

  private func repositoryMetadata(category: String?, type: String?, version: String? = nil) -> String {
    let types = ["video": "视频", "comic": "漫画", "novel": "小说", "voice": "音频",
                 "game": "游戏", "tavern": "酒馆", "article": "文章"]
    var parts: [String] = []
    if let category, !category.isEmpty {
      parts.append(tr(appleCategoryOptions.first { $0.id == category }?.label ?? category))
    }
    if let version, !version.isEmpty { parts.append("v" + version) }
    if let type, !type.isEmpty { parts.append(tr(types[type] ?? type)) }
    return parts.joined(separator: " · ")
  }

  private func start(_ title: String, refresh: Bool = true, retry next: Retry,
                     installing batch: ProgressSession.SiteBatch? = nil,
                     action: @escaping @MainActor () async throws -> Void) {
    guard operation == nil, !busy else { return }
    operationTitle = title
    operation = Task {
      await update(refresh: refresh) {
        retry = next
        try await action()
        retry = nil
      }
      if Task.isCancelled && refresh {
        await Task { await reloadAfterStop(batch) }.value
      }
      if Task.isCancelled { retry = nil }
      batchRequest = nil
      operation = nil
    }
  }

  private func retryFailed() {
    switch retry {
    case .repository(let url): openRepository(url)
    case .preview: previewSelection()
    case .check(let keys): startCheck(keys, afterInstall: !installedKeys.isDisjoint(with: keys))
    case nil: Task { await update {} }
    }
  }

  private func reloadAfterStop(_ batch: ProgressSession.SiteBatch?) async {
    let before = Dictionary(uniqueKeysWithValues: rows.map { ($0.id, $0) })
    await update {}
    guard let batch, !failed, !repository.isEmpty else { return }
    // A cancelled install may already have committed some scripts. Only count the exact
    // reviewed digest and a new installation generation, never a pre-existing copy.
    let reviewed = Dictionary(uniqueKeysWithValues: batch.sites.map { ($0.id, $0.sha256.lowercased()) })
    var committed = Set<String>()
    for row in rows {
      if let digest = row.scriptDigest, reviewed[row.id] == digest,
         let generation = row.installGeneration, before[row.id]?.installGeneration != generation {
        committed.insert(row.id)
      }
    }
    if !committed.isEmpty { changed(clearSummary: false) }
    installedKeys.formUnion(committed)
    retainPending(batch, installed: committed)
  }

  private func beginBatchRequest() -> Request {
    let request = Request()
    batchRequest = request
    return request
  }

  private var operationOverlay: some View {
    VStack(spacing: 12) {
      Text(tr(operationTitle)).multilineTextAlignment(.center).accessibilityHidden(true)
      TimelineView(.periodic(from: .now, by: 0.25)) { _ in
        if let counts = batchRequest?.siteBatchProgress(), counts.total > 0 {
          ProgressView(value: Double(counts.completed), total: Double(counts.total))
            .progressViewStyle(.linear)
            .accessibilityLabel(Text(tr(operationTitle)))
            .accessibilityValue(Text(tr("已完成 {done}/{total} 个站点")
              .replacingOccurrences(of: "{done}", with: String(counts.completed))
              .replacingOccurrences(of: "{total}", with: String(counts.total))))
          Text("\(counts.completed) / \(counts.total)").font(.caption.monospacedDigit()).accessibilityHidden(true)
        } else {
          ProgressView().accessibilityLabel(Text(tr(operationTitle)))
        }
      }
      Button { operation?.cancel() } label: {
        Text(tr("取消")).frame(minWidth: 44, minHeight: 44).contentShape(Rectangle())
      }
    }
    .frame(maxWidth: 240).padding()
    .parkGlassCard(cornerRadius: 20)
    .padding()
  }

  private func startCheck(_ keys: [String], afterInstall: Bool = false) {
    start("检测可用性", retry: .check(keys)) { try await check(keys, afterInstall: afterInstall) }
  }

  private func check(_ keys: [String], afterInstall: Bool = false) async throws {
    if !afterInstall { checkedKeys.removeAll(); installedKeys.removeAll() }
    operationTitle = "检测可用性"
    let applied = try await session.checkSites(library, keys: keys, request: beginBatchRequest())
    // 仅更新检测结果，保留待审阅的插件更新和用户的站点排序。
    checkedKeys.formUnion(applied)
  }

  @ViewBuilder private var checkSummary: some View {
    if !installedKeys.isEmpty || !checkedKeys.isEmpty {
      let counts = Dictionary(grouping: rows.filter { checkedKeys.contains($0.id) }, by: \.availability)
      let report = siteStatuses.compactMap { code, title in
        counts[code].map { tr(title) + " (\($0.count))" }
      }
      let installed = installedKeys.isEmpty ? [] : [tr("已安装") + " (\(installedKeys.count))"]
      Text((installed + report).joined(separator: " · ")).font(.callout)
      let pending = rows.filter { installedKeys.contains($0.id) && $0.availability == "unchecked"
        && $0.enabled }.map(\.id)
      if !failed && !pending.isEmpty {
        Button(tr("检测可用性") + " · " + tr("未检测") + " (\(pending.count))") {
          startCheck(pending, afterInstall: true)
        }
      }
    }
  }

  private func previewSelection() {
    guard !selection.isEmpty else { return }
    start("正在下载并检查站点脚本…", refresh: false, retry: .preview) {
      let batch = try await session.previewSites(library, entries: repository,
        indices: selection.sorted(), replacing: Array(replacements), request: beginBatchRequest())
      if batch.sites.isEmpty { unfinished = Set(batch.indices) }
      review = batch
    }
  }

  // 取消与部分成功共用同一套镜像去重规则，保留尚未提交的手动替换项。
  private func retainPending(_ batch: ProgressSession.SiteBatch, installed: Set<String>) {
    guard batch.indices.allSatisfy({ repository.indices.contains($0) }) else { return }
    let completed = batch.sites.filter { installed.contains($0.id) }
    let urls = Set(completed.map { repository[batch.indices[$0.index]].url })
    let hashes = Set(completed.map { $0.sha256.lowercased() })
    // Mirrors may omit the key, or list an already installed script under another address.
    selection = selection.filter { index in
      let site = repository[index]
      return !installed.contains(site.key ?? "") && !urls.contains(site.url)
        && !hashes.contains(site.sha256?.lowercased() ?? "")
    }
    unfinished = selection
    replacements.formIntersection(selection.compactMap { repository[$0].key })
    if selection.isEmpty { repository = [] }
  }

  private func installBatch(_ batch: ProgressSession.SiteBatch) {
    guard !batch.sites.isEmpty, batch.indices.allSatisfy({ repository.indices.contains($0) }) else { return }
    start("正在安装…", retry: .preview, installing: batch) {
      let keys = try await session.installSites(library, batch: batch, request: beginBatchRequest())
      let installed = Set(keys)
      retainPending(batch, installed: installed)
      guard !keys.isEmpty else { throw SiteReadError.malformed }
      installedKeys.formUnion(installed)
      changed(clearSummary: false)
      status = ""
      filter = SiteListFilter()
      retry = .check(keys)
      try await check(keys, afterInstall: true)
    }
  }

  private var statusControls: some View {
    let candidates = matching
    let counts = candidates.reduce(into: [String: Int]()) { counts, row in
      counts[row.availability, default: 0] += 1
      counts[row.enabled ? "enabled" : "disabled", default: 0] += 1
    }
    return ParkAdaptiveToolbar { _ in
      Menu {
        ForEach(siteStatuses, id: \.0) { item in
          let count = item.0.isEmpty ? candidates.count : counts[item.0, default: 0]
          Button {
            status = item.0
            selected.removeAll()
          } label: {
            let title = tr(item.1) + " (\(count))"
            if status == item.0 { Label(title, systemImage: "checkmark") } else { Text(title) }
          }
          .accessibilityAddTraits(status == item.0 ? .isSelected : [])
        }
      } label: {
        HStack(spacing: 5) {
          Text(tr(siteStatuses.first { $0.0 == status }?.1 ?? "全部状态"))
          Image(systemName: "chevron.down").font(.caption).accessibilityHidden(true)
        }
      }
      .buttonStyle(ParkGlassPillButtonStyle())
      if !selecting {
        let keys = candidates.filter { $0.matchesStatus(status) && $0.enabled }.map(\.id)
        Button(tr("检测可用性") + " (\(keys.count))") {
          startCheck(keys)
        }.buttonStyle(ParkPrimaryPillButtonStyle()).disabled(measuring || keys.isEmpty)
      }
    }
  }

  @ViewBuilder private var actions: some View {
    ScrollView(.horizontal, showsIndicators: false) {
      HStack(spacing: 10) {
        if selecting {
          Button(tr("取消")) { selecting = false; selected.removeAll() }
            .buttonStyle(ParkGlassPillButtonStyle())
          Button(tr(selected.count == visible.count ? "取消全选" : "全选")) {
            selected = selected.count == visible.count ? [] : Set(visible.map(\.id))
          }
            .buttonStyle(ParkGlassPillButtonStyle())
          Menu {
            let keys = chosen.filter { $0.enabled }.map(\.id)
            Button(tr("检测可用性") + " (\(keys.count))") {
              selecting = false
              selected.removeAll()
              startCheck(keys)
            }.disabled(keys.isEmpty)
            Button(tr("启用")) { edit("enable") }
            Button(tr("停用")) { edit("disable") }
            Button(tr("置顶")) { edit("first") }
            Button(tr("置底")) { edit("last") }
            Menu(tr("选择分类")) {
              Button(tr("默认")) { edit("category") }
              ForEach(discoveryDomains(order: [], dimension: "all", media: "all"), id: \.self) { id in
                Button(tr(appleCategoryOptions.first { $0.id == id }?.label ?? id)) { edit("category", id) }
              }
            }
            Button(tr("卸载"), role: .destructive) { removing = true }.disabled(removable.isEmpty)
          } label: {
            Label(tr("批量操作") + " (\(selected.count))", systemImage: "checklist")
          }
          .buttonStyle(ParkPrimaryPillButtonStyle())
          .disabled(selected.isEmpty)
        } else if measuring {
          Button { measuring = false } label: {
            HStack(spacing: 6) { ProgressView().controlSize(.small); Text(tr("取消探测")) }
          }
          .buttonStyle(ParkGlassPillButtonStyle())
        } else {
          Button { selecting = true } label: {
            Label(tr("批量操作"), systemImage: "checklist")
          }
          .buttonStyle(ParkGlassPillButtonStyle())
          .disabled(visible.isEmpty)

          Button { Task { await checkUpdates() } } label: {
            Label(tr("检查更新"), systemImage: "arrow.triangle.2.circlepath")
          }
          .buttonStyle(ParkGlassPillButtonStyle())

          Button { measuring = true } label: {
            Label(tr("测速并自动排序"), systemImage: "speedometer")
          }
          .buttonStyle(ParkGlassPillButtonStyle())
          .disabled(rows.isEmpty)

          Button { categories = true } label: {
            Label(tr("分类顺序"), systemImage: "line.3.horizontal.decrease")
          }
          .buttonStyle(ParkGlassPillButtonStyle())

          if displayOrder.measured {
            Button(tr("恢复原显示顺序")) { displayOrder.clear() }
              .buttonStyle(ParkGlassPillButtonStyle())
          }

          Button { confirm = true } label: {
            Label(tr("恢复默认顺序"), systemImage: "arrow.counterclockwise")
          }
          .buttonStyle(ParkGlassPillButtonStyle())
          .disabled(measuring)
        }
      }
      .parkGlassGroup(spacing: 8)
      .padding(.horizontal)
      .padding(.vertical, 4)
    }
    if let notice { Text(tr(notice)).font(.caption).foregroundStyle(.secondary).padding(.horizontal) }
    if !updates.isEmpty && !selecting {
      Button(tr("更新全部") + " (\(updates.count))") { applyingUpdates = true }
        .buttonStyle(ParkPrimaryPillButtonStyle())
        .padding(.horizontal)
    }
  }

  private func newSites(_ sites: [ProgressSession.RepositorySite]) -> Set<Int> {
    let installed = Set(rows.map(\.id))
    let urls = Set(rows.compactMap(\.pluginURL))
    let digests = Set(rows.compactMap(\.scriptDigest))
    return Set(sites.indices.filter { index in
      let site = sites[index]
      if let key = site.key, installed.contains(key) { return false }
      if let digest = site.sha256, digests.contains(digest.lowercased()) { return false }
      return !urls.contains(site.url)
    })
  }

  private func repositoryLabel(_ url: String) -> String {
    guard let value = URL(string: url), let host = value.host else { return "index.json" }
    return host + value.path
  }

  private func openRepository(_ url: String) {
    adding = false
    address = url
    start("加载中…", refresh: false, retry: .repository(url)) {
      let entries = try await session.repositorySites(library, address: url)
      guard !entries.isEmpty else { throw SiteReadError.malformed }
      address = ""
      repository = entries
      importFilter = SiteListFilter()
      selection = newSites(entries)
      replacements.removeAll()
      unfinished.removeAll()
      checkedKeys.removeAll()
      installedKeys.removeAll()
    }
  }

  private func choice(_ title: String, checked: Bool, change: @escaping () -> Void) -> some View {
    Button(action: change) {
      Label(title, systemImage: checked ? "checkmark.square.fill" : "square")
        #if os(iOS)
        .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading).contentShape(Rectangle())
        #endif
    }
    .buttonStyle(.borderless)
    .accessibilityAddTraits(checked ? .isSelected : [])
  }

  @ViewBuilder private var siteChoices: some View {
    let available = newSites(repository)
    let shown = repository.indices.filter { index in
      let item = repository[index]
      return importFilter.matches(item.key ?? "", item.name, item.description ?? "", item.category ?? "other", tr: tr)
    }
    let only = available.intersection(shown)
    let all = available.isEmpty ? !selection.isEmpty : available.isSubset(of: selection)
    let installed = Dictionary(uniqueKeysWithValues: rows.map { ($0.id, $0.thirdParty) })
    if let url = repository.first?.repositoryUrl { Text(repositoryLabel(url)).font(.caption).lineLimit(2) }
    Text(tr("新站点默认全选，安装后启用。")).font(.caption)
    SiteFilterBar(filter: $importFilter, categories: repository.map { $0.category ?? "other" }, tr: tr)
    HStack {
      choice(tr("全选"), checked: all) {
        if all { selection.removeAll(); replacements.removeAll() } else { selection.formUnion(available) }
      }.disabled(available.isEmpty && selection.isEmpty)
      Spacer()
      Text(tr("已选 {count}").replacingOccurrences(of: "{count}", with: String(selection.count)))
    }
    if importFilter.active {
      Button(tr("仅选当前结果") + " (\(only.count))") {
        selection = only
        replacements.removeAll()
      }.disabled(only.isEmpty)
    }
    HStack {
      Button(tr("取消")) {
        repository = []
        selection.removeAll()
        replacements.removeAll()
        unfinished.removeAll()
        if case .preview? = retry { retry = nil; failed = false }
      }.buttonStyle(ParkGlassPillButtonStyle())
      Spacer()
      Button(tr(!unfinished.isEmpty && selection == unfinished ? "重试失败的站点" : "安装并检测"),
             action: previewSelection)
        .buttonStyle(ParkPrimaryPillButtonStyle()).disabled(selection.isEmpty)
    }.parkGlassGroup()
    if !unfinished.isEmpty { Text(tr("未完成") + " (\(unfinished.count))").foregroundStyle(.secondary) }
    checkSummary
    if shown.isEmpty { Text(tr("没有找到")).foregroundStyle(.secondary) }
    ForEach(shown, id: \.self) { index in
      let site = repository[index]
      let existing = installed[site.key ?? ""]
      VStack(alignment: .leading, spacing: 2) {
        choice(ProgressSession.RepositorySite.displayName(site.name, key: site.key, index: index),
               checked: selection.contains(index)) {
          if selection.remove(index) != nil {
            if let key = site.key { replacements.remove(key) }
          } else {
            if existing == true, let key = site.key {
              selection = selection.filter { repository[$0].key != key }
              replacements.insert(key)
            }
            selection.insert(index)
          }
        }.disabled(!available.contains(index) && existing != true)
        if !available.contains(index) { Text(tr("已安装")).font(.caption) }
        if unfinished.contains(index) { Text(tr("未完成")).font(.caption).foregroundStyle(.secondary) }
        let meta = repositoryMetadata(category: site.category, type: site.type, version: site.version)
        if !meta.isEmpty { Text(meta).font(.caption).foregroundStyle(.secondary) }
        if let summary = site.description, !summary.isEmpty {
          Text(summary).font(.caption).foregroundStyle(.secondary).lineLimit(2)
        }
      }
    }
  }

  @ViewBuilder private var updateList: some View {
    ForEach(updates) { item in
      Button { pendingUpdate = item } label: {
        VStack(alignment: .leading) {
          Text(item.name + " · " + item.version)
          Text(tr(item.thirdParty ? "第三方站点" : "官方站点仓库") + " · " + item.host).font(.caption)
        }
      }
    }
  }

  private func siteControls(_ row: ProgressSession.ManagedSite, index: Int, count: Int, expanded: Bool) -> some View {
    func icon(_ name: String) -> some View {
      Image(systemName: name)
        .frame(minWidth: expanded ? 44 : nil, minHeight: expanded ? 44 : nil)
        .contentShape(Rectangle())
    }
    return HStack(spacing: 10) {
      Button { editingSite = row } label: { icon("gearshape") }
        .accessibilityLabel(Text(tr("站点设置") + " " + row.name))
        .accessibilityIdentifier("managed-options:" + row.id)
      Toggle(tr("启用"), isOn: Binding(get: { row.enabled }, set: { enabled in
        Task { await update(inPlace: true) {
          try await session.setSiteEnabled(library, key: row.id, enabled: enabled)
          displayOrder.clear()
          NotificationCenter.default.post(name: .parkSiteOrderChanged, object: nil)
        } }
      })).labelsHidden().accessibilityLabel(tr("启用") + " " + row.name)
        .accessibilityIdentifier("site-enabled:" + row.id)
      Button { move(index, -1) } label: { icon("arrow.up") }
        .accessibilityLabel(Text(tr("上移") + " " + row.name)).disabled(index == 0)
      Button { move(index, 1) } label: { icon("arrow.down") }
        .accessibilityLabel(Text(tr("下移") + " " + row.name)).disabled(index + 1 == count)
        .accessibilityIdentifier("site-down:" + row.id)
    }
  }

  @ViewBuilder private func siteRow(_ row: ProgressSession.ManagedSite, index: Int, count: Int) -> some View {
    let latency = displayOrder.elapsed[row.id].map { "\(Int(($0 * 1000).rounded())) ms" }
    let disabled = row.enabled ? nil : tr("已停用")
    let status = [latency, tr(row.statusTitle), disabled].compactMap { $0 }.joined(separator: " · ")
    let title = HStack(spacing: 10) {
      ParkSiteBadge(name: row.name, size: 28)
      VStack(alignment: .leading, spacing: 2) {
        Text(row.name).font(.body.weight(.medium))
          .lineLimit(textSize.isAccessibilitySize ? nil : 2)
        Text(status).font(.caption.monospacedDigit()).foregroundStyle(.secondary)
      }.fixedSize(horizontal: false, vertical: true)
    }
    let stacked = VStack(alignment: .leading, spacing: 4) {
      title
      siteControls(row, index: index, count: count, expanded: true)
        .frame(maxWidth: .infinity, alignment: .trailing)
    }
    let inline = HStack(spacing: 10) {
      title
      Spacer(minLength: 0)
      siteControls(row, index: index, count: count, expanded: false)
    }
    if textSize >= .xLarge {
      stacked
    } else if #available(iOS 16.0, macOS 13.0, *) {
      ViewThatFits(in: .horizontal) {
        inline
        stacked
      }
    } else {
      inline
    }
  }

  var body: some View {
    VStack(alignment: .leading, spacing: 6) {
      ParkSubpageHeader(title: tr("站点管理"), backLabel: tr("返回"), back: back) {
        if repository.isEmpty {
          Button { adding = true } label: {
            Label(tr("添加站点"), systemImage: "plus")
          }
          .buttonStyle(ParkPrimaryPillButtonStyle())
          .disabled(measuring || selecting)
        }
      }
      if repository.isEmpty { actions }
      if failed {
        Button(tr("操作失败，请重试"), action: retryFailed)
          .buttonStyle(ParkGlassPillButtonStyle()).padding(.horizontal)
      }
      if busy && !editingInPlace && operation == nil { ProgressView().padding(.horizontal) }
      List {
        if !selecting {
          if repository.isEmpty {
            Toggle(tr("启动时检查插件更新"), isOn: Binding(get: { autoCheck }, set: { value in
              Task { await update(inPlace: true) {
                try await session.setPrivacyPreference("autoSourceUpdates", enabled: value)
                autoCheck = value
              } }
            }))
            .disabled(measuring)
            if !updates.isEmpty { Section(header: Text(tr("确认前请核对插件来源和版本。"))) { updateList } }
          } else {
            Section(header: Text(tr("选择要安装的站点"))) {
              let linked = linkKeys
              if !importFilter.active, !linked.isEmpty, let url = repository.first?.repositoryUrl {
                Text(linked.joined(separator: " · ")).font(.caption).lineLimit(2)
                Button(tr("关联已安装站点并检查更新")) {
                  Task {
                    await update {
                      try await session.linkSites(library, address: url, keys: linked)
                      repository = []
                      selection.removeAll()
                      replacements.removeAll()
                      unfinished.removeAll()
                    }
                    if !failed { await checkUpdates() }
                  }
                }
              }
              siteChoices
            }
          }
        }
        if repository.isEmpty {
          SiteFilterBar(filter: $filter, categories: rows.map(\.category), tr: tr)
            .onChange(of: filter) { _ in selected.removeAll() }
          statusControls
          checkSummary
          if !selecting {
            Text(tr("仅检测已启用站点的默认列表。检测不会更改站点的启用状态。"))
              .font(.caption).foregroundStyle(.secondary)
          }
          let results = visible
          if filter.active || !status.isEmpty {
            Text(results.isEmpty ? tr("没有找到") : "\(results.count) / \(rows.count)").font(.caption)
          }
          ForEach(Array(results.enumerated()), id: \.element.id) { index, row in
            if selecting {
              Toggle(isOn: Binding(get: { selected.contains(row.id) }, set: { value in
                if value { selected.insert(row.id) } else { selected.remove(row.id) }
              })) {
                VStack(alignment: .leading) {
                  Text(row.name)
                  Text(tr(row.statusTitle) + (row.enabled ? "" : " · " + tr("已停用")))
                    .font(.caption).foregroundStyle(.secondary)
                }
              }
            } else {
              siteRow(row, index: index, count: results.count)
                .buttonStyle(.borderless).disabled(measuring)
            }
          }
        }
      }
      .parkPageSurface()
    }
    .parkPageSurface()
    .disabled((busy && !editingInPlace) || operation != nil)
    .allowsHitTesting(!editingInPlace)
    .accessibilityHidden(operation != nil)
    .overlay {
      if operation != nil { operationOverlay }
    }
    .onDisappear { operation?.cancel() }
    .parkSheet(item: $editingSite) { site in
      SiteSettingsPage(session: session, library: library, managed: site, locale: locale, tr: tr)
        .id(site.id)
    }
    .parkSheet(isPresented: $categories) {
      CategoryOrderView(session: session, tr: tr) { categories = false }
    }
    .task {
      await update {}
      if let settings = try? await session.privacySettings() {
        autoCheck = settings.autoSourceUpdates != false
        if autoCheck && settings.incognito != true { await checkUpdates() }
      }
    }
    .parkSheet(isPresented: $adding) {
      VStack(alignment: .leading, spacing: 14) {
        Text(tr("外置插件源")).font(.headline)
        TextField("https://…/index.json", text: $address).textFieldStyle(.roundedBorder)
          #if os(iOS)
          .keyboardType(.URL).textInputAutocapitalization(.never).disableAutocorrection(true)
          #endif
        HStack {
          Button(tr("取消")) { adding = false; address = "" }.buttonStyle(ParkGlassPillButtonStyle())
          Spacer()
          Button(tr("预览")) { openRepository(address.trimmingCharacters(in: .whitespacesAndNewlines)) }
            .buttonStyle(ParkPrimaryPillButtonStyle())
            .disabled(address.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
        }.parkGlassGroup()
        if !repositories.isEmpty {
          List(repositories, id: \.self) { url in
            Button { openRepository(url) } label: {
              Label(repositoryLabel(url), systemImage: "shippingbox").lineLimit(2)
            }.buttonStyle(.borderless)
          }
        }
      }.padding()
      .parkSheetDetents()
      #if os(macOS)
      .frame(minWidth: 400, minHeight: repositories.isEmpty ? 140 : 320)
      #endif
    }
    .parkSheet(item: $review) { batch in
      RepositoryReviewSheet(batch: batch, tr: tr) { installBatch(batch) }
    }
    .alert(tr("卸载所选第三方站点？"), isPresented: $removing) {
      Button(tr("取消"), role: .cancel) {}
      Button(tr("卸载"), role: .destructive) { edit("uninstall") }
    } message: { Text(removable.map(\.name).joined(separator: "\n")) }
    .alert(tr("更新全部"), isPresented: $applyingUpdates) {
      Button(tr("取消"), role: .cancel) {}
      Button(tr("更新全部")) { Task { await install(updates) } }
    } message: { Text(updates.map { $0.name + " " + $0.version + " · " + $0.host }.joined(separator: "\n")) }
    .alert(tr("更新"), isPresented: Binding(get: { pendingUpdate != nil }, set: { if !$0 { pendingUpdate = nil } }),
           presenting: pendingUpdate) { item in
      Button(tr("取消"), role: .cancel) {}
      Button(tr("更新")) { Task { await install([item]) } }
    } message: { item in Text(item.name + " " + item.version + " · " + item.host) }
    .task(id: measuring) {
      guard measuring else { return }
      do { try await displayOrder.measure(session, library: library) }
      catch { if !Task.isCancelled { failed = true } }
      if !Task.isCancelled { measuring = false }
    }
    .alert(tr("恢复站点默认顺序"), isPresented: $confirm) {
      Button(tr("取消"), role: .cancel) {}
      Button(tr("恢复")) { Task { await update {
        try await session.restoreSiteOrder(library)
        displayOrder.clear()
        NotificationCenter.default.post(name: .parkSiteOrderChanged, object: nil)
      } } }
    } message: { Text(tr("将替换当前手动排列的站点顺序，是否继续？")) }
  }

  private func changed(clearSummary: Bool = true) {
    if clearSummary { checkedKeys.removeAll(); installedKeys.removeAll() }
    displayOrder.clear()
    NotificationCenter.default.post(name: .parkSiteOrderChanged, object: nil)
    updates.removeAll()
    notice = nil
  }

  private func edit(_ action: String, _ category: String? = nil) {
    let sites = chosen
    Task { await update {
      defer { changed() }
      try await session.editSites(library, sites: sites, action: action, category: category)
      selecting = false
      selected.removeAll()
    } }
  }

  private func checkUpdates() async {
    await update {
      let result = try await session.siteUpdates(library)
      try Task.checkCancellation()
      updates = result.0
      notice = result.1 ? "部分站点更新失败" : (updates.isEmpty ? "站点已是最新版本" : nil)
    }
  }

  private func install(_ items: [ProgressSession.SiteUpdate]) async {
    await update {
      notice = nil
      for item in items {
        try Task.checkCancellation()
        do {
          try await session.installUpdate(library, update: item)
          updates.removeAll { $0.id == item.id }
          displayOrder.clear()
          NotificationCenter.default.post(name: .parkSiteOrderChanged, object: nil)
        } catch { notice = "部分站点更新失败" }
      }
    }
  }

  private func move(_ index: Int, _ offset: Int) {
    let rows = visible
    guard rows.indices.contains(index + offset) else { return }
    let key = rows[index].id, anchor = rows[index + offset].id
    Task { await update(inPlace: true) {
      try await session.moveSite(library, key: key, anchor: anchor, after: offset > 0)
      displayOrder.clear()
      NotificationCenter.default.post(name: .parkSiteOrderChanged, object: nil)
    } }
  }

  private func refreshRows() async throws {
    let current = try await session.managedSites(library, reusing: rows)
    rows = current
    if !selected.isEmpty { selected.formIntersection(visible.map(\.id)) }
    installedKeys.formIntersection(current.map(\.id))
    checkedKeys.formIntersection(current.filter { $0.availability != "unchecked" }.map(\.id))
    guard !repository.isEmpty else { return }
    let available = newSites(repository)
    let existing = Set(current.filter(\.thirdParty).map(\.id))
    replacements.formIntersection(existing)
    selection = selection.filter { index in
      available.contains(index) || replacements.contains(repository[index].key ?? "")
    }
    unfinished.formIntersection(selection)
  }

  private func update(refresh: Bool = true, inPlace: Bool = false, _ change: () async throws -> Void) async {
    guard !busy else { return }
    busy = true
    failed = false
    retry = nil
    editingInPlace = inPlace
    defer { busy = false; editingInPlace = false }
    do {
      try await change()
      if refresh { try await refreshRows() }
    } catch {
      if !Task.isCancelled {
        failed = true
        if refresh { try? await refreshRows() }
      }
    }
  }
}

@MainActor private struct CategoryOrderView: View {
  let session: ProgressSession
  let tr: (String) -> String
  let close: () -> Void
  @State private var rows: [String] = []
  @State private var confirm = false
  @State private var failed = false
  @State private var saving = false
  @State private var retry = 0

  var body: some View {
    VStack(alignment: .leading) {
      HStack {
        Button(tr("返回")) { if !saving { close() } }
        Text(tr("分类顺序")).font(.headline)
        Spacer()
        Button(tr("恢复默认顺序")) { confirm = true }
      }.padding()
      if failed { Button(tr("重试")) { retry += 1 } }
      List(Array(rows.enumerated()), id: \.element) { index, id in
        let label = tr(appleCategoryOptions.first { $0.id == id }?.label ?? id)
        HStack {
          Text(label)
          Spacer()
          Button { move(index, -1) } label: { Image(systemName: "arrow.up") }
            .accessibilityLabel(Text(tr("上移") + " " + label)).disabled(index == 0)
          Button { move(index, 1) } label: { Image(systemName: "arrow.down") }
            .accessibilityLabel(Text(tr("下移") + " " + label)).disabled(index + 1 == rows.count)
        }.buttonStyle(.borderless)
      }
    }
    .allowsHitTesting(!saving).interactiveDismissDisabled(saving)
    .task(id: retry) {
      do {
        let prefs = try await session.privacySettings()
        rows = discoveryDomains(order: prefs.domainOrder ?? [], dimension: "all", media: "all")
        failed = false
      } catch { if !Task.isCancelled { failed = true } }
    }
    .alert(tr("恢复默认顺序"), isPresented: $confirm) {
      Button(tr("取消"), role: .cancel) {}
      Button(tr("恢复")) { save(discoveryDomains(order: [], dimension: "all", media: "all")) }
    } message: { Text(tr("将替换当前手动排列的分类顺序，是否继续？")) }
  }

  private func move(_ index: Int, _ offset: Int) {
    guard rows.indices.contains(index + offset) else { return }
    var updated = rows
    updated.swapAt(index, index + offset)
    save(updated)
  }

  private func save(_ order: [String]) {
    guard !saving else { return }
    saving = true
    Task {
      defer { saving = false }
      do {
        let json = String(decoding: try JSONEncoder().encode(order), as: UTF8.self)
        try await session.setPreference("domainOrder", json: json)
        rows = order
        NotificationCenter.default.post(name: .parkSiteOrderChanged, object: nil)
        failed = false
      } catch { failed = true }
    }
  }
}

enum SourceResultsMerge {
  static func page<Item, ID: Hashable>(_ current: [Item], _ incoming: [Item], replace: Bool, id: (Item) -> ID) -> [Item] {
    let base = replace ? [] : current
    var seen = Set(base.map(id))
    return base + incoming.filter { seen.insert(id($0)).inserted }
  }
}

/// Keep the same work in view when changing the number of columns.
private struct FirstSiteWork: PreferenceKey {
  struct Anchor: Equatable {
    let id: String
    let top: CGFloat
  }
  static var defaultValue: Anchor? { nil }
  static func reduce(value: inout Anchor?, nextValue: () -> Anchor?) {
    if let next = nextValue(), next.top < (value?.top ?? .greatestFiniteMagnitude) { value = next }
  }
}

#if os(macOS)
/// 按站点用户 ID 展示身份。头像沿用站点图片加载器和封面隐私设置。
@MainActor private struct SiteAuthorRow: View {
  let session: ProgressSession
  let site: InstalledSite
  let author: SiteAuthorPage.Author

  var body: some View {
    HStack {
      ParkCoverImage(session: session, source: site.key, address: author.avatar ?? "",
                     aspect: 1, placeholder: "person.fill")
        .frame(width: 42, height: 42).clipShape(Circle())
      VStack(alignment: .leading) {
        Text(author.name).font(.headline).lineLimit(1)
        Text("UID " + author.id).font(.caption).foregroundStyle(.secondary)
      }
      Spacer()
    }.contentShape(Rectangle())
  }
}

/// 作者查询独立于作品筛选。主页只维护栏目，作品和详情由原结果页负责。
@MainActor private struct SiteAuthors: View {
  let session: ProgressSession
  let library: SourceLibrary
  let site: InstalledSite
  let locale: String
  let incognito: Bool
  let tr: (String) -> String
  let initial: URL?
  let close: () -> Void
  @StateObject private var prompt = SitePrompt()
  @State private var input = ""
  @State private var keyword = ""
  @State private var authors: [SiteAuthorPage.Author] = []
  @State private var stalledPages = 0
  @State private var page = 1
  @State private var more = false
  @State private var profile: URL?
  @State private var owner: SiteAuthorPage.Author?
  @State private var labels: SiteBrowseOptions?
  @State private var tabs: [SiteAuthorPage.Tab] = []
  @State private var selected: URL?
  @State private var problem: String?
  @State private var login = false
  @State private var loading = false
  @State private var request: UUID? = UUID()
  @FocusState private var focused: Bool

  private func submit() {
    keyword = input.trimmingCharacters(in: .whitespacesAndNewlines)
    authors = []
    more = false
    page = 1
    problem = nil
    request = UUID()
  }

  private func back() {
    if initial != nil || profile == nil { close(); return }
    request = nil
    if keyword.contains("://") { keyword = "" }
    profile = nil
    owner = nil
    selected = nil
    problem = nil
    loading = false
  }

  var body: some View {
    VStack(spacing: ParkGap.s) {
      if let owner, let selected {
        HStack {
          SiteAuthorRow(session: session, site: site, author: owner)
          Picker(tr("作品"), selection: Binding(get: { selected }, set: { self.selected = $0 })) {
            ForEach(tabs, id: \.url) { tab in Text(labels?.localized(tab.label) ?? tab.label).tag(tab.url) }
          }.pickerStyle(.segmented).labelsHidden().fixedSize()
        }.padding(.horizontal)
        AnyView(SourceResults(session: session, library: library, site: site, locale: locale,
          incognito: incognito, tr: tr, startingLink: selected, close: back)).id(selected)
      } else {
        HStack {
          Button(action: back) { Image(systemName: "arrow.left") }
            .buttonStyle(ParkCircleGlassButtonStyle()).accessibilityLabel(Text(tr("返回")))
          if initial == nil && profile == nil {
            ParkSearchCapsule(text: $input, placeholder: tr("作者昵称、UID 或主页链接"),
              clearLabel: tr("清空"), accessibilityID: "author-keyword", focus: $focused, onSubmit: submit)
              .onAppear { focused = true }
              .onChange(of: input) { value in
                if value.trimmingCharacters(in: .whitespacesAndNewlines) != keyword {
                  request = nil
                  loading = false
                  keyword = ""
                  problem = nil
                  authors = []
                  more = false
                }
              }
            Button(tr("搜索"), action: submit)
          } else { Text(tr("浏览作者主页")).font(.headline); Spacer() }
        }.padding(.horizontal)
        if let problem {
          Text(tr(problem)).foregroundStyle(.secondary)
          if problem == "昵称搜索需要登录，仍可输入 UID 或主页链接。" {
            Button(tr("去登录")) { login = true }
          } else if problem != "无法识别作者主页链接" {
            Button(tr("重试")) { request = UUID() }
          }
        }
        if loading { ProgressView() }
        if initial == nil && profile == nil {
          if !loading && problem == nil && !keyword.isEmpty && authors.isEmpty && !more {
            Text(tr("没有找到匹配的作者"))
          }
          List {
            ForEach(authors) { author in
              Button {
                profile = author.url
                request = UUID()
              } label: {
                SiteAuthorRow(session: session, site: site, author: author)
              }.buttonStyle(.plain).disabled(loading)
            }
            if more && !loading && problem == nil {
              Button(tr("加载更多")) { page += 1; request = UUID() }
            }
          }
        } else { Spacer() }
      }
    }
    .padding(.vertical).frame(minWidth: 440, idealWidth: 700, minHeight: 340, idealHeight: 580)
    .siteConfirmation(prompt, tr: tr)
    .task(id: request) { if request != nil { await load() } }
    .sheet(isPresented: $login) {
      SiteSettingsPage(session: session, library: library, site: site, locale: locale, tr: tr,
                       changed: {}, signedIn: { login = false; request = UUID() })
    }
  }

  /// 粘贴的链接先走同站解析。每次提交取消上一次读取，翻页仅追加新的 UID。
  private func load() async {
    loading = true
    defer { if !Task.isCancelled { loading = false } }
    problem = nil
    do {
      var address = initial ?? profile
      guard address != nil || !keyword.isEmpty else { return }
      if initial == nil && (profile != nil || keyword.contains("://")) {
        let link = profile?.absoluteString ?? keyword
        guard link.hasPrefix("https://"), !link.contains(where: \.isWhitespace) else {
          problem = "无法识别作者主页链接"
          return
        }
        let target = try await prompt.perform { ticket in
          try await session.contentLink(library, source: site, address: link,
                                        confirmation: ticket, currentSiteOnly: true)
        }
        try Task.checkCancellation()
        guard case .search(_, let url) = target else { problem = "无法识别作者主页链接"; return }
        address = url
        profile = url
      }
      let result = try await prompt.perform { ticket in
        try await session.siteAuthors(library, site: site, keyword: keyword, profile: address,
                                      page: page, confirmation: ticket)
      }
      try Task.checkCancellation()
      if address != nil {
        let options = try await session.browseOptions(library, site: site.key, locale: locale)
        try Task.checkCancellation()
        tabs = result.tabs ?? []
        owner = result.items.first
        selected = result.selected
        labels = options
      } else {
        let previous = page == 1 ? 0 : authors.count
        authors = SourceResultsMerge.page(authors, result.items, replace: page == 1, id: \.id)
        stalledPages = authors.count > previous ? 0 : (page == 1 ? 1 : stalledPages + 1)
        more = result.hasNext && stalledPages < 3 && (result.total.map { authors.count < $0 } ?? true)
      }
    } catch {
      guard !Task.isCancelled else { return }
      problem = (error as? SourceFailure) == .LoginRequired && initial == nil && profile == nil
        ? "昵称搜索需要登录，仍可输入 UID 或主页链接。" : siteMessage(error)
    }
  }
}
#endif

// Only the current route in this window can reuse a bookmark. No response
// bodies, pagination tokens, credentials or reader instances survive a switch.
struct SiteBrowseBookmark {
  let feed: String?
  let keyword: String
  let filterSearch: Bool
  let listMode: Bool?
  let local: SiteResultFilters
  let preset: SiteFilterPreset?
  let remembered: Bool
  let anchor: String?
  let page: Int
  var directory = false

  static func safeFilters(_ values: [String: PluginOptionValue], definitions: [PluginOption],
                          excluding: Set<String>) -> [String: PluginOptionValue] {
    var excluded = excluding
    for field in definitions where field.secret == true || field.type == "password" {
      excluded.insert(field.key)
    }
    // A dependent choice can also identify a private or directory value.
    for _ in definitions {
      let before = excluded.count
      for field in definitions where !excluded.isDisjoint(with: field.dependsOn ?? []) {
        excluded.insert(field.key)
      }
      if excluded.count == before { break }
    }
    let allowed = Set(definitions.map(\.key)).subtracting(excluded)
    return values.filter { allowed.contains($0.key) }
  }

  func canResume(feeds: Set<String>, supportsSearch: Bool, searchOnly: Bool) -> Bool {
    if !keyword.isEmpty || filterSearch { return supportsSearch }
    if searchOnly { return false }
    return feed.map(feeds.contains) ?? false
  }
}

// This value lives only in a window. A choice from a live list is never put
// into a form, or used as a request parameter, until that list offers it again.
struct DirectoryVisit {
  private struct Field: Equatable {
    let key: String
    let many, dynamic: Bool
    let parents: Set<String>

    func accepts(_ value: PluginOptionValue, in rows: [PluginOption.Choice]) -> Bool {
      let offered = Set(rows.map(\.value))
      guard !offered.isEmpty else { return false }
      if many {
        guard case .list(let items) = value else { return false }
        return items.allSatisfy(offered.contains)
      }
      return offered.contains(value)
    }
  }

  let feed: String
  let option: String
  private let fields: [Field]
  let choices: [String: PluginOptionValue]
  private(set) var anchor: String?
  private(set) var page = 1
  private var context: [String: PluginOptionValue]?

  // Reject missing, private or cyclic dependencies, including indirect ones.
  private static func schema(_ definitions: [PluginOption], keys: Set<String>) -> [Field]? {
    var pending = definitions.filter { keys.contains($0.key) }
    guard pending.count == keys.count, Set(pending.map(\.key)) == keys else { return nil }
    var ordered: [Field] = []
    var resolved = Set<String>()
    while !pending.isEmpty {
      guard let index = pending.firstIndex(where: { resolved.isSuperset(of: $0.dependsOn ?? []) }) else { return nil }
      let field = pending.remove(at: index)
      guard field.secret != true, field.keywordDependent != true,
            ["select", "multi"].contains(field.type ?? "select") else { return nil }
      ordered.append(Field(key: field.key, many: field.type == "multi", dynamic: field.dynamic == true,
                           parents: Set(field.dependsOn ?? [])))
      resolved.insert(field.key)
    }
    return ordered
  }

  // A partial draft can keep a verified parent while its children are loading.
  init?(feed: String, option: String, keys: Set<String>, definitions: [PluginOption],
        values: [String: PluginOptionValue], unbounded: Bool, anchor: String?, page: Int,
        offered: ((PluginOption) -> [PluginOption.Choice]?)? = nil) {
    guard keys.contains(option), let fields = Self.schema(definitions, keys: keys) else { return nil }
    var choices = [String: PluginOptionValue]()
    for field in fields {
      guard let definition = definitions.first(where: { $0.key == field.key }),
            field.parents.isSubset(of: choices.keys), let value = values[field.key],
            let rows = field.dynamic ? offered?(definition) : definition.values,
            field.accepts(value, in: rows) else {
        if offered == nil { return nil }
        continue
      }
      choices[field.key] = value
    }
    guard !choices.isEmpty else { return nil }
    self.feed = feed
    self.option = option
    self.fields = fields
    self.choices = choices
    setPosition(values: values, definitions: definitions, unbounded: unbounded, anchor: anchor, page: page)
  }

  func valid(feed: String, option: String, keys: Set<String>, definitions: [PluginOption]) -> Bool {
    guard self.feed == feed, self.option == option, fields == Self.schema(definitions, keys: keys) else { return false }
    for field in fields where !field.dynamic {
      guard let value = choices[field.key] else { continue }
      guard let rows = definitions.first(where: { $0.key == field.key })?.values,
            field.accepts(value, in: rows) else { return false }
    }
    return true
  }

  // Process parents before children, using only the current form's choice cache.
  // A nil list is still loading. A missing value must be explicitly reselected.
  func restore(into values: inout [String: PluginOptionValue], definitions: [PluginOption],
               loaded: (PluginOption, [String: PluginOptionValue]) -> [PluginOption.Choice]?) -> Bool {
    guard valid(feed: feed, option: option, keys: Set(fields.map(\.key)), definitions: definitions) else { return false }
    var verified = Set<String>()
    var unavailable = false
    for field in fields {
      guard field.parents.isSubset(of: verified), let value = choices[field.key],
            let definition = definitions.first(where: { $0.key == field.key }),
            let rows = field.dynamic ? loaded(definition, values) : definition.values else { continue }
      guard field.accepts(value, in: rows) else { unavailable = true; continue }
      values[field.key] = value
      verified.insert(field.key)
    }
    return unavailable
  }

  private func positionSafe(_ values: [String: PluginOptionValue], definitions: [PluginOption]) -> Bool {
    let keys = Set(fields.map(\.key))
    let all = Set(definitions.map(\.key))
    guard keys == Set(choices.keys), valid(feed: feed, option: option, keys: keys, definitions: definitions),
          choices.allSatisfy({ values[$0.key] == $0.value }), Set(values.keys) == all,
          let schema = Self.schema(definitions, keys: all) else { return false }
    for field in schema where !keys.contains(field.key) {
      guard !field.dynamic, let value = values[field.key],
            let rows = definitions.first(where: { $0.key == field.key })?.values,
            field.accepts(value, in: rows) else { return false }
    }
    return true
  }

  mutating func setPosition(values: [String: PluginOptionValue], definitions: [PluginOption],
                            unbounded: Bool, anchor: String?, page: Int) {
    context = unbounded && positionSafe(values, definitions: definitions) ? values : nil
    self.anchor = context == nil ? nil : anchor
    self.page = context == nil ? 1 : max(1, page)
  }

  func matches(_ values: [String: PluginOptionValue], definitions: [PluginOption], unbounded: Bool) -> Bool {
    unbounded && context == values && positionSafe(values, definitions: definitions)
  }
}

@MainActor final class LibraryDetailPath {
  var draft = ""
  var bookmark: SiteBrowseBookmark?
  private(set) var directoryParent: SiteBrowseBookmark?
  var directoryVisit: DirectoryVisit?
  var firstWorkID: String?
  var selectedID: String? {
    didSet { if selectedID != oldValue { chapter = nil } }
  }
  var chapter: ChapterKey?

  // Reopen the chooser. The user must confirm before any directory results are requested.
  func rememberDirectory(feed: String, listMode: Bool?, local: SiteResultFilters, hasOrigin: Bool) {
    if bookmark?.directory != true { directoryParent = hasOrigin ? bookmark : nil }
    firstWorkID = nil
    bookmark = SiteBrowseBookmark(feed: feed, keyword: "", filterSearch: false, listMode: listMode,
                                  local: local, preset: nil, remembered: false, anchor: nil, page: 1,
                                  directory: true)
  }

  func leaveDirectory() {
    directoryVisit = nil
    directoryParent = nil
    if bookmark?.directory == true { bookmark = nil }
  }

  func clear() {
    draft = ""
    directoryVisit = nil
    directoryParent = nil
    bookmark = nil
    firstWorkID = nil
    selectedID = nil
    chapter = nil
  }
}

@MainActor struct SourceResults: View {
  @Environment(\.dataSavingMode) private var savingMode
  @Environment(\.onlineSearchSuggestions) private var suggestionsEnabled
  @FocusState private var inputFocused: Bool
  @State private var composing = false
  @State private var suggestions: [SiteQuerySuggestion] = []
  @State private var suggestedFor: [String] = []
  let session: ProgressSession
  let library: SourceLibrary
  let site: InstalledSite
  let locale: String
  let incognito: Bool
  let tr: (String) -> String
  var startingTag: DetailSearchTag? = nil
  var startingLink: URL? = nil
  var referenceDomain: String? = nil
  var startInSearch = false
  var libraryPath: LibraryDetailPath? = nil
  let close: () -> Void
  @State private var restoredLibraryPath = false
  @State private var accountRevision = 0
  @State private var pendingBookmark: SiteBrowseBookmark?
  @State private var resultPages: [String: Int] = [:]
  @State private var previousPage: Int?
  @State private var previousAnchor: String?
  @State private var filterSearch = false
  @State private var input = ""
  @State private var keyword = ""
  @State private var works: [SiteWork] = []
  @State private var blockedIDs = Set<String>()
  @State private var statuses: [String: WorkCardStatus] = [:]
  @State private var replacingResults = false
  @State private var voiceForm = "all"
  @State private var voiceLanguage = "all"
  private enum DirectoryStage { case closed, choosing, results }
  @State private var directoryStage = DirectoryStage.closed
  @State private var showDirectorySearch = false
  @State private var directoryTitle = ""
  private struct DirectoryOrigin {
    let feed: String
    var works: [SiteWork]
    let statuses: [String: WorkCardStatus]
    let values: [String: PluginOptionValue]
    let limits: [String: [String: String]]
    let dates: ClosedRange<Date>?
    let local: SiteResultFilters
    let page: Int
    let cursor: String?
    let visited: Set<String>
    let next: Bool
    let paused: Bool
    let emptyPages: Int
    let anchor: String?
    let resultPages: [String: Int]
    let previousPage: Int?
    let previousAnchor: String?
    let revealBlocked: Bool
  }
  @State private var directoryOrigin: DirectoryOrigin?
  @State private var restoredScope: String?
  @State private var firstWorkID: String?
  @State private var rejectedPreset: [String: [String: PluginOptionValue]] = [:]
  @StateObject private var directoryPrompt = SitePrompt()
  @State private var returnWorkID: String?
  @State private var selected: SiteWork?
  @State private var linkRequest: String?
  #if os(macOS)
  @State private var showAuthors = false
  @State private var authorProfile: URL?
  #endif
  @State private var randomTarget: String?
  @State private var randomRequest: UUID?
  @State private var randomError: String?
  @StateObject private var randomPrompt = SitePrompt()
  @State private var page = 1
  @State private var cursor: String?
  @State private var visitedCursors = Set<String>()
  @State private var next = false
  @State private var emptyPages = 0
  @State private var paused = false
  @State private var loading = true
  @State private var catalog: SiteBrowseOptions?
  @State private var chosenFeed: String?
  @State private var filters: [String: [String: PluginOptionValue]] = [:]
  @State private var limits: [String: [String: [String: String]]] = [:]
  @State private var dateRanges: [String: ClosedRange<Date>] = [:]
  @State private var remembered: Set<String> = []
  @State private var showFilters = false
  @State private var preparingFilters = false
  @State private var settingsChanged = false
  @State private var showLogin = false
  @State private var albumScope: Data?
  @State private var showShorts = false
  @State private var shortStart: String?
  @State private var shortDetail: SiteWork?
  @StateObject private var filterLabels = TagLabels()
  @Environment(\.autoTranslateContent) private var automaticTranslation
  @StateObject private var translationPage = TranslationPage()
  @State private var layoutOverride: Bool?
  private var listMode: Bool {
    if let layoutOverride { return layoutOverride }
    if !works.isEmpty && works.allSatisfy({ $0.mediaKind == "novel" }) { return true }
    let layout = catalog?.browseLayout ?? site.browseLayout
    return layout == "list" || (layout != "grid" && site.mediaType == "novel")
  }
  @Environment(\.sizeCategory) private var textSize
  @State private var confirmReveal = false
  private var allowsGrid: Bool {
    referenceDomain == nil && site.mediaType != "article"
  }
  @State private var scrollToTopToken = 0
  @State private var showPageJump = false
  @State private var pageInput = ""
  @State private var jumpTarget: Int?
  @State private var hidePreviewItems = false
  @State private var revealBlocked = false
  @State private var problem: String?
  @State private var attempt = 0
  @State private var delivered: Int?
  @StateObject private var prompt = SitePrompt()
  @StateObject private var filterPrompt = SitePrompt()

  private var suggestionKey: [String] {
    guard site.searchSuggestions, site.search == true, referenceDomain == nil, startingLink == nil,
          selected == nil, randomTarget == nil else { return [] }
    return SearchSuggestionInput.key(input, locale: locale, sites: [site.key],
      enabled: suggestionsEnabled, incognito: incognito, focused: inputFocused, composing: composing)
  }

  private var showsSearchField: Bool {
    directoryStage != .choosing && (site.search == true || referenceDomain != nil && site.metadataSearch) && startingLink == nil
  }

  private var searchField: some View {
    VStack(spacing: ParkGap.xs) {
      ParkSearchCapsule(text: $input,
        placeholder: tr("在 {source} 中搜索").replacingOccurrences(of: "{source}", with: site.name ?? site.key),
        clearLabel: tr("清空"), accessibilityID: "site-keyword", focus: $inputFocused, onSubmit: submit)
        .modifier(SearchComposition(focused: inputFocused, marked: $composing))
        .onChange(of: input) { value in
          if linkRequest != value.trimmingCharacters(in: .whitespacesAndNewlines) { linkRequest = nil }
          if !composing && value.isEmpty && !keyword.isEmpty { submit() }
        }
        .submitLabel(.search)
      if !suggestions.isEmpty, !suggestionKey.isEmpty, suggestionKey == suggestedFor {
        ScrollView {
          LazyVStack(spacing: 0) {
            ForEach(suggestions, id: \.keyword) { option in
              ParkResultLink(title: option.label, subtitle: option.subtitle, icon: "magnifyingglass") {
                input = option.keyword
                submit()
              }
            }
          }
        }
        .frame(maxHeight: min(196, CGFloat(suggestions.count) * 68))
      }
    }
    .padding(.horizontal)
    .task(id: suggestionKey) {
      let key = suggestionKey
      suggestedFor = key
      suggestions = []
      guard let word = key.first else { return }
      do {
        try await Task.sleep(nanoseconds: 300_000_000)
        guard key == suggestionKey else { return }
        let matches = try await prompt.perform { ticket in
          try await session.querySuggestions(library, site: site, keyword: word, locale: locale, confirmation: ticket)
        }
        guard !Task.isCancelled, key == suggestionKey else { return }
        suggestions = matches
      } catch { /* Suggestions are optional. The submitted search remains available. */ }
    }
  }

  private var feed: String? { chosenFeed ?? site.entryFeed?.key }
  private var searchOnly: Bool {
    startInSearch || (savingMode.searchOnlySources && startingLink == nil && referenceDomain == nil)
  }
  private var awaitingSearch: Bool { searchOnly && (site.search != true || keyword.isEmpty && !filterSearch) }
  private var searching: Bool { searchOnly || !keyword.isEmpty || filterSearch || startingLink != nil }
  private var scope: String { !searching ? "feed:" + (feed ?? "") : "search" }
  private var commonRules: [String: SiteCommonRule] {
    if startingLink != nil { return [:] }
    if searching { return catalog?.searchCommonFilters ?? [:] }
    return catalog?.feeds.first { $0.key == feed }?.commonFilters ?? [:]
  }
  private var sharedDimensions: Set<String> {
    guard !searching, let catalog, catalog.feeds.count > 1 else { return [] }
    return Set(commonRules.keys.filter { dimension in
      catalog.feeds.allSatisfy { $0.commonFilters?[dimension] == commonRules[dimension] }
    })
  }
  private var definitions: [PluginOption] {
    if startingLink != nil { return [] }
    if searching { return catalog?.searchFilters ?? [] }
    return catalog?.feeds.first { $0.key == feed }?.options ?? []
  }

  private var channel: SiteBrowseOptions.Feed? {
    guard !searching, referenceDomain == nil else { return nil }
    return catalog?.feeds.first { $0.key == feed }
  }

  // 相册按当前栏目或搜索条件判断，不影响站点的其他栏目。
  private var offersAlbum: Bool {
    guard site.album, channel?.albumAvailable != false else { return false }
    return !definitions.contains { option in
      let value = filters[scope]?[option.key] ?? option.defaultValue
      return option.values?.contains { $0.value == value && $0.albumAvailable == false } == true
    }
  }

  private var localFilters: SiteResultFilters {
    SiteResultFilters(voice: site.mediaType == "voice" && referenceDomain == nil,
                      previews: site.previewContent, form: voiceForm, language: voiceLanguage,
                      hidePreviews: hidePreviewItems)
  }

  private var activeFilterCount: Int {
    let hidden = channel?.directoryKeys ?? []
    let values = filters[scope] ?? rejectedPreset[scope] ?? SiteBrowseOptions.defaults(definitions)
    let fields = definitions.filter { !hidden.contains($0.key) && values[$0.key] != $0.defaultValue }
    let boundaries = limits[scope]?.values.filter { $0.values.contains { !$0.isEmpty } }.count ?? 0
    return localFilters.count + fields.count + boundaries + (dateRanges[scope] == nil ? 0 : 1)
  }

  private func saveBookmark() {
    guard !incognito, let libraryPath, restoredLibraryPath else { return }
    if !composing { libraryPath.draft = input }
    if settingsChanged { libraryPath.clear(); return }
    guard catalog != nil else { return }
    if directoryStage != .closed, let feed {
      if directoryStage == .results, let channel, let option = channel.directoryOption {
        let anchor = selected?.id ?? previousAnchor ?? returnWorkID ?? firstWorkID
        let values = filters[scope] ?? [:]
        let position = anchor.flatMap { resultPages[$0] } ?? previousPage ?? 1
        if var visit = libraryPath.directoryVisit,
           visit.valid(feed: feed, option: option.key, keys: channel.directoryKeys, definitions: definitions),
           visit.choices.allSatisfy({ values[$0.key] == $0.value }) {
          visit.setPosition(values: values, definitions: definitions, unbounded: unboundedDirectory,
                            anchor: anchor, page: position)
          libraryPath.directoryVisit = visit
        } else {
          libraryPath.directoryVisit = DirectoryVisit(feed: feed, option: option.key, keys: channel.directoryKeys,
            definitions: definitions, values: values, unbounded: unboundedDirectory,
            anchor: anchor, page: position)
        }
      }
      libraryPath.rememberDirectory(feed: feed, listMode: layoutOverride, local: localFilters,
                                    hasOrigin: directoryOrigin != nil)
      return
    }
    // A cancelled or failed dynamic lookup must not replace a pending preset with defaults.
    if let pendingBookmark {
      libraryPath.bookmark = pendingBookmark
      return
    }
    let anchor = selected?.id ?? previousAnchor ?? returnWorkID ?? firstWorkID
    var preset: SiteFilterPreset?
    if let values = filters[scope], let common = try? SiteCommonRule.validated(limits[scope] ?? [:], rules: commonRules) {
      let safe = SiteBrowseBookmark.safeFilters(values, definitions: definitions, excluding: channel?.directoryKeys ?? [])
      preset = SiteFilterPreset(filters: safe, common: common, dates: dateRanges[scope])
    }
    libraryPath.bookmark = SiteBrowseBookmark(feed: feed, keyword: keyword, filterSearch: filterSearch,
      listMode: layoutOverride, local: localFilters, preset: preset, remembered: remembered.contains(scope),
      anchor: anchor, page: anchor.flatMap { resultPages[$0] } ?? previousPage ?? 1)
  }

  private func resumeBookmark(_ options: SiteBrowseOptions) -> SiteBrowseBookmark? {
    guard !incognito, let saved = libraryPath?.bookmark else { return nil }
    guard saved.canResume(feeds: Set(options.feeds.map(\.key)), supportsSearch: site.search == true,
                          searchOnly: searchOnly),
          !saved.directory || options.feeds.contains(where: { $0.key == saved.feed && $0.directoryOption != nil }) else {
      libraryPath?.leaveDirectory()
      returnWorkID = nil
      return nil
    }
    let originalScope = scope
    if let key = saved.feed, options.feeds.contains(where: { $0.key == key }) { chosenFeed = key }
    returnWorkID = libraryPath?.selectedID ?? saved.anchor ?? returnWorkID
    keyword = saved.keyword
    filterSearch = saved.filterSearch
    if scope != originalScope { restoredScope = scope }
    layoutOverride = saved.listMode
    voiceForm = saved.local.form
    voiceLanguage = saved.local.language
    hidePreviewItems = saved.local.hidePreviews
    if saved.page > 1 {
      previousPage = saved.page
      previousAnchor = saved.anchor
    }
    return saved
  }

  private func captureDirectoryOrigin() {
    guard directoryStage == .closed, !loading, problem == nil, let feed, let values = filters[scope] else { return }
    saveBookmark()
    directoryOrigin = DirectoryOrigin(feed: feed, works: works, statuses: statuses, values: values,
      limits: limits[scope] ?? [:], dates: dateRanges[scope], local: localFilters, page: page, cursor: cursor, visited: visitedCursors,
      next: next, paused: paused, emptyPages: emptyPages, anchor: firstWorkID, resultPages: resultPages,
      previousPage: previousPage, previousAnchor: previousAnchor, revealBlocked: revealBlocked)
  }

  private func leaveDirectory(restore: Bool = false) {
    libraryPath?.leaveDirectory()
    directoryStage = .closed
    directoryTitle = ""
    guard let previous = directoryOrigin else { return }
    directoryOrigin = nil
    let originalScope = "feed:" + previous.feed
    filters[originalScope] = previous.values
    limits[originalScope] = previous.limits
    dateRanges[originalScope] = previous.dates
    guard restore else { return }
    if scope != originalScope { restoredScope = originalScope }
    chosenFeed = previous.feed
    works = previous.works
    statuses = previous.statuses
    page = previous.page
    cursor = previous.cursor
    visitedCursors = previous.visited
    next = previous.next
    paused = previous.paused
    emptyPages = previous.emptyPages
    returnWorkID = previous.anchor
    resultPages = previous.resultPages
    previousPage = previous.previousPage
    previousAnchor = previous.previousAnchor
    firstWorkID = previous.anchor
    voiceForm = previous.local.form
    voiceLanguage = previous.local.language
    hidePreviewItems = previous.local.hidePreviews
    revealBlocked = previous.revealBlocked
    replacingResults = false
    cancelJump()
  }

  private func goBack() {
    if directoryStage == .results {
      saveBookmark()
      cancelJump()
      directoryStage = .choosing
      return
    }
    if directoryStage == .choosing {
      if directoryOrigin != nil {
        leaveDirectory(restore: true)
        return
      }
      // After a sidebar switch the original page and cursors are gone. Revalidate its
      // saved filters and load page one, leaving any lengthy jump to the user.
      if let catalog, let parent = libraryPath?.directoryParent,
         parent.canResume(feeds: Set(catalog.feeds.map(\.key)), supportsSearch: site.search == true,
                          searchOnly: searchOnly) {
        leaveDirectory()
        libraryPath?.bookmark = parent
        revealBlocked = false
        restartResults()
        pendingBookmark = resumeBookmark(catalog)
        filters[scope] = nil
        limits[scope] = nil
        dateRanges[scope] = nil
        remembered.remove(scope)
        return
      }
      if channel?.directory?.mode == "shortcut" {
        leaveDirectory()
        filters[scope] = nil
        restartResults()
        return
      }
    }
    if !keyword.isEmpty && !searchOnly && startingTag == nil && feed != nil {
      input = ""
      submit()
      return
    }
    close()
  }

  @ViewBuilder private var headerBar: some View {
    HStack(spacing: 10) {
      Button(action: goBack) {
        Image(systemName: "arrow.left")
      }
      .buttonStyle(ParkCircleGlassButtonStyle())
      .accessibilityLabel(Text(tr("返回")))

      VStack(alignment: .leading, spacing: 2) {
        Text(site.name ?? site.key).font(.title3.bold()).lineLimit(1)
        if !keyword.isEmpty {
          Text(tr("搜索") + " · " + keyword).font(.caption).foregroundStyle(.secondary).lineLimit(1)
        } else if directoryStage == .results && !directoryTitle.isEmpty {
          Text(directoryTitle).font(.caption).foregroundStyle(.secondary).lineLimit(1)
        }
      }
      Spacer(minLength: 0)

      if directoryStage == .choosing && site.search == true && startingLink == nil {
        Button { showDirectorySearch = true } label: {
          Image(systemName: "magnifyingglass")
        }
        .buttonStyle(ParkCircleGlassButtonStyle())
        .accessibilityLabel(Text(tr("在此站点搜索")))
        .accessibilityIdentifier("directory-search-works")
        .parkSheet(isPresented: $showDirectorySearch) {
          // 独立站内搜索保留背后的目录、勾选和滚动位置。
          AnyView(SourceResults(session: session, library: library, site: site, locale: locale, incognito: incognito,
            tr: tr, startInSearch: true, close: { showDirectorySearch = false }))
            #if os(macOS)
            .frame(minWidth: 420, idealWidth: 660, minHeight: 320, idealHeight: 560)
            #endif
        }
      }
      if directoryStage != .choosing {
        Button { refreshResults() } label: {
          Image(systemName: "arrow.clockwise")
        }
        .buttonStyle(ParkCircleGlassButtonStyle())
        .accessibilityLabel(Text(tr("刷新")))
        .accessibilityIdentifier("site-results-refresh")
        .disabled(loading || awaitingSearch || (keyword.isEmpty && !filterSearch && startingLink == nil && feed == nil))

        if allowsGrid {
          Button {
            ParkHaptics.selection()
            returnWorkID = firstWorkID
            layoutOverride = !listMode
          } label: {
            Image(systemName: listMode ? "square.grid.2x2" : "list.bullet")
          }
          .buttonStyle(ParkCircleGlassButtonStyle())
          .accessibilityLabel(Text(tr(listMode ? "切换为网格" : "切换为列表")))
        }
      }

      Menu {
        if directoryStage != .choosing && referenceDomain == nil && !awaitingSearch && rejectedPreset[scope] == nil {
          Button(tr("跳转指定页")) {
            pageInput = String(page)
            showPageJump = true
          }.disabled(loading)
          Button {
            if revealBlocked {
              revealBlocked = false
              restartResults()
            } else { confirmReveal = true }
          } label: {
            Label(tr(revealBlocked ? "隐藏已屏蔽内容" : "显示已屏蔽内容"),
                  systemImage: revealBlocked ? "eye.slash" : "eye")
          }
        }
        Button {
          translationPage.toggle(automatic: automaticTranslation)
        } label: {
          Label(tr((translationPage.override ?? automaticTranslation) ? "显示原文（仅当前页面）" : "内容翻译"),
                systemImage: "character.book.closed")
        }
        if directoryStage != .choosing {
          Button { scrollToTopToken += 1 } label: {
            Label(tr("回到顶部"), systemImage: "arrow.up.to.line")
          }
        }
        if catalog?.hasSettings == true {
          Button { showLogin = true } label: {
            Label(tr("站点设置"), systemImage: "gearshape")
          }
        }
        if directoryStage != .choosing, rejectedPreset[scope] == nil, offersAlbum, catalog != nil, startingLink == nil, !awaitingSearch, searching || feed != nil {
          Button { openAlbum() } label: {
            Label(tr("相册"), systemImage: "photo.on.rectangle")
          }
        }
        if directoryStage != .choosing, rejectedPreset[scope] == nil, site.category == "shortvideo", site.nativeVideo, catalog != nil, !awaitingSearch {
          Button { shortStart = nil; showShorts = true } label: {
            Label(tr("短视频模式"), systemImage: "play.square.stack")
          }
          .accessibilityIdentifier("short-range")
        }
        if !searchOnly && site.random && startingTag == nil && startingLink == nil {
          Button {
            randomError = nil
            randomRequest = randomRequest == nil ? UUID() : nil
          } label: {
            Label(tr(randomRequest == nil ? "随机一部" : "取消"), systemImage: "shuffle")
          }
        }
      } label: {
        Image(systemName: "ellipsis")
      }
      .buttonStyle(ParkCircleGlassButtonStyle())
      .accessibilityLabel(Text(tr("更多")))
    }
    .parkGlassGroup(spacing: 10)
    .padding(.horizontal)
    .padding(.top, 6)
    .alert(tr("内容已屏蔽"), isPresented: $confirmReveal) {
      Button(tr("取消"), role: .cancel) {}
      Button(tr("继续")) {
        revealBlocked = true
        refreshResults()
      }
    }
    .task(id: linkRequest) {
      guard let address = linkRequest else { return }
      do {
        let target = try await randomPrompt.perform { ticket in
          try await session.contentLink(library, source: site, address: address,
                                        confirmation: ticket, currentSiteOnly: true)
        }
        try Task.checkCancellation()
        linkRequest = nil
        if case .work(_, let id) = target { randomTarget = id; return }
        #if os(macOS)
        if site.searchAuthors, case .search(_, let url) = target {
          authorProfile = url
          showAuthors = true
          return
        }
        #endif
        searchKeyword(address)
      } catch {
        if !Task.isCancelled { randomError = siteMessage(error); linkRequest = nil }
      }
    }
    .task(id: randomRequest) { [randomRequest] in
      guard let randomRequest else { return }
      do {
        let reference = try await randomPrompt.perform { ticket in
          try await session.randomReference(library, site: site, confirmation: ticket)
        }
        try Task.checkCancellation()
        guard self.randomRequest == randomRequest else { return }
        let target = try await randomPrompt.perform { ticket in
          try await session.resolveWorkReference(library, site: site, reference: reference, confirmation: ticket)
        }
        try Task.checkCancellation()
        guard self.randomRequest == randomRequest else { return }
        self.randomRequest = nil
        randomTarget = target
      } catch {
        if !Task.isCancelled && self.randomRequest == randomRequest {
          randomError = siteMessage(error)
          self.randomRequest = nil
        }
      }
    }
    .siteConfirmation(randomPrompt, tr: tr)
  }

  @ViewBuilder private var controlsBar: some View {
    let hasFeeds = !searching && (catalog?.feeds.count ?? 0) > 1
    let hasFilter = directoryStage != .choosing && (!searchOnly || site.search == true) &&
      (startingLink == nil && (searching || feed != nil) || localFilters.voice || localFilters.previews)
    if hasFeeds || hasFilter {
      HStack(spacing: 12) {
        if hasFeeds, let catalog {
          ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 18) {
              ForEach(catalog.feeds) { channel in
                let active = channel.key == feed
                Button {
                  guard !active else { return }
                  ParkHaptics.selection()
                  if directoryStage == .closed && channel.directoryOption != nil && channel.directory?.mode == "page" {
                    captureDirectoryOrigin()
                  } else {
                    leaveDirectory()
                  }
                  input = ""
                  chosenFeed = channel.key
                  restartResults()
                } label: {
                  VStack(spacing: 5) {
                    Text(catalog.localized(channel.label ?? channel.key))
                      .font(.subheadline.weight(active ? .semibold : .regular))
                      .foregroundStyle(active ? Color.accentColor : .secondary)
                      .lineLimit(1)
                    Capsule()
                      .fill(active ? Color.accentColor : Color.clear)
                      .frame(width: 22, height: 3)
                  }
                }
                .buttonStyle(.plain)
              }
            }
            .padding(.vertical, 2)
          }
        } else {
          Spacer()
        }
        if hasFilter {
          if channel?.directoryOption != nil {
            Button {
              inputFocused = false
              captureDirectoryOrigin()
              directoryStage = .choosing
            } label: {
              Label(tr("目录"), systemImage: "square.grid.2x2")
                .font(.subheadline.weight(.medium)).lineLimit(1)
            }.buttonStyle(.plain).disabled(loading || filters[scope] == nil)
          }
          Button {
            if filters[scope] == nil && rejectedPreset[scope] == nil && startingLink == nil {
              preparingFilters = true
              attempt += 1
            } else { showFilters = true }
          } label: {
            let count = activeFilterCount
            Label(tr("筛选") + (count == 0 ? "" : " · " + String(count)), systemImage: "slider.horizontal.3")
              .font(.subheadline.weight(.medium))
              .foregroundStyle(.secondary)
          }
          .buttonStyle(.plain)
          .disabled(catalog == nil || (loading && filters[scope] == nil))
        }
      }
      .padding(.horizontal)
      .padding(.top, 2)
    }
  }

  private func positionMarker(_ id: String) -> some View {
    GeometryReader { geometry in
      let frame = geometry.frame(in: .named("site-results"))
      Color.clear.preference(key: FirstSiteWork.self,
        value: frame.maxY > 0 ? FirstSiteWork.Anchor(id: id, top: frame.minY) : nil)
    }
  }

  private func openResult(_ item: SiteWork) {
    returnWorkID = item.id
    if site.category == "shortvideo", site.nativeVideo, item.mediaKind == nil || item.mediaKind == "video" {
      shortStart = item.id
      showShorts = true
    } else {
      selected = item
    }
  }

  @ViewBuilder private func resultsList(width: CGFloat) -> some View {
    let filterVoice = site.mediaType == "voice" && referenceDomain == nil && !awaitingSearch && (searching || feed != nil)
    let allowed = revealBlocked ? works : works.filter { !blockedIDs.contains($0.id) }
    let visible = allowed.filter { item in
      (!site.previewContent || !hidePreviewItems || !item.onlyPreviews) &&
        (!filterVoice || item.matchesVoiceFilters(form: voiceForm, language: voiceLanguage))
    }
    ScrollViewReader { proxy in
      ScrollView {
        LazyVStack(alignment: .leading, spacing: 12) {
          Color.clear.frame(height: 0).id("results-top")
          // Cursor-based sites may require many requests. Never replay a long chain automatically.
          if let previousPage, previousPage > page, next, problem == nil {
            Button(tr("返回第 {page} 页").replacingOccurrences(of: "{page}", with: String(previousPage))) {
              returnWorkID = previousAnchor
              jumpTarget = previousPage
              loading = true
              attempt += 1
            }.buttonStyle(ParkGlassPillButtonStyle()).disabled(loading)
          }
          if visible.isEmpty && !allowed.isEmpty && localFilters.count > 0 && !loading {
            Text(tr("已加载的作品中没有符合条件的结果。")).foregroundStyle(.secondary)
            Button(tr("清除筛选") + " · " + tr("当前结果")) {
              voiceForm = "all"; voiceLanguage = "all"; hidePreviewItems = false
            }.buttonStyle(ParkGlassPillButtonStyle())
          }
          if !visible.isEmpty {
            if listMode || !allowsGrid {
              ForEach(visible) { item in
                ParkWorkRow(session: session, library: library, site: site, work: item, locale: locale, tr: tr,
                  translationPage: translationPage,
                  status: statuses[item.id],
                  onOpen: { openResult(item) },
                  onBlocked: { blockedIDs.insert(item.id) })
                  .background(positionMarker(item.id))
              }
            } else {
              let aspect = ParkAspect.batchAspect(for: visible, mediaType: site.mediaType, category: site.category)
              let columns = ParkAspect.gridColumns(for: width, aspect: aspect, accessibility: textSize.isAccessibilityCategory)
              LazyVGrid(columns: columns, spacing: ParkGap.l) {
                ForEach(visible) { item in
                  ParkWorkCard(session: session, library: library, site: site, work: item, aspect: aspect,
                    locale: locale, tr: tr, translationPage: translationPage,
                    status: statuses[item.id],
                    isLive: site.category == "live",
                    onOpen: { openResult(item) },
                    onBlocked: { blockedIDs.insert(item.id) })
                    .background(positionMarker(item.id))
                }
              }
            }
          }
          if let problem {
            VStack(spacing: 10) {
              Text(tr(problem)).foregroundStyle(.secondary)
              if problem == "这个站点需要登录后才能浏览" {
                Button(tr("去登录")) { showLogin = true }.buttonStyle(ParkPrimaryPillButtonStyle())
              }
              if rejectedPreset[scope] != nil {
                Button(tr("筛选")) { showFilters = true }.buttonStyle(ParkPrimaryPillButtonStyle())
              }
              Button(tr("重试")) { attempt += 1 }.buttonStyle(ParkGlassPillButtonStyle())
              if jumpTarget != nil { Button(tr("取消")) { cancelJump() } }
            }
            .frame(maxWidth: .infinity)
            .padding(.vertical, 24)
          } else if loading {
            if !visible.isEmpty { ProgressView().frame(maxWidth: .infinity).padding(.vertical, 24) }
            if jumpTarget != nil { Button(tr("取消")) { cancelJump() } }
          } else if awaitingSearch {
            if site.search != true || input.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
              ParkEmptyStateView(icon: "magnifyingglass", title: tr(site.search == true ? "请先输入搜索关键词" : "此站点不支持搜索"))
            }
          } else if next {
            ParkAutoLoadFooter(hasNext: true, loading: loading, paused: paused || localFilters.count > 0, error: nil, totalLoaded: visible.count, tr: tr) {
              loading = true
              paused = false
              emptyPages = 0
              page += 1
              attempt += 1
            }
          } else if allowed.isEmpty {
            ParkEmptyStateView(icon: "tray", title: tr("暂无内容"))
          } else if !visible.isEmpty {
            Text(tr("共 {count} 部").replacingOccurrences(of: "{count}", with: String(visible.count)))
              .font(.caption)
              .foregroundStyle(.secondary)
              .frame(maxWidth: .infinity)
              .padding(.vertical, 16)
          }
        }
        .padding(.horizontal, ParkGap.page)
        .padding(.vertical, ParkGap.s)
      }
      .coordinateSpace(name: "site-results")
      .onPreferenceChange(FirstSiteWork.self) { anchor in
        if let anchor, firstWorkID != anchor.id { firstWorkID = anchor.id }
      }
      .onChange(of: firstWorkID) { id in
        if !incognito && directoryStage == .closed && returnWorkID == nil { libraryPath?.firstWorkID = id }
      }
      .parkPageLoading(loading && visible.isEmpty && problem == nil)
      .onChange(of: listMode) { _ in
        guard let id = returnWorkID, visible.contains(where: { $0.id == id }) else { return }
        returnWorkID = nil
        proxy.scrollTo(id, anchor: .top)
      }
      .onChange(of: loading) { busy in
        guard !busy, problem == nil, let id = returnWorkID else { return }
        returnWorkID = nil
        if visible.contains(where: { $0.id == id }) { proxy.scrollTo(id, anchor: .top) }
      }
      .onAppear {
        if let id = returnWorkID, visible.contains(where: { $0.id == id }) {
          proxy.scrollTo(id, anchor: .center)
          returnWorkID = nil
        }
      }
      .onChange(of: scrollToTopToken) { _ in
        withAnimation { proxy.scrollTo("results-top", anchor: .top) }
      }
    }
  }

  var body: some View {
    Group {
      if let target = selected?.id ?? randomTarget {
        if referenceDomain != nil {
          ReferenceDetailPage(session: session, library: library, site: site, id: target, locale:locale, incognito:incognito, domain:referenceDomain, tr: tr) {
            selected = nil; randomTarget = nil
          }.id(target)
        } else { SiteDetails(
          session: session, library: library, site: site, workId: target,
          preview: selected, locale: locale, incognito: incognito, tr: tr, libraryPath: libraryPath
        ) { selected = nil; randomTarget = nil }.id(target) }
      } else {
        VStack(alignment: .leading, spacing: ParkGap.s) {
          headerBar
          if showsSearchField {
            HStack(spacing: 0) {
              searchField.onAppear {
                if startInSearch && input.isEmpty && !filterSearch { inputFocused = true }
              }
              #if os(macOS)
              if site.searchAuthors && referenceDomain == nil {
                Button {
                  authorProfile = nil
                  showAuthors = true
                } label: { Label(tr("作者"), systemImage: "person.crop.circle") }
                .padding(.trailing)
                .sheet(isPresented: $showAuthors) {
                  SiteAuthors(session: session, library: library, site: site, locale: locale,
                    incognito: incognito, tr: tr, initial: authorProfile, close: { showAuthors = false })
                }
              }
              #endif
            }
          }
          controlsBar
          if let randomError { Text(tr(randomError)).font(.caption).foregroundStyle(.secondary).padding(.horizontal) }
          ZStack {
            if directoryStage != .choosing {
              GeometryReader { proxy in resultsList(width: proxy.size.width) }
            }
            if directoryStage != .closed, let catalog, let channel, let option = channel.directoryOption {
              categoryDirectory(catalog, feed: channel, option: option)
                .id(channel.key)
                .opacity(directoryStage == .choosing ? 1 : 0)
                .allowsHitTesting(directoryStage == .choosing)
                .accessibilityHidden(directoryStage != .choosing)
            }
          }
        }
        .parkPageSurface()
        #if os(macOS)
        .libraryPageCommands(search: showsSearchField ? { inputFocused = true } : nil, back: goBack)
        #endif
      }
    }
    .modifier(LoadedCardRules(session: session, source: site.key,
                              works: works, parent: directoryOrigin?.works ?? [], hidden: $blockedIDs))
    .onAppear {
      guard !restoredLibraryPath, !incognito, let libraryPath else { return }
      restoredLibraryPath = true
      if !libraryPath.draft.isEmpty { input = libraryPath.draft }
      returnWorkID = libraryPath.selectedID ?? libraryPath.firstWorkID
      randomTarget = libraryPath.selectedID
    }
    .onDisappear { saveBookmark() }
    .onReceive(NotificationCenter.default.publisher(for: .parkSiteAccountChanged)) { event in
      if event.object as? String == site.key { accountChanged() }
    }
    .onChange(of: selected?.id ?? randomTarget) { target in
      if !incognito { libraryPath?.selectedID = target }
    }
    .parkSheet(isPresented: $showPageJump) {
      VStack(spacing: ParkGap.page) {
        Text(tr("跳转指定页")).font(.headline)
        TextField(tr("页码"), text: $pageInput).textFieldStyle(.roundedBorder)
        HStack {
          Button(tr("取消")) { showPageJump = false }
          Spacer()
          Button(tr("跳转")) {
            guard let target = Int(pageInput), target > 0 else { return }
            showPageJump = false
            jumpTarget = target
            loading = true
            attempt += 1
          }.buttonStyle(ParkPrimaryPillButtonStyle()).disabled((Int(pageInput) ?? 0) < 1)
        }
      }.padding(ParkGap.page)
    }
    .onChange(of: scope) { value in
      if restoredScope == value { restoredScope = nil; return }
      voiceForm = "all"
      voiceLanguage = "all"
      hidePreviewItems = false
    }
    .task(id: attempt) { [attempt] in
      if delivered == attempt { return }
      loading = true
      problem = nil
      do {
        var requestKeyword = keyword
        var requestFilterSearch = filterSearch
        var requestValues = filters[scope] ?? SiteBrowseOptions.defaults(definitions)
        if catalog == nil {
          let options = try await session.browseOptions(library, site: site.key, locale: locale)
          try Task.checkCancellation()
          guard self.attempt == attempt else { return }
          catalog = options
          if keyword.isEmpty, !filterSearch, let saved = resumeBookmark(options) {
            pendingBookmark = saved
            requestKeyword = saved.keyword
            requestFilterSearch = saved.filterSearch
          } else if let startingTag {
            requestKeyword = startingTag.keyword
            requestFilterSearch = !startingTag.filters.isEmpty
            requestValues = SiteBrowseOptions.defaults(options.searchFilters).merging(startingTag.filters) { _, value in value }
            input = requestKeyword
            keyword = requestKeyword
            filterSearch = requestFilterSearch
            filters["search"] = requestValues
          }
        }
        // A stored dynamic preset may itself need a site request. Wait for explicit search first.
        if searchOnly && site.search != true ||
            !preparingFilters && requestKeyword.isEmpty && !requestFilterSearch && startingLink == nil && (searchOnly || feed == nil) {
          loading = false
          delivered = attempt
          return
        }
        let requestedScope = scope
        if startingLink == nil, filters[requestedScope] == nil, searching || feed != nil {
          let savedFeed = searching ? nil : feed
          let preset: SiteFilterPreset?
          if let local = pendingBookmark?.preset { preset = local }
          else { preset = incognito ? nil : try await session.filterPreset(source: site.key, feed: savedFeed) }
          try Task.checkCancellation()
          guard self.attempt == attempt, scope == requestedScope else { return }
          if let preset {
            let excluded = channel?.directoryKeys ?? []
            limits[requestedScope] = preset.boundaries(commonRules)
            dateRanges[requestedScope] = preset.dates
            if pendingBookmark?.preset == nil || pendingBookmark?.remembered == true { remembered.insert(requestedScope) }
            do {
              requestValues = try await preset.restored(source: site.key, feed: savedFeed, keyword: requestKeyword,
                                                        definitions: definitions, excluding: excluded) { query in
                try await prompt.perform { ticket in
                  try await session.filterChoices(library, query: query, confirmation: ticket)
                }
              }
            } catch {
              try Task.checkCancellation()
              guard self.attempt == attempt, scope == requestedScope else { return }
              rejectedPreset[requestedScope] = preset.draft(definitions: definitions, excluding: excluded)
              problem = error is SiteFilterPreset.RestoreError ? "已失效的选项" : siteMessage(error)
              if preparingFilters { showFilters = true }
              preparingFilters = false
              loading = false
              delivered = attempt
              return
            }
            try Task.checkCancellation()
            guard self.attempt == attempt, scope == requestedScope else { return }
          } else {
            requestValues = SiteBrowseOptions.defaults(definitions)
          }
          rejectedPreset[requestedScope] = nil
          filters[requestedScope] = requestValues
        }
        let restoreDirectory = pendingBookmark?.directory == true
        pendingBookmark = nil
        if channel?.directoryOption != nil && (restoreDirectory || channel?.directory?.mode == "page") && directoryStage != .results {
          if restoreDirectory, let visit = libraryPath?.directoryVisit, let channel,
             let option = channel.directoryOption,
             !visit.valid(feed: channel.key, option: option.key, keys: channel.directoryKeys, definitions: definitions) {
            libraryPath?.directoryVisit = nil
          }
          directoryStage = .choosing
          preparingFilters = false
          loading = false
          delivered = attempt
          return
        }
        if preparingFilters {
          preparingFilters = false
          showFilters = true
          loading = false
          delivered = attempt
          return
        }
        // Stage pagination locally. Cancellation must leave the last successful cursor usable.
        let target = jumpTarget
        let forward = next && !replacingResults && (target ?? 0) > page && delivered == attempt - 1
        var requestedPage = target == nil ? page : (forward ? page + 1 : 1)
        var requestedCursor = target == nil || forward ? cursor : nil
        var jumpCursors = target == nil || forward ? visitedCursors : Set<String>()
        var result: SiteWorkPage
        while true {
          result = try await prompt.perform { ticket in
            try await session.sitePage(
              library, site: site, keyword: requestKeyword, page: requestedPage, cursor: requestedCursor, feedKey: feed,
              values: requestValues, filterSearch: requestFilterSearch, link: startingLink, referenceDomain: referenceDomain,
              common: try SiteCommonRule.validated(limits[scope] ?? [:], rules: commonRules),
              confirmation: ticket, revealBlocked: revealBlocked)
          }
          try Task.checkCancellation()
          guard self.attempt == attempt, scope == requestedScope else { return }
          guard result.hasNext else { break }
          if let token = result.cursor, !token.isEmpty, !jumpCursors.insert(token).inserted {
            problem = "分页链接重复，请重试重新加载。"
            loading = false
            return
          }
          guard let target, requestedPage < target else { break }
          requestedCursor = result.cursor
          requestedPage += 1
        }
        let matching = SiteWork.withinDays(result.items, dateRanges[requestedScope])
        let replace = target != nil || replacingResults
        let updated = target == nil && replacingResults && matching.isEmpty ? works :
          SourceResultsMerge.page(works, matching, replace: replace, id: \.id)
        if !incognito {
          let fresh = try? await session.workCardStatuses(source: site.key, works: updated.map(\.id), includeHistory: true)
          try Task.checkCancellation()
          guard self.attempt == attempt, scope == requestedScope else { return }
          statuses = fresh ?? [:]
        } else { statuses = [:] }
        if replace {
          emptyPages = updated.isEmpty ? 1 : 0
          paused = false
        } else if updated.count == works.count {
          emptyPages += 1
        } else {
          emptyPages = 0
          paused = false
        }
        if !incognito && libraryPath != nil && !(replace && matching.isEmpty && target == nil) {
          if replace { resultPages.removeAll() }
          for item in matching where resultPages[item.id] == nil { resultPages[item.id] = requestedPage }
          if let previousPage, requestedPage >= previousPage || !result.hasNext {
            self.previousPage = nil
            previousAnchor = nil
          }
        }
        works = updated
        if target != nil {
          page = requestedPage
          jumpTarget = nil
          if !updated.contains(where: { $0.id == returnWorkID }) { scrollToTopToken += 1 }
        }
        replacingResults = false
        cursor = result.cursor
        visitedCursors = jumpCursors
        next = result.hasNext
        if next && emptyPages >= 4 { paused = true }
        delivered = attempt
      } catch { if !Task.isCancelled && self.attempt == attempt { problem = siteMessage(error) } }
      if !Task.isCancelled && self.attempt == attempt { loading = false }
    }.siteConfirmation(prompt, tr: tr)
    .parkVideoCover(isPresented: $showShorts, onDismiss: {
      if let item = shortDetail { selected = item; shortDetail = nil }
    }) {
      ShortVideoSequence(session: session, library: library, site: site, initialID: shortStart,
        seed: works.filter { revealBlocked || !blockedIDs.contains($0.id) },
        seedPage: loading || problem != nil ? max(0, page - 1) : page, seedCursor: cursor,
        seedCursors: visitedCursors, seedNext: next, seedReveal: revealBlocked,
        filter: { items in
          SiteWork.withinDays(items, dateRanges[scope]).filter {
            ($0.mediaKind == nil || $0.mediaKind == "video") && (!site.previewContent || !hidePreviewItems || !$0.onlyPreviews)
          }
        }, incognito: incognito, tr: tr, close: { showShorts = false },
        showDetails: { shortDetail = $0; showShorts = false },
        remember: { returnWorkID = $0 }) { page, cursor, reveal, ticket in
          try await session.sitePage(library, site: site, keyword: keyword, page: page, cursor: cursor, feedKey: feed,
            values: filters[scope] ?? SiteBrowseOptions.defaults(definitions), filterSearch: filterSearch,
            link: startingLink, referenceDomain: referenceDomain,
            common: try SiteCommonRule.validated(limits[scope] ?? [:], rules: commonRules),
            confirmation: ticket, revealBlocked: reveal)
        }
    }
    .loadTagLabels(filterLabels, session: session, source: site.key, locale: locale)
    .parkSheet(isPresented: $showFilters) {
      if let catalog {
        let revision = accountRevision
        let target = scope
        let targetFeed = searching ? nil : feed
        PluginFilterForm(localize: catalog.localized, definitions: definitions,
                         values: filters[target] ?? rejectedPreset[target] ?? SiteBrowseOptions.defaults(definitions), tr: tr,
                         choiceLabel: { key, name in
                           guard translationPage.override != false, filterLabels.key == TagPackKey(source: site.key, locale: locale) else { return nil }
                           return filterLabels.choice(name, key: key)
                         }, query: { option, values in
                           SiteFilterQuery(source: site.key, feed: !searching ? feed : nil,
                                           keyword: keyword, option: option, values: values, definitions: definitions)
                         }, load: { query in
                           try await filterPrompt.perform { ticket in
                             try await session.filterChoices(library, query: query, confirmation: ticket)
                           }
                         }, commonRules: commonRules, sharedDimensions: sharedDimensions,
                         limits: limits[target] ?? [:], allowsDates: startingLink == nil, dates: dateRanges[target],
                         remember: incognito || startingLink != nil ? nil : remembered.contains(target),
                         directoryKeys: channel?.directoryKeys ?? [], resultFilters: localFilters) { values, boundaries, dates, remember, local in
          guard revision == accountRevision, target == scope else { throw CancellationError() }
          if let remember, !incognito {
            let excluded = channel?.directoryKeys ?? []
            let selected = SiteBrowseBookmark.safeFilters(values, definitions: definitions, excluding: excluded)
            let defaults = SiteBrowseBookmark.safeFilters(SiteBrowseOptions.defaults(definitions), definitions: definitions, excluding: excluded)
            let common = try SiteCommonRule.validated(boundaries, rules: commonRules)
            let usePreset = remember && (selected != defaults || !common.isEmpty || dates != nil)
            if usePreset || remembered.contains(target) {
              let preset = SiteFilterPreset(filters: selected, common: common, dates: dates)
              try await session.saveFilterPreset(source: site.key, feed: targetFeed, value: usePreset ? preset : nil)
            }
            guard revision == accountRevision else { throw CancellationError() }
            if usePreset { remembered.insert(target) } else { remembered.remove(target) }
          }
          guard revision == accountRevision, target == scope else { throw CancellationError() }
          let remoteChanged = rejectedPreset[target] != nil || values != (filters[target] ?? SiteBrowseOptions.defaults(definitions))
            || boundaries != (limits[target] ?? [:]) || dates != dateRanges[target]
          if let local {
            voiceForm = local.form
            voiceLanguage = local.language
            hidePreviewItems = local.hidePreviews
          }
          rejectedPreset[target] = nil
          filters[target] = values
          limits[target] = boundaries
          dateRanges[target] = dates
          if remoteChanged || awaitingSearch {
            if searchOnly { filterSearch = true }
            restartResults()
          }
        }.siteConfirmation(filterPrompt, tr: tr)
      }
    }
    .parkSheet(isPresented: $showLogin, onDismiss: {
      if settingsChanged {
        revealBlocked = false
        settingsChanged = false
        filters = [:]
        limits = [:]
        dateRanges = [:]
        remembered = []
        rejectedPreset = [:]
        libraryPath?.leaveDirectory()
        directoryOrigin = nil
        directoryStage = .closed
        directoryTitle = ""
        restartResults()
      }
    }) {
      SiteSettingsPage(session: session, library: library, site: site, locale: locale, tr: tr,
                       changed: { settingsChanged = true }, signedIn: { showLogin = false })
    }
    .parkSheet(isPresented: Binding(get: { albumScope != nil }, set: { if !$0 { albumScope = nil } })) {
      if let albumScope {
        SiteAlbumPage(session: session, library: library, site: site, scope: albumScope, locale: locale,
                      incognito: incognito, tr: tr, close: { self.albumScope = nil })
      }
    }
  }

  private var unboundedDirectory: Bool {
    (limits[scope]?.isEmpty ?? true) && dateRanges[scope] == nil && !revealBlocked
  }

  private func categoryDirectory(_ catalog: SiteBrowseOptions, feed: SiteBrowseOptions.Feed, option: PluginOption) -> some View {
    let target = scope
    let revision = accountRevision
    let fields = feed.options ?? []
    let keys = feed.directoryKeys
    let visit = incognito ? nil : libraryPath?.directoryVisit
    let valid = visit?.valid(feed: feed.key, option: option.key, keys: keys, definitions: fields) == true
    let initial = filters[target] ?? SiteBrowseOptions.defaults(fields)
    return PluginFilterForm(localize: catalog.localized, definitions: fields,
      values: initial, tr: tr,
      choiceLabel: { key, name in
        guard translationPage.override != false, filterLabels.key == TagPackKey(source: site.key, locale: locale) else { return nil }
        return filterLabels.choice(name, key: key)
      }, query: { field, values in
        SiteFilterQuery(source: site.key, feed: feed.key, keyword: "", option: field, values: values, definitions: fields)
      }, load: { query in
        try await directoryPrompt.perform { ticket in
          try await session.filterChoices(library, query: query, confirmation: ticket)
        }
      }, directory: option, directoryKeys: keys, directoryFeed: feed.key,
      directoryVisit: valid ? visit : nil, directoryEdited: { draft in
        guard !incognito, !settingsChanged, revision == accountRevision, scope == target, directoryStage == .choosing else { return }
        libraryPath?.directoryVisit = draft
      }, presented: directoryStage == .choosing, directoryLabel: { directoryTitle = $0 }) { next, _, _, _, _ in
        guard revision == accountRevision, scope == target && directoryStage == .choosing else { throw CancellationError() }
        var values = filters[target] ?? SiteBrowseOptions.defaults(fields)
        let changed = keys.filter { next[$0] != values[$0] }
        SiteBrowseOptions.reset(Set(changed), in: fields, values: &values)
        for key in keys { values[key] = next[key] }
        filters[target] = values
        directoryStage = .results
        restartResults()
        if valid, let visit, visit.matches(values, definitions: fields, unbounded: unboundedDirectory) {
          if visit.page > 1 {
            previousPage = visit.page
            previousAnchor = visit.anchor
          } else { returnWorkID = visit.anchor }
        }
      }
      .siteConfirmation(directoryPrompt, tr: tr)
  }

  private func openAlbum() {
    let values = filters[scope] ?? SiteBrowseOptions.defaults(definitions)
    do {
      let options = try JSONSerialization.jsonObject(with: JSONEncoder().encode(values))
      let input: [String:Any]
      if searching { input = ["search":["keyword":keyword,"filters":options] as [String:Any]] }
      else if let feed { input = ["feed":feed,"options":options] }
      else { return }
      albumScope = try JSONSerialization.data(withJSONObject: input)
    } catch { problem = siteMessage(error) }
  }

  private func submit() {
    let next = input.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !composing else { return }
    leaveDirectory()
    inputFocused = false
    suggestions = []
    randomError = nil
    if referenceDomain == nil, next.hasPrefix("https://"), !next.contains(where: \.isWhitespace) {
      linkRequest = next
      return
    }
    searchKeyword(next)
  }

  private func searchKeyword(_ next: String) {
    if next != keyword, let catalog, var values = filters["search"] {
      let dependent = Set(catalog.searchFilters.filter { $0.keywordDependent == true }.map(\.key))
      SiteBrowseOptions.reset(dependent, in: catalog.searchFilters, values: &values)
      filters["search"] = values
    }
    filterSearch = false
    keyword = next
    restartResults()
  }

  private func accountChanged() {
    accountRevision += 1
    libraryPath?.clear()
    if showLogin { settingsChanged = true }
    // A dynamic lookup can still be pending while the chooser is closed.
    // Cancel it before it can restore a previous account's filters or cursor.
    showFilters = false
    showPageJump = false
    showDirectorySearch = false
    randomRequest = nil
    randomError = nil
    directoryOrigin = nil
    directoryStage = .closed
    directoryTitle = ""
    filters.removeAll()
    rejectedPreset.removeAll()
    limits.removeAll()
    dateRanges.removeAll()
    remembered.removeAll()
    revealBlocked = false
    restartResults()
    delivered = attempt
    loading = false
    statuses = [:]
    blockedIDs.removeAll()
    confirmReveal = false
    problem = "账号或站点设置已改变，请重新检查"
  }

  private func restartResults() {
    pendingBookmark = nil
    previousPage = nil
    previousAnchor = nil
    resultPages.removeAll()
    returnWorkID = nil
    firstWorkID = nil
    works = []
    replacingResults = false
    requestFirstPage()
  }

  private func refreshResults() {
    // Keep the last successful page visible until the replacement succeeds.
    replacingResults = true
    requestFirstPage()
  }

  private func cancelJump() {
    jumpTarget = nil
    loading = false
    problem = nil
    attempt += 1
    delivered = attempt
  }

  private func requestFirstPage() {
    jumpTarget = nil
    preparingFilters = false
    visitedCursors.removeAll()
    cursor = nil
    next = false
    emptyPages = 0
    paused = false
    page = 1
    loading = true
    attempt += 1
  }
}

@MainActor struct StoredSiteDetails: View {
  let session: ProgressSession
  let source: String
  let workId: String
  let title: String
  let locale: String
  let incognito: Bool
  let tr: (String) -> String
  var libraryPath: LibraryDetailPath? = nil
  let back: () -> Void
  @State private var site: InstalledSite?
  @State private var failed = false
  @State private var retry = 0

  var body: some View {
    Group {
      if let site, let library = InstalledSources.library {
        SiteDetails(
          session: session, library: library, site: site, workId: workId, preview: nil,
          locale: locale, incognito: incognito, tr: tr, libraryPath: libraryPath, close: back)
      } else {
        VStack {
          Button(tr("返回"), action: back)
          Text(title).font(.headline)
          if failed { Button(tr("站点加载失败，请重试")) { retry += 1 } } else { ParkPageLoading() }
        }
      }
    }.task(id: retry) {
      if site != nil { return }
      failed = false
      do {
        guard let library = InstalledSources.library,
          let found = try await session.sites(library).first(where: {
            $0.key == source && $0.detail
          })
        else { throw SiteReadError.malformed }
        site = found
      } catch { if !Task.isCancelled { failed = true } }
    }
  }
}

private struct DetailSection<Content: View>: View {
  let title: String
  @Binding var expanded: Bool
  @ViewBuilder let content: () -> Content
  var body: some View {
    #if os(macOS)
    VStack(alignment: .leading, spacing: 8) {
      Button {
        expanded.toggle()
      } label: {
        HStack(spacing: 6) {
          Image(systemName: expanded ? "chevron.down" : "chevron.right")
            .font(.caption).foregroundStyle(.secondary).accessibilityHidden(true)
          Text(title)
        }.frame(maxWidth: .infinity, alignment: .leading)
          .contentShape(Rectangle())
      }
      .buttonStyle(.plain)
      .accessibilityAddTraits(expanded ? .isSelected : [])
      if expanded { content() }
    }
    #else
    DisclosureGroup(title, isExpanded: $expanded, content: content)
    #endif
  }
}

private struct FavoriteFolder: Identifiable, Hashable {
  let id: Int64
  let name: String
}

private struct FavoriteFolderSelection: View {
  let folders: [FavoriteFolder]
  let saving: Bool
  let failed: Bool
  let tr: (String) -> String
  let cancel: () -> Void
  let save: ([Int64]) -> Void
  @State private var selected = Set<Int64>()

  var body: some View {
    VStack(alignment: .leading, spacing: 12) {
      Text(tr("收藏到")).font(.headline)
      List(folders) { folder in
        Toggle(folder.name, isOn: Binding(get: { selected.contains(folder.id) }, set: { enabled in
          if enabled { selected.insert(folder.id) } else { selected.remove(folder.id) }
        }))
      }
      #if os(macOS)
      .frame(minHeight: 96, idealHeight: CGFloat(min(max(folders.count, 1), 8) * 32 + 16))
      #endif
      if failed { Text(tr("保存失败，请重试")) }
      HStack {
        Button(tr("取消"), action: cancel)
        Button(tr("确定")) { save(selected.sorted()) }
      }
    }.padding().disabled(saving).interactiveDismissDisabled(saving)
  }
}

private enum DetailDestination: Hashable, Identifiable {
  case author(String, String)
  case search(DetailSearchTag)
  case editions(String)
  case similar(source: String, id: String, title: String)
  case existing(source: String, id: String, title: String)
  case category([FavoriteFolder])
  var id: Self { self }
}

@MainActor struct SiteDetails: View {
  @Environment(\.sizeCategory) private var detailTextSize
  @EnvironmentObject private var recorder: BroadcastRecorder
  @Environment(\.blurCovers) private var blurCovers
  let session: ProgressSession
  let library: SourceLibrary
  let site: InstalledSite
  let workId: String
  let preview: SiteWork?
  let locale: String
  let incognito: Bool
  let tr: (String) -> String
  var startChapter: String? = nil
  var openedDetail: SiteWork? = nil
  var openedEvent: String? = nil
  var libraryPath: LibraryDetailPath? = nil
  let close: () -> Void
  @State private var detail: SiteWork?
  @State private var blockedDetail: SiteWork?
  @State private var revealDetail = false
  @State private var work: LibraryWork?
  @State private var chapter: ChapterKey?
  @State private var novelAnchor: NovelReaderAnchor?
  @State private var previewPage: Int?
  @State private var previewsExpanded = false
  @AppStorage("previewColumns") private var previewColumns = 0
  @State private var showFullTitle = false
  @State private var fullTitleNeeded = false
  @State private var previewPager = PreviewPager()
  @State private var previewAttempt = 0
  @State private var lastPreviewAttempt = 0
  @StateObject private var translationPage = TranslationPage()
  @Environment(\.autoTranslateContent) private var automaticTranslation
  @Environment(\.privacyObscured) private var translationObscured
  @State private var previewBusy = false
  @State private var previewError: String?
  @State private var resumedChapter: String?
  @State private var progressReady = false
  @State private var progressFailed = false
  @State private var progressAttempt = 0
  @State private var article: [SiteArticleBlock] = []
  @State private var selectedBlock: Int?
  @State private var relatedWork: SiteWork?
  @State private var destination: DetailDestination?
  @StateObject private var tagLabels = TagLabels()
  @State private var selectingTags = false
  @State private var chosenTags: [DetailSearchTag] = []
  @State private var tagWidth: CGFloat = 0
  @State private var labelWidth: CGFloat = 48
  @State private var playingGame = false
  @State private var browsingGameResources = false
  @State private var browsingVoice = false
  @State private var voiceAutoPlay = true
  @State private var downloadSheet = false
  @State private var saving = false
  @State private var saveFailed = false
  @State private var favoriteRevision = 0
  @State private var showInteractions = false
  @State private var favoriteReadFailed = false
  @State private var cover: CGImage?
  @State private var imageFailed = false
  @State private var showLogin = false
  @State private var problem: String?
  @State private var attempt = 0
  @State private var imageAttempt = 0
  @StateObject private var prompt = SitePrompt()
  var body: some View {
    content.onReceive(NotificationCenter.default.publisher(for: .parkFavoritesChanged)) { event in
      guard let ids = event.object as? Set<LibraryWorkID>, !ids.isEmpty else { return }
      if work.map({ ids.contains($0.libraryID) }) ?? true { favoriteRevision += 1 }
    }
    .onReceive(NotificationCenter.default.publisher(for: .parkBlockRulesChanged)) { _ in
      revealDetail = false
      attempt += 1
    }
    .onChange(of: chapter) { key in
      guard !incognito, let work, work.media == "comic" || work.media == "novel" else { return }
      libraryPath?.chapter = key
    }
    #if os(macOS)
    .libraryPageCommands(back: leaveDetail)
    #endif
  }

  private func leaveDetail() {
    if selectedBlock != nil { selectedBlock = nil }
    else if browsingVoice { browsingVoice = false }
    else if browsingGameResources { browsingGameResources = false }
    else if playingGame { playingGame = false }
    else if chapter != nil { chapter = nil; previewPage = nil }
    else { close() }
  }

  @ViewBuilder private var content: some View {
    if let index = selectedBlock, let detail {
      ArticleGallery(session: session, library: library, site: site.key, work: detail,
        blocks: article, selection: index, tr: tr, select: { selectedBlock = $0 })
    } else if browsingVoice, let detail {
      VoiceDirectoryPage(session: session, library: library, site: site.key, work: detail,
        folder: detail.voiceRoot, incognito: incognito, autoPlaySingle: voiceAutoPlay, tr: tr, back: { browsingVoice = false })
    } else if browsingGameResources, let work {
      GameResourcePage(session: session, library: library, work: work, tr: tr) { browsingGameResources = false }
    } else if playingGame {
      SiteGame(session: session, library: library, site: site.key, work: workId, tr: tr) {
        playingGame = false
      }
    } else if let chapter, let work {
      if work.media == "novel" {
        NovelReader(
          session: session, key: chapter, work: work, incognito: incognito, locale: locale,
          showBack: true, tr: tr,
          back: { self.chapter = nil }, library: library, changeChapter: { self.chapter = $0 }, navigationAnchor: $novelAnchor
        ).id(chapter)
      } else if work.media == "video" {
        MovieReader(
          key: chapter,
          title: work.chapters.first { $0.id == chapter.chapterId }?.title ?? work.title,
          incognito: incognito,
          showBack: true, tr: tr, back: { self.chapter = nil }, library: library,
          isLive: work.contentDomain == "live",
          episodes: work.contentDomain == "live" ? [] : work.chapters,
          verticalEpisodes: work.contentDomain == "aiDrama",
          selectEpisode: { self.chapter = $0 }
        ).id(MovieReader.identity(chapter, sequence: work.contentDomain != "live"))
      } else {
        PageReader(
          incognito: incognito, tr: tr, session: session, key: chapter, work: work, showBack: true,
          back: { self.chapter = nil; previewPage = nil }, library: library, initialPage: previewPage,
          changeChapter: { next in previewPage = nil; self.chapter = next }
        ).id(chapter)
      }
    } else {
      GeometryReader { area in
        details(width: area.size.width)
      }
    }
  }

  private func changeFavorite(to favorite: Bool, checkSimilar: Bool, categories: [Int64]? = nil) {
    guard let detail, !saving else { return }
    saving = true
    saveFailed = false
    Task { @MainActor in
      defer { saving = false }
      do {
        if favorite, checkSimilar,
          let match = try await session.similarFavorite(source: site.key, id: detail.id, title: detail.title) {
          destination = .similar(source: match.source, id: match.id, title: match.title)
          return
        }
        if favorite, categories == nil, try await session.favoritePreferences().askCategoryOnFavorite == true {
          let folders = try await session.shelfCategories().map { FavoriteFolder(id: $0.id, name: $0.name) }
          if !folders.isEmpty { destination = .category(folders); return }
        }
        self.work = try await session.openSiteWork(library, site: site, item: detail, incognito: incognito,
          favorite: favorite, categories: categories)
        destination = nil
      } catch { if !Task.isCancelled { saveFailed = true } }
    }
  }

  private func searchDetail(_ tag: DetailSearchTag) {
    destination = .search(tag)
  }

  private func tagRow(_ tag: DetailSearchTag, link: String? = nil, isAuthor: Bool = false) -> some View {
    DetailTagRow(session: session, library: library, site: site, tag: tag, locale: locale,
      localText: tagLabels.key == TagPackKey(source: site.key, locale: locale) ? tagLabels.lookup(tag.name, namespace: tag.namespace) : nil, tr: tr, translationPage: translationPage,
      ready: tagLabels.key == TagPackKey(source: site.key, locale: locale), isAuthor: isAuthor, canOpen: link != nil || site.search == true) {
        if let link { destination = .author(link, tag.name) } else { searchDetail(tag) }
      }
  }

  private struct TagLabelWidth: PreferenceKey {
    static let defaultValue: CGFloat = 48
    static func reduce(value: inout CGFloat, nextValue: () -> CGFloat) { value = max(value, nextValue()) }
  }

  private struct TagGroup {
    let name: String
    let author: Bool
    var tags: [DetailSearchTag]
  }

  private func groups(_ detail: SiteWork) -> [TagGroup] {
    var result: [TagGroup] = []
    let entries = detail.searchTags
    // 精确主页和同名标签指向不同目标，不能因标签已存在就隐藏作者。
    let hasProfile = site.searchAuthors && detail.authorSearch?.url != nil
    if !selectingTags, let authors = detail.authors, !authors.isEmpty,
       hasProfile || !entries.contains(where: { authors.contains($0.name) }) {
      result.append(TagGroup(name: tr("作者"), author: true, tags: authors.map {
        DetailSearchTag(name: $0, keyword: detail.authorSearch?.keyword, filters: detail.authorSearch?.filters ?? [:])
      }))
    }
    for tag in entries where !selectingTags || tag.searchTerm != nil {
      let name = tag.groupLabel ?? tag.namespace
      let title = tr(name.isEmpty ? "标签" : name)
      if let index = result.firstIndex(where: { !$0.author && $0.name == title }) {
        result[index].tags.append(tag)
      } else {
        result.append(TagGroup(name: title, author: false, tags: [tag]))
      }
    }
    return result
  }

  @ViewBuilder private func tagValues(_ group: TagGroup, detail: SiteWork) -> some View {
    ParkFlowLayout(spacing: 4, lineSpacing: 4) {
      ForEach(Array(group.tags.enumerated()), id: \.offset) { _, tag in
        if selectingTags, let term = tag.searchTerm {
          let active = chosenTags.contains { $0.searchTerm == term }
          let next = active ? chosenTags.filter { $0.searchTerm != term } : chosenTags + [tag]
          let length = next.compactMap(\.searchTerm).joined(separator: " ").utf16.count
          Button { chosenTags = next } label: {
            HStack(spacing: 4) {
              if active { Image(systemName: "checkmark") }
              Text(translationPage.override != false && tagLabels.key == TagPackKey(source: site.key, locale: locale)
                   ? tagLabels.lookup(tag.name, namespace: tag.namespace) ?? tag.name : tag.name)
            }
            .font(.caption.weight(.medium)).padding(.horizontal, 8).frame(minHeight: 28)
            .background(active ? Color.accentColor.opacity(0.18) : Color.secondary.opacity(0.12), in: Capsule())
          }
          .buttonStyle(.plain).accessibilityAddTraits(active ? .isSelected : [])
          .disabled(!active && (next.count > (detail.tagSearchMaxTerms ?? Int.max) || length > (detail.tagSearchMaxLength ?? Int.max)))
        } else {
          tagRow(tag, link: group.author ? detail.authorSearch?.url : nil, isAuthor: group.author)
        }
      }
    }
  }

  @ViewBuilder private func detailTags(_ detail: SiteWork) -> some View {
    let rows = groups(detail)
    let stacked = labelWidth > tagWidth / 3
    if !rows.isEmpty {
      VStack(alignment: .leading, spacing: 4) {
        if site.search == true && Set(detail.searchTags.compactMap(\.searchTerm)).count >= 2 {
          ParkFlowLayout(spacing: 8) {
            if selectingTags {
              Button(tr("搜索（{count}）").replacingOccurrences(of: "{count}", with: String(chosenTags.count))) {
                guard let first = chosenTags.first else { return }
                let keyword = chosenTags.compactMap(\.searchTerm).joined(separator: " ")
                searchDetail(DetailSearchTag(name: keyword, filters: first.filters))
                selectingTags = false
                chosenTags = []
              }.disabled(chosenTags.count < 2)
            }
            Button(tr(selectingTags ? "取消" : "多选标签")) { chosenTags = []; selectingTags.toggle() }
          }
        }
        ForEach(Array(rows.enumerated()), id: \.offset) { _, group in
          let heading = Text(group.name).font(.caption.weight(.medium)).foregroundStyle(.secondary)
            .background(Text(group.name).font(.caption.weight(.medium)).fixedSize().hidden()
              .background(GeometryReader { geo in
                Color.clear.preference(key: TagLabelWidth.self, value: geo.size.width + 12)
              }))
          if stacked {
            heading
            tagValues(group, detail: detail)
          } else {
            HStack(alignment: .top, spacing: 0) {
              heading.frame(width: labelWidth, alignment: .leading).padding(.top, 4)
              tagValues(group, detail: detail)
            }
          }
        }
      }
      .frame(maxWidth: .infinity, alignment: .leading)
      .background(GeometryReader { geo in
        Color.clear.onAppear { tagWidth = geo.size.width }.onChange(of: geo.size.width) { tagWidth = $0 }
      })
      .onPreferenceChange(TagLabelWidth.self) { labelWidth = $0 }
    }
  }

  private func detailHeading(_ detail: SiteWork, besideCover: Bool = false) -> some View {
    let subtitle = detail.subtitle.flatMap { $0.isEmpty || $0 == detail.title ? nil : $0 }
    return VStack(alignment: .leading, spacing: ParkGap.s) {
      VStack(alignment: .leading, spacing: ParkGap.s) {
        RemoteText(original: detail.title, dictionary: nil, session: session, library: library, locale: locale,
                   page: translationPage, fullTitleNeeded: $fullTitleNeeded)
          .font(besideCover ? .title3.weight(.semibold) : .title2.weight(.semibold))
          .fixedSize(horizontal: false, vertical: true)
          .accessibilityAddTraits(.isHeader)
        if let subtitle {
          remote(subtitle).font(.subheadline).foregroundStyle(.secondary)
            .fixedSize(horizontal: false, vertical: true)
        }
      }
      .frame(maxWidth: .infinity, alignment: .leading)
      .contentShape(Rectangle())
      #if os(macOS)
      .help(Text(verbatim: [detail.title, subtitle].compactMap { $0 }.joined(separator: "\n")))
      .textSelection(.enabled)
      #else
      .onLongPressGesture { showFullTitle = true }
      #endif
      .accessibilityAction(named: Text(tr("完整标题"))) { showFullTitle = true }
      .parkSheet(isPresented: $showFullTitle) {
        ParkFullTitleSheet(title: detail.title, subtitle: subtitle, tr: tr)
      }
      if fullTitleNeeded {
        Button { showFullTitle = true } label: {
          Label(tr("完整标题"), systemImage: "text.magnifyingglass")
            .font(.subheadline).frame(minHeight: 44)
        }
      }
      HStack(spacing: 6) {
        ParkSiteBadge(name: site.name ?? site.key, size: 20)
        Text(site.name ?? site.key).font(.caption.weight(.medium)).foregroundStyle(.secondary)
      }.layoutPriority(1)
    }
    .frame(maxWidth: .infinity, alignment: .topLeading)
  }

  // Live rooms have no chapter list or resumable reading position.
  private var liveKey: ChapterKey? {
    guard let work, work.contentDomain == "live", work.media == "video", site.nativeVideo else { return nil }
    return ChapterKey(source: site.key, workId: work.workId, chapterId: "_")
  }

  @ViewBuilder private func detailCover(_ image: CGImage, obscure: Bool, width: CGFloat? = nil) -> some View {
    let poster = Image(decorative: image, scale: 1)
      .resizable()
      .scaledToFit()
      .frame(width: width)
      .frame(maxHeight: width == nil ? 300 : 260)
      .blur(radius: obscure ? 18 : 0)
      .clipShape(RoundedRectangle(cornerRadius: width == nil ? 14 : 12, style: .continuous))
    if let liveKey {
      Button { chapter = liveKey } label: {
        poster.overlay {
          Image(systemName: "play.circle.fill").font(.largeTitle)
            .foregroundStyle(.white).shadow(radius: 4)
        }
      }
      .buttonStyle(.plain)
      .accessibilityLabel(Text(tr("播放")))
    } else {
      poster
    }
  }

  @ViewBuilder private func detailHeader(_ detail: SiteWork, width: CGFloat) -> some View {
    let obscure = blurCovers || detail.coverBlurred == true || preview?.coverBlurred == true
    let isLandscape = (detail.coverAspect ?? preview?.coverAspect).map { $0 > 1.0 }
      ?? (cover.map { Double($0.width) > Double($0.height) } ?? (site.mediaType == "video"))
    if isLandscape || detailTextSize.isAccessibilityCategory || width < 340 {
      if let cover {
        detailCover(cover, obscure: obscure)
          .frame(maxWidth: .infinity)
      } else if imageFailed {
        Button(tr("重试")) { imageAttempt += 1 }.buttonStyle(ParkGlassPillButtonStyle())
      }
      detailHeading(detail)
    } else {
      HStack(alignment: .top, spacing: ParkGap.l) {
        if let cover {
          detailCover(cover, obscure: obscure, width: min(184, width * 0.30))
        } else if imageFailed {
          Button(tr("重试")) { imageAttempt += 1 }.buttonStyle(ParkGlassPillButtonStyle())
        }
        detailHeading(detail, besideCover: cover != nil)
      }
    }
  }

  private func recommendationCards(_ works: [SiteWork], width: CGFloat) -> some View {
    DetailWorkCards(session: session, library: library, site: site, locale: locale, tr: tr,
      works: works, width: width, translationPage: translationPage, select: { relatedWork = $0 })
  }

  private func detailActions(_ work: LibraryWork, detail: SiteWork) -> some View {
    ParkFlowLayout(spacing: ParkGap.s, lineSpacing: ParkGap.s) {
      if work.contentDomain == "onlineGame" && work.media == "game" {
        Button { playingGame = true } label: {
          Label(tr("开始游戏"), systemImage: "gamecontroller.fill")
        }
        .buttonStyle(ParkPrimaryPillButtonStyle())
      }
      if let liveKey {
        Button { chapter = liveKey } label: {
          Label(tr("播放"), systemImage: "play.fill")
        }
        .buttonStyle(ParkPrimaryPillButtonStyle())
      } else if work.media != "voice", work.contentDomain != "onlineGame", let first = work.chapters.first {
        let resume = work.chapters.first { $0.id == resumedChapter }
        Button {
          chapter = ChapterKey(source: site.key, workId: work.workId, chapterId: (resume ?? first).id)
        } label: {
          Label(tr(work.media == "video" ? "播放" : resume == nil ? "开始阅读" : "继续阅读"),
                systemImage: work.media == "video" ? "play.fill" : "book.fill")
        }
        .buttonStyle(ParkPrimaryPillButtonStyle())
        .disabled(work.contentDomain != "live" && !progressReady)
        .task(id: progressAttempt) {
          progressReady = false
          progressFailed = false
          do {
            let saved = try await session.lastReadChapter(source: site.key, work: work.workId)
            try Task.checkCancellation()
            resumedChapter = saved
            progressReady = true
          } catch { if !Task.isCancelled { progressFailed = true } }
        }
        if progressFailed { Button(tr("重试")) { progressAttempt += 1 }.buttonStyle(ParkGlassPillButtonStyle()) }
      }
      if work.media == "voice" {
        Button {
          voiceAutoPlay = true
          browsingVoice = true
        } label: {
          Label(tr("播放"), systemImage: "play.fill")
        }
        .buttonStyle(ParkPrimaryPillButtonStyle())
        Button {
          voiceAutoPlay = false
          browsingVoice = true
        } label: {
          Label(tr("章节目录"), systemImage: "arrow.down.circle")
        }
        .buttonStyle(ParkGlassPillButtonStyle())
      }
      if work.contentDomain == "live", work.media == "video", site.nativeVideo {
        if recorder.contains(work.libraryID) {
          Button { recorder.stop(work.libraryID) } label: {
            Label(tr("停止录制"), systemImage: "stop.circle.fill")
          }
          .buttonStyle(ParkGlassPillButtonStyle())
          .disabled(recorder.isStopping(work.libraryID))
        } else {
          Button { recorder.start(library, work: work) } label: {
            Label(tr("开始录制"), systemImage: "record.circle")
          }
          .buttonStyle(ParkGlassPillButtonStyle())
        }
      }
      Button {
        changeFavorite(to: !work.favorite, checkSimilar: true)
      } label: {
        Label(tr(work.favorite ? "取消本地收藏" : "加入本地收藏"),
              systemImage: work.favorite ? "bookmark.fill" : "bookmark")
      }
      .buttonStyle(ParkGlassPillButtonStyle())
      .disabled(saving || favoriteReadFailed)
      .task(id: favoriteRevision) {
        guard favoriteRevision > 0 else { return }
        do {
          let saved = try await session.isFavorite(source: work.source, work: work.workId)
          try Task.checkCancellation()
          self.work?.favorite = saved
          favoriteReadFailed = false
        } catch { if !Task.isCancelled { favoriteReadFailed = true } }
      }
      if site.favorites && site.interaction && detail.interactionAvailable != false {
        SiteFavoriteButton(work: work, site: site, session: session, library: library, tr: tr, login: { showLogin = true })
          .id(work.libraryID)
          .buttonStyle(ParkGlassPillButtonStyle())
      }
      if !work.chapters.isEmpty && work.contentDomain != "live" && (work.media == "comic" || work.media == "novel" || work.media == "video" && site.nativeVideo) {
        Button { downloadSheet = true } label: {
          Label(tr("下载"), systemImage: "arrow.down.circle")
        }
        .buttonStyle(ParkGlassPillButtonStyle())
        .parkSheet(isPresented: $downloadSheet) {
          SiteDownload(session: session, library: library, detail: detail, work: work, tr: tr)
        }
      }
      if site.interaction && detail.interactionAvailable != false {
        Button { showInteractions = true } label: {
          Label(tr("原站互动"), systemImage: "bubble.left.and.bubble.right")
        }
        .buttonStyle(ParkGlassPillButtonStyle())
        .parkSheet(isPresented: $showInteractions) {
          HistorySiteInteractions(work: work, session: session, library: library, tr: tr)
        }
      }
      Menu {
        ParkWorkBlockCommands(session: session, site: site, work: detail, tr: tr)
      } label: {
        Label(tr("更多"), systemImage: "ellipsis.circle")
      }
      .buttonStyle(ParkGlassPillButtonStyle())
      if site.gameResources {
        Button { browsingGameResources = true } label: {
          Label(tr("查看游戏资源"), systemImage: "folder")
        }
        .buttonStyle(ParkGlassPillButtonStyle())
      }
    }
    .parkGlassGroup(spacing: ParkGap.s)
    .frame(maxWidth: .infinity, alignment: .leading)
  }

  private func details(width: CGFloat) -> some View {
    VStack(alignment: .leading) {
      HStack {
        Button(action: close) {
          Image(systemName: "arrow.left")
        }
        .buttonStyle(ParkCircleGlassButtonStyle())
        .accessibilityLabel(Text(tr("返回")))
        Spacer()
        if blockedDetail != nil, revealDetail {
          Button { revealDetail = false } label: { Image(systemName: "eye.slash") }
            .buttonStyle(ParkCircleGlassButtonStyle())
            .accessibilityLabel(Text(tr("隐藏已屏蔽内容")))
        }
        if blockedDetail == nil || revealDetail {
          TranslationControls(page: translationPage, tr: tr)
        }
      }.parkGlassGroup().padding(.horizontal, 16).padding(.vertical, 8)
      if blockedDetail != nil, !revealDetail {
        VStack(spacing: ParkGap.m) {
          Text(tr("内容已屏蔽")).font(.headline)
          Button(tr("显示已屏蔽内容")) {
            revealDetail = true
            if detail == nil { attempt += 1 }
          }.buttonStyle(ParkGlassPillButtonStyle())
        }.frame(maxWidth: .infinity, maxHeight: .infinity)
      } else if let detail {
        ScrollView {
          VStack(alignment: .leading, spacing: ParkGap.l) {
            detailHeader(detail, width: width)
            if detail.previewOnly == true || detail.locked == true {
              Text(tr("公开预览，完整内容请到原站查看")).font(.subheadline).foregroundStyle(.secondary)
            }
            if let work {
              detailActions(work, detail: detail)
              if work.media == "tavern" {
                TavernResourceActions(session: session, library: library, site: site.key, item: detail, tr: tr)
                  .id(work.libraryID)
              }
            }
            if let count = detail.characterCount {
              Text("\(tr("字数")) · \(count)").foregroundStyle(.secondary)
            }
            if let description = detail.description, !description.isEmpty {
              remote(description).font(.body).lineSpacing(3).fixedSize(horizontal: false, vertical: true)
            }
            if !detail.variants.isEmpty || detail.workCode?.isEmpty == false {
              Text(tr("其他版本")).font(.headline)
              ForEach(detail.variants) { variant in
                Button(variant.editions?.isEmpty == false ? variant.editions!.joined(separator: " · ") : variant.title) {
                  relatedWork = variant
                }
              }
              if let code = detail.workCode, !code.isEmpty {
                if site.search == true {
                  Button(tr("站内查找版本")) { searchDetail(DetailSearchTag(name: code)) }
                }
                if site.category != nil {
                  Button(tr("跨站查找版本")) { destination = .editions(code) }
                }
              }
            }
            if !detail.searchTags.isEmpty && (translationPage.override ?? automaticTranslation) && !translationObscured {
              TagPackGuide(session: session, library: library, key: TagPackKey(source: site.key, locale: locale),
                           name: site.name ?? site.key, tr: tr)
            }
            detailTags(detail)
            if !article.isEmpty {
              ArticleBody(session: session, library: library, site: site.key, title: detail.title,
                locale: locale, translationPage: translationPage, blocks: article, tr: tr, select: { selectedBlock = $0 })
            }
            if let work {
              if work.contentDomain == "live", recorder.failures.contains(work.libraryID) {
                Text(tr("录制失败，已保存已有内容")).font(.caption).foregroundStyle(.secondary)
              }
              if favoriteReadFailed { Button(tr("重试")) { favoriteRevision += 1 }.buttonStyle(ParkGlassPillButtonStyle()) }
              if saveFailed { Text(tr("保存失败，请重试")).font(.caption).foregroundStyle(.secondary) }
              if work.contentDomain != "live" {
                SiteChapterDirectory(session: session, library: library, detail: detail, work: work, tr: tr, incognito: incognito,
                                     canDownload: work.media == "comic" || work.media == "novel" || work.media == "video" && site.nativeVideo) { row in
                    chapter = ChapterKey(source: site.key, workId: work.workId, chapterId: row.id)
                }
              }
              if work.media == "comic", let first = work.chapters.first, !previewPager.items.isEmpty || previewPager.hasNext {
                DetailSection(title: tr("预览"), expanded: $previewsExpanded) {
                  let tiles = ForEach(Array(previewPager.items.enumerated()), id: \.offset) { ordinal, item in
                    let page = item.index.flatMap { $0 >= 0 ? $0 : nil } ?? ordinal
                    Button {
                      let target = work.chapters.first { $0.id == resumedChapter } ?? first
                      previewPage = page
                      chapter = ChapterKey(source: site.key, workId: work.workId, chapterId: target.id)
                    } label: {
                      VStack {
                        DetailThumbnail(session: session, library: library, source: site.key, item: item)
                        Text(String(UInt(page) + 1))
                      }
                    }.disabled(!progressReady)
                    .accessibilityLabel(tr("第 {value0} 页").replacingOccurrences(of: "{value0}", with: String(UInt(page) + 1)))
                    .onAppear {
                      if ordinal == previewPager.items.count - 1 && previewPager.automatic && previewPager.hasNext && !previewBusy && previewError == nil {
                        previewAttempt += 1
                      }
                    }
                  }
                  #if os(macOS)
                  let defaultColumns = 6
                  #else
                  let defaultColumns = width >= 600 ? 5 : 3
                  #endif
                  let count = (2...8).contains(previewColumns) ? previewColumns : defaultColumns
                  HStack {
                    Spacer()
                    Picker(tr("每行预览数"), selection: $previewColumns) {
                      Text(tr("自动")).tag(0)
                      ForEach(2...8, id: \.self) { n in
                        Text(tr("每行 {count} 个").replacingOccurrences(of: "{count}", with: String(n))).tag(n)
                      }
                    }.pickerStyle(.menu)
                  }
                  LazyVGrid(columns: Array(repeating: GridItem(.flexible(minimum: 1), spacing: 8), count: count), spacing: 12) {
                    tiles.buttonStyle(.plain)
                  }
                  if previewPager.hasNext {
                    if let previewError { Text(tr(previewError)) }
                    else if previewPager.nextRemotePage > 1 && !previewPager.automatic {
                      Text(tr("本页没有新增预览，可继续加载")).font(.caption).foregroundColor(.secondary)
                    }
                    Button(tr(previewError == nil ? "加载更多预览" : "重试")) {
                      previewPager.startManually()
                      previewAttempt += 1
                    }.disabled(previewBusy)
                  }
                }.task(id: previewAttempt) {
                  guard previewAttempt != lastPreviewAttempt && previewsExpanded else { return }
                  lastPreviewAttempt = previewAttempt
                  await morePreviews()
                }
              }
            }
            if site.comments && detail.allowsComments {
              DetailEntriesPanel(session: session, library: library, site: site, work: detail, kind: .comments,
                locale: locale, incognito: incognito, tr: tr, select: { relatedWork = $0 }, translationPage: translationPage)
            }
            if !detail.series.isEmpty {
              Text(tr("同系列")).font(.headline)
              recommendationCards(detail.series, width: width)
            }
            ForEach(detail.relatedSections) { section in
              VStack(alignment: .leading, spacing: 10) {
                Text(tr(section.title.isEmpty ? "相关作品" : section.title)).font(.headline)
                recommendationCards(section.items, width: width)
              }
            }
            if (site.related && detail.relatedAvailable != false) || !detail.recommendations.isEmpty {
              DetailEntriesPanel(session: session, library: library, site: site, work: detail, kind: .related,
                locale: locale, incognito: incognito, tr: tr, select: { relatedWork = $0 },
                width: width, translationPage: translationPage)
            }
          }
          .frame(maxWidth: 880, alignment: .leading)
          .padding(ParkGap.page)
          .frame(maxWidth: .infinity)
        }
        .loadTagLabels(tagLabels, session: session, source: site.key, locale: locale)
        .task(id: imageAttempt) {
          let urls = [preview?.cover, detail.cover].compactMap { $0 }.filter { !$0.isEmpty }
          imageFailed = false
          for (index, url) in urls.enumerated() {
            if index > 0 && url == urls.first { continue }
            do {
              let asset = try await session.siteImage(library, site: site.key, address: url)
              let pixels = try await decodedPage(asset, maxSize: 1200)
              try Task.checkCancellation()
              cover = pixels
              return
            } catch { if Task.isCancelled { return } }
          }
          imageFailed = !urls.isEmpty
        }
      } else if let problem {
        VStack(spacing: 12) {
          Text(tr(problem))
          if problem == "这个站点需要登录后才能浏览" { Button(tr("去登录")) { showLogin = true }.buttonStyle(ParkPrimaryPillButtonStyle()) }
          Button(tr("重试")) { attempt += 1 }.buttonStyle(ParkGlassPillButtonStyle())
        }.frame(maxWidth: .infinity, maxHeight: .infinity)
      } else {
        ParkPageLoading()
      }
    }
    .parkPageSurface()
    .parkSheet(item: $destination) { target in
      switch target {
      case .similar(let source, let id, let title):
        VStack(alignment: .leading, spacing: 12) {
          Text(tr("书库中已有相似作品")).font(.headline)
          Text("「\(title)」（\(source)）")
          Button(tr("打开已有")) { destination = .existing(source: source, id: id, title: title) }
          Button(tr("仍然收藏")) { changeFavorite(to: true, checkSimilar: false) }
          Button(tr("取消")) { destination = nil }
          if saveFailed { Text(tr("保存失败，请重试")) }
        }.padding().disabled(saving)
      case .existing(let source, let id, let title):
        AnyView(StoredSiteDetails(session: session, source: source, workId: id, title: title, locale: locale,
          incognito: incognito, tr: tr, back: { destination = nil }))
      case .category(let folders):
        FavoriteFolderSelection(folders: folders, saving: saving, failed: saveFailed, tr: tr,
          cancel: { destination = nil }, save: { changeFavorite(to: true, checkSimilar: false, categories: $0) })
      case .author(let link, let label):
        AnyView(ContentLinkDestination(session: session, library: library, site: site, address: link, locale: locale,
          incognito: incognito, tr: tr, authorLabel: label, close: { destination = nil }))
      case .search(let tag):
        AnyView(SourceResults(session: session, library: library, site: site, locale: locale, incognito: incognito,
          tr: tr, startingTag: tag, close: { destination = nil }))
      case .editions(let code):
        AnyView(AggregateSearchPage(session: session, locale: locale, incognito: incognito, tr: tr,
          back: { destination = nil }, initialKeyword: code, category: site.category))
        #if os(macOS)
        .frame(minWidth: 420, idealWidth: 560, minHeight: 320, idealHeight: 440)
        #endif
      }
    }.parkSheet(item: $relatedWork) { selected in
      AnyView(SiteDetails(session: session, library: library, site: site, workId: selected.id, preview: selected,
        locale: locale, incognito: incognito, tr: tr, close: { relatedWork = nil }).id(selected.id))
    }.task(id: attempt) {
      problem = nil
      do {
        let found: SiteWork
        if let existing = detail ?? blockedDetail ?? openedDetail { found = existing }
        else {
          found = try await prompt.perform {
            try await session.siteDetail(library, site: site.key, id: workId, preview: preview, confirmation: $0)
          }
        }
        // Check full metadata before recording a visit or opening a requested chapter.
        let hidden = try await session.hiddenSiteIDs(source: site.key, works: [found])
        try Task.checkCancellation()
        blockedDetail = hidden.contains(found.id) ? found : nil
        guard detail == nil, blockedDetail == nil || revealDetail else { return }
        let opened = try await session.openSiteWork(
          library, site: site, item: found, incognito: incognito)
        if opened.media == "article" { article = try found.articleBlocks() }
        try Task.checkCancellation()
        if let openedEvent, startChapter == nil || opened.chapters.contains(where: { $0.id == startChapter }) {
          try await session.readSubscriptionEvent(openedEvent)
        }
        work = opened
        previewPager = PreviewPager(local: found.thumbnails ?? [], remote: site.thumbnails, total: found.thumbnailsTotal)
        previewError = nil
        detail = found
        if let startChapter, work?.chapters.contains(where: { $0.id == startChapter }) == true {
          chapter = ChapterKey(source: site.key, workId: workId, chapterId: startChapter)
        } else if !incognito, let saved = libraryPath?.chapter,
                  saved.source == site.key, saved.workId == workId,
                  opened.media == "comic" || opened.media == "novel",
                  opened.chapters.contains(where: { $0.id == saved.chapterId }) {
          // Readers resolve their saved position after the previous write drains.
          chapter = saved
        }
      } catch { if !Task.isCancelled { problem = siteMessage(error) } }
    }.siteConfirmation(prompt, tr: tr)
    .parkSheet(isPresented: $showLogin) {
      SiteSettingsPage(session: session, library: library, site: site, locale: locale, tr: tr, signedIn: {
        showLogin = false; attempt += 1
      })
    }
  }

  private func remote(_ text: String) -> some View {
    RemoteText(original: text, dictionary: nil, session: session, library: library, locale: locale, page: translationPage)
  }

  private func morePreviews() async {
    previewBusy = true
    defer { previewBusy = false }
    previewError = nil
    if previewPager.appendLocal() { return }
    do {
      let batch = try await prompt.perform {
        try await session.siteThumbnails(library, site: site.key, work: workId, page: previewPager.nextRemotePage, confirmation: $0)
      }
      try Task.checkCancellation()
      previewPager.append(batch)
    } catch {
      if !Task.isCancelled { previewPager.stopAutomatic(); previewError = siteMessage(error) }
    }
  }
}

@MainActor private struct DetailTagRow: View {
  let session: ProgressSession
  let library: SourceLibrary
  let site: InstalledSite
  let tag: DetailSearchTag
  let locale: String
  let localText: String?
  let tr: (String) -> String
  @ObservedObject var translationPage: TranslationPage
  let ready: Bool
  let isAuthor: Bool
  let canOpen: Bool
  let open: () -> Void
  @State private var translating = false
  @State private var checkingSubscription = false
  @State private var checkFailed = false
  @State private var result: String?
  @State private var failed = false
  @State private var attempt = 0
  @State private var saving = false
  @State private var status: String?

  var body: some View {
    VStack(alignment: .leading) {
      HStack(spacing: 4) {
        let label = Group {
          if !ready || isAuthor || !["", "tag", "tags", "genre", "category", "categories", "标签",
            "female", "male", "mixed", "other", "language", "reclass"].contains(tag.namespace.lowercased()) {
            Text(translationPage.override == false ? tag.name : localText ?? tag.name)
          }
          else { RemoteText(original: tag.name, dictionary: localText, session: session, library: library, locale: locale, page: translationPage) }
        }
        if canOpen { Button(action: open) { label } }
        else { label }
        if let count = tag.count { Text(count.formatted()).font(.caption2).foregroundStyle(.secondary) }
        Menu { actions } label: {
          Image(systemName: "ellipsis").frame(minWidth: 18, minHeight: 24)
            .accessibilityLabel(tr("更多") + " · " + tag.name)
        }.fixedSize()
      }
      .font(.caption.weight(.medium)).buttonStyle(.plain)
      .padding(.horizontal, 8).frame(minHeight: 28)
      .background(Color.secondary.opacity(0.12), in: Capsule())
      .contextMenu { actions }.disabled(saving)
      if saving { ProgressView() }
      if let status { Text(status).font(.caption) }
      if checkFailed {
        Text(tr("部分订阅检查失败，请查看订阅状态")).font(.caption)
        Button(tr("重试")) { checkSubscription(automatic: false) }
      }
    }.parkSheet(isPresented: $translating) {
      VStack(alignment: .leading, spacing: 12) {
        Text(tr("划词翻译")).font(.headline)
        Text(tag.name).textSelection(.enabled)
        if localText != nil { Text(tr("词库译文")).font(.caption) }
        if let text = localText ?? result {
          Text(text).textSelection(.enabled)
          Button(tr("复制译文")) { copy(text) }
        } else if failed {
          Text(tr("翻译失败，请重试"))
          Button(tr("重试")) { attempt += 1 }
        } else { ProgressView() }
        Button(tr("关闭")) { translating = false }.keyboardShortcut(.cancelAction)
      }.padding().task(id: attempt) {
        guard localText == nil else { return }
        failed = false
        do {
          let text = try await session.translateTag(tag.name, locale: locale, library: library)
          try Task.checkCancellation()
          result = text
        } catch { if !Task.isCancelled { failed = true } }
      }
    }
  }

  @ViewBuilder private var actions: some View {
    Button(tr("复制")) {
      copy(tag.name)
      status = tr("已复制「{label}」").replacingOccurrences(of: "{label}", with: tag.name)
    }
    Button(tr("翻译")) { result = nil; failed = false; translating = true }.disabled(!ready)
    if site.subscriptionUpdates {
      Button(tr("订阅此标签更新")) {
        save {
          let added = try await session.subscribeToTag(tag, source: site.key, library: library)
          status = tr(added ? "已添加更新订阅" : "该订阅目标已存在")
          if added { checkSubscription(automatic: true) }
        }
      }
    }
    blockButton(tag.name, prompt: "屏蔽「{label}」")
    if !tag.namespace.isEmpty {
      blockButton(tag.namespace + ":" + tag.name, prompt: "仅屏蔽「{label}」")
    }
  }

  private func blockButton(_ entry: String, prompt: String) -> some View {
    Button(tr(prompt).replacingOccurrences(of: "{label}", with: entry)) {
      save {
        try await session.blockTag(entry)
        status = tr("已屏蔽「{label}」，列表中将隐藏带有该标签的作品").replacingOccurrences(of: "{label}", with: entry)
      }
    }
  }

  private func checkSubscription(automatic: Bool) {
    guard !checkingSubscription else { return }
    checkingSubscription = true
    checkFailed = false
    Task {
      defer { checkingSubscription = false }
      do {
        // 订阅已保存，仅跳过自动基线检查，手动重试不受限制。
        if automatic, try await session.privacySettings().incognito == true { return }
        checkFailed = try await !session.checkSubscriptions(library, force: true)
      }
      catch { if !Task.isCancelled { checkFailed = true } }
    }
  }

  private func save(_ operation: @escaping @MainActor () async throws -> Void) {
    saving = true
    status = nil
    Task {
      defer { saving = false }
      do { try await operation() }
      catch { if !Task.isCancelled { status = tr("保存失败，请重试") } }
    }
  }

  private func copy(_ value: String) {
    #if os(macOS)
    NSPasteboard.general.clearContents()
    NSPasteboard.general.setString(value, forType: .string)
    #else
    UIPasteboard.general.string = value
    #endif
  }
}

@MainActor private struct DetailThumbnail: View {
  let session: ProgressSession
  let library: SourceLibrary
  let source: String
  let item: SiteThumbnail
  @State private var image: CGImage?

  var body: some View {
    Group {
      if let image { Image(decorative: image, scale: 1).resizable().scaledToFit() }
      else { Image(systemName: "photo").foregroundStyle(.secondary) }
    }.frame(maxWidth: .infinity).aspectRatio(0.7, contentMode: .fit).frame(maxHeight: 208).accessibilityHidden(true)
    .task(id: item) {
      guard image == nil else { return }
      do {
        let asset = try await session.siteImage(library, site: source, address: item.url)
        let result: CGImage
        if let width = item.width, let height = item.height, width > 0, height > 0,
          item.offsetX != nil || item.offsetY != nil {
          result = try await Task.detached {
            try withExtendedLifetime(asset) {
              let url = URL(fileURLWithPath: try asset.path())
              let box = CGRect(x: item.offsetX ?? 0, y: item.offsetY ?? 0, width: width, height: height)
              guard let source = CGImageSourceCreateWithURL(url as CFURL, nil),
                    let sprite = CGImageSourceCreateImageAtIndex(source, 0, nil),
                    let tile = sprite.cropping(to: box) else { throw CocoaError(.fileReadCorruptFile) }
              return tile
            }
          }.value
        } else { result = try await decodedPage(asset, maxSize: 320) }
        try Task.checkCancellation()
        image = result
      } catch { }
    }
  }
}

@MainActor private struct ContentLinkDestination: View {
  @Environment(\.openURL) private var openURL
  let session: ProgressSession
  let library: SourceLibrary
  let site: InstalledSite
  let address: String
  let locale: String
  let incognito: Bool
  let tr: (String) -> String
  var authorLabel: String? = nil
  let close: () -> Void
  @State private var target: SiteLinkTarget?
  @State private var problem: String?
  @State private var attempt = 0
  @StateObject private var prompt = SitePrompt()

  private func linkedResults(_ source: InstalledSite, _ url: URL) -> some View {
    SourceResults(session: session, library: library, site: source, locale: locale,
      incognito: incognito, tr: tr, startingLink: url, close: close)
  }

  var body: some View {
    Group {
      switch target {
      case .work(let source, let id):
        SiteDetails(session: session, library: library, site: source, workId: id, preview: nil,
          locale: locale, incognito: incognito, tr: tr, close: close)
      case .search(let source, let url):
        #if os(macOS)
        if source.searchAuthors {
          SiteAuthors(session: session, library: library, site: source, locale: locale,
            incognito: incognito, tr: tr, initial: url, close: close)
        } else {
          linkedResults(source, url)
        }
        #else
        linkedResults(source, url)
        #endif
      case .authorPlaylist(let source, let url):
        AuthorVideoDestination(session: session, library: library, site: source, url: url,
          author: authorLabel ?? url.lastPathComponent, locale: locale, incognito: incognito, tr: tr, close: close)
      default:
        VStack {
          Button(tr("返回"), action: close)
          if let problem {
            Text(tr(problem))
            Button(tr("重试")) { attempt += 1 }
          } else { ParkPageLoading() }
        }
      }
    }.task(id: attempt) {
      problem = nil
      do {
        let result = try await prompt.perform {
          try await session.contentLink(library, source: site, address: address, confirmation: $0)
        }
        try Task.checkCancellation()
        if case .external(let url) = result {
          openURL(url) { opened in if opened { close() } else { problem = "无法打开原站" } }
        } else { target = result }
      } catch { if !Task.isCancelled { problem = siteMessage(error) } }
    }.siteConfirmation(prompt, tr: tr)
  }
}

// Queue display and native playback use distinct identities: a saved cursor is never a media timestamp.
private struct AuthorPlayRequest: Identifiable {
  let id = UUID()
  let list: AuthorVideoList
  let permission: AuthorPlaylistPermission
}

@MainActor private struct AuthorCurrentItem: View {
  let session: ProgressSession
  let list: AuthorVideoList
  @State private var seconds: Int64?
  var body: some View {
    VStack(alignment: .leading) {
      Text(list.author).font(.headline)
      if list.items.indices.contains(list.index) {
        Text(list.items[list.index].title)
        HStack {
          Text("\(list.index + 1) / \(list.items.count)")
          if let seconds { Text(verbatim: String(format: "%lld:%02lld", seconds / 60, seconds % 60)) }
        }.font(.caption.monospacedDigit())
      }
    }.task(id: list.current) {
      seconds = nil
      let progress = try? await session.authorVideoResume(source: list.source, id: list.current)
      if !Task.isCancelled { seconds = progress?.position }
    }
  }
}

@MainActor struct SavedAuthorVideoLists: View {
  let session: ProgressSession
  let library: SourceLibrary
  let incognito: Bool
  let tr: (String) -> String
  let back: () -> Void
  @State private var lists: [AuthorVideoList]?
  @State private var play: AuthorPlayRequest?
  @State private var attempt = 0
  @State private var problem = false
  @State private var opening: Task<Void, Never>?

  var body: some View {
    Group {
      if let play {
        AuthorVideoPlayback(session: session, library: library, request: play, incognito: incognito, tr: tr) {
          self.play = nil; attempt += 1
        }.id(play.id)
      } else {
        VStack(alignment: .leading) {
          ParkSubpageHeader(title: tr("播放列表"), backLabel: tr("返回"), back: back) { EmptyView() }
          if problem { Button(tr("重试")) { attempt += 1 } }
          if let lists {
            if lists.isEmpty { ParkEmptyStateView(icon: "music.note.list", title: tr("没有播放列表")) }
            List(Array(lists.enumerated()), id: \.offset) { _, row in
              Button { open(row) } label: { AuthorCurrentItem(session: session, list: row) }
                .disabled(opening != nil)
            }
          } else if !problem { ParkPageLoading() }
        }
      }
    }.task(id: attempt) {
      do { let rows = try await session.authorPlaylists(); try Task.checkCancellation(); lists = rows; problem = false }
      catch { if !Task.isCancelled { problem = true } }
    }.onDisappear { opening?.cancel(); opening = nil }
  }
  private func open(_ list: AuthorVideoList) {
    guard opening == nil else { return }
    opening = Task {
      defer { opening = nil }
      do {
        let permission = try await session.authorPlaylistPermission()
        try Task.checkCancellation()
        play = .init(list: list, permission: permission)
      } catch { if !Task.isCancelled { problem = true } }
    }
  }
}

@MainActor private struct AuthorVideoDestination: View {
  let session: ProgressSession
  let library: SourceLibrary
  let site: InstalledSite
  let url: URL
  let author, locale: String
  let incognito: Bool
  let tr: (String) -> String
  let close: () -> Void
  @State private var play: AuthorPlayRequest?
  @State private var previous: AuthorVideoList?
  @State private var loaded = false
  @State private var attempt = 0
  @State private var readFailed = false
  @State private var task: Task<Void, Never>?
  @State private var collector = AuthorPlaylistCollector()
  @State private var permission: AuthorPlaylistPermission?
  @State private var shouldPlay = true
  @State private var failure: String?
  @State private var empty = false
  @StateObject private var prompt = SitePrompt()
  var body: some View {
    Group {
      if let play {
        AuthorVideoPlayback(session: session, library: library, request: play, incognito: incognito, tr: tr) {
          self.play = nil; attempt += 1
        }.id(play.id)
      } else {
        VStack(alignment: .leading) {
          Text(author).font(.headline)
          if let previous { AuthorCurrentItem(session: session, list: previous) }
          if task != nil {
            HStack { ProgressView(); Text(verbatim: String(collector.count)); Button(tr("取消")) { task?.cancel() } }
          } else if readFailed {
            Button(tr("重试")) { attempt += 1 }
          } else if loaded {
            HStack {
              if let previous {
                Button(tr("继续播放")) { resume(previous) }
                Button(tr("更新列表")) { collect(playWhenReady: false) }.disabled(incognito)
              } else { Button(tr("播放全部")) { collect(playWhenReady: true) } }
            }
          }
          if let failure {
            Text(tr(failure))
            if task == nil { Button(tr("重试")) { collect(playWhenReady: shouldPlay, retry: true) } }
          }
          if empty { Text(tr("暂无内容")) }
          SourceResults(session: session, library: library, site: site, locale: locale, incognito: incognito,
                        tr: tr, startingLink: url, close: close)
        }
      }
    }.siteConfirmation(prompt, tr: tr)
    .task(id: attempt) {
      do {
        let list = try await session.authorPlaylists().first { $0.source == site.key && $0.url == url.absoluteString }
        try Task.checkCancellation(); previous = list; loaded = true; readFailed = false
      } catch { if !Task.isCancelled { readFailed = true; loaded = false } }
    }.onDisappear { task?.cancel() }
  }
  private func resume(_ list: AuthorVideoList) {
    guard task == nil else { return }
    task = Task {
      defer { task = nil }
      do {
        let p = try await session.authorPlaylistPermission()
        try Task.checkCancellation(); play = .init(list: list, permission: p)
      } catch { if !Task.isCancelled { readFailed = true } }
    }
  }
  private func collect(playWhenReady: Bool, retry: Bool = false) {
    guard task == nil else { return }
    if !retry { collector = .init(); permission = nil; shouldPlay = playWhenReady }
    failure = nil; empty = false
    task = Task {
      defer { task = nil }
      do {
        if permission == nil { permission = try await session.authorPlaylistPermission() }
        guard let permission else { throw CancellationError() }
        while !collector.complete {
          try Task.checkCancellation()
          let page = collector.page, cursor = collector.cursor
          let part = try await prompt.perform { ticket in
            try await session.authorPlaylistPage(library, site: site, url: url, page: page, cursor: cursor, confirmation: ticket)
          }
          try Task.checkCancellation()
          try collector.append(part)
        }
        let finished = try await session.finishAuthorPlaylist(collector, source: site.key, url: url, author: author, permission: permission)
        try Task.checkCancellation()
        if let finished {
          if shouldPlay { play = .init(list: finished, permission: permission) }
          else { attempt += 1 }
        } else { empty = true }
      } catch { if !Task.isCancelled { failure = siteMessage(error) } }
    }
  }
}

@MainActor private struct AuthorVideoPlayback: View {
  let session: ProgressSession
  let library: SourceLibrary
  let request: AuthorPlayRequest
  let incognito: Bool
  let tr: (String) -> String
  let close: () -> Void
  @State private var choice: String?
  @State private var list: AuthorVideoList?
  @State private var key: ChapterKey?
  @State private var retry = 0
  @State private var error: String?
  @StateObject private var prompt = SitePrompt()

  var body: some View {
    Group {
      if let key, let list, list.items.indices.contains(list.index) {
        let i = list.index
        MovieReader(key: key, title: list.items[i].title, incognito: incognito, showBack: true, tr: tr, back: close,
                    library: library, playlistPermission: request.permission,
                    playlistPrevious: i > 0 ? { choose(list.items[i-1].id) } : nil,
                    playlistNext: i+1 < list.items.count ? { choose(list.items[i+1].id) } : nil,
                    playlistItems: list.items, choosePlaylistItem: choose).id(key)
      } else {
        VStack {
          Button(tr("返回"), action: close)
          if let error { Text(tr(error)); Button(tr("重试")) { retry += 1 } }
          else { ParkPageLoading() }
        }
      }
    }.siteConfirmation(prompt, tr: tr)
    .task(id: retry) {
      error = nil
      let wanted = choice ?? request.list.current
      do {
        let resolved = try await prompt.perform { ticket in
          try await session.siteDetail(library, site: request.list.source, id: wanted, confirmation: ticket)
        }
        try Task.checkCancellation()
        guard resolved.id == wanted else { throw SiteReadError.malformed }
        let resume = try await session.authorVideoResume(source: request.list.source, id: wanted)
        let chapters = (resolved.chapters ?? []).map(\.id).filter { !$0.isEmpty }
        let fallback = resolved.singleChapterId.flatMap { $0.isEmpty ? nil : $0 } ?? "_"
        let chapter = resume?.chapterId.flatMap { (chapters.isEmpty ? [fallback] : chapters).contains($0) ? $0 : nil }
          ?? chapters.first ?? fallback
        let updated = try await session.selectAuthorVideo(request.list, id: wanted, permission: request.permission)
        try Task.checkCancellation()
        list = updated; key = ChapterKey(source: updated.source, workId: wanted, chapterId: chapter)
      } catch { if !Task.isCancelled { self.error = siteMessage(error) } }
    }
  }
  private func choose(_ id: String) { key = nil; choice = id; retry += 1 }
}

@MainActor private struct SiteCommentBody: View {
  let row: SiteComment
  let translationPage: TranslationPage?
  let session: ProgressSession
  let library: SourceLibrary
  let site: InstalledSite
  let locale: String
  let incognito: Bool
  let tr: (String) -> String
  @State private var revealed = false
  @State private var expanded = false
  @State private var link: String?

  private var long: Bool { row.body.reduce(0) { $0 + ($1.text?.count ?? 0) } > 800 }
  private var parts: [(index: Int, text: String)] {
    var remaining = 800
    return row.body.enumerated().compactMap { index, part in
      let text = part.text ?? ""
      if expanded { return (index,text) }
      guard remaining > 0 else { return nil }
      let preview = String(text.prefix(remaining))
      remaining -= preview.count
      return (index,preview)
    }
  }
  var body: some View {
    VStack(alignment: .leading) {
      if row.spoiler == true && !revealed {
        Button(tr("显示剧透评论")) { revealed = true }
      } else {
        ForEach(parts, id: \.index) { element in
          let part = row.body[element.index]
          if part.type == "image", let address = part.url {
            ArticlePicture(session: session, library: library, site: site.key, address: address,
              title: element.text, maximum: 1000, tr: tr, openFailedImage: { link = address })
          } else if part.type == "link", let address = part.url {
            Button(element.text.isEmpty ? address : element.text) { link = address }
          } else if !element.text.isEmpty {
            if let translationPage {
              RemoteText(original: element.text, dictionary: nil, session: session, library: library,
                         locale: locale, page: translationPage)
            } else { Text(element.text) }
          }
        }
        if long { Button(tr(expanded ? "收起" : "展开全文")) { expanded.toggle() } }
      }
    }.parkSheet(isPresented: Binding(get: { link != nil },set: { if !$0 { link = nil } })) {
      if let address = link {
        ContentLinkDestination(session: session, library: library, site: site, address: address, locale: locale,
          incognito: incognito, tr: tr, close: { link = nil })
      }
    }
  }
}

// Keep positions in the loaded page so undo can reveal a card in place.
@MainActor private struct LoadedCardRules: ViewModifier {
  let session: ProgressSession
  let source: String
  let works: [SiteWork]
  var parent: [SiteWork] = []
  @Binding var hidden: Set<String>
  @State private var revision = 0

  func body(content: Content) -> some View {
    content.onReceive(NotificationCenter.default.publisher(for: .parkBlockRulesChanged)) { _ in
      revision += 1
    }.task(id: revision) {
      guard revision > 0,
            let next = try? await session.hiddenSiteIDs(source: source, works: works + parent),
            !Task.isCancelled else { return }
      hidden = next
    }
  }
}

@MainActor private struct DetailWorkCards: View {
  let session: ProgressSession
  let library: SourceLibrary
  let site: InstalledSite
  let locale: String
  let tr: (String) -> String
  let works: [SiteWork]
  let width: CGFloat
  let translationPage: TranslationPage?
  let select: (SiteWork) -> Void
  @Environment(\.sizeCategory) private var textSize
  @State private var hidden = Set<String>()

  var body: some View {
    let visible = works.filter { !hidden.contains($0.id) }
    let aspect = ParkAspect.batchAspect(for: visible, mediaType: site.mediaType, category: site.category)
    let viewport = min(width, 880 + 2 * ParkGap.page)
    let grid = viewport - ParkGap.page * 2 >= 720 && site.mediaType != "novel"
    let cardWidth = ParkAspect.shelfCardWidth(viewportWidth: viewport, aspect: aspect,
      accessibility: textSize.isAccessibilityCategory)
    let cards = ForEach(visible) { row in
      ParkWorkCard(session: session, library: library, site: site, work: row, aspect: aspect,
        locale: locale, tr: tr, translationPage: translationPage, onOpen: { select(row) },
        onBlocked: { hidden.insert(row.id) })
        .frame(width: grid ? nil : cardWidth, alignment: .leading)
    }
    Group {
      if grid {
        LazyVGrid(columns: ParkAspect.gridColumns(for: viewport, aspect: aspect,
          accessibility: textSize.isAccessibilityCategory), spacing: ParkGap.l) { cards }
      } else {
        ScrollView(.horizontal, showsIndicators: false) {
          LazyHStack(alignment: .top, spacing: ParkGap.m) { cards }.padding(.vertical, 2)
        }
      }
    }.modifier(LoadedCardRules(session: session, source: site.key, works: works, hidden: $hidden))
  }
}

@MainActor private struct DetailEntriesPanel: View {
  let session: ProgressSession
  let library: SourceLibrary
  let site: InstalledSite
  let work: SiteWork
  let kind: DetailSectionKind
  let locale: String
  let incognito: Bool
  let tr: (String) -> String
  let select: (SiteWork) -> Void
  var parent: SiteComment? = nil
  var width: CGFloat = 0
  var translationPage: TranslationPage? = nil
  @State private var selectedReply: SiteComment?
  @State private var sort = "default"
  @State private var orders: [SiteCommentOrder] = []
  @State private var open = true
  @State private var showAllComments = false
  @State private var entries: [DetailEntry] = []
  @State private var nextPage: Int? = 1
  @State private var cursor: PluginOptionValue?
  @State private var attempt = 0
  @State private var delivered: Int?
  @State private var loading = false
  @State private var refreshing = false
  @State private var problem: String?
  @StateObject private var prompt = SitePrompt()

  var body: some View {
    VStack(alignment: .leading, spacing: 10) {
      if parent == nil {
        HStack {
          Text(tr(kind == .comments ? "评论" : "相关作品")).font(.headline)
          Spacer()
          if kind == .comments && !orders.isEmpty {
            Picker(tr("排序"), selection: Binding(get: {
              sort == "default" ? orders[0].value : sort
            }, set: { value in
              sort = value
              entries.removeAll()
              nextPage = 1
              cursor = nil
              refreshing = false
              delivered = nil
              attempt += 1
            })) {
              ForEach(orders) { order in Text(tr(order.label)).tag(order.value) }
            }.pickerStyle(.menu)
          }
          if kind == .comments && (parent == nil || parent?.repliesAvailable == true) && delivered != nil {
            Button { refreshing = true; attempt += 1 } label: {
              Image(systemName: "arrow.clockwise").font(.caption)
            }.buttonStyle(ParkCircleGlassButtonStyle(size: 30))
          }
        }
      }
      VStack(alignment: .leading, spacing: 10) {
        if kind == .related {
          let relatedWorks: [SiteWork] = entries.compactMap { if case .work(let w) = $0 { return w } else { return nil } }
          if !relatedWorks.isEmpty {
            DetailWorkCards(session: session, library: library, site: site, locale: locale, tr: tr,
              works: relatedWorks, width: width, translationPage: translationPage, select: select)
          }
        } else {
          let shownEntries = (parent == nil && !showAllComments && entries.count > 3) ? Array(entries.prefix(3)) : entries
          ForEach(shownEntries) { entry in
            if case .comment(let row) = entry {
              VStack(alignment: .leading, spacing: 6) {
                if let name = row.author?.name, !name.isEmpty {
                  Text(name).font(.subheadline.weight(.semibold))
                }
                SiteCommentBody(row: row, translationPage: translationPage, session: session, library: library, site: site, locale: locale, incognito: incognito, tr: tr)
                  .lineSpacing(3)
                if row.repliesAvailable == true || row.replies?.isEmpty == false {
                  Button(tr("查看回复")) { selectedReply = row }
                    .font(.caption.weight(.medium))
                    .accessibilityHint(row.author?.name ?? "")
                }
              }
              .frame(maxWidth: .infinity, alignment: .leading)
              .padding(12)
              .parkSurfaceCard(cornerRadius: 12)
            }
          }
          if parent == nil && !showAllComments && entries.count > 3 {
            Button {
              withAnimation { showAllComments = true }
            } label: {
              HStack(spacing: 6) {
                Text(tr("展开") + " (\(entries.count - 3))")
                Image(systemName: "chevron.down")
              }
              .font(.caption.weight(.medium))
              .frame(maxWidth: .infinity)
            }
            .buttonStyle(ParkGlassPillButtonStyle())
          }
        }
        if loading { ProgressView() }
        else if let problem {
          HStack(spacing: 10) {
            Text(tr(problem)).font(.caption).foregroundStyle(.secondary)
            Button(tr("重试")) { attempt += 1 }.buttonStyle(ParkGlassPillButtonStyle())
          }
        } else if delivered != nil {
          if entries.isEmpty { Text(tr(kind == .comments ? "暂无评论" : "暂无内容")).font(.caption).foregroundStyle(.secondary) }
          if nextPage != nil && (kind == .related || showAllComments || parent != nil) {
            Button(tr("加载更多")) { attempt += 1 }.buttonStyle(ParkGlassPillButtonStyle())
          }
        }
      }.task(id: attempt) { await load() }
    }.siteConfirmation(prompt, tr: tr)
    .parkSheet(item: $selectedReply) { row in
      VStack(alignment: .leading) {
        Button(tr("返回")) { selectedReply = nil }
        ScrollView {
          DetailEntriesPanel(session: session, library: library, site: site, work: work, kind: .comments,
            locale: locale, incognito: incognito, tr: tr, select: select, parent: row, translationPage: translationPage)
        }
      }.padding()
    }
  }

  private func load() async {
    guard delivered != attempt, let page = (refreshing ? 1 : nextPage) else { return }
    if let parent, delivered == nil && entries.isEmpty {
      entries = (parent.replies ?? []).map(DetailEntry.comment)
      if parent.repliesAvailable != true { nextPage = nil; delivered = attempt; return }
    }
    if kind == .related && delivered == nil {
      var seen = Set<String>()
      entries = work.recommendations.filter { seen.insert($0.id).inserted }.map(DetailEntry.work)
      if !site.related || work.relatedAvailable == false { nextPage = nil; delivered = attempt; return }
    }
    loading = true
    problem = nil
    do {
      let result = try await prompt.perform { consent in
        try await session.detailEntries(library, site: site, work: work, section: kind, page: page,
          cursor: refreshing ? nil : cursor, confirmation: consent, sort: sort, parent: parent?.id)
      }
      try Task.checkCancellation()
      if result.reset || refreshing { entries.removeAll() }
      if !result.orders.isEmpty { orders = result.orders }
      var seen = Set(entries.map(\.id))
      let fresh = result.entries.filter { seen.insert($0.id).inserted }
      entries.append(contentsOf: fresh)
      nextPage = page > 1 && fresh.isEmpty && !result.entries.isEmpty ? nil : result.nextPage
      cursor = result.cursor
      delivered = attempt
      refreshing = false
    } catch { if !Task.isCancelled { problem = siteMessage(error) } }
    if !Task.isCancelled { loading = false }
  }
}
