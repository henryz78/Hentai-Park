import ImageIO
import Network
import ParkCore
import SwiftUI
import UniformTypeIdentifiers
#if os(iOS)
  import UIKit
#endif

extension Notification.Name {
  static let parkDownloadsChanged = Notification.Name("ParkDownloadsChanged")
}

@MainActor final class DownloadQueue: ObservableObject {
  let exports = ComicExportJobs()
  let recordings = BroadcastRecorder()
  @Published private(set) var gameRevision = 0
  @Published private(set) var failed = false
  private var windows = Set<UUID>()
  private var monitor: NWPathMonitor?
  private var wifi: Bool?
  private var foreground = true
  private var requested = false
  private var worker: Task<Void, Never>?
  private var queueChanges: AsyncStream<Void>.Continuation?
  private var session: ProgressSession?
  private var gameGrants: [[String]: GameLinks] = [:]
  #if os(iOS)
    private var allowance = UIBackgroundTaskIdentifier.invalid
  #endif

  func attach(_ window: UUID) {
    guard windows.insert(window).inserted, monitor == nil else { return }
    let monitor = NWPathMonitor()
    self.monitor = monitor
    monitor.pathUpdateHandler = { [weak self, weak monitor] path in
      let network = path.status == .satisfied ? path.usesInterfaceType(.wifi) : nil
      Task { @MainActor in
        guard let self, let monitor, self.monitor === monitor, self.wifi != network else { return }
        self.wifi = network
        self.worker?.cancel()
        self.refresh()
      }
    }
    monitor.start(queue: DispatchQueue(label: "park.download.network"))
  }

  func detach(_ window: UUID) {
    windows.remove(window)
    guard windows.isEmpty else { return }
    recordings.stopAll()
    monitor?.cancel()
    monitor = nil
    wifi = nil
    requested = false
    worker?.cancel()
  }

  func transition(_ phase: ScenePhase) {
    if phase == .active {
      foreground = true
      refresh()
    } else if phase == .background {
      foreground = false
      #if os(iOS)
        if allowance == .invalid { worker?.cancel() }
      #endif
    }
  }

  func toggle(_ work: LibraryWork, resume: Bool, fallback: ProgressSession) async {
    do {
      try await (session ?? fallback).setDownloadQueued(work, resume: resume)
      downloadChanged([work.libraryID])
      refresh()
    } catch { failed = true }
  }

  func change(_ works: [LibraryWork], resume: Bool, fallback: ProgressSession) async throws {
    try await (session ?? fallback).changeQueue(works, resume: resume)
    downloadChanged(Set(works.map(\.libraryID)))
    refresh()
  }

  func refresh() {
    requested = true
    queueChanges?.yield(())
    startIfNeeded()
  }

  private func changesWhileDownloading() -> AsyncStream<Void> {
    queueChanges?.finish()
    return AsyncStream(bufferingPolicy: .bufferingNewest(1)) { queueChanges = $0 }
  }

  func importComic(_ url: URL, chapterTitle: String, fallback: ProgressSession) async throws {
    let scoped = url.startAccessingSecurityScopedResource()
    defer { if scoped { url.stopAccessingSecurityScopedResource() } }
    try await (session ?? fallback).importComic(from: url, chapterTitle: chapterTitle)
    downloadChanged()
  }

  func remove(_ work: LibraryWork, fallback: ProgressSession) async throws {
    defer { downloadChanged([work.libraryID]) }
    try await (session ?? fallback).removeDownload(work)
  }

  func recoverRecord(_ work: LibraryWork, remove: Bool, fallback: ProgressSession) async throws {
    let library = session ?? fallback
    defer { downloadChanged([work.libraryID]) }
    if remove { try await library.removeInvalidDownloadRecord(work) }
    else {
      try await library.retryDownloadRecord(work)
      refresh()
    }
  }

  func removeRead(fallback: ProgressSession) async throws -> UInt64 {
    let count = try await (session ?? fallback).deleteReadDownloads()
    if count > 0 { downloadChanged() }
    return count
  }

  func didEnqueue(_ id: LibraryWorkID? = nil) {
    downloadChanged(id.map { Set([$0]) })
    refresh()
  }

  func changeWiFiRule() {
    // A worker that was admitted on cellular must stop before re-evaluating its new admission rule.
    worker?.cancel()
    refresh()
  }

  func enqueueGame(_ resolved: ResolvedGameResource, key: [String], title: String, fallback: ProgressSession) async throws {
    let grant = resolved.links
    gameGrants[key] = grant
    do { try await (session ?? fallback).enqueueGame(grant, title: title) }
    catch {
      if gameGrants[key] === grant { gameGrants.removeValue(forKey: key) }
      throw error
    }
    Task { [weak self, weak grant] in
      try? await Task.sleep(nanoseconds: 120_000_000_000)
      if let self, let grant, self.gameGrants[key] === grant { self.gameGrants.removeValue(forKey: key) }
    }
    gameRevision += 1
    refresh()
  }

  func changeGame(_ item: GameDownloadRecord, action: String, fallback: ProgressSession) async throws {
    try await (session ?? fallback).changeGameDownload(item.key, action: action)
    if action != "resume" { gameGrants.removeValue(forKey: item.key) }
    gameRevision += 1
    refresh()
  }

  private func startIfNeeded() {
    guard requested, !windows.isEmpty, foreground, let wifi, worker == nil,
      let library = InstalledSources.library else { return }
    requested = false
    failed = false
    #if os(iOS)
      allowance = UIApplication.shared.beginBackgroundTask(withName: "Download") { [weak self] in
        self?.worker?.cancel()
        self?.endAllowance()
      }
    #endif
    worker = Task {
      do {
        let opened = try await ProgressSession.openApplicationLibrary()
        session = opened
        try await opened.processDownloads(library, wifi: wifi, gameGrant: { key in
          await self.takeGameGrant(key)
        }, observeQueue: { await self.changesWhileDownloading() }) { id in
          await self.completed(id)
        }
      } catch { if !Task.isCancelled { failed = true } }
      await session?.close()
      queueChanges?.finish()
      queueChanges = nil
      session = nil
      worker = nil
      #if os(iOS)
        endAllowance()
      #endif
      startIfNeeded()
    }
  }

  private func completed(_ id: LibraryWorkID?) {
    if let id { downloadChanged([id]) } else { gameRevision += 1 }
  }

  func downloadChanged(_ affected: Set<LibraryWorkID>? = nil) {
    NotificationCenter.default.post(name: .parkDownloadsChanged, object: affected)
  }
  private func takeGameGrant(_ key: [String]) -> GameLinks? { gameGrants.removeValue(forKey: key) }

  #if os(iOS)
    private func endAllowance() {
      if allowance != .invalid { UIApplication.shared.endBackgroundTask(allowance) }
      allowance = .invalid
    }
  #endif
}

struct DownloadRemoval {
  let total: Int
  var deleted = 0
  var failures = 0
  var examples: [String] = []
  var stopping = false
  var running = true
  var processed: Int { deleted + failures }
  var remaining: Int { total - processed }

