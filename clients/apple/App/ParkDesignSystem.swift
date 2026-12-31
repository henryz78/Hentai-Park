import ImageIO
import ParkCore
import SwiftUI
#if os(iOS)
import UIKit
#else
import AppKit
#endif

// MARK: - Color & Tokens

extension Color {
    init(parkRGB value: UInt32) {
        self.init(
            .sRGB,
            red: Double((value >> 16) & 255) / 255,
            green: Double((value >> 8) & 255) / 255,
            blue: Double(value & 255) / 255
        )
    }

    static func parkRGBValue(_ raw: String?) -> UInt32? {
        guard let raw else { return nil }
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        let hex = trimmed.hasPrefix("#") ? String(trimmed.dropFirst()) : trimmed
        guard hex.count == 6 || hex.count == 8, let value = UInt32(hex, radix: 16) else { return nil }
        return value & 0xFFFFFF
    }
}

enum ParkGap {
    static let xs: CGFloat = 4
    static let s: CGFloat = 8
    static let m: CGFloat = 12
    static let l: CGFloat = 16
    static let xl: CGFloat = 24
    static let xxl: CGFloat = 32
    static let page: CGFloat = 16
}

enum ParkRadii {
    static let tiny: CGFloat = 6
    static let small: CGFloat = 10
    static let medium: CGFloat = 16
    static let large: CGFloat = 24
}

enum ParkPalette {
    static func surface(_ scheme: ColorScheme) -> Color {
        #if os(iOS)
        return Color(uiColor: .systemGroupedBackground)
        #else
        return Color(nsColor: .windowBackgroundColor)
        #endif
    }

    static func surfaceLow(_ scheme: ColorScheme) -> Color {
        #if os(iOS)
        return Color(uiColor: .secondarySystemGroupedBackground)
        #else
        return Color(nsColor: .underPageBackgroundColor)
        #endif
    }

    static func surfaceContainer(_ scheme: ColorScheme) -> Color {
        #if os(iOS)
        return Color(uiColor: .tertiarySystemGroupedBackground)
        #else
        return Color(nsColor: .controlBackgroundColor)
        #endif
    }

    static func card(_ scheme: ColorScheme) -> Color {
        #if os(iOS)
        return Color(uiColor: .secondarySystemGroupedBackground)
        #else
        return Color(nsColor: .controlBackgroundColor)
        #endif
    }

    static func surfaceHigh(_ scheme: ColorScheme) -> Color {
        #if os(iOS)
        return Color(uiColor: .tertiarySystemFill)
        #else
        return Color.primary.opacity(scheme == .dark ? 0.12 : 0.06)
        #endif
    }

    static func surfaceHighest(_ scheme: ColorScheme) -> Color {
        #if os(iOS)
        return Color(uiColor: .secondarySystemFill)
        #else
        return Color.primary.opacity(scheme == .dark ? 0.18 : 0.10)
        #endif
    }

    static func onSurface(_ scheme: ColorScheme) -> Color {
        Color.primary
    }

    static func onSurfaceVariant(_ scheme: ColorScheme) -> Color {
        Color.secondary
    }

    static func outlineVariant(_ scheme: ColorScheme) -> Color {
        #if os(iOS)
        return Color(uiColor: .separator)
        #else
        return Color(nsColor: .separatorColor)
        #endif
    }

    static func defaultAccent(_ scheme: ColorScheme) -> Color {
        Color.accentColor
    }

    static func onAccent(_ scheme: ColorScheme) -> Color {
        .white
    }

    // Compare black and white against the actual sRGB fill, including generated site colors.
    static func contrastingForeground(for rgb: UInt32) -> Color {
        func linear(_ component: UInt32) -> Double {
            let c = Double(component & 255) / 255
            return c <= 0.04045 ? c / 12.92 : pow((c + 0.055) / 1.055, 2.4)
        }
        let luminance = 0.2126 * linear(rgb >> 16) + 0.7152 * linear(rgb >> 8) + 0.0722 * linear(rgb)
        return (luminance + 0.05) / 0.05 >= 1.05 / (luminance + 0.05) ? .black : .white
    }

    static let scrim = Color.black.opacity(0.64)
    static let controlScrim = Color.black.opacity(0.45)
}

// MARK: - Haptics

@MainActor enum ParkHaptics {
    static func selection() {
        #if os(iOS)
        let generator = UISelectionFeedbackGenerator()
        generator.selectionChanged()
        #endif
    }

    static func light() {
        #if os(iOS)
        let generator = UIImpactFeedbackGenerator(style: .light)
        generator.impactOccurred()
        #endif
    }

    static func medium() {
        #if os(iOS)
        let generator = UIImpactFeedbackGenerator(style: .medium)
        generator.impactOccurred()
        #endif
    }
}

// MARK: - Page loading

struct ParkPageLoading: View {
    var body: some View {
        ProgressView()
            .progressViewStyle(.circular)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}

extension View {
    // A List row or scroll child has no viewport height to center against.
    func parkPageLoading(_ loading: Bool) -> some View {
        overlay {
            if loading { ParkPageLoading().allowsHitTesting(false) }
        }
    }
}

// MARK: - Toast System

@MainActor final class ParkToastCenter: ObservableObject {
    // Expired banners must not retain a view or callback. Keep only the storage undo token.
    enum ChangeKey: Hashable {
        case favorite(LibraryWorkID)
        case block(String, author: Bool)
    }

    enum Kind: Equatable {
        case addFavorite, removeFavorite, blockWork, blockAuthor

        var isBlock: Bool { self == .blockWork || self == .blockAuthor }

        func caption(single: Bool) -> String {
            switch self {
            case .addFavorite: return single ? "已收藏" : "已收藏 {count} 项"
            case .removeFavorite: return single ? "已取消收藏" : "已取消收藏 {count} 项"
            case .blockWork: return single ? "已屏蔽作品" : "已屏蔽 {count} 部作品"
            case .blockAuthor: return single ? "已屏蔽作者" : "已屏蔽 {count} 位作者"
            }
        }
    }

    enum Token {
        case favorite(FavoriteUndo)
        case block(LibraryBlockUndo)
    }

    struct RecentChange: Identifiable {
        let id = UUID()
        let work: LibraryWorkID
        let title: String
        let token: Token
        let key: ChangeKey
        let kind: Kind

        init(work: LibraryWorkID, title: String, token: Token) {
            self.work = work
            self.title = title
            self.token = token
            switch token {
            case .favorite(let change):
                key = .favorite(work)
                kind = change.favorite ? .addFavorite : .removeFavorite
            case .block(let change):
                let author = change.isAuthor()
                key = .block(change.ruleId(), author: author)
                kind = author ? .blockAuthor : .blockWork
            }
        }

        var command: String {
            switch token {
            case .favorite(let undo):
                return undo.favorite ? "撤销收藏「{title}」" : "将「{title}」恢复到收藏"
            case .block(let undo):
                if kind == .blockAuthor {
                    return undo.hadRule() ? "恢复作者「{title}」之前的屏蔽规则" : "撤销屏蔽作者「{title}」"
                }
                return undo.hadRule() ? "恢复作品「{title}」之前的屏蔽规则" : "撤销屏蔽作品「{title}」"
            }
        }

        @MainActor func restore(in session: ProgressSession) async throws -> Bool {
            switch token {
            case .favorite(let undo): return try await session.undoFavoriteChange(undo)
            case .block(let undo): return try await session.undoLibraryBlock(undo)
            }
        }
    }

    struct Step {
        let key: ChangeKey
        let restore: @MainActor () async throws -> Bool
    }

    struct ToastItem: Identifiable {
        let id = UUID()
        var message: String
        var actionTitle: String?
        var feedback: String?
        var kind: Kind?
        var changes: [Step] = []
        var updated = ProcessInfo.processInfo.systemUptime
        var translate: ((String) -> String)?

        mutating func updateCaption() {
            guard let kind, let translate else { return }
            let count = String(changes.count)
            message = translate(kind.caption(single: changes.count == 1))
                .replacingOccurrences(of: "{count}", with: count)
            actionTitle = translate(changes.count == 1 ? "撤销" : "撤销这 {count} 项")
                .replacingOccurrences(of: "{count}", with: count)
        }
    }

    @Published private(set) var current: ToastItem?
    @Published private(set) var recent: [RecentChange] = []
    var recentTitle: String {
        recent.contains { $0.kind.isBlock } ? "近期收藏与屏蔽操作" : "最近的收藏操作"
    }
    private var keepRecent = false
    private(set) var epoch = UUID()
    private var dismissTask: Task<Void, Never>?
    private var queued: [ToastItem] = []
    private var paused = false
    private var pending: [ChangeKey: UUID] = [:]

    private func reportUndo(_ message: String, success: Bool) {
        // Never queue a success behind another actionable banner. A failure
        // belongs next to the visible action, without replacing its focus.
        if current?.actionTitle != nil {
            if !success { current?.feedback = message }
        } else if !success || current == nil {
            show(message)
        }
    }

    func show(_ message: String) {
        let item = ToastItem(message: message)
        if current?.actionTitle != nil { queued.append(item) }
        else { present(item) }
    }

    private func removing(_ key: ChangeKey) -> [ToastItem] {
        var items = current.map { [$0] } ?? []
        items.append(contentsOf: queued)
        for i in items.indices where items[i].kind != nil {
            items[i].changes.removeAll { $0.key == key }
            items[i].updateCaption()
        }
        items.removeAll { $0.kind != nil && $0.changes.isEmpty }
        return items
    }

    func forgetRule(id: String, author: Bool) {
        let key = ChangeKey.block(id, author: author)
        recent.removeAll { $0.key == key }
        let items = removing(key)
        queued = Array(items.dropFirst())
        present(items.first)
    }

    func offerBlock(_ undo: LibraryBlockUndo?, work: LibraryWorkID, title: String,
                    session: ProgressSession, tr: @escaping (String) -> String) {
        guard let undo else { show(tr("内容已屏蔽")); return }
        let change = RecentChange(work: work, title: title, token: .block(undo))
        offer(change, tr: tr) { try await change.restore(in: session) }
    }

    func offer(_ change: RecentChange, tr: @escaping (String) -> String,
               restore: @escaping @MainActor () async throws -> Bool) {
        pending[change.key] = nil
        recent.removeAll { $0.key == change.key }
        if keepRecent {
            recent.insert(change, at: 0)
            let matches = recent.indices.filter { recent[$0].kind.isBlock == change.kind.isBlock }
            if matches.count > 8, let index = matches.last { recent.remove(at: index) }
        }
        var items = removing(change.key)
        let now = ProcessInfo.processInfo.systemUptime
        let step = Step(key: change.key, restore: restore)
        if let last = items.indices.last, items[last].kind == change.kind,
           !(paused && items[last].id == current?.id),
           now - items[last].updated <= 3.5, items[last].changes.count < 8 {
            items[last].changes.append(step)
            items[last].updated = now
            items[last].updateCaption()
        } else {
            if items.count == 1 && items[0].actionTitle == nil { items.removeAll() }
            var item = ToastItem(message: "", kind: change.kind, changes: [step], translate: tr)
            item.updateCaption()
            items.append(item)
        }
        queued = Array(items.dropFirst())
        present(items[0])
    }

