import ParkCore
import SwiftUI
import WebKit

private enum VerificationState: Error {
  case pending, commitFailed, expired

  var message: String {
    switch self {
    case .pending: return "站点验证暂未完成"
    case .commitFailed: return "未能保存验证结果。请再次确认，或重新加载验证页。"
    case .expired: return "验证请求已失效。请返回原页面重试。"
    }
  }
}
private enum VisitResult: Error { case dismissed, reviewed }
func siteMessage(_ error: Error) -> String {
  switch error {
  case VisitResult.dismissed: return "已取消"
  case VisitResult.reviewed: return "请核对原站操作结果"
  case SourceFailure.FirewallBlocked: return "站点拒绝了当前网络的访问，请更换网络或代理后重试"
  case SourceFailure.AddressRejected: return "解析地址被安全策略拒绝，请检查 DNS 或代理"
  case SourceFailure.Proxy: return "代理连接失败，请检查代理设置"
  case SourceFailure.AccessDenied: return "访问受限，请在原站检查权限"
  case SourceFailure.Timeout, SourceFailure.ReceiveTimeout: return "请求超时"
  case SourceFailure.Network, SourceFailure.Connection: return "网络连接失败"
  case SourceFailure.Dns: return "无法解析站点域名"
  case SourceFailure.Limit: return "响应大小超出限制"
  case SourceFailure.Configuration: return "请求参数无效"
  case SourceFailure.LoginRequired: return "这个站点需要登录后才能浏览"
  case SourceFailure.ConfirmationRequired: return "站点需要在浏览器中确认后访问"
  case SourceFailure.Cancelled, is CancellationError: return "请求已取消"
  case SourceFailure.Storage: return "无法读取文件，请重试"
  case SourceFailure.Parse, SiteReadError.malformed, is DecodingError: return "站点返回了无效结果"
  default: return "站点加载失败，请重试"
  }
}

@MainActor final class SitePrompt: ObservableObject {
  struct Visit: Identifiable {
    let id: UUID
    let read: ManualRead
    let expectsReplay: Bool
  }
  private struct Pending {
    let id: UUID
    let read: ManualRead
    let origin: String?
    let expectsReplay: Bool
    let startedAt: Date
    let response: CheckedContinuation<ManualRead, Error>
  }
  @Published var visit: Visit?
  private var active: Pending?
  private var queue: [Pending] = []
  private var obscured = false
  private var verifiedAtByOrigin: [String: Date] = [:]
  private var dismissedAtByOrigin: [String: Date] = [:]

  private func originKey(_ raw: String) -> String? {
    guard let url = URL(string: raw), let scheme = url.scheme?.lowercased(),
          let host = url.host?.lowercased() else { return nil }
    let standardPort = scheme == "https" ? 443 : (scheme == "http" ? 80 : nil)
    let suffix = url.port.flatMap { $0 == standardPort ? nil : ":\($0)" } ?? ""
    return "\(scheme)://\(host)\(suffix)"
  }

  func perform<T>(_ call: (ManualRead?) async throws -> T) async throws -> T {
    let startedAt = Date()
    do { return try await call(nil) } catch SiteReadError.confirmation(let read) {
      let id = UUID()
      let origin = originKey(read.url()).map { "\(read.confirmationPartition()):\($0)" }
      let choice: ManualRead = try await withTaskCancellationHandler {
        try Task.checkCancellation()
        return try await withCheckedThrowingContinuation { response in
          let item = Pending(id: id, read: read, origin: origin,
                             expectsReplay: read.canReadAgain(), startedAt: startedAt, response: response)
          enqueue(item)
        }
      } onCancel: {
        Task { @MainActor in self.cancel(id) }
      }
      try Task.checkCancellation()
      guard !obscured else { throw CancellationError() }
      return try await call(choice)
    }
  }