  func summary(_ tr: (String) -> String) -> String {
    if running {
      return tr("已处理 {done}/{total} 项")
        .replacingOccurrences(of: "{done}", with: String(processed))
        .replacingOccurrences(of: "{total}", with: String(total))
    }
    let result = tr("已删除 {done} 项，失败 {failed} 项")
      .replacingOccurrences(of: "{done}", with: String(deleted))
      .replacingOccurrences(of: "{failed}", with: String(failures))
    return remaining == 0 ? result : result + " · " +
      tr("未执行 {count} 项").replacingOccurrences(of: "{count}", with: String(remaining))
  }
}

@MainActor final class DownloadSelection: ObservableObject {
  @Published var status: Int32?
  @Published var kind: String?
  @Published private var siteKinds: [String: String] = [:]
  @Published var selecting = false
  @Published var busy = false
  @Published var selected = Set<LibraryWorkID>()
  @Published private(set) var removal: DownloadRemoval?

  func stopRemoval() {
    guard removal?.running == true else { return }
    removal?.stopping = true
  }

  func dismissRemoval() {
    if removal?.running == false { removal = nil }
  }

  // The window owns progress across sidebar changes. Never interrupt a file operation
  // midway, and do not start another after the selection or privacy context is gone.
  func removeSelected(_ snapshot: [LibraryWork], remove: @MainActor (LibraryWork) async throws -> Void) async {
    guard !busy, selecting, !snapshot.isEmpty, snapshot.allSatisfy({ selected.contains($0.libraryID) }) else { return }
    busy = true
    defer { busy = false }
    removal = DownloadRemoval(total: snapshot.count)
    for work in snapshot {
      guard removal?.stopping == false, !Task.isCancelled else { break }
      guard selected.contains(work.libraryID) else { continue }
      do {
        try await remove(work)
        guard removal != nil else { return }
        selected.remove(work.libraryID)
        removal?.deleted += 1
      } catch {
        guard removal != nil else { return }
        removal?.failures += 1
        if let count = removal?.examples.count, count < 3 { removal?.examples.append(work.title) }
      }
    }
    removal?.running = false
    if selected.isEmpty { selecting = false }
  }

  func rows(_ works: [LibraryWork]) -> [LibraryWork] {
    works.filter { work in
      work.downloaded && !work.invalidDownload && (status == nil || work.downloadStatus == status)
        && (kind == nil || kind == (work.itemKind ?? siteKinds[work.source]))
    }
  }

  func loadSiteKinds(_ session: ProgressSession, sources: Set<String>) async throws {
    guard let library = InstalledSources.library else { return }
    let kinds = try await session.librarySourceKinds(library, sources: sources)
    try Task.checkCancellation()
    siteKinds = sources.reduce(into: [:]) { $0[$1] = kinds[$1] ?? "comic" }
  }

  func finish() {
    removal = nil
    selected.removeAll()
    selecting = false
  }
}

@MainActor struct DownloadRowSelectionMenu: ViewModifier {
  let enabled: Bool
  let work: LibraryWork
  @ObservedObject var selection: DownloadSelection
  let tr: (String) -> String

  @ViewBuilder func body(content: Content) -> some View {
    if enabled && !selection.selecting {
      content.contextMenu {
        Button(tr("批量选择")) {
          selection.selected = [work.libraryID]
          selection.selecting = true
        }
      }
    } else { content }
  }
}

@MainActor struct InvalidDownloadRow: View {
  let work: LibraryWork
  let session: ProgressSession
  let tr: (String) -> String
  @EnvironmentObject private var queue: DownloadQueue
  @State private var confirming = false
  @State private var busy = false
  @State private var error: String?

  var body: some View {
    VStack(alignment: .leading, spacing: 8) {
      Text(tr("下载记录恢复失败")).font(.headline)
      Text(work.source)
      Text(tr("原始记录和本地文件已保留，可以重试或仅移除记录。"))
      if let error { Text(tr(error)).foregroundStyle(.secondary) }
      HStack {
        Button(tr("重试")) { recover(remove: false) }
        Button(tr("移除记录"), role: .destructive) { confirming = true }
      }.buttonStyle(.borderless).disabled(busy)
    }
    .alert(tr("移除损坏的下载记录？"), isPresented: $confirming) {
      Button(tr("取消"), role: .cancel) {}
      Button(tr("移除记录"), role: .destructive) { recover(remove: true) }
    } message: { Text(tr("只移除无法恢复的下载记录，保留本地文件。")) }
  }

  private func recover(remove: Bool) {
    guard !busy else { return }
    busy = true
    error = nil
    Task {
      defer { busy = false }
      do {
        try await queue.recoverRecord(work, remove: remove, fallback: session)
      } catch { self.error = remove ? "删除失败，请重试" : "下载记录恢复失败，请前往下载页处理" }
    }
  }
}

@MainActor struct DownloadControls<ModeButton: View>: View {
  @ObservedObject var selection: DownloadSelection
  @EnvironmentObject private var queue: DownloadQueue
  let works: [LibraryWork]
  let allWorks: [LibraryWork]
  let hasGameDownloads: Bool
  @Binding var showImport: Bool
  let untypedSources: Set<String>
  let session: ProgressSession
  let tr: (String) -> String
  @State private var confirming = false
  @State private var targets: [LibraryWork] = []
  private var busy: Bool { selection.busy }
  @State private var failed = false
  @State private var catalogFailed = false
  @State private var catalogRetry = 0
  @State private var showLimits = false
  let incognito: Bool
  @State private var showFolders = false
  @State private var importMessage: String?
  let showExports: () -> Void
  let manageCategories: () -> Void

  let recordings: () -> Void
  @ViewBuilder let modeButton: () -> ModeButton
  private let kinds = [("comic", "漫画"), ("video", "视频"), ("voice", "音声"), ("novel", "小说"),
                       ("tavern", "酒馆"), ("game", "游戏"), ("article", "吃瓜"), ("mixed", "混合"), ("unknown", "未知")]
  private let statuses = ["等待下载", "下载中", "已暂停", "下载完成", "下载失败"]

  private var needsTools: Bool {
    selection.kind != nil || selection.status != nil || hasGameDownloads ||
      allWorks.contains { $0.downloaded || $0.invalidDownload }
  }

  private var selectable: [LibraryWork] { works.filter { $0.pendingDeletion == nil } }
  private var selectedWorks: [LibraryWork] { selectable.filter { selection.selected.contains($0.libraryID) } }

  private var removalSummary: String {
    if targets.count == 1, let work = targets.first {
      return tr("从下载列表移除「{title}」并删除已下载内容？").replacingOccurrences(of: "{title}", with: work.title)
    }
    let count = tr("已选择 {value0} 项").replacingOccurrences(of: "{value0}", with: String(targets.count))
    let preview = targets.prefix(3).map { $0.title + " · " + $0.source }.joined(separator: "\n")
    return count + "\n" + tr("已下载的文件也会一并删除。") + "\n" + preview + (targets.count > 3 ? "\n…" : "")
  }

