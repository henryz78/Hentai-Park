import AVKit
import Combine
import ParkCore
import SwiftUI
import MediaPlayer
#if os(iOS)
import ObjectiveC
#endif
#if os(macOS)
import AppKit
#endif

/// Command Center may deliver a queued event after its OS target has been removed.
/// Revoke before removal; validate the same lease again after hopping to the UI actor.
private final class VoiceCommandTicket: @unchecked Sendable {
  private let lock=NSLock()
  private var valid=true
  var live:Bool{lock.lock();defer{lock.unlock()};return valid}
  func revoke(){lock.lock();valid=false;lock.unlock()}
}

@MainActor private final class VoiceRemoteControls {
  static let shared=VoiceRemoteControls()
  static let preferenceChanged = Notification.Name("park.voice.background.preference")
  private weak var owner:MoviePlayback?
  private var ticket:VoiceCommandTicket?
  private var targets:[(MPRemoteCommand,Any)]=[]
  private var label=""
  func owns(_ candidate:MoviePlayback)->Bool{owner === candidate && ticket?.live==true}
  func activate(_ candidate:MoviePlayback,label:String){
    guard let player=candidate.player else{return}
    if owns(candidate){refresh(candidate);return}
    guard player.timeControlStatus != .paused else{return}
    clear()
    let key=VoiceCommandTicket()
    owner=candidate;ticket=key;self.label=label
    let commands=MPRemoteCommandCenter.shared()
    func add(_ command:MPRemoteCommand,play:Bool?){
      let handle=command.addTarget{[weak self,weak candidate] _ in
        guard key.live else{return .commandFailed}
        Task{@MainActor in
          guard key.live,let self,let candidate,self.owns(candidate),let player=candidate.player else{return}
          if play ?? (player.timeControlStatus == .paused){player.play()}
          else{player.pause();candidate.checkpoint()}
          self.refresh(candidate)
        }
        return .success
      }
      targets.append((command,handle))
    }
    add(commands.playCommand,play:true);add(commands.pauseCommand,play:false);add(commands.togglePlayPauseCommand,play:nil)
    refresh(candidate)
  }
  func refresh(_ candidate:MoviePlayback){
    guard owns(candidate),let player=candidate.player else{return}
    // Deliberately no author, work title, cover, URL, track identifier or protocol headers on the lock screen.
    MPNowPlayingInfoCenter.default().nowPlayingInfo=[MPMediaItemPropertyTitle:label,MPNowPlayingInfoPropertyPlaybackRate:NSNumber(value:player.rate)]
    #if os(macOS)
    MPNowPlayingInfoCenter.default().playbackState=player.timeControlStatus == .paused ? .paused:.playing
    #endif
  }
  func end(_ candidate:MoviePlayback){if owner === candidate {clear()}}
  private func clear(){
    ticket?.revoke();ticket=nil
    for (command,token) in targets{command.removeTarget(token)}
    targets=[];label=""
    if owner != nil{MPNowPlayingInfoCenter.default().nowPlayingInfo=nil
      #if os(macOS)
      MPNowPlayingInfoCenter.default().playbackState = .stopped
      #endif
    }
    owner=nil
  }
}

@MainActor
private final class MoviePlayback: ObservableObject, PlaybackOwner {
  #if os(iOS)
  // A replacement inline view must not steal the rendering surface from AVKit.
  weak var presentedController: AVPlayerViewController?
  weak var waitingController: AVPlayerViewController?
  #endif
  struct Line {
    let index: Int
    let label: String
  }
  private final class Reaper {
    var player: AVPlayer?
    var route: PlaybackSession?
    var session: ProgressSession?
    var preparingAsset: AVURLAsset?
    var preparingPlayer: AVPlayer?
    var statusObservation: NSKeyValueObservation?
    var pending: Task<Bool, Never>?
    var draining: Task<Void, Never>?

    deinit {
      statusObservation?.invalidate()
      preparingPlayer?.currentItem?.cancelPendingSeeks()
      preparingPlayer?.replaceCurrentItem(with: nil)
      preparingAsset?.cancelLoading()
      player?.pause()
      player?.replaceCurrentItem(with: nil)
      route?.revoke()
      let opened = session
      let saved = pending
      let earlier = draining
      if saved != nil || opened != nil {
        Task {
          await earlier?.value
          _ = await saved?.value
          await opened?.close()
        }
      }
    }
  }

  private let reaper = Reaper()
  @Published private(set) var player: AVPlayer? { didSet { reaper.player = player } }
  @Published private(set) var web: WebPlayback?
  @Published private(set) var webPaused = true
  @Published private(set) var failed = false
  @Published private(set) var confirmation: PlaybackConfirmation?
  @Published private(set) var failureMessage: String?
  private var playbackLibrary: SourceLibrary?
  @Published private(set) var saveFailed = false
  @Published private(set) var options: [VideoLine] = []
  @Published private(set) var selectedLine: Int?
  private(set) var session: ProgressSession? { didSet { reaper.session = session } }
  private var route: PlaybackSession? { didSet { reaper.route = route } }
  private var preparingAsset: AVURLAsset? { didSet { reaper.preparingAsset = preparingAsset } }
  private var preparingPlayer: AVPlayer? { didSet { reaper.preparingPlayer = preparingPlayer } }
  private var statusObservation: NSKeyValueObservation? { didSet { reaper.statusObservation = statusObservation } }
  private var identity = UUID()
  private var bundleKey: ChapterKey?
  private var key: ChapterKey?
  private var title = ""
  private var incognito = false
  private var playlistPermission: AuthorPlaylistPermission?
  @Published private(set) var temporarySpeed = false
  private var priorRate: Float = 1
  private var stamp: Int64 = 0
  private var lastPosition: Int64?
  private var duration: Int64?
  private var savedDuration: Int64?
  private var pending: Task<Bool, Never>? { didSet { reaper.pending = pending } }
  private var draining: Task<Void, Never>? { didSet { reaper.draining = draining } }

  func load(key: ChapterKey, title: String, incognito: Bool, library: SourceLibrary?, bundle: ChapterKey?,
            recording: RecordingVolume?, line: Line?, playlistPermission: AuthorPlaylistPermission?, initialOffsetMS:Int64?=nil, live: Bool = false)
    async
  {
    let closed = close()
    let generation = identity
    self.incognito = incognito
    self.playlistPermission = playlistPermission
    failed = false
    confirmation = nil
    failureMessage = nil
    playbackLibrary = library
    saveFailed = false
    var opened: ProgressSession?
    var acquired: PlaybackSession?
    do {
      await closed?.value
      try Task.checkCancellation()
      guard generation == identity else { throw CancellationError() }
      let session = try await ProgressSession.openApplicationLibrary()
      opened = session
      let previous = recording == nil && !live ? try await session.read(key) : nil
      let route: PlaybackSession
      if let recording {
        route = try await session.recordingMedia(recording)
      } else if let bundle {
        route = try await session.bundleMedia(bundle, node: key.chapterId)
      } else if let library {
        let choices = try await session.videoChoices(library, key: key)
        if let web = choices.webPlayback() {
          try Task.checkCancellation()
          guard identity == generation else { throw CancellationError() }
          self.session = session
          self.web = web
          return
        }
        let lines = choices.options()
        guard !lines.isEmpty else { throw SourceFailure.Unsupported }
        let index =
          line.flatMap { saved in
            if lines.indices.contains(saved.index), lines[saved.index].label == saved.label {
              return saved.index
            }
            return lines.firstIndex { $0.label == saved.label }
          } ?? lines.firstIndex(where: { $0.preferred }) ?? 0
        route = try await session.stream(choices, index: Int32(index))
        acquired = route
        try Task.checkCancellation()
        guard identity == generation else { throw CancellationError() }
        options = lines
        selectedLine = index
      } else {
        route = try await session.offlineVideo(key)
      }
      acquired = route
      try Task.checkCancellation()
      guard identity == generation else { throw CancellationError() }
      guard let url = URL(string: route.localUrl()), url.host == "127.0.0.1" else {
        throw CocoaError(.fileReadCorruptFile)
      }
      let policy: AVAssetReferenceRestrictions =
        url.pathExtension == "m3u8"
        ? [.forbidCrossSiteReference, .forbidRemoteReferenceToLocal, .forbidLocalReferenceToRemote]
        : .forbidAll
      let asset = AVURLAsset(
        url: url, options: [AVURLAssetReferenceRestrictionsKey: NSNumber(value: policy.rawValue)])
      preparingAsset = asset
      let time = try await asset.load(.duration)
      try Task.checkCancellation()
      guard identity == generation else { throw CancellationError() }
      let player = AVPlayer(playerItem: AVPlayerItem(asset: asset))
      preparingPlayer = player
      let end = playbackSeconds(time.seconds).flatMap { $0 > 0 ? $0 : nil }
      let savedStart=min(end ?? Int64.max,max(0,previous?.positionSeconds ?? 0))
      var seekTime=CMTime(value:savedStart,timescale:1)
      if let ms=initialOffsetMS {
        let exact=CMTime(value:max(0,ms),timescale:1000)
        seekTime=time.isNumeric && time.seconds>0 ? CMTimeMinimum(exact,time) : exact
      }
      let start=playbackSeconds(seekTime.seconds,duration:end) ?? 0
      if seekTime.value > 0 {
        let reached: Bool = await withCheckedContinuation { done in
          player.seek(
            to: seekTime, toleranceBefore: .zero, toleranceAfter: .zero
          ) {
            done.resume(returning: $0)
          }
        }
        guard reached else { throw CancellationError() }
      }
      try Task.checkCancellation()
      guard identity == generation else { throw CancellationError() }
      self.session = session
      self.route = route
      self.key = recording == nil && !live ? key : nil
      self.bundleKey = bundle
      self.title = title
      self.duration = end
      self.savedDuration = previous.flatMap { $0.durationSeconds > 0 ? $0.durationSeconds : nil }
      self.stamp = previous?.positionUpdatedMs ?? 0
      self.lastPosition = start
      self.player = player
      statusObservation = player.observe(\.timeControlStatus, options: [.new]) {
        [weak self] player, _ in
        Task { @MainActor [weak self, weak player] in
          guard let self, let player, self.player === player else { return }
          if player.timeControlStatus == .paused {
            PlaybackFocus.shared.release(self)
            VoiceRemoteControls.shared.refresh(self)
          } else {
            do { try PlaybackFocus.shared.claim(self, spoken: false) } catch {
              self.interrupt()
              self.failed = true
            }
          }
        }
      }
      preparingAsset = nil
      preparingPlayer = nil
    } catch {
      if identity == generation { cancelPreparation() }
      var reason = error
      do { try acquired?.checkStream() } catch { reason = error }
      acquired?.revoke()
      if identity == generation && !Task.isCancelled, let failure = reason as? SourceFailure {
        failureMessage = siteMessage(failure)
      }
      if let failure = error as? PlaybackPageError, identity == generation, !Task.isCancelled {
        confirmation = failure.page
      } else if case SourceFailure.ConfirmationRequired = reason, let opened, let library,
         identity == generation, !Task.isCancelled {
        let page = try? await opened.playbackConfirmation(library, source: key.source)
        if identity == generation && !Task.isCancelled { confirmation = page }
      }
      await opened?.close()
      if identity == generation && !Task.isCancelled { failed = true }
    }
  }

