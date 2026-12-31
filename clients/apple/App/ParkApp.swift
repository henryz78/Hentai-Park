import SwiftUI
import UniformTypeIdentifiers
import ParkCore
import ImageIO
import LocalAuthentication
#if os(iOS)
import UIKit
#else
import AppKit
#endif

private struct PrivacyMessageKey: EnvironmentKey { static let defaultValue: String? = nil }
private struct CoverBlurKey: EnvironmentKey { static let defaultValue = false }
private struct DataSavingModeKey: EnvironmentKey { static let defaultValue = DataSavingMode.off }
private struct SearchSuggestionsKey: EnvironmentKey { static let defaultValue = false }
#if os(iOS)
private struct WindowSceneIdentifierKey: EnvironmentKey { static let defaultValue: String? = nil }
private extension EnvironmentValues {
    var windowSceneIdentifier: String? {
        get { self[WindowSceneIdentifierKey.self] }
        set { self[WindowSceneIdentifierKey.self] = newValue }
    }
}
#endif
extension EnvironmentValues {
    var onlineSearchSuggestions: Bool {
        get { self[SearchSuggestionsKey.self] }
        set { self[SearchSuggestionsKey.self] = newValue }
    }
    var dataSavingMode: DataSavingMode {
        get { self[DataSavingModeKey.self] }
        set { self[DataSavingModeKey.self] = newValue }
    }
    var blurCovers: Bool {
        get { self[CoverBlurKey.self] }
        set { self[CoverBlurKey.self] = newValue }
    }
    fileprivate var privacyMessage: String? {
        get { self[PrivacyMessageKey.self] }
        set { self[PrivacyMessageKey.self] = newValue }
    }
    var privacyObscured: Bool { privacyMessage != nil }
}

@main
@MainActor
struct ParkApp: App {
    #if os(iOS)
    @UIApplicationDelegateAdaptor(ParkAppDelegate.self) private var delegate
    #else
    @NSApplicationDelegateAdaptor(DesktopActivation.self) private var desktop
    #endif
    @StateObject private var access = LibraryAccess()
    @StateObject private var downloads = DownloadQueue()
    @Environment(\.scenePhase) private var phase

    private var resolvedAccent: Color? {
        guard let seed = access.privacy?.seedColor, seed != 0 else { return nil }
        return Color(parkRGB: seed)
    }

    var body: some Scene {
        WindowGroup {
            ProtectedWindow(access: access).environmentObject(downloads).environmentObject(downloads.recordings)
                .preferredColorScheme(access.colorScheme)
                .tint(resolvedAccent)
            #if os(macOS)
                .environmentObject(desktop)
            #endif
        }
            .onChange(of: phase) { downloads.transition($0) }
            #if os(macOS)
            .onChange(of: desktop.active) { access.transition($0 ? .active : .inactive) }
            .commands { LibraryCommands(access: access) }
            #else
            .onChange(of: phase) { access.transition($0) }
            #endif
        #if os(macOS)
        Settings {
            MacSettingsScene(access: access)
                .environmentObject(desktop)
                .environmentObject(downloads)
                .environmentObject(downloads.recordings)
                .preferredColorScheme(access.colorScheme)
                .tint(resolvedAccent)
        }
        #endif
    }
}

#if os(macOS)
@MainActor private final class DesktopActivation: NSObject, NSApplicationDelegate, ObservableObject {
    @Published private(set) var active = false

    func applicationDidBecomeActive(_ notification: Notification) { active = true }
    func applicationWillResignActive(_ notification: Notification) { active = false }
}

@MainActor private struct DesktopWindowActivity: NSViewRepresentable {
    @Binding var main: Bool

    func makeNSView(context: Context) -> Monitor {
        let monitor = Monitor()
        monitor.changed = { main = $0 }
        return monitor
    }

    func updateNSView(_ view: Monitor, context: Context) {}

    final class Monitor: NSView {
        var changed: ((Bool) -> Void)?

        override func hitTest(_ point: NSPoint) -> NSView? { nil }

        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            let center = NotificationCenter.default
            center.removeObserver(self)
            guard let window else { return }
            for name in [NSWindow.didBecomeMainNotification, NSWindow.didResignMainNotification] {
                center.addObserver(self, selector: #selector(updateActivity(_:)), name: name, object: window)
            }
            // 等 SwiftUI 安装好观察视图后同步初始状态，再以原生窗口通知更新。
            Task { @MainActor [weak self] in self?.updateActivity() }
        }

        @objc private func updateActivity(_ notification: Notification? = nil) {
            changed?(window?.isMainWindow == true)
        }
    }
}
#endif

@MainActor private final class LibraryAccess: ObservableObject {
    var checkedUpdates = false
    let backupStatus = ScheduledBackupStatus()
    @Published private(set) var privacy: LibraryPrivacy?
    @Published private var protection = LibraryLockState()
    var locked: Bool { protection.locked }
    @Published private(set) var failed = false
    @Published private(set) var failureKey = "保存失败，请重试"
    @Published private(set) var busy = false
    private var authentication: LAContext?
    private var copy = try? CopyCatalog(locale: Locale.preferredLanguages.first ?? "en", pluginJson: nil)
    func tr(_ key: String) -> String { copy?.text(key: key, params: [:]) ?? key }
    var locale: String { copy?.locale() ?? "en" }
    var colorScheme: ColorScheme? {
        switch privacy?.themeMode { case 1: return .light; case 2: return .dark; default: return nil }
    }

    func load(confirmAge: Bool = false, afterRestore: Bool = false) async {
        if afterRestore {
            // 同一进程的其他窗口可能正在保存设置；随后按恢复出的配置重新评估应用锁。
            while busy {
                do { try await Task.sleep(nanoseconds: 50_000_000) } catch { return }
            }
        }
        guard !busy, privacy == nil || confirmAge || afterRestore else { return }
        busy = true
        failed = false
        failureKey = "保存失败，请重试"
        defer { busy = false }
        do {
            let session = try await ProgressSession.openApplicationLibrary()
            let settings: LibraryPrivacy
            do {
                if confirmAge { try await session.confirmAge() }
                settings = try await session.privacySettings()
            } catch { await session.close(); throw error }
            await session.close()
            try Task.checkCancellation()
            let language = settings.language.flatMap { $0.isEmpty || $0 == "system" ? nil : $0 }
            copy = try CopyCatalog(locale: language ?? Locale.preferredLanguages.first ?? "en", pluginJson: nil)
            protection.load(enabled: settings.appLock == true)
            privacy = settings
            await SubscriptionScheduler.shared.schedule(hours: settings.subscriptionHours)
        } catch {
            if !Task.isCancelled {
                if afterRestore { privacy = nil }
                failed = true
            }
        }
    }

    func transition(_ phase: ScenePhase) {
        if phase == .active {
            guard privacy?.appLock == true else { return }
            protection.resume(at: ProcessInfo.processInfo.systemUptime, grace: privacy?.appLockAfter ?? 0)
        } else {
            #if os(macOS)
            if phase == .inactive && authentication != nil { return }
            #else
            if phase != .background { return }
            #endif
            if privacy?.appLock == true { protection.leave(at: ProcessInfo.processInfo.systemUptime) }
            authentication?.invalidate()
            authentication = nil
        }
    }

    func setIncognito(_ enabled: Bool) async {
        guard privacy?.adultConfirmed == true, !locked, !busy else { return }
        busy = true
        failed = false
        failureKey = "保存失败，请重试"
        defer { busy = false }
        do {
            let session = try await ProgressSession.openApplicationLibrary()
            do {
                try await session.setIncognito(enabled)
                privacy = try await session.privacySettings()
            } catch { await session.close(); throw error }
            await session.close()
        } catch { failed = true }
    }

    func updatePrivacy(_ name: String, enabled: Bool) async {
        guard !busy else { return }
        busy = true
        failed = false
        failureKey = "保存失败，请重试"
        defer { busy = false }
        do {
            if name == "appLock", enabled, privacy?.appLock != true {
                failureKey = "无法验证身份，请检查设备解锁设置。"
                guard try await authenticateOwner(reason: "验证身份以开启应用锁") else { failed = true; return }
                failureKey = "保存失败，请重试"
            }
            let session = try await ProgressSession.openApplicationLibrary()
            do {
                try await session.setPrivacyPreference(name, enabled: enabled)
                privacy = try await session.privacySettings()
            } catch { await session.close(); throw error }
            await session.close()
        } catch let error as LAError where [.userCancel, .systemCancel, .appCancel].contains(error.code) {
            return
        } catch { failed = true }
    }

    func updatePreference(_ name: String, json: String) async {
        guard !busy else { return }
        busy = true
        failed = false
        failureKey = "保存失败，请重试"
        defer { busy = false }
        do {
            let session = try await ProgressSession.openApplicationLibrary()
            do {
                try await session.setPreference(name, json: json)
                let settings = try await session.privacySettings()
                if name == "language" {
                    let language = settings.language.flatMap { $0.isEmpty || $0 == "system" ? nil : $0 }
                    copy = try CopyCatalog(locale: language ?? Locale.preferredLanguages.first ?? "en", pluginJson: nil)
                }
                privacy = settings
            } catch { await session.close(); throw error }
            await session.close()
        } catch { failed = true }
    }

    func finishOnboarding(categories: Set<String>, secureScreen: Bool, blurCovers: Bool) async {
        guard !busy else { return }
        busy = true
        failed = false
        failureKey = "保存失败，请重试"
        defer { busy = false }
        do {
            let session = try await ProgressSession.openApplicationLibrary()
            do {
                try await session.completeOnboarding(categories: categories.sorted(), secureScreen: secureScreen, blurCovers: blurCovers)
                privacy = try await session.privacySettings()
            } catch { await session.close(); throw error }
            await session.close()
        } catch { failed = true }
    }
    private func authenticateOwner(reason: String) async throws -> Bool {
        let context = LAContext()
        var reasonUnavailable: NSError?
        guard context.canEvaluatePolicy(.deviceOwnerAuthentication, error: &reasonUnavailable) else {
            if reasonUnavailable?.code == LAError.Code.passcodeNotSet.rawValue {
                failureKey = "请先在系统设置中启用设备密码。"
            }
            return false
        }
        authentication = context
        defer { if authentication === context { authentication = nil } }
        do {
            let accepted = try await context.evaluatePolicy(.deviceOwnerAuthentication, localizedReason: tr(reason))
            guard authentication === context, !Task.isCancelled else { throw LAError(.appCancel) }
            return accepted
        } catch {
            guard authentication === context, !Task.isCancelled else { throw LAError(.appCancel) }
            if let failure = error as? LAError, failure.code == .passcodeNotSet {
                failureKey = "请先在系统设置中启用设备密码。"
            }
            throw error
        }
    }

    func unlockWhenActive() async {
        guard !busy, locked, protection.takeAutomaticPrompt() else { return }
        await unlock()
    }

    func unlock() async {
        guard locked, !busy else { return }
        failureKey = "无法验证身份，请检查设备解锁设置。"
        failed = false
        busy = true
        defer { busy = false }
        do {
            if try await authenticateOwner(reason: "验证身份以解锁 HentaiPark") { protection.authenticated() }
            else { failed = true }
        } catch let error as LAError where error.code == .userCancel || error.code == .systemCancel || error.code == .appCancel {
            return
        } catch { failed = true }
    }
}

private var screenPrivacyExplanation: String {
    #if os(macOS)
    return "窗口失去焦点时隐藏内容，无法阻止截屏。"
    #else
    return "离开应用或检测到录屏时隐藏内容，无法阻止截屏。"
    #endif
}

private enum ScreenPrivacy {
    static func message(inactive: Bool, captured: Bool, secureScreen: Bool?, appLock: Bool?) -> String? {
        guard secureScreen == true || appLock == true else { return nil }
        if captured { return "停止录屏或屏幕镜像后返回应用。" }
        return inactive ? "切回此窗口即可显示内容。" : nil
    }
}

private struct PrivacyPlaceholder: View {
    let text: String

    var body: some View {
        VStack(spacing: 12) {
            Image(systemName: "eye.slash").font(.title).accessibilityHidden(true)
            Text(text).multilineTextAlignment(.center)
        }
        .padding()
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(.background)
        .allowsHitTesting(false)
    }
}

// Presentations have a separate view hierarchy. Apply the same per-window
// message to their roots without dismissing a draft or resetting navigation.
private struct PrivacyCover: ViewModifier {
    @Environment(\.privacyMessage) private var message

    func body(content: Content) -> some View {
        content
            .disabled(message != nil)
            .accessibilityHidden(message != nil)
            .allowsHitTesting(message == nil)
            .opacity(message == nil ? 1 : 0)
            .overlay {
                if let message { PrivacyPlaceholder(text: message) }
            }
    }
}

extension View {
    // Sheets and covers start their own navigation and glass hierarchy.
    private func parkPanel() -> some View {
        environment(\.parkUsesNativeNavBar, false)
            .environment(\.parkInsideGlass, false)
            .modifier(PrivacyCover())
    }

    func parkVideoCover<Panel: View>(isPresented: Binding<Bool>, onDismiss: (() -> Void)? = nil,
                                     @ViewBuilder content: @escaping () -> Panel) -> some View {
        #if os(iOS)
        fullScreenCover(isPresented: isPresented, onDismiss: onDismiss) { content().parkPanel() }
        #else
        parkSheet(isPresented: isPresented, onDismiss: onDismiss, content: content)
        #endif
    }

    func parkSheet<Panel: View>(isPresented: Binding<Bool>, onDismiss: (() -> Void)? = nil,
                                @ViewBuilder content: @escaping () -> Panel) -> some View {
        sheet(isPresented: isPresented, onDismiss: onDismiss) { content().parkPanel() }
    }

    func parkSheet<Item: Identifiable, Panel: View>(item: Binding<Item?>, onDismiss: (() -> Void)? = nil,
                                                   @ViewBuilder content: @escaping (Item) -> Panel) -> some View {
        sheet(item: item, onDismiss: onDismiss) { item in content(item).parkPanel() }
    }

    #if os(iOS)
    func parkFullScreenCover<Panel: View>(isPresented: Binding<Bool>,
                                          @ViewBuilder content: @escaping () -> Panel) -> some View {
        fullScreenCover(isPresented: isPresented) { content().parkPanel() }
    }

    func parkFullScreenCover<Item: Identifiable, Panel: View>(item: Binding<Item?>, onDismiss: (() -> Void)? = nil,
                                                             @ViewBuilder content: @escaping (Item) -> Panel) -> some View {
        fullScreenCover(item: item, onDismiss: onDismiss) { item in content(item).parkPanel() }
    }
    #endif
}

@MainActor private struct BrowserProgressBanner: View {
    @ObservedObject private var progress = SiteBrowserProgress.shared
    let tr: (String) -> String

    var body: some View {
        if let label = progress.label {
            HStack {
                ProgressView().controlSize(.small)
                Text(tr(label)).font(.callout)
            }
                .padding(.horizontal, 16).padding(.vertical, 10)
                .parkFloatingGlass(in: Capsule())
                .padding(.bottom, 80).allowsHitTesting(false)
        }
    }
}

@MainActor private struct ProtectedWindow: View {
    @ObservedObject var access: LibraryAccess
    @EnvironmentObject private var downloads: DownloadQueue
    @State private var windowID = UUID()
    @State private var group = 0
    @State private var destination: LibraryDestination?
    @Environment(\.scenePhase) private var phase
    #if os(macOS)
    @EnvironmentObject private var desktop: DesktopActivation
    @State private var mainWindow = false
    private var inactive: Bool { !desktop.active || !mainWindow }
    private let captured = false
    #else
    private var inactive: Bool { phase != .active }
    @State private var captured = true
    @State private var sceneIdentifier: String?
    #endif
    private func tryAutomaticUnlock() {
        guard phase == .active else { return }
        Task { await access.unlockWhenActive() }
    }

    var body: some View {
        Group {
            if let settings = access.privacy {
                let message = ScreenPrivacy.message(inactive: inactive, captured: captured,
                                                    secureScreen: settings.secureScreen, appLock: settings.appLock)
                    .map { access.tr($0) }
                if settings.adultConfirmed != true {
                    AppleOnboardingPanel(access: access, confirmingAge: true)
                } else if access.locked {
                    VStack {
                        Text(access.tr("HentaiPark 已锁定"))
                        if access.failed { Text(access.tr(access.failureKey)) }
                        Button(access.tr(access.failed ? "重试" : "解锁")) { Task { await access.unlock() } }.disabled(access.busy)
                    }
                    .onAppear { tryAutomaticUnlock() }
                    .onChange(of: phase) { _ in tryAutomaticUnlock() }
                    .onChange(of: access.busy) { _ in tryAutomaticUnlock() }
                } else if settings.onboarded != true {
                    AppleOnboardingPanel(access: access)
                        .modifier(PrivacyCover())
                        .environment(\.privacyMessage, message)
                } else {
                    LibraryWindow(access: access, group: $group, destination: $destination)
                        .modifier(ParkToastHost(incognito: settings.incognito == true))
                        .overlay(alignment: .bottom) { BrowserProgressBanner(tr: access.tr) }
                        .environment(\.blurCovers, settings.blurCovers == true)
                        .environment(\.autoTranslateContent, settings.autoTranslateContent == true)
                        .environment(\.dataSavingMode, settings.savingMode)
                        .environment(\.onlineSearchSuggestions, settings.onlineSearchSuggestions == true && settings.incognito != true)
                        .modifier(PrivacyCover())
                        .environment(\.privacyMessage, message)
                }
            } else if access.failed {
                Text(access.tr("无法读取文件，请重试"))
                Button(access.tr("重试")) { Task { await access.load() } }
            } else { ParkPageLoading() }
        }
        #if os(macOS)
        .background(DesktopWindowActivity(main: $mainWindow))
        #else
        .environment(\.windowSceneIdentifier, sceneIdentifier)
        .background(ScreenCapture(captured: $captured, sceneIdentifier: $sceneIdentifier)
            .allowsHitTesting(false).accessibilityHidden(true))
        #endif
        .onAppear {
            if access.privacy?.adultConfirmed == true { downloads.attach(windowID) }
            Task { await access.load() }
        }
        .onChange(of: access.privacy?.adultConfirmed) { confirmed in
            if confirmed == true { downloads.attach(windowID) } else { downloads.detach(windowID) }
        }
        .onDisappear { downloads.detach(windowID) }
    }
}

#if os(macOS)
private struct LibraryWindowActions {
    let navigate: ((Int) -> Void)?
    let search: (() -> Void)?
    let refresh: (() -> Void)?
    let goBack: (() -> Void)?
    let searchPanel: Bool
    let isCurrent: () -> Bool

    // A sheet and its presenting window can both contribute focused values.
    // Only the visible surface may handle commands.
    static func resolve(window: Self?, page: LibraryPageActions?) -> Self? {
        guard page?.obscured != true else { return nil }
        guard let window else {
            guard let page, page.searchPanel else { return nil }
            return Self(navigate: nil, search: page.search, refresh: nil, goBack: page.goBack,
                        searchPanel: true, isCurrent: { true })
        }
        guard window.isCurrent() else { return nil }
        guard let page, page.searchPanel == window.searchPanel else { return window }
        // A menu command can have been resolved before a modal transition.
        let search = page.search.map { focus in
            { if window.isCurrent() { focus() } }
        }
        return Self(navigate: window.navigate, search: search ?? window.search,
                    refresh: window.refresh, goBack: { if window.isCurrent() { page.goBack() } },
                    searchPanel: window.searchPanel, isCurrent: window.isCurrent)
    }
}

private struct LibraryPageActions {
    let searchPanel: Bool
    let obscured: Bool
    let search: (() -> Void)?
    let goBack: () -> Void
}

private struct LibraryPageKey: FocusedValueKey { typealias Value = LibraryPageActions }
private struct LibrarySearchPanelKey: EnvironmentKey { static let defaultValue = false }
private extension EnvironmentValues {
    var librarySearchPanel: Bool {
        get { self[LibrarySearchPanelKey.self] }
        set { self[LibrarySearchPanelKey.self] = newValue }
    }
}

private struct LibraryPageCommands: ViewModifier {
    @Environment(\.librarySearchPanel) private var inPanel
    @Environment(\.privacyObscured) private var obscured
    let search: (() -> Void)?
    let back: () -> Void

    func body(content: Content) -> some View {
        // macOS 12 requires a nonoptional scene value. Resolve visibility before routing commands.
        content.focusedSceneValue(\.libraryPageActions,
            LibraryPageActions(searchPanel: inPanel, obscured: obscured, search: search, goBack: back))
    }
}

extension View {
    func libraryPageCommands(search: (() -> Void)? = nil, back: @escaping () -> Void) -> some View {
        modifier(LibraryPageCommands(search: search, back: back))
    }
}

private struct LibraryActionsKey: FocusedValueKey { typealias Value = LibraryWindowActions }
private extension FocusedValues {
    var libraryPageActions: LibraryPageActions? {
        get { self[LibraryPageKey.self] }
        set { self[LibraryPageKey.self] = newValue }
    }
    var libraryActions: LibraryWindowActions? {
        get { self[LibraryActionsKey.self] }
        set { self[LibraryActionsKey.self] = newValue }
    }
}

@MainActor private struct LibraryCommands: Commands {
    @ObservedObject var access: LibraryAccess
    @FocusedValue(\.libraryActions) private var window
    @FocusedValue(\.libraryPageActions) private var page
    private var actions: LibraryWindowActions? { LibraryWindowActions.resolve(window: window, page: page) }
    var body: some Commands {
        CommandMenu(access.tr("书库")) {
            ForEach(Array(librarySections.enumerated()), id: \.offset) { index, label in
                Button(access.tr(label)) { actions?.navigate?(index) }
                    .keyboardShortcut(KeyEquivalent(Character(String(index + 1))), modifiers: .command)
                    .disabled(actions?.navigate == nil || access.locked)
            }
            Divider()
            Button(access.tr("搜索")) { actions?.search?() }
                .keyboardShortcut(KeyEquivalent("f"), modifiers: .command)
                .disabled(actions?.search == nil || access.locked)
            Button(access.tr("刷新")) { actions?.refresh?() }
                .keyboardShortcut(KeyEquivalent("r"), modifiers: .command)
                .disabled(actions?.refresh == nil || access.locked)
            Button(access.tr("返回")) { actions?.goBack?() }
                .keyboardShortcut(KeyEquivalent("["), modifiers: .command)
                .disabled(actions?.goBack == nil || access.locked)
        }
    }
}

@MainActor private struct MacSettingsScene: View {
    @ObservedObject var access: LibraryAccess
    @EnvironmentObject private var desktop: DesktopActivation
    @State private var mainWindow = false
    private var obscured: Bool {
        !access.locked && (!desktop.active || !mainWindow)
            && (access.privacy?.secureScreen == true || access.privacy?.appLock == true)
    }
    @State private var section: AppleSettingsSection = .appearance
    @State private var query = ""
    @Namespace private var settingsScope

    private var matches: [AppleSettingsSection] {
        AppleSettingsSection.allCases.filter { $0.match(query, access: access) != nil }
    }

    private var lookup: some View {
        VStack(alignment: .leading, spacing: 8) {
            ParkSearchCapsule(text: $query, placeholder: access.tr("搜索设置"), clearLabel: access.tr("清空")) {}
            if matches.isEmpty { Text(access.tr("没有结果")).foregroundStyle(.secondary) }
        }.padding(10)
    }

    private func sidebarLabel(_ item: AppleSettingsSection) -> some View {
        VStack(alignment: .leading) {
            Label(access.tr(item.title), systemImage: item.symbol)
            if !query.isEmpty, let match = item.match(query, access: access), !match.isEmpty {
                Text(match).font(.caption).foregroundStyle(.secondary).lineLimit(2)
            }
        }
    }

    @State private var session: ProgressSession?

    @ViewBuilder private var detailPane: some View {
        if section == .filter, let session {
            AppleContentRulePage(session: session, tr: access.tr, back: {}, hideHeader: true)
        } else {
            AppleSettingsPanel(access: access, section: section, session: session,
                               backupStatus: access.backupStatus, hideHeader: true, back: {})
        }
    }

    var body: some View {
        Group {
            if access.privacy?.adultConfirmed != true || access.locked {
                Text(access.tr("HentaiPark 已锁定"))
                    .foregroundStyle(.secondary)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            } else if #available(macOS 13.0, *) {
                NavigationSplitView {
                    List(matches, selection: Binding<AppleSettingsSection?>(
                        get: { section },
                        set: { if let value = $0 { section = value } }
                    )) { item in
                        sidebarLabel(item).tag(item)
                    }
                    .listStyle(.sidebar)
                    .prefersDefaultFocus(true, in: settingsScope)
                    .safeAreaInset(edge: .top) { lookup }
                    .navigationSplitViewColumnWidth(min: 170, ideal: 196, max: 230)
                } detail: {
                    detailPane
                }
            } else {
                HStack(spacing: 0) {
                    List(matches) { item in
                        Button { section = item } label: {
                            sidebarLabel(item)
                                .frame(maxWidth: .infinity, alignment: .leading)
                        }
                        .buttonStyle(.plain)
                        .padding(.vertical, 3)
                    }
                    .listStyle(.sidebar)
                    .prefersDefaultFocus(true, in: settingsScope)
                    .safeAreaInset(edge: .top) { lookup }
                    .frame(width: 196)
                    Divider()
                    detailPane.frame(maxWidth: .infinity, maxHeight: .infinity)
                }
            }
        }
        .modifier(PrivacyCover())
        .environment(\.privacyMessage, obscured ? access.tr("切回此窗口即可显示内容。") : nil)
        .background(DesktopWindowActivity(main: $mainWindow))
        .frame(minWidth: 680, minHeight: 480)
        .focusScope(settingsScope)
        .task {
            if access.privacy == nil { await access.load() }
            if session == nil { session = try? await ProgressSession.openApplicationLibrary() }
        }
        .onDisappear {
            let opened = session
            session = nil
            Task { await opened?.close() }
        }
    }
}
#else
private struct ScreenCapture: UIViewRepresentable {
    @Binding var captured: Bool
    @Binding var sceneIdentifier: String?
    final class ScreenView: UIView {
        var changed: ((Bool, String?) -> Void)?
        func observeScene() {
            if #available(iOS 17.0, *) {
                registerForTraitChanges([UITraitSceneCaptureState.self]) { (view: ScreenView, _: UITraitCollection) in
                    view.refresh()
                }
            }
        }
        override func didMoveToWindow() {
            super.didMoveToWindow()
            NotificationCenter.default.removeObserver(self, name: UIScreen.capturedDidChangeNotification, object: nil)
            guard let screen = window?.screen else { return }
            if #unavailable(iOS 17.0) {
                NotificationCenter.default.addObserver(self, selector: #selector(refresh), name: UIScreen.capturedDidChangeNotification, object: screen)
            }
            refresh()
        }
        @objc private func refresh() {
            DispatchQueue.main.async { [weak self] in
                guard let self, let screen = self.window?.screen else { return }
                let scene = self.window?.windowScene?.session.persistentIdentifier
                if #available(iOS 17.0, *) { self.changed?(self.traitCollection.sceneCaptureState != .inactive, scene) }
                else { self.changed?(screen.isCaptured, scene) }
            }
        }
        deinit { NotificationCenter.default.removeObserver(self) }
    }
    func makeUIView(context: Context) -> ScreenView {
        let view = ScreenView()
        view.isUserInteractionEnabled = false
        view.accessibilityElementsHidden = true
        view.changed = { captured = $0; sceneIdentifier = $1 }
        view.observeScene()
        return view
    }
    func updateUIView(_ view: ScreenView, context: Context) { view.changed = { captured = $0; sceneIdentifier = $1 } }
}
#endif

private let librarySections = ["发现", "收藏", "下载", "我的"]

@MainActor private func settingsMatch(_ query: String, category: String, title: String, summary: String,
                                       labels: [String], access: LibraryAccess) -> String? {
    let term = query.trimmingCharacters(in: .whitespacesAndNewlines)
    let subtitle = access.tr(summary)
    if term.isEmpty || access.tr(title).localizedCaseInsensitiveContains(term)
        || subtitle.localizedCaseInsensitiveContains(term)
        || (!category.isEmpty && access.tr(category).localizedCaseInsensitiveContains(term)) {
        return subtitle
    }
    for label in labels {
        let caption = access.tr(label)
        if caption.localizedCaseInsensitiveContains(term) { return caption }
    }
    return nil
}