  private var filters: some View {
    ParkFlowLayout {
      Menu {
        Picker(tr("媒体类型"), selection: $selection.kind) {
          Text(tr("全部")).tag(nil as String?)
          ForEach(kinds, id: \.0) { kind, label in Text(tr(label)).tag(Optional(kind)) }
        }.pickerStyle(.inline)
      } label: {
        ParkFilterLabel(title: tr(kinds.first { $0.0 == selection.kind }?.1 ?? "全部类型"))
      }.parkFilterAction()
        .accessibilityLabel(Text(tr("媒体类型")))
        .accessibilityValue(Text(tr(kinds.first { $0.0 == selection.kind }?.1 ?? "全部")))
      Menu {
        Picker(tr("下载状态"), selection: $selection.status) {
          Text(tr("全部")).tag(nil as Int32?)
          ForEach(Array(statuses.enumerated()), id: \.offset) { pair in
            Text(tr(pair.element)).tag(Optional(Int32(pair.offset)))
          }
        }.pickerStyle(.inline)
      } label: {
        let label = selection.status.flatMap { statuses.indices.contains(Int($0)) ? statuses[Int($0)] : nil }
        ParkFilterLabel(title: tr(label ?? "下载状态"))
      }.parkFilterAction()
      .accessibilityLabel(Text(tr("下载状态")))
      .accessibilityValue(Text(tr(selection.status.flatMap { statuses.indices.contains(Int($0)) ? statuses[Int($0)] : nil } ?? "全部")))
      Button { selection.selecting = true } label: {
        Text(tr("批量选择"))
          #if os(iOS)
          .frame(minHeight: 44).contentShape(Rectangle())
          #endif
      }.parkFilterAction().disabled(selectable.isEmpty)
    }
  }

  private var actions: some View {
    Menu {
      if works.contains(where: { $0.downloaded }) {
        queueButton(resume: false, selected: false)
        queueButton(resume: true, selected: false)
        Divider()
      }
      Button { showFolders = true } label: { Label(tr("只读文件夹"), systemImage: "folder") }
      Button { showImport = true } label: { Label(tr("导入本地漫画"), systemImage: "square.and.arrow.down") }
      Button(action: showExports) { Label(tr("导出任务"), systemImage: "square.and.arrow.up") }
      Button(action: recordings) { Label(tr("录制分卷"), systemImage: "record.circle") }
      Button(action: manageCategories) { Label(tr("管理分类"), systemImage: "folder") }
      Button { showLimits = true } label: { Label(tr("下载并发设置"), systemImage: "slider.horizontal.3") }
    } label: {
      Label(tr("更多"), systemImage: "ellipsis").labelStyle(.iconOnly)
    }.buttonStyle(ParkCircleGlassButtonStyle())
  }

  var body: some View {
    VStack(alignment: .leading, spacing: 10) {
      HStack(spacing: 8) {
        if selection.selecting {
          Text(tr("已选 {count}").replacingOccurrences(of: "{count}", with: String(selectedWorks.count)))
            .font(.headline).monospacedDigit()
        } else { Text(tr("下载")).font(.title2.bold()) }
        Spacer()
        if busy { ProgressView() }
        if selection.selecting {
          let ids = Set(selectable.map(\.libraryID))
          let complete = !ids.isEmpty && ids.isSubset(of: selection.selected)
          Button(tr(complete ? "取消全选" : "全选")) {
            selection.selected = complete ? [] : ids
          }.disabled(ids.isEmpty)
          Button(tr("取消")) { selection.finish(); failed = false }
            .keyboardShortcut(.cancelAction).buttonStyle(ParkGlassPillButtonStyle())
        } else {
          if needsTools { modeButton() }
          actions
        }
      }.parkGlassGroup().padding(.horizontal, 16).disabled(busy)
      Group {
        if selection.selecting {
          ParkFlowLayout {
            queueButton(resume: false, selected: true).buttonStyle(ParkGlassPillButtonStyle())
            queueButton(resume: true, selected: true).buttonStyle(ParkGlassPillButtonStyle())
            Button(tr("删除下载") + " · " + String(selectedWorks.count), role: .destructive) {
              targets = selectedWorks
              confirming = !targets.isEmpty
            }.disabled(selectedWorks.isEmpty)
          }
        } else if needsTools { filters }
      }.parkGlassGroup().padding(.horizontal, 16).padding(.vertical, 3).disabled(busy)
      if let importMessage { Text(tr(importMessage)).padding(.horizontal) }
      if let removal = selection.removal {
        VStack(alignment: .leading, spacing: 4) {
          ParkFlowLayout {
            Text(removal.summary(tr)).monospacedDigit().accessibilityAddTraits(.updatesFrequently)
            if removal.running {
              if removal.stopping { Text(tr("正在完成当前项…")).foregroundStyle(.secondary) }
              else if removal.remaining > 1 {
                Button(tr("停止后续删除")) { selection.stopRemoval() }
                  .buttonStyle(ParkGlassPillButtonStyle())
              }
            } else {
              Button(tr("关闭")) { selection.dismissRemoval() }.buttonStyle(ParkGlassPillButtonStyle())
            }
          }
          if !removal.running && !removal.examples.isEmpty {
            Text(removal.examples.joined(separator: "、")).lineLimit(2).font(.subheadline).foregroundStyle(.secondary)
          }
        }.padding(.horizontal)
      }
      if failed { Text(tr("操作失败，请重试")).padding(.horizontal) }
      if catalogFailed {
        HStack {
          Text(tr("站点加载失败，请重试"))
          Button(tr("重试")) { catalogRetry += 1 }.disabled(busy)
        }.padding(.horizontal)
      }
    }
    .padding(.top, 10)
    .onChange(of: selectable.map(\.libraryID)) { ids in selection.selected.formIntersection(ids) }
    .onChange(of: selection.kind) { _ in selection.finish() }
    .onChange(of: selection.status) { _ in selection.finish() }
    .parkSheet(isPresented: $showFolders) { FolderBooks(tr: tr, incognito: incognito).id(incognito) }
    .parkSheet(isPresented: $showLimits) {
      DownloadLimitSettings(session: session, tr: tr, changed: queue.refresh, wifiChanged: queue.changeWiFiRule)
    }
    .fileImporter(isPresented: $showImport, allowedContentTypes: [.zip, UTType(filenameExtension: "cbz") ?? .archive]) { result in
      switch result {
      case .failure(let error):
        if (error as NSError).domain != NSCocoaErrorDomain || (error as NSError).code != NSUserCancelledError {
          importMessage = "无法读取文件，请重试"
        }
      case .success(let url):
        selection.busy = true
        importMessage = nil
        Task {
          defer { selection.busy = false }
          do {
            try await queue.importComic(url, chapterTitle: tr("全本"), fallback: session)
            importMessage = "已导入"
          } catch { importMessage = "导入失败，请检查文件格式" }
        }
      }
    }
    .task(id: CatalogRequest(sources: selection.kind == nil ? [] : untypedSources, retry: catalogRetry)) {
      catalogFailed = false
      guard selection.kind != nil, !untypedSources.isEmpty else { return }
      do { try await selection.loadSiteKinds(session, sources: untypedSources) }
      catch { if !Task.isCancelled { catalogFailed = true } }
    }
    .alert(tr("删除下载？"), isPresented: $confirming) {
      Button(tr("删除"), role: .destructive) {
        let snapshot = selectedWorks
        guard !busy, !snapshot.isEmpty, Set(snapshot.map(\.libraryID)) == Set(targets.map(\.libraryID)) else {
          importMessage = "选择已变化，请重新确认。"
          return
        }
        failed = false
        importMessage = nil
        Task {
          await selection.removeSelected(snapshot) { work in
            try await queue.remove(work, fallback: session)
          }
        }
      }
      Button(tr("取消"), role: .cancel) {}
    } message: {
      Text(removalSummary)
    }
  }

