import ParkCore
import SwiftUI
import UniformTypeIdentifiers

private struct RuntimeText: FileDocument {
    static let readableContentTypes: [UTType] = [.plainText]
    let data: Data
    init(_ text: String) { data = Data(text.utf8) }
    init(configuration: ReadConfiguration) throws {
        guard let bytes = configuration.file.regularFileContents else { throw CocoaError(.fileReadCorruptFile) }
        data = bytes
    }
    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper { FileWrapper(regularFileWithContents:data) }
}
enum RuntimeExportFeedback {
    static func message(_ result: Result<URL, Error>) -> String? {
        switch result {
        case .success: return "已导出"
        case .failure(let error):
            let failure = error as NSError
            if error is CancellationError ||
                (failure.domain == NSCocoaErrorDomain && failure.code == NSUserCancelledError) { return nil }
            return "日志导出失败"
        }
    }
}

@MainActor struct AppleRuntimeLogPage: View {
    let session: ProgressSession
    let tr: (String) -> String
    @Environment(\.dismiss) private var dismiss
    @State private var report: AppleRuntimeReport?
    @State private var feedback: String?
    @State private var busy = false
    @State private var confirmClear = false
    @State private var exporting = false
    @State private var document: RuntimeText?
    @State private var expanded = false
    private var scopeHint: String {
        tr("导出仅包含当前显示的最近 2000 条日志，停用后无法恢复更早的记录。")
    }
    private var retentionHint: String {
        tr("追加保存运行日志，达到 100 MiB 后淘汰最早记录；关闭后立即覆盖历史，仅保留本次运行的最近日志。")
    }

    private func export(_ snapshot: AppleRuntimeReport) {
        guard !busy else { return }
        feedback = nil
        document = RuntimeText(snapshot.presentedText)
        exporting = true
    }

    private func reload(after edit: (() async throws -> Void)? = nil) async {
        guard !busy else { return }
        busy = true
        feedback = nil
        defer { busy = false }
        if let edit {
            do { try await edit() }
            catch {
                guard !Task.isCancelled else { return }
                feedback = "保存失败，请重试"
            }
        }
        do {
            let latest = try await session.runtimeReport()
            try Task.checkCancellation()
            report = latest
        } catch {
            guard !Task.isCancelled else { return }
            // A write can succeed while rereading the archive fails. Don't
            // offer a destructive switch or an export from a stale snapshot.
            report = nil
            feedback = "日志读取失败"
        }
    }

    private func configure(_ change: @escaping () async throws -> Void) {
        Task { await reload(after: change) }
    }

    private func options(_ snapshot: AppleRuntimeReport) -> some View {
        DisclosureGroup(isExpanded: $expanded) {
            VStack(alignment: .leading, spacing: 10) {
                Toggle(tr("脱敏模式"), isOn: Binding(get: { snapshot.redacted }, set: { enabled in
                    configure { try await session.setRedactedLogs(enabled) }
                }))
                Toggle(tr("长效日志"), isOn: Binding(get: { snapshot.persistent }, set: { enabled in
                    if enabled { configure { try await session.setLogRetention(true) } }
                    else { confirmClear = true }
                }))
                Text(retentionHint).font(.caption)
                ParkFlowLayout {
                    Button(tr("仅本次开启")) { configure { try await session.setDebugScope(.currentLaunch) } }
                    Button(tr("仅下次开启")) { configure { try await session.setDebugScope(.nextLaunch) } }
                    Button(tr("停用")) { configure { try await session.setDebugScope(.off) } }
                }
            }.padding(.vertical, 8)
        } label: {
            VStack(alignment: .leading, spacing: 4) {
                Text(tr("日志模式")).font(.headline)
                Text(tr(snapshot.active ? "已开启，仅本次运行有效" : (snapshot.scheduled ? "将在下次启动时开启" : "已关闭")))
                    .font(.subheadline).foregroundStyle(.secondary)
            }
        }
    }

    var body: some View {
        VStack(alignment: .leading) {
            HStack { Text(tr("运行日志")).font(.headline); Spacer(); Button(tr("关闭")) { dismiss() } }
            if let feedback {
                Text(tr(feedback)).foregroundColor(feedback == "已导出" ? .primary : .red)
            }
            ScrollView {
                VStack(alignment: .leading, spacing: 10) {
                    ParkFlowLayout {
                        Button(tr("刷新")) { Task { await reload() } }
                        if let report { Button(tr("导出诊断日志")) { export(report) } }
                    }
                    if busy && report == nil { ProgressView().accessibilityLabel(Text(tr("加载中"))) }
                    if let report {
                        if report.persistent { Text(scopeHint).font(.caption).foregroundStyle(.secondary) }
                        options(report)
                        Text(verbatim: report.presentedText).font(.caption.monospaced()).textSelection(.enabled)
                    }
                }.frame(maxWidth: .infinity, alignment: .leading)
            }.allowsHitTesting(!busy)
        }.padding().task { await reload() }
        .alert(tr("长效日志"), isPresented: $confirmClear) {
            Button(tr("取消"), role: .cancel) {}
            if let report { Button(tr("导出诊断日志")) { export(report) } }
            Button(tr("停用"), role: .destructive) { configure { try await session.setLogRetention(false) } }
        } message: {
            Text(retentionHint + "\n\n" + scopeHint)
        }
        .fileExporter(isPresented: $exporting, document: document, contentType: .plainText, defaultFilename: "park-diagnostics") { result in
            feedback = RuntimeExportFeedback.message(result)
            document = nil
        }
        #if os(macOS)
        .frame(minWidth:420,minHeight:320)
        #endif
    }
}