private enum AppleSettingsSection: String, Hashable, CaseIterable, Identifiable {
    case appearance, reading, playback, shortVideo, shelf, searchTranslation, network, privacySecurity, subscriptions, filter, storage, backup, about
    var id: String { rawValue }
    var title: String {
        switch self {
        case .appearance: return "外观"
        case .reading: return "阅读"
        case .playback: return "播放设置"
        case .shelf: return "书架与下载"
        case .filter: return "内容过滤"
        case .shortVideo: return "短视频"
        case .searchTranslation: return "搜索与翻译"
        case .network: return "网络"
        case .privacySecurity: return "隐私与安全"
        case .subscriptions: return "订阅与通知"
        case .storage: return "存储"
        case .backup: return "备份"
        case .about: return "关于"
        }
    }
    var category: String {
        switch self {
        case .appearance, .reading, .playback, .shortVideo, .shelf, .searchTranslation: return "使用"
        case .network, .privacySecurity, .subscriptions, .filter: return "连接与隐私"
        case .storage, .backup, .about: return "数据"
        }
    }

    @MainActor func summary(_ access: LibraryAccess) -> String {
        switch self {
        case .appearance: return ["跟随系统", "浅色", "深色"][min(max(access.privacy?.themeMode ?? 0, 0), 2)]
        case .reading: return "漫画、小说阅读与图片加载设置"
        case .playback: return "弹幕显示区域"
        case .shortVideo: return "预加载与缓存保留设置"
        case .shelf: return "更新策略"
        case .searchTranslation: return "多语言搜索、内容翻译与词包"
        case .network: return "省流量模式"
        case .privacySecurity: return access.privacy?.incognito == true ? "无痕模式" : "应用锁、模糊封面、安全屏幕"
        case .subscriptions: return access.privacy?.subscriptionNotifications == true ? "已启用" : "已关闭"
        case .filter: return "管理屏蔽的作品、作者和标签"
        case .storage: return "缓存、下载、数据库占用与清理"
        case .backup: return "导出、恢复与自动备份"
        case .about: return "运行日志与版本信息"
        }
    }

    private var labels: [String] {
        switch self {
        case .appearance: return ["主题", "强调色", "界面语言", "首页兴趣", "屏幕刷新率", "每行预览数", "优先最新",
                                  "每行封面数", "相册列数", "收起同一作品的媒体"]
        case .reading:
            let reading = [
                "默认阅读模式", "预加载页数", "双页显示", "首页单独显示", "拆分宽页", "页间距", "翻页动画", "裁剪白边",
                "点击翻页", "点击区域", "左右反转点击区域", "上下反转点击区域", "背景颜色", "显示页码", "保持屏幕常亮",
                "调暗", "护眼（暖色）", "灰度", "反色", "重置滤镜", "字号", "阅读模式", "朗读速度", "自动滚动速度",
                "显示阅读状态", "亮度遮罩", "字体", "粗体", "两端对齐", "字距", "行距", "段间距", "首行缩进", "阅读主题", "页边距"
            ]
            #if os(iOS)
            return reading + ["屏幕方向", "亮度跟随系统", "亮度"]
            #else
            return reading
            #endif
        case .playback: return ["音声", "后台播放", "直播弹幕", "弹幕显示区域"]
        case .shortVideo: return ["短视频设置", "预加载视频数", "保留已看视频数",
            "提前加载后续视频，保留最近看过的视频及缓冲。仅在当前页面有效；设为 0 可关闭，数量越多占用的内存和流量越多。"]
        case .shelf: return ["下载并发设置", "同时下载站点数", "每站同时下载作品数", "每个下载任务的并发页数",
                            "仅在 Wi-Fi 下下载", "收藏", "浏览历史", "站点图标", "未读数徽标", "已下载徽标",
                            "导出 PDF", "每个文件最多页数", "读完后删除", "章节被标记为已读后删除它的下载（本地导入的作品除外）"]
        case .searchTranslation: return ["参与搜索的站点", "在线搜索联想", "开启后，输入中的关键词可能发送给多个站点。无痕模式下暂停。",
            "目标语言", "自动翻译搜索关键词", "按站点语言补充译词，无痕模式下暂停", "自动翻译可见内容", "官方标签翻译包", "翻译包管理",
            "内置翻译会将所选标题、简介、标签、评论、正文、字幕、弹幕及搜索词发送至 Google 翻译。若遇限流或连接故障，相关文字会发送至微软翻译。命中当前语言词包的内容、账号凭据、Cookie 和阅读记录不会发送。"]
        case .network: return ["HTTP 代理", "自定义 DoH", "备用 DNS", "启动时检查插件更新", "每个站点的图片并发数",
                              "原生请求解析失败时，通过 HTTPS 将站点或媒体域名发送给 Google。"]
        case .privacySecurity: return ["无痕模式", "暂停记录历史、阅读进度与已读状态", "模糊封面", "安全屏幕",
                                      screenPrivacyExplanation, "应用锁", "离开多久后重新锁定", "回复解锁并获取链接"]
        case .subscriptions: return ["订阅通知", "通知显示预览", "订阅与通知设置"]
        case .filter: return ["屏蔽词", "预设屏蔽", "普通规则", "扩大范围规则", "恢复默认标签"]
        case .storage: return ["存储空间", "主页数据缓存", "媒体缓存", "删除已读章节的下载", "清除某个站点的 Cookie"]
        case .backup: return ["备份与恢复", "创建备份", "从文件恢复", "自动备份", "保留份数", "本机备份", "备份密码",
                             "备份内容", "书库", "应用设置", "站点列表与站点设置", "站点登录与确认状态", "密码加密",
                             "新自动备份使用本机密钥加密，仅可在本机恢复。"]
        case .about: return ["运行日志", "HentaiPark", "检查软件更新", "启动时检查软件更新"]
        }
    }

    @MainActor func match(_ query: String, access: LibraryAccess) -> String? {
        settingsMatch(query, category: category, title: title, summary: summary(access), labels: labels, access: access)
    }

    var symbol: String {
        switch self {
        case .appearance: return "paintpalette"
        case .reading: return "book"
        case .playback: return "speaker.wave.2"
        case .shortVideo: return "play.rectangle.on.rectangle"
        case .shelf: return "books.vertical"
        case .searchTranslation: return "character.book.closed"
        case .network: return "wifi"
        case .privacySecurity: return "checkmark.shield"
        case .subscriptions: return "bell"
        case .filter: return "line.3.horizontal.decrease.circle"
        case .storage: return "internaldrive"
        case .backup: return "icloud.and.arrow.up"
        case .about: return "info.circle"
        }
    }
}

private enum LibraryDestination {
    case authorPlaylists, reverseImage
    case tavernHistory(String)
    case sites, manageSites, localTavern, subscriptions, updates(Int64?), rankings, recordings, categories
    case settings(AppleSettingsSection)
    case site(InstalledSite, LibraryDetailPath)
    case search(String?, LibrarySearchDraft)
    case references(String, [InstalledSite])
    case work(LibraryWork, LibraryDetailPath), chapter(ChapterKey)

    // Replace the suspended path so a disappearing view cannot put identifiers
    // from the old account back into the next visit.
    @MainActor func afterAccountChange(_ source: String) -> Self {
        switch self {
        case .site(let site, let path) where site.key == source:
            path.clear()
            return .site(site, LibraryDetailPath())
        case .search(let domain, let draft) where draft.visit?.site == source:
            draft.forgetVisit()
            let fresh = LibrarySearchDraft()
            fresh.query = draft.query
            fresh.domain = draft.domain
            fresh.hidePreviews = draft.hidePreviews
            return .search(domain, fresh)
        default: return self
        }
    }
}

// Keep the first visible work, not its pixel offset. Grid and split-view
// widths can change while another section is active.
enum LibraryScrollArea: Hashable {
    case discovery, favorites, downloads, profile, siteFavorites
}

private enum LibraryScrollAnchor: Equatable {
    case work(LibraryWorkID)
    case section(String)
}

private struct LibraryTopWork: PreferenceKey {
    struct Marker: Equatable {
        let id: LibraryScrollAnchor
        let top: CGFloat
    }
    static var defaultValue: Marker? { nil }
    static func reduce(value: inout Marker?, nextValue: () -> Marker?) {
        if let next = nextValue(), next.top < (value?.top ?? .greatestFiniteMagnitude) { value = next }
    }
}

struct LibraryRowMarker: View {
    let area: LibraryScrollArea
    private let id: LibraryScrollAnchor

    init(area: LibraryScrollArea, id: LibraryWorkID) {
        self.area = area
        self.id = .work(id)
    }
    init(area: LibraryScrollArea, section: String) {
        self.area = area
        self.id = .section(section)
    }

    var body: some View {
        GeometryReader { geometry in
            let frame = geometry.frame(in: .named(area))
            Color.clear.preference(key: LibraryTopWork.self,
                value: frame.maxY > 0 ? LibraryTopWork.Marker(id: id, top: frame.minY) : nil)
        }
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }
}

private final class LibraryScrollPositions {
    private var ids: [LibraryScrollArea: LibraryScrollAnchor] = [:]
    private var owners: [LibraryScrollArea: UUID] = [:]

    var siteFavoriteID: String? {
        guard case .section(let id)? = ids[.siteFavorites] else { return nil }
        return id
    }

    func begin(_ area: LibraryScrollArea, owner: UUID, domains: [String]) -> LibraryScrollAnchor? {
        owners[area] = owner
        if area == .discovery, case .section(let id)? = ids[area], !domains.contains(id) {
            ids[area] = nil
        }
        return ids[area]
    }

    func remember(_ marker: LibraryTopWork.Marker, in area: LibraryScrollArea, owner: UUID) {
        guard owners[area] == owner else { return }
        // A row below the header must not hide history or queue controls on return.
        ids[area] = marker.top <= 24 ? marker.id : nil
    }

    func end(_ area: LibraryScrollArea, owner: UUID) {
        if owners[area] == owner { owners[area] = nil }
    }

    func clear() {
        ids.removeAll()
        owners.removeAll()
    }
}

// One window, one selected site. No returned works, account data or cursors
// survive a remount. The folder is revalidated before its first page loads.
@MainActor final class SiteShelfVisit: ObservableObject {
    let id = UUID()
    @Published private(set) var folder: String?
    fileprivate let positions = LibraryScrollPositions()

    func choose(_ id: String?) {
        guard folder != id else { return }
        positions.clear()
        folder = id
    }

    var previousWork: String? { positions.siteFavoriteID }

    func filterChanged() { positions.clear() }

    func reconcile(_ available: [String]) {
        if let folder, !available.contains(folder) { choose(nil) }
    }
}

private struct AvailableHomeDomains: PreferenceKey {
    static var defaultValue: [String] { [] }
    static func reduce(value: inout [String], nextValue: () -> [String]) {
        value.append(contentsOf: nextValue())
    }
}

private struct RestoreLibraryPosition: ViewModifier {
    let area: LibraryScrollArea
    let positions: LibraryScrollPositions
    let enabled: Bool
    @State private var owner = UUID()
    @State private var domains: [String] = []

    private var ready: Bool { enabled && (area != .discovery || !domains.isEmpty) }

    func body(content: Content) -> some View {
        ScrollViewReader { reader in
            content
                .coordinateSpace(name: area)
                .onPreferenceChange(AvailableHomeDomains.self) { values in
                    if area == .discovery { domains = values }
                }
                .task(id: ready) {
                    guard ready else { positions.end(area, owner: owner); return }
                    // Discovery builds its groups only after the local site list arrives.
                    switch positions.begin(area, owner: owner, domains: domains) {
                    case .work(let id)?: reader.scrollTo(id, anchor: .top)
                    case .section(let id)?: reader.scrollTo(id, anchor: .top)
                    case nil: break
                    }
                }
                .onPreferenceChange(LibraryTopWork.self) { marker in
                    if ready, let marker { positions.remember(marker, in: area, owner: owner) }
                }
                .onDisappear { positions.end(area, owner: owner) }
        }
    }
}

extension View {
    @MainActor func restoringSiteFavorites(_ visit: SiteShelfVisit, enabled: Bool) -> some View {
        modifier(RestoreLibraryPosition(area: .siteFavorites, positions: visit.positions, enabled: enabled))
    }
}

@MainActor private struct RecentChangeMenu: View {
    @ObservedObject var center: ParkToastCenter
    let session: ProgressSession
    let tr: (String) -> String

    var body: some View {
        if !center.recent.isEmpty {
            Menu {
                ForEach(center.recent) { change in
                    Button {
                        center.undoRecent(change.id, session: session, tr: tr)
                    } label: {
                        let action = tr(change.command)
                            .replacingOccurrences(of: "{title}", with: change.title)
                        Text(action + " · " + change.work.source)
                    }
                }
            } label: {
                Label(tr(center.recentTitle), systemImage: "arrow.uturn.backward")
            }
        }
    }
}

@MainActor private struct LibraryWindow: View {
    @Environment(\.windowToasts) private var toasts
    @ObservedObject var access: LibraryAccess
    @EnvironmentObject private var downloads: DownloadQueue
    @StateObject private var model = LibraryModel()
    @StateObject private var shelf = ShelfOptions()
    @StateObject private var shelfSource = ShelfSources()
    @StateObject private var downloadSelection = DownloadSelection()
    @Environment(\.colorScheme) private var scheme
    @State private var homeRefresh = 0
    @State private var savedRoutes: [Int: LibraryDestination] = [:]
    @State private var scrollPositions = LibraryScrollPositions()
    @State private var savedAnchors: [Int: NovelReaderAnchor] = [:]
    @State private var subscriptionParent: LibraryDestination?
    @State private var searchPresented = false
    @State private var settingsQuery = ""
    @FocusState private var settingsFocused: Bool
    @State private var interactionSources = Set<String>()
    @StateObject private var siteDisplayOrder = SiteDisplayOrder()
    @Binding var group: Int
    @State private var retry = 0
    @Binding var destination: LibraryDestination?
    @State private var novelAnchor: NovelReaderAnchor?
    @State private var expandedDownloads = Set<LibraryWorkID>()
    @State private var downloadMode = "list"
    @State private var hasGameDownloads = false
    @State private var importingComic = false
    @State private var savingDownloadMode = false
    @State private var downloadModeError = false
    @State private var showServiceSettings = false
    @State private var presentedHistory: HistoryShelf.Scope?
    @State private var selectedDomain: AppleCategoryOption?
    @State private var returnDomain: AppleCategoryOption?
    @State private var domainSite: String?
    @State private var historyReader: LibraryDestination?
    @State private var historyNovelAnchor: NovelReaderAnchor?
    @State private var showingComicExports = false
    @Environment(\.privacyObscured) private var obscured
    private let labels = librarySections
    private let symbols = ["safari", "heart", "arrow.down.circle", "person.crop.circle"]
    @Environment(\.sizeCategory) private var textSize
    @Environment(\.scenePhase) private var phase
    #if os(iOS)
    @Environment(\.horizontalSizeClass) private var horizontalSizeClass
    @Environment(\.verticalSizeClass) private var verticalSizeClass
    @ObservedObject private var notices = SubscriptionNotifications.shared
    @Environment(\.windowSceneIdentifier) private var sceneIdentifier
    private func openNotification() {
        guard phase == .active, !obscured, let sceneIdentifier, notices.take(scene: sceneIdentifier) else { return }
        // Use the same section switch as the sidebar, even for a deep link.
        // A repeated notification must not replace the route beneath it.
        choose(1)
        if case .subscriptions? = destination { return }
        subscriptionParent = access.privacy?.incognito == false ? destination : nil
        destination = .subscriptions
    }
    #endif

    private var destinationUsesNativeBar: Bool {
        switch destination {
        case .settings?, .manageSites?, .categories?, .rankings?:
            return true
        default:
            return false
        }
    }

    private var wideDetailCanvas: some View {
        GeometryReader { pane in
            detailCanvas(availableWidth: pane.size.width)
        }
    }

    @ViewBuilder private func detailCanvas(availableWidth: CGFloat) -> some View {
        // Measure the detail pane after the system sidebar has taken its share.
        let indexWidth: CGFloat = textSize.isAccessibilityCategory ? 360 : min(300, max(248, availableWidth * 0.34))
        let minimumDetail: CGFloat = textSize.isAccessibilityCategory ? 520 : 420
        if group == 3 && availableWidth >= indexWidth + minimumDetail + 1 {
            HStack(spacing: 0) {
                section(3).frame(width: indexWidth)
                Divider()
                Group {
                    if destination != nil {
                        detail(showBack: false, hideSettingsHeader: true)
                    } else {
                        AppleSettingsPanel(access: access, section: .appearance, session: model.session,
                                           backupStatus: access.backupStatus, hideHeader: true, back: {})
                    }
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            }
        } else if destination != nil {
            detail(showBack: true).frame(maxWidth: .infinity, maxHeight: .infinity)
        } else {
            section(group).frame(maxWidth: .infinity, maxHeight: .infinity)
        }
    }

    private var libraryLayout: some View {
        GeometryReader { geometry in
            let fitsColumns = geometry.size.width >= (textSize.isAccessibilityCategory ? 1024 : 740)
            #if os(iOS)
            // 展开和分屏会改变可用空间。横屏但高度紧凑的窗口仍用标签页。
            let wide = fitsColumns && horizontalSizeClass == .regular && verticalSizeClass != .compact
            #else
            let wide = fitsColumns
            #endif
            if wide {
                if #available(iOS 16.0, macOS 13.0, *) {
                    NavigationSplitView {
                        List(selection: Binding<Int?>(
                            get: { group },
                            set: { if let value = $0 { choose(value) } }
                        )) {
                            ForEach(labels.indices, id: \.self) { index in
                                rootLabel(index).tag(index)
                            }
                        }
                        .listStyle(.sidebar)
                        .navigationTitle(Text(verbatim: "HentaiPark"))
                        #if os(macOS)
                        .navigationSplitViewColumnWidth(min: 180, ideal: 210, max: 260)
                        #endif
                    } detail: {
                        wideDetailCanvas
                    }
                } else {
                    HStack(spacing: 0) {
                        List {
                            ForEach(labels.indices, id: \.self) { index in
                                Button { choose(index) } label: { rootLabel(index) }
                                    .accessibilityAddTraits(group == index ? [.isSelected] : [])
                            }
                        }.listStyle(.sidebar).frame(width: 190)
                        Divider()
                        wideDetailCanvas
                    }
                }
            } else { compact }
        }
    }

    #if os(macOS)
    private var windowActions: LibraryWindowActions {
        let inSearch = searchPresented
        let isCurrent = {
            !access.locked && !obscured && searchPresented == inSearch
                && presentedHistory == nil && historyReader == nil
                && !showServiceSettings && !showingComicExports && !importingComic
        }
        if inSearch {
            return LibraryWindowActions(navigate: nil, search: nil, refresh: nil,
                                        goBack: { if isCurrent() { searchPresented = false } },
                                        searchPanel: true, isCurrent: isCurrent)
        }
        return LibraryWindowActions(
            navigate: { if isCurrent() { choose($0) } },
            search: model.session == nil ? nil : { if isCurrent(), model.session != nil { searchPresented = true } },
            refresh: {
                guard isCurrent() else { return }
                if group == 0 { homeRefresh += 1 }
                else { retry += 1 }
            },
            goBack: destination == nil ? nil : { if isCurrent() { leaveChapter() } },
            searchPanel: false, isCurrent: isCurrent
        )
    }
    #endif

    var body: some View {
        libraryLayout
        .modifier(StartupUpdates(access: access, session: model.session, order: siteDisplayOrder))
        .environmentObject(siteDisplayOrder)
        #if os(macOS)
        .parkSheet(isPresented: $searchPresented) {
            if let session = model.session {
                AggregateSearchPage(session: session, locale: access.locale, incognito: access.privacy?.incognito == true,
                                    tr: access.tr, back: { searchPresented = false }, focusOnOpen: true)
                    .environment(\.librarySearchPanel, true)
                    .environmentObject(siteDisplayOrder)
                    .modifier(ParkToastHost(incognito: access.privacy?.incognito == true))
                    .frame(minWidth: 540, minHeight: 420)
            }
        }
        #endif
        .parkSheet(item: $presentedHistory, onDismiss: restoreDomain) { scope in
            if let session = model.session {
                HistoryShelf(session: session, model: model, locale: access.locale, incognito: access.privacy?.incognito == true, tr: access.tr, scope: scope, resume: { work,chapter in
                    historyNovelAnchor=nil
                    historyReader = work.source=="tavern-session" ? .tavernHistory(work.workId) : .chapter(ChapterKey(source:work.source,workId:work.workId,chapterId:chapter))
                })
                .parkSheetDetents(false)
                #if os(iOS)
                .parkFullScreenCover(isPresented:historyReaderPresented){detail(showBack:true,history:true)}
                #else
                .parkSheet(isPresented:historyReaderPresented){detail(showBack:true,history:true)}
                #endif
            }
        }
        .parkSheet(isPresented: $showServiceSettings) {
            if let session = model.session {
                TavernServicePage(session: session, library: InstalledSources.library, tr: access.tr)
                    .parkSheetDetents()
            }
        }
        .parkSheet(isPresented: $showingComicExports) {
            if let session = model.session {
                ComicExportShelf(jobs: downloads.exports, session: session, tr: access.tr)
                    .parkSheetDetents()
            }
        }
        .modifier(WindowLibraryRefresh(model: model, shelf: shelf, retry: retry))
        .onReceive(NotificationCenter.default.publisher(for: .parkSiteAccountChanged)) { event in
            guard let source = event.object as? String else { return }
            shelfSource.accountChanged(source)
            savedRoutes = savedRoutes.mapValues { $0.afterAccountChange(source) }
            subscriptionParent = subscriptionParent?.afterAccountChange(source)
        }
        .onChange(of: access.privacy?.incognito) { _ in
            switch destination {
            case .search(let domain, _)?:
                destination = .search(domain, LibrarySearchDraft())
            case .site(let site, let path)?:
                path.clear()
                destination = .site(site, LibraryDetailPath())
            case .work(_, let path)?: path.clear()
            default: break
            }
            savedRoutes.removeAll()
            savedAnchors.removeAll()
            subscriptionParent = nil
            scrollPositions.clear()
            shelfSource.select(nil)
            returnDomain = nil
            domainSite = nil
            shelf.finishSelection()
            downloadSelection.finish()
        }
        #if os(iOS)
        .onAppear { openNotification() }
        .onChange(of: notices.pending) { _ in openNotification() }
        .onChange(of: sceneIdentifier) { _ in openNotification() }
        .onChange(of: obscured) { _ in openNotification() }
        #endif
        .task(id: phase) {
            guard phase == .active else { return }
            #if os(iOS)
            openNotification()
            #endif
            guard let session = try? await ProgressSession.openApplicationLibrary() else { return }
            #if os(iOS)
            try? await notices.deliver(session)
            #endif
            await access.backupStatus.check(session)
            if let library = InstalledSources.library,
               let check = try? await session.checkFavorites(library, category: nil, force: false),
               (check.chapters ?? 0) > 0 { downloads.didEnqueue() }
            await session.close()
        }
        #if os(macOS)
        .focusedSceneValue(\.libraryActions, windowActions)
        #endif
    }

    init(access: LibraryAccess, group: Binding<Int>, destination: Binding<LibraryDestination?>) {
        self.access = access
        self._group = group
        self._destination = destination
    }

    private func choose(_ index: Int) {
        if index != group {
            searchPresented = false
            settingsQuery = ""
            if access.privacy?.incognito == false {
                savedRoutes[group] = destination
                savedAnchors[group] = novelAnchor
                if group == 0, let selectedDomain { returnDomain = selectedDomain }
                destination = savedRoutes.removeValue(forKey: index)
                novelAnchor = savedAnchors.removeValue(forKey: index)
            } else {
                // An inbound deep link can switch sections before onChange runs.
                shelfSource.select(nil)
                savedRoutes.removeAll()
                savedAnchors.removeAll()
                subscriptionParent = nil
                destination = nil
                novelAnchor = nil
                returnDomain = nil
                domainSite = nil
            }
            selectedDomain = nil
            group = index
            restoreDomain()
        }
    }

    private var selection: Binding<Int> { Binding(get: { group }, set: choose) }

    private func rootLabel(_ index: Int) -> some View {
        Label(access.tr(labels[index]), systemImage: symbols[index])
    }

    private var sectionPicker: some View {
        Picker(access.tr("书库"), selection: selection) {
            ForEach(labels.indices, id: \.self) { index in Text(access.tr(labels[index])).tag(index) }
        }.pickerStyle(.segmented).labelsHidden().padding()
    }