  @ViewBuilder private func queueButton(resume: Bool, selected: Bool) -> some View {
    let scope = selected ? selectedWorks : works
    let eligible = scope.filter { work in
      guard work.downloaded, !work.invalidDownload, work.pendingDeletion == nil, let state = work.downloadStatus else { return false }
      return resume ? state == 2 || state == 4 : state == 0 || state == 1
    }
    let label = selected || works.count != allWorks.count ? (resume ? "继续下载" : "暂停下载") : (resume ? "全部继续" : "全部暂停")
    if !selected || !eligible.isEmpty {
      Button(tr(label) + " · " + String(eligible.count)) {
        guard !busy, !eligible.isEmpty else { return }
        selection.busy = true
        failed = false
        Task {
          defer { selection.busy = false }
          do {
            try await queue.change(eligible, resume: resume, fallback: session)
            if selected { selection.finish() }
          } catch { failed = true }
        }
      }.disabled(busy || eligible.isEmpty)
    }
  }

  private struct CatalogRequest: Equatable {
    let sources: Set<String>
    let retry: Int
  }
}

@MainActor struct DownloadTransferProgress: View {
  let session: ProgressSession
  let work: LibraryWork
  let state: Int32
  let label: String
  @Environment(\.scenePhase) private var phase
  @State private var info: DownloadRowInfo?

  var body: some View {
    VStack(alignment: .leading, spacing: 4) {
      HStack(spacing: 6) {
        if state == 1 && (info?.total ?? 0) == 0 {
          ProgressView().controlSize(.small)
        }
        Text(label)
        if let info, info.total > 0 {
          Text("\(info.done) / \(info.total)").monospacedDigit()
        } else if let info, info.bytes > 0 {
          Text(ByteCountFormatter.string(fromByteCount: Int64(clamping: info.bytes), countStyle: .file))
            .monospacedDigit()
        }
      }.font(.subheadline).foregroundStyle(.secondary)
      if let info, info.total > 0 {
        ProgressView(value: Double(min(info.done, info.total)), total: Double(info.total))
          .progressViewStyle(.linear)
      }
    }
    .accessibilityElement(children: .combine)
    .task(id: phase) {
      guard phase == .active else { return }
      repeat {
        let snapshot = try? await session.downloadRowInfo(work)
        guard !Task.isCancelled else { return }
        info = snapshot
        guard state == 1 else { return }
        do { try await Task.sleep(nanoseconds: 1_000_000_000) } catch { return }
      } while !Task.isCancelled
    }
  }
}

@MainActor struct DownloadRemovalMenu: View {
  let work: LibraryWork
  let session: ProgressSession
  let tr: (String) -> String
  @EnvironmentObject private var queue: DownloadQueue
  @State private var editing = false
  @State private var confirming = false
  @State private var working = false
  @State private var failed = false
  @State private var choosingLine = false
  @State private var videoRevision = 0
  @State private var videoInfo: DownloadRowInfo?
  @State private var shareEpisode: OfflineChapter?

  var body: some View {
    if let pending = work.pendingDeletion {
      Button(tr("重试")) { remove(pending) }.disabled(working)
    } else {
      Menu(tr("更多")) {
        if work.media == "video", videoInfo.map({ info in info.chapters.contains { !info.completed.contains($0.id) } }) ?? true {
          Button(tr("选择下载线路")) { choosingLine = true }
        }
        if let info = videoInfo, info.chapters.count == 1, let chapter = info.chapters.first, info.completed.contains(chapter.id) {
          Button(tr("导出视频文件")) { shareEpisode = chapter }
        }
        if !work.chapters.isEmpty && work.media != "bundle" {
          Button(tr("管理章节")) { editing = true }
        }
        Button(tr("删除下载"), role: .destructive) { confirming = true }
      }
      .accessibilityLabel(Text(tr("更多") + " · " + work.title))
      .disabled(working)
      .onReceive(NotificationCenter.default.publisher(for: .parkDownloadsChanged)) { note in
        guard work.media == "video" else { return }
        if let ids = note.object as? Set<LibraryWorkID>, !ids.contains(work.libraryID) { return }
        videoRevision += 1
      }
      .task(id: videoRevision) {
        if work.media == "video" { videoInfo = try? await session.videoDownloadInfo(work) }
      }
      .parkSheet(isPresented: $choosingLine) {
        DownloadLinePicker(session: session, work: work, tr: tr)
      }
      .sheet(isPresented: Binding(get: { shareEpisode != nil }, set: { if !$0 { shareEpisode = nil } })) {
        if let chapter = shareEpisode {
          VideoEpisodeShare(session: session, work: work, chapter: chapter, tr: tr)
        }
      }
      .parkSheet(isPresented: $editing) {
        ChapterRemovalSheet(work: work, session: session, tr: tr)
      }
      .alert(tr("删除下载？"), isPresented: $confirming) {
        Button(tr("取消"), role: .cancel) {}
        Button(tr("删除"), role: .destructive) { remove([]) }
      } message: {
        Text(work.title + "\n" + tr(work.source == "local" ? "将删除书库中的导入副本，原始归档会保留。" : "已下载的文件也会一并删除。"))
      }
    }
    if failed { Text(tr("删除失败，请重试")) }
  }

  private func remove(_ chapters: [String]) {
    guard !working else { return }
    working = true
    failed = false
    Task {
      defer { working = false }
      do {
        if chapters.isEmpty { try await queue.remove(work, fallback: session) }
        else {
          defer { queue.downloadChanged([work.libraryID]) }
          try await session.removeDownloadedChapters(Set(chapters), from: work)
        }
      } catch { failed = true }
    }
  }
}

@MainActor private struct VideoEpisodeShare: View {
  private final class ExportedEpisode {
    let url: URL
    init(_ url: URL) { self.url = url }
    deinit { try? FileManager.default.removeItem(at: url.deletingLastPathComponent()) }
  }
  let session: ProgressSession
  let work: LibraryWork
  let chapter: OfflineChapter
  let tr: (String) -> String
  @Environment(\.dismiss) private var dismiss
  @State private var file: ExportedEpisode?
  @State private var failed = false
  @State private var attempt = 0

  var body: some View {
    VStack(alignment: .leading, spacing: 12) {
      Text(work.title).font(.headline)
      Text(chapter.title)
      if let file {
        FileShareButton(url: file.url, label: tr("分享")).fixedSize()
      } else if failed {
        Text(tr("无法读取文件，请重试")); Button(tr("重试")) { attempt += 1 }
      } else { ProgressView() }
      Button(tr("完成")) { dismiss() }.keyboardShortcut(.cancelAction)
    }
    .padding()
    #if os(macOS)
    .frame(minWidth: 300, minHeight: 160)
    #endif
    .task(id: attempt) {
      failed = false
      do {
        guard file == nil else { return }
        let url = try await session.exportedVideoEpisode(ChapterKey(source: work.source, workId: work.workId, chapterId: chapter.id))
        let copy = ExportedEpisode(url)
        try Task.checkCancellation()
        file = copy
      } catch { if !Task.isCancelled { failed = true } }
    }
  }
}

