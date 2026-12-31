import ParkCore
import SwiftUI

private func chartCategoryLabel(_ id: String, tr: (String) -> String) -> String {
  tr(["feed":"吃瓜","gallery":"三次元美图","illustration":"二次元美图","doujin":"本子","anime":"里番",
      "jav":"JAV","adult":"成人视频","shortvideo":"短视频","aiDrama":"AI短剧","recording":"录播",
      "live":"直播","asmr":"音声","novel":"小说","tavern":"酒馆","onlineGame":"在线游戏","game":"游戏资源","other":"创作社区"][id] ?? id)
}

@MainActor struct ChartPage: View {
  @Environment(\.windowToasts) private var toasts
  @Environment(\.colorScheme) private var scheme
  let session: ProgressSession
  let locale: String
  let incognito: Bool
  let tr: (String) -> String
  let back: () -> Void
  @State private var charts: [SiteChart]?
  @State private var orderedCategories: [String] = []
  @State private var active: SiteChart?
  @State private var settings: ChartSettings?
  @State private var busy = false
  @State private var error: String?
  @State private var attempt = 0
  @State private var revealBlocked = false
  @State private var confirmReveal = false
  @State private var configuring = false

  private var categories: [String] {
    guard let charts else { return [] }
    var seen = Set<String>()
    let fromOrder = orderedCategories.filter { cat in
      charts.contains { $0.category == cat } && seen.insert(cat).inserted
    }
    let extra = charts.map(\.category).filter { seen.insert($0).inserted }
    return fromOrder + extra
  }

  var body: some View {
    VStack(spacing: 0) {
      if let charts, let active, let settings, let library = InstalledSources.library {
        ChartResults(
          session: session,
          library: library,
          chart: active,
          charts: charts,
          categories: categories,
          locale: locale,
          incognito: incognito,
          tr: tr,
          settings: settings,
          busy: busy,
          revealBlocked: $revealBlocked,
          confirmReveal: $confirmReveal,
          configuring: $configuring,
          back: back,
          selectBoard: select,
          saved: { self.settings = $0 }
        )
        .id(active.id)
      } else {
        ParkSubpageHeader(title: tr("排行榜"), backLabel: tr("返回"), back: back)
        if let error {
          VStack(spacing: ParkGap.m) {
            ParkEmptyStateView(icon: "exclamationmark.triangle", title: tr(error))
            Button(tr("重试")) { attempt += 1 }
              .buttonStyle(ParkGlassPillButtonStyle())
          }
          .frame(maxWidth: .infinity, maxHeight: .infinity)
        } else if let charts, charts.isEmpty {
          ParkEmptyStateView(
            icon: "chart.bar",
            title: tr("暂无可用排行榜"),
            subtitle: tr("在站点管理中启用或安装站点")
          )
          .frame(maxWidth: .infinity, maxHeight: .infinity)
        } else {
          ParkPageLoading()
        }
      }
    }
    .background(ParkPalette.surface(scheme).ignoresSafeArea())
    .task(id: attempt) {
      do {
        guard let library = InstalledSources.library else { throw SiteReadError.malformed }
        let boards = try await session.charts(library, locale: locale)
        let saved = try await session.chartSettings()
        let domains = (try? await session.chartDomainOrder()) ?? []
        try Task.checkCancellation()
        orderedCategories = domains
        charts = boards
        settings = saved
        let firstCat = domains.first { c in boards.contains { $0.category == c } } ?? boards.first?.category
        let initialCat = saved.category.flatMap { c in boards.contains { $0.category == c } ? c : nil } ?? firstCat
        active = initialCat.flatMap { saved.board(in: boards, category: $0) } ?? saved.board(in: boards)
        error = nil
      } catch {
        if !Task.isCancelled { self.error = siteMessage(error) }
      }
    }
  }

  private func select(_ board: SiteChart?) {
    guard let board, !busy else { return }
    busy = true
    Task {
      defer { busy = false }
      do {
        settings = try await session.rememberChart(board)
        active = board
      } catch {
        toasts?.show(tr("保存失败，请重试"))
      }
    }
  }
}

@MainActor private struct ChartDropdownField: View {
  @Environment(\.colorScheme) private var scheme
  let label: String
  let value: String
  let options: [(id: String, label: String)]
  let selectedID: String
  var enabled: Bool = true
  let onSelect: (String) -> Void

  var body: some View {
    Menu {
      ForEach(options, id: \.id) { option in
        Button {
          if option.id != selectedID { onSelect(option.id) }
        } label: {
          if option.id == selectedID {
            Label(option.label, systemImage: "checkmark")
          } else {
            Text(option.label)
          }
        }
      }
    } label: {
      HStack(spacing: ParkGap.s) {
        VStack(alignment: .leading, spacing: 2) {
          Text(label)
            .font(.caption)
            .foregroundColor(ParkPalette.onSurfaceVariant(scheme))
            .lineLimit(1)
          Text(value.isEmpty ? label : value)
            .font(.body)
            .foregroundColor(enabled ? ParkPalette.onSurface(scheme) : ParkPalette.onSurfaceVariant(scheme))
            .lineLimit(1)
        }
        Spacer(minLength: 0)
        Image(systemName: "chevron.down")
          .font(.caption.weight(.semibold))
          .foregroundColor(ParkPalette.onSurfaceVariant(scheme))
      }
      .padding(.horizontal, ParkGap.l)
      .padding(.vertical, 10)
      .frame(maxWidth: .infinity, minHeight: 54, alignment: .leading)
      .background(
        RoundedRectangle(cornerRadius: ParkRadii.medium, style: .continuous)
          .fill(scheme == .dark ? ParkPalette.surfaceHighest(.dark) : ParkPalette.surfaceHigh(.light))
      )
      .contentShape(RoundedRectangle(cornerRadius: ParkRadii.medium, style: .continuous))
    }
    .buttonStyle(.plain)
    .disabled(!enabled)
    .accessibilityLabel(Text(value.isEmpty || value == label ? label : "\(label) · \(value)"))
  }
}

@MainActor private struct ChartResults: View {
  @Environment(\.windowToasts) private var toasts
  @Environment(\.openURL) private var openURL
  @Environment(\.colorScheme) private var scheme
  let session: ProgressSession
  let library: SourceLibrary
  let chart: SiteChart
  let charts: [SiteChart]
  let categories: [String]
  let locale: String
  let incognito: Bool
  let tr: (String) -> String
  let settings: ChartSettings
  let busy: Bool
  @Binding var revealBlocked: Bool
  @Binding var confirmReveal: Bool
  @Binding var configuring: Bool
  let back: () -> Void
  let selectBoard: (SiteChart?) -> Void
  let saved: (ChartSettings) -> Void

  @StateObject private var prompt = SitePrompt()
  @StateObject private var translationPage = TranslationPage()
  @StateObject private var labels = TagLabels()
  @State private var definitions: [PluginOption]?
  @State private var values: [String: PluginOptionValue] = [:]
  @State private var rows = [SiteWork]()
  @State private var hiddenCount = 0
  @State private var candidates = [InstalledSite]()
  @State private var cursor: String?
  @State private var offset = 0
  @State private var page = 1
  @State private var more = true
  @State private var emptyPages = 0
  @State private var loading = true
  @State private var error: String?
  @State private var revision = 0
  @State private var replacing = false
  @State private var expanded = Set<String>()
  @State private var original: URL?
  @State private var originalReady = false
  @State private var originalFailed = false
  @State private var search: String?
  @State private var work: String?
  @State private var info: SiteWork?
  @State private var filters = false