  func setObscured(_ hidden: Bool) {
    guard obscured != hidden else { return }
    obscured = hidden
    if hidden {
      // 仅取消已打开的确认。遮蔽窗口不是用户拒绝了同站其余请求。
      if let current = active { cancel(current.id) }
    } else {
      advance()
    }
  }

  private func enqueue(_ item: Pending) {
    if obscured || active != nil {
      queue.append(item)
      return
    }
    presentOrResolve(item)
  }

  private func presentOrResolve(_ item: Pending) {
    if let origin = item.origin {
      if let verifiedAt = verifiedAtByOrigin[origin], verifiedAt >= item.startedAt, item.read.canReadAgain() {
        item.response.resume(returning: item.read)
        advance()
        return
      }
      if let dismissedAt = dismissedAtByOrigin[origin], dismissedAt >= item.startedAt {
        item.response.resume(throwing: VisitResult.dismissed)
        advance()
        return
      }
    }
    active = item
    visit = Visit(id: item.id, read: item.read, expectsReplay: item.expectsReplay)
  }

  private func advance() {
    guard !obscured, active == nil, !queue.isEmpty else { return }
    let next = queue.removeFirst()
    presentOrResolve(next)
  }

  private func cancel(_ id: UUID) {
    if let idx = queue.firstIndex(where: { $0.id == id }) {
      let removed = queue.remove(at: idx)
      removed.response.resume(throwing: CancellationError())
      return
    }
    // A view going away only cancels its own work. Explicit dismissal is
    // the user's decision for other pending reads from the same origin.
    guard let current = active, current.id == id else { return }
    active = nil
    visit = nil
    current.response.resume(throwing: CancellationError())
    advance()
  }

  func finish(_ id: UUID, replay: Bool, reviewed: Bool = false) {
    guard let current = active, current.id == id else { return }
    active = nil
    visit = nil
    let now = Date()
    if let origin = current.origin {
      if replay && current.read.canReadAgain() {
        verifiedAtByOrigin[origin] = now
        dismissedAtByOrigin[origin] = nil
      } else if !reviewed {
        verifiedAtByOrigin[origin] = nil
        dismissedAtByOrigin[origin] = now
      }
    }
    if replay && current.read.canReadAgain() {
      current.response.resume(returning: current.read)
    } else {
      current.response.resume(throwing: reviewed ? VisitResult.reviewed : VisitResult.dismissed)
    }
    advance()
  }
}

extension View {
  @MainActor func siteConfirmation(_ prompt: SitePrompt, tr: @escaping (String) -> String)
    -> some View
  {
    modifier(SiteVisitSheet(prompt: prompt, tr: tr))
  }
}

@MainActor private struct SiteVisitSheet: ViewModifier {
  @ObservedObject var prompt: SitePrompt
  let tr: (String) -> String
  @Environment(\.privacyObscured) var obscured
  func body(content: Content) -> some View {
    let presented = obscured ? nil : prompt.visit
    return content.parkSheet(
      item: Binding(
        get: { presented },
        set: { value in
          if value == nil, let presented { prompt.finish(presented.id, replay: false) }
        })
    ) { visit in
      SiteVisit(
        visit: visit, tr: tr,
        isCurrent: { [weak prompt] in prompt?.visit?.id == visit.id },
        finish: { replay, reviewed in prompt.finish(visit.id, replay: replay, reviewed: reviewed) }
      )
      .id(visit.id)
      .opacity(obscured ? 0 : 1).accessibilityHidden(obscured)
    }
    .onAppear { prompt.setObscured(obscured) }
    .onChange(of: obscured) { prompt.setObscured($0) }
  }
}

/// Cookie 只在本次用户确认窗口与核心授权的原站之间同步。
@MainActor final class VerificationWindow: ObservableObject {
  private let read: ManualRead?
  private let playback: PlaybackConfirmation?
  private let isCurrent: @MainActor () -> Bool
  private var session: SiteDocumentSession?
  private weak var view: WKWebView?
  private(set) var generation = 0
  func navigationStarted() { generation += 1 }