@MainActor private struct DownloadLinePicker: View {
  let session: ProgressSession
  let work: LibraryWork
  let tr: (String) -> String
  @Environment(\.dismiss) private var dismiss
  @EnvironmentObject private var queue: DownloadQueue
  @State private var episode: OfflineChapter?
  @State private var grant: VideoLines?
  @State private var failed = false
  @State private var saving = false
  @State private var attempt = 0

  var body: some View {
    VStack(alignment: .leading, spacing: 12) {
      Text(tr("选择下载线路")).font(.headline)
      Text(work.title)
      if let episode { Text(episode.title) }
      if let grant, let episode {
        List(Array(grant.options().enumerated()), id: \.offset) { index, line in
          Button(line.label) {
            guard !saving else { return }
            saving = true
            Task {
              defer { saving = false }
              let key = ChapterKey(source: work.source, workId: work.workId, chapterId: episode.id)
              do {
                try await session.chooseVideoDownloadLine(key: key, lines: grant, index: UInt32(index))
                queue.didEnqueue(work.libraryID)
                dismiss()
              } catch { self.grant = nil; failed = true }
            }
          }
        }
      } else if failed {
        Text(tr("加载失败"))
        Button(tr("重试")) { attempt += 1 }
      } else { ProgressView() }
      Button(tr("取消")) { dismiss() }.keyboardShortcut(.cancelAction)
    }
    .padding().disabled(saving).interactiveDismissDisabled(saving)
    #if os(macOS)
    .frame(minWidth: 320, minHeight: 260)
    #endif
    .task(id: attempt) {
      failed = false
      do {
        let info = try await session.videoDownloadInfo(work)
        guard let next = info.chapters.first(where: { !info.completed.contains($0.id) }),
              let library = InstalledSources.library else { throw SiteReadError.malformed }
        let lines = try await session.videoChoices(library, key: ChapterKey(source: work.source, workId: work.workId, chapterId: next.id))
        try Task.checkCancellation()
        guard !lines.options().isEmpty else { throw SiteReadError.malformed }
        episode = next
        grant = lines
      } catch { if !Task.isCancelled { failed = true } }
    }
  }
}

@MainActor private struct ChapterRemovalSheet: View {
  let work: LibraryWork
  let session: ProgressSession
  let tr: (String) -> String
  @EnvironmentObject private var queue: DownloadQueue
  @Environment(\.dismiss) private var dismiss
  @State private var selected = Set<String>()
  @State private var confirming = false
  @State private var working = false
  @State private var failed = false

  var body: some View {
    VStack(alignment: .leading, spacing: 12) {
      Text(tr("管理章节")).font(.headline)
      Text(work.title)
      List(work.chapters, id: \.id) { chapter in
        Toggle(chapter.title, isOn: Binding(get: { selected.contains(chapter.id) }, set: { checked in
          if checked { selected.insert(chapter.id) } else { selected.remove(chapter.id) }
        }))
      }
      if failed { Text(tr("删除失败，请重试")) }
      HStack {
        Button(tr("取消")) { dismiss() }.keyboardShortcut(.cancelAction)
        Spacer()
        Button(tr("删除下载"), role: .destructive) { confirming = true }.disabled(selected.isEmpty)
      }
    }
    #if os(macOS)
    .frame(minWidth: 320, minHeight: 260)
    #endif
    .padding().disabled(working).interactiveDismissDisabled(working)
    .alert(tr("删除下载？"), isPresented: $confirming) {
      Button(tr("取消"), role: .cancel) {}
      Button(tr("删除"), role: .destructive) {
        guard !working, !selected.isEmpty else { return }
        working = true
        failed = false
        Task {
          defer { working = false; queue.downloadChanged([work.libraryID]) }
          do { try await session.removeDownloadedChapters(selected, from: work); dismiss() }
          catch { failed = true }
        }
      }
    } message: {
      Text(work.chapters.filter { selected.contains($0.id) }.map(\.title).joined(separator: "\n"))
    }
  }
}

@MainActor struct DownloadCategoryButton: View {
  let work: LibraryWork
  let session: ProgressSession
  let tr: (String) -> String
  @State private var editing = false

  var body: some View {
    Button(tr("分类")) { editing = true }.buttonStyle(.borderless)
      .accessibilityHint(Text(work.title))
      .accessibilityIdentifier("category:" + work.source + ":" + work.workId)
      .parkSheet(isPresented: $editing) { DownloadCategorySheet(work: work, session: session, tr: tr) }
  }
}

@MainActor struct DownloadCategorySheet: View {
  let work: LibraryWork
  let session: ProgressSession
  let tr: (String) -> String
  var favoriteOnly = false
  @Environment(\.dismiss) private var dismiss
  @State private var groups: [LibraryCategory]?
  @State private var selected = Set<Int64>()
  @State private var saving = false
  @State private var failed = false
  @State private var reload = 0

  var body: some View {
    VStack(alignment: .leading, spacing: 12) {
      Text(tr("分类")).font(.headline)
      Text(work.title)
      if let groups {
        if groups.isEmpty { Text(tr("还没有分类")) }
        ScrollView {
          VStack(alignment: .leading) {
            ForEach(groups, id: \.id) { row in
              Toggle(row.name, isOn: Binding(get: { selected.contains(row.id) }, set: { checked in
                if checked { selected.insert(row.id) } else { selected.remove(row.id) }
              }))
            }
          }
        }
      } else if !failed { ProgressView() }
      if failed {
        Text(tr("操作失败，请重试"))
        if groups == nil { Button(tr("重试")) { reload += 1 } }
      }
      HStack {
        Button(tr("取消")) { dismiss() }.keyboardShortcut(.cancelAction)
        Button(tr("确定")) {
          guard let groups, !saving else { return }
          let original = Set(groups.filter(\.selected).map(\.id))
          let added = Array(selected.subtracting(original)), removed = Array(original.subtracting(selected))
          if added.isEmpty && removed.isEmpty { dismiss(); return }
          saving = true
          Task {
            defer { saving = false }
            do {
              if favoriteOnly { try await session.editStoredFavoriteCategories(work, added: added, removed: removed) }
              else { try await session.editDownloadCategories(work, added: added, removed: removed) }
              dismiss()
            }
            catch { failed = true }
          }
        }.keyboardShortcut(.defaultAction).disabled(groups?.isEmpty != false)
      }
    }
    .padding().disabled(saving).interactiveDismissDisabled(saving)
    .task(id: reload) {
      do {
        let rows = try await session.downloadCategories(work)
        try Task.checkCancellation()
        selected = Set(rows.filter(\.selected).map(\.id)); groups = rows; failed = false
      } catch { if !Task.isCancelled { failed = true } }
    }
  }
}

@MainActor struct DownloadLimitSettings: View {
  let session: ProgressSession
  let tr: (String) -> String
  let changed: () -> Void
  let wifiChanged: () -> Void
  @Environment(\.dismiss) private var dismiss
  @State private var values: [DownloadLimit: Int] = [:]
  @State private var wifiOnly: Bool?
  @State private var saving = false
  @State private var failed = false
  @State private var reload = 0

  private func label(_ limit: DownloadLimit) -> String {
    switch limit {
    case .sites: return tr("同时下载站点数")
    case .works: return tr("每站同时下载作品数")
    case .pages: return tr("每个下载任务的并发页数")
    }
  }

