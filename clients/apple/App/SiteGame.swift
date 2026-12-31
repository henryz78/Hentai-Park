import ParkCore
import SwiftUI

@MainActor struct SiteGame: View {
  let session: ProgressSession
  let library: SourceLibrary
  let site: String
  let work: String
  let tr: (String) -> String
  let back: () -> Void
  @Environment(\.privacyObscured) private var obscured
  @Environment(\.scenePhase) private var phase
  @StateObject private var controls = GamePageControls()
  @State private var target: OnlineGame?
  @State private var problem: String?
  @State private var retry = 0
  @State private var ready = false
  @State private var failed = false
  @State private var keysVisible = false

  var body: some View {
    VStack {
      #if os(iOS)
      HStack(spacing: 8) {
        ParkBackButton(label: tr("返回"), action: back)
        Spacer(minLength: 0)
        if problem == nil, let target { gameActions(target) }
      }
      .parkGlassGroup()
      .padding(.horizontal)
      #else
      Button(tr("返回"), action: back)
      #endif
      if let problem {
        Text(tr(problem))
        if problem == "游戏加载失败" { Button(tr("重试"), action: reload).parkSecondaryAction() }
      } else if let target {
        #if !os(iOS)
        HStack { gameActions(target) }
        #endif
        IsolatedSitePage(
          policy: .game(target), controls: controls, suspended: obscured || phase != .active,
          ready: $ready, failed: $failed
        )
        .allowsHitTesting(!obscured && phase == .active)
        .overlay(alignment: .bottom) {
          if keysVisible && ready && !failed && !obscured && phase == .active {
            LazyVGrid(columns: [GridItem(.adaptive(minimum: 52), spacing: 6)], spacing: 6) {
              ForEach(GameKey.allCases, id: \.self) { key in
                GameKeyButton(label: tr(key.label)) { down in controls.press(key, down: down) }
              }
            }
            .parkGlassGroup(spacing: 6)
            .padding(6).frame(maxWidth: 600)
            .onDisappear { controls.releaseKeys() }
          }
        }
        if failed {
          Button(tr("游戏加载失败") + " · " + tr("重试"), action: reload).parkSecondaryAction()
        } else if !ready {
          ProgressView()
        }
      } else {
        ParkPageLoading()
      }
    }.task(id: retry) {
      guard #available(iOS 17, macOS 14, *) else {
        problem = "当前设备暂不支持在线游戏"
        return
      }
      do {
        let game = try await session.htmlGame(library, source: site, work: work)
        try Task.checkCancellation()
        guard game.websiteDataIdentifier != nil, URL(string: game.url()) != nil else {
          throw SiteReadError.malformed
        }
        target = game
      } catch SourceFailure.Unsupported {
        if !Task.isCancelled { problem = "当前设备暂不支持在线游戏" }
      } catch {
        if !Task.isCancelled { problem = "游戏加载失败" }
      }
    }
  }

  @ViewBuilder private func gameActions(_ target: OnlineGame) -> some View {
    Group {
      GameSaveMenu(controls: controls, session: session, source: site, target: target, tr: tr)
      Button {
        if keysVisible { controls.releaseKeys() }
        keysVisible.toggle()
      } label: {
        Label(tr(keysVisible ? "隐藏虚拟按键" : "显示虚拟按键"),
              systemImage: keysVisible ? "gamecontroller.fill" : "gamecontroller")
      }
      #if os(iOS)
      .labelStyle(.iconOnly)
      .buttonStyle(ParkCircleGlassButtonStyle())
      .accessibilityAddTraits(keysVisible ? .isSelected : [])
      #else
      .labelStyle(.titleOnly)
      #endif
    }.disabled(!ready || failed || obscured || phase != .active)
  }

  private func reload() {
    target = nil
    problem = nil
    ready = false
    failed = false
    retry += 1
  }
}

private struct GameKeyButton: View {
  let label: String
  let press: (Bool) -> Void
  @GestureState private var held = false
  var body: some View {
    Text(label)
      .font(.callout.weight(.medium))
      .lineLimit(1).minimumScaleFactor(0.4)
      .padding(.horizontal, 3)
      .frame(minWidth: 44, maxWidth: .infinity, minHeight: 44)
      .background(held ? Color.accentColor.opacity(0.3) : Color.clear, in: RoundedRectangle(cornerRadius: 12))
      .parkFloatingGlass(in: RoundedRectangle(cornerRadius: 12), interactive: true)
      .contentShape(Rectangle())
      .gesture(
        DragGesture(minimumDistance: 0).updating($held) { _, value, _ in value = true }
          .onChanged { _ in press(true) }.onEnded { _ in press(false) }
      )
      .onChange(of: held) { if !$0 { press(false) } }
      .accessibilityAddTraits(.isButton)
      .accessibilityAction {
        press(true)
        press(false)
      }
  }
}
