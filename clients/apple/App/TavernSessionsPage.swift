import ParkCore
import SwiftUI
import UniformTypeIdentifiers
#if os(macOS)
import AppKit
#else
import UIKit
#endif

private struct TurnTarget:Identifiable{
    let id=UUID(),handle:LocalTavernSession,mode:TavernTurnMode,snapshot:TavernConversation
}
@MainActor private struct SessionTurnSheet:View{
    let app:ProgressSession,target:TurnTarget,tr:(String)->String
    let discarded: () -> Void
    let changed:(TavernConversation,String)->Void
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var phase
    @State private var endpoint=""
    @State private var model=""
    @State private var turn:TavernTurn?
    @State private var job:Task<Void,Never>?
    @State private var pending:TavernTurnStatus?
    @State private var preview=""
    @State private var errorKey:String?
    @State private var complete=false
    @State private var confirmDiscard=false
    @State private var saving = false
    @State private var copyFeedback: String?
    private var action:String{switch target.mode{case .reply:return "发送";case .regenerate:return "重新生成";case .continuation:return "续写"}}
    private func finish(_ live:TavernTurn,_ status:TavernTurnStatus) async {
        saving = true
        copyFeedback = nil
        defer { saving = false }
        do{
            // 取消传输不取消该轮的收尾持久化。若存储失败，保留原 live 与部分文本单独重试。
            let result=try await Task{try await app.finishTavernTurn(live,status:status)}.value
            pending=nil;complete=true;preview=live.preview
            errorKey = status == .error ? "生成失败，请检查模型连接后重试" : nil
            changed(result,live.plan)
        }catch{preview=live.preview;pending=status;errorKey="回复暂存于当前页面，保存失败，请重试"}
    }
    private func generate(){
        guard job==nil,turn==nil else{return}
        guard let library=InstalledSources.library else{errorKey="加载失败";return}
        errorKey=nil
        job=Task{defer{job=nil}
            do{
                let live=try await app.beginTavernTurn(library,endpoint:endpoint,session:target.handle,snapshot:target.snapshot,mode:target.mode,input:target.snapshot.inputDraft ?? "")
                turn=live
                let updates=Task{
                    var ticks=0,last=""
                    while !Task.isCancelled{
                        do{try await Task.sleep(nanoseconds:200_000_000)}catch{return}
                        preview=live.preview;ticks+=1
                        if ticks>=10 && preview != last{
                            do{try await app.checkpointTavernTurn(live);last=preview;ticks=0}
                            catch{if !Task.isCancelled{errorKey="保存失败，请重试"}}
                        }
                    }
                }
                var status=TavernTurnStatus.complete
                do{try await app.streamTavernTurn(live,library:library)}
                catch{status=Task.isCancelled ? .cancelled : .error;if status == .error{errorKey="生成失败，请检查模型连接后重试"}}
                updates.cancel();await updates.value;await finish(live,status)
            } catch is TavernSessionBusy {
                if !Task.isCancelled { errorKey = "请先在原窗口完成或放弃当前回复。" }
            } catch { if !Task.isCancelled { errorKey = "操作失败，请重试" } }
        }
    }
    @ViewBuilder private func recovery(_ live: TavernTurn, _ status: TavernTurnStatus) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            Label(tr(errorKey ?? "回复暂存于当前页面，保存失败，请重试"), systemImage: "exclamationmark.triangle")
                .font(.headline)
                .fixedSize(horizontal: false, vertical: true)
                .accessibilityAddTraits(.isHeader)
            Button {
                guard job == nil else { return }
                saving = true
                job = Task { await finish(live, status); job = nil }
            } label: {
                Text(tr("重试保存")).frame(maxWidth: .infinity, minHeight: 32)
            }
            .parkProminentAction()
            if !preview.isEmpty {
                Button {
                    #if os(macOS)
                    NSPasteboard.general.clearContents()
                    copyFeedback = NSPasteboard.general.setString(preview, forType: .string) ? "已复制" : "复制失败，请重试"
                    #else
                    UIPasteboard.general.setItems([[UTType.plainText.identifier: preview]], options: [.localOnly: true])
                    copyFeedback = "已复制"
                    #endif
                } label: {
                    Label(tr("复制未保存的回复"), systemImage: "doc.on.doc")
                        .frame(maxWidth: .infinity, minHeight: 32)
                }
                .buttonStyle(.bordered)
                if let copyFeedback { Text(tr(copyFeedback)).font(.callout) }
            }
            Button(role: .destructive) {
                confirmDiscard = true
            } label: {
                Text(tr("放弃更改")).frame(maxWidth: .infinity, minHeight: 44)
            }
            Divider()
            Text(preview).textSelection(.enabled)
        }
    }

    var body: some View {
        VStack(alignment: .leading) {
            Text(tr(action)).font(.headline)
            if let pending, let live = turn, job == nil {
                // Keep the actions reachable even for large type and long replies.
                ScrollView { recovery(live, pending) }
            } else {
                ScrollView {
                    VStack(alignment: .leading, spacing: 8) {
                        Text(tr("接口地址") + ": " + endpoint)
                        Text(tr("模型名称") + ": " + model)
                        Text(tr("消息和角色设定会发送到你配置的 AI 服务。")).font(.caption)
                        if target.mode == .reply { Text(target.snapshot.inputDraft ?? "").lineLimit(4) }
                        if let live = turn {
                            DisclosureGroup(tr("本轮提示词")) { Text(live.plan).textSelection(.enabled) }
                            Text(preview).textSelection(.enabled)
                        }
                        if let errorKey, !saving { Text(tr(errorKey)).foregroundColor(.red) }
                    }.frame(maxWidth: .infinity, alignment: .leading)
                }
                if saving { ProgressView(tr("正在保存…")) }
                else if job != nil { HStack { ProgressView(); Button(tr("停止生成")) { job?.cancel() } } }
                else {
                    if !complete { Button(tr(action)) { generate() }.disabled(endpoint.isEmpty || model.isEmpty) }
                    Button(tr("返回")) { dismiss() }
                }
            }
        }.padding().interactiveDismissDisabled(job != nil || pending != nil)
        .alert(tr("放弃未保存的更改？"), isPresented: $confirmDiscard) {
            Button(tr("取消"), role: .cancel) {}
            Button(tr("放弃更改"), role: .destructive) {
                guard let live = turn, pending != nil, job == nil else { return }
                saving = true
                job = Task {
                    if let result = await app.discardTavernTurn(live) {
                        changed(result, live.plan)
                    } else {
                        discarded()
                    }
                    pending = nil
                    complete = true
                    saving = false
                    job = nil
                    dismiss()
                }
            }
        } message: {
            Text(tr("已保存的内容会保留，未保存的部分将丢失。"))
        }
        .task{
            do{let s=try await app.tavernServiceSettings();endpoint=s.endpoint;model=s.model
                if endpoint.isEmpty || model.isEmpty{errorKey="请先在酒馆设置中配置 AI 服务"}}
            catch{if !Task.isCancelled{errorKey="加载失败"}}
        }.onChange(of: phase) { phase in
            guard phase != .active, let live = turn, job != nil, !saving, pending == nil else { return }
            Task {
                do { try await app.checkpointTavernTurn(live) }
                catch { if !complete && !saving && pending == nil { errorKey = "保存失败，请重试" } }
            }
        }
        .onDisappear{job?.cancel()}
        #if os(macOS)
        .frame(minWidth:440,minHeight:360)
        #endif
    }
}