  let expectsReplay: Bool

  init(_ read: ManualRead, expectsReplay: Bool, isCurrent: @escaping @MainActor () -> Bool) {
    self.read = read
    self.isCurrent = isCurrent
    self.expectsReplay = expectsReplay
    playback = nil
  }
  init(playback: PlaybackConfirmation, isCurrent: @escaping @MainActor () -> Bool) {
    self.isCurrent = isCurrent
    read = nil
    self.playback = playback
    expectsReplay = true
  }
  var address: String { read?.url() ?? playback?.url ?? "" }
  var canResume: Bool { isCurrent() && (read?.canReadAgain() ?? playback?.session.active() ?? false) }

  func prepare(_ view: WKWebView, url: URL) async throws -> URLRequest {
    guard isCurrent() else { throw CancellationError() }
    self.view = view
    session = nil
    // 无重读授权的原站提示只允许匿名查看，不导入分区或恢复原操作。
    if let read, !expectsReplay {
      guard url.absoluteString == read.url() else { throw SiteReadError.malformed }
      return URLRequest(url: url)
    }
    guard canResume else { throw CancellationError() }
    guard let grant = try read?.session(request: Request()) ?? playback?.session else { throw CancellationError() }
    guard grant.allows(address: url.absoluteString) else { throw SiteReadError.malformed }
    view.customUserAgent = grant.userAgent()
    for row in try grant.forWebview() {
      guard let url = URL(string: row.address) else { throw SiteReadError.malformed }
      for cookie in HTTPCookie.cookies(withResponseHeaderFields: ["Set-Cookie": row.header], for: url) {
        await view.configuration.websiteDataStore.httpCookieStore.setCookie(cookie)
      }
    }
    guard self.view === view, canResume, grant.active() else { throw CancellationError() }
    var request = URLRequest(url: url)
    for (name, value) in try grant.requestHeaders() {
      request.setValue(value, forHTTPHeaderField: name)
    }
    session = grant
    return request
  }

  func close(_ closing: WKWebView) {
    guard view === closing else { return }
    view = nil
    session = nil
  }

  func commit() async throws {
    try Task.checkCancellation()
    guard canResume else { throw VerificationState.expired }
    guard let view, !view.isLoading, let url = view.url, let session,
          session.allows(address: url.absoluteString), let host = url.host?.lowercased()
    else { throw SiteReadError.malformed }
    let jar = view.configuration.websiteDataStore.httpCookieStore
    let document = generation
    let script = session.verificationReadyScript()
    let deadline = ProcessInfo.processInfo.systemUptime + 4
    var stable = false
    var rows: [String] = []
    while true {
      if stable { try await Task.sleep(nanoseconds: 500_000_000) }
      try Task.checkCancellation()
      guard self.view === view, !view.isLoading, view.url == url, document == generation,
            session.active(), canResume else { throw CancellationError() }
      let ready: Bool = try await withCheckedThrowingContinuation { done in
        view.evaluateJavaScript(script, in: nil, in: .defaultClient) { result in
          done.resume(with: result.map { $0 as? Bool == true })
        }
      }
      guard ready else { throw VerificationState.pending }
      let cookies: [HTTPCookie] = await withCheckedContinuation { done in
        jar.getAllCookies { done.resume(returning: $0) }
      }
      rows = SiteWindowCookies.headers(cookies, host: host, url: url)
      let available = session.verificationCookiesReady(address: url.absoluteString, cookies: rows)
      guard ProcessInfo.processInfo.systemUptime < deadline else { throw VerificationState.pending }
      if available && stable { break }
      stable = available
      if !stable { try await Task.sleep(nanoseconds: 200_000_000) }
    }
    let userAgent: String? = try await withCheckedThrowingContinuation { done in
      view.evaluateJavaScript("navigator.userAgent", in: nil, in: .defaultClient) { result in
        done.resume(with: result.map { $0 as? String })
      }
    }
    guard let userAgent, self.view === view, !view.isLoading, view.url == url,
          document == generation, session.active(), canResume
    else { throw SiteReadError.malformed }
    try Task.checkCancellation()
    try session.finishVerification(address: url.absoluteString, cookies: rows, userAgent: userAgent)
  }
}