  @discardableResult
  func checkpoint() -> Task<Bool, Never>? {
    guard let player, let session, let key, !incognito else { return nil }
    if let current = player.currentItem, let measured = playbackSeconds(current.duration.seconds), measured > 0 {
      duration = measured
    }
    guard let seconds = playbackSeconds(player.currentTime().seconds, duration: duration) else { return pending }
    if seconds == lastPosition && (duration == nil || duration == savedDuration) { return pending }
    stamp = max(stamp + 1, Int64(Date().timeIntervalSince1970 * 1000))
    let value = MediaPosition(
      key: key, chapterTitle: title, seconds: seconds, durationSeconds: duration, updatedMs: stamp)
    let earlier = pending
    let bundle = bundleKey
    let permission = playlistPermission
    let generation = identity
    lastPosition = seconds
    savedDuration = duration ?? savedDuration
    let save = Task { [weak self] in
      _ = await earlier?.value
      do {
        if let permission { try await session.saveAuthorVideoPosition(value, permission: permission) }
        else { _ = try await session.savePosition(value, bundle: bundle) }
        if self?.identity == generation { self?.saveFailed = false }
        return true
      } catch {
        if self?.identity == generation && self?.stamp == value.updatedMs {
          self?.lastPosition = nil
          self?.savedDuration = nil
          self?.saveFailed = true
        }
        return false
      }
    }
    pending = save
    return save
  }

  func skip(_ seconds: Double) {
    guard let player, let duration = player.currentItem?.duration.seconds,
          duration.isFinite, duration > 0 else { return }
    let current = player.currentTime().seconds
    guard current.isFinite else { return }
    let destination = min(duration, max(0, current + seconds))
    player.seek(to: CMTime(seconds: destination, preferredTimescale: 600), toleranceBefore: .zero, toleranceAfter: .zero)
  }

  func holdSpeed(_ pressed: Bool) {
    if pressed {
      guard !temporarySpeed, let player, player.timeControlStatus == .playing, player.rate > 0 else { return }
      priorRate = player.rate
      player.rate = 2
      temporarySpeed = true
    } else if temporarySpeed {
      temporarySpeed = false
      if let player, player.rate == 2 { player.rate = priorRate }
    }
  }

  func interrupt() {
    VoiceRemoteControls.shared.end(self)
    holdSpeed(false)
    webPaused = true
    player?.pause()
    PlaybackFocus.shared.release(self)
    checkpoint()
  }

  func startWeb() {
    guard web != nil else { return }
    do {
      try PlaybackFocus.shared.claim(self, spoken: false)
      webPaused = false
    } catch { failed = true }
  }

  func setIncognito(_ enabled: Bool) {
    incognito = enabled
    if let time = player?.currentTime().seconds {
      lastPosition = playbackSeconds(time, duration: duration)
      savedDuration = duration
    }
  }

  func tick() {
    if player?.currentItem?.status == .failed {
      interrupt()
      guard !failed else { return }
      do { try route?.checkStream() }
      catch {
        failureMessage = siteMessage(error)
        if case SourceFailure.ConfirmationRequired = error,
           let session, let playbackLibrary, let key {
          let generation = identity
          Task { [weak self] in
            let page = try? await session.playbackConfirmation(playbackLibrary, source: key.source)
            if self?.identity == generation { self?.confirmation = page }
          }
        }
      }
      failed = true
    } else {
      checkpoint()
    }
  }

  @discardableResult func close() -> Task<Void, Never>? {
    interrupt()
    let saved = pending
    let opened = session
    identity = UUID()
    statusObservation?.invalidate()
    statusObservation = nil
    cancelPreparation()
    player?.replaceCurrentItem(with: nil)
    player = nil
    web = nil
    route?.revoke()
    route = nil
    session = nil
    pending = nil
    lastPosition = nil
    options = []
    selectedLine = nil
    if saved != nil || opened != nil {
      let earlier = draining
      draining = Task {
        await earlier?.value
        _ = await saved?.value
        await opened?.close()
      }
    }
    return draining
  }

  private func cancelPreparation() {
    preparingPlayer?.currentItem?.cancelPendingSeeks()
    preparingPlayer?.replaceCurrentItem(with: nil)
    preparingAsset?.cancelLoading()
    preparingPlayer = nil
    preparingAsset = nil
  }
}

// Cache ownership is per visible sequence. Inactive assets must neither play nor save progress.
enum ShortCachePlan {
  // Selection from a specific result must never silently play a different work.
  static func initial(_ order:[String], requested:String?)->String? {
    guard let requested else{return order.first}
    return order.contains(requested) ? requested:nil
  }
  static func keys(_ order:[String], focus:String, recent:[String], preload:Int, retained:Int)->[String] {
    guard let i=order.firstIndex(of:focus) else{return []}
    let ahead=order.dropFirst(i+1).prefix(max(0,min(20,preload)))
    let previous=recent.filter{$0 != focus && order.contains($0)}.prefix(max(0,min(5,retained)))
    var seen=Set<String>()
    return ([focus]+ahead+previous).filter{seen.insert($0).inserted}
  }
}

@MainActor private final class ShortMovieDeck:ObservableObject {
  @Published var current:MoviePlayback?
  @Published var registerFailed=false
  private var playingID:String?
  private var recent=[String]()
  private var slots=[String:MoviePlayback]()
  private var loads=[String:Task<Void,Never>]()
  private var work:Task<Void,Never>?
  private var generation=UUID()
  func reset(){
    generation=UUID();work?.cancel();work=nil
    for loader in loads.values{loader.cancel()};loads=[:]
    for slot in slots.values{slot.close()};slots=[:];playingID=nil;recent=[];current=nil
  }
  func focus(_ rows:[SiteWork],id:String,preload:Int,retained:Int,session:ProgressSession,
             library:SourceLibrary,site:InstalledSite,incognito:Bool,play:Bool,force:Bool=false){
    guard let chosen=rows.first(where:{$0.id==id}) else{return}
    let old=playingID
    if old != id || force {
      if let old,let previous=slots[old]{previous.interrupt();previous.setIncognito(true)}
    }
    if force {loads[id]?.cancel();loads[id]=nil;slots.removeValue(forKey:id)?.close()}
    playingID=id;recent.removeAll{$0==id};recent.insert(id,at:0)
    recent=Array(recent.prefix(retained+1))
    let wanted=ShortCachePlan.keys(rows.map(\.id),focus:id,recent:recent,preload:preload,retained:retained)
    for key in Array(slots.keys) where !wanted.contains(key) {
      loads.removeValue(forKey:key)?.cancel();slots.removeValue(forKey:key)?.close()
    }
    let ticket=UUID();generation=ticket;work?.cancel()
    // Store the focused slot immediately, before the first suspension.
    if slots[id]==nil{slots[id]=MoviePlayback()}
    current=slots[id];registerFailed=false
    work=Task { [weak self] in
      guard let self else{return}
      for key in wanted {
        guard !Task.isCancelled,self.generation==ticket,let row=rows.first(where:{$0.id==key}) else{return}
        let slot=self.slots[key] ?? MoviePlayback();self.slots[key]=slot
        if key==id {
          // Registration is only for a foreground, actually selected item. Never register preload neighbors.
          do {_ = try await session.openSiteWork(library,site:site,item:chosen,incognito:incognito)}
          catch {if !Task.isCancelled && self.generation==ticket {self.registerFailed=true};return}
          guard !Task.isCancelled,self.generation==ticket else{return}
        }
        if slot.player==nil && slot.web==nil && !slot.failed {
          let pending:Task<Void,Never>
          if let ongoing=self.loads[key]{pending=ongoing}
          else {
            let episode=row.singleChapterId.flatMap{$0.isEmpty ? nil : $0} ?? "_"
            pending=Task{await slot.load(key:ChapterKey(source:site.key,workId:row.id,chapterId:episode),
              title:row.title,incognito:true,library:library,bundle:nil,recording:nil,line:nil,playlistPermission:nil)}
            self.loads[key]=pending
          }
          await pending.value
          guard !Task.isCancelled,self.generation==ticket else{return}
          self.loads[key]=nil
        }
        if key==id {
          slot.setIncognito(incognito)
          if play {slot.player?.play()}
        }
      }
    }
  }
}