  var body: some View {
    VStack(alignment: .leading, spacing: 12) {
      Text(tr("下载并发设置")).font(.headline)
      if values.isEmpty && !failed { ProgressView() }
      if let current=wifiOnly {
        Toggle(tr("仅在 Wi-Fi 下下载"),isOn:Binding(get:{current},set:{value in
          guard !saving, value != current else { return }
          saving=true
          Task {
            defer { saving=false }
            do { try await session.setDownloadsOnlyOnWiFi(value);wifiChanged();wifiOnly=value;failed=false }
            catch { failed=true }
          }
        }))
      }
      ForEach(DownloadLimit.allCases, id: \.self) { limit in
        if let current = values[limit] {
          Picker(label(limit), selection: Binding(get: { current }, set: { value in
            guard value != current, !saving else { return }
            saving = true
            Task {
              defer { saving = false }
              do {
                try await session.setDownloadLimit(limit, to: value)
                changed()
                values[limit] = value
                failed = false
              } catch { failed = true }
            }
          })) {
            ForEach(1...8, id: \.self) { Text(String($0)).tag($0) }
          }.pickerStyle(.menu)
        }
      }
      if failed {
        Text(tr("操作失败，请重试"))
        Button(tr("重试")) { if !saving { reload += 1 } }
      }
      Button(tr("完成")) { if !saving { dismiss() } }
    }
    .padding()
    .allowsHitTesting(!saving)
    .interactiveDismissDisabled(saving)
    .task(id: reload) {
      do { values = try await session.downloadLimits(); wifiOnly=try await session.downloadsOnlyOnWiFi(); failed = false }
      catch { failed = true }
    }
  }
}

@MainActor final class ComicExportJobs: ObservableObject {
  struct Job: Identifiable {
    enum State { case running, done(Int), failed(String) }
    let id = UUID()
    let work: LibraryWorkID
    let title: String
    let pdf: Bool
    var state: State = .running
  }
  @Published private(set) var jobs: [Job] = []
  @Published private(set) var revision = 0

  func running(_ work: LibraryWorkID, pdf: Bool) -> Bool {
    jobs.contains { job in
      guard job.work == work && job.pdf == pdf else { return false }
      if case .running = job.state { return true }
      return false
    }
  }

  func start(_ work: LibraryWork, pdfPages: Int32?) {
    let pdf = pdfPages != nil
    guard !running(work.libraryID, pdf: pdf) else { return }
    let job = Job(work: work.libraryID, title: work.title, pdf: pdf)
    jobs.insert(job, at: 0)
    let operation = Task {
      // 用户离开详情或关闭本窗口后，由独立会话完成已经接受的文件导出。
      let session = try await ProgressSession.openApplicationLibrary()
      do {
        let files = try await session.exportComic(work, pdfPages: pdfPages)
        await session.close()
        return files.count
      } catch {
        await session.close()
        throw error
      }
    }
    #if os(iOS)
    let allowance = UIApplication.shared.beginBackgroundTask(withName: "Comic export") { operation.cancel() }
    #endif
    Task {
      #if os(iOS)
      defer { if allowance != .invalid { UIApplication.shared.endBackgroundTask(allowance) } }
      #endif
      let result = await operation.result
      guard let index = jobs.firstIndex(where: { $0.id == job.id }) else { return }
      switch result {
      case .success(let count): jobs[index].state = .done(count)
      case .failure(let error):
        let key: String
        switch error {
        case StorageError.UnavailableDownload: key = "离线文件不可用，请检查存储位置后重试"
        case StorageError.IoFailure, is CocoaError: key = "导出失败，请检查存储空间和写入权限"
        case StorageError.InvalidDownload: key = "下载内容无效或图片无法处理，请检查后重新下载"
        default: key = "导出失败，请重试"
        }
        jobs[index].state = .failed(key)
      }
      revision += 1
    }
  }

  func dismiss(_ id: UUID) {
    jobs.removeAll { job in
      if case .running = job.state { return false }
      return job.id == id
    }
  }

  func fileRemoved() { revision += 1 }
}

@MainActor struct ComicExportActions: View {
  @ObservedObject var jobs: ComicExportJobs
  let work: LibraryWork
  let session: ProgressSession
  let tr: (String) -> String
  @State private var choosing = false
  @State private var limit: Int32 = 300
  @State private var failed = false
  private let choices: [Int32] = [100,300,1000,0]

  var body: some View {
    Menu(tr("导出")) {
      Button(tr("导出为 CBZ")) { jobs.start(work, pdfPages: nil) }.disabled(jobs.running(work.libraryID, pdf: false))
      Button(tr("导出为 PDF")) {
        Task {
          do {
            let saved = try await session.comicPdfLimit()
            limit = choices.contains(saved) ? saved : 300
            failed = false
            choosing = true
          } catch { failed = true }
        }
      }.disabled(jobs.running(work.libraryID, pdf: true))
    }
    .parkSheet(isPresented: $choosing) {
      VStack(alignment: .leading, spacing: 16) {
        Text(tr("导出 PDF")).font(.headline)
        Picker(tr("每个文件最多页数"), selection: $limit) {
          ForEach(choices, id: \.self) { value in
            Text(value == 0 ? tr("不限") : tr("{value0} 页").replacingOccurrences(of: "{value0}", with: String(value))).tag(value)
          }
        }
        Text(tr("超过页数或单个文件过大时自动分成多个文件；导出在后台进行。"))
        HStack {
          Button(tr("取消"), role: .cancel) { choosing = false }
          Button(tr("导出")) { choosing = false; jobs.start(work, pdfPages: limit) }
        }
      }.padding()
    }
    if jobs.running(work.libraryID, pdf: false) || jobs.running(work.libraryID, pdf: true) { ProgressView(tr("正在导出…")) }
    if failed { Text(tr("加载失败")) }
  }
}

