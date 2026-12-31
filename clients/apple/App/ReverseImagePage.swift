import Foundation
import SwiftUI
import ParkCore
import ImageIO
import UniformTypeIdentifiers
#if os(iOS)
import PhotosUI
import UIKit
#else
import AppKit
#endif

// Drag coordinates lie inside the fitted image, not the enclosing screen.
struct ReverseCropGeometry {
  var left = 0
  var top = 0
  var right: Int
  var bottom: Int

  // The preview, stepper values and exported rectangle share integer pixel edges.
  var pixels: CGRect? {
    guard right - left >= 2, bottom - top >= 2 else { return nil }
    return CGRect(x: left, y: top, width: right - left, height: bottom - top)
  }

  static func selection(_ a: CGPoint, _ b: CGPoint, display: CGSize, width: Int, height: Int) -> Self? {
    guard display.width > 0, display.height > 0, width > 0, height > 0 else { return nil }
    func bounds(_ start: CGFloat, _ end: CGFloat, _ length: CGFloat, _ count: Int) -> (Int, Int) {
      func pixel(_ point: CGFloat) -> CGFloat {
        let offset = min(1, max(0, point / length)) * CGFloat(count)
        // Suppress floating-point noise at exact boundaries. Round other drags outward.
        return abs(offset - offset.rounded()) < 1e-8 ? offset.rounded() : offset
      }
      return (Int(floor(pixel(min(start, end)))), Int(ceil(pixel(max(start, end)))))
    }
    let (left, right) = bounds(a.x, b.x, display.width, width)
    let (top, bottom) = bounds(a.y, b.y, display.height, height)
    return Self(left: left, top: top, right: right, bottom: bottom)
  }
}

struct ReverseCropEditor {
  enum Edge: CaseIterable {
    case left, right, top, bottom

    var coordinate: WritableKeyPath<ReverseCropGeometry, Int> {
      switch self {
      case .left: return \.left
      case .right: return \.right
      case .top: return \.top
      case .bottom: return \.bottom
      }
    }
  }

  let width: Int
  let height: Int
  private(set) var crop: ReverseCropGeometry
  private var drafts: [Edge: String] = [:]

  init(width: Int, height: Int) {
    self.width = width
    self.height = height
    crop = ReverseCropGeometry(right: width, bottom: height)
  }

  func limits(_ edge: Edge) -> ClosedRange<Int> {
    switch edge {
    case .left: return 0...crop.right
    case .right: return crop.left...width
    case .top: return 0...crop.bottom
    case .bottom: return crop.top...height
    }
  }

  func text(_ edge: Edge) -> String {
    drafts[edge] ?? String(crop[keyPath: edge.coordinate])
  }

  private func number(_ edge: Edge) -> Int? {
    let input = text(edge).trimmingCharacters(in: .whitespacesAndNewlines)
    guard !input.isEmpty, input.count <= 8 else { return nil }
    var value = 0
    for character in input {
      guard character.unicodeScalars.count == 1,
            character.unicodeScalars.first?.properties.numericType == .decimal,
            let digit = character.wholeNumberValue else { return nil }
      value = value * 10 + digit
    }
    return value
  }

  func invalid(_ edge: Edge) -> Bool {
    number(edge) != crop[keyPath: edge.coordinate]
  }

  var correction: Edge? {
    if let error = Edge.allCases.first(where: invalid) { return error }
    if crop.right - crop.left < 2 { return crop.left + 2 <= width ? .right : .left }
    if crop.bottom - crop.top < 2 { return crop.top + 2 <= height ? .bottom : .top }
    return nil
  }

  var pixels: CGRect? { correction == nil ? crop.pixels : nil }

  private mutating func update(_ edge: Edge) {
    // An edit to one edge can bring a draft on the opposite edge back into range.
    let opposite: Edge
    switch edge {
    case .left: opposite = .right
    case .right: opposite = .left
    case .top: opposite = .bottom
    case .bottom: opposite = .top
    }
    for side in [edge, opposite] {
      if let value = number(side), limits(side).contains(value) { crop[keyPath: side.coordinate] = value }
    }
  }

  mutating func type(_ text: String, at edge: Edge) {
    drafts[edge] = text
    update(edge)
  }

  mutating func adjust(_ edge: Edge, to value: Int) {
    guard limits(edge).contains(value) else { return }
    drafts[edge] = nil
    crop[keyPath: edge.coordinate] = value
    update(edge)
  }

  mutating func select(_ region: ReverseCropGeometry) {
    guard (0...width).contains(region.left), (region.left...width).contains(region.right),
          (0...height).contains(region.top), (region.top...height).contains(region.bottom) else { return }
    drafts.removeAll()
    crop = region
  }
}