@MainActor private struct MovieConfirmationButton: View {
  let page: PlaybackConfirmation
  let tr: (String) -> String
  let retry: () -> Void
  @State private var visiting = false
  @Environment(\.privacyObscured) private var obscured
  var body: some View {
    Button(tr("去确认")) { visiting = true }
      .sheet(isPresented: $visiting) {
        SiteVisit(playback: page, tr: tr) { resume in
          visiting = false
          if resume && !obscured { retry() }
        }
        .opacity(obscured ? 0 : 1).accessibilityHidden(obscured)
      }
      .onChange(of: obscured) { hidden in if hidden { visiting = false } }
  }
}

@MainActor private struct ShortMovieSurface:View {
  @ObservedObject var playback:MoviePlayback
  @Environment(\.scenePhase) private var phase
  @Environment(\.privacyObscured) private var obscured
  let tr:(String)->String
  let retry:()->Void
  let finished:()->Void
  var body:some View {
    Group {
      if let player=playback.player,!playback.failed {
        Group {
          #if os(iOS)
          MovieTouchPlayer(playback: playback, player: player, holdEnabled: phase == .active && !obscured,
            automaticNowPlaying: false, isLive: false, change: playback.holdSpeed, skip: playback.skip, chat: nil)
          #else
          VideoPlayer(player: player)
            .background(MovieMouseHold(enabled: phase == .active && !obscured, change: playback.holdSpeed, skip: playback.skip))
          #endif
        }
          .overlay(alignment: .top) {
            if playback.temporarySpeed {
              Text("2×").monospacedDigit().padding(6).background(.regularMaterial, in: Capsule())
                .padding().allowsHitTesting(false)
            }
          }
          .accessibilityIdentifier("short-native-player")
          .task {while !Task.isCancelled {do{try await Task.sleep(nanoseconds:2_000_000_000)}catch{return};playback.tick()}}
          .onReceive(NotificationCenter.default.publisher(for:.AVPlayerItemDidPlayToEndTime)){event in
            guard let item=event.object as? AVPlayerItem,item===player.currentItem else{return}
            playback.checkpoint()
            finished()
          }
      } else if playback.failed || playback.web != nil {
        VStack {
          if let page = playback.confirmation {
            Text(tr("站点需要在浏览器中确认后访问"))
            MovieConfirmationButton(page: page, tr: tr, retry: retry)
          } else { Text(tr(playback.failureMessage ?? "短视频播放失败")) }
          Button(tr("重试"), action: retry)
        }
      } else {ParkPageLoading()}
    }
  }
}

@MainActor struct ShortVideoSequence:View {
  let session:ProgressSession
  let library:SourceLibrary
  let site:InstalledSite
  let initialID:String?
  let incognito:Bool
  let tr:(String)->String
  let close:()->Void
  let load:(Int,String?,Bool,ManualRead?) async throws->SiteWorkPage
  @Environment(\.scenePhase) private var phase
  @Environment(\.privacyObscured) private var obscured
  @StateObject private var deck=ShortMovieDeck()
  @StateObject private var prompt=SitePrompt()
  @State private var rows:[SiteWork]=[]
  @State private var focus:String?
  @State private var wanted:String?
  @State private var page=1
  @State private var cursor:String?
  @State private var cursors=Set<String>()
  @State private var next=true
  @State private var job:Task<Void,Never>?
  @State private var epoch=UUID()
  @State private var message:String?
  @State private var limited=false
  @State private var reveal=false
  @State private var confirmReveal=false
  @State private var pure=false
  @State private var details=false
  @State private var setup=false
  @State private var preload=2
  @State private var retained=2
  @State private var ready=false
  @State private var wasPlaying=true
  @State private var visible=false
  private var index:Int? {rows.firstIndex{$0.id==focus}}
  private var active:Bool {visible && phase == .active && !obscured}
  var body:some View {
    VStack {
      HStack {
        Button(tr("返回"),action:close)
        Text(site.name ?? site.key).lineLimit(1).opacity(pure ? 0 : 1).accessibilityHidden(pure)
        Spacer()
        Menu {
          Button(tr("刷新")){restart()}
          Button(tr(reveal ? "隐藏已屏蔽内容" : "显示已屏蔽内容")){if reveal{reveal=false;restart()}else{confirmReveal=true}}
          Button(tr("短视频设置")){setup=true}
        } label:{Image(systemName:"ellipsis.circle").frame(minWidth:44,minHeight:44).accessibilityLabel(tr("更多"))}
        Button { pure.toggle() } label: {
          Label(tr(pure ? "带信息" : "仅视频"), systemImage: pure ? "eye" : "eye.slash")
        }.buttonStyle(ParkGlassPillButtonStyle())
      }.padding(.horizontal)
      if let i=index {
        if deck.registerFailed {Button(tr("重试")){updateDeck(force:true)}}
        else if let slot=deck.current {
          ShortMovieSurface(playback:slot,tr:tr,retry:{updateDeck(force:true)},finished:{
            guard active, !setup, !confirmReveal, deck.current === slot else { return }
            move(1)
          })
            .simultaneousGesture(DragGesture(minimumDistance:45).onEnded{v in
              guard abs(v.translation.height)>1.6*abs(v.translation.width) else{return};move(v.translation.height<0 ? 1 : -1)
            })
        } else {ParkPageLoading()}
        VStack(spacing: 4) {
          Text(rows[i].title).font(.headline).lineLimit(2)
          HStack{
            Button {move(-1)} label:{Image(systemName:"chevron.up").frame(minWidth:44,minHeight:44)}.accessibilityLabel(tr("上一集")).disabled(i==0)
            Text(verbatim:"\(i+1) / \(rows.count)")
            Button {move(1)} label:{Image(systemName:"chevron.down").frame(minWidth:44,minHeight:44)}.accessibilityLabel(tr("下一集")).disabled(i+1==rows.count && !next)
            if rows[i].description?.isEmpty==false{Button(tr(details ? "收起简介" : "展开简介")){details.toggle()}}
          }
          if details,let description=rows[i].description{ScrollView{Text(description)}.frame(maxHeight:120)}
        }
        .opacity(pure ? 0 : 1)
        .allowsHitTesting(!pure)
        .accessibilityHidden(pure)
      } else if !ready || job != nil {
        ParkPageLoading()
      } else if message == nil {
        if wanted != nil && !next {Text(tr("没有找到相关作品"))}
        else {Text(tr(next ? "当前页没有可显示的短视频，可继续加载" : "暂时没有更多短视频"))}
      }
      if index != nil && job != nil {ProgressView()}
      if let message {Text(tr(message));Button(tr("重试")){if limited || !next{restart()}else{fetch()}}}
      else if next && job == nil && (rows.isEmpty || limited){Button(tr("加载更多")){limited=false;fetch()}}
    }.padding(.vertical).siteConfirmation(prompt,tr:tr)
    .sheet(isPresented:$setup){ShortVideoSettings(session:session,tr:tr,close:{setup=false},changed:{p,r in preload=p;retained=r;updateDeck(play:deck.current?.player?.timeControlStatus != .paused)})}
    .alert(tr("内容已屏蔽"),isPresented:$confirmReveal){Button(tr("取消"),role:.cancel){};Button(tr("继续")){reveal=true;restart()}}
    .task{
      visible=true;wanted=initialID
      do {let limits=try await session.shortVideoLimits();try Task.checkCancellation();preload=limits.preload;retained=limits.retained;ready=true;fetch()}
      catch{if !Task.isCancelled{ready=true;message=siteMessage(error)}}
    }
    .onChange(of:phase){_ in visibilityChanged()}
    .onChange(of:obscured){_ in visibilityChanged()}
    .onChange(of:incognito){_ in let play=deck.current?.player?.timeControlStatus != .paused;deck.reset();updateDeck(play:play)}
    .onDisappear{visible=false;epoch=UUID();job?.cancel();job=nil;deck.reset()}
  }
  private func visibilityChanged(){
    if active {updateDeck(play:wasPlaying);if rows.isEmpty && job==nil && next {fetch()}}
    else {if let player=deck.current?.player{wasPlaying=player.timeControlStatus != .paused};job?.cancel();job=nil;epoch=UUID();deck.reset()}
  }
  private func restart(){
    let selection=focus ?? wanted ?? initialID
    epoch=UUID();job?.cancel();job=nil;deck.reset();rows=[];focus=nil;wanted=selection;page=1;cursor=nil;cursors=[];next=true;message=nil;limited=false;details=false;fetch()
  }
  private func fetch(advance:Bool=false){
    guard active,ready,next,job==nil else{return}
    let stamp=epoch;message=nil
    job=Task{
      defer{if epoch==stamp{job=nil}}
      do{
        for _ in 0..<3{
          let number=page,token=cursor
          let result=try await prompt.perform{ticket in try await load(number,token,reveal,ticket)}
          try Task.checkCancellation();guard epoch==stamp else{return}
          let old=rows.count
          rows=SourceResultsMerge.page(rows,result.items,replace:false,id:\.id)
          let nextCursor=result.cursor.flatMap{$0.isEmpty ? nil : $0}
          let cycle=nextCursor.map{!cursors.insert($0).inserted} ?? false
          next=result.hasNext && !cycle && !(nextCursor==nil && rows.count==old && result.receivedCount==0)
          cursor=nextCursor;page+=1
          if cycle && result.hasNext {message="短视频分页数据无效";limited=true}
          if focus==nil,let resolved=ShortCachePlan.initial(rows.map(\.id),requested:wanted){focus=resolved;wanted=nil}
          if advance && rows.count>old{focus=rows[old].id;details=false}
          if !next || (rows.count>old && wanted==nil) {limited=false;break}
          limited=true
        }
        updateDeck(play:deck.current?.player?.timeControlStatus != .paused || advance)
      }catch{if !Task.isCancelled && epoch==stamp {message=siteMessage(error)}}
    }
  }
  private func move(_ distance:Int){
    guard let i=index else{return}
    if rows.indices.contains(i+distance){focus=rows[i+distance].id;details=false;updateDeck();if distance>0 && i+distance>=rows.count-max(1,preload){fetch()}}
    else if distance>0 && next{fetch(advance:true)}
  }
  private func updateDeck(force:Bool=false,play:Bool=true){
    guard active,let focus else{return}
    deck.focus(rows,id:focus,preload:preload,retained:retained,session:session,library:library,site:site,incognito:incognito,play:play,force:force)
  }
}