private struct SummaryTarget:Identifiable {let id=UUID(),handle:LocalTavernSession;let snapshot:TavernConversation}

@MainActor private struct SessionSummarySheet: View {
    let app: ProgressSession
    let target: SummaryTarget
    let tr: (String) -> String
    let accepted: (TavernConversation) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var endpoint = ""
    @State private var preview: String?
    @State private var error: String?
    @State private var job: Task<Void, Never>?
    @State private var saving = false
    @State private var confirmDiscard = false
    @State private var replacing = false

    private var hasDraft: Bool {
        !(preview ?? "").trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    private func generate() {
        guard job == nil, !endpoint.isEmpty else { return }
        guard let library = InstalledSources.library else { error = "加载失败"; return }
        error = nil
        job = Task {
            defer { job = nil }
            do {
                // Keep the last editable draft until a replacement actually arrives.
                let result = try await app.summarizeTavern(library, endpoint: endpoint,
                    session: target.handle, snapshot: target.snapshot)
                try Task.checkCancellation()
                guard !result.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
                    error = "生成失败，请检查模型连接后重试"
                    return
                }
                preview = result
            } catch {
                if !Task.isCancelled { self.error = "生成失败，请检查模型连接后重试" }
            }
        }
    }

    private func save() {
        guard job == nil, hasDraft, let value = preview else { return }
        saving = true
        error = nil
        job = Task {
            defer { saving = false; job = nil }
            do {
                let result = try await app.applyTavernSummary(value, session: target.handle, snapshot: target.snapshot)
                accepted(result)
                dismiss()
            } catch {
                if !Task.isCancelled { self.error = "保存失败，请重试" }
            }
        }
    }