@MainActor struct ComicExportShelf: View {
  private struct Removal: Identifiable {
    let id: URL
    let modified: Date
    let size: Int
  }
  @ObservedObject var jobs: ComicExportJobs
  let session: ProgressSession
  let tr: (String) -> String
  @Environment(\.dismiss) private var dismiss
  @State private var files: [URL] = []
  @State private var retry = 0
  @State private var failed = false
  @State private var removal: Removal?
  @State private var removeFailed = false
  var body: some View {
    let names = Dictionary(grouping: files, by: \.lastPathComponent)
    VStack(alignment: .leading) {
      HStack { Text(tr("导出文件")).font(.headline); Spacer(); Button(tr("完成")) { dismiss() } }.padding()
      List {
        if !jobs.jobs.isEmpty {
          Section(header: Text(tr("导出任务"))) {
            ForEach(jobs.jobs) { job in
              VStack(alignment: .leading) {
                Text(job.title + (job.pdf ? " · PDF" : " · CBZ"))
                switch job.state {
                case .running: ProgressView(tr("正在导出…"))
                case .failed(let key):
                  Text(tr(key))
                  Button(tr("移除记录")) { jobs.dismiss(job.id) }
                case .done(let count):
                  Text(tr("已导出 {value0} 个文件").replacingOccurrences(of: "{value0}", with: String(count)))
                  Button(tr("移除记录")) { jobs.dismiss(job.id) }
                }
              }
            }
          }
        }
        Section(header: Text(tr("已导出"))) {
          if failed { Text(tr("加载失败")); Button(tr("重试")) { retry += 1 } }
          else if files.isEmpty && jobs.jobs.isEmpty {
            ParkEmptyStateView(icon: "square.and.arrow.up", title: tr("还没有导出文件"))
              .listRowBackground(Color.clear)
          }
          ForEach(files, id: \.self) { file in
            VStack(alignment: .leading) {
              SavedFileExportButton(url: file, filename: file.lastPathComponent, label: file.lastPathComponent, tr: tr)
              if (names[file.lastPathComponent]?.count ?? 0) > 1 { Text(verbatim: file.deletingLastPathComponent().path).font(.caption) }
              HStack {
                FileShareButton(url: file, label: tr("分享")).fixedSize()
                  .accessibilityHint(Text(verbatim: file.lastPathComponent))
                  .accessibilityIdentifier("export-share:" + file.lastPathComponent)
                if ["pdf", "cbz"].contains(file.pathExtension.lowercased()) {
                  Button(tr("删除"), role: .destructive) {
                    do {
                      let current = URL(fileURLWithPath: file.path)
                      let stat = try current.resourceValues(forKeys: [.fileSizeKey, .contentModificationDateKey])
                      guard let size = stat.fileSize, let modified = stat.contentModificationDate else { throw CocoaError(.fileReadUnknown) }
                      removal = Removal(id: current, modified: modified, size: size)
                      removeFailed = false
                    } catch { removeFailed = true }
                  }
                  .accessibilityHint(Text(file.lastPathComponent))
                  .accessibilityIdentifier("export-delete:" + file.lastPathComponent)
                }
              }
            }
          }
          if removeFailed { Text(tr("操作失败，请重试")) }
        }
      }.buttonStyle(.borderless)
    }
    #if os(macOS)
    .frame(minWidth: 420, idealWidth: 500, minHeight: 320, idealHeight: 420)
    #endif
    .alert(item: $removal) { item in
      Alert(title: Text(tr("删除导出文件？")),
            message: Text(verbatim: (names[item.id.lastPathComponent]?.count ?? 0) > 1 ? item.id.path : item.id.lastPathComponent),
            primaryButton: .destructive(Text(tr("删除"))) {
              Task {
                do {
                  try await session.removeExportedComic(item.id, modified: item.modified, size: item.size)
                  jobs.fileRemoved()
                } catch { removeFailed = true; retry += 1 }
              }
            }, secondaryButton: .cancel(Text(tr("取消"))))
    }
    .task(id: jobs.revision + retry) {
      do { files = try await session.exportedComics(); failed = false }
      catch { if !Task.isCancelled { failed = true } }
    }
  }
}

// References remain device-local. Only decoded pixels are handed to the view.
private struct FolderReference: Codable, Identifiable, Sendable {
  let id: UUID
  var name: String
  var bookmark: Data
  var positions: [String: String] = [:]

  static func bookmark(_ url: URL) throws -> Data {
    #if os(macOS)
      return try url.bookmarkData(options: [.withSecurityScope, .securityScopeAllowOnlyReadAccess], includingResourceValuesForKeys: nil, relativeTo: nil)
    #else
      return try url.bookmarkData(options: .minimalBookmark, includingResourceValuesForKeys: nil, relativeTo: nil)
    #endif
  }

  func resolve() throws -> (URL, Bool) {
    var stale = false
    #if os(macOS)
      let opts: URL.BookmarkResolutionOptions = [.withSecurityScope, .withoutUI]
    #else
      let opts: URL.BookmarkResolutionOptions = []
    #endif
    let root = try URL(resolvingBookmarkData: bookmark, options: opts, relativeTo: nil, bookmarkDataIsStale: &stale)
    return (root, stale)
  }

  func children(_ book: String?) throws -> ([String], Data?) {
    let (root, stale) = try resolve()
    let scoped = root.startAccessingSecurityScopedResource()
    defer { if scoped { root.stopAccessingSecurityScopedResource() } }
    let folder = book.map { root.appendingPathComponent($0, isDirectory: true) } ?? root
    guard try folder.resourceValues(forKeys: [.isSymbolicLinkKey]).isSymbolicLink != true else { throw CocoaError(.fileReadNoPermission) }
    let keys: Set<URLResourceKey> = [.isDirectoryKey, .isRegularFileKey, .isSymbolicLinkKey]
    let urls = try FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: Array(keys), options: .skipsHiddenFiles)
    let names = urls.compactMap { url -> String? in
      guard let v = try? url.resourceValues(forKeys: keys), v.isSymbolicLink != true else { return nil }
      if book == nil { return v.isDirectory == true ? url.lastPathComponent : nil }
      guard v.isRegularFile == true, ["jpg","jpeg","png","webp","avif","gif","heic","bmp"].contains(url.pathExtension.lowercased()) else { return nil }
      return url.lastPathComponent
    }
    return (names.sorted { $0.localizedStandardCompare($1) == .orderedAscending }, stale ? try Self.bookmark(root) : nil)
  }

  func page(_ book: String, _ name: String) throws -> CGImage {
    let (root, _) = try resolve()
    let scoped = root.startAccessingSecurityScopedResource()
    defer { if scoped { root.stopAccessingSecurityScopedResource() } }
    let folder = root.appendingPathComponent(book, isDirectory: true)
    let file = folder.appendingPathComponent(name)
    for url in [folder, file] {
      guard try url.resourceValues(forKeys: [.isSymbolicLinkKey]).isSymbolicLink != true else { throw CocoaError(.fileReadNoPermission) }
    }
    let options: [CFString: Any] = [
      kCGImageSourceCreateThumbnailFromImageAlways: true,
      kCGImageSourceCreateThumbnailWithTransform: true,
      kCGImageSourceThumbnailMaxPixelSize: 3200
    ]
    guard let src = CGImageSourceCreateWithURL(file as CFURL, nil),
          let image = CGImageSourceCreateThumbnailAtIndex(src, 0, options as CFDictionary) else { throw CocoaError(.fileReadCorruptFile) }
    return image
  }
}

@MainActor private struct FolderBooks: View {
  let tr: (String) -> String
  let incognito: Bool
  @Environment(\.dismiss) private var dismiss
  @AppStorage("localFolderBookmarks") private var saved = Data()
  @AppStorage("localFolderBookmarks.recovery") private var recovery = Data()
  @State private var invalidRows: [Data] = []
  @State private var unreadable = false
  @State private var loaded = false
  @State private var roots: [FolderReference] = []
  @State private var selected: UUID?
  @State private var book: String?
  @State private var names: [String] = []
  @State private var index = 0
  @State private var pixels: CGImage?
  @State private var companion: CGImage?
  @State private var aspects: [Double] = []
  @State private var dual = false
  @State private var cover = true
  @State private var split = false
  @State private var right = false
  @State private var gray = false
  @State private var inverted = false

  private var spreads: [ComicSpread] {
    ComicSpread.pages(aspects: aspects, dual: dual, coverSingle: cover, splitWide: split, rtl: false)
  }

  private var spreadIndex: Int {
    spreads.firstIndex { ($0.first == Int32(index) && ($0.half == .right) == right) || $0.second == Int32(index) } ?? 0
  }

  private func turn(_ id: UUID, _ delta: Int) {
    let target = spreadIndex + delta
    guard !busy, spreads.indices.contains(target) else { return }
    let spread = spreads[target]
    right = spread.half == .right
    load(id, book: book, at: Int(spread.first))
  }