struct ReverseUploadConfirmation {
  let imageID: UUID
  let services: [String]

  func approved(for current: UUID, selection: Set<String>, enabled: [String]) -> [String] {
    guard imageID == current else { return [] }
    return ReverseSearchScope.confirmed(services, selection: selection, enabled: enabled)
  }
}

enum ReverseSearchScope {
  static func confirmed(_ ids:[String], selection:Set<String>, enabled:[String])->[String] {
    let request=Set(ids)
    guard !request.isEmpty, request.count==ids.count, request.isSubset(of:selection), request.isSubset(of:Set(enabled)) else {return []}
    var seen=Set<String>()
    return enabled.filter { request.contains($0) && seen.insert($0).inserted }
  }
}

private enum PictureFailure: Error { case invalid }
private struct SearchInputPicture {
  let id = UUID()
  let image: CGImage
  let png: Data
  static func decode(_ source: CGImageSource?) throws -> Self {
    guard let source, let p = CGImageSourceCopyPropertiesAtIndex(source,0,nil) as? [CFString:Any],
      let w = p[kCGImagePropertyPixelWidth] as? NSNumber, let h = p[kCGImagePropertyPixelHeight] as? NSNumber,
      w.doubleValue > 0, h.doubleValue > 0, w.doubleValue*h.doubleValue <= 100_000_000 else { throw PictureFailure.invalid }
    for side in [2048,1536,1024,768,512] {
      let opts:[CFString:Any] = [kCGImageSourceCreateThumbnailFromImageAlways:true,kCGImageSourceCreateThumbnailWithTransform:true,kCGImageSourceThumbnailMaxPixelSize:side,kCGImageSourceShouldCacheImmediately:true]
      guard let image=CGImageSourceCreateThumbnailAtIndex(source,0,opts as CFDictionary) else {throw PictureFailure.invalid}
      if let value=try? encode(image) { return value }
    }
    throw PictureFailure.invalid
  }
  static func from(_ data:Data) throws -> Self {
    guard !data.isEmpty, data.count <= 24*1024*1024 else {throw PictureFailure.invalid}
    return try decode(CGImageSourceCreateWithData(data as CFData,nil))
  }
  static func from(_ url:URL) throws -> Self {
    guard url.isFileURL else {throw PictureFailure.invalid}
    let scoped=url.startAccessingSecurityScopedResource()
    defer {if scoped {url.stopAccessingSecurityScopedResource()}}
    var error: NSError?, result: Result<Self,Error>?
    NSFileCoordinator().coordinate(readingItemAt:url,options:[],error:&error) { f in
      result=Result {
        let v=try f.resourceValues(forKeys:[.fileSizeKey,.isRegularFileKey])
        guard v.isRegularFile==true, let size=v.fileSize, size>0, size<=24*1024*1024 else {throw PictureFailure.invalid}
        return try decode(CGImageSourceCreateWithURL(f as CFURL,nil))
      }
    }
    if let error {throw error}
    guard let result else {throw PictureFailure.invalid};return try result.get()
  }
  static func encode(_ image:CGImage) throws -> Self {
    let bytes=NSMutableData()
    guard let dest=CGImageDestinationCreateWithData(bytes as CFMutableData,UTType.png.identifier as CFString,1,nil) else {throw PictureFailure.invalid}
    // The upload contains re-encoded pixels only, not the original file metadata.
    CGImageDestinationAddImage(dest,image,nil)
    guard CGImageDestinationFinalize(dest), bytes.length<=1_800_000 else {throw PictureFailure.invalid}
    return Self(image:image,png:bytes as Data)
  }
}
#if os(iOS)
private struct ReversePhotoPicker: UIViewControllerRepresentable {
  let finish:(Result<SearchInputPicture,Error>?) -> Void
  func makeCoordinator()->Coordinator { Coordinator(finish) }
  func makeUIViewController(context:Context)->PHPickerViewController {
    var config=PHPickerConfiguration();config.selectionLimit=1;config.filter = .images
    let picker=PHPickerViewController(configuration:config);picker.delegate=context.coordinator;return picker
  }
  func updateUIViewController(_ ui:PHPickerViewController,context:Context) {}
  final class Coordinator:NSObject,PHPickerViewControllerDelegate {
    let finish:(Result<SearchInputPicture,Error>?) -> Void
    init(_ finish:@escaping(Result<SearchInputPicture,Error>?) -> Void){self.finish=finish}
    func picker(_ picker:PHPickerViewController,didFinishPicking results:[PHPickerResult]) {
      guard let provider=results.first?.itemProvider else {finish(nil);return}
      provider.loadFileRepresentation(forTypeIdentifier:UTType.image.identifier) { url,_ in
        let result=Result { guard let url else {throw PictureFailure.invalid};return try SearchInputPicture.from(url) }
        DispatchQueue.main.async {self.finish(result)}
      }
    }
  }
}
#endif
private struct ReverseCropView:View {
  let input: SearchInputPicture
  let tr:(String)->String
  let cancel:()->Void
  let apply: (SearchInputPicture) -> Void
  private typealias Edge = ReverseCropEditor.Edge
  @FocusState private var focused: Edge?
  @State private var editor: ReverseCropEditor
  private var crop: ReverseCropGeometry { editor.crop }
  @State private var failed = false

