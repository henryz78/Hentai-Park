import SwiftUI
import ParkCore

@MainActor struct ArticleBody: View {
  let session: ProgressSession
  let library: SourceLibrary
  let site: String
  let title: String
  let locale: String
  @ObservedObject var translationPage: TranslationPage
  let blocks: [SiteArticleBlock]
  let tr: (String) -> String
  let select: (Int) -> Void

  private var playBadge: some View {
    Image(systemName: "play.fill")
      .font(.title2.weight(.semibold))
      .foregroundStyle(.primary)
      .frame(width: 56, height: 56)
      .parkFloatingGlass(in: Circle(), fallback: .ultraThinMaterial)
      .allowsHitTesting(false)
      .accessibilityHidden(true)
  }

  var body: some View {
    ForEach(blocks.indices, id: \.self) { index in
      switch blocks[index] {
      case .text(let text): RemoteText(original: text, dictionary: nil, session: session, library: library, locale: locale, page: translationPage)
      case .image(let address):
        ArticlePicture(session: session, library: library, site: site, address: address,
          title: title, maximum: 1200, tr: tr, open: { select(index) })
      case .video(_, let preview):
        if let preview, !preview.isEmpty {
          ArticlePicture(session: session, library: library, site: site, address: preview,
            title: title, maximum: 1200, tr: tr, open: { select(index) })
          .accessibilityLabel(Text(tr("播放")))
          .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
          .overlay { playBadge }
        } else {
          Button { select(index) } label: {
            ZStack {
              RoundedRectangle(cornerRadius: 12, style: .continuous)
                .fill(Color.black.opacity(0.25))
                .aspectRatio(16.0 / 9.0, contentMode: .fit)
              playBadge
            }
          }
          .buttonStyle(.plain)
          .accessibilityLabel(Text(tr("播放")))
        }
      }
    }
  }
}

@MainActor struct ParkGalleryNavigation: View {
  let index: Int
  let count: Int
  let tr: (String) -> String
  let move: (Int) -> Void

  var body: some View {
    if count > 1 {
      HStack(spacing: 8) {
        Button { move(-1) } label: { Image(systemName: "chevron.backward") }
          .buttonStyle(ParkCircleGlassButtonStyle(size: 34))
          .accessibilityLabel(tr("上一页")).disabled(index <= 0)
        Text(verbatim: "\u{2066}\(index + 1) / \(count)\u{2069}")
          .font(.subheadline.weight(.medium).monospacedDigit())
          .lineLimit(1).minimumScaleFactor(0.75)
        Button { move(1) } label: { Image(systemName: "chevron.forward") }
          .buttonStyle(ParkCircleGlassButtonStyle(size: 34))
          .accessibilityLabel(tr("下一页")).disabled(index >= count - 1)
      }
    }
  }
}

@MainActor struct ArticleGallery: View {
  let session: ProgressSession
  let library: SourceLibrary
  let site: String
  let work: SiteWork
  let blocks: [SiteArticleBlock]
  let selection: Int
  let tr: (String) -> String
  let select: (Int?) -> Void
  private var media: [Int] { blocks.indices.filter { blocks[$0].isMedia } }

  var body: some View {
    VStack {
      HStack(spacing: 10) {
        Button { select(nil) } label: {
          Image(systemName: "chevron.backward")
        }
        .buttonStyle(ParkCircleGlassButtonStyle())
        .accessibilityLabel(Text(tr("返回")))
        Spacer(minLength: 0)
        if let position = media.firstIndex(of: selection) {
          ParkGalleryNavigation(index: position, count: media.count, tr: tr) { delta in
            let next = position + delta
            if media.indices.contains(next) { select(media[next]) }
          }
        }
      }
      .parkGlassGroup(spacing: 10)
      .padding(.horizontal, 16)
      .padding(.vertical, 8)
      #if os(iOS)
        TabView(selection: Binding(get: { selection }, set: { select($0) })) {
          ForEach(media, id: \.self) { index in
            Group {
              if selection == index { content(index) } else { Color.clear }
            }.tag(index)
          }
        }.tabViewStyle(.page(indexDisplayMode: .never))
      #else
        content(selection)
      #endif
    }
  }

  @ViewBuilder private func content(_ index: Int) -> some View {
    switch blocks[index] {
    case .image(let address):
      ArticlePicture(session: session, library: library, site: site, address: address,
        title: work.title, maximum: 4096, tr: tr, fullscreen: true).id(index)
    case .video(let id, _):
      MovieReader(key: ChapterKey(source: site, workId: work.id, chapterId: id),
        title: work.title, incognito: true, showBack: false, tr: tr, back: { select(nil) },
        library: library).id(index)
    case .text: EmptyView()
    }
  }
}