    private func requestAction(regenerate: Bool) {
        guard job == nil else { return }
        if hasDraft {
            replacing = regenerate
            confirmDiscard = true
        } else if regenerate { generate() }
        else { dismiss() }
    }

    var body: some View {
        VStack(alignment: .leading) {
            Text(tr("生成会话摘要")).font(.headline)
            ScrollView {
                VStack(alignment: .leading, spacing: 12) {
                    Text(tr("接口地址") + ": " + endpoint)
                    Text(tr("酒馆需要自行配置兼容 OpenAI 的 AI 服务；对话内容会发送到所选服务。")).font(.caption)
                    DisclosureGroup(tr("消息")) {
                        Text(target.snapshot.summaryInput).textSelection(.enabled)
                    }
                    if let error { Text(tr(error)).foregroundColor(.red) }
                    if preview != nil {
                        Text(tr("草稿")).font(.headline)
                        TextEditor(text: Binding(get: { preview ?? "" }, set: { preview = $0 }))
                            .accessibilityLabel(Text(tr("草稿")))
                            .frame(minHeight: 150)
                            .disabled(job != nil)
                    }
                    if saving {
                        ProgressView(tr("正在保存…"))
                    } else if job != nil {
                        HStack {
                            ProgressView()
                            Button(tr("停止生成")) { job?.cancel() }
                        }
                    } else {
                        if preview != nil {
                            Button(tr("应用")) { save() }
                                .parkProminentAction()
                                .disabled(!hasDraft)
                        }
                        Button(tr(preview == nil ? "生成草稿" : "重新生成")) { requestAction(regenerate: true) }
                            .buttonStyle(.bordered)
                            .disabled(endpoint.isEmpty || target.snapshot.summaryInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    }
                }.frame(maxWidth: .infinity, alignment: .leading)
            }
            Button(tr("返回")) { requestAction(regenerate: false) }.disabled(job != nil)
        }
        .padding()
        .interactiveDismissDisabled(job != nil || hasDraft)
        .alert(tr("丢弃编辑草稿？"), isPresented: $confirmDiscard) {
            Button(tr("取消"), role: .cancel) {}
            Button(tr(replacing ? "重新生成" : "放弃更改"), role: .destructive) {
                if replacing { generate() } else { dismiss() }
            }
        }
        .task {
            do {
                endpoint = try await app.tavernServiceSettings().endpoint
                if endpoint.isEmpty { error = "请先在酒馆设置中配置 AI 服务" }
            } catch {
                if !Task.isCancelled { self.error = "加载失败" }
            }
        }
        .onDisappear { job?.cancel() }
    }
}

private struct SessionFile: FileDocument {
    static let readableContentTypes: [UTType] = [.json]
    let bytes: Data
    init(_ bytes: Data) { self.bytes = bytes }
    init(configuration: ReadConfiguration) throws {
        guard let data = configuration.file.regularFileContents else { throw CocoaError(.fileReadCorruptFile) }
        bytes = data
    }
    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper { FileWrapper(regularFileWithContents: bytes) }
}

// A long last message can be mounted before its final line clears the composer.
private struct ConversationViewport: Equatable {
    var top: CGFloat?
    var input: CGFloat?
    var end: CGFloat?
    var message: String?