@MainActor struct ShortVideoSettings:View {
  let session:ProgressSession
  let tr:(String)->String
  let close:()->Void
  var changed:((Int,Int)->Void)?=nil
  @State private var preload=2
  @State private var retained=2
  @State private var ready=false
  @State private var saving=false
  @State private var failed=false
  @State private var attempt=0
  var body:some View {
    Form{
      Button(tr("返回"),action:close)
      Text(tr("短视频设置")).font(.headline)
      if failed {Button(tr("重试")){attempt+=1}}
      if ready {
        Stepper(value:Binding(get:{preload},set:{set(true,$0)}),in:0...20){Text(tr("预加载视频数")+" · "+String(preload))}
        Stepper(value:Binding(get:{retained},set:{set(false,$0)}),in:0...5){Text(tr("保留已看视频数")+" · "+String(retained))}
        Text(tr("提前加载后续视频，保留最近看过的视频及缓冲。仅在当前页面有效；设为 0 可关闭，数量越多占用的内存和流量越多。")).font(.caption)
      }
    }.disabled(saving).task(id:attempt){
      do {let v=try await session.shortVideoLimits();try Task.checkCancellation();preload=v.preload;retained=v.retained;failed=false;ready=true;changed?(preload,retained)}
      catch{if !Task.isCancelled{failed=true}}
    }
  }
  private func set(_ ahead:Bool,_ value:Int){
    guard !saving else{return};saving=true
    Task{defer{saving=false};do{try await session.setShortVideoLimit(preload:ahead,value:value);if ahead{preload=value}else{retained=value};failed=false;changed?(preload,retained)}catch{failed=true}}
  }
}

@MainActor private final class MovieChat: ObservableObject {
  struct Configuration: Equatable {
    let player: ObjectIdentifier
    let key: ChapterKey
  }
  struct Connection: Equatable {
    let player: ObjectIdentifier
    let key: ChapterKey
    let active: Bool
    let retry: Int
  }
  enum Status { case idle, connecting, connected, failed }
  @Published private(set) var area: DanmakuArea?
  private(set) var configuredKey: ChapterKey?
  @Published private(set) var status = Status.idle
  @Published private(set) var saving = false
  @Published private(set) var saveFailed = false
  @Published private(set) var revision = 0
  private var generation = UUID()
  var queue = DanmakuQueue()

  func configure(_ library: SourceLibrary, session: ProgressSession, key: ChapterKey) async {
    if configuredKey != key {
      stop()
      area = nil
      configuredKey = nil
      saveFailed = false
    }
    let stored = try? await session.liveChatArea(library, source: key.source)
    guard !Task.isCancelled else { return }
    configuredKey = key
    area = stored
  }

  func changeArea(_ value: DanmakuArea, session: ProgressSession) {
    guard !saving, area != value else { return }
    saving = true
    saveFailed = false
    let key = configuredKey
    Task {
      defer { saving = false }
      do {
        try await session.saveDanmakuArea(value)
        guard key == configuredKey else { return }
        area = value
      } catch { saveFailed = true }
    }
  }

  func stop() {
    generation = UUID()
    queue = DanmakuQueue()
    status = .idle
  }

  func listen(_ library: SourceLibrary, session: ProgressSession, key: ChapterKey) async {
    stop()
    let id = generation
    for delay in [0, 1, 3, 7] {
      guard !Task.isCancelled, id == generation else { return }
      status = .connecting
      queue = DanmakuQueue()
      revision &+= 1
      do {
        if delay > 0 { try await Task.sleep(nanoseconds: UInt64(delay) * 1_000_000_000) }
        guard !Task.isCancelled, id == generation else { return }
        for try await event in await session.liveChat(library, key: key) {
          guard !Task.isCancelled, id == generation else { return }
          if status != .connected { status = .connected }
          if case .messages(let rows) = event {
            let idle = queue.isEmpty
            queue.append(rows, at: ProcessInfo.processInfo.systemUptime)
            if idle { revision &+= 1 }
          }
        }
      } catch is CancellationError { return }
      catch { continue }
    }
    if id == generation && !Task.isCancelled { status = .failed }
  }
}

@MainActor private struct MovieChatControls: View {
  @ObservedObject var chat: MovieChat
  let session: ProgressSession
  @Binding var enabled: Bool
  let tr: (String) -> String
  let retry: () -> Void

  private func label(_ area: DanmakuArea) -> String {
    switch area {
    case .topQuarter: return tr("上方四分之一")
    case .topHalf: return tr("上半屏")
    case .bottomHalf: return tr("下半屏")
    case .full: return tr("全屏")
    }
  }

  var body: some View {
    Menu {
      Toggle(tr("直播弹幕"), isOn: $enabled)
      if enabled {
        if chat.status == .failed {
          Button(tr("重试弹幕"), action: retry)
        } else if chat.status == .connecting { Text(tr("弹幕连接中")) }
        if let area = chat.area {
          Picker(tr("弹幕显示区域"), selection: Binding(
            get: { area }, set: { chat.changeArea($0, session: session) }
          )) {
            ForEach(DanmakuArea.allCases, id: \.self) { choice in Text(label(choice)).tag(choice) }
          }.disabled(chat.saving)
        }
        if chat.saveFailed { Text(tr("保存失败，请重试")) }
      }
    } label: {
      if enabled && chat.status == .connecting {
        HStack(spacing: 4) { ProgressView().controlSize(.small); Text(tr("直播弹幕")) }
      } else if enabled && (chat.status == .failed || chat.saveFailed) {
        Label(tr("重试弹幕"), systemImage: "exclamationmark.bubble")
      } else {
        Label(tr(enabled ? "关闭弹幕" : "直播弹幕"), systemImage: enabled ? "bubble.left.fill" : "bubble.left")
      }
    }
    .accessibilityLabel(Text(tr("直播弹幕")))
    .accessibilityValue(Text(tr(!enabled ? "开启弹幕" : chat.status == .failed ? "弹幕连接失败" : "关闭弹幕")))
  }
}

@MainActor private struct MovieChatCanvas: View {
  @ObservedObject var chat: MovieChat
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  @ScaledMetric private var fontSize: CGFloat = 15
  @State private var flights: [DanmakuQueue.Flight] = []
  @State private var current: Layout?

  var body: some View {
    GeometryReader { space in
      if let area = chat.area {
        let height = space.size.height * area.fraction
        let step = fontSize * 1.5
        let width = space.size.width
        let layout = Layout(width: width, height: height, area: area, scale: fontSize, reduce: reduceMotion)
        TimelineView(.animation(minimumInterval: 1.0 / 30, paused: flights.isEmpty || reduceMotion)) { _ in
          let now = ProcessInfo.processInfo.systemUptime
          ZStack(alignment: .topLeading) {
            ForEach(flights) { flight in
              Text(verbatim: flight.text)
                .font(.system(size: fontSize)).foregroundColor(.white)
                .shadow(color: .black, radius: 2, x: 1, y: 1)
                .lineLimit(1).fixedSize(horizontal: !reduceMotion, vertical: true)
                .offset(x: flight.x(at: now, viewport: width, reduceMotion: reduceMotion),
                        y: step * CGFloat(flight.lane))
            }
          }.frame(width: width, height: height, alignment: .topLeading).clipped()
        }
        .frame(maxHeight: .infinity, alignment: area == .bottomHalf ? .bottom : .top)
        .task(id: Drawing(layout: layout, revision: chat.revision)) {
          if current != layout {
            current = layout
            chat.queue.resetLanes()
            flights = []
          }
          while !Task.isCancelled {
            chat.queue.advance(at: ProcessInfo.processInfo.systemUptime, viewport: width,
                               lanes: max(1, Int(height / step)), gap: fontSize * 2, reduceMotion: reduceMotion) { text in
              #if os(iOS)
              let font = UIFont.systemFont(ofSize: fontSize)
              #else
              let font = NSFont.systemFont(ofSize: fontSize)
              #endif
              return (text as NSString).size(withAttributes: [.font: font]).width.rounded(.up)
            }
            flights = chat.queue.flights
            if chat.queue.isEmpty { break }
            do { try await Task.sleep(nanoseconds: 100_000_000) } catch { break }
          }
        }
      }
    }
  }

  private struct Drawing: Equatable {
    let layout: Layout
    let revision: Int
  }

  private struct Layout: Equatable {
    let width: CGFloat
    let height: CGFloat
    let area: DanmakuArea
    let scale: CGFloat
    let reduce: Bool
  }
}