@MainActor struct ArticlePicture: View {
  let session: ProgressSession
  let library: SourceLibrary
  let site: String
  let address: String
  let title: String
  let maximum: Int
  let tr: (String) -> String
  var open: (() -> Void)? = nil
  var openFailedImage: (() -> Void)? = nil
  var fullscreen = false
  @State private var pixels: CGImage?
  @State private var failed = false
  @State private var retry = 0

  var body: some View {
    Group {
      if let pixels {
        let image = Image(pixels, scale: 1, label: Text(title)).resizable().scaledToFit()
        if fullscreen {
          ParkImageViewer(image: pixels, title: title, tr: tr)
        } else if let open {
          Button(action: open) { image }.buttonStyle(.plain)
        } else { image }
      } else if failed {
        Button(tr("重试")) { retry += 1 }
        if let openFailedImage { Button(tr("查看图片"), action: openFailedImage) }
      } else { ProgressView() }
    }.task(id: retry) {
      do {
        failed = false
        let resource = try await session.siteImage(library, site: site, address: address)
        let image = try await decodedPage(resource, maxSize: maximum)
        try Task.checkCancellation()
        pixels = image
      } catch { if !Task.isCancelled { failed = true } }
    }
  }
}

enum PictureZoom {
  static func bounded(_ value: CGFloat) -> CGFloat {
    value.isFinite ? min(6, max(1, value)) : 1
  }
  static func fit(width: Int, height: Int, viewport: CGSize) -> CGFloat {
    guard width > 0, height > 0, viewport.width.isFinite, viewport.height.isFinite,
          viewport.width > 0, viewport.height > 0 else { return 0 }
    return min(viewport.width / CGFloat(width), viewport.height / CGFloat(height))
  }
}

// Use the same fit, zoom limits and accessibility controls for full-size pictures.
// At fit size the parent pager owns horizontal swipes.
struct ParkImageViewer: View {
  let image: CGImage
  let title: String
  let tr: (String) -> String
  @State private var zoom: CGFloat = 1
  @GestureState private var pinch: CGFloat = 1

  private func bounded(_ scale: CGFloat) -> CGFloat { PictureZoom.bounded(scale) }

  var body: some View {
    VStack(spacing: 4) {
      GeometryReader { geometry in
        let size = geometry.size
        let fit = PictureZoom.fit(width: image.width, height: image.height, viewport: size)
        let scale = bounded(zoom * pinch)
        let photo = Image(image, scale: 1, label: Text(title)).resizable()
          .frame(width: CGFloat(image.width) * fit * scale, height: CGFloat(image.height) * fit * scale)
          .frame(minWidth: size.width, minHeight: size.height)
          .accessibilityValue(Text("\(Int((scale * 100).rounded()))%"))
          .accessibilityAdjustableAction { direction in
            switch direction {
            case .increment: zoom = bounded(zoom + 1)
            case .decrement: zoom = bounded(zoom - 1)
            @unknown default: break
            }
          }
        ScrollView(zoom > 1 ? [.horizontal, .vertical] : [], showsIndicators: false) {
          photo
        }
        .frame(width: size.width, height: size.height)
        .contentShape(Rectangle())
        .simultaneousGesture(MagnificationGesture()
          .updating($pinch) { value, state, _ in state = value }
          .onEnded { zoom = bounded(zoom * $0) })
        .onTapGesture(count: 2) { zoom = zoom > 1 ? 1 : 2 }
      }
      HStack(spacing: 4) {
        Button { zoom = bounded(zoom - 1) } label: {
          Image(systemName: "minus.magnifyingglass").frame(minWidth: 44, minHeight: 44).contentShape(Rectangle())
        }.disabled(zoom <= 1).accessibilityLabel(tr("缩小"))
        Button { zoom = 1 } label: {
          Text("\(Int((zoom * 100).rounded()))%").monospacedDigit()
            .frame(minWidth: 44, minHeight: 44).contentShape(Rectangle())
        }.accessibilityLabel(tr("重置")).accessibilityValue(Text("\(Int((zoom * 100).rounded()))%"))
        Button { zoom = bounded(zoom + 1) } label: {
          Image(systemName: "plus.magnifyingglass").frame(minWidth: 44, minHeight: 44).contentShape(Rectangle())
        }.disabled(zoom >= 6).accessibilityLabel(tr("放大"))
      }
      .buttonStyle(.plain)
      .padding(.horizontal, 6)
      .parkFloatingGlass(in: Capsule())
      .padding(.bottom, 4)
    }
  }
}