    func showsEnd(of id: String) -> Bool {
        guard message == id, let top, let input, let end, input > top else { return false }
        return end > top && end <= input + 0.5
    }
}

private struct ConversationBounds: PreferenceKey {
    static var defaultValue: ConversationViewport { ConversationViewport() }
    static func reduce(value: inout ConversationViewport, nextValue: () -> ConversationViewport) {
        let next = nextValue()
        if let top = next.top { value.top = top }
        if let input = next.input { value.input = input }
        if let end = next.end { value.end = end; value.message = next.message }
    }
}

/// 显式选中角色才新建，已有会话按稳定 ID 继续。无痕只使用独立的临时句柄。
@MainActor struct TavernSessionsPage: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    let session: ProgressSession
    let incognito: Bool
    let tr: (String) -> String
    let close: () -> Void
    var initialSessionID:String?=nil
    @State private var entries: [TavernEntry]?
    @State private var selected: LocalTavernSession?
    @State private var doc: TavernConversation?
    @Environment(\.scenePhase) private var phase
    @State private var debounce: Task<Void, Never>?
    @State private var draftWrite: Task<Void, Never>?
    @State private var draft = ""
    @State private var title = ""
    @State private var notes = ""
    @State private var memory = ""
    @State private var tags = ""
    @State private var persona = ""
    @State private var failure: String?
    @State private var busy = false
    @State private var deleting = false
    @State private var exporting = false
    @State private var importing = false
    @State private var importPermission:AuthorPlaylistPermission?
    @State private var file: SessionFile?
    @State private var editor = false
    @State private var tree = false
    private struct Target: Identifiable {
        let id=UUID()
        let original:TavernConversation
        let index:Int
        let action:TavernMessageChange
    }
    @State private var messageTarget:Target?
    @State private var summaryTarget:SummaryTarget?
    @State private var turnTarget:TurnTarget?
    @State private var lastPlan=""
    @State private var visibleMessage:String?
    @ScaledMetric(relativeTo: .body) private var draftHeight: CGFloat = 64
    private func startTurn(_ mode:TavernTurnMode,_ handle:LocalTavernSession,_ current:TavernConversation){
        perform{try await save();guard let latest=doc,latest.id==current.id else{return}
            turnTarget=TurnTarget(handle:handle,mode:mode,snapshot:latest)}
    }
    @State private var editedMessage=""
    @State private var messageError=false
    private func choose(_ action:TavernMessageChange,_ index:Int,_ model:TavernConversation) {
        editedMessage=model.messages[index].content;messageError=false
        messageTarget=Target(original:model,index:index,action:action)
    }
    private func editPanel(_ target:Target) -> some View {
        let edit:Bool, title:String, detail:String, actionTitle:String
        switch target.action {
        case .edit: edit=true;title="编辑消息";detail="";actionTitle="保存"
        case .deleteFromHere: edit=false;title="删除消息？";detail="将删除此条及后续消息。";actionTitle="删除"
        case .rollbackHere: edit=false;title="回滚到此处？";detail="保留此条消息，删除后续消息。若要保留原对话，请选择从此处分支。";actionTitle="回滚"
        }
        return VStack(alignment:.leading) {
            Text(tr(title)).font(.headline)
            if edit { TextEditor(text:$editedMessage).frame(minHeight:100) }
            else { Text(tr(detail));Text(target.original.messages[target.index].content).lineLimit(3) }
            if messageError { Text(tr("保存失败，请重试")).foregroundColor(.red) }
            HStack {
                Button(tr("取消")) { messageTarget=nil }
                Button(tr(actionTitle)) {
                    guard let handle=selected,!busy else {return}
                    let action=edit ? TavernMessageChange.edit(editedMessage) : target.action
                    busy=true
                    Task {
                        defer { busy=false }
                        do {
                            try await save()
                            let next=try await session.changeTavernMessage(handle,from:target.original,at:target.index,change:action)
                            apply(next);messageTarget=nil
                        } catch { if !Task.isCancelled {messageError=true} }
                    }
                }.disabled(edit && editedMessage.trimmingCharacters(in:.whitespacesAndNewlines).isEmpty)
            }
        }.padding().disabled(busy).interactiveDismissDisabled(busy)
    }