    func undoRecent(_ id: UUID, session: ProgressSession, tr: @escaping (String) -> String) {
        guard let index = recent.firstIndex(where: { $0.id == id }) else { return }
        let change = recent.remove(at: index)
        let items = removing(change.key)
        queued = Array(items.dropFirst())
        present(items.first)
        let stamp = epoch
        pending[change.key] = id
        Task {
            guard stamp == epoch, pending[change.key] == id else { return }
            do {
                let restored = try await change.restore(in: session)
                guard stamp == epoch, pending[change.key] == id else { return }
                pending[change.key] = nil
                if restored { ParkHaptics.selection() }
                reportUndo(tr(restored ? "已恢复" : "内容已更改，无法撤销"), success: restored)
            } catch {
                guard stamp == epoch, pending[change.key] == id else { return }
                pending[change.key] = nil
                retry(change, at: index)
                reportUndo(tr("保存失败，请重试"), success: false)
            }
        }
    }

    private func retry(_ change: RecentChange, at index: Int) {
        guard keepRecent, recent.filter({ $0.kind.isBlock == change.kind.isBlock }).count < 8,
              !recent.contains(where: { $0.key == change.key }) else { return }
        recent.insert(change, at: min(index, recent.count))
    }

    func reset(keepRecent: Bool = false) {
        self.keepRecent = keepRecent
        recent.removeAll()
        pending.removeAll()
        epoch = UUID()
        dismissTask?.cancel()
        dismissTask = nil
        queued.removeAll()
        current = nil
        paused = false
    }

    func pause(_ value: Bool, id: UUID) {
        guard current?.id == id, paused != value else { return }
        paused = value
        schedule()
    }

    private func present(_ item: ToastItem?) {
        if current?.id != item?.id { paused = false }
        current = item
        schedule()
    }

    private func schedule() {
        dismissTask?.cancel()
        guard !paused, let item = current else { return }
        let duration: UInt64 = item.actionTitle == nil ? 2_800_000_000 : 8_000_000_000
        dismissTask = Task { [weak self] in
            do { try await Task.sleep(nanoseconds: duration) } catch { return }
            guard let self, self.current?.id == item.id, !self.paused else { return }
            self.advance()
        }
    }

    private func advance() {
        let next = queued.isEmpty ? nil : queued.removeFirst()
        present(next)
    }

    func undo(_ id: UUID) {
        guard let item = current, item.id == id, let tr = item.translate else { return }
        let stamp = epoch
        let batch = Set(item.changes.map(\.key))
        let saved = recent.enumerated().filter { batch.contains($0.element.key) }
        recent.removeAll { batch.contains($0.key) }
        for key in batch { pending[key] = id }
        advance()
        Task {
            var restored = 0
            var conflicts = 0
            var failed = Set<ChangeKey>()
            for step in item.changes {
                guard stamp == epoch else { return }
                guard pending[step.key] == id else { continue }
                do {
                    let applied = try await step.restore()
                    guard stamp == epoch, pending[step.key] == id else { continue }
                    if applied { restored += 1 } else { conflicts += 1 }
                } catch {
                    guard stamp == epoch, pending[step.key] == id else { continue }
                    failed.insert(step.key)
                }
            }
            guard stamp == epoch else { return }
            for (index, change) in saved where failed.contains(change.key) && pending[change.key] == id {
                retry(change, at: index)
            }
            for key in batch where pending[key] == id { pending[key] = nil }
            if !failed.isEmpty || conflicts > 0 {
                let message = tr(item.kind?.isBlock == true ? "有 {count} 项未能撤销，请核对屏蔽规则。" : "有 {count} 项未能撤销，请核对收藏。")
                    .replacingOccurrences(of: "{count}", with: String(failed.count + conflicts))
                reportUndo(message, success: false)
            } else if restored > 0 {
                ParkHaptics.selection()
                reportUndo(tr("已恢复"), success: true)
            }
        }
    }
}

private struct WindowToastKey: EnvironmentKey {
    static let defaultValue: ParkToastCenter? = nil
}

extension EnvironmentValues {
    var windowToasts: ParkToastCenter? {
        get { self[WindowToastKey.self] }
        set { self[WindowToastKey.self] = newValue }
    }
}

@MainActor struct ParkToastHost: ViewModifier {
    @StateObject private var center = ParkToastCenter()
    @Environment(\.colorScheme) private var scheme
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    let incognito: Bool

    func body(content: Content) -> some View {
        content.environment(\.windowToasts, center).overlay(alignment: .bottom) {
            if let item = center.current {
                ParkToastBanner(item: item, scheme: scheme, center: center)
                    .id(item.id)
                    .padding(.horizontal, ParkGap.page)
                    .padding(.bottom, ParkGap.l)
                    .transition(reduceMotion ? .opacity : .move(edge: .bottom).combined(with: .opacity))
            }
        }
        .animation(reduceMotion ? nil : .easeOut(duration: 0.2), value: center.current?.id)
        .onReceive(NotificationCenter.default.publisher(for: .parkBlockRulesChanged)) { event in
            if let id = event.object as? String, let author = event.userInfo?["author"] as? Bool {
                center.forgetRule(id: id, author: author)
            }
        }
        .onAppear { center.reset(keepRecent: !incognito) }
        .onChange(of: incognito) { value in center.reset(keepRecent: !value) }
        .onDisappear { center.reset() }
    }
}

@MainActor private struct ParkToastBanner: View {
    let item: ParkToastCenter.ToastItem
    let scheme: ColorScheme
    let center: ParkToastCenter
    @FocusState private var focused: Bool
    @AccessibilityFocusState private var reading: Bool
    @State private var hovered = false

    private var message: some View {
        VStack(alignment: .leading, spacing: ParkGap.s) {
            Text(item.message)
            if let feedback = item.feedback {
                Text(feedback).font(.footnote)
            }
        }
        .font(.subheadline)
        .foregroundColor(ParkPalette.onSurface(scheme))
        .fixedSize(horizontal: false, vertical: true)
    }

    var body: some View {
        Group {
            if let title = item.actionTitle {
                let button = Button {
                    center.undo(item.id)
                } label: {
                    Text(title)
                        .font(.subheadline.weight(.semibold))
                        .foregroundColor(ParkPalette.defaultAccent(scheme))
                        .fixedSize(horizontal: false, vertical: true)
                        .frame(minWidth: 44, minHeight: 44)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(Text(title + " · " + item.message))
                .focused($focused)
                .accessibilityFocused($reading)
                if #available(iOS 16.0, macOS 13.0, *) {
                    ViewThatFits(in: .horizontal) {
                        HStack(spacing: ParkGap.l) { message; button }
                            .fixedSize(horizontal: true, vertical: false)
                        VStack(alignment: .trailing, spacing: ParkGap.s) { message; button }
                    }
                } else {
                    VStack(alignment: .trailing, spacing: ParkGap.s) { message; button }
                }
            } else {
                message
            }
        }
        .padding(.horizontal, ParkGap.l)
        .padding(.vertical, 11)
        .background(
            RoundedRectangle(cornerRadius: ParkRadii.medium, style: .continuous)
                .fill(scheme == .dark ? ParkPalette.surfaceHigh(.dark) : Color.white)
                .shadow(color: Color.black.opacity(scheme == .dark ? 0.45 : 0.14), radius: 12, x: 0, y: 4)
        )
        .overlay(
            RoundedRectangle(cornerRadius: ParkRadii.medium, style: .continuous)
                .stroke(ParkPalette.outlineVariant(scheme), lineWidth: 0.5)
        )
        .frame(maxWidth: 460)
        .onHover { hovered = $0 }
        .onChange(of: hovered || focused || reading) { center.pause($0, id: item.id) }
    }
}

// MARK: - Aspect Ratio, Formatting & Layout Helpers

enum ParkAspect {
    static let portrait: CGFloat = 0.7
    static let landscape: CGFloat = 16.0 / 9.0
    static let verticalVideo: CGFloat = 9.0 / 16.0

    static func clamped(_ value: Double) -> CGFloat {
        CGFloat(min(1.9, max(0.5, value)))
    }

    static func defaultAspect(mediaType: String?, category: String?) -> CGFloat {
        if mediaType == "novel" || category == "novel" { return portrait }
        if mediaType == "voice" || mediaType == "game" { return 1 }
        if category == "shortvideo" || category == "aiDrama" { return verticalVideo }
        if mediaType == "video" || mediaType == "article"
            || ["live", "feed", "jav", "adult", "anime", "recording"].contains(category ?? "") {
            return landscape
        }
        return portrait
    }

    static func batchAspect(for works: [SiteWork], mediaType: String?, category: String?) -> CGFloat {
        if mediaType == "novel" || category == "novel" { return portrait }
        let samples = works.compactMap(\.coverAspect).filter { $0.isFinite && $0 > 0 }.map { min(1.9, max(0.5, $0)) }.sorted()
        guard !samples.isEmpty else { return defaultAspect(mediaType: mediaType, category: category) }
        return CGFloat(samples[samples.count / 2])
    }

    static func itemAspect(for work: SiteWork, mediaType: String?, category: String?) -> CGFloat {
        if mediaType == "novel" || work.mediaKind == "novel" || category == "novel" { return portrait }
        if let raw = work.coverAspect, raw.isFinite, raw > 0 { return clamped(raw) }
        return defaultAspect(mediaType: work.mediaKind ?? mediaType, category: category)
    }

    static func placeholderSymbol(mediaType: String?, category: String?) -> String {
        if mediaType == "voice" || category == "asmr" { return "headphones" }
        if mediaType == "video" || ["anime", "jav", "adult", "shortvideo", "aiDrama", "recording", "live"].contains(category ?? "") {
            return "film"
        }
        if mediaType == "game" || category == "game" || category == "onlineGame" { return "gamecontroller" }
        if mediaType == "article" || mediaType == "post" || category == "feed" { return "doc.text" }
        if mediaType == "tavern" || category == "tavern" { return "person.text.rectangle" }
        return "book"
    }