  init(input: SearchInputPicture, tr: @escaping (String) -> String, cancel: @escaping () -> Void,
       apply: @escaping (SearchInputPicture) -> Void) {
    self.input = input
    self.tr = tr
    self.cancel = cancel
    self.apply = apply
    _editor = State(initialValue: ReverseCropEditor(width: input.image.width, height: input.image.height))
  }

  private func edge(_ key: String, _ side: Edge) -> some View {
    let label = tr(key)
    let limits = editor.limits(side)
    let hint = tr("请输入 {min} 到 {max} 之间的整数像素值。")
      .replacingOccurrences(of: "{min}", with: String(limits.lowerBound))
      .replacingOccurrences(of: "{max}", with: String(limits.upperBound))
    let offset = String(crop[keyPath: side.coordinate]) + " px"
    let draft = Binding<String>(
      get: { editor.text(side) },
      set: { editor.type($0, at: side); failed = false }
    )
    let value = Binding<Int>(
      get: { crop[keyPath: side.coordinate] },
      set: { editor.adjust(side, to: $0); failed = false }
    )
    let position = Binding<Double>(
      get: { Double(value.wrappedValue) },
      set: { value.wrappedValue = Int($0.rounded()) }
    )
    return VStack(alignment: .leading, spacing: 4) {
      Text(label).font(.subheadline.weight(.medium)).fixedSize(horizontal: false, vertical: true)
      HStack {
        TextField(label, text: draft)
          .textFieldStyle(.roundedBorder).monospacedDigit()
          .multilineTextAlignment(.trailing)
          .focused($focused, equals: side)
          .onSubmit { focused = nil }
          .accessibilityLabel(Text(label)).accessibilityHint(Text(hint))
          #if os(iOS)
          .keyboardType(.numberPad)
          #endif
        Text(verbatim: "px").foregroundStyle(.secondary).accessibilityHidden(true)
        Stepper(label, value: value, in: limits).labelsHidden()
          .accessibilityLabel(Text(label)).accessibilityValue(Text(offset))
      }
      if editor.invalid(side) {
        Label(hint, systemImage: "exclamationmark.circle").font(.callout)
          .fixedSize(horizontal: false, vertical: true)
      }
      if limits.lowerBound < limits.upperBound {
        Slider(value: position, in: Double(limits.lowerBound)...Double(limits.upperBound), step: 1) { Text(label) }
          .labelsHidden().environment(\.layoutDirection, .leftToRight)
          .accessibilityLabel(Text(label)).accessibilityValue(Text(offset))
      }
    }
  }

  private var preview: some View {
    GeometryReader { space in
      let size = space.size
      let sx = size.width / CGFloat(input.image.width)
      let sy = size.height / CGFloat(input.image.height)
      let selection = CGRect(x: CGFloat(crop.left) * sx, y: CGFloat(crop.top) * sy,
        width: CGFloat(crop.right - crop.left) * sx, height: CGFloat(crop.bottom - crop.top) * sy)
      ZStack(alignment: .topLeading) {
        Image(decorative: input.image, scale: 1).resizable()
        Path {
          $0.addRect(CGRect(origin: .zero, size: size))
          $0.addRect(selection)
        }.fill(Color.black.opacity(0.56), style: FillStyle(eoFill: true))
        Path { $0.addRect(selection) }.stroke(.white, lineWidth: 2).shadow(radius: 1)
      }
      .contentShape(Rectangle())
      .gesture(DragGesture(minimumDistance: 4).onChanged { drag in
        if let next = ReverseCropGeometry.selection(drag.startLocation, drag.location, display: size,
            width: input.image.width, height: input.image.height) {
          focused = nil
          editor.select(next)
          failed = false
        }
      })
    }
    .aspectRatio(CGFloat(input.image.width) / CGFloat(input.image.height), contentMode: .fit)
    .frame(maxHeight: 320)
    .environment(\.layoutDirection, .leftToRight)
  }