    @ViewBuilder private var compact: some View {
        #if os(iOS)
        if #available(iOS 16.0, *) {
            TabView(selection: selection) {
                ForEach(labels.indices, id: \.self) { index in
                    NavigationStack {
                        VStack(spacing: 0) { section(index) }
                            .frame(maxWidth: .infinity, maxHeight: .infinity)
                            .navigationBarTitleDisplayMode(.inline)
                            .toolbar(.hidden, for: .navigationBar)
                            .navigationDestination(isPresented: Binding(
                                get: { group == index && destination != nil },
                                set: { presented in if !presented && group == index { leaveChapter() } }
                            )) {
                                let nativeBar = destinationUsesNativeBar
                                detail(showBack: !nativeBar)
                                    .environment(\.parkUsesNativeNavBar, nativeBar)
                                    .toolbar(nativeBar ? .visible : .hidden, for: .navigationBar)
                                    .toolbar(.hidden, for: .tabBar)
                                    .background {
                                        if !nativeBar { ParkInteractivePopEnabler() }
                                    }
                            }
                    }
                    .tabItem { rootLabel(index) }.tag(index)
                }
            }
        } else {
            NavigationView {
                ZStack {
                    NavigationLink(isActive: Binding(
                        get: { destination != nil },
                        set: { presented in if !presented { leaveChapter() } }
                    )) {
                        if case .chapter? = destination {
                            detail(showBack: false).navigationBarHidden(false)
                        } else {
                            detail(showBack: true).navigationBarHidden(true)
                        }
                    } label: { EmptyView() }
                    .accessibilityHidden(true)
                    TabView(selection: selection) {
                        ForEach(labels.indices, id: \.self) { index in
                            // Keep one tab per section even when the loading state changes its child views.
                            VStack(spacing: 0) { section(index) }
                                .frame(maxWidth: .infinity, maxHeight: .infinity)
                                .tabItem { rootLabel(index) }.tag(index)
                        }
                    }
                }
                .navigationTitle(access.tr(labels[group]))
                .navigationBarTitleDisplayMode(.inline)
                .navigationBarHidden(true)
            }.navigationViewStyle(.stack)
        }
        #else
        if destination != nil { detail(showBack: true) }
        else { VStack(alignment: .leading) { sectionPicker; section(group) } }
        #endif
    }

    private func resumeCard(_ work: LibraryWork) -> some View {
        let width: CGFloat = textSize.isAccessibilityCategory ? 270 : 212
        let resume = work.historyChapter != nil && ["comic","novel","video","voice","bundle"].contains(work.media)
            && work.contentDomain != "live"
        let chooseChapter = !resume && work.downloaded && !work.invalidDownload && !work.chapters.isEmpty
            && ["comic","video","novel","bundle"].contains(work.media)
        let expanded = expandedDownloads.contains(work.libraryID)
        return VStack(alignment: .leading, spacing: 8) {
            Button {
                if resume, let chapter = work.historyChapter { open(work, chapter) }
                else if chooseChapter {
                    if expanded { expandedDownloads.remove(work.libraryID) } else { expandedDownloads.insert(work.libraryID) }
                } else { showDetails(work) }
            } label: {
                HStack(spacing: 10) {
                    if let session = model.session {
                        DownloadArtwork(session: session, work: work)
                            .frame(width: 48, height: 68)
                    }
                    VStack(alignment: .leading, spacing: 5) {
                        Text(work.title).font(.subheadline.weight(.medium))
                            .lineLimit(textSize.isAccessibilityCategory ? 3 : 2)
                        Label(access.tr(chooseChapter ? "下载的章节" : resume ? "继续看" : "作品详情"),
                              systemImage: chooseChapter ? (expanded ? "chevron.up" : "chevron.down") : resume ? "play.fill" : "chevron.forward")
                            .font(.caption).foregroundStyle(.secondary)
                    }.frame(maxWidth: .infinity, alignment: .leading)
                }.contentShape(Rectangle())
            }.accessibilityLabel(Text(work.title))
            if chooseChapter && expanded {
                ForEach(work.chapters, id: \.id) { chapter in
                    Button(chapter.title) { open(work, chapter.id) }.font(.subheadline)
                }
            }
        }
        .buttonStyle(.plain)
        .multilineTextAlignment(.leading)
        .frame(width: width, alignment: .leading)
        .padding(10)
        .parkSurfaceCard()
        .accessibilityElement(children: .contain)
        .modifier(HistoryRowMenu(enabled: true, work: work, session: model.session,
                                  offersInteractions: interactionSources.contains(work.source),
                                  tr: access.tr, detail: { showDetails(work) }))
    }

    private var discoveryHeader: some View {
        VStack(alignment: .leading, spacing: ParkGap.s) {
            if textSize.isAccessibilityCategory {
                Text(verbatim: "HentaiPark").font(.title2.bold()).accessibilityAddTraits(.isHeader)
            }
            HStack(spacing: 0) {
                if !textSize.isAccessibilityCategory {
                    Text(verbatim: "HentaiPark").font(.title2.bold()).lineLimit(1).layoutPriority(1)
                        .accessibilityAddTraits(.isHeader)
                }
                Spacer(minLength: 0)
                Button { destination = .search(nil, LibrarySearchDraft()) } label: {
                    Label(access.tr("搜索"), systemImage: "magnifyingglass").labelStyle(.iconOnly)
                }.buttonStyle(ParkCircleGlassButtonStyle())
                Button { destination = .subscriptions } label: {
                    Label(access.tr("订阅"), systemImage: "bell").labelStyle(.iconOnly)
                }.buttonStyle(ParkCircleGlassButtonStyle())
                Menu {
                    Button { destination = .manageSites } label: {
                        Label(access.tr("站点管理"), systemImage: "slider.horizontal.3")
                    }.accessibilityIdentifier("home-manage-sites")
                    Button { destination = .rankings } label: { Label(access.tr("排行榜"), systemImage: "chart.bar") }
                    Button { destination = .reverseImage } label: { Label(access.tr("图片反搜"), systemImage: "photo") }
                        .accessibilityIdentifier("reverse-image")
                    Button { destination = .sites } label: { Label(access.tr("全部站点"), systemImage: "square.grid.2x2") }
                    Button { presentedHistory = .all } label: { Label(access.tr("浏览历史"), systemImage: "clock") }
                    Button { homeRefresh += 1 } label: { Label(access.tr("刷新"), systemImage: "arrow.clockwise") }
                } label: {
                    Label(access.tr("更多"), systemImage: "ellipsis").labelStyle(.iconOnly)
                }.buttonStyle(ParkCircleGlassButtonStyle())
            }
            .parkGlassGroup(spacing: 0)
        }.padding(.top, ParkGap.s)
    }

    @ViewBuilder private func profileRow(icon: String, title: String, subtitle: String, selected: Bool = false, action: @escaping () -> Void) -> some View {
        Button {
            ParkHaptics.light()
            action()
        } label: {
            HStack(spacing: 12) {
                ParkSettingsIconBadge(systemName: icon)
                VStack(alignment: .leading, spacing: 2) {
                    Text(access.tr(title)).font(.body.weight(selected ? .semibold : .medium))
                        .foregroundStyle(selected ? Color.accentColor : Color.primary)
                    Text(subtitle).font(.caption).foregroundStyle(.secondary).lineLimit(textSize.isAccessibilityCategory ? nil : 2)
                }
                Spacer()
                Image(systemName: "chevron.right").font(.caption.weight(.semibold)).foregroundStyle(.tertiary)
            }
            .padding(.vertical, 2)
            .contentShape(Rectangle())
        }.buttonStyle(.plain)
        .background(LibraryRowMarker(area: .profile, section: title))
        .id(title)
    }

    private func isSettingsSelected(_ section: AppleSettingsSection) -> Bool {
        if case .settings(let current)? = destination { return current == section }
        return false
    }

    private struct ProfileItem: Identifiable {
        let category: String
        let icon: String
        let title: String
        let subtitle: String
        let selected: Bool
        let open: () -> Void
        var id: String { title }
    }

    private var profileItems: [ProfileItem] {
        var items = [ProfileItem]()
        func add(_ category: String, _ icon: String, _ title: String, _ summary: String,
                 labels: [String] = [], open: @escaping () -> Void) {
            guard let subtitle = settingsMatch(settingsQuery, category: category, title: title, summary: summary,
                                               labels: labels, access: access) else { return }
            items.append(ProfileItem(category: category, icon: icon, title: title, subtitle: subtitle, selected: false, open: open))
        }
        add("", "clock.arrow.circlepath", "浏览历史", "查看最近看过的作品并继续播放") { presentedHistory = .all }
        for section in AppleSettingsSection.allCases {
            if section == .storage {
                add("数据", "slider.horizontal.3", "站点", "启用、排序、测速与添加站点",
                    labels: ["站点管理", "检测可用性", "测速并自动排序", "添加站点"]) { destination = .manageSites }
            }
            if let subtitle = section.match(settingsQuery, access: access) {
                items.append(ProfileItem(category: section.category, icon: section.symbol, title: section.title,
                                         subtitle: subtitle, selected: isSettingsSelected(section)) {
                    destination = .settings(section)
                })
            }
            if section == .searchTranslation {
                if model.session != nil {
                    add("使用", "sparkles", "AI 服务设置", "酒馆",
                        labels: ["接口地址", "模型名称", "API 密钥", "系统 Prompt", "温度", "最大输出 Token 数",
                                 "上下文 Token 数", "获取模型"]) { showServiceSettings = true }
                }
                add("使用", "person.text.rectangle", "角色卡与世界书", "本地酒馆角色与世界书管理") { destination = .localTavern }
            }
        }
        return items
    }

    @ViewBuilder private func section(_ index: Int) -> some View {
        if index == 3 {
            let items = profileItems
            VStack(alignment: .leading, spacing: 0) {
                Text(access.tr("我的")).font(.largeTitle.bold())
                    .accessibilityAddTraits(.isHeader)
                    .padding(.horizontal, 20)
                    .padding(.top, 10)
                    .padding(.bottom, 6)
                ParkSearchCapsule(text: $settingsQuery, placeholder: access.tr("搜索设置"), clearLabel: access.tr("清空"),
                                  focus: $settingsFocused) {}
                    .padding(.horizontal, 16)
                    .padding(.bottom, 8)
                    .onChange(of: group) { _ in settingsFocused = false }

                List {
                    if items.isEmpty { Text(access.tr("没有结果")).foregroundStyle(.secondary) }
                    ForEach(["", "使用", "连接与隐私", "数据"], id: \.self) { category in
                        let rows = items.filter { $0.category == category }
                        if !rows.isEmpty {
                            Section {
                                ForEach(rows) { row in
                                    profileRow(icon: row.icon, title: row.title, subtitle: row.subtitle, selected: row.selected) {
                                        settingsFocused = false
                                        row.open()
                                    }
                                }
                            } header: {
                                if !category.isEmpty { Text(access.tr(category)) }
                            }
                        }
                    }
                }
                #if os(iOS)
                .listStyle(.insetGrouped)
                #else
                .listStyle(.inset)
                #endif
                .modifier(RestoreLibraryPosition(area: .profile, positions: scrollPositions,
                    enabled: access.privacy?.incognito == false))
            }
            .parkPageSurface()
        } else if model.failed {
            VStack(spacing: 12) {
                Text(access.tr("加载失败"))
                Button(access.tr("重试")) { retry += 1 }.buttonStyle(ParkGlassPillButtonStyle())
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .parkPageSurface()
        } else if index == 0, let rows = model.works {
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    discoveryHeader
                    let recent = rows.filter { $0.historyMs != nil && !model.hiddenHistory.contains($0.libraryID) }
                    if !recent.isEmpty {
                        Button { presentedHistory = .all } label: {
                            Label(access.tr("继续看"), systemImage: "clock").font(.headline)
                        }.buttonStyle(.plain)
                        ScrollView(.horizontal, showsIndicators: false) {
                            LazyHStack(alignment: .top, spacing: ParkGap.s) {
                                ForEach(recent, id: \.libraryID) { work in
                                    resumeCard(work)
                                }
                            }
                        }
                    }
                    if let session = model.session, let library = InstalledSources.library {
                        HomeSiteGroups(session: session, library: library, interests: access.privacy?.homeCategories ?? [],
                            locale: access.locale, incognito: access.privacy?.incognito == true, revision: homeRefresh, tr: access.tr,
                            selectedDomain: $selectedDomain, returnDomain: $returnDomain, domainSite: $domainSite,
                            history: { presentedHistory = .domain($0) }, search: { destination = .search($0, LibrarySearchDraft()) },
                            references: { destination = .references($0, $1) },
                            capabilities: { interactionSources = Set($0.filter(\.interaction).map(\.key)) }) { destination = .site($0, LibraryDetailPath()) }
                    }
                }
                .padding(.horizontal, 16)
                .padding(.bottom, 24)
            }
            .modifier(RestoreLibraryPosition(area: .discovery, positions: scrollPositions,
                enabled: access.privacy?.incognito == false))
            .modifier(HomeShelfViewport())
            .modifier(HomeRefresh(enabled: true, refresh: { homeRefresh += 1 }))
            .parkPageSurface()
        } else if let rows = model.works {
            let filtered = index == 1 ? shelf.rows(rows) : downloadSelection.rows(rows)
            let damaged = index == 2 && (downloadSelection.status == nil || downloadSelection.status == 4)
                ? rows.filter(\.invalidDownload) : []
            VStack(alignment: .leading, spacing: 0) {
                if index == 1 && !shelf.selecting {
                    HStack(spacing: 12) {
                        VStack(spacing: 4) {
                            Text(access.tr("收藏")).font(.title2.bold())
                            Capsule().fill(Color.accentColor).frame(width: 24, height: 3)
                        }
                        Button { destination = .updates(shelf.category) } label: {
                            Text(access.tr("更新")).font(.title3.weight(.medium)).foregroundStyle(.secondary)
                                .frame(minHeight: 44).contentShape(Rectangle())
                        }.buttonStyle(.plain)
                        Spacer()
                        Button { destination = .authorPlaylists } label: {
                            Image(systemName: "play.square.stack")
                        }
                        .buttonStyle(ParkGlassPillButtonStyle())
                        .accessibilityLabel(access.tr("播放列表"))
                        .accessibilityIdentifier("saved-author-playlists")
                        Menu {
                            Button { destination = .subscriptions } label: { Label(access.tr("订阅更新"), systemImage: "bell") }
                            Button { destination = .categories } label: { Label(access.tr("管理分类"), systemImage: "folder") }
                            if access.privacy?.incognito == false, let toasts, let session = model.session {
                                RecentChangeMenu(center: toasts, session: session, tr: access.tr)
                            }
                        } label: {
                            Image(systemName: "ellipsis")
                        }.buttonStyle(ParkGlassPillButtonStyle())
                            .accessibilityLabel(access.tr("更多"))
                    }
                    .parkGlassGroup(spacing: 12)
                    .padding(.horizontal, 16)
                    .padding(.top, 10)
                    .padding(.bottom, 8)
                }
                if index == 1, let session = model.session {
                    ShelfControls(options: shelf, origin: shelfSource, session: session, visible: filtered,
                        sources: Array(Set(rows.filter(\.favorite).map(\.source))).sorted(),
                        incognito: access.privacy?.incognito == true, tr: access.tr,
                        locale: access.locale)
                        .padding(.vertical, ParkGap.s)
                } else if index == 2, let session = model.session {
                    DownloadControls(selection: downloadSelection, works: filtered, allWorks: rows,
                                     hasGameDownloads: hasGameDownloads, showImport: $importingComic,
                                     untypedSources: Set(rows.filter { $0.downloaded && !$0.invalidDownload && $0.itemKind == nil }.map(\.source)),
                                     session: session, tr: access.tr, incognito: access.privacy?.incognito == true, showExports: { showingComicExports = true },
                                     manageCategories: { destination = .categories }, recordings: { destination = .recordings }) {
                        Button {
                            guard !savingDownloadMode else { return }
                            let next = downloadMode == "grid" ? "list" : "grid"
                            savingDownloadMode = true
                            Task {
                                defer { savingDownloadMode = false }
                                do { try await session.setDownloadDisplayMode(next); downloadMode = next; downloadModeError = false }
                                catch { downloadModeError = true }
                            }
                        } label: {
                            Label(access.tr(downloadMode == "grid" ? "列表" : "网格"), systemImage: downloadMode == "grid" ? "list.bullet" : "square.grid.2x2").labelStyle(.iconOnly)
                        }
                        .buttonStyle(ParkCircleGlassButtonStyle())
                        .allowsHitTesting(!savingDownloadMode)
                        .task(id: retry) {
                            do { let mode = try await session.downloadDisplayMode(); try Task.checkCancellation(); if !savingDownloadMode { downloadMode = mode; downloadModeError = false } }
                            catch is CancellationError { } catch { downloadModeError = true }
                        }
                    }
                }
                if index == 1 {
                    GeometryReader { proxy in
                        ZStack(alignment: .topLeading) {
                            ScrollView {
                                if filtered.isEmpty {
                                    let hasFavorites = rows.contains { $0.favorite }
                                    ParkEmptyStateView(
                                        icon: "bookmark",
                                        title: access.tr(hasFavorites ? "没有符合条件的作品" : "还没有收藏"),
                                        subtitle: access.tr(hasFavorites ? "调整搜索或筛选条件试试" : "在作品详情页点“收藏”，作品就会出现在这里")
                                    )
                                    if !hasFavorites {
                                        Button(access.tr("发现")) { choose(0) }
                                            .buttonStyle(ParkPrimaryPillButtonStyle())
                                    }
                                } else if let session = model.session {
                                    ShelfWorkGrid(options: shelf, works: filtered, session: session, locale: access.locale, tr: access.tr,
                                        details: showDetails, open: open)
                                        .disabled(shelf.editingSelection)
                                        .padding(.vertical, ParkGap.s)
                                }
                            }
                            .modifier(RestoreLibraryPosition(area: .favorites, positions: scrollPositions,
                                enabled: access.privacy?.incognito == false && shelfSource.site == nil))
                            .parkPageSurface()
                            .opacity(shelfSource.site == nil ? 1 : 0)
                            .allowsHitTesting(shelfSource.site == nil)
                            .accessibilityHidden(shelfSource.site != nil)
                            if let site = shelfSource.site, let library = InstalledSources.library, let session = model.session {
                                SiteFavoritesShelf(session: session, library: library, site: site, locale: access.locale,
                                    incognito: access.privacy?.incognito == true, tr: access.tr, options: shelf,
                                    origin: shelfSource, visit: shelfSource.visit, width: proxy.size.width)
                                    .id(shelfSource.visit.id)
                            }
                        }
                    }
                    .task(id: shelfSource.revision) {
                        if let library = InstalledSources.library, let session = model.session {
                            await shelfSource.load(session, library: library)
                        }
                    }
                    .onReceive(NotificationCenter.default.publisher(for: .parkHomeSiteVisibilityChanged)) { _ in
                        shelfSource.select(nil)
                        shelfSource.revision += 1
                    }
                    .onReceive(NotificationCenter.default.publisher(for: .parkSiteOrderChanged)) { _ in
                        shelfSource.revision += 1
                    }
                } else if index == 2 && downloadMode == "grid", let session = model.session {
                    ScrollView {
                        VStack(alignment: .leading, spacing: 12) {
                            if downloadModeError { Button(access.tr("重试")) { retry += 1 } }
                            ForEach(damaged, id: \.libraryID) { work in
                                InvalidDownloadRow(work: work, session: session, tr: access.tr)
                            }
                            if downloads.failed {
                                Text(access.tr("下载失败"))
                                Button(access.tr("重试")) { downloads.refresh(); retry += 1 }
                            }
                            GameQueueRows(session: session, media: downloadSelection.kind, status: downloadSelection.status,
                                          showEmpty: filtered.isEmpty && damaged.isEmpty,
                                          hasOtherDownloads: rows.contains { $0.downloaded || $0.invalidDownload },
                                          onQueueChange: { hasGameDownloads = $0 }, importComic: { importingComic = true },
                                          tr: access.tr)
                            LazyVGrid(columns: [GridItem(.adaptive(minimum: textSize.isAccessibilityCategory ? 220 : 145), alignment: .topLeading)], alignment: .leading, spacing: 16) {
                                downloadRows(filtered, session: session)
                            }
                        }
                        .padding(.horizontal, ParkGap.page)
                        .padding(.vertical, ParkGap.s)
                    }
                    .modifier(RestoreLibraryPosition(area: .downloads, positions: scrollPositions,
                        enabled: access.privacy?.incognito == false))
                    .parkPageSurface()
                } else {
                    List {
                        if index == 2, let session = model.session {
                            if downloadModeError { Button(access.tr("重试")) { retry += 1 } }
                            ForEach(damaged, id: \.libraryID) { work in
                                InvalidDownloadRow(work: work, session: session, tr: access.tr)
                            }
                        }
                        if index == 2 && downloads.failed {
                            Text(access.tr("下载失败"))
                            Button(access.tr("重试")) { downloads.refresh(); retry += 1 }
                        }
                        Section {
                            if index == 2, let session = model.session {
                                GameQueueRows(session: session, media: downloadSelection.kind, status: downloadSelection.status,
                                              showEmpty: filtered.isEmpty && damaged.isEmpty,
                                              hasOtherDownloads: rows.contains { $0.downloaded || $0.invalidDownload },
                                              onQueueChange: { hasGameDownloads = $0 }, importComic: { importingComic = true },
                                              tr: access.tr)
                                downloadRows(filtered, session: session)
                            }
                        }
                    }
                    .modifier(RestoreLibraryPosition(area: .downloads, positions: scrollPositions,
                        enabled: access.privacy?.incognito == false))
                    .parkPageSurface()
                }
            }
            .parkPageSurface()
        } else { ProgressView().frame(maxWidth: .infinity, maxHeight: .infinity).parkPageSurface() }
    }


    @ViewBuilder private func downloadRows(_ works: [LibraryWork], session: ProgressSession) -> some View {
        ForEach(works, id: \.libraryID) { work in
            let grid = downloadMode == "grid"
            let selected = downloadSelection.selected.contains(work.libraryID)
            let readable = work.pendingDeletion == nil && work.downloadStatus == 3 && ["comic","novel","video","bundle"].contains(work.media)
            let hasDetail = work.source != "local" && work.media != "bundle"
            let ids = work.chapters.map(\.id)
            let coverAction = DownloadTileAction.resolve(cover: true, canShowDetail: hasDetail, canRead: readable, saved: work.historyChapter, chapters: ids)
            let titleAction = DownloadTileAction.resolve(cover: false, canShowDetail: hasDetail, canRead: readable, saved: work.historyChapter, chapters: ids)
            VStack(alignment: .leading, spacing: 8) {
                if downloadSelection.selecting {
                    Button {
                        if selected { downloadSelection.selected.remove(work.libraryID) } else { downloadSelection.selected.insert(work.libraryID) }
                    } label: {
                        let cover = DownloadArtwork(session: session, work: work)
                            .frame(width: grid ? nil : 52, height: grid ? 114 : 62)
                            .frame(maxWidth: grid ? .infinity : nil)
                            .overlay(alignment: .topLeading) { ParkCoverSelection(selected: selected).padding(4) }
                        let name = VStack(alignment: .leading, spacing: 4) {
                            LibraryTitle(work: work, session: session, locale: access.locale)
                                .font(.subheadline.weight(.medium)).lineLimit(textSize.isAccessibilityCategory ? nil : 3)
                            Text(work.source).font(.caption).foregroundStyle(.secondary)
                        }.frame(maxWidth: .infinity, alignment: .leading)
                        if grid { VStack(alignment: .leading) { cover; name } }
                        else { HStack(spacing: 10) { cover; name } }
                    }
                    .buttonStyle(.plain)
                    .disabled(work.pendingDeletion != nil || downloadSelection.busy)
                    .accessibilityLabel(Text(work.title + " · " + work.source))
                    .accessibilityAddTraits(selected ? [.isSelected] : [])
                } else {
                    let cover = Button {
                        followDownloadAction(coverAction, work: work)
                    } label: {
                        DownloadArtwork(session: session, work: work)
                            .frame(width: grid ? nil : 52, height: grid ? 114 : 62)
                            .frame(maxWidth: grid ? .infinity : nil).contentShape(Rectangle())
                    }.buttonStyle(.borderless).disabled(coverAction == .unavailable)
                        .accessibilityLabel(Text(access.tr(coverAction == .details ? "作品详情" : "继续阅读") + " " + work.title))
                        .accessibilityIdentifier("download-cover:" + work.source + ":" + work.workId)
                    let name = LibraryTitle(work: work, session: session, locale: access.locale).font(.subheadline.weight(.medium))
                        .multilineTextAlignment(.leading).lineLimit(textSize.isAccessibilityCategory ? nil : 3)
                        .frame(maxWidth: .infinity, alignment: .leading)
                    let title = Group {
                        if titleAction == .unavailable { name }
                        else {
                            Button { followDownloadAction(titleAction, work: work) } label: { name.contentShape(Rectangle()) }
                                .buttonStyle(.plain).accessibilityLabel(Text(work.title))
                        }
                    }
                    if grid { cover; title } else { HStack(alignment: .center, spacing: 10) { cover; title } }
                    if !work.chapters.isEmpty { chapterDisclosure(work, session: session) }
                    downloadActions(work, session: session)
                }
            }.frame(maxWidth: .infinity, alignment: .leading).contentShape(Rectangle())
             .accessibilityElement(children: .contain)
             .background(LibraryRowMarker(area: .downloads, id: work.libraryID))
             .modifier(DownloadSelectionGesture(grid: grid, work: work, selection: downloadSelection, tr: access.tr))
             .swipeActions(edge: .trailing, allowsFullSwipe: false) {
                 if !grid && !downloadSelection.selecting, let state = work.downloadStatus, state != 3,
                    !work.invalidDownload, work.pendingDeletion == nil {
                     let resume = state == 2 || state == 4
                     Button {
                         Task { await downloads.toggle(work, resume: resume, fallback: session) }
                     } label: {
                         Label(access.tr(resume ? (state == 4 ? "重试" : "继续") : "暂停"),
                               systemImage: resume ? "play.fill" : "pause.fill")
                     }
                     .tint(.accentColor)
                 }
             }
        }
    }

    private func followDownloadAction(_ action: DownloadTileAction, work: LibraryWork) {
        guard !downloadSelection.selecting else { return }
        switch action {
        case .resume(let chapter): open(work, chapter)
        case .details: showDetails(work)
        case .unavailable: break
        }
    }

    @ViewBuilder private func chapterDisclosure(_ work: LibraryWork, session: ProgressSession) -> some View {
        let expanded = expandedDownloads.contains(work.libraryID)
        Button {
            if expanded { expandedDownloads.remove(work.libraryID) } else { expandedDownloads.insert(work.libraryID) }
        } label: {
            HStack {
                Text(access.tr("下载的章节"))
                Spacer()
                Image(systemName: expanded ? "chevron.down" : "chevron.forward").accessibilityHidden(true)
            }.contentShape(Rectangle())
        }.buttonStyle(.plain).accessibilityHint(Text(access.tr(expanded ? "收起" : "展开")))
        if expanded {
            ForEach(work.chapters, id: \.id) { chapter in Button(chapter.title) { open(work, chapter.id) }.buttonStyle(.borderless) }
            if work.media == "comic" { ComicExportActions(jobs: downloads.exports, work: work, session: session, tr: access.tr) }
        }
    }

    @ViewBuilder private func downloadActions(_ work: LibraryWork, session: ProgressSession) -> some View {
        if work.downloaded, !work.invalidDownload {
            HStack(spacing: 12) {
                if work.pendingDeletion == nil { DownloadCategoryButton(work: work, session: session, tr: access.tr) }
                Spacer(minLength: 0)
                DownloadRemovalMenu(work: work, session: session, tr: access.tr)
            }.font(.subheadline)
        }
        if let state = work.downloadStatus, state != 3, !work.invalidDownload, work.pendingDeletion == nil {
            let resume = state == 2 || state == 4
            HStack {
                DownloadTransferProgress(session: session, work: work, state: state,
                    label: access.tr(state == 4 ? "下载失败" : state == 2 ? "已暂停" : state == 1 ? "下载中" : "等待下载"))
                    .id(state)
                Spacer()
                Button(access.tr(resume ? (state == 4 ? "重试" : "继续") : "暂停")) {
                    Task { await downloads.toggle(work, resume: resume, fallback: session) }
                }.buttonStyle(.borderless).accessibilityHint(Text(work.title))
                 .accessibilityIdentifier("download-toggle:" + work.source + ":" + work.workId)
            }
        }
    }
    @ViewBuilder private func detail(showBack: Bool, history: Bool = false, hideSettingsHeader: Bool = false) -> some View {
        let route = history ? $historyReader : $destination
        let back: () -> Void = history ? {
            refreshAfterReading(historyReader)
            historyReader = nil
            historyNovelAnchor = nil
        } : leaveChapter
        let anchor = history ? $historyNovelAnchor : $novelAnchor
        if case .categories? = route.wrappedValue, let session = model.session {
            ShelfCategoryManager(session: session, tr: access.tr, back: back)
        } else if case .updates(let scope)? = route.wrappedValue, let session = model.session {
            FavoriteUpdatesPage(session: session, locale: access.locale, incognito: access.privacy?.incognito == true,
                                tr: access.tr, back: back, category: scope).id(scope)
        } else if case .subscriptions? = route.wrappedValue, let session = model.session {
            SubscriptionPage(session: session, locale: access.locale, incognito: access.privacy?.incognito == true, tr: access.tr, back: back)
        } else if case .rankings? = route.wrappedValue, let session = model.session {
            ChartPage(session: session, locale: access.locale, incognito: access.privacy?.incognito == true, tr: access.tr, back: back)
        } else if case .search(let domain, let draft)? = route.wrappedValue, let session = model.session {
            AggregateSearchPage(session: session, locale: access.locale, incognito: access.privacy?.incognito == true,
                                tr: access.tr, back: back, category: domain,
                                libraryDraft: access.privacy?.incognito == false ? draft : nil)
                .id(ObjectIdentifier(draft))
        } else if case .reverseImage? = route.wrappedValue, let session = model.session, let library = InstalledSources.library {
            ReverseImagePage(session: session, library: library, locale: access.locale,
                             incognito: access.privacy?.incognito == true, tr: access.tr, back: back)
        } else if case .authorPlaylists? = route.wrappedValue, let session = model.session, let library = InstalledSources.library {
            SavedAuthorVideoLists(session: session, library: library, incognito: access.privacy?.incognito == true, tr: access.tr, back: back)
        } else if case .recordings? = route.wrappedValue, let session = model.session {
            BroadcastRecordings(session: session, tr: access.tr, back: back)
        } else if case .localTavern? = route.wrappedValue, let session = model.session {
            TavernLibraryPage(session: session, incognito: access.privacy?.incognito == true, tr: access.tr, back: back)
        } else if case .settings(let section)? = route.wrappedValue {
            if section == .filter, let session = model.session {
                AppleContentRulePage(session: session, tr: access.tr, back: back, hideHeader: hideSettingsHeader)
            } else {
                AppleSettingsPanel(access: access, section: section, session: model.session,
                                   backupStatus: access.backupStatus, hideHeader: hideSettingsHeader, back: back)
            }
        } else if case .references(let domain, let sources)? = route.wrappedValue, let session = model.session,
                  let library = InstalledSources.library {
            ReferenceDirectory(session: session, library: library, domain: domain, sites: sources, locale: access.locale,
                incognito: access.privacy?.incognito == true, tr: access.tr, back: back)
        } else if case .sites? = route.wrappedValue, let session = model.session {
            SourceDirectory(session:session, locale:access.locale, incognito:access.privacy?.incognito==true, tr:access.tr, close:back)
        } else if case .manageSites? = route.wrappedValue, let session = model.session, let library = InstalledSources.library {
            SiteOrderView(session: session, library: library, locale: access.locale, tr: access.tr, back: back)
        } else if case .site(let site, let path)? = route.wrappedValue, let session = model.session, let library = InstalledSources.library {
            SourceResults(session: session, library: library, site: site, locale: access.locale,
                incognito: access.privacy?.incognito == true, tr: access.tr,
                libraryPath: access.privacy?.incognito == false ? path : nil, close: back).id(ObjectIdentifier(path))
        } else if case .tavernHistory(let sessionID)? = route.wrappedValue,let session=model.session{
            TavernSessionsPage(session:session,incognito:access.privacy?.incognito==true,tr:access.tr,close:back,initialSessionID:sessionID).id(sessionID)
        } else if case .work(let onlineWork, let path)? = route.wrappedValue, let session = model.session {
            StoredSiteDetails(session: session, source: onlineWork.source, workId: onlineWork.workId, title: onlineWork.title,
                locale: access.locale, incognito: access.privacy?.incognito == true, tr: access.tr,
                libraryPath: access.privacy?.incognito == false ? path : nil, back: back).id(ObjectIdentifier(path))
        } else if case .chapter(let key)? = route.wrappedValue, let session = model.session, let work = model.works?.first(where: {
            $0.source == key.source && $0.workId == key.workId
        }) {
            let offline = work.media != "voice" && !work.invalidDownload && work.chapters.contains { $0.id == key.chapterId } && work.downloaded
            let online = offline ? nil : InstalledSources.library
            if work.media == "bundle" {
                BundleReaderPage(session: session, work: work, chapter: key.chapterId, incognito: access.privacy?.incognito == true,
                    tr: access.tr, back: back).id(key)
            } else if !offline && online==nil {
                Text(access.tr("站点加载失败，请重试"))
            } else if work.media == "novel" {
                NovelReader(session: session, key: key, work: work, incognito: access.privacy?.incognito == true,
                             locale: access.locale, showBack: showBack, tr: access.tr, back: back, library:online,
                             changeChapter: { route.wrappedValue = .chapter($0) }, navigationAnchor: anchor).id(key)
            } else if work.media == "voice", let online {
                StoredVoiceReader(session: session, library: online, key: key,
                    title: work.chapters.first { $0.id == key.chapterId }?.title ?? work.title, workTitle:work.title,
                    incognito: access.privacy?.incognito == true, showBack: showBack,
                    tr: access.tr, back: back).id(key)
            } else if work.media == "video" {
                MovieReader(key: key, title: work.chapters.first(where: { $0.id == key.chapterId })?.title ?? work.title,
                             incognito: access.privacy?.incognito == true, showBack: showBack, tr: access.tr, back: back, library: online,
                             isLive: work.contentDomain == "live",
                             episodes: work.contentDomain == "live" ? [] : work.chapters,
                             verticalEpisodes: work.contentDomain == "aiDrama",
                             selectEpisode: { route.wrappedValue = .chapter($0) })
                    .id(MovieReader.identity(key, sequence: work.contentDomain != "live"))
            } else {
                PageReader(incognito:access.privacy?.incognito==true,tr:access.tr,session:session,key:key,work:work,showBack:showBack,back:back,library:online,changeChapter: { route.wrappedValue = .chapter($0) }).id(key)
            }
        } else if route.wrappedValue != nil {
            VStack {
                Button(access.tr("返回"), action: back)
                if model.session == nil && !model.failed {
                    ParkPageLoading()
                } else {
                    Text(access.tr("加载失败"))
                    Button(access.tr("重试")) { retry += 1 }
                }
            }
        } else { Text(access.tr("选择作品")).foregroundColor(.secondary) }
    }

    private var historyReaderPresented:Binding<Bool> {
        Binding(get:{historyReader != nil},set:{shown in if !shown{historyReader=nil;historyNovelAnchor=nil}})
    }
    private func refreshAfterReading(_ previous: LibraryDestination?) {
        switch previous {
        case .chapter(let key)?:
            model.invalidate([LibraryWorkID(source: key.source, work: key.workId)], history: true)
        case .work(let work, _)?:
            model.invalidate([work.libraryID], history: true)
        case .tavernHistory(let id)?:
            model.invalidate([LibraryWorkID(source: "tavern-session", work: id)], history: true)
        case nil: break
        default: retry += 1
        }
    }

    private func restoreDomain() {
        guard group == 0, destination == nil, let domain = returnDomain else { return }
        returnDomain = nil
        selectedDomain = domain
    }

    private func leaveChapter() {
        refreshAfterReading(destination)
        if group == 1, case .subscriptions? = destination, let parent = subscriptionParent {
            subscriptionParent = nil
            destination = parent
            return
        }
        destination = nil
        novelAnchor = nil
        restoreDomain()
    }

    private func showDetails(_ work:LibraryWork){
        destination = work.source == "tavern-session" ? .tavernHistory(work.workId) : .work(work, LibraryDetailPath())
    }
    private func open(_ work: LibraryWork, _ chapter: String) {
        if work.source=="tavern-session"{destination = .tavernHistory(work.workId);return}
        destination = .chapter(ChapterKey(source: work.source, workId: work.workId, chapterId: chapter))
    }
}