    static func gridColumns(for width: CGFloat, aspect: CGFloat, accessibility: Bool, fixed: Int = 0) -> [GridItem] {
        let count: Int
        if fixed > 0 {
            count = max(1, accessibility ? fixed - 1 : fixed)
        } else if aspect >= 1.15 {
            let target: CGFloat = accessibility ? 240 : (width >= 900 ? 220 : 172)
            let computed = Int((max(width, 320) - ParkGap.page * 2 + ParkGap.m) / (target + ParkGap.m))
            count = max(accessibility ? 1 : 2, min(5, computed))
        } else {
            if width < 520 {
                count = accessibility ? 2 : 3
            } else {
                let target: CGFloat = accessibility ? 186 : 144
                let computed = Int((width - ParkGap.page * 2 + ParkGap.m) / (target + ParkGap.m))
                count = max(3, min(7, computed))
            }
        }
        // A split pane can be narrower than the user's preferred column count.
        let minimum: CGFloat = accessibility ? 136 : 84
        let usable = max(0, width - ParkGap.page * 2)
        let capacity = max(1, Int((usable + ParkGap.m) / (minimum + ParkGap.m)))
        return Array(repeating: GridItem(.flexible(minimum: 0), spacing: ParkGap.m, alignment: .top),
                     count: min(count, capacity))
    }

    static func shelfCardWidth(viewportWidth: CGFloat, aspect: CGFloat, accessibility: Bool) -> CGFloat {
        let isLandscape = aspect >= 1.15
        let visibleCount: CGFloat
        if viewportWidth >= 1040 {
            visibleCount = isLandscape ? 4.2 : 6.2
        } else if viewportWidth >= 680 {
            visibleCount = isLandscape ? 3.15 : 4.4
        } else {
            visibleCount = accessibility ? (isLandscape ? 1.55 : 2.15) : (isLandscape ? 2.15 : 3.1)
        }
        let usable = max(260, viewportWidth - ParkGap.page * 2)
        let raw = (usable - (visibleCount - 1) * ParkGap.m) / visibleCount
        return max(96, min(isLandscape ? 280 : 190, raw.rounded(.down)))
    }

    static func formatDuration(_ raw: String?) -> String? {
        guard let trimmed = raw?.trimmingCharacters(in: .whitespacesAndNewlines), !trimmed.isEmpty else { return nil }
        if trimmed.allSatisfy({ $0.isASCII && $0.isNumber }), let seconds = Int64(trimmed), seconds > 0 {
            return formatSeconds(seconds)
        }
        return trimmed
    }

    static func formatSeconds(_ seconds: Int64) -> String {
        let total = max(0, seconds)
        let hours = total / 3600
        let mins = (total % 3600) / 60
        let secs = total % 60
        if hours > 0 { return String(format: "%lld:%02lld:%02lld", hours, mins, secs) }
        return String(format: "%lld:%02lld", mins, secs)
    }

    static func formatCount(_ count: Int) -> String {
        if count >= 1_000_000 {
            return String(format: "%.1fM", Double(count) / 1_000_000)
        }
        if count >= 10_000 {
            return String(format: "%.1fK", Double(count) / 1_000)
        }
        if count >= 1_000 {
            return String(format: "%.1fK", Double(count) / 1_000)
        }
        return String(count)
    }

    static func formatBytes(_ bytes: UInt64) -> String {
        ByteCountFormatter.string(fromByteCount: Int64(min(bytes, UInt64(Int64.max))), countStyle: .file)
    }
}

// MARK: - In-Memory Cover Cache

private struct CoverRequest: Hashable {
    let source: String
    let address: String
    let size: Int
    let allowRemote: Bool

    func key(_ pixels: Int) -> String { "\(pixels)|\(source)|\(address)" }
}

@MainActor private final class ParkCoverCache {
    static let shared = ParkCoverCache()
    private final class Box {
        let image: CGImage
        init(_ image: CGImage) { self.image = image }
    }
    private struct Flight {
        let task: Task<CGImage, Error>
        var readers = Set<UUID>()
    }
    private var flights = [String: Flight]()
    private let cache: NSCache<NSString, Box> = {
        let store = NSCache<NSString, Box>()
        store.countLimit = 180
        store.totalCostLimit = 64 * 1024 * 1024
        return store
    }()

    func image(_ request: CoverRequest, load: @escaping @MainActor () async throws -> CGImage) async throws -> CGImage? {
        try Task.checkCancellation()
        let key = request.key(request.size)
        if let image = cache.object(forKey: key as NSString)?.image { return image }
        for size in [240, 320, 360, 440] where size > request.size {
            if let image = cache.object(forKey: request.key(size) as NSString)?.image { return image }
        }
        // A library row in data saving mode may use decoded covers but must not
        // initiate a request, including after switching back from another tab.
        guard request.allowRemote else { return nil }
        let token = UUID()
        let task: Task<CGImage, Error>
        if let inFlight = flights[key] {
            task = inFlight.task
        } else {
            task = Task { try await load() }
            flights[key] = Flight(task: task)
        }
        flights[key]?.readers.insert(token)
        defer { release(key, token) }
        let image = try await withTaskCancellationHandler {
            try await task.value
        } onCancel: {
            Task { @MainActor in self.release(key, token) }
        }
        try Task.checkCancellation()
        if cache.object(forKey: key as NSString) == nil {
            cache.setObject(Box(image), forKey: key as NSString, cost: image.bytesPerRow * image.height)
        }
        return image
    }

    private func release(_ key: String, _ token: UUID) {
        guard flights[key]?.readers.remove(token) != nil, flights[key]?.readers.isEmpty == true else { return }
        flights.removeValue(forKey: key)?.task.cancel()
    }
}

// MARK: - Unified Cover Component & Skeletons

@MainActor struct ParkCoverImage: View {
    let session: ProgressSession
    let source: String
    let address: String
    var aspect: CGFloat = ParkAspect.portrait
    var placeholder: String = "book"
    var coverBlurred: Bool = false
    var duration: String? = nil
    var badge: String? = nil
    var badgeColor: String? = nil
    var rank: Int? = nil
    var isFavorite: Bool = false
    var progress: Double? = nil
    var liveMode: Bool = false

    static func paper(_ source: String, _ id: String) -> String {
        let hash = (source + "/" + id).utf8.reduce(UInt32(2166136261)) { ($0 ^ UInt32($1)) &* 16777619 }
        return "drawable-nodpi/park_book_\(hash % 6).png"
    }

    var bookPaper: String? = nil
    var maxDecodeSize: Int = 440
    var cornerRadius: CGFloat = ParkRadii.small

    @Environment(\.blurCovers) private var globalBlur
    @Environment(\.colorScheme) private var scheme
    var libraryArtwork = false
    @Environment(\.dataSavingMode) private var savingMode
    @State private var frame: (CoverRequest, CGImage)?

    private var request: CoverRequest {
        CoverRequest(source: source, address: address, size: maxDecodeSize,
                     allowRemote: !libraryArtwork || savingMode.loadsLibraryCovers)
    }

    private var pixels: CGImage? {
        guard let frame, frame.0.source == source, frame.0.address == address,
              frame.0.size >= maxDecodeSize else { return nil }
        return frame.1
    }

    private var shouldBlur: Bool { globalBlur || coverBlurred }

    var body: some View {
        Color.clear
            .aspectRatio(aspect, contentMode: .fit)
            .overlay {
                ZStack {
                    ParkPalette.surfaceHigh(scheme)
                    if let bookPaper, address.isEmpty, !shouldBlur {
                        Image(decorative: bookPaper).resizable()
                    } else if let pixels {
                        if shouldBlur {
                            Image(decorative: pixels, scale: 1)
                                .resizable()
                                .aspectRatio(contentMode: .fit)
                                .blur(radius: 16)
                        } else {
                            Image(decorative: pixels, scale: 1)
                                .resizable()
                                .aspectRatio(contentMode: .fit)
                        }
                    } else {
                        Image(systemName: placeholder)
                            .font(.system(size: 22, weight: .regular))
                            .foregroundColor(ParkPalette.onSurfaceVariant(scheme).opacity(0.65))
                    }
                }
            }
            .overlay(alignment: .top) {
                if !liveMode {
                    HStack(alignment: .top, spacing: ParkGap.xs) {
                        if let rank {
                            Text("#\(rank)")
                                .font(.caption2.weight(.semibold).monospacedDigit())
                                .foregroundColor(rank <= 3 ? ParkPalette.onAccent(scheme) : .white)
                                .lineLimit(1)
                                .minimumScaleFactor(0.8)
                                .padding(.horizontal, 5)
                                .padding(.vertical, 3)
                                .background(
                                    RoundedRectangle(cornerRadius: ParkRadii.tiny, style: .continuous)
                                        .fill(rank <= 3 ? ParkPalette.defaultAccent(scheme) : ParkPalette.scrim)
                                )
                        } else if let badge, !badge.isEmpty {
                            let rgb = Color.parkRGBValue(badgeColor)
                            Text(badge)
                                .font(.caption2.weight(.medium))
                                .foregroundColor(rgb.map { ParkPalette.contrastingForeground(for: $0) } ?? .white)
                                .lineLimit(1)
                                .padding(.horizontal, 6)
                                .padding(.vertical, 3)
                                .background(
                                    RoundedRectangle(cornerRadius: ParkRadii.tiny, style: .continuous)
                                        .fill(rgb.map { Color(parkRGB: $0) } ?? ParkPalette.scrim)
                                )
                        }
                        Spacer(minLength: 0)
                        if isFavorite {
                            Image(systemName: "heart.fill")
                                .font(.system(size: 11, weight: .semibold))
                                .foregroundColor(.accentColor)
                                .frame(width: 22, height: 22)
                                .background(Circle().fill(ParkPalette.scrim))
                                .layoutPriority(1)
                        }
                    }
                    .padding(6)
                }
            }
            .overlay(alignment: .bottomTrailing) {
                if !liveMode, let duration = ParkAspect.formatDuration(duration) {
                    Text(duration)
                        .font(.caption2.weight(.medium).monospacedDigit())
                        .foregroundColor(.white)
                        .padding(.horizontal, 6)
                        .padding(.vertical, 2)
                        .background(
                            RoundedRectangle(cornerRadius: ParkRadii.tiny, style: .continuous)
                                .fill(ParkPalette.scrim)
                        )
                        .padding(6)
                }
            }
            .overlay(alignment: .bottom) {
                if !liveMode, let progress, progress > 0.005 {
                    GeometryReader { geo in
                        ZStack(alignment: .leading) {
                            Rectangle().fill(Color.black.opacity(0.35))
                            Rectangle()
                                .fill(Color.accentColor)
                                .frame(width: geo.size.width * CGFloat(min(1, max(0, progress))))
                        }
                    }
                    .frame(height: 3)
                }
            }
            .clipShape(RoundedRectangle(cornerRadius: cornerRadius, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)
                    .stroke(ParkPalette.outlineVariant(scheme), lineWidth: 0.5)
            )
            .accessibilityHidden(true)
            .task(id: request) {
                let key = request
                guard !key.address.isEmpty else { frame = nil; return }
                if pixels == nil { frame = nil }
                do {
                    if let image = try await ParkCoverCache.shared.image(key, load: {
                        guard let library = InstalledSources.library else { throw CancellationError() }
                        let asset = try await session.siteImage(library, site: key.source, address: key.address)
                        try Task.checkCancellation()
                        return try await decodedPage(asset, maxSize: key.size)
                    }) {
                        try Task.checkCancellation()
                        frame = (key, image)
                    }
                } catch { }
            }
    }
}

@MainActor struct ParkSkeletonPulse: ViewModifier {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var dim = false