@MainActor struct SiteVisit: View {
  let tr: (String) -> String
  let finish: (Bool, Bool) -> Void
  @StateObject private var window: VerificationWindow
  @State private var commitTask: Task<Void, Never>?
  private var committing: Bool { commitTask != nil }
  @State private var issue: VerificationState?
  init(visit: SitePrompt.Visit, tr: @escaping (String) -> String, isCurrent: @escaping @MainActor () -> Bool,
       finish: @escaping (Bool, Bool) -> Void) {
    self.tr = tr
    self.finish = finish
    _window = StateObject(wrappedValue: VerificationWindow(visit.read, expectsReplay: visit.expectsReplay, isCurrent: isCurrent))
  }
  init(playback: PlaybackConfirmation, tr: @escaping (String) -> String, isCurrent: @escaping @MainActor () -> Bool,
       finish: @escaping (Bool) -> Void) {
    self.tr = tr
    self.finish = { resume, _ in finish(resume) }
    _window = StateObject(wrappedValue: VerificationWindow(playback: playback, isCurrent: isCurrent))
    _opened = State(initialValue: true)
  }
  @State private var reload = 0
  @State private var opened = false
  @State private var ready = false
  @State private var failed = false
  private var expired: Bool { window.expectsReplay && !window.canResume }

  private func retry() {
    guard !committing else { return }
    guard !expired else { issue = .expired; return }
    ready = false
    failed = false
    issue = nil
    reload += 1
  }

  private func confirm() {
    guard ready, !failed, !committing else { return }
    guard window.expectsReplay else { finish(false, true); return }
    guard !expired else { issue = .expired; return }
    issue = nil
    let document = window.generation
    commitTask = Task {
      defer { commitTask = nil }
      guard document == window.generation else { return }
      do {
        try await window.commit()
        if !Task.isCancelled { finish(true, true) }
      } catch {
        guard !Task.isCancelled, document == window.generation else { return }
        issue = expired ? .expired : (error as? VerificationState ?? .commitFailed)
      }
    }
  }

  private func cancel() {
    commitTask?.cancel()
    finish(false, false)
  }

  var body: some View {
    VStack(spacing: 12) {
      if let url = URL(string: window.address), let host = url.host {
        Text(host).font(.headline).textSelection(.enabled)
        if expired || issue == .expired {
          Text(tr(VerificationState.expired.message))
        } else if opened {
          IsolatedSitePage(policy: .verification(url), verification: window, ready: $ready, failed: $failed)
            .id(reload)
            .onChange(of: ready) { loaded in
              if !loaded { issue = nil }
            }
          if failed {
            Text(tr("站点加载失败，请重试"))
          } else if committing {
            ProgressView(tr("正在处理站点确认"))
          } else if !ready {
            ProgressView(tr("加载中…"))
          } else if let issue {
            Text(tr(issue.message))
          }
          ParkFlowLayout {
            if failed || issue == .commitFailed || issue == .pending {
              Button(tr("重新加载验证页"), action: retry).disabled(committing)
            }
            if !failed {
              Button(tr(window.expectsReplay ? "重新读取原内容" : "完成"), action: confirm)
                .parkProminentAction().disabled(!ready || committing)
            }
          }
        } else {
          Button(tr("打开原站")) { opened = true }
        }
      } else {
        Text(tr("验证请求已失效。请返回原页面重试。"))
      }
      Button(tr("取消"), action: cancel).keyboardShortcut(.cancelAction)
    }.padding()
    #if os(macOS)
    .frame(minWidth: 340, idealWidth: 520, minHeight: 320, idealHeight: 580)
    #endif
    .onDisappear { commitTask?.cancel() }
  }
}