#if os(iOS)
@MainActor private struct ReaderHardwareKeys: UIViewRepresentable {
    let rtl: Bool
    let vertical: Bool
    let showsPageButtons: Bool
    let canAdvance: (Int32) -> Bool
    let advance: (Int32) -> Void

    func makeUIView(context: Context) -> Target { Target() }

    func updateUIView(_ target: Target, context: Context) {
        let horizontal: Int32 = rtl ? 1 : -1
        var steps = [UIKeyCommand.inputLeftArrow: horizontal, UIKeyCommand.inputRightArrow: -horizontal]
        if !showsPageButtons {
            steps[UIKeyCommand.inputPageUp] = -1
            steps[UIKeyCommand.inputPageDown] = 1
        }
        if vertical {
            steps[UIKeyCommand.inputUpArrow] = -1
            steps[UIKeyCommand.inputDownArrow] = 1
        }
        target.advance = advance
        target.updateCommands(steps.filter { canAdvance($0.value) })
    }

    static func dismantleUIView(_ target: Target, coordinator: ()) { target.detach() }

    final class Target: UIView {
        private var steps: [String: Int32] = [:]
        private weak var owner: UIViewController?
        private var commands: [UIKeyCommand] = []
        private let identifier = UUID().uuidString
        var advance: ((Int32) -> Void)?
        override func hitTest(_ point: CGPoint, with event: UIEvent?) -> UIView? { nil }

        func updateCommands(_ values: [String: Int32]) {
            guard values != steps || owner == nil else { return }
            steps = values
            install()
        }

        override func didMoveToWindow() {
            super.didMoveToWindow()
            install()
        }

        private func install() {
            detach()
            guard let window, !steps.isEmpty else { return }
            var responder = next
            while let current = responder, !(current is UIViewController) { responder = current.next }
            guard let controller = responder as? UIViewController else { return }
            owner = controller
            NotificationCenter.default.addObserver(self, selector: #selector(turn(_:)),
                                                  name: .parkReaderHardwareKey, object: window)
            for key in steps.keys.sorted() {
                let command = UIKeyCommand(title: "", action: #selector(UIWindow.parkReaderTurn(_:)),
                                           input: key, modifierFlags: [], propertyList: identifier)
                command.wantsPriorityOverSystemBehavior = true
                command.allowsAutomaticMirroring = false
                controller.addKeyCommand(command)
                commands.append(command)
            }
        }

        func detach() {
            NotificationCenter.default.removeObserver(self, name: .parkReaderHardwareKey, object: nil)
            for command in commands { owner?.removeKeyCommand(command) }
            commands.removeAll()
            owner = nil
        }

        @objc private func turn(_ event: Notification) {
            guard window?.isKeyWindow == true, owner?.presentedViewController == nil,
                  let command = event.userInfo?["command"] as? UIKeyCommand,
                  command.propertyList as? String == identifier, let input = command.input,
                  let delta = steps[input] else { return }
            advance?(delta)
        }
    }
}

private extension Notification.Name {
    static let parkReaderHardwareKey = Notification.Name("park.reader.hardwareKey")
}

private extension UIWindow {
    @objc func parkReaderTurn(_ command: UIKeyCommand) {
        NotificationCenter.default.post(name: .parkReaderHardwareKey, object: self, userInfo: ["command": command])
    }
}
#endif

private struct ComicDirectoryAction: ViewModifier {
    let enabled: Bool
    let label: String
    let open: () -> Void

    @ViewBuilder func body(content: Content) -> some View {
        if enabled { content.accessibilityAction(named: Text(label)) { open() } }
        else { content }
    }
}

@MainActor struct PageReader: View {
    let incognito:Bool
    let tr:(String)->String
    let session: ProgressSession
    let key: ChapterKey
    let work: LibraryWork
    let showBack: Bool
    let back: () -> Void
    var library:SourceLibrary? = nil
    var initialPage: Int? = nil
    var changeChapter: ((ChapterKey) -> Void)?
    @State private var images: ChapterImages?
    @State private var image: CGImage?
    @State private var current: Int32 = 0
    @State private var count: Int32 = 0
    @State private var sliderPage: Double?
    @State private var readerWidth: CGFloat = 0
    @Environment(\.dynamicTypeSize) private var readerTypeSize
    @State private var requested: Int32?
    @State private var retry = 0
    @State private var busy = true
    @State private var failed = false

    private struct VisibleRead { let token: UUID; let index: Int32 }
    @State private var rendered = Set<Int32>()
    @State private var lastWriteMs: Int64 = 0
    @State private var visibleRead:VisibleRead?
    @State private var prefetch:Task<Void,Never>?
    @State private var appearance: ComicAppearance?
    @State private var showAppearance = false
    @State private var showChapters = false
    @State private var orientationBeforeAppearance: String?
    @State private var controlsVisible = true
    @StateObject private var display = ReaderDisplayActivity()
    #if os(iOS)
    @State private var orientationDenied = false
    #endif
    @Environment(\.scenePhase) private var phase
    @Environment(\.privacyObscured) private var obscured
    @State private var readingSettings: ComicReadingSettings?
    @State private var savingMode = false
    @State private var modeError = false
    @State private var cleanupPending = false
    @State private var settingsRevision = 0
    @State private var scrollTarget: Int32?
    @State private var pageAspects = [Double]()
    @State private var landscape = false
    @State private var trailingHalf = false
    @State private var zoom: CGFloat = 1
    @State private var pan: CGSize = .zero
    @State private var readerHeight: CGFloat = 0
    private struct OriginalSelection: Identifiable { let id: Int32 }
    @State private var originalSelection: OriginalSelection?
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private var spreads: [ComicSpread] {
        let dual = appearance?.dual == "always" || (appearance?.dual == "landscape" && landscape)
        return ComicSpread.pages(aspects: pageAspects, dual: dual, coverSingle: appearance?.coverSingle != false,
                                 splitWide: appearance?.splitWide == true, rtl: readingSettings?.effective == .rightToLeft)
    }

    private func ordinal(in pages: [ComicSpread]) -> Int? {
        guard let first = pages.firstIndex(where: { $0.first == current || $0.second == current }) else { return nil }
        if trailingHalf, pages[first].half != nil, first + 1 < pages.count, pages[first + 1].first == current { return first + 1 }
        return first
    }

    private var pageDescription: String {
        guard count > 0 else { return "" }
        let prefix = tr("页码") + " · "
        if readingSettings?.effective != .vertical {
            let pages = spreads
            if let i = ordinal(in: pages) {
                let spread = pages[i]
                if let second = spread.second {
                    return prefix + "\(spread.first + 1)–\(second + 1) / \(count)"
                }
                if let half = spread.half {
                    return prefix + "\(current + 1) / \(count) · " + tr(half == .left ? "左" : "右")
                }
            }
        }
        return prefix + "\(current + 1) / \(count)"
    }

    private func changeMode(_ operation: @escaping () async throws -> Void) {
        guard !savingMode else { return }
        savingMode = true
        Task {
            defer { savingMode = false }
            do { try await operation(); modeError = false }
            catch { modeError = true }
        }
    }

    private var modeMenu: some View {
        Menu {
            if let appearance {
                Button(tr("外观")) {
                    orientationBeforeAppearance = appearance.orientation
                    showAppearance = true
                }
            }
            if let settings = readingSettings {
                Picker(tr("阅读模式（仅本作）"), selection: Binding(
                    get: { settings.effective },
                    set: { value in changeMode { try await session.setComicMode(key, mode: value) } }
                )) {
                    ForEach(ComicReadingMode.allCases, id: \.self) { mode in
                        Text(tr(mode.label)).tag(mode)
                    }
                }
                if settings.workMode != nil {
                    if settings.workMode != settings.defaultMode {
                        Button(tr("设为默认")) { changeMode { try await session.promoteComicMode(key) } }
                    }
                    Button(tr("跟随默认")) { changeMode { try await session.setComicMode(key, mode: nil) } }
                }
            } else {
                Button(tr("重试")) { settingsRevision += 1 }
            }
        } label: {
            Image(systemName: "slider.horizontal.3")
        }
        .buttonStyle(ParkCircleGlassButtonStyle())
        .accessibilityLabel(Text(tr("阅读设置")))
        .allowsHitTesting(!savingMode)
    }

    private var sliderValue: String {
        "\(Int((sliderPage ?? Double(current)).rounded()) + 1) / \(count)"
    }

    @ViewBuilder private var pageSlider: some View {
        if count > 1 {
            Slider(value: Binding(get: { sliderPage ?? Double(current) }, set: { sliderPage = $0 }),
                   in: 0...Double(count - 1), step: 1, onEditingChanged: { editing in
                if !editing, let sliderPage {
                    self.sliderPage = nil
                    turn(Int32(sliderPage.rounded()))
                }
            }, label: { Text(tr("页码")) })
            .labelsHidden()
            .tint(Color.accentColor)
            .accessibilityValue(Text(sliderValue))
            .accessibilityIdentifier("reader-progress")
        } else {
            Spacer(minLength: 0)
        }
    }

    private var pageControls: some View {
        let stacked = readerWidth < 520 || readerTypeSize.isAccessibilitySize
        return VStack(spacing: 4) {
            HStack(spacing: 12) {
                Button { adjustZoom(-0.1) } label: { Image(systemName: "minus.magnifyingglass") }
                    .accessibilityLabel(Text(tr("缩小"))).disabled(zoom <= 0.5)
                Button { adjustZoom(0) } label: {
                    Text(String(Int((zoom * 100).rounded())) + "%").monospacedDigit()
                }.accessibilityLabel(Text(tr("重置缩放")))
                Button { adjustZoom(0.1) } label: { Image(systemName: "plus.magnifyingglass") }
                    .accessibilityLabel(Text(tr("放大"))).disabled(zoom >= 3)
            }
            .buttonStyle(.borderless)
            .environment(\.layoutDirection, .leftToRight)
            if stacked && count > 1 { pageSlider }
            HStack(spacing: 12) {
                Button { advance(-1) } label: { Image(systemName: "chevron.left") }
                    .buttonStyle(ParkCircleGlassButtonStyle(size: 34))
                    .disabled(busy || !canAdvance(-1))
                    .accessibilityLabel(Text(tr("上一页")))
                    #if os(macOS)
                    .keyboardShortcut(readingSettings?.effective == .rightToLeft ? .rightArrow : .leftArrow, modifiers: [])
                    #else
                    .keyboardShortcut(.pageUp, modifiers: [])
                    #endif
                if !stacked { pageSlider } else { Spacer(minLength: 0) }
                if count > 0 {
                    Text(sliderValue).font(.subheadline.monospacedDigit())
                        .environment(\.layoutDirection, .leftToRight)
                        .fixedSize()
                }
                if stacked { Spacer(minLength: 0) }
                if changeChapter != nil && work.chapters.count > 1 {
                    Menu {
                        Button(tr("章节目录")) { showChapters = true }
                        Button(tr("上一章")) { openAdjacent(-1) }.disabled(adjacent(-1) == nil)
                        Button(tr("下一章")) { openAdjacent(1) }.disabled(adjacent(1) == nil)
                    } label: {
                        Image(systemName: "list.bullet")
                    }
                    .accessibilityLabel(Text(tr("章节目录")))
                    .buttonStyle(ParkCircleGlassButtonStyle(size: 34))
                    .disabled(busy)
                }
                Button { advance(1) } label: { Image(systemName: "chevron.right") }
                    .buttonStyle(ParkCircleGlassButtonStyle(size: 34))
                    .disabled(busy || !canAdvance(1))
                    .accessibilityLabel(Text(tr("下一页")))
                    #if os(macOS)
                    .keyboardShortcut(readingSettings?.effective == .rightToLeft ? .leftArrow : .rightArrow, modifiers: [])
                    #else
                    .keyboardShortcut(.pageDown, modifiers: [])
                    #endif
            }
        }
    }