  private func sectionName(_ id: String) -> String { tr(id == "market" ? "市场排行榜" : "站点排行榜") }
  private func kindName(_ id: String) -> String { tr(["work":"作品榜","seller":"卖家榜","actress":"女优榜","genre":"分类榜"][id] ?? id) }
  private func filterChoiceLabel(_ key: String, _ name: String) -> String? {
    guard translationPage.override != false, labels.key == TagPackKey(source: chart.site.key, locale: locale) else { return nil }
    return labels.choice(name, key: key)
  }
  private func choiceLabel(_ option: PluginOption, _ name: String) -> String {
    filterChoiceLabel(option.key, name) ?? chart.localized(name)
  }
  private func boardLabel(_ board: SiteChart) -> String { (board.site.name ?? board.site.key) + " · " + board.label }

  private var sectionOptions: [(id: String, label: String)] {
    let rows = charts.filter { $0.category == chart.category }
    return ["market", "site"].filter { s in rows.contains { $0.section == s } }.map { ($0, sectionName($0)) }
  }

  private var kindOptions: [(id: String, label: String)] {
    let group = charts.filter { $0.category == chart.category && $0.section == chart.section }
    return ["work", "actress", "genre", "seller"].filter { k in group.contains { $0.kind == k } }.map { ($0, kindName($0)) }
  }

  private var boardOptions: [(id: String, label: String)] {
    charts.filter { $0.category == chart.category && $0.section == chart.section && $0.kind == chart.kind }
      .map { ($0.id, boardLabel($0)) }
  }

  private var hasExtraOptions: Bool {
    (definitions ?? []).contains { $0.type != "select" && $0.type != "multi" && ($0.values ?? []).isEmpty }
  }

  var body: some View {
    Group {
      if let original {
        VStack(spacing: 0) {
          ParkSubpageHeader(title: tr("打开原站"), backLabel: tr("返回")) { self.original = nil }
          IsolatedSitePage(policy: .confirmation(original), originalSite: incognito ? nil : chart.site.key,
                           ready: $originalReady, failed: $originalFailed)
          if originalFailed { Text(tr("站点加载失败，请重试")).padding() }
          else if !originalReady { ProgressView().padding() }
        }
      } else if let search {
        AggregateSearchPage(session: session, locale: locale, incognito: incognito, tr: tr, back: { self.search = nil },
                            initialKeyword: search, category: chart.category, preferred: settings.searchSources?[chart.category])
      } else if let work {
        SiteDetails(session: session, library: library, site: chart.site, workId: work, preview: nil,
                    locale: locale, incognito: incognito, tr: tr) { self.work = nil }
      } else if let info {
        ChartInformation(session: session, library: library, chart: chart, row: info, sites: candidates,
                         preferred: settings.detailSources?[chart.category], locale: locale,
                         incognito: incognito, tr: tr) { self.info = nil }
      } else if configuring {
        ChartSettingsView(
          session: session,
          library: library,
          charts: charts,
          categories: categories,
          originSource: chart.site.key,
          settings: settings,
          tr: tr,
          back: { configuring = false },
          saved: saved
        )
      } else {
        VStack(spacing: 0) {
          ParkSubpageHeader(title: tr("排行榜"), backLabel: tr("返回"), back: back) {
            TranslationControls(page: translationPage, tr: tr)
            Button {
              if revealBlocked {
                setReveal(false)
                toasts?.show(tr("已隐藏屏蔽内容"))
              } else {
                confirmReveal = true
              }
            } label: {
              Image(systemName: revealBlocked ? "eye" : "eye.slash")
                .foregroundColor(revealBlocked ? ParkPalette.defaultAccent(scheme) : ParkPalette.onSurface(scheme))
            }
            .buttonStyle(ParkCircleGlassButtonStyle())
            .accessibilityLabel(Text(tr(revealBlocked ? "隐藏已屏蔽内容" : "显示已屏蔽内容")))
            .accessibilityIdentifier("chart-reveal-this-board")

            Button {
              replacing = true
              revision += 1
            } label: {
              Image(systemName: "arrow.clockwise")
            }
            .buttonStyle(ParkCircleGlassButtonStyle())
            .disabled(loading)
            .accessibilityLabel(Text(tr("刷新")))
            .accessibilityIdentifier("chart-refresh-current")

            Button {
              configuring = true
            } label: {
              Image(systemName: "gearshape")
            }
            .buttonStyle(ParkCircleGlassButtonStyle())
            .accessibilityLabel(Text(tr("排行榜配置")))
          }

          ScrollView {
            LazyVStack(spacing: 0) {
              headerSection
              if hiddenCount > 0 && !revealBlocked {
                Text(tr("（已屏蔽 {value0} 部）").replacingOccurrences(of: "{value0}", with: String(hiddenCount)))
                  .font(.footnote)
                  .foregroundColor(ParkPalette.onSurfaceVariant(scheme))
                  .frame(maxWidth: .infinity)
                  .padding(.horizontal, ParkGap.page)
                  .padding(.vertical, ParkGap.s)
              }
              if loading && rows.isEmpty && error == nil {
                ProgressView()
                  .padding(.vertical, ParkGap.xxl)
              }
              ForEach(rows) { row in
                ChartRankingRow(
                  session: session, library: library, locale: locale, translationPage: translationPage,
                  chart: chart,
                  row: row,
                  expanded: expanded.contains(row.id),
                  tr: tr,
                  onToggleExpand: {
                    if expanded.contains(row.id) { expanded.remove(row.id) }
                    else { expanded.insert(row.id) }
                  },
                  onDetail: (row.rankingKind ?? chart.kind) == "work" ? { openDetail(row) } : nil,
                  onSearch: (chart.kind != "seller" && !chart.opensWork) ? { search = row.rankingKeyword } : nil,
                  onOriginal: row.rankingLink.map { url in
                    {
                      if chart.owns(url) {
                        originalReady = false
                        originalFailed = false
                        original = url
                      } else {
                        openURL(url) { ok in
                          if !ok { toasts?.show(tr("无法打开原站")) }
                        }
                      }
                    }
                  }
                )
              }
              if let error {
                VStack(spacing: ParkGap.m) {
                  Text(tr(error))
                    .font(.subheadline)
                    .foregroundColor(ParkPalette.onSurfaceVariant(scheme))
                    .multilineTextAlignment(.center)
                  Button(tr("重试")) { revision += 1 }
                    .buttonStyle(ParkGlassPillButtonStyle())
                }
                .padding(.vertical, ParkGap.xl)
                .padding(.horizontal, ParkGap.page)
              } else if !loading && rows.isEmpty && !more {
                ParkEmptyStateView(icon: "chart.bar", title: tr("暂无可用排行榜"))
              } else if !rows.isEmpty {
                ParkAutoLoadFooter(
                  hasNext: more,
                  loading: loading,
                  paused: emptyPages >= 3,
                  error: nil,
                  totalLoaded: rows.count,
                  hiddenCount: revealBlocked ? 0 : hiddenCount,
                  tr: tr,
                  loadMore: {
                    guard !loading && more else { return }
                    revision += 1
                  }
                )
              }
              Color.clear.frame(height: ParkGap.xl)
            }
            .frame(maxWidth: 920)
            .frame(maxWidth: .infinity)
          }
          .refreshable {
            replacing = true
            revision += 1
          }
        }
      }
    }
    .loadTagLabels(labels, session: session, source: chart.site.key, locale: locale)
    .task(id: revision) {
      loading = true
      error = nil
      defer {
        if !Task.isCancelled {
          loading = false
        }
      }
      do {
        if definitions == nil {
          candidates = try await session.chartDetailSites(library, chart: chart, charts: charts)
          let defs = try await prompt.perform { try await session.chartOptions(library, chart: chart, confirmation: $0) }
          let resolved = settings.values(for: chart, definitions: defs)
          if settings.selected != chart.id || settings.options?[chart.id] != resolved {
            saved(try await session.rememberChart(chart, values: resolved))
          }
          try Task.checkCancellation()
          definitions = defs
          values = resolved
        }
        let reset = replacing
        let n = reset ? 1 : page
        let start = reset ? 0 : offset
        let token = reset ? nil : cursor
        let result = try await prompt.perform {
          try await session.chartPage(library, chart: chart, page: n, offset: start, cursor: token,
                                      values: values, confirmation: $0, revealBlocked: revealBlocked)
        }
        try Task.checkCancellation()
        let previousCount = reset ? 0 : rows.count
        rows = SourceResultsMerge.page(rows, result.items, replace: reset, id: \.id)
        let blockedDelta = max(0, result.receivedCount - result.items.count)
        hiddenCount = reset ? blockedDelta : (hiddenCount + blockedDelta)
        expanded.formIntersection(Set(rows.map(\.id)))
        emptyPages = rows.count == previousCount ? (reset ? 1 : emptyPages + 1) : 0
        cursor = result.cursor
        more = result.hasNext
        offset = start + result.receivedCount
        page = n + 1
        replacing = false
      } catch {
        if !Task.isCancelled { self.error = siteMessage(error) }
      }
    }
    .siteConfirmation(prompt, tr: tr)
    .alert(tr("内容已屏蔽"), isPresented: $confirmReveal) {
      Button(tr("取消"), role: .cancel) {}
      Button(tr("继续")) {
        setReveal(true)
        toasts?.show(tr("已显示屏蔽内容"))
      }
    }
    .parkSheet(isPresented: $filters) {
      PluginFilterForm(localize: chart.localized, definitions: definitions ?? [], values: values, tr: tr,
                       choiceLabel: filterChoiceLabel) { next, _, _, _, _ in
        let state = try await session.rememberChart(chart, values: next)
        saved(state)
        applyOptionChange(next)
      }
    }
  }