    func body(content: Content) -> some View {
        content
            .opacity(reduceMotion ? 0.65 : (dim ? 0.42 : 0.88))
            .onAppear {
                guard !reduceMotion else { return }
                withAnimation(.easeInOut(duration: 0.9).repeatForever(autoreverses: true)) {
                    dim = true
                }
            }
    }
}

@MainActor struct ParkShelfSkeleton: View {
    let aspect: CGFloat
    let cardWidth: CGFloat
    var count: Int = 5
    var liveMode: Bool = false
    @Environment(\.colorScheme) private var scheme

    var body: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(alignment: .top, spacing: ParkGap.m) {
                ForEach(0..<count, id: \.self) { _ in
                    VStack(alignment: .leading, spacing: 6) {
                        Color.clear
                            .aspectRatio(aspect, contentMode: .fit)
                            .background(ParkPalette.surfaceHigh(scheme))
                            .clipShape(RoundedRectangle(cornerRadius: ParkRadii.small, style: .continuous))
                        if !liveMode {
                            RoundedRectangle(cornerRadius: 4)
                                .fill(ParkPalette.surfaceHigh(scheme))
                                .frame(height: 12)
                            RoundedRectangle(cornerRadius: 4)
                                .fill(ParkPalette.surfaceHigh(scheme))
                                .frame(width: cardWidth * 0.65, height: 10)
                        }
                    }
                    .frame(width: cardWidth)
                }
            }
            .padding(.horizontal, ParkGap.page)
        }
        .modifier(ParkSkeletonPulse())
        .accessibilityHidden(true)
    }
}

// MARK: - Cover Selection & Filter Pill

struct ParkCoverSelection: View {
    let selected: Bool

    var body: some View {
        Image(systemName: selected ? "checkmark.circle.fill" : "circle")
            .font(.system(size: 18, weight: .semibold))
            .foregroundColor(selected ? Color.accentColor : .white)
            .frame(width: 26, height: 26)
            .background(Circle().fill(ParkPalette.scrim))
            .accessibilityHidden(true)
    }
}

@MainActor struct ParkFilterPill: View {
    let label: String
    let selected: Bool
    var icon: String? = nil
    var multiple = false
    let action: () -> Void
    @Environment(\.colorScheme) private var scheme

    var body: some View {
        Button {
            ParkHaptics.selection()
            action()
        } label: {
            HStack(spacing: 5) {
                if multiple {
                    Image(systemName: selected ? "checkmark.square.fill" : "square")
                        .accessibilityHidden(true)
                } else if selected {
                    Image(systemName: "smallcircle.filled.circle")
                        .accessibilityHidden(true)
                }
                if let icon {
                    Image(systemName: icon)
                        .font(.caption.weight(.medium))
                }
                Text(label)
                    .font(.subheadline.weight(selected ? .semibold : .regular))
                    .lineLimit(1)
            }
            .foregroundColor(selected ? ParkPalette.defaultAccent(scheme) : ParkPalette.onSurface(scheme))
            .padding(.horizontal, 12)
            .padding(.vertical, 5)
            .frame(minHeight: 34)
            .background(
                Capsule()
                    .fill(selected ? ParkPalette.defaultAccent(scheme).opacity(scheme == .dark ? 0.15 : 0.10) : ParkPalette.surfaceHigh(scheme))
            )
            #if os(iOS)
            .frame(minHeight: 44)
            #endif
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(selected ? [.isSelected] : [])
    }
}

@MainActor struct ParkAutoLoadFooter: View {
    let hasNext: Bool
    let loading: Bool
    let paused: Bool
    let error: String?
    let totalLoaded: Int
    var hiddenCount: Int = 0
    let tr: (String) -> String
    let loadMore: () -> Void
    @Environment(\.colorScheme) private var scheme

    var body: some View {
        VStack(spacing: ParkGap.s) {
            if let error {
                Text(tr(error))
                    .font(.footnote)
                    .foregroundColor(ParkPalette.onSurfaceVariant(scheme))
                    .multilineTextAlignment(.center)
                Button(action: loadMore) {
                    Text(tr("重试"))
                        .font(.subheadline.weight(.medium))
                        .padding(.horizontal, 16)
                        .padding(.vertical, 8)
                        .background(Capsule().fill(ParkPalette.surfaceHigh(scheme)))
                        .foregroundColor(.accentColor)
                }
                .buttonStyle(.plain)
            } else if loading {
                ProgressView()
                    .padding(.vertical, ParkGap.s)
            } else if hasNext {
                if paused {
                    Button(action: loadMore) {
                        Text(tr("继续加载"))
                            .font(.subheadline.weight(.medium))
                            .padding(.horizontal, 16)
                            .padding(.vertical, 8)
                            .background(Capsule().fill(ParkPalette.surfaceHigh(scheme)))
                            .foregroundColor(.accentColor)
                    }
                    .buttonStyle(.plain)
                } else {
                    ProgressView()
                        .padding(.vertical, ParkGap.s)
                        .onAppear { loadMore() }
                }
            } else if totalLoaded > 0 {
                let base = tr("{value0} 部作品").replacingOccurrences(of: "{value0}", with: String(totalLoaded))
                let extra = hiddenCount > 0
                    ? " " + tr("（已隐藏 {value0} 部）").replacingOccurrences(of: "{value0}", with: String(hiddenCount))
                    : ""
                Text(base + extra)
                    .font(.caption)
                    .foregroundColor(ParkPalette.onSurfaceVariant(scheme))
            }
        }
        .frame(maxWidth: .infinity)
        .padding(.vertical, ParkGap.m)
        .task(id: "\(hasNext)-\(loading)-\(paused)-\(totalLoaded)") {
            // Keep loading when a short page leaves this footer mounted.
            guard hasNext, !loading, !paused else { return }
            loadMore()
        }
    }
}

// MARK: - Wrapping Flow Layout (iOS 16+ Layout with iOS 15 / macOS 12 fallback)

@available(iOS 16.0, macOS 13.0, *)
struct ParkNativeFlowLayout: Layout {
    var spacing: CGFloat = 8
    var lineSpacing: CGFloat = 8

    // Use identical constraints for measurement and placement, including long translations.
    private func measure(_ item: LayoutSubview, width: CGFloat) -> CGSize {
        let ideal = item.sizeThatFits(.unspecified)
        guard width.isFinite, ideal.width > width else { return ideal }
        return item.sizeThatFits(ProposedViewSize(width: width, height: nil))
    }

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let maxWidth = proposal.width ?? .infinity
        var x: CGFloat = 0
        var y: CGFloat = 0
        var rowHeight: CGFloat = 0
        var totalWidth: CGFloat = 0

        for subview in subviews {
            let size = measure(subview, width: maxWidth)
            if x > 0 && x + size.width > maxWidth {
                x = 0
                y += rowHeight + lineSpacing
                rowHeight = 0
            }
            x += size.width + spacing
            rowHeight = max(rowHeight, size.height)
            totalWidth = max(totalWidth, x - spacing)
        }
        return CGSize(width: min(maxWidth, totalWidth), height: y + rowHeight)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        var x = bounds.minX
        var y = bounds.minY
        var rowHeight: CGFloat = 0

        for subview in subviews {
            let size = measure(subview, width: bounds.width)
            if x > bounds.minX && x + size.width > bounds.maxX {
                x = bounds.minX
                y += rowHeight + lineSpacing
                rowHeight = 0
            }
            subview.place(at: CGPoint(x: x, y: y), proposal: ProposedViewSize(size))
            x += size.width + spacing
            rowHeight = max(rowHeight, size.height)
        }
    }
}

struct ParkFlowLayout<Content: View>: View {
    var spacing: CGFloat = 8
    var lineSpacing: CGFloat = 8
    @ViewBuilder let content: () -> Content

    var body: some View {
        if #available(iOS 16.0, macOS 13.0, *) {
            ParkNativeFlowLayout(spacing: spacing, lineSpacing: lineSpacing) {
                content()
            }
        } else {
            LazyVGrid(
                columns: [GridItem(.adaptive(minimum: 84), spacing: spacing, alignment: .leading)],
                alignment: .leading,
                spacing: lineSpacing,
                content: content
            )
        }
    }
}

// MARK: - Work Card & Work Row

enum ParkWorkMetadata {
    static func items(for work: SiteWork, mediaType: String?, tr: (String) -> String) -> [String] {
        var parts: [String] = []
        if let author = work.authors?.first(where: { !$0.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }) {
            parts.append(author)
        }
        if let pages = work.pageCount, pages > 0 {
            parts.append(tr("{count} 页").replacingOccurrences(of: "{count}", with: String(pages)))
        } else if let rating = work.rating, rating > 0 {
            parts.append(String(format: "★ %.1f", rating))
        } else if let views = work.views, views > 0 {
            parts.append(ParkAspect.formatCount(views))
        } else if let uploaded = work.uploaded, !uploaded.isEmpty {
            parts.append(String(uploaded.prefix(10)))
        } else if let lang = work.language, !lang.isEmpty {
            parts.append(lang.uppercased())
        }
        if parts.count < 2, let uploaded = work.uploaded, !uploaded.isEmpty {
            let short = String(uploaded.prefix(10))
            if !parts.contains(short) { parts.append(short) }
        }
        return Array(parts.prefix(2))
    }
}

func bookTitleLines(_ title: String) -> String {
    title.replacingOccurrences(of: "】（", with: "】\n（")
        .replacingOccurrences(of: "】(", with: "】\n(")
}

@MainActor struct ParkBookText<Title: View>: View {
    let author: String
    let reserveTop: Bool
    var reserveBottom = false
    @ViewBuilder let title: () -> Title
    @Environment(\.sizeCategory) private var textSize

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            title().font(.system(.subheadline, design: .serif).weight(.semibold))
                .lineLimit(textSize.isAccessibilityCategory ? nil : 4)
            if !author.isEmpty {
                Rectangle().frame(width: 20, height: 1).opacity(0.5)
                Text(author).font(.caption).lineLimit(textSize.isAccessibilityCategory ? nil : 2)
            }
        }
        .foregroundColor(Color(parkRGB: 0x262528))
        .multilineTextAlignment(.leading)
        .padding(.horizontal, 12)
        .padding(.top, reserveTop ? 34 : 12)
        .padding(.bottom, reserveBottom ? 32 : 12)
    }
}

