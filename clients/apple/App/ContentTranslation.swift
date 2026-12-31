import SwiftUI
import ParkCore

private struct AutomaticContentTranslation: EnvironmentKey { static let defaultValue = false }
extension EnvironmentValues {
    var autoTranslateContent: Bool {
        get { self[AutomaticContentTranslation.self] }
        set { self[AutomaticContentTranslation.self] = newValue }
    }
}

@MainActor final class TranslationPage: ObservableObject {
    @Published var override: Bool?
    @Published private(set) var revision = 0
    @Published private(set) var failed = false
    func retry() { failed = false; revision += 1 }
    func reportFailure() { failed = true }
    func toggle(automatic: Bool) {
        failed = false
        override = !(override ?? automatic)
    }
}

@MainActor struct TranslationControls: View {
    @ObservedObject var page: TranslationPage
    let tr: (String) -> String
    @Environment(\.autoTranslateContent) private var automatic
    var body: some View {
        Menu {
            Button(tr((page.override ?? automatic) ? "显示原文（仅当前页面）" : "翻译当前页面")) { page.toggle(automatic: automatic) }
            if page.failed { Button(tr("翻译失败，请重试")) { page.retry() } }
        } label: {
            Image(systemName: (page.override ?? automatic) ? "character.bubble.fill" : "character.bubble")
        }
        .buttonStyle(ParkCircleGlassButtonStyle())
        .accessibilityLabel(Text(tr("内容翻译")))
    }
}

@MainActor final class TagLabels: ObservableObject {
    @Published private(set) var key: TagPackKey?
    private var dictionary: SearchDictionary?
    func load(_ target: TagPackKey, session: ProgressSession) async {
        key = nil
        dictionary = nil
        do {
            let pack = try await session.tagDictionary(source: target.source, locale: target.locale)
            try Task.checkCancellation()
            dictionary = pack
            key = target
        } catch { /* Keep the original until the installed pack can be checked. */ }
    }
    func lookup(_ name: String, namespace: String) -> String? {
        dictionary?.translation(name: name, namespace: namespace)
    }
    func choice(_ name: String, key: String) -> String? {
        guard ["tag", "tags", "genre", "category", "categories"].contains(key) else { return nil }
        return lookup(name, namespace: key)
    }
}

@MainActor private struct LoadTagLabels: ViewModifier {
    let labels: TagLabels
    let session: ProgressSession
    let target: TagPackKey
    @State private var revision = 0
    func body(content: Content) -> some View {
        content.task(id: "\(target.source)/\(target.locale)/\(revision)") {
            await labels.load(target, session: session)
        }.onReceive(NotificationCenter.default.publisher(for: .tagPackChanged)) { notification in
            if notification.object as? TagPackKey == target { revision += 1 }
        }
    }
}

extension View {
    @MainActor func loadTagLabels(_ labels: TagLabels, session: ProgressSession, source: String, locale: String) -> some View {
        modifier(LoadTagLabels(labels: labels, session: session, target: TagPackKey(source: source, locale: locale)))
    }
}

@MainActor struct LibraryTitle: View {
    let work: LibraryWork
    let session: ProgressSession
    let locale: String
    var bookTitle = false
    @StateObject private var page = TranslationPage()
    var body: some View {
        if !["local", "tavern-session"].contains(work.source), work.media != "bundle",
           let library = InstalledSources.library {
            RemoteText(original: work.title, dictionary: nil, session: session, library: library,
                       locale: locale, page: page, bookTitle: bookTitle)
        } else { Text(bookTitle ? bookTitleLines(work.title) : work.title) }
    }
}

enum TitleVisibility {
    static func needsFullTitle(original: String, displayed: String, width: CGFloat, available: CGFloat) -> Bool {
        guard width.isFinite, available.isFinite, available > 0, width > 0 else { return false }
        return original != displayed || displayed.contains(where: { $0.isNewline }) || width > available + 0.5
    }
}

@MainActor struct RemoteText: View {
    let original: String
    let dictionary: String?
    let session: ProgressSession
    let library: SourceLibrary
    let locale: String
    @ObservedObject var page: TranslationPage
    var bookTitle = false
    var fullTitleNeeded: Binding<Bool>? = nil
    @Environment(\.autoTranslateContent) private var automatic
    @Environment(\.privacyObscured) private var obscured
    @State private var result: String?
    @State private var received: TranslationKey?
    private struct TranslationKey: Hashable {
        let source, locale: String
    }
    private struct TranslationRequest: Hashable {
        let key: TranslationKey
        let active: Bool
        let revision: Int
    }
    private var request: TranslationRequest {
        TranslationRequest(key: TranslationKey(source: original, locale: locale),
                           active: (page.override ?? automatic) && !obscured && dictionary == nil, revision: page.revision)
    }
    var body: some View {
        let showing = page.override == false ? original : dictionary ?? (request.active && received == request.key ? result : nil) ?? original
        let displayed = bookTitle ? bookTitleLines(showing) : showing
        Text(verbatim: displayed).background {
            if let fullTitleNeeded {
                GeometryReader { available in
                    Text(verbatim: displayed).lineLimit(nil).fixedSize().hidden().accessibilityHidden(true)
                        .background(GeometryReader { ideal in
                            let needed = TitleVisibility.needsFullTitle(original: original, displayed: displayed,
                                width: ideal.size.width, available: available.size.width)
                            Color.clear.onAppear { fullTitleNeeded.wrappedValue = needed }
                                .onChange(of: needed) { fullTitleNeeded.wrappedValue = $0 }
                        })
                }
            }
        }.task(id: request) {
            let target = request
            guard target.active, received != target.key else { return }
            do {
                let translated = try await session.translateVisibleText(target.key.source, locale: target.key.locale, library: library)
                try Task.checkCancellation()
                result = translated; received = target.key
            } catch { if !Task.isCancelled { page.reportFailure() } }
        }
    }
}