    var body: some View {
        VStack(spacing: 0) {
            if failed {
                Text(tr("加载失败"))
                Button(tr("重试")) { retry += 1 }
            } else if readingSettings?.effective == .vertical, let images, count > 0 {
                ComicPageStrip(session: session, images: images, appearance: appearance, count: count, aspects: pageAspects,
                               initial: current, jump: scrollTarget, zoom: zoom, panX: pan.width, tr: tr,
                               ready: pageRendered,
                               original: { originalSelection = OriginalSelection(id: $0) },
                               measured: { page, aspect in
                                   if pageAspects.indices.contains(Int(page)), pageAspects[Int(page)] != aspect {
                                       pageAspects[Int(page)] = aspect
                                   }
                               }) { index in
                    scrollTarget = nil
                    if current != index { turn(index, scroll: false) }
                }.background(readerBackground)
                .task(id:visibleRead?.token){await saveVisiblePage()}
                .modifier(ReaderTaps(tap: tapped, doubleTap: magnify))
                .modifier(ComicZoom(zoom: $zoom, pan: $pan, vertical: true))
            } else if let image {
                GeometryReader { area in
                    let pages = spreads
                    let spread = ordinal(in: pages).map { pages[$0] }
                    HStack(spacing: 0) {
                        if let spread, let other = spread.second, let images {
                            let pair = readingSettings?.effective == .rightToLeft ? [other, spread.first] : [spread.first, other]
                            ForEach(pair, id: \.self) { page in
                                Group {
                                    if page == current { ReaderArtwork(image: image, appearance: appearance) }
                                    else {
                                        ComicStripImage(session: session, chapter: images, index: page, tr: tr, appearance: appearance,
                                                        ready: pageRendered) { aspect in
                                            if pageAspects.indices.contains(Int(page)), pageAspects[Int(page)] != aspect {
                                                pageAspects[Int(page)] = aspect
                                            }
                                        }
                                    }
                                }.frame(width: area.size.width / 2, height: area.size.height)
                                .accessibilityIdentifier("reader-page-" + String(page + 1))
                                .contentShape(Rectangle()).contextMenu { originalButton(page) }
                            }
                        } else {
                            ZStack {
                                ReaderArtwork(image: halfImage(image, spread?.half), appearance: appearance)
                                    .id(current)
                                    .transition(.opacity)
                            }
                            .frame(width: area.size.width, height: area.size.height)
                            .contentShape(Rectangle()).contextMenu { originalButton(current) }
                        }
                    }.environment(\.layoutDirection, .leftToRight)
                    .accessibilityElement(children: .contain)
                    .accessibilityIdentifier("reading-canvas")
                    .modifier(ComicZoom(zoom: $zoom, pan: $pan, vertical: false))
                    .background(readerBackground).contentShape(Rectangle())
                    .modifier(ReaderTaps(tap: tapped, doubleTap: magnify))
                    .simultaneousGesture(DragGesture(minimumDistance: 35).onEnded { drag in
                        guard !busy, zoom <= 1, abs(drag.translation.width) > abs(drag.translation.height) else { return }
                        let next = (drag.translation.width < 0) != (readingSettings?.effective == .rightToLeft)
                        advance(next ? 1 : -1)
                    })
                }
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier("reader-viewport")
                .overlay { if busy { ProgressView().allowsHitTesting(false) } }
                .task(id:visibleRead?.token){await saveVisiblePage()}
            } else { ParkPageLoading() }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .accessibilityElement(children: .contain)
        .accessibilityLabel(Text(work.title))
        .accessibilityValue(Text(verbatim: pageDescription))
        .accessibilityAction(named: Text(tr("上一页"))) {
            if !busy && count > 0 && canAdvance(-1) { advance(-1) }
        }
        .accessibilityAction(named: Text(tr("下一页"))) {
            if !busy && count > 0 && canAdvance(1) { advance(1) }
        }
        .accessibilityAction(named: Text(tr("切换阅读工具栏"))) { controlsVisible.toggle() }
        .modifier(ComicDirectoryAction(enabled: changeChapter != nil && work.chapters.count > 1,
                                       label: tr("章节目录"), open: { showChapters = true }))
        .overlay(alignment: .top) {
            if controlsVisible {
                HStack(spacing: 10) {
                    if showBack {
                        Button(action: back) {
                            Image(systemName: "arrow.left")
                        }
                        .buttonStyle(ParkCircleGlassButtonStyle())
                        .accessibilityLabel(Text(tr("返回")))
                    }
                    Text(work.title).font(.subheadline.weight(.semibold)).lineLimit(1)
                    Spacer()
                    modeMenu
                }
                .padding(.horizontal, 16)
                .padding(.vertical, 8)
                .parkFloatingGlass(in: RoundedRectangle(cornerRadius: 18))
                .padding(8)
            }
        }
        .overlay {
            if modeError {
                Button(tr("保存失败，请重试")) { modeError = false; settingsRevision += 1 }
                    .buttonStyle(ParkGlassPillButtonStyle())
            }
        }
        .overlay(alignment: .bottom) {
            if controlsVisible {
                pageControls
                .environment(\.layoutDirection, readingSettings?.effective == .rightToLeft ? .rightToLeft : .leftToRight)
                .padding(.horizontal, 16)
                .padding(.vertical, 8)
                .parkFloatingGlass(in: RoundedRectangle(cornerRadius: 18))
                .padding(8)
            } else if appearance?.showPageNumber != false && count > 0 {
                Text("\(current + 1) / \(count)").font(.caption).monospacedDigit().padding(6).parkFloatingGlass(in: Capsule()).padding(8).allowsHitTesting(false)
            }
        }
        #if os(iOS)
        .statusBar(hidden: !controlsVisible)
        .background {
            if phase == .active, !obscured, originalSelection == nil, !showAppearance, !showChapters, zoom <= 1 {
                ReaderHardwareKeys(rtl: readingSettings?.effective == .rightToLeft,
                                   vertical: readingSettings?.effective == .vertical,
                                   showsPageButtons: controlsVisible,
                                   canAdvance: { !busy && canAdvance($0) }, advance: { advance($0) })
            }
        }
        .background(ReaderSceneOrientation(preference: obscured ? "auto" : orientationBeforeAppearance ?? appearance?.orientation ?? "auto") { orientationDenied = $0 })
        .overlay(alignment: .top) {
            if controlsVisible && orientationDenied {
                Text(tr("当前窗口的方向由系统管理")).font(.caption).padding(6).parkFloatingGlass(in: Capsule())
            }
        }
        #else
        .background(ReaderKeyboard(zoom: { step in
            guard !obscured, originalSelection == nil, !showAppearance, !showChapters else { return }
            adjustZoom(step)
        }) { keyCode in
            guard !busy, !obscured, originalSelection == nil, !showAppearance, !showChapters, zoom <= 1 else { return false }
            let delta: Int32
            switch keyCode {
            case 123: delta = readingSettings?.effective == .rightToLeft ? 1 : -1
            case 124: delta = readingSettings?.effective == .rightToLeft ? -1 : 1
            case 116: delta = -1
            case 121: delta = 1
            case 125 where readingSettings?.effective == .vertical: delta = 1
            case 126 where readingSettings?.effective == .vertical: delta = -1
            default: return false
            }
            advance(delta)
            return true
        })
        #endif
        .background(GeometryReader { area in
            Color.clear.onAppear {
                readerWidth = area.size.width
                readerHeight = area.size.height
                landscape = area.size.width > area.size.height
            }
            .onChange(of: area.size) {
                readerWidth = $0.width
                readerHeight = $0.height
                pan = .zero
                landscape = $0.width > $0.height
            }
        })
        .task(id: retry) {
            if readingSettings != nil || modeError { await load() }
        }
         .task(id: settingsRevision) {
            do {
                let settings = try await session.comicReadingSettings(key)
                let view = try await session.comicAppearance()
                try Task.checkCancellation()
                let cropChanged = (appearance?.crop ?? false) != view.crop
                let modeChanged = readingSettings == nil ||
                    (readingSettings?.effective == .vertical) != (settings.effective == .vertical)
                appearance = view
                readingSettings = settings
                if cropChanged || modeChanged {
                    rendered.removeAll()
                    if count > 0 { requested = current }
                    retry += 1
                } else { recheckVisiblePage() }
                modeError = false
            } catch {
                if !Task.isCancelled {
                    modeError = true
                    if readingSettings == nil { retry += 1 }
                }
            }
         }
         .onReceive(NotificationCenter.default.publisher(for: .parkReaderModeChanged)) { _ in settingsRevision += 1 }
         .parkSheet(isPresented: $showChapters) {
            ReaderChapterDirectory(chapters: work.chapters, current: key.chapterId, tr: tr,
                                   cancel: { showChapters = false }) { id in
                showChapters = false
                guard id != key.chapterId else { return }
                changeChapter?(ChapterKey(source: key.source, workId: key.workId, chapterId: id))
            }
         }
         .parkSheet(isPresented: $showAppearance, onDismiss: { orientationBeforeAppearance = nil }) {
            if let appearance { ReaderAppearanceForm(original: appearance, vertical: readingSettings?.effective == .vertical, session: session, tr: tr) }
         }
         .parkSheet(item: $originalSelection) { selection in
             if let images { OriginalPageActions(session: session, images: images, index: selection.id, tr: tr) }
         }
         .onAppear { display.set(holdingDisplay) }
         .onChange(of: holdingDisplay) { display.set($0) }
         .onDisappear { display.set(false); stopPrefetch() }
         .onChange(of:phase){state in if state != .active {stopPrefetch()} else {recheckVisiblePage()}}
         .alert(tr("进度已保存，清理失败，请在下载中重试"), isPresented: $cleanupPending) {
             Button(tr("确定"), role: .cancel) {}
         }
         .onChange(of:obscured){hidden in if hidden {stopPrefetch()} else {recheckVisiblePage()}}
         .onChange(of:incognito){_ in visibleRead=nil;stopPrefetch()}
         .onReceive(NotificationCenter.default.publisher(for:.parkComicImageOptions)){_ in
             stopPrefetch()
             if !busy,!failed,image != nil,let images {startPrefetch(images,after:current)}
         }
    }

    private func pageRendered(_ page: Int32, _ ready: Bool) {
        if ready {
            rendered.insert(page)
            if readingSettings?.effective != .vertical || page == current { recheckVisiblePage() }
        } else { rendered.remove(page) }
    }

    private func stagePage() {
        visibleRead = incognito ? nil : VisibleRead(token: UUID(), index: current)
    }

    private func saveVisiblePage() async {
        guard let ticket = visibleRead, current == ticket.index, !failed, !busy, !incognito,
              !obscured, phase == .active, readingSettings != nil || modeError else { return }
        let start: Int32
        let finished: Bool
        if readingSettings?.effective == .vertical {
            guard rendered.contains(current) else { return }
            start = current
            finished = current == count - 1
        } else {
            let pages = spreads
            guard image != nil, let position = ordinal(in: pages) else { return }
            let spread = pages[position]
            if let second = spread.second {
                guard rendered.contains(current == second ? spread.first : second) else { return }
            }
            start = spread.first
            finished = position == pages.count - 1 && (spread.second ?? start) == count - 1
        }
        lastWriteMs = max(lastWriteMs + 1, Int64(Date().timeIntervalSince1970 * 1000))
        let turn = PageTurn(key: key, historyChapterId: key.chapterId,
            chapterTitle: work.chapters.first(where: { $0.id == key.chapterId })?.title,
            pageIndex: Int64(start), pageCount: Int64(count), updatedMs: lastWriteMs)
        do {
            try Task.checkCancellation()
            let result = try await session.turnReaderPage(turn, finished: finished)
            if result.cleanupPending { cleanupPending = true }
            if visibleRead?.token == ticket.token { visibleRead = nil }
        } catch {
            if !Task.isCancelled && visibleRead?.token == ticket.token { requested = current; failed = true }
        }
    }

    private func recheckVisiblePage() {
        if let pending = visibleRead { visibleRead = VisibleRead(token: UUID(), index: pending.index) }
    }
    private func stopPrefetch(){prefetch?.cancel();prefetch=nil}
    private func startPrefetch(_ chapter:ChapterImages,after index:Int32) {
        stopPrefetch()
        guard phase == .active,!obscured,!incognito,index+1<chapter.count() else{return}
        let crop=appearance?.crop == true
        prefetch=Task { try? await session.prefetchComicPages(chapter,after:index,crop:crop) }
    }

    private var holdingDisplay: Bool { phase == .active && !obscured && appearance?.keepAwake == true }
    private func originalButton(_ index: Int32) -> some View {
        Button(tr("第 {value0} 页").replacingOccurrences(of: "{value0}", with: String(index + 1))) {
            originalSelection = OriginalSelection(id: index)
        }
    }
    private var readerBackground: Color {
        switch appearance?.background { case "white": return .white; case "gray": return .gray; default: return .black }
    }

    private func adjacent(_ offset: Int) -> OfflineChapter? {
        guard changeChapter != nil, let index = work.chapters.firstIndex(where: { $0.id == key.chapterId }),
              work.chapters.indices.contains(index + offset) else { return nil }
        return work.chapters[index + offset]
    }

    private func openAdjacent(_ offset: Int) {
        guard !busy, let next = adjacent(offset) else { return }
        changeChapter?(ChapterKey(source: key.source, workId: key.workId, chapterId: next.id))
    }

    private func canAdvance(_ delta: Int32) -> Bool {
        if readingSettings?.effective != .vertical {
            let pages = spreads
            if let i = ordinal(in: pages) { return pages.indices.contains(i + Int(delta)) || adjacent(Int(delta)) != nil }
        }
        return (0..<count).contains(current + delta) || adjacent(Int(delta)) != nil
    }

    private func tapped(_ point: UnitPoint) {
        guard zoom <= 1 else { controlsVisible.toggle(); return }
        switch appearance?.tap(x: Double(point.x), y: Double(point.y), mode: readingSettings?.effective ?? .leftToRight) {
        case .next: if !busy { advance(1) }
        case .previous: if !busy { advance(-1) }
        default: controlsVisible.toggle()
        }
    }

    private func adjustZoom(_ step: CGFloat) {
        zoom = step == 0 ? 1 : min(3, max(0.5, ((zoom + step) * 100).rounded() / 100))
        if zoom <= 1 { pan = .zero }
    }

    private func magnify(_ point: UnitPoint) {
        if zoom > 1 { adjustZoom(0); return }
        zoom = 2
        pan = CGSize(width: readerWidth * (0.5 - point.x),
                     height: readingSettings?.effective == .vertical ? 0 : readerHeight * (0.5 - point.y))
    }

    private func halfImage(_ image: CGImage, _ half: ComicSpread.Half?) -> CGImage {
        guard let half, image.width >= 2 else { return image }
        let mid = image.width / 2
        let x = half == .left ? 0 : mid
        return image.cropping(to: CGRect(x: x, y: 0, width: half == .left ? mid : image.width - mid, height: image.height)) ?? image
    }

    private func advance(_ delta: Int32) {
        if readingSettings?.effective != .vertical {
            let pages = spreads
            if let i = ordinal(in: pages) {
                let target = i + Int(delta)
                guard pages.indices.contains(target) else { openAdjacent(Int(delta)); return }
                let next = pages[target]
                let lastHalf = next.half != nil && target > 0 && pages[target - 1].first == next.first
                if next.first == current { trailingHalf = lastHalf; stagePage() }
                else { turn(next.first, trailing: lastHalf) }
                return
            }
        }
        let next = current + delta
        if (0..<count).contains(next) { turn(next) }
        else { openAdjacent(Int(delta)) }
    }

    private func turn(_ index: Int32, scroll: Bool = true, trailing: Bool = false) {
        guard (0..<count).contains(index) else { return }
        stopPrefetch();visibleRead=nil
        trailingHalf = trailing
        if readingSettings?.effective == .vertical {
            current = index
            scrollTarget = scroll ? index : nil
            stagePage()
            if let images { startPrefetch(images, after: index) }
            return
        }
        pan = .zero
        busy = true
        requested = index
        retry += 1
    }

    @MainActor private func load() async {
        stopPrefetch();visibleRead=nil
        busy = true
        failed = false
        defer { if !Task.isCancelled { busy = false } }
        do {
            let chapter: ChapterImages
            if let images { chapter = images }
            else if let library {
                chapter=try await session.comicPages(library,key:key)
                images=chapter
            }
            else {
                let cache = try FileManager.default.url(for: .cachesDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
                chapter = try await session.chapterImages(key, cache: cache)
                images = chapter
            }
            let total = chapter.count()
            guard total > 0 else { throw CocoaError(.fileReadCorruptFile) }
            let index: Int32
            if let requested { index = requested }
            else if let initialPage, count == 0 { index = Int32(clamping: min(max(initialPage, 0), Int(total - 1))) }
            else {
                let previous = try await session.read(key)
                let history = work.historyChapter == key.chapterId ? work.historyPage : 0
                index = Int32(max(0, min(Int64(total - 1), previous?.pageIndex ?? history)))
            }
            try Task.checkCancellation()
            if pageAspects.count != total { pageAspects = chapter.aspects() }
            if readingSettings?.effective == .vertical {
                image = nil
                count = total
                current = index
                requested = nil
                stagePage()
                startPrefetch(chapter, after: index)
                return
            }
            let asset = try await session.pageImage(chapter, index: index, crop: appearance?.crop == true)
            let pixels = try await decodedPage(asset,maxSize:4096)
            try Task.checkCancellation()
            if pageAspects.indices.contains(Int(index)) {
                pageAspects[Int(index)] = Double(pixels.width) / Double(pixels.height)
            }
            withAnimation(!reduceMotion && appearance?.animated != false && requested != nil && readingSettings?.effective != .vertical ? .easeOut(duration: 0.18) : nil) {
                image = pixels
                current = index
            }
            count = total
            requested = nil
            stagePage()
            startPrefetch(chapter,after:index)
        } catch { if !Task.isCancelled { failed = true } }
    }
}

private struct ComicContentTop: PreferenceKey {
    static var defaultValue: CGFloat? { nil }
    static func reduce(value: inout CGFloat?, nextValue: () -> CGFloat?) {
        if let next = nextValue() { value = next }
    }
}

@MainActor private struct ComicPageStrip: View {
    let session: ProgressSession
    let images: ChapterImages
    let appearance: ComicAppearance?
    let count: Int32
    let aspects: [Double]
    let initial: Int32
    let jump: Int32?
    let zoom: CGFloat
    let panX: CGFloat
    let tr: (String) -> String
    let ready: (Int32, Bool) -> Void
    let original: (Int32) -> Void
    let measured: (Int32, Double) -> Void
    let visible: (Int32) -> Void
    @State private var initialized = false
    @State private var aligningTo: Int32?
    @State private var openingAspect: Double?

    @State private var lastTop: CGFloat?
    /// Aspects of decoded pages, which differ from the source's sizes when white margins are cropped.
    @State private var loaded = [Int: Double]()
    @Namespace private var viewport
    @Environment(\.displayScale) private var displayScale
    private var gap: CGFloat { CGFloat(appearance?.gap ?? 0) }

    private func knownAspect(_ index: Int) -> Double? {
        guard aspects.indices.contains(index), aspects[index].isFinite, aspects[index] > 0 else { return nil }
        return aspects[index]
    }

    // initial follows the current page. Keep the placeholder stable throughout a reading session.
    private var placeholderAspect: Double { openingAspect ?? knownAspect(Int(initial)) ?? 0.72 }

    private func pageHeight(_ n: Int, width: CGFloat) -> CGFloat {
        width / CGFloat(loaded[n] ?? knownAspect(n) ?? placeholderAspect)
    }

    /// Start of every page in the content, followed by the content height.
    private func layout(width: CGFloat) -> [CGFloat] {
        var result = [CGFloat]()
        var y: CGFloat = 0
        for n in 0..<Int(count) {
            result.append(y)
            y += pageHeight(n, width: width) + gap
        }
        result.append(max(y - gap, 0))
        return result
    }

    fileprivate static func scrollOffset(of page: Int32, tops: [CGFloat], viewport: CGFloat) -> CGFloat {
        guard tops.count > 1 else { return 0 }
        let start = tops[min(max(Int(page), 0), tops.count - 2)]
        return min(start, max(tops[tops.count - 1] - viewport, 0))
    }

    fileprivate static func visiblePage(top: CGFloat, tops: [CGFloat], viewport: CGFloat,
                                        waitingFor target: Int32?) -> Int32? {
        guard viewport > 0, tops.count > 1, top.isFinite else { return nil }
        if let target {
            guard abs(top + scrollOffset(of: target, tops: tops, viewport: viewport)) <= 2 else { return nil }
            return target
        }
        let last = tops.count - 2
        let content = tops[last + 1]
        if content > viewport, -top + viewport >= content - 2 { return Int32(last) }
        let line = -top + viewport * 0.1
        var low = 0, high = last
        while low < high {
            let middle = (low + high + 1) / 2
            if tops[middle] <= line { low = middle } else { high = middle - 1 }
        }
        return Int32(low)
    }

    private func align(_ page: Int32, tops: [CGFloat], height: CGFloat, using reader: ScrollViewProxy) {
        let offset = Self.scrollOffset(of: page, tops: tops, viewport: height)
        if let lastTop {
            aligningTo = abs(lastTop + offset) <= 2 ? nil : page
        } else {
            aligningTo = offset == 0 ? nil : page
        }
        reader.scrollTo(Int(page), anchor: .top)
    }

    var body: some View {
        GeometryReader { area in
            let width = area.size.width * zoom
            let tops = layout(width: width)
            ScrollViewReader { reader in
                ScrollView {
                    LazyVStack(spacing: gap) {
                        ForEach(0..<Int(count), id: \.self) { n in
                            ComicStripImage(session: session, chapter: images, index: Int32(n), tr: tr, appearance: appearance,
                                            ready: ready, measured: { aspect in
                                                if loaded[n] != aspect { loaded[n] = aspect }
                                                measured(Int32(n), aspect)
                                            },
                                            // Rounded up to 256 px so resizing a window does not re-decode on every frame.
                                            fitWidth: area.size.width > 0 ? Int((area.size.width * displayScale / 256).rounded(.up)) * 256 : nil)
                                .frame(width: width, height: pageHeight(n, width: width))
                                .offset(x: panX)
                                .frame(width: area.size.width).clipped()
                                .accessibilityIdentifier("reader-page-" + String(n + 1))
                                .contentShape(Rectangle()).contextMenu {
                                    Button(tr("第 {value0} 页").replacingOccurrences(of: "{value0}", with: String(n + 1))) { original(Int32(n)) }
                                }
                        }
                    }
                    .background(GeometryReader { content in
                        Color.clear.preference(key: ComicContentTop.self,
                                               value: content.frame(in: .named(viewport)).minY)
                    })
                }
                .coordinateSpace(name: viewport)
                .accessibilityIdentifier("reader-scroll-viewport")
                .onAppear {
                    if openingAspect == nil { openingAspect = placeholderAspect }
                    initialized = true
                    align(initial, tops: tops, height: area.size.height, using: reader)
                }
                .onChange(of: jump) { value in
                    if let value {
                        align(value, tops: tops, height: area.size.height, using: reader)
                    }
                }
                .onChange(of: area.size) { _ in
                    align(aligningTo ?? jump ?? initial, tops: tops, height: area.size.height, using: reader)
                }
                .onChange(of: zoom) { _ in
                    align(initial, tops: tops, height: area.size.height, using: reader)
                }
                .onChange(of: gap) { _ in
                    align(aligningTo ?? jump ?? initial, tops: tops, height: area.size.height, using: reader)
                }
                .onChange(of: aspects) { _ in
                    if let aligningTo { align(aligningTo, tops: tops, height: area.size.height, using: reader) }
                }
                .onChange(of: loaded) { _ in
                    if let aligningTo { align(aligningTo, tops: tops, height: area.size.height, using: reader) }
                }
                .modifier(ComicScrollProgress(tops: tops, height: area.size.height,
                                              initialized: initialized, aligningTo: $aligningTo,
                                              lastTop: $lastTop, visible: visible))
            }
        }
    }
}

@MainActor private struct ComicScrollProgress: ViewModifier {
    let tops: [CGFloat]
    let height: CGFloat
    let initialized: Bool
    @Binding var aligningTo: Int32?
    @Binding var lastTop: CGFloat?
    let visible: (Int32) -> Void
    @State private var userScrolling = false

    func body(content: Content) -> some View {
        #if os(iOS)
        if #available(iOS 18, *) {
            content
                .onScrollGeometryChange(for: Int32.self) { geometry in
                    ComicPageStrip.visiblePage(top: -geometry.visibleRect.minY, tops: tops,
                                               viewport: height, waitingFor: nil) ?? 0
                } action: { _, page in
                    if initialized && userScrolling { visible(page) }
                }
                .onScrollPhaseChange { _, phase, context in
                    let following = phase == .interacting || phase == .decelerating
                    if initialized, following || userScrolling,
                       let page = ComicPageStrip.visiblePage(top: -context.geometry.visibleRect.minY,
                                                            tops: tops, viewport: height, waitingFor: nil) {
                        aligningTo = nil
                        visible(page)
                    }
                    userScrolling = following
                }
        } else { measured(content) }
        #else
        measured(content)
        #endif
    }

    private func measured(_ content: Content) -> some View {
        content.task(id: aligningTo) {
            // Lazy stacks can settle outside the tolerance. Resume tracking on the next scroll.
            guard let target = aligningTo else { return }
            try? await Task.sleep(nanoseconds: 500_000_000)
            if !Task.isCancelled && aligningTo == target { aligningTo = nil }
        }.onPreferenceChange(ComicContentTop.self) { top in
            lastTop = top
            guard initialized, let top,
                  let page = ComicPageStrip.visiblePage(top: top, tops: tops, viewport: height,
                                                       waitingFor: aligningTo) else { return }
            aligningTo = nil
            visible(page)
        }
    }
}

@MainActor private struct ComicStripImage: View {
    let session: ProgressSession
    let chapter: ChapterImages
    let index: Int32
    let tr: (String) -> String
    let appearance: ComicAppearance?
    let ready: (Int32, Bool) -> Void
    var measured: ((Double) -> Void)? = nil
    /// Target width in pixels for the vertical strip; nil keeps the long-edge bound used by paged layouts.
    var fitWidth: Int? = nil
    @State private var pixels: CGImage?
    @State private var failed = false
    @State private var attempt = 0
    var body: some View {
        Group {
            if let pixels {
                ReaderArtwork(image: pixels, appearance: appearance)
                    .onAppear { ready(index, true) }
                    .onDisappear { ready(index, false) }
            }
            else if failed { Button(tr("重试")) { attempt += 1 } }
            else { ProgressView() }
        }.task(id: "\(index)-\(attempt)-\(appearance?.crop == true)-\(fitWidth ?? 0)") {
            pixels = nil
            failed = false
            do {
                let asset = try await session.pageImage(chapter, index: index, crop: appearance?.crop == true)
                let image: CGImage
                if let fitWidth { image = try await decodedPage(asset, fitWidth: fitWidth) }
                else { image = try await decodedPage(asset, maxSize: 4096) }
                try Task.checkCancellation()
                measured?(Double(image.width) / Double(image.height))
                pixels = image
            } catch { if !Task.isCancelled { failed = true } }
        }.onDisappear { pixels = nil }
    }
}

func decodedPage(_ asset:PageImage,maxSize:Int) async throws -> CGImage {
    try Task.checkCancellation()
    let decoding = Task.detached {
        try Task.checkCancellation()
        return try withExtendedLifetime(asset) {
            try thumbnail(at: URL(fileURLWithPath: try asset.path()), maxSize: maxSize)
        }
    }
    return try await withTaskCancellationHandler {
        try await decoding.value
    } onCancel: { decoding.cancel() }
}

/// Decodes a vertical-strip page at the given pixel width, never upscaling and capping the total pixels.
func decodedPage(_ asset: PageImage, fitWidth width: Int) async throws -> CGImage {
    try await Task.detached {
        try withExtendedLifetime(asset) { () throws -> CGImage in
            let url = URL(fileURLWithPath: try asset.path())
            return try thumbnail(at: url, maxSize: stripPixelSize(at: url, width: width))
        }
    }.value
}

private func stripPixelSize(at url: URL, width: Int) -> Int {
    guard let source = CGImageSourceCreateWithURL(url as CFURL, nil),
          let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
          var w = (properties[kCGImagePropertyPixelWidth] as? NSNumber)?.doubleValue,
          var h = (properties[kCGImagePropertyPixelHeight] as? NSNumber)?.doubleValue,
          w > 0, h > 0 else { return 4096 }
    if let orientation = (properties[kCGImagePropertyOrientation] as? NSNumber)?.intValue, (5...8).contains(orientation) {
        swap(&w, &h)
    }
    let scale = min(1, Double(max(width, 1)) / w, (4096.0 * 4096 / (w * h)).squareRoot())
    return max(1, Int(max(w, h) * scale))
}

func thumbnail(at url: URL, maxSize: Int) throws -> CGImage {
    let options: [CFString: Any] = [
        kCGImageSourceCreateThumbnailFromImageAlways: true,
        kCGImageSourceCreateThumbnailWithTransform: true,
        kCGImageSourceShouldCacheImmediately: true,
        kCGImageSourceThumbnailMaxPixelSize: maxSize
    ]
    guard let source = CGImageSourceCreateWithURL(url as CFURL, nil),
          let image = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary)
    else { throw CocoaError(.fileReadCorruptFile) }
    return image
}

struct AppleCategoryOption: Identifiable {
    let id: String
    let label: String
}

let appleCategoryOptions: [AppleCategoryOption] = [
    AppleCategoryOption(id: "feed", label: "吃瓜"), AppleCategoryOption(id: "doujin", label: "本子"),
    AppleCategoryOption(id: "anime", label: "里番"), AppleCategoryOption(id: "aiDrama", label: "AI短剧"),
    AppleCategoryOption(id: "jav", label: "JAV"), AppleCategoryOption(id: "adult", label: "成人视频"),
    AppleCategoryOption(id: "shortvideo", label: "短视频"), AppleCategoryOption(id: "recording", label: "录播"),
    AppleCategoryOption(id: "gallery", label: "三次元美图"), AppleCategoryOption(id: "illustration", label: "二次元美图"),
    AppleCategoryOption(id: "game", label: "游戏资源"), AppleCategoryOption(id: "onlineGame", label: "在线游戏"),
    AppleCategoryOption(id: "other", label: "创作社区"), AppleCategoryOption(id: "live", label: "直播"),
    AppleCategoryOption(id: "novel", label: "小说"), AppleCategoryOption(id: "tavern", label: "酒馆"),
    AppleCategoryOption(id: "asmr", label: "音声")
]

private struct HomeRefresh: ViewModifier {
    let enabled: Bool
    let refresh: @MainActor () -> Void
    @ViewBuilder func body(content: Content) -> some View {
        if enabled { content.refreshable { await refresh() } }
        else { content }
    }
}

private struct HomeShelfSize: EnvironmentKey {
    static let defaultValue: CGSize = .zero
}

private extension EnvironmentValues {
    var homeShelfSize: CGSize {
        get { self[HomeShelfSize.self] }
        set { self[HomeShelfSize.self] = newValue }
    }
}

// Measure the vertical scroll view, not the full display or its scrolling content.
private struct HomeShelfViewport: ViewModifier {
    @State private var size: CGSize = .zero

    func body(content: Content) -> some View {
        content
            .coordinateSpace(name: "homeShelfViewport")
            .environment(\.homeShelfSize, size)
            .background(GeometryReader { area in
                Color.clear.onAppear { size = area.size }
                    .onChange(of: area.size) { size = $0 }
            })
    }
}

private struct HomePreviewRetries {
    private(set) var failures = Set<String>()
    private var attempts: [String: Int] = [:]

    func attempt(_ key: String) -> Int { attempts[key] ?? 0 }

    mutating func report(_ key: String, attempt: Int, retryable: Bool) {
        guard self.attempt(key) == attempt else { return }
        if retryable { failures.insert(key) }
        else { failures.remove(key) }
    }

    mutating func retry(_ keys: Set<String>) {
        for key in failures.intersection(keys) {
            attempts[key, default: 0] += 1
            failures.remove(key)
        }
    }

    mutating func restrict(to keys: Set<String>) {
        failures.formIntersection(keys)
        attempts = attempts.filter { keys.contains($0.key) }
    }

    static func grouped(_ error: Error, appending: Bool) -> Bool {
        guard !appending else { return false }
        switch error {
        case SourceFailure.Network, SourceFailure.Connection, SourceFailure.Timeout,
             SourceFailure.ReceiveTimeout, SourceFailure.Dns, SourceFailure.Proxy: return true
        default: return false
        }
    }

    static func shouldAppend(request: Int, completed: Int, sameScope: Bool, hasNext: Bool) -> Bool {
        request > 0 && request != completed && sameScope && hasNext
    }
}

@MainActor private struct HomeSiteGroups: View {
    @EnvironmentObject private var displayOrder: SiteDisplayOrder
    let session: ProgressSession
    let library: SourceLibrary
    let interests: [String]
    let locale: String
    let incognito: Bool
    let revision: Int
    let tr: (String) -> String
    @Binding var selectedDomain: AppleCategoryOption?
    @Binding var returnDomain: AppleCategoryOption?
    @Binding var domainSite: String?
    let history: (String) -> Void
    let search: (String) -> Void
    let references: (String, [InstalledSite]) -> Void
    let capabilities: ([InstalledSite]) -> Void
    let open: (InstalledSite) -> Void
    @State private var sites: [InstalledSite] = []
    @State private var failed = false
    @State private var attempt = 0
    @State private var dimension = "all"
    @State private var media = "all"
    @State private var order: [String] = []
    @State private var saving = false
    @Environment(\.sizeCategory) private var textSize
    @State private var expandedDomains = Set<String>()
    @State private var hidden = Set<String>()
    @State private var afterDismiss: (() -> Void)?
    @Environment(\.dataSavingMode) private var savingMode
    private var dataSaver: Bool { !savingMode.showsHomeFeeds }
    @State private var feedRevision = 0
    @State private var previewRetries = HomePreviewRetries()
    @State private var optionsSite: InstalledSite?
    @StateObject private var translation = TranslationPage()

    private var catalogUnavailable: Bool {
        !sites.isEmpty && sites.allSatisfy { $0.unavailable == true }
    }

    @ViewBuilder private var scopeMenus: some View {
        if dimension != "all" || media != "all" {
            Button(tr("重置")) { save(dimension: "all", media: "all") }
                .buttonStyle(ParkGlassPillButtonStyle()).allowsHitTesting(!saving)
        }
        Menu {
            Button(tr("全部")) { save(dimension: "all", media: media) }
            Button(tr("二次元")) { save(dimension: "twoD", media: media) }
            Button(tr("三次元")) { save(dimension: "threeD", media: media) }
        } label: {
            Label(tr(dimension == "twoD" ? "二次元" : dimension == "threeD" ? "三次元" : "全部内容"), systemImage: "line.3.horizontal.decrease")
                .font(.caption.weight(.medium))
        }.buttonStyle(ParkGlassPillButtonStyle()).allowsHitTesting(!saving)
        Menu {
            Button(tr("全部")) { save(dimension: dimension, media: "all") }
            Button(tr("图片")) { save(dimension: dimension, media: "image") }
            Button(tr("视频")) { save(dimension: dimension, media: "video") }
            Button(tr("音频")) { save(dimension: dimension, media: "voice") }
            Button(tr("其他")) { save(dimension: dimension, media: "other") }
        } label: {
            Label(tr(["image":"图片","video":"视频","voice":"音频","other":"其他"][media] ?? "全部类型"), systemImage: "square.stack")
                .font(.caption.weight(.medium))
        }.buttonStyle(ParkGlassPillButtonStyle()).allowsHitTesting(!saving)
    }

    private var categories: [AppleCategoryOption] {
        discoveryDomains(order: order, dimension: dimension, media: media).compactMap { id in
            appleCategoryOptions.first { $0.id == id }
        }
    }

    private func save(dimension: String, media: String) {
        guard !saving else { return }
        saving = true
        Task {
            defer { saving = false }
            do {
                try await session.setDiscoveryScope(dimension: dimension, media: media)
                self.dimension = dimension
                self.media = media
                failed = false
            } catch { failed = true }
        }
    }