    private var dirty: Bool { doc.map { ($0.inputDraft ?? "") != draft || $0.title != title || ($0.notes ?? "") != notes || ($0.memory ?? "") != memory || ($0.persona ?? "") != persona || ($0.tags ?? "") != tags } ?? false }
    private func apply(_ model: TavernConversation) {
        doc=model; draft=model.inputDraft ?? ""; title=model.title; notes=model.notes ?? ""
        memory=model.memory ?? ""; tags=model.tags ?? ""; persona=model.persona ?? ""
    }
    private func scheduleDraft(immediate: Bool = false) {
        debounce?.cancel()
        guard !busy, !incognito, let handle = selected, !handle.isPrivate, let id = doc?.id else { return }
        let text = draft
        func enqueue() {
            let prior = draftWrite
            draftWrite = Task { @MainActor in
                await prior?.value
                guard let current = doc, current.id == id, (current.inputDraft ?? "") != text else { return }
                do {
                    let updated = try await session.updateTavernInput(handle, text: text, previous: current.inputDraft ?? "")
                    // Do not replace text entered while this write was in flight.
                    if doc?.id == id { doc = updated }
                } catch {
                    if doc?.id == id { failure = "保存失败，请重试" }
                }
            }
        }
        if immediate { enqueue(); return }
        debounce = Task { @MainActor in
            do { try await Task.sleep(nanoseconds: 400_000_000) } catch { return }
            if !Task.isCancelled && !busy && doc?.id == id { enqueue() }
        }
    }

