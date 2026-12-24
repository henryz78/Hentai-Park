import Foundation

private actor ExportDirectories {
  static let shared = ExportDirectories()

  func roots(current: URL, library: URL, remember: Bool) throws -> Set<URL> {
    #if os(iOS)
      return [current]
    #else
      let registry = library.appendingPathComponent("export_directories.json")
      let saved = FileManager.default.fileExists(atPath: registry.path)
        ? try JSONDecoder().decode([String].self, from: Data(contentsOf: registry)) : []
      guard saved.allSatisfy({ $0.hasPrefix("/") }) else { throw SiteReadError.malformed }
      var roots = Set(saved.map { URL(fileURLWithPath: $0, isDirectory: true).standardizedFileURL })
      let inserted = roots.insert(current.standardizedFileURL).inserted
      if remember && inserted {
        try JSONEncoder().encode(roots.map(\.path).sorted()).write(to: registry, options: .atomic)
      }
      return roots
    #endif
  }
}

private struct DownloadPreferences: Decodable, Sendable {
  let adultConfirmed: Bool?
  let downloadWifiOnly: Bool?
  let downloadSiteConcurrency: Int?
  let downloadTaskConcurrency: Int?
  let downloadConcurrency: Int?
  let downloadDirectory: String?
  let pdfPagesPerFile: Int32?
  let language: String?

  func limit(_ value: Int?, default fallback: Int) -> UInt32 {
    UInt32(max(1, min(8, value ?? fallback)))
  }
}

public struct LibraryWorkID: Hashable, Sendable {
  public let source: String
  public let work: String
  public init(source: String, work: String) {
    self.source = source
    self.work = work
  }
}

public extension LibraryWork {
  var libraryID: LibraryWorkID { LibraryWorkID(source: source, work: workId) }
}

public enum DownloadLimit: String, CaseIterable, Sendable {
  case sites = "downloadSiteConcurrency"
  case works = "downloadTaskConcurrency"
  case pages = "downloadConcurrency"
}

extension ProgressSession {
  public func downloadsOnlyOnWiFi() async throws -> Bool {
    try await preferences(DownloadPreferences.self).downloadWifiOnly ?? false
  }
  public func setDownloadsOnlyOnWiFi(_ enabled: Bool) async throws {
    try await run { store, _ in try store.savePreference(name:"downloadWifiOnly",json:String(enabled)) }
  }
  public func enqueueVoiceNode(site:String, work:SiteWork, node:VoiceNode, folder:VoiceFolder? = nil) async throws {
    let prefs=try await preferences(DownloadPreferences.self)
    guard prefs.adultConfirmed == true else { throw SiteReadError.malformed }
    let current:VoiceNode
    if let folder {
      guard let owned=folder.entries.first(where:{$0.id==node.id && $0.name==node.name && $0.type==node.type}) else { throw SiteReadError.malformed }
      current=owned
    } else { current=node }
    var obj:[String:Any]=["id":current.id,"name":current.name,"type":current.type]
    if current.playable {
      let subtitles=folder?.subtitles(for:current).map(\.id) ?? current.subtitleIds ?? []
      if !subtitles.isEmpty { obj["subtitleIds"]=subtitles }
    }
    let json=String(decoding:try JSONSerialization.data(withJSONObject:obj),as:UTF8.self)
    let book=DownloadBook(source:site,work:work.id,title:work.title,media:"voice",domain:"voice",cover:nil,singleChapterId:nil)
    let target=try downloadDirectory(configured:prefs.downloadDirectory)
    try await run { store,_ in try store.enqueueAttachmentBundle(book:book,node:json,scope:nil,directory:target.path) }
  }
  public func downloadLimits() async throws -> [DownloadLimit: Int] {
    let settings = try await preferences(DownloadPreferences.self)
    return [
      .sites: Int(settings.limit(settings.downloadSiteConcurrency, default: 3)),
      .works: Int(settings.limit(settings.downloadTaskConcurrency, default: 1)),
      .pages: Int(settings.limit(settings.downloadConcurrency, default: 3)),
    ]
  }

  public func setDownloadLimit(_ limit: DownloadLimit, to value: Int) async throws {
    guard (1...8).contains(value) else { throw CocoaError(.coderInvalidValue) }
    try await run { store, _ in try store.savePreference(name: limit.rawValue, json: String(value)) }
  }

  public func setComicPdfLimit(_ pages: Int32) async throws {
    guard (0...5000).contains(pages) else { throw SiteReadError.malformed }
    try await run { store, _ in try store.savePreference(name: "pdfPagesPerFile", json: String(pages)) }
  }

  public func comicPdfLimit() async throws -> Int32 {
    try await preferences(DownloadPreferences.self).pdfPagesPerFile ?? 300
  }