// Keep the original title view so discovery translation and VoiceOver use the same text.
@MainActor struct ParkTileLabel<Title: View>: View {
    let session: ProgressSession
    let site: InstalledSite
    let work: SiteWork
    let aspect: CGFloat
    let tr: (String) -> String
    var rank: Int? = nil
    var favorite = false
    var progress: Double? = nil
    var live = false
    var compactAudio = false
    @ViewBuilder let title: () -> Title
    @Environment(\.blurCovers) private var globalBlur
    @Environment(\.sizeCategory) private var textSize
    @ScaledMetric(relativeTo: .subheadline) private var titleHeight: CGFloat = 36

    private var media: String? { work.mediaKind ?? site.mediaType }
    private var author: String { (work.authors ?? []).filter { !$0.isEmpty }.joined(separator: " · ") }
    private var book: Bool {
        !live && media == "novel" && (work.cover ?? "").isEmpty && work.coverBlurred != true && !globalBlur
    }
    private var cover: some View {
        ParkCoverImage(session: session, source: site.key, address: work.cover ?? "", aspect: aspect,
            placeholder: ParkAspect.placeholderSymbol(mediaType: media, category: site.category),
            coverBlurred: work.coverBlurred == true, duration: work.duration, badge: work.badge,
            badgeColor: work.badgeColor, rank: rank, isFavorite: favorite, progress: progress,
            liveMode: live, bookPaper: book ? ParkCoverImage.paper(site.key, work.id) : nil)
    }

    var body: some View {
        if book {
            ZStack(alignment: .topLeading) {
                cover
                ParkBookText(author: author, reserveTop: favorite || rank != nil || !(work.badge ?? "").isEmpty,
                             reserveBottom: work.duration != nil, title: title)
            }
            .background(Color(parkRGB: 0xe1ded7))
            .clipShape(RoundedRectangle(cornerRadius: ParkRadii.small))
        } else if compactAudio {
            HStack(spacing: 12) {
                Image(systemName: "headphones").font(.title2).frame(width: 44, height: 44)
                    .background(.quaternary, in: RoundedRectangle(cornerRadius: ParkRadii.small))
                    .accessibilityHidden(true)
                caption
            }
            .padding(12)
            .background(.thinMaterial, in: RoundedRectangle(cornerRadius: ParkRadii.small))
        } else {
            VStack(alignment: .leading, spacing: 6) {
                cover
                if !live { caption }
            }
        }
    }

    private var caption: some View {
        let extended = media == "game" || media == "voice" || media == "novel"
        let meta = ParkWorkMetadata.items(for: work, mediaType: media, tr: tr)
        let description = extended && !author.isEmpty ? author : meta.joined(separator: " · ")
        let fields: [String?] = [description, compactAudio ? ParkAspect.formatDuration(work.duration) : nil,
                    compactAudio ? work.badge : nil]
        let info = fields.compactMap { $0 }.filter { !$0.isEmpty }.joined(separator: " · ")
        return VStack(alignment: .leading, spacing: 3) {
            title().font(.system(.subheadline, design: .serif).weight(.medium))
                .lineLimit(textSize.isAccessibilityCategory ? nil : (media == "game" ? 3 : 2))
                .frame(maxWidth: .infinity, minHeight: compactAudio ? 0 : titleHeight, alignment: .topLeading)
            if !info.isEmpty {
                Text(info).font(.caption).foregroundStyle(.secondary)
                    .lineLimit(textSize.isAccessibilityCategory || extended ? 2 : 1)
            }
        }.multilineTextAlignment(.leading)
    }
}

// For selection lists where the enclosing screen owns navigation and actions.
@MainActor struct ParkResultPreview<Title: View>: View {
  let session: ProgressSession
  let site: InstalledSite
  let item: SiteWork
  let tr: (String) -> String
  var gridAspect: CGFloat? = nil
  @ViewBuilder let title: () -> Title
  @Environment(\.sizeCategory) private var textSize

  @ViewBuilder var body: some View {
    let aspect = gridAspect ?? ParkAspect.itemAspect(for: item, mediaType: site.mediaType, category: site.category)
    if gridAspect != nil {
      ParkTileLabel(session: session, site: site, work: item, aspect: aspect, tr: tr, title: title)
    } else {
      HStack(spacing: 12) {
        if !(item.cover ?? "").isEmpty {
          cover(item, aspect: aspect).frame(width: aspect >= 1 ? 96 : 56)
        }
        caption(item, grid: false)
      }
    }
  }

  private func cover(_ item: SiteWork, aspect: CGFloat) -> some View {
    ParkCoverImage(session: session, source: site.key, address: item.cover ?? "", aspect: aspect,
      placeholder: ParkAspect.placeholderSymbol(mediaType: item.mediaKind ?? site.mediaType, category: site.category),
      coverBlurred: item.coverBlurred == true, duration: item.duration, maxDecodeSize: 360)
  }

  private func caption(_ item: SiteWork, grid: Bool) -> some View {
    let meta = ParkWorkMetadata.items(for: item, mediaType: item.mediaKind ?? site.mediaType, tr: tr)
    return VStack(alignment: .leading, spacing: 4) {
      title().font(grid ? .subheadline.weight(.medium) : .body)
        .foregroundStyle(.primary).lineLimit(textSize.isAccessibilityCategory ? nil : 2)
      if !meta.isEmpty {
        Text(meta.joined(separator: " · ")).font(.caption).foregroundStyle(.secondary).lineLimit(1)
      }
    }.multilineTextAlignment(.leading).frame(maxWidth: .infinity, alignment: .leading)
  }
}

@MainActor struct ParkResultLink: View {
  let title: String
  var subtitle: String? = nil
  let icon: String
  var translatedTitle: RemoteText? = nil
  let action: () -> Void
  @Environment(\.sizeCategory) private var textSize

  var body: some View {
    Button(action: action) {
      HStack(spacing: 12) {
        Image(systemName: icon).foregroundStyle(.secondary).frame(width: 22).accessibilityHidden(true)
        VStack(alignment: .leading, spacing: 4) {
          Group {
            if let translatedTitle { translatedTitle } else { Text(title) }
          }.font(.body).lineLimit(textSize.isAccessibilityCategory ? nil : 2)
          if let subtitle, !subtitle.isEmpty {
            Text(subtitle).font(.caption).foregroundStyle(.secondary).lineLimit(2)
          }
        }.multilineTextAlignment(.leading).frame(maxWidth: .infinity, alignment: .leading)
        Image(systemName: "chevron.forward").font(.caption).foregroundStyle(.secondary).accessibilityHidden(true)
      }.frame(minHeight: 44).contentShape(Rectangle())
    }.buttonStyle(.plain)
  }
}

@MainActor struct ParkFullTitleSheet: View {
    let title: String
    let subtitle: String?
    let tr: (String) -> String
    @Environment(\.dismiss) private var dismiss
    @State private var copied = false

    var body: some View {
        VStack(alignment: .leading, spacing: ParkGap.m) {
            HStack {
                Text(tr("完整标题")).font(.headline).accessibilityAddTraits(.isHeader)
                Spacer()
                Button(tr("关闭")) { dismiss() }.frame(minHeight: 44)
            }
            ScrollView {
                VStack(alignment: .leading, spacing: ParkGap.s) {
                    Text(verbatim: title)
                    if let subtitle, !subtitle.isEmpty, subtitle != title {
                        Text(verbatim: subtitle).foregroundStyle(.secondary)
                    }
                }
                .textSelection(.enabled)
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            Button {
                #if os(macOS)
                NSPasteboard.general.clearContents()
                copied = NSPasteboard.general.setString(title, forType: .string)
                #else
                UIPasteboard.general.string = title
                copied = true
                #endif
            } label: {
                Label(tr(copied ? "已复制" : "复制标题"), systemImage: copied ? "checkmark" : "doc.on.doc")
                    .frame(minHeight: 44)
            }
        }
        .padding()
        #if os(macOS)
        .frame(minWidth: 360, minHeight: 240)
        #endif
    }
}

@MainActor struct ParkWorkBlockCommands: View {
    @Environment(\.windowToasts) private var toasts
    let session: ProgressSession
    let site: InstalledSite
    let work: SiteWork
    let tr: (String) -> String
    var onBlocked: (() -> Void)? = nil

    private var authors: [String] {
        var seen = Set<String>()
        return (work.authors ?? [])
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty && seen.insert($0).inserted }
    }

    var body: some View {
        Button(role: .destructive) { blockWork(author: nil) } label: {
            Label(tr("屏蔽作品"), systemImage: "eye.slash")
        }
        if authors.count == 1, let author = authors.first {
            Button(role: .destructive) { blockWork(author: author) } label: {
                Label(tr("屏蔽作者"), systemImage: "person.slash")
            }
        } else if !authors.isEmpty {
            Menu {
                ForEach(authors, id: \.self) { author in
                    Button(author, role: .destructive) { blockWork(author: author) }
                }
            } label: {
                Label(tr("屏蔽作者"), systemImage: "person.slash")
            }
        }
    }

    private func blockWork(author: String?) {
        let epoch = toasts?.epoch
        Task {
            do {
                let undo = try await session.blockSiteWork(source: site.key, workId: work.id, title: work.title, author: author)
                guard epoch == toasts?.epoch else { return }
                ParkHaptics.light()
                onBlocked?()
                toasts?.offerBlock(undo, work: LibraryWorkID(source: site.key, work: work.id),
                                   title: author ?? work.title, session: session, tr: tr)
            } catch {
                if epoch == toasts?.epoch { toasts?.show(tr("保存失败，请重试")) }
            }
        }
    }
}

@MainActor struct ParkWorkContextMenu: ViewModifier {
    @Environment(\.windowToasts) private var toasts
    let session: ProgressSession
    let library: SourceLibrary
    let site: InstalledSite
    let work: SiteWork
    let isFavorite: Bool
    let tr: (String) -> String
    let openDetail: () -> Void
    var onFavoriteChanged: ((Bool) -> Void)? = nil
    var onBlocked: (() -> Void)? = nil
    var extraShortVideo: (() -> Void)? = nil

    @State private var choosingCategory = false
    @State private var showingTitle = false

