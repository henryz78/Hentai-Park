// Swift schedules work fairly across sites. The shared store still arbitrates
// media slots across processes and owns the durable state of each attempt.
enum QueuedDownload: Hashable, Sendable {
  case media(LibraryWorkID)
  case game(source: String, key: [String])

  var site: String {
    switch self {
    case .media(let id): return id.source
    case .game(let source, _): return source
    }
  }
}

struct DownloadAdmission {
  private var sites = [String]()
  private var queues = [String: [QueuedDownload]]()
  private var running = Set<QueuedDownload>()
  private var active = [String: Int]()
  private var lastSite: String?
  private(set) var declined = Set<QueuedDownload>()
  private(set) var failed = Set<QueuedDownload>()
  var busy: Bool { !running.isEmpty }

  mutating func reconcile(_ jobs: [QueuedDownload]) {
    sites.removeAll(keepingCapacity: true)
    queues.removeAll(keepingCapacity: true)
    declined.removeAll(keepingCapacity: true)
    var seen = running.union(failed)
    for job in jobs where seen.insert(job).inserted {
      if queues[job.site] == nil { sites.append(job.site) }
      queues[job.site, default: []].append(job)
    }
    for site in sites { queues[site]?.reverse() }
  }

  mutating func take(sites limit: UInt32, works: UInt32) -> QueuedDownload? {
    // Prefer an idle site, then rotate among equally loaded sites. Do not
    // block B1 behind A2 when A1 owns the last per-site slot.
    var choice: String?
    var minimum = Int(works)
    let start = lastSite.flatMap { sites.firstIndex(of: $0) }.map { $0 + 1 } ?? 0
    for offset in sites.indices {
      let site = sites[(start + offset) % sites.count]
      guard queues[site]?.isEmpty == false else { continue }
      let count = active[site] ?? 0
      guard count < minimum, count > 0 || active.count < Int(limit) else { continue }
      minimum = count
      choice = site
      if count == 0 { break }
    }
    guard let site = choice, let next = queues[site]?.popLast() else { return nil }
    lastSite = site
    active[site, default: 0] += 1
    running.insert(next)
    return next
  }

  mutating func finish(_ job: QueuedDownload, admitted: Bool?) {
    guard running.remove(job) != nil else { return }
    let site = job.site
    if active[site] == 1 { active.removeValue(forKey: site) }
    else { active[site]? -= 1 }
    switch admitted {
    case false: declined.insert(job)
    case nil: failed.insert(job)
    default: break
    }
  }
}