    var body: some View {
        let visibleCategories = categories.filter { option in
            let rows = displayOrder.ordered(sites.filter { $0.isBrowsableSite && $0.category == option.id })
            let catalogs = displayOrder.ordered(sites.filter { $0.offersReference(in: option.id) })
            return (!rows.isEmpty || !catalogs.isEmpty) && (interests.isEmpty || interests.contains(option.id))
        }
        let previewKeys = Set(visibleCategories.flatMap { option -> [String] in
            guard !dataSaver else { return [] }
            let rows = displayOrder.ordered(sites.filter { $0.isBrowsableSite && $0.category == option.id })
            return rows.prefix(expandedDomains.contains(option.id) ? rows.count : 1)
                .filter { !hidden.contains($0.key) && $0.entryFeed != nil }.map(\.key)
        })
        let failures = previewRetries.failures.intersection(previewKeys)
        VStack(alignment: .leading, spacing: 14) {
            if dataSaver {
                Text(tr(savingMode.searchOnlySources
                    ? "主页和域页仅显示站点入口；站点页不自动加载作品，只响应搜索"
                    : "主页和域页仅显示站点入口，进入站点后再加载作品"))
                    .font(.caption).foregroundStyle(.secondary)
            }
            if #available(iOS 16, macOS 13, *), !textSize.isAccessibilityCategory {
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 10) {
                        TranslationControls(page: translation, tr: tr)
                        Spacer(minLength: 0)
                        scopeMenus
                    }
                    ParkFlowLayout(spacing: 10, lineSpacing: ParkGap.s) {
                        TranslationControls(page: translation, tr: tr)
                        scopeMenus
                    }
                }
            } else {
                VStack(alignment: .leading, spacing: ParkGap.s) {
                    TranslationControls(page: translation, tr: tr)
                    scopeMenus
                }
            }
            if failures.count > 1 {
                Button {
                    previewRetries.retry(failures)
                } label: {
                    Label(tr("重试失败的站点") + " · " + String(failures.count), systemImage: "arrow.clockwise")
                }
                .buttonStyle(ParkGlassPillButtonStyle())
            }
            if failed || catalogUnavailable {
                Button(tr("站点加载失败，请重试")) { attempt += 1 }.buttonStyle(ParkGlassPillButtonStyle())
            }
            LazyVStack(alignment: .leading, spacing: 20) {
                ForEach(visibleCategories) { option in
                    let rows = displayOrder.ordered(sites.filter { $0.isBrowsableSite && $0.category == option.id })
                    let isExpanded = expandedDomains.contains(option.id)
                    VStack(alignment: .leading, spacing: 12) {
                        HStack(spacing: 10) {
                            Text(tr(option.label)).font(.title3.bold()).foregroundStyle(.primary)
                            Spacer()
                            if let first = rows.first, rows.count > 1 {
                                Menu {
                                    ForEach(rows) { site in
                                        Button(site.name ?? site.key) {
                                            guard site.key != first.key else { return }
                                            update {
                                                try await session.moveSite(library, key: site.key, anchor: first.key, after: false)
                                                displayOrder.clear()
                                                NotificationCenter.default.post(name: .parkSiteOrderChanged, object: nil)
                                            }
                                        }
                                    }
                                } label: {
                                    Image(systemName: "slider.horizontal.3")
                                        .font(.subheadline)
                                        .foregroundStyle(.secondary)
                                }
                            }
                            if rows.count > 1 {
                                Button(tr(isExpanded ? "收起" : "展开")) {
                                    ParkHaptics.selection()
                                    update {
                                        expandedDomains = Set(try await session.setHomeDomain(option.id, expanded: !isExpanded))
                                    }
                                }
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                                .buttonStyle(.plain)
                            }
                            Button(tr("进入域")) {
                                ParkHaptics.light()
                                domainSite = nil
                                selectedDomain = option
                            }
                            .font(.subheadline.weight(.medium))
                            .foregroundStyle(.secondary)
                            .buttonStyle(.plain)
                            .accessibilityIdentifier("domain-entry:" + option.id)
                        }
                        Divider().opacity(0.45)
                        ForEach(rows.prefix(isExpanded ? rows.count : 1)) { site in
                            let previewVisible = !dataSaver && !hidden.contains(site.key) && site.entryFeed != nil
                            VStack(alignment: .leading, spacing: 10) {
                                HStack(spacing: 10) {
                                    Button { open(site) } label: {
                                        HStack(spacing: 10) {
                                            ParkSiteBadge(name: site.name ?? site.key, size: 24)
                                            Text(site.name ?? site.key).font(.subheadline.weight(.semibold)).foregroundStyle(.primary)
                                            Spacer()
                                            Text(tr("进入")).font(.caption).foregroundStyle(.secondary)
                                            Image(systemName: "chevron.forward").font(.caption2).foregroundStyle(.tertiary)
                                        }.contentShape(Rectangle())
                                    }
                                    .buttonStyle(.plain)
                                    .contextMenu {
                                        Button(tr("站点设置")) { optionsSite = site }
                                        visibilityButton(site)
                                    }
                                    if !dataSaver && site.entryFeed != nil {
                                        Button {
                                            update { hidden = Set(try await session.setHomeSite(site.key, visible: hidden.contains(site.key))) }
                                        } label: {
                                            Image(systemName: hidden.contains(site.key) ? "eye.slash" : "eye")
                                                .font(.subheadline)
                                                .foregroundStyle(.secondary)
                                                .frame(width: 44, height: 44)
                                        }
                                        .buttonStyle(.plain)
                                        .accessibilityLabel(Text(tr("显示该站点的作品并自动加载")))
                                        .accessibilityAddTraits(hidden.contains(site.key) ? [] : [.isSelected])
                                    }
                                }
                                if previewVisible {
                                    let generation = previewRetries.attempt(site.key)
                                    HomeFeedPreview(session: session, library: library, site: site, locale: locale,
                                                    incognito: incognito, tr: tr, translation: translation, revision: feedRevision,
                                                    retryPreviews: generation,
                                                    reportFailure: { retryable in
                                                        previewRetries.report(site.key, attempt: generation, retryable: retryable)
                                                    })
                                }
                            }
                        }
                    }
                    .background(LibraryRowMarker(area: .discovery, section: option.id))
                    .id(option.id)
                }
            }
        }
        .preference(key: AvailableHomeDomains.self, value: visibleCategories.map(\.id))
        // Lazily unmounted rows retain their failure until retried or removed from this scope.
        .onChange(of: previewKeys) { keys in previewRetries.restrict(to: keys) }
        .onChange(of: incognito) { _ in previewRetries = HomePreviewRetries() }
        .onChange(of: locale) { _ in previewRetries = HomePreviewRetries() }
        .onChange(of: feedRevision) { _ in previewRetries = HomePreviewRetries() }
        .onChange(of: revision) { _ in
            if !dataSaver { feedRevision += 1 }
            attempt += 1
        }.onReceive(NotificationCenter.default.publisher(for: .parkSiteOrderChanged)) { _ in
            attempt += 1
        }.onReceive(NotificationCenter.default.publisher(for: .parkHomeSiteVisibilityChanged)) { _ in
            attempt += 1
        }.task(id: attempt) {
            do {
                let settings = try await session.privacySettings()
                let values = try await session.installedSites(library)
                try Task.checkCancellation()
                dimension = settings.homeDimension ?? "all"
                media = settings.homeMedia ?? "all"
                order = settings.domainOrder ?? []
                expandedDomains = Set(settings.homeExpandedDomains ?? [])
                hidden = Set(settings.homeHiddenSources ?? [])
                sites = values
                capabilities(values)
                failed = false
            } catch { if !Task.isCancelled { failed = true } }
        }.parkSheet(item: $optionsSite) { site in
            SiteSettingsPage(session: session, library: library, site: site, locale: locale, tr: tr,
                             changed: { attempt += 1 }, signedIn: { optionsSite = nil })
        }
        #if os(iOS)
        .parkFullScreenCover(item: $selectedDomain, onDismiss: continueFromDomain) { option in
            domainPage(for: option)
        }
        #else
        .parkSheet(item: $selectedDomain, onDismiss: continueFromDomain) { option in
            domainPage(for: option).frame(minWidth: 520, minHeight: 460)
        }
        #endif
    }

    private func leaveDomain(_ option: AppleCategoryOption, site: String? = nil, then action: @escaping () -> Void) {
        returnDomain = option
        domainSite = site ?? domainSite
        afterDismiss = action
        selectedDomain = nil
    }

    private func continueFromDomain() {
        let action = afterDismiss
        afterDismiss = nil
        action?()
    }

    @ViewBuilder private func domainPage(for option: AppleCategoryOption) -> some View {
        let rows = displayOrder.ordered(sites.filter { $0.isBrowsableSite && $0.category == option.id })
        let catalogs = displayOrder.ordered(sites.filter { $0.offersReference(in: option.id) })
        VStack(alignment: .leading, spacing: 0) {
            ParkSubpageHeader(title: tr(option.label), backLabel: tr("返回"), back: { selectedDomain = nil }) {
                Button { if !dataSaver { feedRevision += 1 }; attempt += 1 } label: {
                    Image(systemName: "arrow.clockwise")
                }.buttonStyle(ParkCircleGlassButtonStyle())
            }
            HStack(spacing: 10) {
                Button { leaveDomain(option) { search(option.id) } } label: {
                    Label(tr("搜索"), systemImage: "magnifyingglass").lineLimit(1)
                }
                .buttonStyle(ParkGlassPillButtonStyle())
                .accessibilityIdentifier("domain-search:" + option.id)
                Spacer(minLength: 0)
                Menu {
                    Button { leaveDomain(option) { history(option.id) } } label: {
                        Label(tr("浏览历史"), systemImage: "clock")
                    }
                    .accessibilityIdentifier("domain-history:" + option.id)
                    if !catalogs.isEmpty {
                        Button { leaveDomain(option) { references(option.id, catalogs) } } label: {
                            Label(tr("搜索作品资料"), systemImage: "doc.text.magnifyingglass")
                        }
                        .accessibilityIdentifier("domain-references:" + option.id)
                    }
                    if let first = rows.first, rows.count > 1 {
                        Menu {
                            ForEach(rows) { site in
                                Button(site.name ?? site.key) {
                                    guard site.key != first.key else { return }
                                    update {
                                        try await session.moveSite(library, key: site.key, anchor: first.key, after: false)
                                        displayOrder.clear()
                                        NotificationCenter.default.post(name: .parkSiteOrderChanged, object: nil)
                                    }
                                }
                                .accessibilityIdentifier("featured-site:" + site.key)
                            }
                        } label: {
                            Label(tr("选择展示站点"), systemImage: "slider.horizontal.3")
                        }
                        .accessibilityIdentifier("choose-featured-site:" + option.id)
                    }
                } label: {
                    Label(tr("更多"), systemImage: "ellipsis.circle")
                        .labelStyle(.iconOnly)
                }.buttonStyle(ParkCircleGlassButtonStyle())
            }
            .parkGlassGroup(spacing: 10)
            .padding(.horizontal)
            .padding(.bottom, 10)
            Divider()
            ScrollViewReader { proxy in
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 14) {
                        ForEach(rows) { site in
                            VStack(alignment: .leading, spacing: 10) {
                                Button {
                                    leaveDomain(option, site: site.key) { open(site) }
                                } label: {
                                    HStack(spacing: 10) {
                                        ParkSiteBadge(name: site.name ?? site.key, size: 26)
                                        Text(site.name ?? site.key).font(.headline).foregroundStyle(.primary)
                                        Spacer()
                                        Text(tr("进入")).font(.caption).foregroundStyle(.secondary)
                                        Image(systemName: "chevron.forward").font(.caption).foregroundStyle(.tertiary)
                                    }.contentShape(Rectangle())
                                }
                                .buttonStyle(.plain)
                                .contextMenu {
                                    Button(tr("站点设置")) { optionsSite = site }
                                    visibilityButton(site)
                                }
                                if !dataSaver && !hidden.contains(site.key) && site.entryFeed != nil {
                                    HomeFeedPreview(session: session, library: library, site: site, locale: locale,
                                                    incognito: incognito, tr: tr, translation: translation, revision: feedRevision)
                                }
                            }
                            .padding(14)
                            .parkSurfaceCard(cornerRadius: 16)
                            .id(site.key)
                        }
                    }
                    .padding(.horizontal, 16)
                    .padding(.vertical, 12)
                }
                .onAppear {
                    if let domainSite { proxy.scrollTo(domainSite, anchor: .top) }
                }
            }
            .modifier(HomeShelfViewport())
        }
        .parkPageSurface()
    }

    private func visibilityButton(_ site: InstalledSite) -> some View {
        Toggle(tr("显示该站点的作品并自动加载"), isOn: Binding(get: { !hidden.contains(site.key) }, set: { visible in
            update { hidden = Set(try await session.setHomeSite(site.key, visible: visible)) }
        }))
    }

    private func update(_ change: @escaping () async throws -> Void) {
        guard !saving else { return }
        saving = true
        Task {
            defer { saving = false }
            do { try await change(); failed = false } catch { failed = true }
        }
    }
}

@MainActor private struct HomeFeedPreview: View {
    let session: ProgressSession
    let library: SourceLibrary
    let site: InstalledSite
    let locale: String
    let incognito: Bool
    let tr: (String) -> String
    @ObservedObject var translation: TranslationPage
    let revision: Int
    var retryPreviews: Int = 0
    var reportFailure: ((Bool) -> Void)? = nil
    @StateObject private var prompt = SitePrompt()
    @State private var works: [SiteWork] = []
    @State private var selected: SiteWork?
    @State private var loadError = "加载失败"
    @State private var failed = false
    @State private var retry = 0
    @State private var manualRetry = false
    @State private var loading = true
    @State private var loadingMore = false
    @State private var hasNext = false
    @State private var cursor: String?
    @State private var pageNumber = 1
    @State private var appendRevision = 0
    @State private var showingSnapshot = false
    @State private var completedAppend = -1
    @State private var lastSuccess: Date?
    @State private var loadedScope: String?
    @State private var seenIDs = Set<String>()
    @State private var emptyPages = 0
    @State private var paused = false
    @State private var cursorHistory = Set<String>()
    @Environment(\.sizeCategory) private var textSize
    @Environment(\.homeShelfSize) private var viewport
    @Environment(\.scenePhase) private var phase
    @Environment(\.blurCovers) private var blurCovers
    @ScaledMetric(relativeTo: .subheadline) private var titleLine: CGFloat = 19

    private func shelfWidth(aspect: CGFloat) -> CGFloat {
        if textSize.isAccessibilityCategory { return 192 }
        let regular: CGFloat = aspect > 1 ? 184 : 112
        guard viewport.width > viewport.height, viewport.height > 0 else { return regular }
        let textCovers = site.mediaType == "novel" && !blurCovers &&
            works.allSatisfy { ($0.cover ?? "").isEmpty && $0.coverBlurred != true }
        let lines: CGFloat = site.category == "live" || textCovers ? 0 : (site.mediaType == "game" ? 5 : 4)
        // Site header, surrounding margins and the caption below the image.
        let height = viewport.height - 84 - lines * titleLine
        let minimum: CGFloat = aspect > 1 ? 144 : (textCovers ? 104 : 96)
        return min(regular, max(minimum, floor(height * aspect)))
    }

    @ViewBuilder private var shelfFooter: some View {
        if hasNext && !paused {
            ProgressView()
                .padding(.vertical, ParkGap.m)
                .background(GeometryReader { tail in
                    // A lazy row may mount its footer early, or keep it mounted over several short pages.
                    let bounds = CGRect(origin: .zero, size: viewport)
                    let nearEnd = bounds.insetBy(dx: -viewport.width / 2, dy: 0)
                        .intersects(tail.frame(in: .named("homeShelfViewport")))
                    let ready = nearEnd && phase == .active && selected == nil &&
                        !loadingMore && completedAppend == appendRevision
                    Color.clear.task(id: ready ? pageNumber : nil) {
                        guard ready, !Task.isCancelled, completedAppend == appendRevision else { return }
                        appendRevision += 1
                    }
                })
        } else {
            ParkAutoLoadFooter(hasNext: hasNext, loading: loadingMore, paused: paused,
                               error: nil, totalLoaded: works.count, tr: tr) {
                guard hasNext, !loadingMore, completedAppend == appendRevision else { return }
                emptyPages = 0
                appendRevision += 1
            }
        }
    }

    var body: some View {
        let aspect = ParkAspect.batchAspect(for: works, mediaType: site.mediaType, category: site.category)
        let width = shelfWidth(aspect: aspect)
        return VStack(alignment: .leading, spacing: ParkGap.s) {
            if loading && works.isEmpty {
                ParkShelfSkeleton(aspect: aspect, cardWidth: width)
                    .padding(.horizontal, -ParkGap.page)
                    .accessibilityHidden(true)
            }
            ScrollView(.horizontal, showsIndicators: false) {
                LazyHStack(alignment: .top, spacing: ParkGap.m) {
                    ForEach(works) { work in
                        let compact = (work.mediaKind ?? site.mediaType) == "voice" && (work.cover ?? "").isEmpty
                        Button { selected = work } label: {
                            ParkTileLabel(session: session, site: site, work: work, aspect: aspect, tr: tr,
                                          compactAudio: compact) {
                                RemoteText(original: work.title, dictionary: nil, session: session,
                                           library: library, locale: locale, page: translation,
                                           bookTitle: (work.mediaKind ?? site.mediaType) == "novel" && (work.cover ?? "").isEmpty)
                            }
                            .frame(width: compact ? (textSize.isAccessibilityCategory ? 300 : 252) : width,
                                   alignment: .leading)
                        }.buttonStyle(.plain).disabled(!site.detail)
                    }
                    if !failed && !loading {
                        shelfFooter.frame(width: 132)
                    }
                }
            }
            if !loading && !failed && works.isEmpty && !hasNext {
                Text(tr("暂无内容")).font(.subheadline).foregroundStyle(.secondary)
            }
            if failed {
                Button {
                    // A failed next page still owns the last successful cursor and shelf.
                    reportFailure?(false)
                    manualRetry = true
                    retry += 1
                } label: {
                    Label(tr(loadError) + " · " + tr("重试"), systemImage: "arrow.clockwise")
                        .multilineTextAlignment(.leading)
                        .frame(minHeight: 44)
                }
            }
        }
        .task(id: "\(revision)/\(retry)/\(retryPreviews)/\(appendRevision)/\(incognito)/\(locale)/\(site.entryFeed?.key ?? "")") {
            let partition: String? = incognito ? nil : (try? await session.previewPartition(library, source: site.key))
            guard !Task.isCancelled else { return }
            let identity = "\(site.key)|\(site.entryFeed?.key ?? "")|\(locale)|\(partition ?? "")"
            let scope = "\(identity)|\(incognito)|\(revision)"
            if partition != nil, loadedScope == scope, !manualRetry, !failed,
               completedAppend == appendRevision, let lastSuccess,
               (0...900).contains(Date().timeIntervalSince(lastSuccess)) { return }
            let append = HomePreviewRetries.shouldAppend(request: appendRevision, completed: completedAppend,
                                                          sameScope: loadedScope == scope, hasNext: hasNext)
            if partition == nil {
                await HomePreviewCache.shared.clear(site: site.key)
                guard !Task.isCancelled else { return }
            }
            failed = false
            if append {
                loadingMore = true
            } else {
                loading = true
                loadingMore = false
                // Cached rows are placeholders, not a previous page of the new response.
                completedAppend = -1
                lastSuccess = nil
                if partition == nil {
                    works = []
                } else {
                    let preview = await HomePreviewCache.shared.load(site: site.key, identity: identity)
                    guard !Task.isCancelled else { return }
                    works = preview
                }
                showingSnapshot = !works.isEmpty
                seenIDs.removeAll()
                loadedScope = scope
                pageNumber = 1
                cursor = nil
                hasNext = false
                paused = false
                emptyPages = 0
                cursorHistory.removeAll()
            }
            defer {
                if !Task.isCancelled {
                    loading = false
                    loadingMore = false
                }
            }
            do {
                func fetch(_ ticket: ManualRead?) async throws -> SiteWorkPage {
                    try await session.sitePage(library, site: site, keyword: "", page: append ? pageNumber + 1 : 1, cursor: append ? cursor : nil, confirmation: ticket)
                }
                if !manualRetry && !append { try await Task.sleep(nanoseconds: 250_000_000) }
                // Automatic previews should not open verification sheets while scrolling.
                let page: SiteWorkPage
                if manualRetry {
                    manualRetry = false
                    page = try await prompt.perform(fetch)
                } else {
                    page = try await fetch(nil)
                }
                try Task.checkCancellation()
                reportFailure?(false)
                let incoming = (page.items + page.sections.flatMap(\.items))
                    .filter { seenIDs.insert($0.id).inserted }
                if append {
                    works.append(contentsOf: incoming)
                    pageNumber += 1
                } else {
                    works = incoming
                    showingSnapshot = false
                    if works.isEmpty && !incognito {
                        await HomePreviewCache.shared.clear(site: site.key)
                        try Task.checkCancellation()
                    }
                    pageNumber = 1
                }
                if let nextCursor = page.cursor, cursorHistory.contains(nextCursor) {
                    paused = true
                    hasNext = false
                } else {
                    if let nextCursor = page.cursor { cursorHistory.insert(nextCursor) }
                    emptyPages = incoming.isEmpty ? emptyPages + 1 : 0
                    paused = page.hasNext && emptyPages >= 3
                    cursor = page.cursor
                    hasNext = page.hasNext
                    completedAppend = appendRevision
                    lastSuccess = Date()
                    if partition != nil, !works.isEmpty {
                        await HomePreviewCache.shared.save(works: Array(works.prefix(40)), site: site.key, identity: identity)
                    }
                }
            } catch {
                if !Task.isCancelled {
                    failed = true
                    loadError = siteMessage(error)
                    reportFailure?(HomePreviewRetries.grouped(error, appending: append))
                    switch error {
                    case SourceFailure.LoginRequired, SourceFailure.AccessDenied:
                        works = []
                        hasNext = false
                        await HomePreviewCache.shared.clear(site: site.key)
                    default: break
                    }
                }
            }
        }.siteConfirmation(prompt, tr: tr)
        .parkSheet(item: $selected) { work in
            SiteDetails(session: session, library: library, site: site, workId: work.id, preview: showingSnapshot ? nil : work, locale: locale,
                        incognito: incognito, tr: tr, close: { selected = nil })
            #if os(macOS)
            .frame(minWidth: 440, minHeight: 360)
            #endif
        }
    }
}

private struct MissingRestoredSite:Identifiable {
    let source:RestoredSource
    var id:String {source.key}
}

@MainActor private struct RestoredSiteReviewPage:View {
    let item:MissingRestoredSite
    let session:ProgressSession
    let tr:(String)->String
    let close:()->Void
    let resolved:()->Void
    @State private var candidate:BundledRestoreCandidate?
    @State private var review:BundledRestoreReview?
    @State private var loading=true
    @State private var busy=false
    @State private var failed=false
    @State private var confirm=false
    @State private var attempt=0
    @State private var checking:Task<Void,Never>?

    var body:some View {
        VStack(alignment:.leading,spacing:12) {
            HStack{Text(tr("内置站点")).font(.headline);Spacer();Button(tr("返回"),action:close)}
            Text(verbatim:item.id).font(.caption).textSelection(.enabled)
            ScrollView {VStack(alignment:.leading,spacing:10) {
                if !loading, let review {reviewFields(review)}
                else if !loading, let candidate {
                    Text(verbatim:candidate.name).font(.title3)
                    Text(tr("版本")+" · "+candidate.version)
                    Text(tr("只在隔离环境中运行内置插件的注册代码；不会安装插件或访问备份中的网址。")).font(.caption)
                    Button(tr("检查内置插件")){inspect(candidate)}
                } else if !loading && !failed {Text(tr("站点未安装"))}
                if failed {
                    Text(tr("操作失败，请重试"))
                    if candidate == nil && review == nil { Button(tr("重试")){attempt += 1} }
                }
                if busy {ProgressView()}
            }.frame(maxWidth:.infinity,alignment:.leading)}.parkPageLoading(loading)
            Button(tr("跳过"),action:resolved)
        }.padding().disabled(busy)
        .interactiveDismissDisabled(busy)
        .task(id:attempt){await previewIndex()}
        .onDisappear{checking?.cancel()}
        .confirmationDialog(tr("安装站点「{value0}」？").replacingOccurrences(of:"{value0}",with:item.id),
            isPresented:$confirm,titleVisibility:.visible) {
            if let review {Button(tr("信任并安装")){install(review)}}
            Button(tr("取消"),role:.cancel){}
        }
    }
    @ViewBuilder private func reviewFields(_ grant:BundledRestoreReview)->some View {
        Text(verbatim:grant.name).font(.title3)
        Text(tr("版本")+" · "+grant.version)
        Text(tr("声明的域名")).font(.headline)
        ForEach(grant.domains,id:\.self){Text(verbatim:$0)}
        Text(verbatim:"SHA-256: "+grant.sha256).font(.caption).textSelection(.enabled)
        Button(tr("安装")){confirm=true}
    }
    private func previewIndex() async {
        candidate=nil;review=nil;failed=false;loading=true
        defer{if !Task.isCancelled{loading=false}}
        do {
            guard let library=InstalledSources.library else{throw SiteReadError.malformed}
            let found=try await session.bundledRestoreCandidate(item.source,library:library)
            try Task.checkCancellation()
            guard found==nil || found?.key==item.id else{throw SiteReadError.malformed}
            candidate=found
        }catch{if !Task.isCancelled{failed=true}}
    }
    private func inspect(_ source:BundledRestoreCandidate) {
        guard !busy,source.key==item.id else{return}
        busy=true;failed=false
        checking=Task{
            defer{if !Task.isCancelled{busy=false}}
            do{
                let result=try await session.inspectBundledRestore(source)
                try Task.checkCancellation()
                guard result.key==item.id else{throw SiteReadError.malformed}
                review=result
            }catch{if !Task.isCancelled{failed=true}}
        }
    }
    private func install(_ grant:BundledRestoreReview) {
        guard !busy,grant.key==item.id else{return}
        busy=true;failed=false
        checking=Task{
            defer{if !Task.isCancelled{busy=false}}
            do{
                try await session.installBundledRestore(grant)
                try Task.checkCancellation();resolved()
            }catch{if !Task.isCancelled{review=nil;failed=true}}
        }
    }
}

@MainActor private struct AppleBackupSettings: View {
    let session: ProgressSession
    let tr: (String) -> String
    let didRestore: () async -> Void
    @EnvironmentObject private var downloads: DownloadQueue
    @State private var open = false
    @State private var creating = false
    @State private var picking = false
    @State private var selectedBackup: URL?
    @State private var selectedSize: Int?
    private func readSelectedSize() async {
        selectedSize = nil
        guard let url = selectedBackup else { return }
        let size = await Task.detached { () -> Int? in
            let granted = url.startAccessingSecurityScopedResource()
            defer { if granted { url.stopAccessingSecurityScopedResource() } }
            return try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize
        }.value
        if !Task.isCancelled && url == selectedBackup { selectedSize = size }
    }
    @State private var retryBackup: URL?
    @State private var restored = false
    @State private var missingSites = [MissingRestoredSite]()
    @State private var reviewingSite:MissingRestoredSite?
    @State private var removing: URL?
    @State private var files: [URL] = []
    @State private var hours = 24
    @State private var copies = 3
    @State private var library = true
    @State private var settings = true
    @State private var sources = true
    @State private var credentials = false
    @State private var encrypt = true
    @State private var password = ""
    @State private var confirmation = ""
    @State private var message: String?
    @State private var busy = false
    @State private var savingPreference = false
    @State private var failed = false

    private func restore(_ url: URL, password: String?) {
        guard !busy else { return }
        busy = true; failed = false; message = nil; restored = false; retryBackup = nil; missingSites = []; reviewingSite=nil
        Task {
            defer { busy = false }
            do {
                guard let siteLibrary = InstalledSources.library else { throw SiteReadError.malformed }
                let missing = try await session.restoreBackup(from: url, library: siteLibrary, password: password)
                var keys=Set<String>()
                missingSites=missing.filter{!$0.key.isEmpty && keys.insert($0.key).inserted}
                    .sorted{$0.key<$1.key}.map{MissingRestoredSite(source:$0)}
            } catch StorageError.InvalidBackup {
                message = "密码或本机密钥不匹配，或备份文件无效。"
                retryBackup = url
                return
            } catch {
                failed = true; retryBackup = url
                return
            }
            // 导入已提交，不因后续刷新失败而提示再次导入同一文件。
            restored = true
            downloads.refresh()
            await didRestore()
            do { try await refresh() } catch { failed = true }
        }
    }

    private func refresh() async throws {
        let prefs = try await session.backupPreferences()
        hours = prefs.autoBackupHours ?? 24
        copies = prefs.autoBackupKeep ?? 3
        files = try await session.localBackups()
    }
    private func change(preference: Bool = false, _ operation: @escaping () async throws -> Void) {
        guard !busy else { return }
        busy = true
        savingPreference = preference
        failed = false
        message = nil
        Task {
            defer { busy = false; savingPreference = false }
            do { try await operation(); try await refresh() }
            catch StorageError.InvalidBackup { message = "密码或本机密钥不匹配，或备份文件无效。" }
            catch { failed = true }
        }
    }