    func body(content: Content) -> some View {
        content
            .contextMenu {
                if site.detail {
                    Button {
                        openDetail()
                    } label: {
                        Label(tr("详情"), systemImage: "info.circle")
                    }
                }
                Button { showingTitle = true } label: {
                    Label(tr("完整标题"), systemImage: "text.magnifyingglass")
                }
                if let extraShortVideo {
                    Button {
                        extraShortVideo()
                    } label: {
                        Label(tr("短视频模式"), systemImage: "play.rectangle")
                    }
                }
                Button {
                    toggleFavorite()
                } label: {
                    Label(
                        tr(isFavorite ? "取消应用内收藏" : "应用内收藏"),
                        systemImage: isFavorite ? "heart.slash" : "heart"
                    )
                }
                if isFavorite {
                    Button {
                        choosingCategory = true
                    } label: {
                        Label(tr("设置分类"), systemImage: "folder")
                    }
                }
                Divider()
                ParkWorkBlockCommands(session: session, site: site, work: work, tr: tr, onBlocked: onBlocked)
            }
            .accessibilityAction(named: Text(tr("完整标题"))) { showingTitle = true }
            .parkSheet(isPresented: $showingTitle) {
                ParkFullTitleSheet(title: work.title, subtitle: work.subtitle, tr: tr)
            }
            .parkSheet(isPresented: $choosingCategory) {
                let placeholder = LibraryWork(
                    downloaded: false, invalidDownload: false, pendingDeletion: nil,
                    downloadStatus: nil, readerMode: nil, media: work.mediaKind ?? site.mediaType ?? "comic",
                    source: site.key, workId: work.id, title: work.title, categoryNames: [],
                    favorite: true, historyMs: nil, historyChapter: nil, historyPage: 0,
                    chapters: [], contentDomain: site.category, itemKind: work.mediaKind ?? site.mediaType
                )
                DownloadCategorySheet(work: placeholder, session: session, tr: tr, favoriteOnly: true)
            }
    }

    private func toggleFavorite() {
        let next = !isFavorite
        let epoch = toasts?.epoch
        Task {
            do {
                let undo = try await session.changeSiteWorkFavorite(library, site: site, item: work, favorite: next)
                guard epoch == toasts?.epoch else { return }
                ParkHaptics.light()
                onFavoriteChanged?(next)
                guard undo.wasFavorite != undo.favorite else { return }
                let key = LibraryWorkID(source: site.key, work: work.id)
                let change = ParkToastCenter.RecentChange(work: key, title: work.title, token: .favorite(undo))
                toasts?.offer(change, tr: tr) {
                    let restored = try await session.undoFavoriteChange(undo)
                    if restored && epoch == toasts?.epoch { onFavoriteChanged?(!next) }
                    return restored
                }
            } catch {
                if epoch == toasts?.epoch { toasts?.show(tr("保存失败，请重试")) }
            }
        }
    }

}

@MainActor struct ParkWorkCard: View {
    let session: ProgressSession
    let library: SourceLibrary
    let site: InstalledSite
    let work: SiteWork
    let aspect: CGFloat
    let locale: String
    let tr: (String) -> String
    var translationPage: TranslationPage? = nil
    var status: WorkCardStatus? = nil
    var rank: Int? = nil
    var isLive: Bool = false
    var onOpen: () -> Void
    var onFavoriteChanged: ((Bool) -> Void)? = nil
    var onBlocked: (() -> Void)? = nil
    var extraShortVideo: (() -> Void)? = nil

    @State private var localFavorite: Bool?

    private var bookTitle: Bool { (work.mediaKind ?? site.mediaType) == "novel" && (work.cover ?? "").isEmpty }
    private var favoriteActive: Bool { localFavorite ?? status?.favorite ?? false }
    private var progressFraction: Double? {
        guard !isLive, let value = status?.progress?.fraction, value > 0 else { return nil }
        return Double(value)
    }

    var body: some View {
        Button(action: onOpen) {
            ParkTileLabel(session: session, site: site, work: work, aspect: aspect, tr: tr,
                          rank: rank, favorite: favoriteActive, progress: progressFraction, live: isLive) {
                if let translationPage {
                    RemoteText(original: work.title, dictionary: nil, session: session,
                               library: library, locale: locale, page: translationPage, bookTitle: bookTitle)
                } else {
                    Text(bookTitle ? bookTitleLines(work.title) : work.title)
                }
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .modifier(ParkWorkContextMenu(
            session: session, library: library, site: site, work: work,
            isFavorite: favoriteActive, tr: tr, openDetail: onOpen,
            onFavoriteChanged: { value in localFavorite = value; onFavoriteChanged?(value) },
            onBlocked: onBlocked, extraShortVideo: extraShortVideo
        ))
    }
}

@MainActor struct ParkWorkRow: View {
    let session: ProgressSession
    let library: SourceLibrary
    let site: InstalledSite
    let work: SiteWork
    let locale: String
    let tr: (String) -> String
    var translationPage: TranslationPage? = nil
    var status: WorkCardStatus? = nil
    var rank: Int? = nil
    var forceTextOnly: Bool = false
    var onOpen: () -> Void
    var onFavoriteChanged: ((Bool) -> Void)? = nil
    var onBlocked: (() -> Void)? = nil
    var extraShortVideo: (() -> Void)? = nil

    @Environment(\.colorScheme) private var scheme
    @Environment(\.sizeCategory) private var textSize
    @State private var localFavorite: Bool?

    private var favoriteActive: Bool { localFavorite ?? status?.favorite ?? false }
    private var showCover: Bool {
        if forceTextOnly { return false }
        if (work.mediaKind ?? site.mediaType) == "novel" && (work.cover ?? "").isEmpty { return false }
        return !(work.cover ?? "").isEmpty
    }

    var body: some View {
        Button(action: onOpen) {
            HStack(alignment: .top, spacing: ParkGap.m) {
                if let rank, !showCover {
                    Text("#\(rank)")
                        .font(.subheadline.weight(.semibold).monospacedDigit())
                        .foregroundColor(rank <= 3 ? ParkPalette.defaultAccent(scheme) : ParkPalette.onSurfaceVariant(scheme))
                        .frame(minWidth: 28, alignment: .leading)
                }
                if showCover {
                    let aspect = ParkAspect.itemAspect(for: work, mediaType: site.mediaType, category: site.category)
                    let thumbWidth: CGFloat = aspect >= 1.15 ? 112 : 68
                    ParkCoverImage(
                        session: session,
                        source: site.key,
                        address: work.cover ?? "",
                        aspect: aspect,
                        placeholder: ParkAspect.placeholderSymbol(mediaType: work.mediaKind ?? site.mediaType, category: site.category),
                        coverBlurred: work.coverBlurred == true,
                        duration: work.duration,
                        badge: nil,
                        rank: rank,
                        isFavorite: favoriteActive,
                        progress: status?.progress.map { Double($0.fraction) },
                        maxDecodeSize: 320,
                        cornerRadius: 8
                    )
                    .frame(width: thumbWidth)
                }
                VStack(alignment: .leading, spacing: 4) {
                    HStack(alignment: .top, spacing: 6) {
                        Group {
                            if let translationPage {
                                RemoteText(
                                    original: work.title, dictionary: nil, session: session,
                                    library: library, locale: locale, page: translationPage
                                )
                            } else {
                                Text(work.title)
                            }
                        }
                        .font(.system(.body, design: .serif).weight(.medium))
                        .foregroundColor(ParkPalette.onSurface(scheme))
                        .lineLimit(textSize.isAccessibilityCategory ? nil : 2)
                        .multilineTextAlignment(.leading)
                        Spacer(minLength: 0)
                        if favoriteActive && !showCover {
                            Image(systemName: "heart.fill")
                                .font(.caption)
                                .foregroundColor(.accentColor)
                        }
                    }

                    if let subtitle = work.subtitle, !subtitle.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                        Text(subtitle)
                            .font(.footnote)
                            .foregroundColor(ParkPalette.onSurfaceVariant(scheme))
                            .lineLimit(2)
                    } else if let description = work.description, !description.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, !showCover {
                        Text(description)
                            .font(.footnote)
                            .foregroundColor(ParkPalette.onSurfaceVariant(scheme))
                            .lineLimit(2)
                    }

                    let meta = ParkWorkMetadata.items(for: work, mediaType: work.mediaKind ?? site.mediaType, tr: tr)
                    HStack(spacing: 8) {
                        if !meta.isEmpty {
                            Text(meta.joined(separator: " · "))
                                .font(.caption)
                                .foregroundColor(ParkPalette.onSurfaceVariant(scheme))
                                .lineLimit(textSize.isAccessibilityCategory ? 2 : 1)
                        }
                        if let badge = work.badge, !badge.isEmpty {
                            Text(badge)
                                .font(.caption2.weight(.medium))
                                .foregroundColor(ParkPalette.onSurfaceVariant(scheme))
                                .padding(.horizontal, 6)
                                .padding(.vertical, 2)
                                .background(RoundedRectangle(cornerRadius: ParkRadii.tiny).fill(ParkPalette.surfaceHigh(scheme)))
                        }
                        if !showCover, let duration = ParkAspect.formatDuration(work.duration) {
                            Text(duration)
                                .font(.caption.monospacedDigit())
                                .foregroundColor(ParkPalette.onSurfaceVariant(scheme))
                        }
                    }

                    if !showCover, let tags = work.tags, !tags.isEmpty {
                        Text(tags.prefix(4).joined(separator: " · "))
                            .font(.caption2)
                            .foregroundColor(ParkPalette.onSurfaceVariant(scheme).opacity(0.85))
                            .lineLimit(1)
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            .padding(.vertical, 6)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .modifier(ParkWorkContextMenu(
            session: session, library: library, site: site, work: work,
            isFavorite: favoriteActive, tr: tr, openDetail: onOpen,
            onFavoriteChanged: { value in localFavorite = value; onFavoriteChanged?(value) },
            onBlocked: onBlocked, extraShortVideo: extraShortVideo
        ))
    }
}

// MARK: - Apple Native Materials & Surfaces

// A native toolbar or a floating panel already supplies the glass for its buttons.
private struct ParkGlassSurfaceKey: EnvironmentKey { static let defaultValue = false }
extension EnvironmentValues {
    var parkInsideGlass: Bool {
        get { self[ParkGlassSurfaceKey.self] }
        set { self[ParkGlassSurfaceKey.self] = newValue }
    }
}

extension View {
    @ViewBuilder func parkSecondaryAction() -> some View {
        #if os(iOS) && compiler(>=6.2)
        if #available(iOS 26, *) {
            self.buttonStyle(ParkGlassPillButtonStyle())
        } else { self }
        #else
        self
        #endif
    }

    @ViewBuilder func parkGlassGroup(spacing: CGFloat = 8) -> some View {
        #if os(iOS) && compiler(>=6.2)
        if #available(iOS 26, *) {
            GlassEffectContainer(spacing: spacing) { self }
        } else { self }
        #else
        self
        #endif
    }

    @ViewBuilder func parkFloatingGlass(in shape: some Shape, interactive: Bool = false,
                                        fallback: Material = .regularMaterial) -> some View {
        #if os(iOS) && compiler(>=6.2)
        if #available(iOS 26, *) {
            self.environment(\.parkInsideGlass, true)
                .glassEffect(interactive ? .regular.interactive() : .regular, in: shape)
        } else { self.background(fallback, in: shape) }
        #else
        self.background(fallback, in: shape)
        #endif
    }

    @ViewBuilder func parkProminentAction() -> some View {
        #if os(iOS) && compiler(>=6.2)
        if #available(iOS 26, *) {
            self.buttonStyle(.glassProminent)
        } else { self.buttonStyle(.borderedProminent) }
        #else
        self.buttonStyle(.borderedProminent)
        #endif
    }

    @ViewBuilder func parkFilterAction() -> some View {
        #if os(iOS) && compiler(>=6.2)
        if #available(iOS 26, *) {
            self.buttonStyle(.glass)
        } else { self.buttonStyle(.borderless) }
        #else
        self.buttonStyle(.borderless)
        #endif
    }
}

