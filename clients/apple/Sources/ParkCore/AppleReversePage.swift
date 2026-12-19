import Foundation
import WebKit

/// One isolated WebKit session per confirmed image. The installed source supplies data only.
@MainActor final class AppleReversePage: NSObject, WKNavigationDelegate {
    private struct Conditions: Decodable {
        let resultParams: [String: String]?
        let resultSelector, emptySelector, emptyText: String?
    }

    private let view: WKWebView
    private let home, upload: URL
    private let domains: [String]
    private let field, path, query, conditions: String
    private let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    private var completion: CheckedContinuation<(String, String), Error>?
    private var image: Data?
    private var pendingPost = false
    private var posted = false
    private var adjusted = false
    private var session: String?
    private var navigation: WKNavigation?
    private var generation = 0
    private var previous: (url: URL, state: String, since: DispatchTime)?

    static func read(query: ReverseQuery, domains: [String], image: Data,
                     proxy: SiteBrowserProxy) async throws -> (String, String) {
        try Task.checkCancellation()
        let page = try AppleReversePage(query, domains: domains, proxy: proxy)
        return try await withTaskCancellationHandler {
            try Task.checkCancellation()
            return try await withCheckedThrowingContinuation { continuation in
                page.completion = continuation
                page.image = image
                page.start()
            }
        } onCancel: {
            Task { @MainActor in page.finish(.failure(CancellationError())) }
        }
    }

    private init(_ descriptor: ReverseQuery, domains: [String], proxy: SiteBrowserProxy) throws {
        guard let home = descriptor.browserUrl().flatMap(URL.init(string:)),
              let upload = descriptor.browserUploadUrl().flatMap(URL.init(string:)),
              let field = descriptor.browserFileField(), !field.isEmpty,
              let path = descriptor.browserResultPath(), path.hasPrefix("/"),
              let query = descriptor.browserResultQuery(), !query.isEmpty,
              let raw = descriptor.browserConditionsJson(),
              let spec = try? JSONDecoder().decode(Conditions.self, from: Data(raw.utf8))
        else { throw SourceFailure.Configuration }
        let params = spec.resultParams ?? [:]
        guard params.count <= 8, params[query] == nil,
              params.allSatisfy({ (1...128).contains($0.key.count) && $0.value.count <= 256 }),
              (spec.emptyText == nil) == (spec.emptySelector == nil),
              [spec.resultSelector, spec.emptySelector].compactMap({ $0 }).allSatisfy({ (1...1024).contains($0.count) }),
              spec.emptyText.map({ (1...256).contains($0.count) }) ?? true,
              !domains.isEmpty, domains.allSatisfy({
                  $0.range(of: #"^(\*\.)?[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)+$"#, options: .regularExpression) != nil
              }) else { throw SourceFailure.Configuration }
        self.home = home
        self.upload = upload
        self.field = field
        self.path = path
        self.query = query
        self.conditions = raw
        self.domains = domains.map { $0.lowercased() }
        let config = WKWebViewConfiguration()
        config.websiteDataStore = .nonPersistent()
        config.preferences.javaScriptCanOpenWindowsAutomatically = false
        config.mediaTypesRequiringUserActionForPlayback = .all
        proxy.apply(to: config)
        view = WKWebView(frame: CGRect(x: 0, y: 0, width: 1280, height: 800), configuration: config)
        super.init()
        guard allowed(home), allowed(upload) else { throw SourceFailure.AccessDenied }
        view.navigationDelegate = self
    }

    private func allowed(_ url: URL?) -> Bool {
        guard let url, url.scheme == "https", (url.port ?? 443) == 443,
              url.user == nil, url.password == nil, let host = url.host?.lowercased() else { return false }
        return domains.contains { domain in
            if domain.hasPrefix("*.") {
                return host.split(separator: ".", maxSplits: 1).dropFirst().first == domain.dropFirst(2)
            }
            return host == domain || host.hasSuffix("." + domain)
        }
    }

    private func isChallengeResource(_ url: URL?) -> Bool {
        guard let url, url.scheme == "https", (url.port ?? 443) == 443,
              url.user == nil, url.password == nil,
              url.host?.lowercased() == "challenges.cloudflare.com"
        else { return false }
        return url.path.hasPrefix("/cdn-cgi/challenge-platform/")
    }

    private func start() {
        DispatchQueue.main.asyncAfter(deadline: .now() + 120) { [weak self] in
            self?.finish(.failure(SourceFailure.Timeout))
        }
        do {
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            guard let store = WKContentRuleListStore(url: directory) else { throw SourceFailure.Configuration }
            func rule(_ pattern: String, _ action: String) -> [String: [String: String]] {
                ["trigger": ["url-filter": pattern], "action": ["type": action]]
            }
            var rules = [rule(".*", "block")]
            for domain in domains {
                let wildcard = domain.hasPrefix("*.")
                let bare = wildcard ? String(domain.dropFirst(2)) : domain
                let prefix = wildcard ? "[a-z0-9-]+\\." : "([a-z0-9-]+\\.)*"
                let host = bare.replacingOccurrences(of: ".", with: "\\.")
                rules.append(rule("^https://" + prefix + host + "(:443)?/", "ignore-previous-rules"))
            }
            rules.append(rule("^https://challenges\\.cloudflare\\.com(:443)?/cdn-cgi/challenge-platform/", "ignore-previous-rules"))
            let json = String(decoding: try JSONSerialization.data(withJSONObject: rules), as: UTF8.self)
            store.compileContentRuleList(forIdentifier: "reverse", encodedContentRuleList: json) { [weak self] list, _ in
                guard let self, self.completion != nil else { return }
                guard let list else { self.finish(.failure(SourceFailure.Configuration)); return }
                self.view.configuration.userContentController.add(list)
                self.load(self.home)
            }
        } catch { finish(.failure(error)) }
    }

    private func load(_ url: URL) {
        view.load(URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 120))
    }