@MainActor
struct MovieReader: View {
  let key: ChapterKey
  let title: String
  let incognito: Bool
  let showBack: Bool
  let tr: (String) -> String
  let back: () -> Void
  var library: SourceLibrary? = nil
  var bundle: ChapterKey? = nil
  var recording: RecordingVolume? = nil
  var isLive: Bool = false
  var captions: [VoiceNode] = []
  var tracks: [VoiceNode] = []
  var playOnOpen = true
  var voiceInfo: VoiceWorkInformation? = nil
  var voiceTimeline: VoiceSequenceState? = nil
  var voiceCaptions: ((VoiceNode)->[VoiceNode])? = nil
  var playlistPermission: AuthorPlaylistPermission? = nil
  var playlistPrevious: (() -> Void)? = nil
  var playlistNext: (() -> Void)? = nil
  var playlistItems: [AuthorVideoItem] = []
  var choosePlaylistItem: ((String) -> Void)? = nil
  var selectTrack: ((VoiceNode, Bool) -> Void)? = nil
  @State private var transitioned = false
  @State private var caption: VoiceNode?
  @State private var showingVoiceInfo = false
  @State private var showingVoiceTimeline = false
  @State private var voiceBackground = false
  @State private var savingVoiceBackground = false
  @State private var voiceBackgroundError = false
  @StateObject private var playback = MoviePlayback()
  @StateObject private var chat = MovieChat()
  @State private var timedSource: String?
  @State private var timedEnabled = false
  @State private var chatEnabled = true
  @State private var chatRetry = 0
  @State private var retry = 0
  @State private var loadedRetry: Int?
  @State private var liveFullScreen = false
  @State private var line: MoviePlayback.Line?
  @State private var changing = false
  @State private var linePlayback: (play: Bool, muted: Bool, volume: Float, rate: Float)?
  @State private var webReady = false
  @State private var webFailed = false
  @Environment(\.scenePhase) private var phase
  @Environment(\.privacyObscured) private var obscured
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  private var voiceAudio: Bool { tracks.first(where: { $0.id == key.chapterId })?.type == "audio" }
  private var allowsBackground: Bool { voiceAudio && voiceBackground && !incognito && !obscured }
  private var chatActive: Bool {
    phase == .active && !obscured && !changing && chatEnabled && chat.area != nil &&
      chat.configuredKey == key && library != nil && recording == nil && bundle == nil && !playback.failed
  }
  private func syncVoiceControls() {
    let center = VoiceRemoteControls.shared
    guard allowsBackground else { center.end(playback); return }
    if center.owns(playback) { center.refresh(playback) }
    else if phase == .active { center.activate(playback, label: tr("音声")) }
  }
  private func leavingForeground() {
    if !allowsBackground || !VoiceRemoteControls.shared.owns(playback) { playback.interrupt() }
    else { playback.holdSpeed(false); playback.checkpoint() }
  }
  private func setVoiceBackground(_ value: Bool) {
    guard let session=playback.session, !savingVoiceBackground, !incognito, !obscured else {return}
    savingVoiceBackground=true
    Task {
      defer {savingVoiceBackground=false}
      do {
        try await session.setVoiceBackgroundEnabled(value)
        NotificationCenter.default.post(name:VoiceRemoteControls.preferenceChanged, object:NSNumber(value:value))
        voiceBackgroundError=false
      } catch {voiceBackgroundError=true}
    }
  }
  var body: some View {
    VStack(spacing: liveFullScreen ? 0 : nil) {
      if !liveFullScreen {
      HStack(spacing: 10) {
        if showBack {
          Button {
            playback.interrupt()
            Task { if await playback.checkpoint()?.value != false { back() } }
          } label: {
            Image(systemName: "arrow.left")
          }
          .buttonStyle(ParkCircleGlassButtonStyle())
          .accessibilityLabel(Text(tr("返回")))
        }
        Text(voiceAudio ? tr("音声") : title).font(.subheadline.weight(.semibold)).lineLimit(1)
        Spacer(minLength: 4)
        if timedSource == key.source, playback.player != nil, !playback.failed, !isLive, !voiceAudio {
          Button { timedEnabled.toggle() } label: {
            Label(tr(timedEnabled ? "关闭弹幕" : "开启弹幕"), systemImage: timedEnabled ? "text.bubble.fill" : "text.bubble")
          }
          .labelStyle(.iconOnly)
          .buttonStyle(ParkCircleGlassButtonStyle(size: 34))
        }
        if chat.area != nil, chat.configuredKey == key, let session = playback.session, playback.player != nil, !playback.failed {
          MovieChatControls(chat: chat, session: session, enabled: $chatEnabled, tr: tr, retry: { chatRetry += 1 })
            .buttonStyle(ParkGlassPillButtonStyle())
        }
        #if os(iOS)
        if isLive, playback.player != nil, !playback.failed {
          Button {
            withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.2)) { liveFullScreen = true }
          } label: {
            Image(systemName: "arrow.up.left.and.arrow.down.right")
          }
          .buttonStyle(ParkCircleGlassButtonStyle(size: 34))
          .accessibilityLabel(Text(tr("全屏")))
        }
        #endif
        if playlistPermission != nil {
          Menu {
            ForEach(playlistItems) { item in
              Button { leaveForPlaylistItem { choosePlaylistItem?(item.id) } } label: {
                if item.id == key.workId { Label(item.title, systemImage: "checkmark") }
                else { Text(item.title) }
              }.disabled(item.id == key.workId)
            }
          } label: { Image(systemName: "list.bullet") }
            .accessibilityLabel(Text(tr("播放列表"))).disabled(transitioned)
          Button { leaveForPlaylistItem(playlistPrevious) } label: { Image(systemName: "backward.end") }
            .accessibilityLabel(Text(tr("上一集"))).disabled(playlistPrevious == nil || transitioned)
          Button { leaveForPlaylistItem(playlistNext) } label: { Image(systemName: "forward.end") }
            .accessibilityLabel(Text(tr("下一集"))).disabled(playlistNext == nil || transitioned)
        }
        if playback.options.count > 1, let selected = playback.selectedLine {
          Menu {
            ForEach(playback.options.indices, id: \.self) { index in
              Button {
                guard selected != index, !changing else { return }
                let choice = MoviePlayback.Line(index: index, label: playback.options[index].label)
                changing = true
                playback.holdSpeed(false)
                if let player = playback.player {
                  var rate = player.rate
                  if #available(iOS 16, macOS 13, *), rate == 0 { rate = player.defaultRate }
                  linePlayback = (player.timeControlStatus != .paused, player.isMuted, player.volume, rate > 0 ? rate : 1)
                }
                playback.interrupt()
                Task {
                  defer { changing = false }
                  if await playback.checkpoint()?.value != false {
                    line = choice
                    retry += 1
                  }
                }
              } label: {
                if selected == index {
                  Label(playback.options[index].label, systemImage: "checkmark")
                } else {
                  Text(playback.options[index].label)
                }
              }
            }
          } label: {
            Label(playback.options[selected].label, systemImage: "slider.horizontal.3")
              .lineLimit(1)
          }
          .buttonStyle(ParkGlassPillButtonStyle())
          .disabled(changing)
        }
      }
      .padding(.horizontal, 12)
      .padding(.vertical, 8)
      .padding(.horizontal, 4)
      }
      if playback.failed {
        if let page = playback.confirmation {
          Text(tr("站点需要在浏览器中确认后访问"))
          MovieConfirmationButton(page: page, tr: tr) { retry += 1 }
        } else {
          ParkEmptyStateView(icon: "exclamationmark.triangle", title: tr(playback.failureMessage ?? "媒体播放失败"))
        }
        Button(tr("重试")) { retry += 1 }.buttonStyle(ParkPrimaryPillButtonStyle())
      } else if let web = playback.web {
        IsolatedSitePage(
          policy: .video(web), suspended: playback.webPaused || obscured || phase != .active,
          ready: $webReady, failed: $webFailed
        )
        .allowsHitTesting(
          webReady && !webFailed && !playback.webPaused && !obscured && phase == .active)
        if webFailed {
          Button(tr("媒体播放失败") + " · " + tr("重试")) { retry += 1 }
        } else if !webReady {
          ProgressView()
        } else if playback.webPaused {
          Button(tr("播放")) { playback.startWeb() }.disabled(obscured || phase != .active)
        }
      } else if let player = playback.player {
        if voiceAudio {
          ScrollView {
            VStack(spacing: 16) {
              VStack(spacing: 6) {
                Image(systemName: "waveform").font(.largeTitle).foregroundColor(.accentColor)
                  .padding(.bottom, 6).accessibilityHidden(true)
                Text(title).font(.title2.bold()).fixedSize(horizontal: false, vertical: true)
                if let info = voiceInfo, !info.title.isEmpty, info.title != title {
                  Text(info.title).font(.subheadline).foregroundColor(.secondary)
                }
              }
              .multilineTextAlignment(.center)
              .padding(.top, 12)
              playerContent(player).clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
              trackNavigation
              Divider()
              playbackOptions(player)
            }
            .frame(maxWidth: 560)
            .padding(.horizontal, 20)
            .padding(.bottom, 24)
            .frame(maxWidth: .infinity)
          }
        } else {
          playerContent(player)
          trackNavigation
          playbackOptions(player)
        }
      } else {
        ParkPageLoading()
      }
    }
    .task(id: retry) {
      let needsLoad = loadedRetry != retry || (playback.player == nil && playback.web == nil)
      if needsLoad {
        loadedRetry = retry
        webReady = false
        webFailed = false
        let requestedMS=tracks.isEmpty ? nil : voiceTimeline?.requestedOffset(key.chapterId)
        await playback.load(
          key: key, title: title, incognito: incognito, library: library, bundle: bundle, recording: recording, line: line,
          playlistPermission: playlistPermission, initialOffsetMS: requestedMS, live: isLive)
        guard !Task.isCancelled else{return}
        if let state=voiceTimeline, !tracks.isEmpty, let player=playback.player {
          if let seconds=player.currentItem?.duration.seconds {state.length(key.chapterId,seconds)}
          if let requestedMS {state.acknowledge(key.chapterId,ms:requestedMS)}
        }
        if voiceAudio, let opened=playback.session {
          let value=(try? await opened.voiceBackgroundEnabled()) ?? false
          guard !Task.isCancelled, playback.session === opened else{return}
          voiceBackground=value;syncVoiceControls()
        }
      }
      while !Task.isCancelled && playback.player != nil && !playback.failed {
        do { try await Task.sleep(nanoseconds: 3_000_000_000) } catch { return }
        playback.tick()
      }
    }
    .onChange(of: playback.failed) { failed in
      if failed { liveFullScreen = false }
    }
    .onChange(of: playback.player) { player in
      guard let player else { return }
      let previous = linePlayback
      linePlayback = nil
      if let previous {
        player.isMuted = previous.muted
        player.volume = previous.volume
        if #available(iOS 16, macOS 13, *), !isLive { player.defaultRate = previous.rate }
      }
      if (previous?.play ?? playOnOpen) && !obscured && phase == .active {
        player.play()
        if let previous, !isLive { player.rate = previous.rate }
      }
    }
    .onChange(of: phase) { if $0 != .active { leavingForeground() } else {syncVoiceControls()} }
    .onReceive(NotificationCenter.default.publisher(for:.parkPlaybackFocusClaimed)) { event in
      if let owner=event.object as? MoviePlayback, owner === playback { syncVoiceControls() }
      else { VoiceRemoteControls.shared.end(playback) }
    }
    .onReceive(NotificationCenter.default.publisher(for:VoiceRemoteControls.preferenceChanged)) { event in
      guard voiceAudio,let value=event.object as? NSNumber else{return}
      voiceBackground=value.boolValue;syncVoiceControls()
      if !voiceBackground && phase != .active { playback.interrupt() }
    }
    .onReceive(NotificationCenter.default.publisher(for: .AVPlayerItemDidPlayToEndTime)) { event in
      guard playlistPermission != nil, phase == .active, !obscured,
            let item = event.object as? AVPlayerItem, playback.player?.currentItem === item else { return }
      leaveForPlaylistItem(playlistNext)
    }
    #if os(macOS)
      .onReceive(NotificationCenter.default.publisher(for: NSApplication.didResignActiveNotification)) { _ in leavingForeground() }
    #endif
    .onChange(of: obscured) { if $0 { playback.interrupt() } }
    .onChange(of: incognito) { enabled in
      playback.setIncognito(enabled)
      voiceTimeline?.clear();showingVoiceTimeline=false;showingVoiceInfo=false
      if enabled && VoiceRemoteControls.shared.owns(playback) { playback.interrupt() } else {syncVoiceControls()}
    }
    #if os(iOS)
      .background(liveFullScreen ? Color.black.ignoresSafeArea() : Color.clear.ignoresSafeArea())
      .statusBarHidden(liveFullScreen)
      .onReceive(NotificationCenter.default.publisher(for: AVAudioSession.interruptionNotification))
      { event in
        if (event.userInfo?[AVAudioSessionInterruptionTypeKey] as? NSNumber)?.uintValue
          == AVAudioSession.InterruptionType.began.rawValue
        {
          playback.interrupt()
        }
      }
    #endif
  }
  private func playerContent(_ player: AVPlayer) -> some View {
    movieSurface(player)
      .overlay {
        if timedEnabled, timedSource == key.source, phase == .active, !obscured, !isLive, !voiceAudio,
           let session = playback.session, let library, bundle == nil, recording == nil {
          TimedOverlay(session: session, library: library, key: key, player: player, tr: tr).id(key)
        }
      }
      .task(id: key) {
        timedSource = nil
        guard !isLive, !voiceAudio, let library, let session = playback.session,
              bundle == nil, recording == nil else { return }
        if (try? await session.supportsTimedMessages(library, source: key.source)) == true, !Task.isCancelled {
          timedSource = key.source
        }
      }
      .frame(minHeight: voiceAudio ? 128 : 0, maxHeight: voiceAudio ? 128 : .infinity)
      .task(id: MovieChat.Configuration(player: ObjectIdentifier(player), key: key)) {
        guard let library, let session = playback.session, bundle == nil, recording == nil else { return }
        await chat.configure(library, session: session, key: key)
      }
      .task(id: MovieChat.Connection(player: ObjectIdentifier(player), key: key, active: chatActive, retry: chatRetry)) {
        guard chatActive, let library, let session = playback.session else { chat.stop(); return }
        await chat.listen(library, session: session, key: key)
      }
      .overlay(alignment: .topTrailing) {
        if playback.temporarySpeed {
          Text("2×").monospacedDigit().padding(6).background(.regularMaterial, in: Capsule())
            .padding().allowsHitTesting(false)
        }
      }
      .onReceive(NotificationCenter.default.publisher(for: .AVPlayerItemDidPlayToEndTime)) { event in
        guard !obscured, phase == .active, let item = event.object as? AVPlayerItem,
          item === player.currentItem, let index = tracks.firstIndex(where: { $0.id == key.chapterId }),
          index + 1 < tracks.count else { return }
        changeTrack(tracks[index + 1], play: true, offset:0)
      }
  }

  @ViewBuilder private var trackNavigation: some View {
    if tracks.count > 1, let index = tracks.firstIndex(where: { $0.id == key.chapterId }) {
      trackControls(index)
    }
  }

  @ViewBuilder private func playbackOptions(_ player: AVPlayer) -> some View {
    if let state=voiceTimeline,let choices=voiceCaptions,!tracks.isEmpty,let session=playback.session {
      Button(tr("字幕时间轴")){showingVoiceTimeline=true}
        .sheet(isPresented:$showingVoiceTimeline) {
          VoiceSequencePanel(state:state,tracks:tracks,current:key.chapterId,choices:choices,
            read:{node in try await session.voiceCues(library,key:bundle ?? key,node:node.id)},
            now:{
              let t=player.currentTime().seconds
              return t.isFinite && t>=0 && t<315576000 ? Int64((t*1000).rounded()) : 0
            },select:{id,ms in
              guard ms>=0,let target=tracks.first(where:{$0.id==id}) else{return}
              showingVoiceTimeline=false
              if id==key.chapterId { player.seek(to:CMTime(value:ms,timescale:1000),toleranceBefore:.zero,toleranceAfter:.zero) }
              else { changeTrack(target,offset:ms) }
            },tr:tr,close:{showingVoiceTimeline=false})
        }
    }
    if let voiceInfo, !tracks.isEmpty {
      Button(tr("作品详情")) {showingVoiceInfo=true}
        .sheet(isPresented:$showingVoiceInfo) {
          VoiceInformationPage(info:voiceInfo, key:key, session:incognito ? nil:playback.session, track:title, offline:bundle != nil, tr:tr,
            close:{showingVoiceInfo=false})
        }
    }
    if voiceAudio {
      Toggle(tr("后台播放"),isOn:Binding(get:{voiceBackground},set:setVoiceBackground))
        .disabled(incognito || obscured || savingVoiceBackground || playback.session == nil)
      if voiceBackgroundError { Text(tr("后台播放不可用")) }
    }
    if let session = playback.session, !captions.isEmpty {
      Menu(tr("字幕")) {
        ForEach(captions) { node in Button(node.name) { caption = node } }
      }.sheet(item: $caption) { node in
        VoiceCaptionPage(session: session, library: library, key: bundle ?? key, node: node, tr: tr,
          dismiss: { caption = nil }, seek: { milliseconds in
            player.seek(to: CMTime(value: milliseconds, timescale: 1000), toleranceBefore: .zero, toleranceAfter: .zero)
          })
      }
    }
    if playback.saveFailed { Button(tr("保存失败，请重试")) { playback.checkpoint() } }
  }

  private func trackControls(_ index: Int) -> some View {
    HStack {
      Button {
        if index > 0 { changeTrack(tracks[index - 1]) }
      } label: { Image(systemName: "backward.end.fill").frame(width: 44, height: 44).contentShape(Rectangle()) }
        .accessibilityLabel(Text(tr("上一曲")))
        .accessibilityValue(Text(index > 0 ? tracks[index - 1].name : "")).disabled(index == 0)
      Menu {
        ForEach(tracks) { track in
          Button { changeTrack(track) } label: {
            if track.id == key.chapterId { Label(track.name, systemImage: "checkmark") }
            else { Text(track.name) }
          }.disabled(track.id == key.chapterId)
        }
      } label: {
        Label(voiceAudio ? tr("当前曲目") : tracks[index].name, systemImage: "list.bullet")
          .lineLimit(1).frame(maxWidth: 300, minHeight: 44)
      }.accessibilityLabel(Text(tr("当前曲目"))).accessibilityValue(Text(tracks[index].name))
      Button {
        if index + 1 < tracks.count { changeTrack(tracks[index + 1]) }
      } label: { Image(systemName: "forward.end.fill").frame(width: 44, height: 44).contentShape(Rectangle()) }
        .accessibilityLabel(Text(tr("下一曲")))
        .accessibilityValue(Text(index + 1 < tracks.count ? tracks[index + 1].name : "")).disabled(index + 1 >= tracks.count)
    }
    .buttonStyle(.plain)
    .disabled(transitioned || selectTrack == nil)
  }

  @ViewBuilder private func movieSurface(_ player: AVPlayer) -> some View {
    #if os(iOS)
      if isLive {
        VideoPlayer(player: player) {
          if chatActive { MovieChatCanvas(chat: chat).allowsHitTesting(false) }
        }
        .ignoresSafeArea(liveFullScreen ? .all : [])
        .overlay(alignment: .top) {
          if liveFullScreen {
            HStack(spacing: 10) {
              Button {
                withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.2)) { liveFullScreen = false }
              } label: {
                Label(tr("退出全屏"), systemImage: "arrow.down.right.and.arrow.up.left")
                  .font(.caption.weight(.semibold))
              }
              .buttonStyle(ParkGlassPillButtonStyle())
              if chat.area != nil, chat.configuredKey == key, let session = playback.session {
                MovieChatControls(chat: chat, session: session, enabled: $chatEnabled, tr: tr, retry: { chatRetry += 1 })
                  .buttonStyle(ParkGlassPillButtonStyle())
              }
            }
            .padding(.top, 14)
            .zIndex(10)
          }
        }
        .accessibilityIdentifier("movie-player")
      } else {
        MovieTouchPlayer(playback: playback, player: player, holdEnabled: phase == .active && !obscured && !voiceAudio,
          automaticNowPlaying: !voiceAudio && !incognito && !obscured, isLive: false, change: playback.holdSpeed, skip: playback.skip,
          chat: chatActive ? chat : nil)
          .accessibilityIdentifier("movie-player")
      }
    #else
      VideoPlayer(player: player)
        .overlay { if chatActive { MovieChatCanvas(chat: chat).allowsHitTesting(false) } }
        .accessibilityIdentifier("movie-player")
        .background(MovieMouseHold(enabled: phase == .active && !obscured && !isLive && !voiceAudio, change: playback.holdSpeed, skip: playback.skip))
    #endif
  }

  private func leaveForPlaylistItem(_ action: (() -> Void)?) {
    guard !transitioned, let action else { return }
    transitioned = true
    playback.interrupt()
    Task {
      if await playback.checkpoint()?.value != false { action() }
      else { transitioned = false }
    }
  }

  private func changeTrack(_ track: VoiceNode, play: Bool? = nil, offset:Int64?=nil) {
    guard !transitioned, let selectTrack else { return }
    let resume = play ?? (playback.player?.timeControlStatus != .paused && playback.player != nil)
    transitioned = true
    playback.interrupt()
    Task {
      defer { transitioned = false }
      if await playback.checkpoint()?.value != false {
        voiceTimeline?.cancel();if let offset{voiceTimeline?.request(track.id,offset)}
        selectTrack(track, resume)
      }
    }
  }

}