  private var headerSection: some View {
    VStack(alignment: .leading, spacing: ParkGap.s) {
      ChartDropdownField(
        label: tr("分类"),
        value: chartCategoryLabel(chart.category, tr: tr),
        options: categories.map { ($0, chartCategoryLabel($0, tr: tr)) },
        selectedID: chart.category,
        enabled: !busy
      ) { selectBoard(settings.board(in: charts, category: $0)) }

      if !sectionOptions.isEmpty {
        ChartDropdownField(
          label: tr("来源"),
          value: sectionName(chart.section),
          options: sectionOptions,
          selectedID: chart.section,
          enabled: !busy
        ) { selectBoard(settings.board(in: charts, category: chart.category, section: $0)) }
      }

      if !kindOptions.isEmpty {
        ChartDropdownField(
          label: tr("类型"),
          value: kindName(chart.kind),
          options: kindOptions,
          selectedID: chart.kind,
          enabled: !busy
        ) { selectBoard(settings.board(in: charts, category: chart.category, section: chart.section, kind: $0)) }
      }

      ChartDropdownField(
        label: tr("榜单"),
        value: boardLabel(chart),
        options: boardOptions,
        selectedID: chart.id,
        enabled: !busy
      ) { id in selectBoard(charts.first { $0.id == id }) }

      if let definitions {
        ForEach(definitions) { option in
          let optionLabel = chart.localized(option.label ?? option.key)
          if option.type == "multi", let choices = option.values, !choices.isEmpty {
            ScrollView(.horizontal, showsIndicators: false) {
              HStack(spacing: 6) {
                if definitions.count > 1 {
                  Text(optionLabel)
                    .font(.subheadline)
                    .foregroundColor(ParkPalette.onSurfaceVariant(scheme))
                    .padding(.trailing, 4)
                }
                let selectedList: [PluginOptionValue] = {
                  if case .list(let items) = values[option.key] { return items }
                  return []
                }()
                ForEach(choices, id: \.value) { choice in
                  let isSelected = selectedList.contains(choice.value)
                  ParkFilterPill(label: choiceLabel(option, choice.label), selected: isSelected, multiple: true) {
                    var next = values
                    let updated = isSelected
                      ? selectedList.filter { $0 != choice.value }
                      : selectedList + [choice.value]
                    next[option.key] = .list(updated)
                    commitOptions(next)
                  }
                }
              }
            }
          } else if let choices = option.values, !choices.isEmpty {
            let currentValue = values[option.key] ?? option.defaultValue
            let selectedIdx = choices.firstIndex { $0.value == currentValue } ?? 0
            ChartDropdownField(
              label: optionLabel,
              value: choiceLabel(option, choices[selectedIdx].label),
              options: choices.enumerated().map { (String($0.offset), choiceLabel(option, $0.element.label)) },
              selectedID: String(selectedIdx),
              enabled: !busy
            ) { idxStr in
              guard let idx = Int(idxStr), choices.indices.contains(idx) else { return }
              var next = values
              next[option.key] = choices[idx].value
              commitOptions(next)
            }
          }
        }
        if hasExtraOptions {
          Button { filters = true } label: {
            Label(tr("筛选"), systemImage: "line.3.horizontal.decrease.circle")
              .font(.subheadline.weight(.medium))
          }
          .buttonStyle(ParkGlassPillButtonStyle())
        }
      }

      if !chart.metric.isEmpty {
        Text(chart.metric)
          .font(.footnote)
          .foregroundColor(ParkPalette.onSurfaceVariant(scheme))
          .padding(.vertical, ParkGap.xs)
      }
    }
    .padding(.horizontal, ParkGap.page)
    .padding(.top, ParkGap.s)
    .padding(.bottom, ParkGap.xs)
  }

  private func openDetail(_ row: SiteWork) {
    let preferred = settings.detailSources?[chart.category]
    if (preferred == nil || preferred == "" || preferred == chart.site.key),
       let own = chart.workID(for: row) {
      work = own
    } else {
      info = row
    }
  }

  private func commitOptions(_ next: [String: PluginOptionValue]) {
    applyOptionChange(next)
    Task {
      if let state = try? await session.rememberChart(chart, values: next) {
        saved(state)
      }
    }
  }

  private func applyOptionChange(_ next: [String: PluginOptionValue]) {
    values = next
    page = 1
    offset = 0
    cursor = nil
    rows = []
    hiddenCount = 0
    expanded = []
    more = true
    emptyPages = 0
    replacing = false
    revision += 1
  }

  private func setReveal(_ value: Bool) {
    revealBlocked = value
    rows = []
    hiddenCount = 0
    expanded = []
    page = 1
    offset = 0
    cursor = nil
    more = true
    emptyPages = 0
    replacing = true
    revision += 1
  }
}

@MainActor private struct ChartRankingRow: View {
  @Environment(\.colorScheme) private var scheme
  @Environment(\.dynamicTypeSize) private var dynamicType
  let session: ProgressSession
  let library: SourceLibrary
  let locale: String
  @ObservedObject var translationPage: TranslationPage
  let chart: SiteChart
  let row: SiteWork
  let expanded: Bool
  let tr: (String) -> String
  let onToggleExpand: () -> Void
  let onDetail: (() -> Void)?
  let onSearch: (() -> Void)?
  let onOriginal: (() -> Void)?

  private var actions: [(id: String, label: String, action: () -> Void)] {
    var list: [(String, String, () -> Void)] = []
    if let onDetail { list.append(("detail", tr("详情"), onDetail)) }
    if let onSearch { list.append(("search", tr("搜索"), onSearch)) }
    return list
  }

  private var coverURL: String {
    guard let raw = row.cover, raw.hasPrefix("https://") else { return "" }
    return raw
  }

  private var subtitleText: String {
    if let s = row.subtitle, !s.isEmpty { return s }
    if let d = row.description, !d.isEmpty { return d }
    return ""
  }