    var body: some View {
        Section { Button(tr("备份与恢复")) {
            restored = false; failed = false; message = nil; retryBackup = nil; missingSites = []; reviewingSite=nil; open = true
        } }
            .parkSheet(isPresented: $open) {
                VStack(alignment: .leading) {
                    HStack {
                        Text(tr("备份与恢复")).font(.headline)
                        Spacer()
                        Button(tr("完成")) { if !busy { open = false } }.disabled(busy && !savingPreference)
                    }.padding()
                    List {
                        Button(tr("创建备份")) {
                            library = true; settings = true; sources = true; credentials = false
                            encrypt = true; password = ""; confirmation = ""
                            creating = true
                        }.accessibilityIdentifier("backup-create")
                        Button(tr("从文件恢复")) { picking = true }
                            .accessibilityIdentifier("backup-import")
                        Text(tr("新自动备份使用本机密钥加密，仅可在本机恢复。")).font(.footnote)
                        if let url = retryBackup {
                            Button(tr("重试")) { selectedBackup = url }
                                .accessibilityIdentifier("backup-restore-retry")
                        }
                        if restored { Text(tr("恢复完成")).accessibilityIdentifier("backup-restored") }
                        if !missingSites.isEmpty {
                            Section(header: Text(tr("未安装站点的设置已保留，安装后自动恢复"))) {
                                ForEach(missingSites) { item in
                                    Button { reviewingSite=item } label:{
                                        HStack {Text(verbatim:item.id);Spacer();Text(tr("查看"))}
                                    }.accessibilityIdentifier("backup-review-"+item.id)
                                }
                            }
                        }
                        Section {
                            Picker(tr("自动备份"), selection: Binding(get: { hours }, set: { value in
                                change(preference: true) { try await session.updateBackupInterval(value) }
                            })) {
                                ForEach([0, 12, 24, 72, 168], id: \.self) { value in
                                    Text(tr([0:"关", 12:"每 12 小时", 24:"每天", 72:"每 3 天", 168:"每周"][value]!)).tag(value)
                                }
                            }.pickerStyle(.menu)
                            Picker(tr("保留份数"), selection: Binding(get: { copies }, set: { value in
                                change(preference: true) { try await session.updateBackupRetention(value) }
                            })) {
                                ForEach([1, 2, 3, 5, 10], id: \.self) { Text(String($0)).tag($0) }
                            }.pickerStyle(.menu)
                        }
                        Section(header: Text(tr("本机备份"))) {
                            ForEach(files, id: \.self) { url in
                                VStack(alignment: .leading) {
                                    Text(url.lastPathComponent).textSelection(.enabled)
                                    HStack {
                                        FileShareButton(url: url, label: tr("分享"))
                                        Button(tr("从此备份恢复")) { selectedBackup = url }
                                            .accessibilityIdentifier("backup-restore-" + url.lastPathComponent)
                                        Button(tr("删除"), role: .destructive) { removing = url }
                                            .accessibilityIdentifier("backup-delete-" + url.lastPathComponent)
                                    }.buttonStyle(.borderless)
                                }
                            }
                        }
                    }.disabled(busy && !savingPreference).allowsHitTesting(!savingPreference)
                    if busy && !savingPreference { ProgressView().padding(.horizontal) }
                    if failed { Text(tr("操作失败，请重试")).padding(.horizontal) }
                    if let message { Text(tr(message)).padding(.horizontal) }
                }
                #if os(macOS)
                .frame(minWidth: 420, minHeight: 340)
                #endif
                .interactiveDismissDisabled(busy)
                .parkSheet(item:$reviewingSite){item in
                    RestoredSiteReviewPage(item:item,session:session,tr:tr,close:{reviewingSite=nil},
                      resolved:{missingSites.removeAll{$0.id==item.id};reviewingSite=nil}).id(item.id)
                }
                .task { do { try await refresh() } catch { failed = true } }
                .fileImporter(isPresented: $picking, allowedContentTypes: [UTType(filenameExtension: "parkbak") ?? .data]) { result in
                    switch result {
                    case .success(let url): selectedBackup = url
                    case .failure(let error):
                        if (error as NSError).code != NSUserCancelledError { failed = true }
                    }
                }
                .alert(tr("删除备份？"), isPresented: Binding(get: { removing != nil }, set: { if !$0 { removing = nil } }), presenting: removing) { url in
                    Button(tr("删除"), role: .destructive) { change { try await session.deleteBackup(url) } }
                    Button(tr("取消"), role: .cancel) {}
                } message: { Text($0.lastPathComponent) }
                .parkSheet(isPresented: Binding(get: { selectedBackup != nil }, set: { if !$0 { selectedBackup = nil } }),
                       onDismiss: { password = "" }) {
                    VStack(alignment: .leading, spacing: 12) {
                        Text(tr("恢复备份？")).font(.headline)
                        Text(verbatim: selectedBackup?.lastPathComponent ?? "")
                            .task(id: selectedBackup) { await readSelectedSize() }
                        if let selectedSize {
                            Text(ByteCountFormatter.string(fromByteCount: Int64(selectedSize), countStyle: .file) + " / 128 MiB")
                                .foregroundColor(selectedSize > BackupImportLimit.bytes ? .red : .secondary)
                        }
                        Text(tr("备份会与当前数据合并：收藏与进度保留合并规则，设置会被覆盖；如果包含登录与确认状态，也会替换对应站点的当前会话。"))
                        SecureField(tr("备份密码（本机或未加密备份留空）"), text: $password)
                        HStack {
                            Button(tr("取消"), role: .cancel) { selectedBackup = nil }
                            Spacer()
                            Button(tr("恢复")) {
                                guard let url = selectedBackup else { return }
                                selectedBackup = nil
                                restore(url, password: password.isEmpty ? nil : password)
                            }
                            .disabled((selectedSize ?? 0) > BackupImportLimit.bytes)
                            .accessibilityIdentifier("backup-restore-confirm")
                        }
                    }.padding()
                    #if os(macOS)
                    .frame(minWidth: 380, minHeight: 240)
                    #endif
                }
                .parkSheet(isPresented: $creating, onDismiss: { password = ""; confirmation = "" }) {
                    VStack(alignment: .leading) {
                        Text(tr("备份内容")).font(.headline)
                        ScrollView {
                            VStack(alignment: .leading, spacing: 12) {
                                Toggle(tr("书库"), isOn: $library)
                                Toggle(tr("应用设置"), isOn: $settings)
                                Toggle(tr("站点列表与站点设置"), isOn: $sources)
                                Toggle(tr("站点登录与确认状态"), isOn: $credentials).disabled(!sources)
                                if credentials { Text(tr("包括 Cookie、令牌、私有数据和敏感请求头。部分站点可能需要重新验证。")).font(.footnote) }
                                Toggle(tr("密码加密"), isOn: $encrypt).disabled(credentials)
                                if encrypt {
                                    Text(tr("请妥善保管密码，遗失后无法恢复备份。")).font(.footnote)
                                    SecureField(tr("备份密码"), text: $password)
                                    SecureField(tr("确认备份密码"), text: $confirmation)
                                    if !confirmation.isEmpty && !password.utf8.elementsEqual(confirmation.utf8) {
                                        Text(tr("两次输入的密码不一致")).foregroundColor(.red)
                                    }
                                } else {
                                    Text(tr("未加密的备份可被他人直接读取。")).foregroundColor(.red)
                                }
                            }
                        }
                        HStack {
                            Button(tr("取消"), role: .cancel) { creating = false }
                            Spacer()
                            Button(tr("创建备份")) {
                                let secret = encrypt ? password : nil
                                creating = false
                                change { try await session.createBackup(library: library, settings: settings, sources: sources,
                                                                         credentials: credentials, password: secret) }
                            }.disabled((!library && !settings && !sources) ||
                                      (encrypt && (password.isEmpty || !password.utf8.elementsEqual(confirmation.utf8))))
                                .accessibilityIdentifier("backup-create-confirm")
                        }
                    }.padding()
                    .onChange(of: sources) { if !$0 { credentials = false } }
                    .onChange(of: credentials) { if $0 { encrypt = true } }
                    #if os(macOS)
                    .frame(minWidth: 380, minHeight: 330)
                    #endif
                }
            }
    }
}

private extension Notification.Name {
    static let parkComicImageOptions = Notification.Name("park.comic.image-options.changed")
}
@MainActor private struct AppleReaderImageSettings:View {
    let session:ProgressSession
    let tr:(String)->String
    let section: AppleSettingsSection
    @State private var concurrency=6
    @State private var preload=4
    @State private var clean=false
    @State private var confirm=false
    @State private var busy=false
    @State private var ready=false
    @State private var failed=false
    @State private var retry=0
    private enum Change {case concurrency(Int),preload(Int),deleteRead(Bool)}
    private func save(_ change:Change) {
        guard ready,!busy else{return}
        busy=true
        Task {
            defer {busy=false}
            do{
                switch change {
                case .concurrency(let n):try await session.setReaderImageConcurrency(n);concurrency=n
                case .preload(let n):try await session.setReaderPreloadPages(n);preload=n
                case .deleteRead(let b):try await session.setDeleteAfterRead(b);clean=b
                }
                failed=false
                NotificationCenter.default.post(name:.parkComicImageOptions,object:nil)
            }catch{failed=true}
        }
    }
    var body:some View {
        Section {
            if section == .network {
                Stepper(tr("每个站点的图片并发数")+" · "+String(concurrency),
                    value:Binding(get:{concurrency},set:{save(.concurrency($0))}),in:2...12)
                    .disabled(!ready).allowsHitTesting(!busy)
            } else if section == .reading {
                Stepper(tr("预加载页数")+" · "+String(preload),
                    value:Binding(get:{preload},set:{save(.preload($0))}),in:0...10)
                    .disabled(!ready).allowsHitTesting(!busy)
            } else {
                Toggle(tr("读完后删除"),isOn:Binding(get:{clean},set:{value in
                    guard !busy else { return }
                    if value {confirm=true} else{save(.deleteRead(false))}
                })).disabled(!ready).allowsHitTesting(!busy)
                Text(tr("章节被标记为已读后删除它的下载（本地导入的作品除外）")).font(.caption)
            }
            if failed {Button(tr("重试")){retry += 1}}
        }.confirmationDialog(tr("读完后删除"),isPresented:$confirm,titleVisibility:.visible) {
            Button(tr("读完后删除"),role:.destructive){save(.deleteRead(true))}
            Button(tr("取消"),role:.cancel){}
        }message:{Text(tr("章节被标记为已读后删除它的下载（本地导入的作品除外）"))}
        .onReceive(NotificationCenter.default.publisher(for:.parkComicImageOptions)){_ in retry += 1}
        .task(id:retry){
            do{let opt=try await session.readerImageOptions();try Task.checkCancellation()
                concurrency=opt.concurrency;preload=opt.preload;clean=opt.deleteAfterRead;ready=true;failed=false
            }catch{if !Task.isCancelled{failed=true}}
        }
    }
}

@MainActor private struct AppleStorageSettings: View {
    let session: ProgressSession
    let tr: (String) -> String
    @EnvironmentObject private var downloads: DownloadQueue
    @State private var confirming = false
    @State private var choosingSite = false
    @State private var sites: [ProgressSession.ManagedSite] = []
    @State private var chosen = ""
    @State private var busy = false
    @State private var feedback = ""

    private func perform(_ operation: @escaping () async throws -> String) {
        guard !busy else { return }
        busy = true
        feedback = ""
        Task {
            defer { busy = false }
            do { feedback = try await operation() }
            catch { feedback = tr("保存失败，请重试") }
        }
    }

    var body: some View {
        Section(header: Text(tr("存储空间"))) {
            ForEach([true, false], id: \.self) { home in
                Button(tr(home ? "主页数据缓存" : "媒体缓存")) {
                    perform {
                        try await session.clearCache(home: home)
                        if home { await HomePreviewCache.shared.clearAll() }
                        return tr("缓存已清除")
                    }
                }
            }
            Button(tr("删除已读章节的下载")) { confirming = true }
                .alert(tr("删除已读章节的下载"), isPresented: $confirming) {
                    Button(tr("取消"), role: .cancel) {}
                    Button(tr("删除"), role: .destructive) {
                        perform {
                            let count = try await downloads.removeRead(fallback: session)
                            return tr("已删除 {value0} 个章节").replacingOccurrences(of: "{value0}", with: String(count))
                        }
                    }
                } message: { Text(tr("只删除标记为已读的漫画章节，本地导入不受影响")) }
            Button(tr("清除某个站点的 Cookie")) {
                perform {
                    guard let library = InstalledSources.library else { throw SiteReadError.malformed }
                    sites = try await session.managedSites(library)
                    chosen = ""
                    choosingSite = true
                    return ""
                }
            }
            .parkSheet(isPresented: $choosingSite) {
                VStack(alignment: .leading, spacing: 12) {
                    Text(tr("清除哪个站点的 Cookie？")).font(.headline)
                    Picker(tr("站点"), selection: $chosen) {
                        Text(verbatim: "—").tag("")
                        ForEach(sites) { site in Text(site.name).tag(site.id) }
                    }.pickerStyle(.menu)
                    HStack {
                        Button(tr("取消")) { choosingSite = false }
                        Button(tr("清除"), role: .destructive) {
                            let selected = sites.first { $0.id == chosen }
                            guard let selected, let library = InstalledSources.library else { return }
                            choosingSite = false
                            perform {
                                try await session.clearCookies(library, source: selected.id)
                                return tr("已清除 {value0} 的 Cookie").replacingOccurrences(of: "{value0}", with: selected.name)
                            }
                        }.disabled(chosen.isEmpty)
                    }
                }.padding()
            }
            if !feedback.isEmpty { Text(feedback) }
        }.disabled(busy)
    }
}

private struct AppleSettingsForm<Content: View>: View {
    @ViewBuilder let content: () -> Content

    var body: some View {
        #if os(macOS)
        if #available(macOS 13.0, *) {
            Form(content: content)
                .formStyle(.grouped)
        } else {
            ScrollView {
                Form(content: content).frame(maxWidth: .infinity, alignment: .leading).padding()
            }
        }
        #else
        Form(content: content)
            .parkPageSurface()
        #endif
    }
}

@MainActor private struct SiteProxyField: View {
    @ObservedObject var access: LibraryAccess
    @AppStorage(SiteProxy.key) private var saved = ""
    @State private var draft = ""

    var body: some View {
        let value = draft.trimmingCharacters(in: .whitespacesAndNewlines)
        let invalid = !value.isEmpty && SiteProxy.parse(value) == nil
        VStack(alignment: .leading, spacing: 6) {
            Text(access.tr("HTTP 代理"))
            HStack {
                TextField("192.168.1.1:8080", text: $draft)
                    .disableAutocorrection(true)
                    #if os(iOS)
                    .textInputAutocapitalization(.never)
                    .keyboardType(.URL)
                    #endif
                Button(access.tr("保存")) {
                    saved = value
                    draft = value
                }.disabled(invalid || value == saved)
            }
            Text(access.tr(invalid ? "代理地址格式无效，请填写主机:端口" : "填写主机:端口，留空跟随系统。"))
                .font(.footnote).foregroundColor(invalid ? .red : .secondary)
            if #unavailable(iOS 17.0, macOS 14.0) {
                Text(access.tr("此系统版本的内置浏览器仍跟随系统代理。"))
                    .font(.footnote).foregroundStyle(.secondary)
            }
        }.onAppear { draft = saved }
    }
}

@MainActor private struct AppleSettingsPanel: View {
    @ObservedObject var access: LibraryAccess
    @AppStorage("siteDoh") private var siteDoh = ""
    @State private var dohDraft = ""
    @AppStorage("siteDnsFallback") private var siteDnsFallback = false
    let section: AppleSettingsSection
    let session: ProgressSession?
    @ObservedObject var backupStatus: ScheduledBackupStatus
    var hideHeader = false
    let back: () -> Void
    private let allCategories = Set(appleCategoryOptions.map { $0.id })
    private var categories: Set<String> {
        guard let saved = access.privacy?.homeCategories, !saved.isEmpty else { return allCategories }
        return Set(saved)
    }
    @State private var dictionaries = false
    @State private var searchTranslationSettings=false
    @State private var shortVideoSettings = false
    @State private var runtimeLog = false
    @State private var subscriptionSettings = false
    #if os(macOS)
    @State private var displaySettingsFailed = false
    #endif

    private let accents: [(UInt32,String)] = [
        (0xFFC96442,"陶土"),(0xFFB8862F,"琥珀"),(0xFF5F8A62,"青苔"),(0xFF4F6FB8,"靛蓝"),(0xFF8A5C9E,"梅紫"),(0xFFC25878,"樱粉")
    ]


    @ViewBuilder private var appearanceSettings: some View {
        Section(header: Text(access.tr("外观"))) {
            Picker(access.tr("主题"), selection: Binding(get: { access.privacy?.themeMode ?? 0 }, set: { mode in
                Task { await access.updatePreference("themeMode", json: String(mode)) }
            })) {
                Text(access.tr("跟随系统")).tag(0); Text(access.tr("浅色")).tag(1); Text(access.tr("深色")).tag(2)
            }.pickerStyle(.menu).accessibilityIdentifier("settings-theme")
            Picker(access.tr("强调色"), selection: Binding(get: { access.privacy?.seedColor ?? 0 }, set: { selected in
                Task { await access.updatePreference("seedColor", json: String(selected)) }
            })) {
                Text(access.tr("跟随系统")).tag(UInt32(0))
                if let saved = access.privacy?.seedColor, saved != 0, !accents.contains(where: { $0.0 == saved }) {
                    Text(access.tr("当前")).tag(saved)
                }
                ForEach(accents, id: \.0) { color, name in
                    Label { Text(access.tr(name)) } icon: { Circle().fill(Color(parkRGB: color)).frame(width: 12,height: 12) }
                        .tag(color)
                }
            }.pickerStyle(.menu).accessibilityIdentifier("settings-accent")
        }
        Section(header: Text(access.tr("语言"))) {
            Picker(access.tr("界面语言"), selection: Binding(
                get: { access.privacy?.language.flatMap { $0 == "system" ? nil : $0 } ?? "" },
                set: { value in
                    guard let encoded = try? JSONEncoder().encode(value) else { return }
                    Task { await access.updatePreference("language", json: String(decoding: encoded, as: UTF8.self)) }
                }
            )) {
                Text(access.tr("跟随系统")).tag("")
                Text("简体中文").tag("zh-Hans")
                Text("繁體中文").tag("zh-Hant")
                Text("English").tag("en")
                Text("日本語").tag("ja")
                Text("한국어").tag("ko")
                Text("Español").tag("es")
                Text("Русский").tag("ru")
                Text("العربية").tag("ar")
            }.pickerStyle(.menu).accessibilityIdentifier("settings-language")
        }
        if let session { AppleDisplaySettings(session: session, tr: access.tr) }
        Section(header: Text(access.tr("首页兴趣"))) {
            ForEach(appleCategoryOptions) { option in
                Toggle(access.tr(option.label), isOn: Binding(
                    get: { categories.contains(option.id) },
                    set: { enabled in
                        var selected = categories
                        if enabled { selected.insert(option.id) }
                        else { selected.remove(option.id) }
                        guard !selected.isEmpty,
                              let data = try? JSONEncoder().encode(selected == allCategories ? [] : selected.sorted()) else { return }
                        Task { await access.updatePreference("homeCategories", json: String(decoding: data, as: UTF8.self)) }
                    }
                )).disabled(categories.count == 1 && categories.contains(option.id))
            }
        }
        #if os(macOS)
        Section {
            Button(access.tr("屏幕刷新率")) {
                guard let panel = FileManager.default.urls(for: .preferencePanesDirectory, in: .systemDomainMask).first else {
                    displaySettingsFailed = true
                    return
                }
                displaySettingsFailed = !NSWorkspace.shared.open(panel.appendingPathComponent("Displays.prefPane"))
            }
            if displaySettingsFailed { Text(access.tr("无法打开链接")) }
        }
        #endif
    }

    @ViewBuilder private var dnsFields: some View {
        let endpoint = dohDraft.trimmingCharacters(in: .whitespacesAndNewlines)
        let valid: Bool = validSiteDoh(endpoint: endpoint)
        TextField("https://dns.google/dns-query", text: $dohDraft)
            .disableAutocorrection(true)
            .accessibilityLabel(Text(access.tr("自定义 DoH")))
            #if os(iOS)
            .textInputAutocapitalization(.never).keyboardType(.URL)
            #endif
            .onAppear { dohDraft = siteDoh }
        Button(access.tr("自定义 DoH") + " · " + access.tr("保存")) {
            if configureSiteDoh(endpoint: endpoint) { siteDoh = endpoint; dohDraft = endpoint }
        }.disabled(!valid || endpoint == siteDoh)
        Text(access.tr(valid ? "优先通过此服务解析站点和媒体域名，失败时不回退。留空恢复默认。" : "请输入有效的公网 HTTPS DoH 地址"))
            .font(.footnote).foregroundColor(valid ? .secondary : .red)
        Toggle(access.tr("备用 DNS"), isOn: $siteDnsFallback).disabled(!siteDoh.isEmpty)
        Text(access.tr("原生请求解析失败时，通过 HTTPS 将站点或媒体域名发送给 Google。"))
            .font(.footnote).foregroundStyle(.secondary)
    }

    @ViewBuilder private var networkSettings: some View {
        Section(header: Text(access.tr("网络"))) {
            Toggle(access.tr("启动时检查插件更新"), isOn: Binding(
                get: { access.privacy?.autoSourceUpdates != false },
                set: { enabled in Task { await access.updatePrivacy("autoSourceUpdates", enabled: enabled) } }
            ))
            SiteProxyField(access: access)
            dnsFields
            Picker(access.tr("省流量模式"), selection: Binding(
                get: { access.privacy?.savingMode ?? .off },
                set: { (mode: DataSavingMode) in
                    Task { await access.updatePreference("dataSavingMode", json: "\"\(mode.rawValue)\"") }
                })) {
                Text(access.tr("关")).tag(DataSavingMode.off)
                Text(access.tr("普通省流")).tag(DataSavingMode.standard)
                Text(access.tr("超级省流")).tag(DataSavingMode.searchOnly)
            }.pickerStyle(.menu)
        }
    }

    @ViewBuilder private var searchSettings: some View {
        if let session, let library = InstalledSources.library {
            AppleSearchSites(session: session, library: library, tr: access.tr)
            Section {
                Toggle(access.tr("在线搜索联想"), isOn: Binding(
                    get: { access.privacy?.onlineSearchSuggestions == true },
                    set: { enabled in
                        Task { await access.updatePreference("onlineSearchSuggestions", json: String(enabled)) }
                    }
                ))
                Text(access.tr("开启后，输入中的关键词可能发送给多个站点。无痕模式下暂停。"))
                    .font(.footnote).foregroundStyle(.secondary)
            }
        }
        Section(header: Text(access.tr("内容翻译"))) {
            Button(access.tr("目标语言")) { searchTranslationSettings = true }
            Toggle(access.tr("自动翻译搜索关键词"), isOn: Binding(get: { access.privacy?.autoTranslateSearch == true }, set: { active in
                Task { await access.updatePreference("autoTranslateSearch", json: String(active)) }
            }))
            Text(access.tr("按站点语言补充译词，无痕模式下暂停")).font(.footnote).foregroundStyle(.secondary)
            Toggle(access.tr("自动翻译可见内容"), isOn: Binding(get: { access.privacy?.autoTranslateContent == true }, set: { active in
                Task { await access.updatePreference("autoTranslateContent", json: String(active)) }
            }))
            Text(access.tr("内置翻译会将所选标题、简介、标签、评论、正文、字幕、弹幕及搜索词发送至 Google 翻译。若遇限流或连接故障，相关文字会发送至微软翻译。命中当前语言词包的内容、账号凭据、Cookie 和阅读记录不会发送。")).font(.caption)
        }
        Section(header: Text(access.tr("官方标签翻译包"))) {
            Button(access.tr("翻译包管理")) { dictionaries = true }
        }
    }

    var body: some View {
        VStack(spacing: 0) {
            if !hideHeader {
                ParkSubpageHeader(title: access.tr(section.title), backLabel: access.tr("返回"), back: back)
            }
            AppleSettingsForm {
            if section == .appearance {
                appearanceSettings
            }
            if section == .privacySecurity {
                Section(header: Text(access.tr("隐私与安全"))) {
                    Toggle(isOn: Binding(get: { access.privacy?.incognito == true }, set: { value in
                        Task { await access.setIncognito(value) }
                    })) {
                        VStack(alignment: .leading) {
                            Text(access.tr("无痕模式"))
                            Text(access.tr("暂停记录历史、阅读进度与已读状态")).font(.caption).foregroundStyle(.secondary)
                        }
                    }
                    Toggle(access.tr("模糊封面"), isOn: Binding(
                        get: { access.privacy?.blurCovers == true },
                        set: { value in Task { await access.updatePrivacy("blurCovers", enabled: value) } }
                    ))
                    Toggle(access.tr("安全屏幕"), isOn: Binding(
                        get: { access.privacy?.secureScreen == true },
                        set: { value in Task { await access.updatePrivacy("secureScreen", enabled: value) } }
                    ))
                    Text(access.tr(screenPrivacyExplanation)).font(.footnote).foregroundStyle(.secondary)
                    Toggle(access.tr("应用锁"), isOn: Binding(
                        get: { access.privacy?.appLock == true },
                        set: { value in Task { await access.updatePrivacy("appLock", enabled: value) } }
                    ))
                    if access.privacy?.appLock == true {
                        Picker(access.tr("离开多久后重新锁定"), selection: Binding(
                            get: { access.privacy?.appLockAfter ?? 0 },
                            set: { seconds in Task { await access.updatePreference("appLockAfter", json: String(seconds)) } }
                        )) {
                            Text(access.tr("立即")).tag(0)
                            Text(access.tr("1 分钟")).tag(60)
                            Text(access.tr("5 分钟")).tag(300)
                            Text(access.tr("15 分钟")).tag(900)
                        }.pickerStyle(.menu)
                    }
                }
            }
            if section == .privacySecurity, let session {
                AppleReplyPermissions(session: session, tr: access.tr)
            }
            if section == .subscriptions {
                Section(header: Text(access.tr("订阅与通知"))) {
                    Toggle(access.tr("订阅通知"), isOn: Binding(
                        get: { access.privacy?.subscriptionNotifications == true },
                        set: { value in Task { await access.updatePrivacy("subscriptionNotifications", enabled: value) } }
                    ))
                    Toggle(access.tr("通知显示预览"), isOn: Binding(
                        get: { access.privacy?.subscriptionNotificationPreview == true },
                        set: { value in Task { await access.updatePrivacy("subscriptionNotificationPreview", enabled: value) } }
                    ))
                    if session != nil {
                        Button(access.tr("订阅与通知设置")) { subscriptionSettings = true }
                    }
                }
            }
            if section == .network {
                networkSettings
            }
            if section == .reading, let session {
                AppleReadingDefaults(session: session, tr: access.tr)
                AppleReaderImageSettings(session: session, tr: access.tr, section: section)
            }
            if section == .playback, let session {
                ApplePlaybackSettings(session: session, tr: access.tr)
            }
            if section == .shelf, let session {
                AppleShelfSettings(session: session, tr: access.tr, locale: access.locale, incognito: access.privacy?.incognito == true)
                AppleReaderImageSettings(session: session, tr: access.tr, section: section)
            }
            if section == .network, let session {
                AppleReaderImageSettings(session: session, tr: access.tr, section: section)
            }
            if section == .storage, let session {
                AppleStorageSettings(session: session, tr: access.tr)
            }
            if section == .backup, let session {
                AppleBackupSettings(session: session, tr: access.tr) { await access.load(afterRestore: true) }
                if backupStatus.failed {
                    Text(access.tr("导出失败，请重试"))
                    Button(access.tr("重试")) { Task { await backupStatus.check(session) } }
                }
            }
            if section == .searchTranslation, session != nil, InstalledSources.library != nil {
                searchSettings
            }
            if section == .shortVideo, session != nil, InstalledSources.library != nil {
                Section(header: Text(access.tr("短视频"))) {
                    Button(access.tr("短视频设置")) { shortVideoSettings = true }
                }
            }
            if section == .about {
                Section(header: Text(access.tr("关于"))) {
                    let version = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "0.17.1"
                    let build = Bundle.main.infoDictionary?["CFBundleVersion"] as? String ?? ""
                    Text("HentaiPark \(version) (\(build))").foregroundStyle(.secondary)
                    if let session {
                        SoftwareCheck(access: access, session: session)
                        Button(access.tr("运行日志")) { runtimeLog = true }.accessibilityIdentifier("settings-runtime-log")
                    }
                }
            }
            if access.failed { Text(access.tr("保存失败，请重试")) }
        }
        }
        .parkPageSurface()
        .allowsHitTesting(!access.busy)
        .parkSheet(isPresented: $subscriptionSettings) {
            if let session {
                SubscriptionPage(session: session, locale: access.locale, incognito: access.privacy?.incognito == true,
                    tr: access.tr, back: { subscriptionSettings = false }, fromSettings: true)
                #if os(macOS)
                .frame(minWidth: 460, minHeight: 390)
                #endif
            }
        }
        .parkSheet(isPresented:$searchTranslationSettings){
          if let session{SearchTranslationPanel(session:session,library:nil,original:nil,tr:access.tr,close:{searchTranslationSettings=false},accepted:{_ in})}
        }
        .parkSheet(isPresented: $dictionaries) {
            if let session, let library = InstalledSources.library {
                AppleTagPacks(session: session, library: library, initialLocale: access.locale, tr: access.tr)
            }
        }
        .parkSheet(isPresented: $shortVideoSettings) {
            if let session { ShortVideoSettings(session: session, tr: access.tr, close: { shortVideoSettings = false }) }
        }
        .parkSheet(isPresented: $runtimeLog) {
            if let session { AppleRuntimeLogPage(session: session, tr: access.tr) }
        }
    }
}

@MainActor private struct AppleOnboardingPanel: View {
    @ObservedObject var access: LibraryAccess
    let confirmingAge: Bool
    @State private var choosingInterests = false
    @State private var categories: Set<String>
    @ScaledMetric(relativeTo: .body) private var columnWidth: CGFloat = 162
    @ScaledMetric(relativeTo: .body) private var actionWidth: CGFloat = 360
    private var step: Int { confirmingAge ? 1 : (choosingInterests ? 3 : 2) }
    private var allSelected: Bool { categories.count == appleCategoryOptions.count }