struct ParkGlassBackground: ViewModifier {
    @Environment(\.colorScheme) private var scheme
    var cornerRadius: CGFloat = ParkRadii.medium

    func body(content: Content) -> some View {
        #if os(iOS) && compiler(>=6.2)
        if #available(iOS 26.0, *) {
            content
                .parkFloatingGlass(in: RoundedRectangle(cornerRadius: cornerRadius, style: .continuous))
        } else {
            fallback(content)
        }
        #else
        fallback(content)
        #endif
    }

    @ViewBuilder private func fallback(_ content: Content) -> some View {
        content
            .background(
                RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)
                    .fill(.ultraThinMaterial)
                    .overlay(
                        RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)
                            .fill(ParkPalette.card(scheme).opacity(scheme == .dark ? 0.55 : 0.72))
                    )
            )
            .overlay(
                RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)
                    .strokeBorder(ParkPalette.outlineVariant(scheme).opacity(0.65), lineWidth: 0.6)
            )
    }
}

struct ParkSurfaceCardModifier: ViewModifier {
    @Environment(\.colorScheme) private var scheme
    var cornerRadius: CGFloat = ParkRadii.medium

    func body(content: Content) -> some View {
        content
            .background(
                RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)
                    .fill(ParkPalette.card(scheme))
            )
            .overlay(
                RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)
                    .strokeBorder(ParkPalette.outlineVariant(scheme).opacity(scheme == .dark ? 0.5 : 0.7), lineWidth: 0.5)
            )
    }
}

struct ParkPageSurfaceModifier: ViewModifier {
    @Environment(\.colorScheme) private var scheme

    func body(content: Content) -> some View {
        if #available(iOS 16.0, macOS 13.0, *) {
            content
                .scrollContentBackground(.hidden)
                .background(ParkPalette.surface(scheme).ignoresSafeArea())
        } else {
            content
                .background(ParkPalette.surface(scheme).ignoresSafeArea())
        }
    }
}

extension View {
    func parkGlassCard(cornerRadius: CGFloat = ParkRadii.medium) -> some View {
        modifier(ParkGlassBackground(cornerRadius: cornerRadius))
    }

    func parkSurfaceCard(cornerRadius: CGFloat = ParkRadii.medium) -> some View {
        modifier(ParkSurfaceCardModifier(cornerRadius: cornerRadius))
    }

    func parkPageSurface() -> some View {
        modifier(ParkPageSurfaceModifier())
    }

    @ViewBuilder func parkSheetDetents(_ mediumAndLarge: Bool = true) -> some View {
        #if os(iOS)
        if #available(iOS 16.0, *) {
            self.presentationDetents(mediumAndLarge ? [.medium, .large] : [.large])
                .presentationDragIndicator(.visible)
        } else {
            self
        }
        #else
        self
        #endif
    }
}

struct ParkPrimaryPillButtonStyle: ButtonStyle {
    @Environment(\.parkInsideGlass) private var insideGlass
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.colorScheme) private var scheme
    @Environment(\.isEnabled) private var isEnabled

    func makeBody(configuration: Configuration) -> some View {
        let base = configuration.label
            .font(.subheadline.weight(.semibold))
            .padding(.horizontal, 18)
            .padding(.vertical, 10)
            #if os(iOS)
            .frame(minHeight: 44)
            #endif
        #if os(iOS) && compiler(>=6.2)
        if #available(iOS 26, *) {
            Group {
                if insideGlass { base.foregroundStyle(.tint).contentShape(Capsule()) }
                else if isEnabled { base.foregroundStyle(.white).glassEffect(.regular.tint(.accentColor).interactive(), in: Capsule()) }
                else { base.foregroundStyle(.secondary).glassEffect(.regular, in: Capsule()) }
            }
            .opacity(isEnabled ? (configuration.isPressed ? 0.82 : 1) : 0.45)
        } else { fallback(base, pressed: configuration.isPressed) }
        #else
        fallback(base, pressed: configuration.isPressed)
        #endif
    }

    private func fallback<V: View>(_ base: V, pressed: Bool) -> some View {
        base.foregroundColor(ParkPalette.onAccent(scheme))
            .background(
                Capsule(style: .continuous)
                    .fill(ParkPalette.defaultAccent(scheme))
            )
            .opacity(isEnabled ? (pressed ? 0.82 : 1) : 0.45)
            .scaleEffect(pressed && !reduceMotion ? 0.97 : 1)
    }
}

struct ParkFilterLabel: View {
    let title: String
    var body: some View {
        HStack(spacing: 5) {
            Text(title).lineLimit(1)
            #if os(iOS)
            Image(systemName: "chevron.down").font(.caption.weight(.medium)).accessibilityHidden(true)
            #endif
        }
        #if os(iOS)
        .padding(.horizontal, 6).frame(minHeight: 44).contentShape(Rectangle())
        #endif
    }
}

struct ParkGlassPillButtonStyle: ButtonStyle {
    @Environment(\.parkInsideGlass) private var insideGlass
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.colorScheme) private var scheme
    @Environment(\.isEnabled) private var isEnabled

    func makeBody(configuration: Configuration) -> some View {
        let base = configuration.label
            .font(.subheadline.weight(.medium))
            .foregroundColor(configuration.role == .destructive ? Color.red : ParkPalette.onSurface(scheme))
            .padding(.horizontal, 14)
            .padding(.vertical, 9)
            #if os(iOS)
            .frame(minHeight: 44)
            #endif
        #if os(iOS) && compiler(>=6.2)
        if #available(iOS 26.0, *) {
            Group {
                if insideGlass { base.contentShape(Rectangle()) }
                else { base.glassEffect(.regular.interactive(), in: Capsule()) }
            }
            .opacity(isEnabled ? (configuration.isPressed ? 0.8 : 1) : 0.45)
        } else {
            fallback(base, pressed: configuration.isPressed)
        }
        #else
        fallback(base, pressed: configuration.isPressed)
        #endif
    }

    @ViewBuilder private func fallback<V: View>(_ base: V, pressed: Bool) -> some View {
        base
            .background(
                Capsule(style: .continuous)
                    .fill(ParkPalette.surfaceHigh(scheme))
            )
            .overlay(
                Capsule(style: .continuous)
                    .strokeBorder(ParkPalette.outlineVariant(scheme).opacity(0.65), lineWidth: 0.6)
            )
            .opacity(isEnabled ? (pressed ? 0.78 : 1) : 0.45)
            .scaleEffect(pressed && !reduceMotion ? 0.97 : 1)
    }
}

struct ParkSettingsIconBadge: View {
    @Environment(\.colorScheme) private var scheme
    let systemName: String
    var size: CGFloat = 34

    var body: some View {
        let accent = ParkPalette.defaultAccent(scheme)
        Image(systemName: systemName)
            .font(.system(size: size * 0.46, weight: .semibold))
            .foregroundColor(accent)
            .frame(width: size, height: size)
            .background(
                RoundedRectangle(cornerRadius: 10, style: .continuous)
                    .fill(accent.opacity(scheme == .dark ? 0.16 : 0.12))
            )
    }
}

struct ParkEmptyStateView: View {
    @Environment(\.colorScheme) private var scheme
    let icon: String
    let title: String
    var subtitle: String? = nil

    var body: some View {
        VStack(spacing: ParkGap.l) {
            Image(systemName: icon)
                .font(.system(size: 38, weight: .regular))
                .foregroundColor(ParkPalette.defaultAccent(scheme))
                .imageScale(.large)
                .accessibilityHidden(true)
            VStack(spacing: ParkGap.s) {
                Text(title)
                    .font(.headline)
                    .foregroundColor(ParkPalette.onSurface(scheme))
                if let subtitle, !subtitle.isEmpty {
                    Text(subtitle)
                        .font(.subheadline)
                        .foregroundColor(ParkPalette.onSurfaceVariant(scheme))
                }
            }
            .multilineTextAlignment(.center)
            .fixedSize(horizontal: false, vertical: true)
            .frame(maxWidth: 340)
        }
        .padding(.horizontal, ParkGap.page)
        .frame(maxWidth: .infinity)
        .padding(.vertical, ParkGap.xxl)
    }
}

// Keep toolbar actions reachable without a partially clipped last button.
struct ParkAdaptiveToolbar<Content: View>: View {
    @ViewBuilder let controls: (Bool) -> Content

    var body: some View {
        if #available(iOS 16.0, macOS 13.0, *) {
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 8) { controls(false) }.fixedSize(horizontal: true, vertical: false)
                ParkFlowLayout { controls(true) }
            }
            .parkGlassGroup()
        } else {
            // The legacy adaptive grid can allocate less than one action group per cell.
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) { controls(true) }.fixedSize(horizontal: true, vertical: false)
            }
        }
    }
}

// SwiftUI on supported OS versions does not expose the IME's marked range.
@MainActor struct SearchComposition: ViewModifier {
    let focused: Bool
    @Binding var marked: Bool

    func body(content: Content) -> some View {
        content
            .onChange(of: focused) { if !$0 { marked = false } }
            #if os(iOS)
            .onReceive(NotificationCenter.default.publisher(for: UITextField.textDidChangeNotification)) { event in
                guard focused, let field = event.object as? UITextField, field.isFirstResponder,
                      field.window?.isKeyWindow == true else { return }
                marked = field.markedTextRange != nil
            }
            #else
            .onReceive(NotificationCenter.default.publisher(for: NSControl.textDidChangeNotification)) { event in
                guard focused, let field = event.object as? NSTextField, field.window?.isKeyWindow == true,
                      let editor = field.currentEditor() as? NSTextView else { return }
                marked = editor.hasMarkedText()
            }
            #endif
    }
}