  var body: some View {
    ScrollView {
      VStack(spacing: 14) {
        Text(tr("拖动选区或调整四条边界，只保留要搜索的部分。"))
        preview
        if let pixels = editor.pixels {
          Text(tr("选区 {width} × {height} 像素")
            .replacingOccurrences(of: "{width}", with: String(Int(pixels.width)))
            .replacingOccurrences(of: "{height}", with: String(Int(pixels.height))))
            .font(.headline).monospacedDigit()
        } else if !Edge.allCases.contains(where: editor.invalid) {
          Text(tr("选区的宽度和高度都至少需要 2 像素。")).font(.callout)
        }
        edge("裁剪左边界", .left)
        edge("裁剪右边界", .right)
        edge("裁剪上边界", .top)
        edge("裁剪下边界", .bottom)
        if failed {
          Label(tr("无法生成裁剪图片。请缩小选区后重试。"), systemImage: "exclamationmark.circle")
            .font(.callout).fixedSize(horizontal: false, vertical: true)
        }
        if let side = editor.correction, editor.width >= 2, editor.height >= 2 {
          Button(tr("检查裁剪范围")) { focused = side }.buttonStyle(ParkGlassPillButtonStyle())
        }
        ParkAdaptiveToolbar { _ in
          Button(tr("取消"), action: cancel).keyboardShortcut(.cancelAction).parkSecondaryAction()
          Button(tr("重置")) {
            focused = nil
            editor = ReverseCropEditor(width: input.image.width, height: input.image.height)
            failed = false
          }.parkSecondaryAction()
          Button(tr("应用裁剪")) {
            focused = nil
            guard let pixels = editor.pixels, let piece = input.image.cropping(to: pixels),
                  let picture = try? SearchInputPicture.encode(piece) else {
              failed = true
              return
            }
            apply(picture)
          }.parkProminentAction().disabled(editor.pixels == nil)
        }
      }.padding()
    }
    #if os(macOS)
    .frame(minWidth: 320, idealWidth: 460, minHeight: 320, idealHeight: 620)
    #else
    .toolbar {
      ToolbarItemGroup(placement: .keyboard) {
        Spacer()
        Button(tr("完成")) { focused = nil }
      }
    }
    #endif
  }
}

@MainActor struct ReverseImagePage:View {
  let session:ProgressSession
  let library:SourceLibrary
  let locale:String
  let incognito:Bool
  let tr:(String)->String
  let back:()->Void
  @Environment(\.openURL) private var openURL
  @StateObject private var translationPage = TranslationPage()
  @State private var engines:[InstalledSite]=[]
  @State private var selected=Set<String>()
  @State private var input:SearchInputPicture?
  @State private var batches=[String:AppleReverseBatch]()
  @State private var rows=[String:[AppleReverseResult]]()
  @State private var failures=[String:String]()
  @State private var active:String?
  @State private var query:Task<Void,Never>?
  @State private var generation=UUID()
  @State private var note:String?
  @State private var choosing=false
  @State private var cropping=false
  @State private var showHistory=false
  @State private var upload: ReverseUploadConfirmation?
  @State private var pendingDrop: UUID?
  @State private var history:[AppleReverseHistoryEntry]=[]
  @State private var erase:[String]=[]
  @State private var historyProblem=false
  @State private var initializationFailed=false
  @State private var keyword:String?
  @State private var detail:DisplayedMatch?
  @State private var picture:DisplayedPicture?
  @State private var attempt=0
  @State private var dropTargeted=false
  struct DisplayedMatch:Identifiable { let id=UUID();let row:AppleReverseResult }
  struct DisplayedPicture:Identifiable {let id=UUID();let url:String;let title:String}
  private var querying:Bool {query != nil}

  private func selectionHeader(_ title: String, sites: [InstalledSite]) -> some View {
    let keys = Set(sites.map(\.key))
    let complete = keys.isSubset(of: selected)
    return HStack {
      Text(tr(title)).font(.subheadline.weight(.semibold))
      Spacer()
      Button(tr(complete ? "取消全选" : "全选")) {
        clearResults()
        if complete { selected.subtract(keys) } else { selected.formUnion(keys) }
      }.buttonStyle(.borderless).disabled(querying)
    }
  }