    init(access: LibraryAccess, confirmingAge: Bool = false) {
        self.access = access
        self.confirmingAge = confirmingAge
        let all = Set(appleCategoryOptions.map(\.id))
        let saved = all.intersection(access.privacy?.homeCategories ?? [])
        _categories = State(initialValue: saved.isEmpty ? all : saved)
    }

    private func complete(_ selected: Set<String>) {
        Task {
            await access.finishOnboarding(categories: selected, secureScreen: access.privacy?.secureScreen == true,
                                          blurCovers: access.privacy?.blurCovers == true)
        }
    }

    private func privacyToggle(_ title: String, key: String, enabled: Bool) -> some View {
        Toggle(isOn: Binding(
            get: { enabled },
            set: { value in Task { await access.updatePrivacy(key, enabled: value) } }
        )) {
            VStack(alignment: .leading, spacing: 4) {
                Text(access.tr(title))
                Text(access.tr(key == "secureScreen" ? screenPrivacyExplanation :
                               key == "appLock" ? "返回应用时需通过设备身份验证。" : "在列表与预览中模糊所有封面"))
                    .font(.footnote).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
            }
        }
        .toggleStyle(.switch)
        .frame(minHeight: 44)
    }

    private func interests(width: CGFloat) -> some View {
        VStack(alignment: .leading, spacing: 16) {
            Text(access.tr("发现页会为这些分类放上书架。所有分类仍可在发现页顶部切换。"))
                .foregroundColor(.secondary)
            HStack(spacing: 16) {
                Button(access.tr(allSelected ? "取消全选" : "全选")) {
                    categories = allSelected ? [] : Set(appleCategoryOptions.map(\.id))
                }
                Text(access.tr("已选 {count}").replacingOccurrences(of: "{count}", with: String(categories.count)))
                    .foregroundColor(.secondary)
            }
            .frame(minHeight: 44)
            LazyVGrid(columns: [GridItem(.adaptive(minimum: min(columnWidth, max(1, width - 40))), spacing: 10)], spacing: 10) {
                ForEach(appleCategoryOptions) { option in
                    let selected = categories.contains(option.id)
                    Button {
                        if selected { categories.remove(option.id) }
                        else { categories.insert(option.id) }
                    } label: {
                        Text(access.tr(option.label))
                            .multilineTextAlignment(.center)
                            .fixedSize(horizontal: false, vertical: true)
                            .padding(.horizontal, 10).padding(.vertical, 6)
                            .frame(maxWidth: .infinity, minHeight: 44)
                            .foregroundColor(selected ? Color.accentColor : Color.primary)
                            .background(selected ? Color.accentColor.opacity(0.14) : Color.secondary.opacity(0.1),
                                        in: RoundedRectangle(cornerRadius: 12))
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityAddTraits(selected ? .isSelected : [])
                }
            }
        }
    }

    private func content(width: CGFloat) -> some View {
        VStack(alignment: .leading, spacing: 18) {
            let progress = access.tr("第 {value0} 步，共 {value1} 步")
                .replacingOccurrences(of: "{value0}", with: String(step))
                .replacingOccurrences(of: "{value1}", with: "3")
            ProgressView(value: Double(step), total: 3) {
                Text(progress).font(.subheadline).foregroundColor(.secondary)
            }
            Text(confirmingAge ? "HentaiPark" : access.tr(choosingInterests ? "感兴趣的分类" : "隐私偏好"))
                .font(.largeTitle.bold())
                .accessibilityAddTraits(.isHeader)
            if confirmingAge {
                Text(access.tr("这里的内容来自第三方站点，可能包含成人内容。继续前请确认：你已年满 18 周岁（或所在地区的法定成年年龄），并且在你所在的地区浏览此类内容是合法的。"))
                Text(access.tr("应用本身不存放内容，作品都来自你启用的站点。")).foregroundColor(.secondary)
            } else if choosingInterests {
                interests(width: width)
            } else {
                VStack(spacing: 8) {
                    privacyToggle("模糊封面", key: "blurCovers", enabled: access.privacy?.blurCovers == true)
                    Divider()
                    privacyToggle("安全屏幕", key: "secureScreen", enabled: access.privacy?.secureScreen == true)
                    Divider()
                    privacyToggle("应用锁", key: "appLock", enabled: access.privacy?.appLock == true)
                }
            }
        }
        .frame(maxWidth: 620, alignment: .leading)
        .padding(20)
        .frame(maxWidth: .infinity)
    }

    @ViewBuilder
    private var primary: some View {
        let button = Button {
            guard !access.busy else { return }
            if confirmingAge { Task { await access.load(confirmAge: true) } }
            else if choosingInterests { complete(allSelected ? [] : categories) }
            else { choosingInterests = true }
        } label: {
            Text(access.tr(confirmingAge ? "我已成年，继续" : (choosingInterests ? "完成设置" : "下一步")))
                .multilineTextAlignment(.center)
                .fixedSize(horizontal: false, vertical: true)
                .frame(maxWidth: .infinity, minHeight: 32)
        }
        .parkProminentAction()
        .disabled(choosingInterests && categories.isEmpty)
        #if os(macOS)
        if choosingInterests {
            button.keyboardShortcut(.defaultAction)
        } else {
            button
        }
        #else
        button
        #endif
    }

    private var secondary: some View {
        HStack(spacing: 16) {
            Button(access.tr("返回")) { choosingInterests = false }
            Spacer(minLength: 0)
            Button(access.tr("跳过")) { complete([]) }
        }
        .parkFilterAction()
        .frame(minHeight: 44)
    }

    private func legacyFooter(width: CGFloat) -> some View {
        VStack(spacing: 0) {
            Divider()
            footer(width: width)
        }.background(.regularMaterial)
    }

    private func footer(width: CGFloat) -> some View {
        VStack(spacing: 8) {
            if access.failed { Text(access.tr(access.failureKey)).foregroundColor(.red) }
            if choosingInterests && width < actionWidth + 40 {
                secondary
                primary
            } else {
                HStack(spacing: 16) {
                    if choosingInterests { secondary } else { Spacer(minLength: 0) }
                    primary.frame(maxWidth: 280)
                }
            }
        }
        .frame(maxWidth: 620)
        .padding(.horizontal, 20).padding(.vertical, 12)
        .frame(maxWidth: .infinity)
    }

    var body: some View {
        GeometryReader { geometry in
            // Keep all actions reachable even when a short split view cannot fit the footer.
            let short = geometry.size.height < actionWidth * 0.72
            ScrollView {
                content(width: geometry.size.width)
                if short { footer(width: geometry.size.width) }
            }
            .id(step)
            .safeAreaInset(edge: .bottom, spacing: 0) {
                if !short {
                    #if os(iOS) && compiler(>=6.2)
                    if #available(iOS 26, *) {
                        footer(width: geometry.size.width).parkGlassGroup(spacing: 16)
                    } else { legacyFooter(width: geometry.size.width) }
                    #else
                    legacyFooter(width: geometry.size.width)
                    #endif
                }
            }
        }
        .disabled(access.busy && (confirmingAge || choosingInterests))
        .allowsHitTesting(!access.busy)
        .environment(\.layoutDirection, access.locale == "ar" ? .rightToLeft : .leftToRight)
    }
}

// Only publish a new control value once its write has succeeded.
@MainActor private final class PreferenceEdit: ObservableObject {
    @Published var ready = false
    @Published var busy = false
    @Published var failed = false
    func reload() {
        failed = false
        ready = false
    }

    func save(_ action: @escaping @MainActor () async throws -> Void) {
        guard ready, !busy else { return }
        busy = true
        Task {
            defer { busy = false }
            do { try await action(); failed = false }
            catch { failed = true }
        }
    }

    func binding<T>(_ current: T, _ write: @escaping @MainActor (T) async throws -> Void) -> Binding<T> {
        Binding(get: { current }, set: { value in self.save { try await write(value) } })
    }
}

@MainActor private struct PreferenceFields<Content: View>: View {
    @ObservedObject var edit: PreferenceEdit
    let tr: (String) -> String
    let load: @MainActor () async throws -> Void
    @ViewBuilder let content: () -> Content

    var body: some View {
        Group {
            if !edit.ready && !edit.failed {
                ProgressView().task {
                    do {
                        try await load()
                        try Task.checkCancellation()
                        edit.ready = true
                        edit.failed = false
                    } catch {
                        guard !Task.isCancelled else { return }
                        edit.failed = true
                    }
                }
            } else {
                // The write guard lives in PreferenceEdit. Keep grouped controls and keyboard focus stable.
                if edit.ready { content().allowsHitTesting(!edit.busy) }
                if edit.failed {
                    HStack {
                        Text(tr(edit.ready ? "保存失败，请重试" : "加载失败"))
                        if !edit.ready { Button(tr("重试")) { edit.reload() } }
                    }
                }
            }
        }
    }
}

@MainActor private struct AppleReplyPermissions: View {
    let session: ProgressSession
    let tr: (String) -> String
    @StateObject private var edit = PreferenceEdit()
    @State private var sites: [String] = []

    var body: some View {
        PreferenceFields(edit: edit, tr: tr, load: { sites = try await session.gameReplyPermissions() }) {
            if !sites.isEmpty {
                Section(header: Text(tr("回复解锁并获取链接")), footer: Text(tr("这个站点不再询问"))) {
                    ForEach(sites, id: \.self) { site in
                        HStack {
                            Text(site)
                            Spacer()
                            Button(tr("撤销")) {
                                edit.save {
                                    try await session.revokeGameReply(source: site)
                                    sites.removeAll { $0 == site }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@MainActor private struct ApplePlaybackSettings: View {
    let session: ProgressSession
    let tr: (String) -> String
    @StateObject private var edit = PreferenceEdit()
    @State private var background = false
    @State private var area = DanmakuArea.topHalf

    var body: some View {
        PreferenceFields(edit: edit, tr: tr, load: {
            background = try await session.voiceBackgroundEnabled()
            area = try await session.preferredDanmakuArea()
        }) {
            Section(header: Text(tr("音声"))) {
                Toggle(tr("后台播放"), isOn: edit.binding(background) { value in
                    try await session.setVoiceBackgroundEnabled(value)
                    background = value
                })
            }
            Section(header: Text(tr("直播弹幕"))) {
                Picker(tr("弹幕显示区域"), selection: edit.binding(area) { value in
                    try await session.saveDanmakuArea(value)
                    area = value
                }) {
                    Text(tr("上方四分之一")).tag(DanmakuArea.topQuarter)
                    Text(tr("上半屏")).tag(DanmakuArea.topHalf)
                    Text(tr("下半屏")).tag(DanmakuArea.bottomHalf)
                    Text(tr("全屏")).tag(DanmakuArea.full)
                }
            }
        }
    }
}

@MainActor private struct AppleDisplaySettings: View {
    let session: ProgressSession
    let tr: (String) -> String
    @State private var preferLatest = false
    @AppStorage("previewColumns") private var previews = 0
    @StateObject private var edit = PreferenceEdit()
    @State private var columns = 3
    @State private var collapsed = false
    @State private var shelf = ShelfPreferences()

    var body: some View {
        Section {
            Picker(tr("每行预览数"), selection: $previews) {
                Text(tr("自动")).tag(0)
                ForEach(2...8, id: \.self) { Text(String($0)).tag($0) }
            }
            PreferenceFields(edit: edit, tr: tr, load: {
                preferLatest = try await session.privacySettings().homePreferLatest == true
                let layout = try await session.albumLayout()
                columns = min(6, max(1, layout.albumColumns ?? 3))
                collapsed = layout.albumCollapsed ?? false
                shelf = try await session.shelfPreferences()
            }) {
                Toggle(tr("优先最新"), isOn: edit.binding(preferLatest) { value in
                    try await session.setPreference("homePreferLatest", json: String(value))
                    preferLatest = value
                    NotificationCenter.default.post(name: .parkSiteOrderChanged, object: nil)
                })
                Picker(tr("每行封面数"), selection: edit.binding(shelf.gridColumns) { value in
                    var next = shelf
                    next.gridColumns = value
                    try await session.saveShelfDisplay(next, from: shelf)
                    shelf = next
                }) {
                    Text(tr("自动")).tag(0)
                    ForEach(2...4, id: \.self) { Text(String($0)).tag($0) }
                }
                Picker(tr("相册列数"), selection: edit.binding(columns) { value in
                    try await session.saveAlbumColumns(value)
                    columns = value
                }) {
                    ForEach(1...6, id: \.self) { Text(String($0)).tag($0) }
                }
                Toggle(tr("收起同一作品的媒体"), isOn: edit.binding(collapsed) { value in
                    try await session.saveAlbumCollapsed(value)
                    collapsed = value
                })
            }
        }
    }
}

@MainActor private struct AppleShelfSettings: View {
    let session: ProgressSession
    let tr: (String) -> String
    let locale: String
    let incognito: Bool
    @EnvironmentObject private var downloads: DownloadQueue
    @StateObject private var edit = PreferenceEdit()
    @State private var limits = false
    @State private var updates = false
    @State private var shelf = ShelfPreferences()
    @State private var libraryGrid = true
    @State private var historyGrid = false
    @State private var downloadsGrid = false
    @State private var pages: Int32 = 300

    private func badge(_ key: WritableKeyPath<ShelfPreferences, Bool>) -> Binding<Bool> {
        edit.binding(shelf[keyPath: key]) { value in
            var next = shelf
            next[keyPath: key] = value
            try await session.saveShelfDisplay(next, from: shelf)
            shelf = next
        }
    }

    private func layout(_ label: String, _ grid: Binding<Bool>) -> some View {
        Picker(tr(label), selection: grid) {
            Text(tr("列表")).tag(false)
            Text(tr("网格")).tag(true)
        }
    }

    var body: some View {
        Section {
            Button(tr("更新策略")) { updates = true }
            Button(tr("下载并发设置")) { limits = true }
        }
        .parkSheet(isPresented: $limits) {
            DownloadLimitSettings(session: session, tr: tr, changed: downloads.refresh, wifiChanged: downloads.changeWiFiRule)
        }
        .parkSheet(isPresented: $updates) {
            FavoriteUpdatesPage(session: session, locale: locale, incognito: incognito, tr: tr,
                back: { updates = false }, category: nil, showFilters: true)
        }
        PreferenceFields(edit: edit, tr: tr, load: {
            shelf = try await session.shelfPreferences()
            libraryGrid = try await session.shelfGrid()
            historyGrid = try await session.historyGrid()
            downloadsGrid = try await session.downloadDisplayMode() == "grid"
            pages = try await session.comicPdfLimit()
        }) {
            Section(header: Text(tr("显示"))) {
                layout("收藏", edit.binding(libraryGrid) { value in
                    try await session.setShelfGrid(value)
                    libraryGrid = value
                })
                layout("下载", edit.binding(downloadsGrid) { value in
                    try await session.setDownloadDisplayMode(value ? "grid" : "list")
                    downloadsGrid = value
                })
                layout("浏览历史", edit.binding(historyGrid) { value in
                    try await session.setHistoryGrid(value)
                    historyGrid = value
                })
                Toggle(tr("站点图标"), isOn: badge(\.badgeSource))
                Toggle(tr("未读数徽标"), isOn: badge(\.badgeUnread))
                Toggle(tr("已下载徽标"), isOn: badge(\.badgeDownloaded))
            }
            Section(header: Text(tr("导出 PDF"))) {
                Picker(tr("每个文件最多页数"), selection: edit.binding(pages) { value in
                    try await session.setComicPdfLimit(value)
                    pages = value
                }) {
                    ForEach(Array(Set<Int32>([0, 100, 300, 1000, pages])).sorted(), id: \.self) { n in
                        Text(n == 0 ? tr("不限") : String(n)).tag(n)
                    }
                }
            }
        }
    }
}

@MainActor private struct AppleReadingDefaults: View {
    let session: ProgressSession
    let tr: (String) -> String
    @StateObject private var edit = PreferenceEdit()
    @State private var mode = ComicReadingMode.vertical
    @State private var comic: ComicAppearance?
    @State private var appearance = false
    @State private var novel: NovelPreferences?

    private func change(_ value: NovelStyleChange) {
        edit.save { novel = try await session.setNovelStyle(value) }
    }

    var body: some View {
        PreferenceFields(edit: edit, tr: tr, load: {
            mode = try await session.defaultComicMode()
            comic = try await session.comicAppearance()
            novel = try await session.novelSettings()
        }) {
            Section(header: Text(tr("漫画"))) {
                Picker(tr("默认阅读模式"), selection: edit.binding(mode) { value in
                    try await session.setDefaultComicMode(value)
                    mode = value
                }) {
                    ForEach(ComicReadingMode.allCases, id: \.self) { Text(tr($0.label)).tag($0) }
                }
                Button(tr("外观")) { appearance = true }
                    .parkSheet(isPresented: $appearance, onDismiss: { edit.reload() }) {
                        if let comic { ReaderAppearanceForm(original: comic, vertical: mode == .vertical, session: session, tr: tr) }
                    }
            }
            if let novel { novelFields(novel) }
        }
    }

    @ViewBuilder private func novelFields(_ style: NovelPreferences) -> some View {
        Section(header: Text(tr("小说"))) {
            let size = min(42, max(12, style.novelFontSize ?? 22))
            Stepper(tr("字号") + " · " + String(Int(size)), value: edit.binding(size) { value in
                try await session.setNovelFontSize(value)
                novel = try await session.novelSettings()
            }, in: 12...42)
            Picker(tr("阅读模式"), selection: edit.binding(style.novelMode ?? "scroll") { value in
                novel = try await session.setNovelStyle(.readingMode(value))
            }) {
                Text(tr("上下滚动")).tag("scroll")
                Text(tr("左右翻页")).tag("paged")
            }
            #if os(iOS)
            NovelScreenFields(style: style, tr: tr, canSetBrightness: true, updateStyle: change)
            #endif
            NovelStyleFields(style: style, tr: tr, updateStyle: change)
            Menu(tr("朗读速度")) {
                ForEach(2...8, id: \.self) { n in
                    Button(String(format: "%.1f", Double(n) / 10)) { change(.speechRate(Double(n) / 10)) }
                }
            }
            Menu(tr("自动滚动速度")) {
                ForEach(1...10, id: \.self) { n in Button(String(n * 10)) { change(.autoSpeed(Double(n * 10))) } }
            }
        }
    }
}

@MainActor private struct AppleSearchSites: View {
    let session: ProgressSession
    let library: SourceLibrary
    let tr: (String) -> String
    @StateObject private var edit = PreferenceEdit()
    @State private var sites: [InstalledSite] = []
    @State private var excluded = Set<String>()

    var body: some View {
        Section {
            DisclosureGroup(tr("参与搜索的站点")) {
                PreferenceFields(edit: edit, tr: tr, load: {
                    let scope = try await session.searchScope(library)
                    sites = scope.sites
                    excluded = scope.excluded
                }) {
                    if sites.isEmpty { Text(tr("这个范围没有可搜索的站点")) }
                    ForEach(sites) { site in
                        Toggle(site.name ?? site.key, isOn: edit.binding(!excluded.contains(site.key)) { active in
                            var next = excluded
                            if active { next.remove(site.key) } else { next.insert(site.key) }
                            try await session.setSearchExcluded(next)
                            excluded = next
                        })
                    }
                }
            }
        }
    }
}

@MainActor private struct StartupUpdates: ViewModifier {
    @ObservedObject var access: LibraryAccess
    let session: ProgressSession?
    let order: SiteDisplayOrder
    @Environment(\.scenePhase) private var phase
    @AppStorage("autoAppUpdates") private var autoApp = true
    @AppStorage("ignoredAppUpdate") private var ignored = ""
    @State private var offer: AppleOffer?
    @State private var changes: [ProgressSession.SiteUpdate] = []
    @State private var reviewing = false
    @State private var installing = false
    @State private var failed = false

    func body(content: Content) -> some View {
        content
            .task(id: phase == .active && session != nil && access.privacy?.incognito != true) {
                guard phase == .active, let session, !access.checkedUpdates, !access.locked,
                      access.privacy?.incognito != true, let library = InstalledSources.library else { return }
                access.checkedUpdates = true
                if autoApp, let release = try? await session.applicationUpdate(library, manual: false),
                   let candidate = try? AppleOffer(release, access.locale), candidate.info.version != ignored,
                   autoApp, !Task.isCancelled { offer = candidate }
                if access.privacy?.autoSourceUpdates != false, !Task.isCancelled,
                   let result = try? await session.siteUpdates(library, officialOnly: true), !Task.isCancelled,
                   access.privacy?.autoSourceUpdates != false {
                    let skipped = UserDefaults.standard.dictionary(forKey: "ignoredSourceUpdates") as? [String:String] ?? [:]
                    changes = result.0.filter { skipped[$0.id] != $0.version }
                    if offer == nil { reviewing = !changes.isEmpty }
                }
            }
            .parkSheet(item: $offer, onDismiss: { reviewing = !changes.isEmpty }) { item in
                if let session { AppleReleaseView(access: access, session: session, selected: item) }
            }
            .parkSheet(isPresented: $reviewing) {
                VStack(spacing: 14) {
                    Text(access.tr("发现 {count} 个插件更新").replacingOccurrences(of: "{count}", with: String(changes.count))).font(.headline)
                    Text(access.tr("确认前请核对插件来源和版本。"))
                    ScrollView {
                        ForEach(changes) { item in
                            Text("\(item.name) · \(item.version) · \(item.host)").frame(maxWidth: .infinity, alignment: .leading)
                        }
                    }
                    if failed { Text(access.tr("部分站点更新失败")) }
                    if installing { ProgressView() }
                    Button(access.tr("更新全部")) { Task { await install() } }.buttonStyle(ParkPrimaryPillButtonStyle())
                    Button(access.tr("不再提醒")) {
                        var skipped = UserDefaults.standard.dictionary(forKey: "ignoredSourceUpdates") as? [String:String] ?? [:]
                        for item in changes { skipped[item.id] = item.version }
                        UserDefaults.standard.set(skipped, forKey: "ignoredSourceUpdates")
                        reviewing = false
                    }
                    Button(access.tr("稍后")) { reviewing = false }
                }
                .disabled(installing).interactiveDismissDisabled(installing).padding()
                #if os(macOS)
                .frame(minWidth: 420, minHeight: 340)
                #endif
            }
    }

    private func install() async {
        guard !installing, let session, let library = InstalledSources.library else { return }
        installing = true
        failed = false
        defer { installing = false }
        for item in changes {
            guard !access.locked, !Task.isCancelled else { return }
            do {
                try await session.installUpdate(library, update: item)
                changes.removeAll { $0.id == item.id }
                order.clear()
                NotificationCenter.default.post(name: .parkSiteOrderChanged, object: nil)
            } catch { failed = true }
        }
        reviewing = !changes.isEmpty
    }
}

private struct AppleOffer: Identifiable {
    struct Info: Decodable {
        let version, notes: String
        let url: URL
        let downgrade: Bool
    }
    let release: AppRelease
    let info: Info
    var id: String { info.version }
    init(_ release: AppRelease, _ locale: String) throws {
        self.release = release
        let json = release.description(chinese: locale.hasPrefix("zh"), abis: [])
        info = try JSONDecoder().decode(Info.self, from: Data(json.utf8))
    }
}

@MainActor private struct SoftwareCheck: View {
    @ObservedObject var access: LibraryAccess
    let session: ProgressSession
    @AppStorage("autoAppUpdates") private var autoApp = true
    @State private var offer: AppleOffer?
    @State private var notice: String?
    @State private var checking = false

    var body: some View {
        Toggle(access.tr("启动时检查软件更新"), isOn: $autoApp)
        Button(access.tr(checking ? "正在检查软件更新…" : "检查软件更新")) {
            checking = true
            notice = nil
            Task {
                defer { checking = false }
                do {
                    guard let library = InstalledSources.library else { throw CocoaError(.fileNoSuchFile) }
                    if let release = try await session.applicationUpdate(library, manual: true) {
                        offer = try AppleOffer(release, access.locale)
                    } else { notice = "软件已是最新版本" }
                } catch { notice = "无法检查软件更新，请检查网络后重试" }
            }
        }.disabled(checking)
        .parkSheet(item: $offer) { item in AppleReleaseView(access: access, session: session, selected: item) }
        if let notice { Text(access.tr(notice)).foregroundStyle(.secondary) }
    }
}

private final class PackageProgress: UpdateProgress, Sendable {
    let report: @Sendable (Double) -> Void
    init(_ report: @escaping @Sendable (Double) -> Void) { self.report = report }
    func received(bytes: UInt64, total: UInt64) { report(Double(bytes) / Double(max(1, total))) }
}

@MainActor private struct AppleReleaseView: View {
    @ObservedObject var access: LibraryAccess
    let session: ProgressSession
    @State var selected: AppleOffer
    @Environment(\.dismiss) private var dismiss
    @AppStorage("ignoredAppUpdate") private var ignored = ""
    @State private var file: URL?
    @State private var task: Task<Void, Never>?
    @State private var fraction = 0.0
    @State private var failed = false
    #if os(iOS)
    private let platform = "ios"
    #else
    private var platform: String {
        if Bundle.main.bundleURL.standardizedFileURL.path == "/Applications/HentaiPark.app",
           selected.release.packageName(platform: "macos-installer") != nil { return "macos-installer" }
        return "macos"
    }
    #endif

    var body: some View {
        VStack(spacing: 12) {
            Text(access.tr("发现软件新版本") + " · " + selected.id).font(.headline)
            if selected.info.downgrade {
                Text(access.tr("官方最新版本的版本号低于当前已安装版本。继续将回退版本号，请确认后再安装。"))
            }
            ScrollView { Text(selected.info.notes).frame(maxWidth: .infinity, alignment: .leading).textSelection(.enabled) }
            if let name = selected.release.packageName(platform: platform) {
                Text(name).font(.caption)
                #if os(iOS)
                Text(access.tr("请使用原签名身份和相同的 Bundle ID 重新签名安装 IPA。"))
                #else
                if platform == "macos-installer" {
                    Text(access.tr("此安装包未签名，请确认信任发布来源后继续。"))
                    Text(access.tr("确认后在应用内下载安装包，再由系统提示你确认安装。"))
                } else { Text(access.tr("请解压并替换原应用，保留钥匙串中的密钥。")) }
                #endif
                if let file {
                    SavedFileExportButton(url: file, filename: name, label: access.tr("导出"), tr: access.tr)
                    #if os(iOS)
                    FileShareButton(url: file, label: access.tr("分享"))
                    #else
                    Button(access.tr("打开")) { failed = !NSWorkspace.shared.open(file) }
                    #endif
                } else if let task {
                    ProgressView(value: fraction)
                    Button(access.tr("取消")) { task.cancel() }
                } else {
                    Button(access.tr(platform == "macos-installer" ? "下载并安装" : "下载")) { download() }.buttonStyle(ParkPrimaryPillButtonStyle())
                }
            } else { Text(access.tr("没有适合此设备的安装包，请前往官方发布页下载")) }
            if failed { Text(access.tr("无法下载或安装更新，请重试或前往官方发布页")) }
            Link(access.tr("官方发布页"), destination: selected.info.url)
            if task == nil {
                if let other = selected.release.latest(), let next = try? AppleOffer(other, access.locale) {
                    Button(access.tr("切换版本") + " · " + next.id) { selected = next; file = nil; failed = false }
                }
                Button(access.tr("不再提醒")) { ignored = selected.id; dismiss() }
                Button(access.tr("稍后")) { dismiss() }
            }
        }
        .interactiveDismissDisabled(task != nil).padding()
        #if os(macOS)
        .frame(minWidth: 440, minHeight: 480)
        #endif
    }

    private func download() {
        guard task == nil else { return }
        fraction = 0
        failed = false
        let progress = PackageProgress { value in Task { @MainActor in fraction = value } }
        task = Task {
            defer { task = nil }
            do {
                let package = try await session.downloadUpdate(selected.release, platform: platform, progress: progress)
                file = package
                #if os(macOS)
                if platform == "macos-installer", !access.locked {
                    failed = !NSWorkspace.shared.open(package)
                }
                #endif
            }
            catch { failed = !Task.isCancelled }
        }
    }
}