enum SearchSuggestionInput {
    static func key(_ text: String, locale: String, sites: [String], enabled: Bool, incognito: Bool,
                    focused: Bool, composing: Bool) -> [String] {
        guard enabled, !incognito, focused, !composing, !sites.isEmpty,
              text.last?.isWhitespace == false else { return [] }
        let word = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !word.isEmpty, word.utf8.count <= 4096, !word.contains("://") else { return [] }
        return [word, locale] + sites
    }
}

struct ParkSearchCapsule: View {
    @Environment(\.colorScheme) private var scheme
    @FocusState private var localFocus: Bool
    @Binding var text: String
    let placeholder: String
    let clearLabel: String
    var accessibilityID: String? = nil
    var focus: FocusState<Bool>.Binding? = nil
    var clearID: String? = nil
    var onClear: (() -> Void)? = nil
    var onSubmit: () -> Void

    private var controlHeight: CGFloat {
        #if os(macOS)
        return 32
        #else
        return 44
        #endif
    }

    var body: some View {
        let fieldFocus = focus ?? $localFocus
        HStack(spacing: ParkGap.s) {
            Image(systemName: "magnifyingglass")
                .font(.subheadline)
                .foregroundColor(ParkPalette.onSurfaceVariant(scheme))
                .accessibilityHidden(true)
            TextField(placeholder, text: $text)
                .textFieldStyle(.plain)
                .focused(fieldFocus)
                .accessibilityLabel(Text(placeholder))
                .onSubmit(onSubmit)
                .modifier(OptionalAccessibilityID(id: accessibilityID))
                .padding(.vertical, ParkGap.s)
            if !text.isEmpty {
                Button {
                    text = ""
                    onClear?()
                } label: {
                    Label(clearLabel, systemImage: "xmark.circle.fill")
                        .labelStyle(.iconOnly)
                        .font(.subheadline)
                        .foregroundColor(ParkPalette.onSurfaceVariant(scheme))
                        .frame(minWidth: controlHeight, minHeight: controlHeight)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .modifier(OptionalAccessibilityID(id: clearID))
            }
        }
        .padding(.leading, ParkGap.m)
        .padding(.trailing, text.isEmpty ? ParkGap.m : ParkGap.xs)
        .frame(minHeight: controlHeight)
        .contentShape(Rectangle())
        .onTapGesture { fieldFocus.wrappedValue = true }
        .modifier(SearchFieldSurface())
    }

    private struct SearchFieldSurface: ViewModifier {
        func body(content: Content) -> some View {
            #if os(iOS) && compiler(>=6.2)
            if #available(iOS 26, *) {
                content.glassEffect(.regular, in: Capsule())
            } else { content.parkSurfaceCard(cornerRadius: 22) }
            #else
            content.parkSurfaceCard(cornerRadius: 22)
            #endif
        }
    }
}

private struct OptionalAccessibilityID: ViewModifier {
    let id: String?
    func body(content: Content) -> some View {
        if let id { content.accessibilityIdentifier(id) } else { content }
    }
}

struct ParkCircleGlassButtonStyle: ButtonStyle {
    @Environment(\.parkInsideGlass) private var insideGlass
    @Environment(\.colorScheme) private var scheme
    @Environment(\.isEnabled) private var isEnabled
    var size: CGFloat = 38
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    func makeBody(configuration: Configuration) -> some View {
        #if os(iOS)
        styled(configuration).frame(minWidth: 44, minHeight: 44).contentShape(Rectangle())
        #else
        styled(configuration)
        #endif
    }

    @ViewBuilder private func styled(_ configuration: Configuration) -> some View {
        let base = configuration.label
            .font(.system(size: 15, weight: .semibold))
            .foregroundColor(ParkPalette.onSurface(scheme))
            .frame(width: size, height: size)
        #if os(iOS) && compiler(>=6.2)
        if #available(iOS 26.0, *) {
            Group {
                if insideGlass { base.contentShape(Rectangle()) }
                else { base.glassEffect(.regular.interactive(), in: Circle()) }
            }
            .opacity(isEnabled ? (configuration.isPressed ? 0.8 : 1) : 0.45)
        } else {
            fallback(base, pressed: configuration.isPressed)
        }
        #else
        fallback(base, pressed: configuration.isPressed)
        #endif
    }

    @ViewBuilder private func fallback<V: View>(_ base: V, pressed: Bool) -> some View {
        base
            .background(Circle().fill(ParkPalette.surfaceHigh(scheme)))
            .overlay(Circle().strokeBorder(ParkPalette.outlineVariant(scheme).opacity(0.65), lineWidth: 0.6))
            .opacity(isEnabled ? (pressed ? 0.78 : 1) : 0.45)
            .scaleEffect(pressed && !reduceMotion ? 0.95 : 1)
    }
}

private struct ParkUsesNativeNavBarKey: EnvironmentKey { static let defaultValue = false }
extension EnvironmentValues {
    var parkUsesNativeNavBar: Bool {
        get { self[ParkUsesNativeNavBarKey.self] }
        set { self[ParkUsesNativeNavBarKey.self] = newValue }
    }
}

#if os(iOS)
@MainActor struct ParkInteractivePopEnabler: UIViewControllerRepresentable {
    func makeUIViewController(context: Context) -> Controller { Controller() }
    func updateUIViewController(_ uiViewController: Controller, context: Context) { uiViewController.enablePop() }

    final class Controller: UIViewController, UIGestureRecognizerDelegate {
        private weak var previousDelegate: UIGestureRecognizerDelegate?

        override func viewDidAppear(_ animated: Bool) {
            super.viewDidAppear(animated)
            enablePop()
        }

        override func viewWillDisappear(_ animated: Bool) {
            super.viewWillDisappear(animated)
            if let recognizer = navigationController?.interactivePopGestureRecognizer,
               recognizer.delegate === self {
                recognizer.delegate = previousDelegate
            }
        }

        func enablePop() {
            guard let nav = navigationController,
                  let recognizer = nav.interactivePopGestureRecognizer else { return }
            if recognizer.delegate !== self {
                previousDelegate = recognizer.delegate
                recognizer.delegate = self
            }
            recognizer.isEnabled = true
        }

        func gestureRecognizerShouldBegin(_ gestureRecognizer: UIGestureRecognizer) -> Bool {
            (navigationController?.viewControllers.count ?? 0) > 1
        }
    }
}
#endif

@MainActor struct ParkBackButton: View {
    let label: String
    let action: () -> Void

    var body: some View {
        Button(action: action) { Label(label, systemImage: "chevron.backward").labelStyle(.iconOnly) }
            .buttonStyle(ParkCircleGlassButtonStyle())
    }
}

@MainActor struct ParkSubpageHeader<Trailing: View>: View {
    @Environment(\.parkUsesNativeNavBar) private var usesNativeNavBar
    let title: String
    let backLabel: String
    let back: () -> Void
    @ViewBuilder let trailing: () -> Trailing

    init(
        title: String,
        backLabel: String,
        back: @escaping () -> Void,
        @ViewBuilder trailing: @escaping () -> Trailing
    ) {
        self.title = title
        self.backLabel = backLabel
        self.back = back
        self.trailing = trailing
    }

    private var backButton: some View {
        ParkBackButton(label: backLabel, action: back)
    }

    private var heading: some View {
        Text(title).font(.headline).lineLimit(2).multilineTextAlignment(.leading)
            .accessibilityAddTraits(.isHeader)
    }

    private var stacked: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 10) { backButton; heading; Spacer(minLength: 0) }
            ParkFlowLayout { trailing() }
        }
    }

    var body: some View {
        #if os(iOS)
        if usesNativeNavBar {
            Color.clear
                .frame(width: 0, height: 0)
                .accessibilityHidden(true)
                .navigationTitle(title)
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItemGroup(placement: .navigationBarTrailing) {
                        trailing().environment(\.parkInsideGlass, true)
                    }
                }
        } else {
            inlineHeader
        }
        #else
        inlineHeader
        #endif
    }

    private var inlineHeader: some View {
        Group {
            if #available(iOS 16.0, macOS 13.0, *) {
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 10) {
                        backButton
                        heading.fixedSize(horizontal: true, vertical: false)
                        Spacer(minLength: 0)
                        HStack(spacing: 8) { trailing() }.fixedSize(horizontal: true, vertical: false)
                    }
                    stacked
                }
            } else {
                stacked
            }
        }
        .parkGlassGroup()
        .padding(.horizontal, 16)
        .padding(.vertical, 8)
    }
}

extension ParkSubpageHeader where Trailing == EmptyView {
    init(title: String, backLabel: String, back: @escaping () -> Void) {
        self.init(title: title, backLabel: backLabel, back: back) { EmptyView() }
    }
}

struct ParkSiteBadge: View {
    let name: String
    var colorHex: String? = nil
    var size: CGFloat = 28

    private var abbreviation: String {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return "?" }
        let ascii = trimmed.filter { $0.isASCII && ($0.isLetter || $0.isNumber) }
        if ascii.count >= 2 { return String(ascii.prefix(2)).uppercased() }
        return String(trimmed.prefix(1)).uppercased()
    }

    private var tintRGB: UInt32 {
        if let rgb = Color.parkRGBValue(colorHex) { return rgb }
        let palette: [UInt32] = [0xE85D75, 0xF29C7E, 0x5B8DEF, 0x9B6EF3, 0x3FB984, 0xE5A93B, 0xE06C75]
        let hash = name.unicodeScalars.reduce(0) { ($0 &* 31) &+ Int($1.value) }
        return palette[Int(hash.magnitude % UInt(palette.count))]
    }

    var body: some View {
        let rgb = tintRGB
        Text(abbreviation)
            .font(.system(size: size * 0.42, weight: .bold, design: .rounded))
            .foregroundColor(ParkPalette.contrastingForeground(for: rgb))
            .lineLimit(1)
            .minimumScaleFactor(0.75)
            .frame(width: size, height: size)
            .background(RoundedRectangle(cornerRadius: size * 0.28, style: .continuous).fill(Color(parkRGB: rgb)))
    }
}

enum ParkDomainStyle {
    static func icon(for domain: String) -> String {
        switch domain {
        case "live": return "dot.radiowaves.left.and.right"
        case "voice": return "waveform"
        case "aiDrama": return "sparkles.tv"
        case "anime": return "film"
        case "jav", "adult", "recording": return "play.rectangle"
        case "shortvideo": return "play.square.stack"
        case "comic", "doujin": return "book.closed"
        case "novel": return "text.book.closed"
        case "image", "cosplay": return "photo.on.rectangle"
        case "game", "onlineGame": return "gamecontroller"
        case "tavern": return "person.2"
        default: return "square.grid.2x2"
        }
    }
}