  private func artwork(_ image: CGImage) -> some View {
    let original = Image(decorative: image, scale: 1).resizable().scaledToFit()
    return Group {
      if inverted { original.colorInvert() } else { original }
    }.saturation(gray ? 0 : 1)
  }
  @State private var failed = false
  @State private var busy = false
  @State private var picking = false
  @State private var removing: UUID?

  private func readFolders() {
    guard !loaded else { return }
    loaded = true
    guard !incognito, !saved.isEmpty else { return }
    guard let rows = (try? JSONSerialization.jsonObject(with: saved)) as? [Any] else {
      unreadable = true
      if recovery.isEmpty { recovery = saved }
      return
    }
    var ids = Set<UUID>()
    for row in rows {
      guard let bytes = try? JSONSerialization.data(withJSONObject: row, options: .fragmentsAllowed) else {
        unreadable = true
        break
      }
      if let ref = try? JSONDecoder().decode(FolderReference.self, from: bytes), ids.insert(ref.id).inserted {
        roots.append(ref)
      } else { invalidRows.append(bytes) }
    }
    if (unreadable || !invalidRows.isEmpty) && recovery.isEmpty { recovery = saved }
  }

  private func persist() {
    guard !incognito, loaded, !unreadable else { return }
    do {
      if invalidRows.isEmpty {
        saved = try JSONEncoder().encode(roots)
      } else {
        let valid = try roots.map { try JSONSerialization.jsonObject(with: JSONEncoder().encode($0)) }
        let preserved = try invalidRows.map { try JSONSerialization.jsonObject(with: $0, options: .fragmentsAllowed) }
        saved = try JSONSerialization.data(withJSONObject: valid + preserved)
      }
    } catch { failed = true }
  }

  private func load(_ id: UUID, book title: String?, at page: Int? = nil) {
    guard !busy, let pos = roots.firstIndex(where: { $0.id == id }) else { return }
    let ref = roots[pos]
    busy = true
    failed = false
    pixels = nil
    companion = nil
    selected = id
    book = title
    if page == nil { names = [] }
    Task {
      defer { busy = false }
      do {
        if page == nil {
          let (list, renewal) = try await Task.detached { try ref.children(title) }.value
          names = list
          right = false
          aspects = Array(repeating: 0, count: list.count)
          if let renewal { roots[pos].bookmark = renewal; persist() }
        }
        guard let title, !names.isEmpty else { return }
        index = page ?? names.firstIndex(of: ref.positions[title] ?? "") ?? 0
        guard names.indices.contains(index) else { return }
        // Decode at most the current page and its candidate neighbour. A wide page stands alone.
        let file = names[index]
        let image = try await Task.detached { try ref.page(title, file) }.value
        aspects[index] = Double(image.width) / Double(max(1,image.height))
        if dual && !(cover && index == 0) && aspects[index] <= 1 && index+1 < names.count {
          let next = names[index+1]
          let other = try await Task.detached { try ref.page(title,next) }.value
          aspects[index+1] = Double(other.width) / Double(max(1,other.height))
          if aspects[index+1] <= 1 { companion = other }
        }
        if !dual && split && image.width > image.height {
          let middle = image.width / 2
          pixels = image.cropping(to: CGRect(x: right ? middle : 0, y: 0,
            width: right ? image.width-middle : middle, height: image.height))
        } else { pixels = image; right = false }
        guard !incognito else { return }
        roots[pos].positions[title] = file
        persist()
      } catch { failed = true }
    }
  }

  var body: some View {
    VStack(spacing: 12) {
      HStack {
        Button(tr("返回")) {
          failed = false
          if let selected, book != nil { load(selected, book: nil) }
          else if selected != nil { selected = nil; names = [] }
          else { dismiss() }
        }
        Spacer()
        Text(book ?? tr("只读文件夹")).font(.headline).lineLimit(1)
        Spacer()
        if let selected { Button(tr("刷新")) { load(selected, book: book) } }
      }
      if busy { ProgressView() }
      if unreadable || !invalidRows.isEmpty { Text(tr("部分文件夹记录无法读取，已保留原记录。")) }
      if failed { Text(tr("请重新选择文件夹以授予读取权限")) }
      if let selected {
        if names.isEmpty && !busy && !failed { Text(tr("没有找到")) }
        if book == nil {
          List(names, id: \.self) { name in Button(name) { load(selected, book: name) } }
        } else if !names.isEmpty {
          HStack(spacing: 2) {
            if let pixels { artwork(pixels).accessibilityLabel(names[index]) }
            if let companion { artwork(companion).accessibilityLabel(names[index+1]) }
          }
          HStack {
            Button(tr("上一页")) { turn(selected,-1) }.disabled(busy || spreadIndex == 0)
            Text("\(index+1) / \(names.count)").monospacedDigit()
            Button(tr("下一页")) { turn(selected,1) }.disabled(busy || spreadIndex+1 >= spreads.count)
            Menu {
              Toggle(tr("双页显示"),isOn:$dual)
              Toggle(tr("首页单独显示"),isOn:$cover).disabled(!dual)
              Toggle(tr("拆分宽页"),isOn:$split).disabled(dual)
              Toggle(tr("灰度"),isOn:$gray)
              Toggle(tr("反色"),isOn:$inverted)
            } label: { Label(tr("阅读设置"),systemImage:"slider.horizontal.3") }.disabled(busy)
          }
          .onChange(of: [dual,cover,split]) { _ in
            right = false
            let target = spreads.first { $0.first == Int32(index) || $0.second == Int32(index) }
            load(selected,book:book,at:target.map { Int($0.first) } ?? index)
          }
        }
      } else {
        Text(tr("选择漫画所在的父文件夹，每个子文件夹为一本漫画。")).font(.callout)
        Button(tr("添加文件夹")) { picking = true }.disabled(unreadable)
        List(roots) { root in
          HStack {
            Button(root.name) { load(root.id, book: nil) }
            Spacer()
            Button(tr("移除"), role: .destructive) { removing = root.id }
          }.buttonStyle(.borderless)
        }
      }
    }
    .padding().disabled(busy)
    .onAppear { readFolders() }
    .fileImporter(isPresented: $picking, allowedContentTypes: [.folder]) { result in
      do {
        let url = try result.get()
        let access = url.startAccessingSecurityScopedResource()
        defer { if access { url.stopAccessingSecurityScopedResource() } }
        let bookmark = try FolderReference.bookmark(url)
        let old = roots.firstIndex { (try? $0.resolve().0.standardizedFileURL) == url.standardizedFileURL }
        let id = old.map { roots[$0].id } ?? UUID()
        if let old { roots[old].bookmark = bookmark }
        else { roots.append(FolderReference(id: id, name: url.lastPathComponent, bookmark: bookmark)) }
        persist()
        load(id, book: nil)
      } catch { failed = true }
    }
    .alert(tr("移除文件夹引用和阅读进度？原文件会保留。"), isPresented: Binding(get: { removing != nil }, set: { if !$0 { removing = nil } })) {
      Button(tr("移除"), role: .destructive) { roots.removeAll { $0.id == removing }; persist() }
      Button(tr("取消"), role: .cancel) {}
    }
  }
}