#if os(iOS)
/// 纯 UIView 弹幕层：避免向 AVPlayerViewController 挂载子 UIViewController，
/// 彻底防止全屏/缩放过渡时 AVKit 迁移 contentOverlayView 引发的层级冲突闪退。
@MainActor private final class MovieChatOverlayView: UIView {
  @MainActor private final class LinkProxy: NSObject {
    weak var target: MovieChatOverlayView?
    init(_ target: MovieChatOverlayView) { self.target = target }
    @objc func tick() { target?.step() }
  }

  private struct LayoutKey: Equatable {
    let width: CGFloat
    let height: CGFloat
    let area: DanmakuArea
    let fontSize: CGFloat
    let reduceMotion: Bool
  }

  weak var chat: MovieChat?
  private var displayLink: CADisplayLink?
  private var labels: [UUID: UILabel] = [:]
  private var lastLayout: LayoutKey?

  init(chat: MovieChat) {
    self.chat = chat
    super.init(frame: .zero)
    backgroundColor = .clear
    isUserInteractionEnabled = false
    clipsToBounds = true
  }

  required init?(coder: NSCoder) { nil }

  override func didMoveToWindow() {
    super.didMoveToWindow()
    if window != nil { start() } else { stop() }
  }

  func start() {
    guard displayLink == nil else { return }
    let link = CADisplayLink(target: LinkProxy(self), selector: #selector(LinkProxy.tick))
    link.preferredFramesPerSecond = 30
    link.add(to: .main, forMode: .common)
    displayLink = link
  }

  func stop() {
    displayLink?.invalidate()
    displayLink = nil
  }

  func clearLabels() {
    for label in labels.values { label.removeFromSuperview() }
    labels.removeAll()
  }

  private func step() {
    guard let chat, let area = chat.area, bounds.width > 1, bounds.height > 1 else {
      if !labels.isEmpty { clearLabels() }
      return
    }
    let fontSize = UIFontMetrics.default.scaledValue(for: 15)
    let reduceMotion = UIAccessibility.isReduceMotionEnabled
    let width = bounds.width
    let height = bounds.height * area.fraction
    let stepHeight = fontSize * 1.5
    let topOffset = area == .bottomHalf ? bounds.height - height : 0
    let layout = LayoutKey(width: width.rounded(), height: height.rounded(), area: area,
                           fontSize: fontSize.rounded(), reduceMotion: reduceMotion)
    if lastLayout != layout {
      lastLayout = layout
      chat.queue.resetLanes()
      clearLabels()
    }
    let now = ProcessInfo.processInfo.systemUptime
    let font = UIFont.systemFont(ofSize: fontSize)
    chat.queue.advance(at: now, viewport: Double(width),
                       lanes: max(1, Int(height / stepHeight)),
                       gap: Double(fontSize * 2), reduceMotion: reduceMotion) { text in
      Double((text as NSString).size(withAttributes: [.font: font]).width.rounded(.up))
    }
    let flights = chat.queue.flights
    let activeIDs = Set(flights.map(\.id))
    for (id, label) in labels where !activeIDs.contains(id) {
      label.removeFromSuperview()
      labels.removeValue(forKey: id)
    }
    for flight in flights {
      let label: UILabel
      if let existing = labels[flight.id] {
        label = existing
      } else {
        let created = UILabel()
        created.text = flight.text
        created.font = font
        created.textColor = .white
        created.numberOfLines = 1
        created.layer.shadowColor = UIColor.black.cgColor
        created.layer.shadowOpacity = 1
        created.layer.shadowRadius = 2
        created.layer.shadowOffset = CGSize(width: 1, height: 1)
        if reduceMotion {
          created.lineBreakMode = .byTruncatingTail
          let size = created.sizeThatFits(CGSize(width: width, height: stepHeight))
          created.frame.size = CGSize(width: min(width, size.width), height: size.height)
        } else {
          created.sizeToFit()
        }
        addSubview(created)
        labels[flight.id] = created
        label = created
      }
      let x = CGFloat(flight.x(at: now, viewport: Double(width), reduceMotion: reduceMotion))
      let y = topOffset + stepHeight * CGFloat(flight.lane)
      label.frame.origin = CGPoint(x: x, y: y)
    }
  }

  deinit {
    displayLink?.invalidate()
  }
}

@MainActor private struct MovieTouchPlayer: UIViewControllerRepresentable {
  let playback: MoviePlayback
  let player: AVPlayer
  let holdEnabled: Bool
  let automaticNowPlaying: Bool
  let isLive: Bool
  let change: (Bool) -> Void
  let skip: (Double) -> Void
  let chat: MovieChat?