  private func serviceChoice(_ site: InstalledSite) -> some View {
    let active = selected.contains(site.key)
    return Button {
      clearResults()
      if active { selected.remove(site.key) } else { selected.insert(site.key) }
    } label: {
      HStack(spacing: 4) {
        Image(systemName: "checkmark").opacity(active ? 1 : 0)
        Text(site.name ?? site.key)
      }
      .font(.subheadline.weight(.medium)).padding(.horizontal, 12).frame(minHeight: 36)
      .background(active ? Color.accentColor.opacity(0.18) : Color.secondary.opacity(0.12),
                  in: RoundedRectangle(cornerRadius: 10))
    }
    .buttonStyle(.plain).disabled(querying).accessibilityAddTraits(active ? .isSelected : [])
    .contextMenu {
      if let summary = site.serviceDescription, !summary.isEmpty { Text(summary) }
      if site.vpnHint { Text(tr("在中国大陆访问可能需要 VPN 或代理")) }
    }
  }

  private var imagePicker: some View {
    VStack(alignment: .leading, spacing: 8) {
      Text(tr("寻找图片出处")).font(.title2.bold())
      Text(tr("从截图或插画查找出处，再用作品名或番号搜索资源")).font(.subheadline).foregroundStyle(.secondary)
      Button { pendingDrop = nil; choosing = true } label: {
        Group {
          if let input {
            Image(decorative: input.image, scale: 1).resizable().scaledToFit().frame(height: 220)
          } else {
            VStack(spacing: 6) {
              Image(systemName: "photo").font(.system(size: 36)).foregroundStyle(Color.accentColor)
              Text(tr("选择图片")).font(.headline)
              Text(tr("支持截图、插画和照片")).font(.caption).foregroundStyle(.secondary)
            }.padding(.vertical, 26)
          }
        }
        .frame(maxWidth: .infinity)
        .background(dropTargeted ? Color.accentColor.opacity(0.12) : Color.secondary.opacity(0.06))
        .clipShape(RoundedRectangle(cornerRadius: 16))
        .overlay(RoundedRectangle(cornerRadius: 16).stroke(dropTargeted ? Color.accentColor : Color.secondary.opacity(0.25), lineWidth: dropTargeted ? 2 : 1))
        .contentShape(Rectangle())
      }
      .buttonStyle(.plain).accessibilityIdentifier("reverse-pick").accessibilityLabel(tr("选择图片"))
      .onDrop(of: [UTType.fileURL, UTType.image], isTargeted: $dropTargeted) { providers in
        guard !querying, upload == nil, !choosing, !cropping, let provider = providers.first else { return false }
        let drop = UUID()
        if provider.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier) {
          pendingDrop = drop
          provider.loadItem(forTypeIdentifier: UTType.fileURL.identifier, options: nil) { item, _ in
            let url: URL? = (item as? URL) ?? (item as? Data).flatMap { URL(dataRepresentation: $0, relativeTo: nil) }
            Task { @MainActor in
              guard pendingDrop == drop else { return }
              pendingDrop = nil
              do {
                guard let url else { throw PictureFailure.invalid }
                replace(try SearchInputPicture.from(url))
              } catch { note = "图片无法处理" }
            }
          }
          return true
        }
        if provider.hasItemConformingToTypeIdentifier(UTType.image.identifier) {
          pendingDrop = drop
          provider.loadDataRepresentation(forTypeIdentifier: UTType.image.identifier) { data, _ in
            Task { @MainActor in
              guard pendingDrop == drop else { return }
              pendingDrop = nil
              do {
                guard let data else { throw PictureFailure.invalid }
                replace(try SearchInputPicture.from(data))
              } catch { note = "图片无法处理" }
            }
          }
          return true
        }
        return false
      }
      ParkAdaptiveToolbar { _ in
        Button { paste() } label: { Label(tr("粘贴图片"), systemImage: "doc.on.clipboard") }.accessibilityIdentifier("reverse-paste")
        if input != nil {
          if let image = input?.image, image.width >= 2, image.height >= 2 {
            Button { pendingDrop = nil; cropping = true } label: { Label(tr("裁剪图片"), systemImage: "crop") }
          } else {
            Text(tr("选区的宽度和高度都至少需要 2 像素。")).font(.callout)
          }
          Button { replace(nil) } label: { Label(tr("移除图片"), systemImage: "trash") }
        }
      }
      .labelStyle(.titleAndIcon)
      .buttonStyle(ParkGlassPillButtonStyle())
      .frame(maxWidth: .infinity, alignment: .leading)
    }.disabled(querying)
  }

  var body:some View {
    Group {
      if let keyword {
        AggregateSearchPage(session:session,locale:locale,incognito:incognito,tr:tr,back:{self.keyword=nil},initialKeyword:keyword)
      } else {
        VStack(alignment:.leading, spacing: 0) {
          ParkSubpageHeader(title: tr("图片反搜"), backLabel: tr("返回"), back: back) {
            Button(tr("反搜历史")) { showHistory = true }.parkSecondaryAction()
          }
          List {
            imagePicker
            if initializationFailed { Button(tr("重试")) { attempt += 1 } }
            else if engines.isEmpty { Text(tr("没有启用的反搜服务")) }
            else {
              VStack(alignment: .leading, spacing: 12) {
                selectionHeader("选择服务（可多选）", sites: engines)
                ForEach(["general", "gallery", "anime", "jav"], id: \.self) { key in
                  let titles = ["general": "通用", "gallery": "本子", "anime": "里番", "jav": "JAV"]
                  let members = engines.filter { ($0.reverseCategory ?? "general") == key }
                  if !members.isEmpty {
                    selectionHeader(titles[key] ?? key, sites: members)
                    ParkFlowLayout { ForEach(members) { site in serviceChoice(site) } }
                  }
                }
                Text(tr("点击搜索后，图片会上传至所选服务；请勿上传私人或敏感图片")).font(.caption).foregroundStyle(.secondary)
                if querying {
                  HStack { ProgressView(); Button(tr("取消")) { clearInFlight(); note = "已取消" }.parkSecondaryAction() }
                } else {
                  Button { requestUpload(engines.map(\.key).filter(selected.contains)) } label: {
                    Text(tr("开始反搜")).frame(maxWidth: .infinity)
                  }.parkProminentAction().disabled(input == nil || selected.isEmpty).accessibilityIdentifier("reverse-start")
                }
              }
            }
            if let note {Text(tr(note))}
            if !rows.isEmpty || !failures.isEmpty {resultList}
          }
        }
      }
    }
    .task(id:attempt){
      do {let es=try await session.reverseEngines(library);try Task.checkCancellation();engines=es;selected.formIntersection(Set(es.map(\.key)));initializationFailed=false}
      catch{if !Task.isCancelled {initializationFailed=true}}
    }
    #if os(iOS)
    .sheet(isPresented:$choosing) { ReversePhotoPicker { result in
      choosing=false;guard let result else{return}
      switch result {case .success(let p): replace(p);case .failure:note="图片无法处理"}
    }}
    #else
    .fileImporter(isPresented:$choosing,allowedContentTypes:[.image]) {r in
      guard case .success(let url)=r else{return}
      do {replace(try SearchInputPicture.from(url))} catch {note="图片无法处理"}
    }
    #endif
    .parkSheet(isPresented: $cropping) {
      if let input {
        ReverseCropView(input: input, tr: tr, cancel: { cropping = false }) { picture in
          replace(picture)
          cropping = false
        }
      }
    }
    .alert(tr("图片反搜上传"), isPresented: Binding(get: { upload != nil }, set: { if !$0 { upload = nil } }),
           presenting: upload) { request in
      Button(tr("取消"),role:.cancel){}
      Button(tr("开始反搜")) { submit(request) }.accessibilityIdentifier("reverse-confirm")
    } message:{request in Text(tr("点击搜索后，图片会上传至所选服务；请勿上传私人或敏感图片")+"\n"+request.services.compactMap{key in engines.first(where:{$0.key==key}).map{$0.name ?? key}}.joined(separator:"、"))}
    .parkSheet(isPresented:$showHistory){historyView}
    .parkSheet(item:$detail){item in matchView(item.row)}
    .onChange(of:incognito){_ in clearInFlight()}
    .onDisappear{clearInFlight()}
  }
  private func clearInFlight() {
    pendingDrop = nil
    upload = nil
    generation = UUID()
    query?.cancel()
    query = nil
  }
  private func clearResults(){clearInFlight();batches=[:];rows=[:];failures=[:];active=nil;note=nil}
  private func replace(_ new:SearchInputPicture?){clearResults();input=new}
  private func paste(){
    pendingDrop = nil
    #if os(iOS)
    let board=UIPasteboard.general
    let bytes=[UTType.png.identifier,UTType.jpeg.identifier,UTType.gif.identifier,UTType.tiff.identifier].lazy.compactMap{board.data(forPasteboardType:$0)}.first
    #else
    let board=NSPasteboard.general
    let bytes=board.data(forType:.png) ?? board.data(forType:.tiff)
    #endif
    do{guard let bytes else{throw PictureFailure.invalid};replace(try SearchInputPicture.from(bytes))}catch{note="图片无法处理"}
  }
  private func requestUpload(_ keys: [String]) {
    guard let input, !keys.isEmpty, !querying, !cropping, !choosing else { return }
    pendingDrop = nil
    upload = ReverseUploadConfirmation(imageID: input.id, services: keys)
  }

  private func submit(_ request: ReverseUploadConfirmation) {
    guard let input, !querying, !cropping, !choosing else { return }
    let ids = request.approved(for: input.id, selection: selected, enabled: engines.map(\.key))
    guard !ids.isEmpty else{return}
    let fresh=Set(ids)==selected
    if fresh {clearResults()}
    let id=UUID();generation=id;note=nil
    let save=(!incognito && fresh)
    query=Task {
      defer {if generation==id{query=nil}}
      var any=false
      for key in ids {
        guard !Task.isCancelled,generation==id else{return}
        do {
          let b=try await session.submitReverseImage(library,source:key,png:input.png)
          try Task.checkCancellation();guard generation==id else{return}
          batches[key]=b;rows[key]=b.rows;failures[key]=nil;active=active ?? key;any=true
        } catch {if !Task.isCancelled && generation==id {failures[key]=siteMessage(error)}}
      }
      guard save,any,!Task.isCancelled,generation==id else{return}
      do {try await session.rememberReverseImage(png:input.png,sources:ids)}
      catch {if !Task.isCancelled && generation==id {note="保存失败，请重试"}}
    }
  }
  @ViewBuilder private var resultList:some View {
    Section(header:Text(tr("识别结果"))){
      if !failures.isEmpty {
        ForEach(failures.keys.sorted(),id:\.self) {key in Text((engines.first{$0.key==key}?.name ?? key)+" · "+tr(failures[key] ?? "加载失败"))}
        Button(tr("重试")) { requestUpload(engines.map(\.key).filter { failures[$0] != nil }) }.disabled(querying)
      }
      if !rows.isEmpty {
        Picker(tr("识别结果"),selection:Binding(get:{active ?? ""},set:{active=$0})){
          ForEach(engines.filter{rows[$0.key] != nil}) {e in Text(e.name ?? e.key).tag(e.key)}
        }
        if let key=active,let matches=rows[key]{
          if matches.isEmpty {Text(tr("服务未返回候选结果"))}
          ForEach(Array(matches.enumerated()), id: \.offset) { _, row in
            ParkResultLink(title: row.title, subtitle: row.similarity.map { score in
              tr("相似度 {score}%").replacingOccurrences(of: "{score}", with: String(score))
            }, icon: row.uncertain == true ? "questionmark.circle" : "photo",
               translatedTitle: RemoteText(original: row.title, dictionary: nil, session: session,
                                           library: library, locale: locale, page: translationPage)) {
              detail = .init(row: row)
            }
          }
          if let b=batches[key],b.hasMore {Button(tr("加载更多")){expand(key,b)}.disabled(querying)}
        }
      }
    }
  }
  private func expand(_ key:String,_ batch:AppleReverseBatch){
    guard !querying else{return};let id=UUID();generation=id
    query=Task{
      defer{if generation==id{query=nil}}
      do {
        let next = try await session.expandReverseImage(batch)
        try Task.checkCancellation()
        guard id == generation else { return }
        rows[key] = next.rows
        batches[key] = next.hasMore ? next : nil
      }
      catch{if !Task.isCancelled && id==generation {note=siteMessage(error)}}
    }
  }
  private func matchView(_ row:AppleReverseResult)->some View {
    List {
      ParkBackButton(label: tr("返回")) { detail = nil }.listRowBackground(Color.clear)
      RemoteText(original: row.title, dictionary: nil, session: session, library: library, locale: locale, page: translationPage).font(.headline)
      if let d=row.description {
        RemoteText(original: d, dictionary: nil, session: session, library: library, locale: locale, page: translationPage)
      }
      if row.uncertain==true {Text(tr("服务标记为低可信候选，请核对"))}
      if let rank=row.similarity {Text(tr("相似度 {score}%").replacingOccurrences(of:"{score}",with:String(rank)))}
      if let episode=row.episode {Text(tr("第 {episode} 集").replacingOccurrences(of:"{episode}",with:episode))}
      if let start=row.from {Text(verbatim: row.to.map { String(format:"%.1f s – %.1f s",start,$0) } ?? String(format:"%.1f s",start))}
      ForEach(row.details.keys.sorted(),id:\.self) {key in
        if let value=row.details[key] {VStack(alignment:.leading){Text(key).font(.caption);Text(value).textSelection(.enabled)}}
      }
      if let target=row.url.flatMap(URL.init(string:)),["http","https"].contains(target.scheme?.lowercased() ?? ""),target.host != nil,target.user==nil,target.password==nil {
        Button(tr("打开原站")) {openURL(target){if !$0 {note="无法打开原站"}}}
      }
      if let word=row.keyword,!word.isEmpty {Button(tr("搜索资源")){detail=nil;keyword=word}}
      ForEach(Array(row.images.enumerated()),id:\.offset) { index, image in
        let position = tr("图片 {current}/{total}")
          .replacingOccurrences(of: "{current}", with: String(index + 1))
          .replacingOccurrences(of: "{total}", with: String(row.images.count))
        let title = [image.label ?? "", position].filter { !$0.isEmpty }.joined(separator: " · ")
        Button { picture = .init(url: image.url, title: title) } label: { Text(verbatim: title) }
      }
    }.parkSheet(item:$picture){item in ReversePreview(address:item.url,title:item.title,tr:tr,close:{picture=nil})}
  }
  private var historyView:some View {
    VStack {
      ParkSubpageHeader(title: tr("反搜历史"), backLabel: tr("返回"), back: { showHistory = false }) {
        Button(role: .destructive) { erase = history.map(\.id) } label: {
          Label(tr("清空反搜历史"), systemImage: "trash").labelStyle(.iconOnly)
        }.buttonStyle(ParkCircleGlassButtonStyle()).disabled(history.isEmpty)
      }
      List{
        if historyProblem {Button(tr("重试")) {Task{await readHistory()}}}
        else if history.isEmpty {Text(tr("暂无反搜历史"))}
        ForEach(history,id:\.id){entry in
          HStack{Button(entry.time+" · "+entry.sources.joined(separator:"、")){Task{
            do{let data=try await session.reverseHistoryPicture(entry.id);let p=try SearchInputPicture.from(data);replace(p);selected=Set(entry.sources).intersection(Set(engines.map(\.key)));showHistory=false}
            catch{historyProblem=true}
          }}
          Spacer();Button(tr("删除"),role:.destructive){erase=[entry.id]}}.buttonStyle(.borderless)
        }
      }
    }.task{await readHistory()}
    .alert(tr("删除"),isPresented:Binding(get:{!erase.isEmpty},set:{if !$0 {erase=[]}}),presenting:erase){ids in
      Button(tr("取消"),role:.cancel){}
      Button(tr("删除"),role:.destructive){Task{do{try await session.removeReverseHistory(ids);await readHistory()}catch{historyProblem=true}}}
    }
  }
  private func readHistory() async {
    do{history=try await session.reverseHistoryEntries();historyProblem=false}catch{historyProblem=true}
  }
}