    private func perform(_ body: @escaping @MainActor () async throws -> Void) {
        guard !busy else { return }
        busy=true;failure=nil
        debounce?.cancel()
        Task { defer { busy=false }
            await draftWrite?.value
            do { try await body() }
            catch is TavernSessionBusy { if !Task.isCancelled { failure = "请先在原窗口完成或放弃当前回复。" } }
            catch { if !Task.isCancelled { failure="操作失败，请重试" } } }
    }
    private func reload() async throws { entries = try await session.localTavernEntries() }
    private func open(_ entry: TavernEntry, new: Bool) {
        perform {
            let handle = try await session.localTavernSession(id:entry.id,new:new,incognito:incognito)
            let model = try handle.document();selected=handle;editor=false;lastPlan="";apply(model)
        }
    }
    private func save() async throws {
        guard let selected, let original=doc else { return }
        // 每个成功子步骤独立更新比较基准；之后的字段失败不会丢掉仍未提交的输入。
        var model=original
        if draft != (model.inputDraft ?? "") {
            model=try await session.updateTavernInput(selected,text:draft,previous:model.inputDraft ?? "");doc=model
        }
        if title != model.title { model=try await session.renameTavernSession(selected,title:title);doc=model }
        if notes != (model.notes ?? "") || memory != (model.memory ?? "") || tags != (model.tags ?? "") || persona != (model.persona ?? "") {
            model=try await session.editTavernSessionDetails(selected,notes:notes,memory:memory,tags:tags,persona:persona)
        }
        apply(model)
    }
    var body: some View {
        VStack(alignment: .leading) {
            HStack {
                Button(tr("返回")) {
                    if selected == nil { close() }
                    else { perform { try await save();if initialSessionID != nil{close();return};try await reload();selected=nil;doc=nil } }
                }
                Spacer()
                if selected != nil { Button(tr("保存")) { perform { try await save() } }.disabled(!dirty) }
                else {
                    if !incognito {
                        Button(tr("导入")) { perform {
                            let token=try await session.authorPlaylistPermission()
                            guard try await session.permitsAuthorPlaylistWrite(token) else { throw CocoaError(.userCancelled) }
                            importPermission=token;importing=true
                        } }
                    }
                    Button(tr("刷新")) { perform { try await reload() } }
                }
            }.padding(.horizontal)
            if let failure { Text(tr(failure)).foregroundColor(.red).accessibilityIdentifier("tavern-session-error") }
            if let model=doc, let handle=selected {
                ScrollViewReader { proxy in
                let last=model.id+":"+String(model.messages.count - 1)
                if !busy && !model.messages.isEmpty && visibleMessage != last {
                    Button(tr("回到底部")) {
                        withAnimation(reduceMotion ? nil : .easeOut(duration: 0.22)) {
                            proxy.scrollTo(last, anchor: .bottom)
                        }
                    }
                }
                List {
                    Section(header: Text(model.title)) {
                        ForEach(Array(model.messages.enumerated()),id:\.offset) { i,msg in
                            let isUser = msg.role == "user"
                            let fallback = isUser ? tr("你") : (msg.role == "assistant" ? tr("角色") : msg.role)
                            let sender = msg.name.flatMap { $0.isEmpty ? nil : $0 } ?? fallback
                            VStack(alignment: isUser ? .trailing : .leading, spacing: 6) {
                                HStack(spacing: ParkGap.s) {
                                    if isUser { Spacer(minLength: 0) }
                                    Label(sender, systemImage: isUser ? "person.crop.circle.fill" : "person.crop.square")
                                        .font(.subheadline.weight(.semibold))
                                        .foregroundStyle(.secondary)
                                        .fixedSize(horizontal: false, vertical: true)
                                    if !isUser { Spacer(minLength: 0) }
                                    Menu {
                                        Button(tr("编辑消息")) { choose(.edit(""),i,model) }
                                        if !(model.alternatives?[String(i)]?.isEmpty ?? true) {
                                            Button(tr("切换候选回复")) { perform {
                                                try await save()
                                                guard let latest=doc,latest.id==model.id else {return}
                                                apply(try await session.cycleTavernAlternative(handle,from:latest,at:i))
                                            } }
                                        }
                                        Button(tr("删除"),role:.destructive) { choose(.deleteFromHere,i,model) }
                                        if i+1<model.messages.count { Button(tr("回滚到此处")) { choose(.rollbackHere,i,model) } }
                                        Button(tr("从此处分支")) { perform {
                                            try await save()
                                            let branch=try await session.branchTavernSession(handle,at:i)
                                            let next=try branch.document();selected=branch;apply(next);editor=false;lastPlan=""
                                        } }
                                    } label: {
                                        Label(tr("更多"), systemImage: "ellipsis").labelStyle(.iconOnly)
                                            .frame(minWidth: 44, minHeight: 44).contentShape(Rectangle())
                                    }
                                    .accessibilityLabel(Text(tr("更多") + " · " + sender))
                                }
                                Text(msg.content).textSelection(.enabled)
                                    .font(.body)
                                    .lineSpacing(3)
                                    .padding(.horizontal, isUser ? ParkGap.m : 0)
                                    .padding(.vertical, isUser ? ParkGap.s : 0)
                                    .background(Color.secondary.opacity(isUser ? 0.12 : 0),
                                                in: RoundedRectangle(cornerRadius: ParkRadii.medium, style: .continuous))
                            }
                            .frame(maxWidth: 640, alignment: isUser ? .trailing : .leading)
                            .frame(maxWidth: .infinity, alignment: isUser ? .trailing : .leading)
                            .padding(.vertical, ParkGap.xs)
                            .id(model.id+":"+String(i))
                            .background {
                                if i == model.messages.count - 1 {
                                    GeometryReader { area in
                                        Color.clear.preference(key: ConversationBounds.self, value: ConversationViewport(
                                            end: area.frame(in: .named("conversation")).maxY, message: last))
                                    }
                                }
                            }
                        }
                    }
                    Section {
                        if model.messages.last?.role=="assistant"{
                            Button(tr("续写")){startTurn(.continuation,handle,model)}
                            Button(tr("重新生成")){startTurn(.regenerate,handle,model)}
                        }
                        if !lastPlan.isEmpty{DisclosureGroup(tr("本轮提示词")){Text(lastPlan).textSelection(.enabled)}}
                    }
                    DisclosureGroup(isExpanded:$editor) {
                        if let entries {
                            Menu(tr("选择发言角色")) {
                                ForEach(entries.filter{$0.kind=="character"},id:\.id) {row in
                                    Button {perform{try await save();apply(try await session.selectTavernSpeaker(handle,resourceID:row.id))}} label:{
                                        let selectedID=model.speaker.flatMap{$0.isEmpty ? nil : $0} ?? model.resourceUid
                                        if row.id==selectedID {Label(row.title,systemImage:"checkmark")} else{Text(row.title)}
                                    }
                                }
                            }
                        }
                        TextField(tr("名称"),text:$title)
                        TextField(tr("标签"),text:$tags)
                        TextField(tr("会话笔记"),text:$notes)
                        TextField(tr("会话记忆"),text:$memory)
                        Button(tr("生成会话摘要")){perform{
                            try await save()
                            guard let latest=doc,latest.id==model.id else{return}
                            summaryTarget=SummaryTarget(handle:handle,snapshot:latest)
                        }}
                        TextField(tr("用户人格"),text:$persona)
                    } label: { Text(tr("编辑")) }
                    Button(tr("导出会话")) { perform {
                        try await save()
                        file=SessionFile(try await session.exportTavernSession(handle));exporting=true
                    } }.accessibilityIdentifier("tavern-session-export")
                    if !handle.isPrivate { Button(tr("删除"),role:.destructive) { deleting=true } }
                }
                .background(GeometryReader { area in
                    Color.clear.preference(key: ConversationBounds.self,
                        value: ConversationViewport(top: area.frame(in: .named("conversation")).minY))
                })
                .safeAreaInset(edge: .bottom, spacing: 0) {
                    HStack(alignment: .center, spacing: ParkGap.s) {
                        TextEditor(text: $draft)
                            .frame(height: min(96, max(56, draftHeight)))
                            .accessibilityLabel(Text(tr("草稿")))
                            .accessibilityIdentifier("tavern-session-input")
                            .modifier(DraftFieldSurface())
                        Button { startTurn(.reply, handle, model) } label: {
                            Text(tr("发送")).frame(minWidth: 44, minHeight: 44)
                        }
                            .parkProminentAction()
                            .disabled(draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    }
                    .padding(.horizontal).padding(.vertical, ParkGap.s)
                    .modifier(ConversationBarSurface())
                    .background(GeometryReader { area in
                        Color.clear.preference(key: ConversationBounds.self,
                            value: ConversationViewport(input: area.frame(in: .named("conversation")).minY))
                    })
                }
                .coordinateSpace(name: "conversation")
                .onPreferenceChange(ConversationBounds.self) { bounds in
                    let visible = bounds.showsEnd(of: last) ? last : nil
                    if visibleMessage != visible { visibleMessage = visible }
                }
                }
            } else if let entries {
                List {
                    Section(header:Text(tr("继续对话"))) {
                        Toggle(tr("分支会话"),isOn:$tree)
                        ForEach(orderedTavernSessions(entries,tree:tree)) { branch in
                            let row=branch.entry
                            Button(row.title) { open(row,new:false) }.accessibilityIdentifier("tavern-resume-"+row.id)
                                .padding(.leading,CGFloat(min(branch.depth,6))*12)
                        }
                    }
                    Section(header:Text(tr("新建会话"))) {
                        ForEach(entries.filter { $0.kind=="character" },id:\.id) { row in
                            Button(row.title) { open(row,new:true) }.accessibilityIdentifier("tavern-start-"+row.id)
                        }
                    }
                }
            } else if failure == nil { ParkPageLoading() }
        }
        .disabled(busy).interactiveDismissDisabled(busy || dirty)
        .onChange(of: draft) { _ in scheduleDraft() }
        .onChange(of: phase) { value in if value != .active { scheduleDraft(immediate: true) } }
        .onDisappear { scheduleDraft(immediate: true) }
        .parkSheet(item:$messageTarget) { editPanel($0) }
        .parkSheet(item:$summaryTarget){target in SessionSummarySheet(app:session,target:target,tr:tr,accepted:apply)}
        .parkSheet(item:$turnTarget){target in SessionTurnSheet(app:session,target:target,tr:tr,discarded: {
            guard target.snapshot.id == doc?.id else { return }
            // A failed recovery leaves a stale handle. Reopen from the saved conversation.
            selected = nil
            doc = nil
            lastPlan = ""
            failure = "保存失败，请重试"
            if initialSessionID != nil { close() }
        }){updated,plan in
            if updated.id==doc?.id{apply(updated);lastPlan=plan}
        }}
        .fileImporter(isPresented:$importing,allowedContentTypes:[.json]) { result in
            defer { importPermission=nil }
            switch result {
            case .success(let url):
                guard let token=importPermission else {return}
                perform { try await session.importTavernSessionFile(url,permission:token);try await reload() }
            case .failure(let error):
                if (error as NSError).code != NSUserCancelledError {failure="操作失败，请重试"}
            }
        }
        .task(id:initialSessionID) {
            do {
                if let id=initialSessionID {
                    let handle=try await session.resumeTavernHistory(id:id,incognito:incognito)
                    try Task.checkCancellation();selected=handle;lastPlan="";apply(try handle.document())
                    try await reload()
                }else{try await reload()}
            } catch is TavernSessionBusy {
                if !Task.isCancelled { failure = "请先在原窗口完成或放弃当前回复。" }
            } catch { if !Task.isCancelled { failure = "加载失败" } }
        }
        .fileExporter(isPresented:$exporting,document:file,contentType:.json,defaultFilename:"tavern-session") { result in
            if case .failure(let error)=result, (error as NSError).code != NSUserCancelledError { failure="保存失败，请重试" }
            file=nil
        }
        .alert(tr("删除会话？"),isPresented:$deleting) {
            Button(tr("取消"),role:.cancel) {}
            Button(tr("删除"),role:.destructive) { if let handle=selected {
                perform { try await session.deleteTavernSession(handle);doc=nil;selected=nil;try await reload() }
            } }
        }
        #if os(macOS)
        .frame(minWidth:460,minHeight:400)
        #endif
    }
}

private struct DraftFieldSurface: ViewModifier {
    func body(content: Content) -> some View {
        #if os(iOS) && compiler(>=6.2)
        if #available(iOS 26, *) {
            content.scrollContentBackground(.hidden)
                .padding(.horizontal, 10)
                .parkFloatingGlass(in: RoundedRectangle(cornerRadius: 22, style: .continuous))
        } else { legacy(content) }
        #else
        legacy(content)
        #endif
    }

    private func legacy(_ content: Content) -> some View {
        content.overlay(RoundedRectangle(cornerRadius: 8).stroke(Color.secondary.opacity(0.5)).allowsHitTesting(false))
    }
}

private struct ConversationBarSurface: ViewModifier {
    func body(content: Content) -> some View {
        #if os(iOS) && compiler(>=6.2)
        if #available(iOS 26, *) {
            content.parkGlassGroup(spacing: ParkGap.s)
        } else { content.background(.regularMaterial) }
        #else
        content.background(.regularMaterial)
        #endif
    }
}