  public func importComic(from url: URL, chapterTitle: String) async throws {
    guard url.isFileURL, ["cbz", "zip"].contains(url.pathExtension.lowercased()) else {
      throw SiteReadError.malformed
    }
    let settings = try await preferences(DownloadPreferences.self)
    let destination = try downloadDirectory(configured: settings.downloadDirectory)
    try await run { store, request in
      _ = try store.importComic(archivePath: url.path, filename: url.lastPathComponent,
        directory: destination.path, chapterTitle: chapterTitle, request: request)
    }
  }

  public func exportComic(_ work: LibraryWork, pdfPages: Int32?) async throws -> [URL] {
    let settings = try await preferences(DownloadPreferences.self)
    guard work.downloaded, !work.invalidDownload, work.media == "comic", !work.chapters.isEmpty else {
      throw SiteReadError.malformed
    }
    let output = try downloadDirectory(configured: settings.downloadDirectory).appendingPathComponent("exports", isDirectory: true)
    _ = try await ExportDirectories.shared.roots(current: output, library: directory, remember: true)
    let cache = try FileManager.default.url(for: .cachesDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
    let locale = settings.language.flatMap { $0.isEmpty ? nil : $0 } ?? Locale.preferredLanguages.first ?? "en"
    return try await run { store, request in
      if let pages = pdfPages {
        guard (0...5000).contains(pages) else { throw SiteReadError.malformed }
        try store.savePreference(name: "pdfPagesPerFile", json: String(pages))
      }
      return try store.exportComic(source: work.source, workId: work.workId, format: pdfPages == nil ? .cbz : .pdf,
        maxPages: pdfPages ?? 0, directory: output.path, cacheDirectory: cache.path, locale: locale,
        request: request).map { output.appendingPathComponent($0) }
    }
  }

  public func exportedComics() async throws -> [URL] {
    let settings = try await preferences(DownloadPreferences.self)
    let output = try downloadDirectory(configured: settings.downloadDirectory).appendingPathComponent("exports", isDirectory: true)
    let files = FileManager.default
    let roots = try await ExportDirectories.shared.roots(current: output, library: directory, remember: false)
    let keys: [URLResourceKey] = [.isRegularFileKey, .isSymbolicLinkKey, .contentModificationDateKey]
    var entries: [URL] = []
    for root in roots where files.fileExists(atPath: root.path) {
      guard try root.resourceValues(forKeys: [.isSymbolicLinkKey]).isSymbolicLink != true else { continue }
      entries += try files.contentsOfDirectory(at: root, includingPropertiesForKeys: keys, options: .skipsHiddenFiles)
    }
    return try entries.compactMap { url -> (URL, Date)? in
      let values = try url.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .contentModificationDateKey])
      guard values.isRegularFile == true, values.isSymbolicLink != true else { return nil }
      return (url, values.contentModificationDate ?? .distantPast)
    }.sorted { $0.1 == $1.1 ? $0.0.path < $1.0.path : $0.1 > $1.1 }.map(\.0)
  }

  public func removeExportedComic(_ selected: URL, modified: Date, size: Int) async throws {
    guard ["pdf", "cbz"].contains(selected.pathExtension.lowercased()),
          try await exportedComics().contains(selected) else { throw SiteReadError.malformed }
    let current = URL(fileURLWithPath: selected.path)
    let values = try current.resourceValues(forKeys: [.contentModificationDateKey, .fileSizeKey, .isSymbolicLinkKey])
    guard values.isSymbolicLink != true, values.contentModificationDate == modified, values.fileSize == size else {
      throw SiteReadError.malformed
    }
    try FileManager.default.removeItem(at: current)
  }

  func downloadDirectory(configured: String?) throws -> URL {
    let owned = directory.appendingPathComponent("downloads", isDirectory: true)
    #if os(iOS)
      var root = owned
      try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
      var values = URLResourceValues()
      values.isExcludedFromBackup = true
      try root.setResourceValues(values)
      return root
    #else
      guard let configured, !configured.isEmpty else { return owned }
      guard configured.hasPrefix("/") else { throw SiteReadError.malformed }
      return URL(fileURLWithPath: configured, isDirectory: true)
    #endif
  }

  public func enqueueDownload(
    work: LibraryWork, detail: SiteWork, chapters: [OfflineChapter],
    lines: VideoLines? = nil, index: UInt32? = nil
  ) async throws {
    guard work.workId == detail.id, !chapters.isEmpty,
      chapters.allSatisfy({ work.chapters.contains($0) }) else { throw SiteReadError.malformed }
    let settings = try await preferences(DownloadPreferences.self)
    guard settings.adultConfirmed == true else { throw SiteReadError.malformed }
    let root = try downloadDirectory(configured: settings.downloadDirectory)
    let book = DownloadBook(
      source: work.source, work: work.workId, title: work.title, media: work.media,
      domain: work.contentDomain ?? "", cover: detail.cover,
      singleChapterId: detail.chapters?.isEmpty != false ? work.chapters.first?.id : nil)
    try await run { store, _ in
      try store.enqueueDownload(book: book, chapters: chapters, directory: root.path, lines: lines, index: index)
    }
  }

  public func enqueueGame(_ links: GameLinks, title: String) async throws {
    let settings = try await preferences(DownloadPreferences.self)
    guard settings.adultConfirmed == true else { throw SiteReadError.malformed }
    let root = try downloadDirectory(configured: settings.downloadDirectory)
    try await run { store, _ in
      _ = try links.enqueueDownload(store: store, directory: root.path, title: title)
    }
  }

  public func videoDownloadInfo(_ work: LibraryWork) async throws -> DownloadRowInfo {
    guard work.media == "video", work.downloaded else { throw SiteReadError.malformed }
    return try await run { store, _ in try store.downloadRowInfo(source: work.source, work: work.workId) }
  }

  public func downloadRowInfo(_ work: LibraryWork) async throws -> DownloadRowInfo {
    guard work.downloaded, !work.invalidDownload else { throw SiteReadError.malformed }
    return try await run { store, _ in try store.downloadRowInfo(source: work.source, work: work.workId) }
  }

  public func offlineCoverAsset(_ work: LibraryWork) async throws -> PageImage? {
    guard work.downloaded, !work.invalidDownload, work.media == "comic", let first = work.chapters.first else {
      return nil
    }
    let key = ChapterKey(source: work.source, workId: work.workId, chapterId: first.id)
    let cache = try FileManager.default.url(for: .cachesDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
    return try await run { store, request in
      let images = try store.chapterImages(key: key, cacheDirectory: cache.path)
      guard images.count() > 0 else { return nil }
      return try images.image(index: 0, crop: false, preload: false, request: request)
    }
  }

  public func chooseVideoDownloadLine(key: ChapterKey, lines: VideoLines, index: UInt32) async throws {
    try await run { store, _ in try store.chooseVideoDownloadLine(key: key, lines: lines, index: index) }
  }

  public func exportedVideoEpisode(_ key: ChapterKey) async throws -> URL {
    let folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
    try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: false)
    do {
      let file = try await run { store, request in
        try store.exportVideoEpisode(key: key, destination: folder.path, request: request)
      }
      try FileManager.default.setAttributes([.posixPermissions: 0o400], ofItemAtPath: file)
      return URL(fileURLWithPath: file)
    } catch {
      try? FileManager.default.removeItem(at: folder)
      throw error
    }
  }

  public func changeQueue(_ works: [LibraryWork], resume: Bool) async throws {
    let targets = works.map { DownloadTarget(source: $0.source, work: $0.workId) }
    let changed = try await run { store, _ in try store.changeDownloadQueue(targets: targets, resume: resume) }
    if !resume {
      for target in changed {
        downloadRequests[LibraryWorkID(source: target.source, work: target.work)]?.values.forEach { $0.cancel() }
      }
    }
  }

  public func setDownloadQueued(_ work: LibraryWork, resume: Bool) async throws {
    try await run { store, _ in
      try store.setDownloadQueued(source: work.source, work: work.workId, resume: resume)
    }
    if !resume {
      let id = work.libraryID
      downloadRequests[id]?.values.forEach { $0.cancel() }
    }
  }

  public func removeDownload(_ work: LibraryWork) async throws {
    downloadRequests[work.libraryID]?.values.forEach { $0.cancel() }
    try await run { store, _ in
      _ = try store.deleteDownload(source: work.source, workId: work.workId, chapters: [])
    }
  }

  public func removeDownloadedChapters(_ ids: Set<String>, from work: LibraryWork) async throws {
    guard !ids.isEmpty, work.downloaded, !work.invalidDownload,
          ids.isSubset(of: Set(work.chapters.map(\.id)).union(work.pendingDeletion ?? [])) else {
      throw CocoaError(.coderInvalidValue)
    }
    let ordered = ids.sorted()
    try await run { store, _ in
      _ = try store.deleteDownload(source: work.source, workId: work.workId, chapters: ordered)
    }
  }

  public func retryDownloadRecord(_ work: LibraryWork) async throws {
    try await run { store, _ in
      _ = try store.downloadChapters(source: work.source, work: work.workId)
    }
  }

  public func removeInvalidDownloadRecord(_ work: LibraryWork) async throws {
    try await run { store, _ in
      try store.removeInvalidDownload(source: work.source, work: work.workId)
    }
  }

  private func download(
    _ library: SourceLibrary, id: LibraryWorkID, sites: UInt32, works: UInt32, pages: UInt32
  ) async throws -> Bool {
    let token = UUID(), request = Request(), root = directory
    downloadRequests[id, default: [:]][token] = request
    defer {
      downloadRequests[id]?.removeValue(forKey: token)
      if downloadRequests[id]?.isEmpty == true { downloadRequests.removeValue(forKey: id) }
    }
    return try await run(request: request) { store, request in
      try library.service(directory: root, request: request).runDownload(
        store: store, source: id.source, work: id.work, sites: sites, works: works, pages: pages,
        request: request)
    }
  }

  /// 一次唤醒持续到队列清空。下载文件、断点及跨窗口并发额度均由核心管理。
  public func processDownloads(
    _ library: SourceLibrary, wifi: Bool, gameGrant: @escaping @Sendable ([String]) async -> GameLinks? = { _ in nil },
    observeQueue: (@Sendable () async -> AsyncStream<Void>)? = nil,
    changed: @escaping @Sendable (LibraryWorkID?) async -> Void
  ) async throws {
    typealias Limits = (sites: UInt32, works: UInt32, pages: UInt32)
    func readLimits() async throws -> Limits? {
      let settings = try await preferences(DownloadPreferences.self)
      guard settings.adultConfirmed == true, wifi || settings.downloadWifiOnly != true else { return nil }
      return (settings.limit(settings.downloadSiteConcurrency, default: 3),
              settings.limit(settings.downloadTaskConcurrency, default: 1),
              settings.limit(settings.downloadConcurrency, default: 3))
    }
    func jobs() async throws -> [QueuedDownload] {
      let media = try await run { store, _ in
        try store.downloadSummaries().compactMap { row -> QueuedDownload? in
          guard !row.deleting, row.status == 0 || row.status == 1 else { return nil }
          return .media(LibraryWorkID(source: row.source, work: row.workId))
        }
      }
      do {
        let games = try await gameDownloads().filter { $0.status == "queued" }
        return media + games.map { .game(source: $0.item.source, key: $0.key) }
      } catch {
        try Task.checkCancellation()
        if media.isEmpty { throw error }
        return media
      }
    }

    let changes = await observeQueue?()
    guard let initial = try await readLimits() else { return }
    var limits: Limits? = initial
    var admission = DownloadAdmission()
    admission.reconcile(try await jobs())
    try await withThrowingTaskGroup(of: DownloadEvent.self) { group in
      var listening = false
      var checkingSlots = false
      var closed = false
      defer { group.cancelAll() }
      while true {
        try Task.checkCancellation()
        if let limits {
          while let job = admission.take(sites: limits.sites, works: limits.works) {
            group.addTask {
              do {
                try Task.checkCancellation()
                switch job {
                case .media(let id):
                  let done = try await self.download(library, id: id, sites: limits.sites,
                                                     works: limits.works, pages: limits.pages)
                  return .finished(job, done)
                case .game(_, let key):
                  try await self.transferGame(library, key: key, grant: await gameGrant(key))
                  return .finished(job, true)
                }
              } catch where Task.isCancelled { throw CancellationError() }
              catch { return .finished(job, nil) }
            }
          }
        }
        let waiting = limits != nil && !admission.declined.isEmpty
        guard admission.busy || waiting else { break }
        if let changes, !listening, !closed {
          listening = true
          group.addTask {
            for await _ in changes { return .queueChanged }
            return .closed
          }
        }
        // Only a slot owned by another process needs a timer. Local completions
        // free their site immediately, even if another site has a long transfer.
        if waiting && !checkingSlots {
          checkingSlots = true
          group.addTask {
            try await Task.sleep(nanoseconds: 700_000_000)
            return .checkSlots
          }
        }
        guard let event = try await group.next() else { break }
        try Task.checkCancellation()
        switch event {
        case .finished(let job, let result):
          admission.finish(job, admitted: result)
          if result != false {
            switch job {
            case .media(let id): await changed(id)
            case .game: await changed(nil)
            }
            if limits != nil && !admission.declined.isEmpty {
              admission.reconcile(try await jobs())
            }
          }
        case .queueChanged:
          listening = false
          limits = try await readLimits()
          if limits != nil { admission.reconcile(try await jobs()) }
        case .checkSlots:
          checkingSlots = false
          if limits != nil && !admission.declined.isEmpty {
            admission.reconcile(try await jobs())
          }
        case .closed: closed = true
        }
      }
    }
    // A failure that could not be persisted must not spin in this generation.
    if !admission.failed.isEmpty, try await jobs().contains(where: admission.failed.contains) {
      throw SiteReadError.malformed
    }
  }
}

private enum DownloadEvent: Sendable {
  case queueChanged, checkSlots, closed
  case finished(QueuedDownload, Bool?)
}