  var body: some View {
    VStack(spacing: 0) {
      HStack(alignment: .top, spacing: 0) {
        Text(row.rankingPosition.map(String.init) ?? "")
          .font(.headline.monospacedDigit())
          .foregroundColor(ParkPalette.onSurface(scheme))
          .frame(width: 40, alignment: .leading)
          .accessibilityLabel(Text(
            row.rankingPosition.map { tr("第 {rank} 名").replacingOccurrences(of: "{rank}", with: String($0)) } ?? ""
          ))

        VStack(alignment: .leading, spacing: ParkGap.m) {
          let moveActionsBelow = !coverURL.isEmpty && actions.count > 1 && dynamicType.isAccessibilitySize
          let coverWidth: CGFloat = chart.category == "jav" ? (actions.count > 1 ? 104 : 120) : 76
          HStack(alignment: .top, spacing: ParkGap.m) {
            if !coverURL.isEmpty {
              coverView(width: coverWidth)
            }
            VStack(alignment: .leading, spacing: ParkGap.m) {
              HStack(alignment: .top, spacing: ParkGap.s) {
                Button(action: onToggleExpand) {
                  VStack(alignment: .leading, spacing: 3) {
                    Group {
                      if ["work", "genre"].contains(row.rankingKind ?? chart.kind) {
                        RemoteText(original: row.title, dictionary: nil, session: session, library: library,
                                   locale: locale, page: translationPage)
                      } else { Text(row.title) }
                    }
                      .font(.subheadline.weight(.semibold))
                      .foregroundColor(ParkPalette.onSurface(scheme))
                      .lineLimit(expanded ? nil : 3)
                    if !subtitleText.isEmpty {
                      Text(subtitleText)
                        .font(.caption)
                        .foregroundColor(ParkPalette.onSurfaceVariant(scheme))
                        .lineLimit(expanded ? nil : 2)
                    }
                    if let count = row.rankingWorkCount {
                      Text(tr("作品数：{count}").replacingOccurrences(of: "{count}", with: String(count)))
                        .font(.caption)
                        .foregroundColor(ParkPalette.onSurfaceVariant(scheme))
                    }
                  }
                  .frame(maxWidth: .infinity, alignment: .leading)
                }
                .buttonStyle(.plain)
                .accessibilityValue(Text(tr(expanded ? "收起" : "展开")))

                if let onOriginal {
                  Button(action: onOriginal) {
                    Image(systemName: "arrow.up.right.square")
                      .font(.system(size: 18, weight: .regular))
                      .foregroundColor(ParkPalette.onSurfaceVariant(scheme))
                      .frame(width: 40, height: 40)
                      .contentShape(Rectangle())
                  }
                  .buttonStyle(.plain)
                  .accessibilityLabel(Text(tr("打开原站")))
                }
              }

              if !moveActionsBelow && !actions.isEmpty {
                actionRow
              }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
          }

          if moveActionsBelow && !actions.isEmpty {
            actionRow
          }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
      }
      .padding(.horizontal, ParkGap.page)
      .padding(.vertical, ParkGap.m)

      Divider()
        .background(ParkPalette.outlineVariant(scheme))
        .padding(.horizontal, ParkGap.page)
    }
  }

  @ViewBuilder private func coverView(width: CGFloat) -> some View {
    let image = ParkCoverImage(
      session: session,
      source: chart.site.key,
      address: coverURL,
      aspect: width / 104,
      placeholder: ParkAspect.placeholderSymbol(mediaType: chart.site.mediaType, category: chart.category),
      coverBlurred: row.coverBlurred == true,
      maxDecodeSize: 280,
      cornerRadius: ParkRadii.small
    )
    .frame(width: width, height: 104)

    if let onDetail {
      Button(action: onDetail) { image }
        .buttonStyle(.plain)
        .accessibilityLabel(Text(row.title))
    } else {
      image
    }
  }

  private var actionRow: some View {
    HStack(spacing: ParkGap.s) {
      ForEach(actions, id: \.id) { item in
        Button(action: item.action) {
          Text(item.label)
            .font(.subheadline.weight(.medium))
            .foregroundColor(ParkPalette.onSurface(scheme))
            .multilineTextAlignment(.center)
            .frame(maxWidth: .infinity, minHeight: 40)
            .padding(.horizontal, ParkGap.m)
            .background(
              Capsule()
                .fill(scheme == .dark ? ParkPalette.surfaceHighest(.dark) : ParkPalette.surfaceHigh(.light))
            )
            .contentShape(Capsule())
        }
        .buttonStyle(.plain)
      }
    }
  }
}

@MainActor private struct ChartSettingsView: View {
  @Environment(\.colorScheme) private var scheme
  let session: ProgressSession
  let library: SourceLibrary
  let charts: [SiteChart]
  let categories: [String]
  let originSource: String
  let settings: ChartSettings
  let tr: (String) -> String
  let back: () -> Void
  let saved: (ChartSettings) -> Void

  @State private var detailCandidates = [String: [InstalledSite]]()
  @State private var searchCandidates = [String: [InstalledSite]]()
  @State private var loading = true
  @State private var committing = false
  @State private var error: String?

  var body: some View {
    VStack(spacing: 0) {
      ParkSubpageHeader(title: tr("排行榜配置"), backLabel: tr("返回"), back: back)
      if loading {
        ParkPageLoading()
      } else {
        ScrollView {
          VStack(alignment: .leading, spacing: ParkGap.l) {
            if let error {
              Text(tr(error))
                .font(.footnote)
                .foregroundColor(.red)
            }
            ForEach(categories, id: \.self) { category in
              let details = detailCandidates[category] ?? []
              let searches = searchCandidates[category] ?? []
              let detailSelected = settings.detailSources?[category] ?? ""
              let detailValue = details.first { $0.key == detailSelected }?.name ?? tr("源站优先")
              let searchSelected = settings.searchSources?[category] ?? ""
              let searchValue = searches.first { $0.key == searchSelected }?.name
                ?? tr(searchSelected == "preferred" ? "域首选项" : "全部")

              VStack(alignment: .leading, spacing: ParkGap.s) {
                Text(chartCategoryLabel(category, tr: tr))
                  .font(.subheadline.weight(.semibold))
                  .foregroundColor(ParkPalette.onSurfaceVariant(scheme))
                VStack(spacing: 0) {
                  Menu {
                    Button {
                      configure(category: category, detail: "")
                    } label: {
                      if detailSelected.isEmpty { Label(tr("源站优先"), systemImage: "checkmark") }
                      else { Text(tr("源站优先")) }
                    }
                    ForEach(details) { site in
                      Button {
                        configure(category: category, detail: site.key)
                      } label: {
                        let name = site.name ?? site.key
                        if site.key == detailSelected { Label(name, systemImage: "checkmark") }
                        else { Text(name) }
                      }
                    }
                  } label: {
                    settingsRow(title: tr("详情站点"), value: detailValue)
                  }
                  .buttonStyle(.plain)

                  Divider()
                    .background(ParkPalette.outlineVariant(scheme))
                    .padding(.horizontal, ParkGap.l)

                  Menu {
                    Button {
                      configure(category: category, search: "")
                    } label: {
                      if searchSelected.isEmpty { Label(tr("全部"), systemImage: "checkmark") }
                      else { Text(tr("全部")) }
                    }
                    Button {
                      configure(category: category, search: "preferred")
                    } label: {
                      if searchSelected == "preferred" { Label(tr("域首选项"), systemImage: "checkmark") }
                      else { Text(tr("域首选项")) }
                    }
                    ForEach(searches) { site in
                      Button {
                        configure(category: category, search: site.key)
                      } label: {
                        let name = site.name ?? site.key
                        if site.key == searchSelected { Label(name, systemImage: "checkmark") }
                        else { Text(name) }
                      }
                    }
                  } label: {
                    settingsRow(title: tr("搜索站点"), value: searchValue)
                  }
                  .buttonStyle(.plain)
                }
                .background(
                  RoundedRectangle(cornerRadius: ParkRadii.medium, style: .continuous)
                    .fill(ParkPalette.card(scheme))
                )
              }
            }
          }
          .padding(.horizontal, ParkGap.page)
          .padding(.vertical, ParkGap.m)
          .frame(maxWidth: 760)
          .frame(maxWidth: .infinity)
        }
        .disabled(committing)
      }
    }
    .task {
      var detailsMap = [String: [InstalledSite]]()
      var searchesMap = [String: [InstalledSite]]()
      for category in categories {
        let origin = charts.contains { $0.site.key == originSource && $0.category == category } ? originSource : nil
        detailsMap[category] = (try? await session.chartDetailSites(library, category: category, origin: origin, charts: charts)) ?? []
        searchesMap[category] = (try? await session.searchScope(library, category: category).sites) ?? []
      }
      detailCandidates = detailsMap
      searchCandidates = searchesMap
      loading = false
    }
  }

  private func settingsRow(title: String, value: String) -> some View {
    HStack(spacing: ParkGap.m) {
      VStack(alignment: .leading, spacing: 2) {
        Text(title)
          .font(.body)
          .foregroundColor(ParkPalette.onSurface(scheme))
        Text(value)
          .font(.subheadline)
          .foregroundColor(ParkPalette.onSurfaceVariant(scheme))
      }
      Spacer(minLength: 0)
      Image(systemName: "chevron.right")
        .font(.caption.weight(.semibold))
        .foregroundColor(ParkPalette.onSurfaceVariant(scheme))
    }
    .padding(.horizontal, ParkGap.l)
    .padding(.vertical, ParkGap.m)
    .contentShape(Rectangle())
  }

  private func configure(category: String, search: String? = nil, detail: String? = nil) {
    guard !committing else { return }
    committing = true
    error = nil
    Task {
      defer { committing = false }
      do {
        saved(try await session.rememberChartConfig(category: category, searchSite: search, detailSite: detail))
      } catch {
        self.error = "保存失败，请重试"
      }
    }
  }
}

struct SiteResultFilters: Equatable {
  let voice: Bool
  let previews: Bool
  var form = "all"
  var language = "all"
  var hidePreviews = false

  var count: Int { (form == "all" ? 0 : 1) + (language == "all" ? 0 : 1) + (hidePreviews ? 1 : 0) }
}

@MainActor struct PluginFilterForm: View {
  let localize: (String) -> String
  let definitions: [PluginOption]
  @State var values: [String: PluginOptionValue]
  let tr: (String) -> String
  var choiceLabel: ((String, String) -> String?)? = nil
  var query: ((PluginOption, [String: PluginOptionValue]) -> SiteFilterQuery?)? = nil
  var load: ((SiteFilterQuery) async throws -> [PluginOption.Choice])? = nil
  var commonRules: [String: SiteCommonRule] = [:]
  var sharedDimensions: Set<String> = []
  @State var limits: [String: [String: String]] = [:]
  var allowsDates = false
  @State var dates: ClosedRange<Date>? = nil
  @State var remember: Bool? = nil
  var directory: PluginOption? = nil
  var directoryKeys: Set<String> = []
  var directoryFeed: String? = nil
  var directoryVisit: DirectoryVisit? = nil
  var directoryEdited: ((DirectoryVisit?) -> Void)? = nil
  var presented = true
  var directoryLabel: ((String) -> Void)? = nil
  @State var resultFilters: SiteResultFilters? = nil
  let apply: ([String: PluginOptionValue], [String: [String: String]], ClosedRange<Date>?, Bool?, SiteResultFilters?) async throws -> Void
  @Environment(\.dismiss) private var dismiss
  @State private var active: String?
  @State private var choices: [SiteFilterQuery: [PluginOption.Choice]] = [:]
  @State private var searches: [String: String] = [:]
  @State private var choiceLookup: PluginOption?
  @State private var directoryTouched = false
  @State private var directoryUnavailable = false
  @State private var expiry: [SiteFilterQuery: Date] = [:]
  @State private var failures = Set<SiteFilterQuery>()
  @State private var retry = 0
  @State private var busy = false
  @State private var failed = false

  private var fields: [PluginOption] {
    definitions.filter { directoryKeys.contains($0.key) == (directory != nil) }
  }

  private func selected(_ option: PluginOption) -> [PluginOptionValue] {
    guard let value = values[option.key] else { return [] }
    switch value {
    case .list(let items): return items
    case .none, .text(""): return []
    default: return [value]
    }
  }

  private func request(for option: PluginOption) -> SiteFilterQuery? {
    guard presented else { return nil }
    for key in option.dependsOn ?? [] {
      guard let parent = definitions.first(where: { $0.key == key }) else { return nil }
      if parent.dynamic == true {
        guard let request = query?(parent, values), let items = choices[request],
              !failures.contains(request), items.contains(where: { $0.value == values[key] }) else { return nil }
      }
    }
    return query?(option, values)
  }

  private func offered(_ option: PluginOption) -> [PluginOption.Choice]? {
    if option.dynamic == true, let request = request(for: option) { return choices[request] }
    if option.dynamic == true, query != nil { return nil }
    return option.values
  }

  private func stale(_ option: PluginOption) -> [PluginOptionValue] {
    guard ["select", "multi"].contains(option.type ?? "select"), let items = offered(option) else { return [] }
    let valid = Set(items.map(\.value))
    return selected(option).filter { !valid.contains($0) }
  }

  private var canApply: Bool {
    if directoryUnavailable { return false }
    for option in fields {
      if !stale(option).isEmpty { return false }
      if option.dynamic == true, query != nil, !selected(option).isEmpty || directory?.key == option.key {
        guard let request = request(for: option), choices[request] != nil, !failures.contains(request) else { return false }
      }
    }
    if let directory { return offered(directory)?.isEmpty == false }
    return true
  }

  private struct Lookup: Equatable {
    var requests: [SiteFilterQuery]
    var retry: Int
  }

  private var lookup: Lookup {
    let requests: [SiteFilterQuery] = fields.compactMap { option in
      guard option.dynamic == true,
            directory != nil || active == option.key || !selected(option).isEmpty else { return nil }
      return request(for: option)
    }
    return Lookup(requests: requests, retry: retry)
  }

  private func restoreDirectory() {
    guard presented, !directoryTouched, let directoryVisit else { return }
    var next = values
    let unavailable = directoryVisit.restore(into: &next, definitions: definitions) { field, parents in
      guard let request = query?(field, parents), !failures.contains(request),
            let end = expiry[request], end > Date() else { return nil }
      return choices[request]
    }
    if next != values { values = next }
    directoryUnavailable = unavailable
  }

  private func rememberDirectory() {
    guard let directory, let directoryFeed, let directoryEdited else { return }
    let draft = DirectoryVisit(feed: directoryFeed, option: directory.key, keys: directoryKeys,
      definitions: definitions, values: values, unbounded: false, anchor: nil, page: 1,
      offered: { field in self.offered(field) })
    directoryEdited(draft)
  }

  private func clearRestoredDirectory() {
    directoryTouched = true
    directoryUnavailable = false
    SiteBrowseOptions.reset(directoryKeys, in: definitions, values: &values)
    searches.removeAll()
    directoryEdited?(nil)
  }

  private func fetchChoices(_ lookup: Lookup) async {
    guard let load else { return }
    for request in lookup.requests {
      guard !Task.isCancelled, self.lookup == lookup else { return }
      if choices[request] != nil, let end = expiry[request], end > Date() { continue }
      failures.remove(request)
      choices[request] = nil
      do {
        let rows = try await load(request)
        guard !Task.isCancelled, self.lookup == lookup else { return }
        choices[request] = rows
        expiry[request] = Date().addingTimeInterval(120)
        restoreDirectory()
      } catch {
        if !Task.isCancelled && self.lookup == lookup { failures.insert(request) }
      }
    }
  }

  private func change(_ option: PluginOption, _ value: PluginOptionValue?) {
    guard values[option.key] != value else { return }
    let previous = values
    if let directory, directory.key != option.key { searches[directory.key] = nil }
    SiteBrowseOptions.reset([option.key], in: definitions, values: &values)
    values[option.key] = value
    for field in definitions where field.key != option.key && values[field.key] != previous[field.key] {
      searches[field.key] = nil
    }
    if directory != nil {
      directoryTouched = true
      directoryUnavailable = false
      rememberDirectory()
    }
  }

  private func display(_ value: PluginOptionValue) -> String {
    switch value {
    case .text(let text): return text
    case .number(let number): return NSDecimalNumber(decimal: number).stringValue
    case .flag(let flag): return String(flag)
    case .list(let items): return items.map(display).joined(separator: " · ")
    case .none: return ""
    }
  }

  @ViewBuilder private func invalidChoices(_ option: PluginOption) -> some View {
    let invalid = stale(option)
    if !invalid.isEmpty {
      Text(tr("已失效的选项") + " · " + invalid.map(display).joined(separator: " · ")).foregroundStyle(.red)
      Button(tr("移除")) {
        change(option, option.type == "multi" ? .list(selected(option).filter { !invalid.contains($0) }) : nil)
      }.buttonStyle(.borderless)
    }
  }

  private func pick(_ option: PluginOption, _ choice: PluginOption.Choice) -> some View {
    let members = selected(option)
    let checked = values[option.key] == choice.value || members.contains(choice.value)
    let title = choiceLabel?(option.key, choice.label) ?? (option.dynamic == true ? choice.label : localize(choice.label))
    return Button {
      if option.type == "multi" {
        change(option, .list(checked ? members.filter { $0 != choice.value } : members + [choice.value]))
      } else {
        change(option, choice.value)
        if directory?.key == option.key { commit() }
        else if choiceLookup?.key == option.key { choiceLookup = nil }
      }
    } label: {
      HStack {
        Text(title)
        Spacer()
        if checked { Image(systemName: "checkmark") }
        if directory?.key == option.key && option.type != "multi" {
          Image(systemName: "chevron.forward").foregroundStyle(.secondary)
        }
      }.contentShape(Rectangle())
    }
    .accessibilityAddTraits(checked ? [.isSelected] : [])
  }

  @ViewBuilder private func choiceList(_ option: PluginOption, _ rows: [PluginOption.Choice]) -> some View {
    if directory?.key != option.key && rows.count > 8 {
      let selected = rows.first { $0.value == values[option.key] }
      let count = self.selected(option).count
      Button {
        searches[option.key] = nil
        choiceLookup = option
      } label: {
        HStack {
          if option.type == "multi" {
            Text(count > 0 ? tr("已选 {count}").replacingOccurrences(of: "{count}", with: String(count)) : tr("全部"))
          } else if let selected {
            Text(choiceLabel?(option.key, selected.label) ?? (option.dynamic == true ? selected.label : localize(selected.label)))
          } else {
            Text(tr("展开"))
          }
          Spacer()
          Image(systemName: "chevron.forward").foregroundStyle(.secondary)
        }
        .contentShape(Rectangle())
      }
      .accessibilityHint(Text(tr("在{category}中搜索").replacingOccurrences(of: "{category}", with: localize(option.label ?? option.key))))
    } else {
      searchableChoices(option, rows)
    }
  }

  @ViewBuilder private func searchableChoices(_ option: PluginOption, _ rows: [PluginOption.Choice]) -> some View {
    let term = (searches[option.key] ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
    if rows.count > 8 || !term.isEmpty {
      let hint = tr("在{category}中搜索").replacingOccurrences(of: "{category}", with: localize(option.label ?? option.key))
      ParkSearchCapsule(text: Binding(get: { searches[option.key] ?? "" }, set: { searches[option.key] = $0 }),
                        placeholder: hint, clearLabel: tr("清空"), accessibilityID: "choices-" + option.key, onSubmit: {})
    }
    let visible = rows.filter {
      term.isEmpty || $0.label.localizedCaseInsensitiveContains(term)
        || (choiceLabel?(option.key, $0.label) ?? localize($0.label)).localizedCaseInsensitiveContains(term)
    }
    if visible.isEmpty { Text(tr(rows.isEmpty ? "暂无内容" : "没有匹配的记录")).foregroundStyle(.secondary) }
    ForEach(visible, id: \.value) { pick(option, $0) }
  }

  @ViewBuilder private func remoteField(_ option: PluginOption, label: String) -> some View {
    if let request = request(for: option) {
      let expanded = directory != nil || active == option.key
      if directory == nil {
        Button {
          active = expanded ? nil : option.key
        } label: {
          HStack {
            Text(label)
            Spacer()
            if let rows = choices[request] {
              let selectedLabels = rows.filter { selected(option).contains($0.value) }.map(\.label)
              Text(selectedLabels.joined(separator: " · ")).lineLimit(2).foregroundStyle(.secondary)
            }
            Image(systemName: expanded ? "chevron.up" : "chevron.down")
          }
        }
      }
      if failures.contains(request) {
        Text(tr("加载失败")).foregroundStyle(.secondary)
        if !selected(option).isEmpty {
          Text(selected(option).map(display).joined(separator: " · ")).foregroundStyle(.secondary)
          Button(tr("移除")) { change(option, nil) }
        }
        Button(tr("重试")) { retry += 1 }
      } else if let rows = choices[request] {
        invalidChoices(option)
        if expanded { choiceList(option, rows) }
      } else if expanded || !selected(option).isEmpty { ProgressView() }
    } else {
      Text(tr("请先选择上级条件或输入关键词")).foregroundStyle(.secondary)
      if !selected(option).isEmpty {
        Text(selected(option).map(display).joined(separator: " · ")).foregroundStyle(.secondary)
        Button(tr("移除")) { change(option, nil) }
      }
    }
  }

  @ViewBuilder private var localFields: some View {
    if let local = resultFilters, local.voice || local.previews {
      Section(header: Text(tr("当前结果"))) {
        if local.voice {
          Picker(tr("媒体类型"), selection: Binding(get: { resultFilters?.form ?? "all" }, set: { resultFilters?.form = $0 })) {
            ForEach(["all", "audioOnly", "videoOnly", "mixed", "unknown"], id: \.self) { key in
              Text(tr(["audioOnly": "纯音频", "videoOnly": "带视频", "mixed": "音画混合", "unknown": "未标注"][key] ?? "全部")).tag(key)
            }
          }.pickerStyle(.menu)
          Picker(tr("语言"), selection: Binding(get: { resultFilters?.language ?? "all" }, set: { resultFilters?.language = $0 })) {
            ForEach(["all", "chineseSpoken", "chineseSubtitled", "foreignOriginal", "unknown"], id: \.self) { key in
              Text(tr(["chineseSpoken": "中文配音", "chineseSubtitled": "中文字幕", "foreignOriginal": "外语原版", "unknown": "未标注"][key] ?? "全部")).tag(key)
            }
          }.pickerStyle(.menu)
        }
        if local.previews {
          Toggle(tr("隐藏预览内容"), isOn: Binding(get: { resultFilters?.hidePreviews ?? false }, set: { resultFilters?.hidePreviews = $0 }))
        }
        Button(tr("清除本组")) { clearLocal() }.disabled(local.count == 0)
      }
    }
  }

  private func clearLocal() {
    if let local = resultFilters { resultFilters = SiteResultFilters(voice: local.voice, previews: local.previews) }
  }

  private func clearSite() {
    active = nil
    searches = [:]
    for option in fields { values[option.key] = option.defaultValue }
    dates = nil
    limits = [:]
    failed = false
  }

  @ViewBuilder private func commonFields(_ dimensions: [String]) -> some View {
    let labels = ["pages": "页数", "likes": "点赞数", "duration": "时长", "score": "评分", "favorites": "收藏数"]
    ForEach(dimensions, id: \.self) { dimension in
      if let rule = commonRules[dimension], let label = labels[dimension] {
        VStack(alignment: .leading) {
          Text(tr(label)).font(.headline)
          ForEach(["min", "max"].filter(rule.range.contains), id: \.self) { key in
            TextField(tr(key == "min" ? "最小值" : "最大值"), text: Binding(
              get: { limits[dimension]?[key] ?? "" },
              set: { limits[dimension, default: [:]][key] = $0 }))
          }
          if !rule.sort.isEmpty {
            Picker(tr("排序"), selection: Binding(get: { limits[dimension]?["order"] ?? "" }, set: { order in
              if !order.isEmpty {
                for other in SiteCommonRule.dimensions where other != dimension { limits[other]?["order"] = nil }
              }
              limits[dimension, default: [:]]["order"] = order
            })) {
              Text(tr("不限")).tag("")
              if rule.sort.contains("asc") { Text(tr("升序")).tag("asc") }
              if rule.sort.contains("desc") { Text(tr("降序")).tag("desc") }
            }
          }
        }
      }
    }
  }

  var body: some View {
    VStack {
      List {
        localFields
        if resultFilters != nil && (!fields.isEmpty || allowsDates || !commonRules.isEmpty) {
          Section(header: Text(tr("站点条件"))) {
            Button(tr("清除本组")) { clearSite() }
          }
        }
        if allowsDates {
          if let dates {
            DatePicker(tr("开始日期"), selection: Binding(get: { dates.lowerBound }, set: {
              self.dates = Calendar(identifier: .gregorian).startOfDay(for: $0)...dates.upperBound
            }), in: ...dates.upperBound, displayedComponents: .date)
            DatePicker(tr("结束日期"), selection: Binding(get: { dates.upperBound }, set: {
              self.dates = dates.lowerBound...Calendar(identifier: .gregorian).startOfDay(for: $0)
            }), in: dates.lowerBound..., displayedComponents: .date)
            Button(tr("清除日期")) { self.dates = nil }
          } else {
            Button(tr("日期范围")) {
              let today = Calendar(identifier: .gregorian).startOfDay(for: Date())
              dates = today...today
            }
          }
        }
        ForEach(fields) { option in
          let label = localize(option.label ?? option.key)
          Section(header: Text(label)) {
            if option.dynamic == true, query != nil, load != nil {
              remoteField(option, label: label)
            } else if let options = option.values, !options.isEmpty || option.type == "select" || option.type == "multi" {
              invalidChoices(option)
              choiceList(option, options)
            } else if option.type == "switch" {
              Toggle(label, isOn: Binding(get: { values[option.key] == .flag(true) }, set: { change(option, .flag($0)) }))
            } else if option.type != "select" && option.type != "multi" {
              let text = Binding<String>(get: {
                switch values[option.key] {
                case .text(let s): return s
                case .number(let n): return NSDecimalNumber(decimal: n).stringValue
                default: return ""
                }
              }, set: { change(option, .text($0)) })
              if option.type == "password" || option.secret == true { SecureField(label, text: text) }
              else { TextField(label, text: text) }
            }
          }
        }
        let dimensions = SiteCommonRule.dimensions.filter { commonRules[$0] != nil }
        commonFields(dimensions.filter { !sharedDimensions.contains($0) })
        let shared = dimensions.filter(sharedDimensions.contains)
        if !shared.isEmpty { Section(header: Text(tr("通用筛选"))) { commonFields(shared) } }
        if remember != nil {
          Toggle(tr("记住筛选项"), isOn: Binding(get: { remember == true }, set: { remember = $0 }))
        }
      }
      if failed { Text(tr("保存失败，请重试")) }
      if directoryUnavailable {
        VStack(alignment: .leading) {
          Text(tr("上次选择的目录选项已失效，请重新选择或重置。"))
          Button(tr("重置")) { clearRestoredDirectory() }
        }
      }
      HStack {
        if directory == nil {
          Button(tr("取消")) { dismiss() }.keyboardShortcut(.cancelAction)
          Button(tr("重置")) {
            clearSite()
            clearLocal()
            if remember != nil { remember = false }
          }
          Spacer()
          Button(tr("应用")) { commit() }.disabled(!canApply)
        } else if let directory, directory.type == "multi" {
          Button(tr("清除本组")) { change(directory, .list([])) }.disabled(selected(directory).isEmpty)
          Spacer()
          let count = selected(directory).count
          Button(tr("查看结果") + " · " + (count == 0 ? tr("全部") : String(count))) { commit() }
            .buttonStyle(ParkPrimaryPillButtonStyle()).disabled(!canApply)
        }
      }
    }
    .padding(directory == nil ? ParkGap.page : ParkGap.s)
    .parkSheet(item: $choiceLookup) { option in
      VStack(spacing: ParkGap.m) {
        HStack {
          Text(localize(option.label ?? option.key)).font(.headline)
          Spacer()
          Button(tr(option.type == "multi" ? "完成" : "取消")) { choiceLookup = nil }.keyboardShortcut(.cancelAction)
        }
        if option.type == "multi" {
          HStack {
            Text(tr("已选 {count}").replacingOccurrences(of: "{count}", with: String(selected(option).count)))
            Spacer()
            Button(tr("清除本组")) { change(option, .list([])) }.disabled(selected(option).isEmpty)
          }
        }
        List { searchableChoices(option, offered(option) ?? []) }
      }
      .padding(ParkGap.page)
      #if os(macOS)
      .frame(minWidth: 360, idealWidth: 440, minHeight: 300, idealHeight: 420)
      #endif
    }
    .disabled(busy || !presented)
    .interactiveDismissDisabled(busy)
    .task(id: lookup) {
      restoreDirectory()
      await fetchChoices(lookup)
    }
  }

  private func commit() {
    guard presented, !busy, canApply else { return }
    busy = true
    Task {
      defer { busy = false }
      do {
        let current = lookup
        if current.requests.contains(where: { (expiry[$0] ?? .distantFuture) <= Date() }) {
          await fetchChoices(current)
          guard presented, current == lookup, canApply else { return }
        }
        var next = values
        for option in fields where option.type == "number" {
          if case .text(let input) = next[option.key] {
            if input.isEmpty { next[option.key] = option.defaultValue; continue }
            let n = try SiteCommonRule.number(input)
            guard option.min.map({ n >= $0 }) ?? true,
                  option.max.map({ n <= $0 }) ?? true else { throw SiteReadError.malformed }
            next[option.key] = .number(n)
          }
        }
        _ = try SiteCommonRule.validated(limits, rules: commonRules)
        if let directory {
          rememberDirectory()
          let labels = (offered(directory) ?? []).filter { selected(directory).contains($0.value) }.map { row in
            choiceLabel?(directory.key, row.label) ?? (directory.dynamic == true ? row.label : localize(row.label))
          }
          directoryLabel?(labels.isEmpty ? tr("全部") : labels.joined(separator: " · "))
        }
        try await apply(next, limits, dates, remember, resultFilters)
        if directory == nil { dismiss() }
      } catch { if !Task.isCancelled { failed = true } }
    }
  }
}

@MainActor private struct ChartInformation: View {
  @Environment(\.colorScheme) private var scheme
  let session: ProgressSession
  let library: SourceLibrary
  let chart: SiteChart
  let row: SiteWork
  let sites: [InstalledSite]
  let preferred: String?
  let locale: String
  let incognito: Bool
  let tr: (String) -> String
  let back: () -> Void
  @StateObject private var prompt = SitePrompt()
  @State private var choice: String?
  @StateObject private var translationPage = TranslationPage()
  @State private var references = [ChartReference]()
  @State private var works = [SiteWork]()
  @State private var detail: ChartReference?
  @State private var work: String?
  @State private var selectedID: String?
  @State private var automatic = false
  @State private var loading = true
  @State private var error: String?
  @State private var attempt = 0

  private var ordered: [InstalledSite] {
    sites.filter { $0.key == chart.site.key } + sites.filter { $0.key != chart.site.key }
  }
  private var site: InstalledSite? {
    ordered.first { $0.key == choice } ?? ordered.first { $0.key == preferred } ?? ordered.first
  }
  private func closeDetail() {
    if automatic { back() }
    else { selectedID = nil; detail = nil; work = nil }
  }

  var body: some View {
    Group {
      if let work, let site {
        SiteDetails(session: session, library: library, site: site, workId: work,
                    preview: works.first { $0.id == work }, locale: locale, incognito: incognito, tr: tr, close: closeDetail)
      } else {
        VStack(spacing: 0) {
          ParkSubpageHeader(title: tr("作品资料"), backLabel: tr("返回"),
                            back: detail != nil || selectedID != nil ? closeDetail : back)
          ScrollView {
            VStack(alignment: .leading, spacing: ParkGap.m) {
              if let detail {
                RemoteText(original: detail.title, dictionary: nil, session: session, library: library, locale: locale, page: translationPage)
                  .font(.system(.title3, design: .serif).weight(.semibold))
                  .foregroundColor(ParkPalette.onSurface(scheme))
                ReferenceCodeActions(session: session, code: detail.code, domain: chart.category,
                                     locale: locale, incognito: incognito, tr: tr)
                if let description = detail.description, !description.isEmpty {
                  RemoteText(original: description, dictionary: nil, session: session, library: library, locale: locale, page: translationPage)
                    .font(.body)
                    .foregroundColor(ParkPalette.onSurface(scheme))
                }
                if let site {
                  ReferenceResources(session: session, library: library, site: site, item: detail, locale: locale, translationPage: translationPage, tr: tr)
                    .id([site.key, detail.id])
                }
              } else {
                RemoteText(original: row.title, dictionary: nil, session: session, library: library, locale: locale, page: translationPage)
                  .font(.system(.title3, design: .serif).weight(.semibold))
                  .foregroundColor(ParkPalette.onSurface(scheme))
                if let error {
                  VStack(spacing: ParkGap.m) {
                    Text(tr(error))
                      .font(.subheadline)
                      .foregroundColor(ParkPalette.onSurfaceVariant(scheme))
                    Button(tr("重试")) { attempt += 1 }
                      .buttonStyle(ParkGlassPillButtonStyle())
                  }
                  .frame(maxWidth: .infinity)
                  .padding(.vertical, ParkGap.l)
                } else if !loading && references.isEmpty && works.isEmpty {
                  ParkEmptyStateView(icon: "magnifyingglass", title: tr("未找到作品资料"))
                } else if !loading {
                  Text(tr("选择作品"))
                    .font(.headline)
                    .foregroundColor(ParkPalette.onSurface(scheme))
                  ForEach(references) { item in
                    ParkResultLink(title: item.title, subtitle: item.code, icon: "doc.text",
                      translatedTitle: RemoteText(original: item.title, dictionary: nil, session: session,
                                                  library: library, locale: locale, page: translationPage)) {
                      automatic = false; selectedID = item.id; attempt += 1
                    }
                  }
                  if let site {
                    ForEach(works) { item in
                      Button { automatic = false; work = item.id } label: {
                        ParkResultPreview(session: session, site: site, item: item, tr: tr) {
                          RemoteText(original: item.title, dictionary: nil, session: session, library: library, locale: locale, page: translationPage)
                        }.contentShape(Rectangle())
                      }.buttonStyle(.plain)
                    }
                  }
                }
                if !loading && (error != nil || (references.isEmpty && works.isEmpty) || preferred.flatMap({ key in sites.first { $0.key == key } }) == nil) {
                  VStack(spacing: ParkGap.s) {
                    ForEach(ordered.filter { $0.key != site?.key }) { other in
                      Button { switchSite(other) } label: {
                        Text(other.name ?? other.key)
                          .font(.subheadline.weight(.medium))
                          .foregroundColor(ParkPalette.onSurface(scheme))
                          .frame(maxWidth: .infinity, minHeight: 44)
                          .background(
                            Capsule()
                              .fill(scheme == .dark ? ParkPalette.surfaceHighest(.dark) : ParkPalette.surfaceHigh(.light))
                          )
                      }
                      .buttonStyle(.plain)
                    }
                  }
                }
              }
            }
            .padding(.horizontal, ParkGap.page)
            .padding(.vertical, ParkGap.m)
            .frame(maxWidth: 920)
            .frame(maxWidth: .infinity)
          }
          .parkPageLoading(loading && detail == nil && error == nil)
        }
      }
    }
    .task(id: attempt) {
      guard let site else { loading = false; return }
      loading = true; error = nil
      defer { if !Task.isCancelled { loading = false } }
      do {
        if site.key == chart.site.key, let own = chart.workID(for: row) { automatic = true; work = own; return }
        if site.metadataDetail && (site.metadataSearch || site.key == chart.site.key) {
          if selectedID == nil && site.key == chart.site.key { selectedID = row.id; automatic = true }
          if selectedID == nil {
            let found = try await prompt.perform { try await session.chartReferences(library, site: site, chart: chart, row: row, confirmation: $0) }
            try Task.checkCancellation(); guard self.site?.key == site.key else { return }; references = found
            let exact = references.filter { $0.matches(row) }
            if exact.count == 1 { selectedID = exact[0].id; automatic = true }
          }
          if let selectedID {
            let found = try await prompt.perform { try await session.chartReference(library, site: site, chart: chart, row: row, referenceID: selectedID, confirmation: $0) }
            try Task.checkCancellation(); guard self.site?.key == site.key && self.selectedID == selectedID else { return }; detail = found
          }
        } else if site.search == true && site.detail {
          let found = try await prompt.perform {
            try await session.sitePage(library, site: site, keyword: row.rankingKeyword, page: 1, cursor: nil, confirmation: $0).items
          }
          try Task.checkCancellation(); guard self.site?.key == site.key else { return }; works = found
          let exact = works.filter { $0.matchesChartWork(row) }
          if exact.count == 1 { automatic = true; work = exact[0].id }
        }
        try Task.checkCancellation()
        if works.isEmpty && references.isEmpty && detail == nil && work == nil,
           !ordered.contains(where: { $0.key == preferred }), let index = ordered.firstIndex(where: { $0.key == site.key }),
           index + 1 < ordered.count { switchSite(ordered[index + 1]) }
      } catch { if !Task.isCancelled { self.error = siteMessage(error) } }
    }
    .siteConfirmation(prompt, tr: tr)
  }

  private func switchSite(_ next: InstalledSite) {
    choice = next.key; works = []; references = []; detail = nil; work = nil; selectedID = nil; automatic = false; attempt += 1
  }
}