private enum ReversePreviewSource {
  static func external(_ address: String) -> URL? {
    guard let url = URL(string: address), ["https", "http"].contains(url.scheme?.lowercased() ?? ""),
          let host = url.host, !host.isEmpty, url.user == nil, url.password == nil else { return nil }
    return url
  }

  static func imageData(_ address: String) -> Data? {
    guard address.utf8.count <= 524_288, let comma = address.firstIndex(of: ","),
          ["data:image/png;base64", "data:image/jpeg;base64", "data:image/webp;base64", "data:image/gif;base64"]
            .contains(address[..<comma].lowercased()),
          let data = Data(base64Encoded: String(address[address.index(after: comma)...])), !data.isEmpty else { return nil }
    return data
  }
}

// No authenticated site session or direct URLSession request for a third-party result image.
private struct ReversePreview:View {
  let address:String
  let title:String
  let tr:(String)->String
  let close:()->Void
  @Environment(\.openURL) private var openURL
  @State private var image: CGImage?
  @State private var failed=false
  var body:some View {
    VStack {
      HStack {
        ParkBackButton(label: tr("返回"), action: close)
        Text(verbatim: title).font(.headline).lineLimit(2).truncationMode(.middle)
        Spacer(minLength: 0)
      }
      if let image {
        ParkImageViewer(image: image, title: title, tr: tr)
      } else if address.prefix(5).lowercased() == "data:" {
        if failed { Text(tr("图片无法处理")) }
        else { ParkPageLoading() }
      } else if let url = ReversePreviewSource.external(address) {
        Button(tr("在浏览器中打开")) {
          openURL(url) { accepted in failed = !accepted }
        }
        if failed { Text(tr("无法打开原站")) }
      } else {
        Text(tr("图片无法处理"))
      }
    }.padding().task(id: address) {
      image = nil
      failed = false
      guard address.prefix(5).lowercased() == "data:" else { return }
      if let data = ReversePreviewSource.imageData(address),
         let picture = try? SearchInputPicture.from(data) { image = picture.image }
      else { failed = true }
    }
  }
}