  // AVKit moves the presentation to a different view hierarchy during fullscreen.
  // Keep the player attached through the transition, including interactive cancellation.
  @MainActor final class Coordinator: NSObject, UIGestureRecognizerDelegate, AVPlayerViewControllerDelegate {
    private static var leaseKey: UInt8 = 0
    let playback: MoviePlayback
    init(playback: MoviePlayback) { self.playback = playback }
    private var fullScreen = false
    private var detached = false
    private var pictureInPicture = false

    private func reconcile(_ controller: AVPlayerViewController) {
      if fullScreen || pictureInPicture {
        playback.presentedController = controller
        // AVKit's delegate is weak. Retain the playback session until presentation
        // ends even if SwiftUI dismantles the inline view while changing layout.
        objc_setAssociatedObject(controller, &Self.leaseKey, self, .OBJC_ASSOCIATION_RETAIN_NONATOMIC)
        return
      }
      if playback.presentedController === controller {
        playback.presentedController = nil
        objc_setAssociatedObject(controller, &Self.leaseKey, nil, .OBJC_ASSOCIATION_RETAIN_NONATOMIC)
        if let waiting = playback.waitingController {
          playback.waitingController = nil
          waiting.player = playback.player
        }
      }
      if detached {
        if playback.waitingController === controller { playback.waitingController = nil }
        controller.delegate = nil
        controller.player = nil
      }
    }

    func detach(_ controller: AVPlayerViewController) {
      detached = true
      reconcile(controller)
    }

    func playerViewController(_ controller: AVPlayerViewController,
        willBeginFullScreenPresentationWithAnimationCoordinator transition: UIViewControllerTransitionCoordinator) {
      fullScreen = true
      reconcile(controller)
      transition.animate(alongsideTransition: nil) { [weak self, weak controller] context in
        guard let self, let controller, context.isCancelled else { return }
        self.fullScreen = false
        self.reconcile(controller)
      }
    }

    func playerViewController(_ controller: AVPlayerViewController,
        willEndFullScreenPresentationWithAnimationCoordinator transition: UIViewControllerTransitionCoordinator) {
      transition.animate(alongsideTransition: nil) { [weak self, weak controller] context in
        guard let self, let controller, !context.isCancelled else { return }
        self.fullScreen = false
        self.reconcile(controller)
      }
    }

    func playerViewControllerWillStartPictureInPicture(_ controller: AVPlayerViewController) {
      pictureInPicture = true
      reconcile(controller)
    }
    func playerViewControllerDidStopPictureInPicture(_ controller: AVPlayerViewController) {
      pictureInPicture = false
      reconcile(controller)
    }
    func playerViewController(_ controller: AVPlayerViewController, failedToStartPictureInPictureWithError error: Error) {
      playerViewControllerDidStopPictureInPicture(controller)
    }