    private func finish(_ result: Result<(String, String), Error>) {
        guard let continuation = completion else { return }
        completion = nil
        image = nil
        view.navigationDelegate = nil
        view.stopLoading()
        view.configuration.userContentController.removeAllContentRuleLists()
        try? FileManager.default.removeItem(at: directory)
        continuation.resume(with: result)
    }

    func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction,
                 decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        guard completion != nil, !action.shouldPerformDownload else {
            decisionHandler(.cancel)
            return
        }
        if action.targetFrame?.isMainFrame != true {
            if action.request.url?.absoluteString == "about:blank" || isChallengeResource(action.request.url) {
                decisionHandler(.allow)
            } else {
                decisionHandler(.cancel)
            }
            return
        }
        guard allowed(action.request.url) else { decisionHandler(.cancel); return }
        if action.request.httpMethod == "POST" && pendingPost && action.request.url == upload {
            pendingPost = false
            posted = true
        } else if action.request.httpMethod != "GET" {
            decisionHandler(.cancel)
            finish(.failure(SourceFailure.AccessDenied))
            return
        }
        decisionHandler(.allow)
    }

    func webView(_ webView: WKWebView, decidePolicyFor response: WKNavigationResponse,
                 decisionHandler: @escaping (WKNavigationResponsePolicy) -> Void) {
        guard completion != nil, response.canShowMIMEType,
              allowed(response.response.url) || isChallengeResource(response.response.url),
              let http = response.response as? HTTPURLResponse else {
            decisionHandler(.cancel)
            if response.isForMainFrame { finish(.failure(SourceFailure.Unavailable)) }
            return
        }
        if !response.isForMainFrame {
            decisionHandler(.allow)
            return
        }
        guard (200..<300).contains(http.statusCode) || [403, 429, 503].contains(http.statusCode) else {
            decisionHandler(.cancel)
            finish(.failure(SourceFailure.Unavailable))
            return
        }
        decisionHandler(.allow)
    }

    func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
        self.navigation = navigation
        generation += 1
        previous = nil
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        guard navigation === self.navigation else { return }
        generation += 1
        poll(generation)
    }

    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        if navigation === self.navigation { finish(.failure(SourceFailure.Network)) }
    }

    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        if navigation === self.navigation { finish(.failure(SourceFailure.Connection)) }
    }

    func webViewWebContentProcessDidTerminate(_ webView: WKWebView) { finish(.failure(SourceFailure.Network)) }

    private func poll(_ version: Int) {
        guard completion != nil, generation == version, !pendingPost else { return }
        guard let url = view.url, allowed(url), posted || url.host == home.host else {
            finish(.failure(SourceFailure.AccessDenied))
            return
        }
        let args: [String: Any] = ["page": url.absoluteString, "posted": posted, "path": path,
                                  "query": query, "conditions": conditions]
        view.callAsyncJavaScript(Self.inspect, arguments: args, in: nil, in: .defaultClient) { [weak self] result in
            guard let self, self.completion != nil, self.generation == version else { return }
            guard let state = try? result.get() as? [String: String], let mark = state["mark"] else {
                self.finish(.failure(SourceFailure.Parse))
                return
            }
            if self.view.url == url && mark != "wait" {
                if self.posted {
                    guard let id = state["id"], !id.isEmpty, self.session == nil || self.session == id else {
                        self.finish(.failure(SourceFailure.Parse))
                        return
                    }
                    self.session = id
                    if let target = state["target"] {
                        guard !self.adjusted, target.utf8.count <= 4096, let next = URL(string: target),
                              self.allowed(next), next.host == url.host else {
                            self.finish(.failure(SourceFailure.Parse))
                            return
                        }
                        self.adjusted = true
                        self.load(next)
                        return
                    }
                }
                if let last = self.previous, last.url == url, last.state == mark {
                    if DispatchTime.now() >= last.since + (mark == "unmatched" ? 20.0 : 0.5) {
                        if self.posted { self.readDocument(url, version) } else { self.submit(url) }
                        return
                    }
                } else { self.previous = (url, mark, .now()) }
            } else { self.previous = nil }
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.35) { [weak self] in self?.poll(version) }
        }
    }

    private static let inspect = #"""
        if (location.href !== page || document.readyState !== 'complete' || !document.body ||
            document.querySelector('#challenge-form,#cf-challenge-running') ||
            /^(Just a moment|Attention Required)/i.test(document.title)) return {mark:'wait'};
        if (!posted) return {mark:'home'};
        const url = new URL(page), ids = url.searchParams.getAll(query);
        if (url.pathname !== path || !ids.length) return {mark:'wait'};
        if (ids.length !== 1 || !ids[0].trim()) throw Error('invalid session');
        const id = ids[0], spec = JSON.parse(conditions);
        let changed = false;
        for (const [key, value] of Object.entries(spec.resultParams || {})) {
          const values = url.searchParams.getAll(key);
          if (values.length === 1 && values[0] === value) continue;
          url.searchParams.set(key, value);
          changed = true;
        }
        if (changed) return {mark:'adjust', target:url.href, id};
        const links = spec.resultSelector ? document.querySelectorAll(spec.resultSelector) : [];
        if (links.length) return {mark:JSON.stringify([links.length,links[0].href,links[links.length-1].href]),id};
        const empty = spec.emptySelector && document.querySelector(spec.emptySelector)?.innerText?.includes(spec.emptyText);
        return {mark:empty || (!spec.resultSelector && !spec.emptySelector) ? 'ready' : 'unmatched', id};
        """#

    private func submit(_ url: URL) {
        guard let image, !posted, !pendingPost else { return }
        self.image = nil
        pendingPost = true
        let script = """
            if (location.href !== page || !document.body) return false;
            const form = document.createElement('form'), input = document.createElement('input');
            form.method = 'POST'; form.enctype = 'multipart/form-data'; form.action = target;
            input.type = 'file'; input.name = field;
            const files = new DataTransfer();
            files.items.add(new File([Uint8Array.from(atob(data), c => c.charCodeAt(0))], 'image.png', {type:'image/png'}));
            input.files = files.files; form.append(input); document.body.append(form);
            HTMLFormElement.prototype.submit.call(form);
            return true;
            """
        let args = ["page": url.absoluteString, "target": upload.absoluteString,
                    "field": field, "data": image.base64EncodedString()]
        view.callAsyncJavaScript(script, arguments: args, in: nil, in: .defaultClient) { [weak self] result in
            guard let self, self.pendingPost, self.completion != nil else { return }
            if (try? result.get() as? Bool) != true { self.finish(.failure(SourceFailure.Parse)) }
        }
    }

    private func readDocument(_ url: URL, _ version: Int) {
        let script = """
            if (location.href !== page || document.readyState !== 'complete') return null;
            const root = document.documentElement, encoder = new TextEncoder();
            const fits = s => s.length <= 4194304 && encoder.encode(s).length <= 4194304;
            const html = root.outerHTML;
            if (fits(html)) return html;
            const copy = root.cloneNode(true);
            copy.querySelectorAll('script,style,noscript,template').forEach(node => node.remove());
            const compact = copy.outerHTML;
            return fits(compact) ? compact : null;
            """
        view.callAsyncJavaScript(script, arguments: ["page": url.absoluteString], in: nil, in: .defaultClient) { [weak self] result in
            guard let self, self.completion != nil, self.generation == version else { return }
            guard self.view.url == url, url.absoluteString.utf8.count <= 4096,
                  let html = try? result.get() as? String, !html.isEmpty, html.utf8.count <= 4194304 else {
                self.finish(.failure(SourceFailure.Parse))
                return
            }
            self.finish(.success((url.absoluteString, html)))
        }
    }
}