    var chatOverlay: MovieChatOverlayView?
    var change: ((Bool) -> Void)?
    var skip: ((Double) -> Void)?
    lazy var edgeTap: UITapGestureRecognizer = {
      let tap = UITapGestureRecognizer(target: self, action: #selector(jump(_:)))
      tap.numberOfTapsRequired = 2
      tap.cancelsTouchesInView = false
      tap.delegate = self
      return tap
    }()

    @objc private func jump(_ tap: UITapGestureRecognizer) {
      guard let view = tap.view, view.bounds.width > 0 else { return }
      let x = tap.location(in: view).x / view.bounds.width
      if x < 0.2 { skip?(-5) }
      else if x > 0.8 { skip?(5) }
    }

    lazy var hold: UILongPressGestureRecognizer = {
      let press = UILongPressGestureRecognizer(target: self, action: #selector(track(_:)))
      press.minimumPressDuration = 0.45
      press.cancelsTouchesInView = false
      press.delaysTouchesBegan = false
      press.delaysTouchesEnded = false
      press.delegate = self
      return press
    }()

    @objc private func track(_ gesture: UILongPressGestureRecognizer) {
      switch gesture.state {
      case .began: change?(true)
      case .cancelled, .ended, .failed: change?(false)
      default: break
      }
    }

    func gestureRecognizer(_ gesture: UIGestureRecognizer, shouldReceive touch: UITouch) -> Bool {
      var view = touch.view
      while let current = view {
        if current is UIControl { return false }
        view = current.superview
      }
      return true
    }

    func gestureRecognizer(_ gesture: UIGestureRecognizer,
                           shouldRecognizeSimultaneouslyWith other: UIGestureRecognizer) -> Bool { true }
  }

  func makeCoordinator() -> Coordinator { Coordinator(playback: playback) }

  private func attach(_ controller: AVPlayerViewController) {
    if let active = playback.presentedController, active !== controller {
      playback.waitingController = controller
    } else if controller.player !== player {
      controller.player = player
    }
  }

  func makeUIViewController(context: Context) -> AVPlayerViewController {
    let controller = AVPlayerViewController()
    controller.delegate = context.coordinator
    controller.updatesNowPlayingInfoCenter = automaticNowPlaying
    // Use the system PiP handoff whenever the device supports it.  AVPlayer
    // retains the current time and resumes the same item when PiP returns.
    controller.allowsPictureInPicturePlayback = AVPictureInPictureController.isPictureInPictureSupported()
    if #available(iOS 14.2, *) {
      controller.canStartPictureInPictureAutomaticallyFromInline = true
    }
    attach(controller)
    controller.view.addGestureRecognizer(context.coordinator.hold)
    controller.view.addGestureRecognizer(context.coordinator.edgeTap)
    return controller
  }

  func updateUIViewController(_ controller: AVPlayerViewController, context: Context) {
    controller.updatesNowPlayingInfoCenter = automaticNowPlaying
    attach(controller)
    context.coordinator.change = change
    context.coordinator.hold.isEnabled = holdEnabled
    context.coordinator.skip = skip
    context.coordinator.edgeTap.isEnabled = holdEnabled && !isLive
    if let chat, let surface = controller.contentOverlayView {
      if let overlay = context.coordinator.chatOverlay {
        overlay.chat = chat
        if overlay.superview !== surface {
          overlay.frame = surface.bounds
          surface.addSubview(overlay)
        }
      } else {
        let overlay = MovieChatOverlayView(chat: chat)
        overlay.frame = surface.bounds
        overlay.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        surface.addSubview(overlay)
        context.coordinator.chatOverlay = overlay
      }
    } else {
      Self.removeChat(context.coordinator)
    }
  }

  private static func removeChat(_ coordinator: Coordinator) {
    guard let overlay = coordinator.chatOverlay else { return }
    overlay.stop()
    overlay.clearLabels()
    overlay.removeFromSuperview()
    coordinator.chatOverlay = nil
  }

  static func dismantleUIViewController(_ controller: AVPlayerViewController, coordinator: Coordinator) {
    removeChat(coordinator)
    controller.view.removeGestureRecognizer(coordinator.hold)
    controller.view.removeGestureRecognizer(coordinator.edgeTap)
    coordinator.skip = nil
    coordinator.change?(false)
    coordinator.change = nil
    coordinator.detach(controller)
  }
}
#endif

#if os(macOS)
@MainActor private struct MovieMouseHold: NSViewRepresentable {
  let enabled: Bool
  let change: (Bool) -> Void
  let skip: (Double) -> Void

  func makeNSView(context: Context) -> Monitor { Monitor() }
  func updateNSView(_ view: Monitor, context: Context) {
    view.change = change
    view.skip = skip
    view.enabled = enabled
    if !enabled { view.endHold() }
  }
  static func dismantleNSView(_ view: Monitor, coordinator: ()) { view.stop() }

  final class Monitor: NSView {
    var change: ((Bool) -> Void)?
    var skip: ((Double) -> Void)?
    var enabled = false
    private var events: Any?
    private var timer: Timer?
    private var start: CGPoint?
    private var held = false

    override func hitTest(_ point: NSPoint) -> NSView? { nil }

    override func viewDidMoveToWindow() {
      super.viewDidMoveToWindow()
      stop()
      guard let window else { return }
      NotificationCenter.default.addObserver(self, selector: #selector(resigned(_:)), name: NSWindow.didResignKeyNotification, object: window)
      events = NSEvent.addLocalMonitorForEvents(matching: [.leftMouseDown, .leftMouseDragged, .leftMouseUp]) { [weak self] event in
        self?.handle(event)
        return event
      }
    }

    private func handle(_ event: NSEvent) {
      if event.type == .leftMouseUp { endHold(); return }
      guard enabled, let window, event.window === window, window.isKeyWindow, window.attachedSheet == nil else { endHold(); return }
      let point = convert(event.locationInWindow, from: nil)
      guard visibleRect.contains(point) else { endHold(); return }
      if event.type == .leftMouseDragged {
        if let start, hypot(point.x - start.x, point.y - start.y) > 10 { endHold() }
        return
      }
      endHold()
      guard event.clickCount <= 2, let content = window.contentView else { return }
      var hit = content.hitTest(content.convert(event.locationInWindow, from: nil))
      while let view = hit {
        if view is NSControl { return }
        hit = view.superview
      }
      if event.clickCount == 2 {
        let x = point.x / max(1, bounds.width)
        if x < 0.2 { skip?(-5) }
        else if x > 0.8 { skip?(5) }
        return
      }
      start = point
      let wait = Timer(timeInterval: 0.45, target: self, selector: #selector(beginHold(_:)), userInfo: nil, repeats: false)
      timer = wait
      RunLoop.main.add(wait, forMode: .common)
    }

    @objc private func beginHold(_ sender: Timer) {
      guard sender === timer, start != nil, enabled, window?.isKeyWindow == true, NSEvent.pressedMouseButtons & 1 != 0 else { return }
      held = true
      change?(true)
    }

    @objc private func resigned(_ note: Notification) { endHold() }

    func endHold() {
      timer?.invalidate()
      timer = nil
      start = nil
      if held { held = false; change?(false) }
    }

    func stop() {
      endHold()
      NotificationCenter.default.removeObserver(self, name: NSWindow.didResignKeyNotification, object: nil)
      if let events { NSEvent.removeMonitor(events); self.events = nil }
    }
  }
}
#endif

@MainActor private struct TimedOverlay: View {
  let session: ProgressSession
  let library: SourceLibrary
  let key: ChapterKey
  let player: AVPlayer
  let tr: (String) -> String
  @State private var rows: [ProgressSession.TimedMessage] = []
  @Environment(\.scenePhase) private var phase
  @State private var playing = false
  @State private var failed = false
  @State private var retry = 0
  @Environment(\.accessibilityReduceMotion) private var reduceMotion

  var body: some View {
    Group {
      if failed {
        Button(tr("重试弹幕")) { retry += 1 }
      } else if !rows.isEmpty {
        TimelineView(.animation(minimumInterval: reduceMotion ? 0.25 : 1.0 / 30,
                                paused: !playing || phase != .active)) { _ in
          Canvas { context, size in
            let now = player.currentTime().seconds
            guard now.isFinite else { return }
            var lo = 0, hi = rows.count
            while lo < hi {
              let mid = (lo + hi) / 2
              if rows[mid].time <= now - 6 { lo = mid + 1 } else { hi = mid }
            }
            context.addFilter(.shadow(color: .black, radius: 2))
            var end = lo
            while end < rows.count && rows[end].time <= now { end += 1 }
            var occupied = Set<Int>()
            for row in rows[lo..<end].reversed() {
              guard row.lane >= 0, CGFloat(row.lane) * 28 + 42 <= size.height - 58 else { continue }
              if reduceMotion && !occupied.insert(row.lane).inserted { continue }
              let text = context.resolve(Text(verbatim: row.text).font(.headline).foregroundColor(.white))
              let width = text.measure(in: CGSize(width: CGFloat.greatestFiniteMagnitude, height: 30)).width
              let x = reduceMotion ? 8 : size.width - (size.width + width) * CGFloat((now - row.time) / 6)
              context.draw(text, at: CGPoint(x: x, y: 12 + CGFloat(row.lane) * 28), anchor: .topLeading)
            }
          }
        }.allowsHitTesting(false)
      } else { Color.clear.allowsHitTesting(false) }
    }
    .onReceive(player.publisher(for: \.timeControlStatus).receive(on: RunLoop.main)) { status in
      playing = status == .playing
    }
    .task(id: retry) {
      failed = false
      do {
        let messages = try await session.timedMessages(library, key: key)
        try Task.checkCancellation()
        rows = messages
      } catch { if !Task.isCancelled { failed = true } }
    }
  }
}
