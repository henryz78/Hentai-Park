using System.Text.Json.Nodes;
using Microsoft.UI.Text;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Park.App.Controls;
using Park.App.Services;
using Park.App.Shell;
using Park.App.Theme;
using Park.Core;
using Park.Core.Configuration;
using Park.Core.Localization;
using Park.Core.Models;
using Park.Engine.Sources;
using Park.Library;

namespace Park.App.Views;

public static class DiscoverAndSearchViews
{
    public static FrameworkElement CreateDiscoverView(
        string? activeDomain,
        WorkNavigationCallbacks callbacks,
        Action<string?> onSelectDomain,
        Action<InstalledSourceRecord, string?> onOpenSource,
        Action onOpenRankings,
        Action onOpenReverseSearch,
        Action<HistoryDomainScope?> onOpenHistory,
        Action<string, string> onReferenceSearch,
        Action<string, string> onDomainSearch,
        Action<InstalledSourceRecord>? onSearchSource = null)
    {
        var c = ParkTheme.Current;
        var page = new WorkspacePage();
        var rootScroll = new ScrollViewer { VerticalScrollBarVisibility = ScrollBarVisibility.Auto };
        var contentStack = new StackPanel { Spacing = 12, Padding = new Thickness(0, 0, 0, 36) };
        var titleText = activeDomain is null ? L.Tr("发现") : L.DomainDisplayName(activeDomain);
        var toolsRow = new FlowWrapPanel { HorizontalSpacing = 8, VerticalSpacing = 6 };
        var reloadShelves = new List<Action>();
        toolsRow.Children.Add(ParkKit.CompactIconButton("\uE72C", L.Tr("刷新"), onClick: () =>
        {
            foreach (var reload in reloadShelves.ToArray()) reload();
        }));
        var titles = new DiscoveryTitles();
        toolsRow.Children.Add(titles.Controls);
        var rankings = ParkKit.CompactIconButton("\uE8CB", L.Tr("排行榜"), onOpenRankings);
        var reverse = ParkKit.CompactIconButton("\uE722", L.Tr("图片反搜"), onOpenReverseSearch);
        var more = ParkKit.CompactIconButton("\uE712", L.Tr("更多"));
        var overflowMenu = new MenuFlyout();
        void AddCommand(string text, string glyph, Action invoke)
        {
            var item = new MenuFlyoutItem { Text = text, Icon = new FontIcon { Glyph = glyph } };
            item.Click += (_, _) => invoke();
            overflowMenu.Items.Add(item);
        }
        AddCommand(L.Tr("排行榜"), "\uE8CB", onOpenRankings);
        AddCommand(L.Tr("图片反搜"), "\uE722", onOpenReverseSearch);
        more.Flyout = overflowMenu;
        toolsRow.Children.Add(rankings);
        toolsRow.Children.Add(reverse);
        toolsRow.Children.Add(more);
        more.Visibility = Visibility.Collapsed;
        var scopeButtons = new List<RadioButton>();
        page.SizeChanged += (_, e) =>
        {
            var compact = e.NewSize.Width < 300 * CoverLayoutHelper.TextScaleFactor();
            rankings.Visibility = reverse.Visibility = compact ? Visibility.Collapsed : Visibility.Visible;
            more.Visibility = compact ? Visibility.Visible : Visibility.Collapsed;
            var padding = compact ? 6 : 10;
            foreach (var option in scopeButtons) option.Padding = new Thickness(padding, 6, padding, 6);
        };
        page.SetScrollingBody(ParkKit.SerifHeader(titleText, 28), toolsRow, rootScroll);

        // Preserve native single-selection and keyboard behavior without the radio indicator.
        RadioButton Choice(string label, bool selected, bool domain, Action select)
        {
            var option = new RadioButton
            {
                Style = (Style)Application.Current.Resources["DefaultToggleButtonStyle"],
                Content = new TextBlock
                {
                    Text = label, FontFamily = ParkTheme.SansFont, FontSize = 14,
                    FontWeight = selected ? FontWeights.SemiBold : FontWeights.Normal,
                    TextLineBounds = TextLineBounds.Tight, TextWrapping = TextWrapping.Wrap,
                    TextAlignment = TextAlignment.Center,
                    VerticalAlignment = VerticalAlignment.Center,
                },
                HorizontalContentAlignment = HorizontalAlignment.Center,
                VerticalContentAlignment = VerticalAlignment.Center,
                MinWidth = 0, MinHeight = 34, Padding = new Thickness(12, 6, 12, 6),
                CornerRadius = new CornerRadius(17), BorderThickness = new Thickness(0),
                Background = domain ? c.ContainerHigh : ParkTheme.Brush(Microsoft.UI.Colors.Transparent),
                Foreground = domain ? c.OnSurfaceVariant : c.OnSurface,
                IsChecked = selected,
            };
            option.Resources["ToggleButtonBackgroundPointerOver"] = c.ContainerHighestPointerOver;
            option.Resources["ToggleButtonBackgroundPressed"] = c.ContainerHighestPressed;
            option.Resources["ToggleButtonBackgroundChecked"] = domain ? c.SecondaryContainer : c.Card;
            option.Resources["ToggleButtonBackgroundCheckedPointerOver"] = domain ? c.SecondaryContainerPointerOver : c.CardPointerOver;
            option.Resources["ToggleButtonBackgroundCheckedPressed"] = domain ? c.SecondaryContainerPressed : c.CardPressed;
            foreach (var state in new[] { "Checked", "CheckedPointerOver", "CheckedPressed" })
                option.Resources["ToggleButtonForeground" + state] = domain ? c.OnSecondaryContainer : c.OnSurface;

            Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(option, label);
            // Returning to a retained page restores that page's choices.
            option.Loaded += (_, _) => option.IsChecked = selected;
            if (!selected) option.Checked += (_, _) => select();
            return option;
        }

        Border ScopeGroup(string name, (string Key, string Label)[] choices, string current, Action<string> apply)
        {
            var options = new FlowWrapPanel { HorizontalSpacing = 3, VerticalSpacing = 4 };
            Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(options, name);
            foreach (var (key, label) in choices)
            {
                var option = Choice(label, key == current, domain: false, () =>
                {
                    apply(key);
                    onSelectDomain(null);
                });
                Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(option, $"{name} · {label}");
                scopeButtons.Add(option);
                options.Children.Add(option);
            }
            return new Border { Background = c.ContainerHigh, Padding = new Thickness(4), CornerRadius = new CornerRadius(22), Child = options };
        }
        // 范围筛选决定首页列出哪些分区，不筛选单个分区内的作品。
        if (activeDomain is null)
        {
            var filterBar = new FlowWrapPanel { HorizontalSpacing = 12, VerticalSpacing = 8 };
            filterBar.Children.Add(ScopeGroup(L.Tr("内容范围"),
                [("all", L.Tr("全部")), ("twoD", L.Tr("二次元")), ("threeD", L.Tr("三次元"))],
                AppSettings.Instance.HomeDimension, key => AppSettings.Instance.HomeDimension = key));
            filterBar.Children.Add(ScopeGroup(L.Tr("媒体类型"),
                [("all", L.Tr("全部")), ("image", L.Tr("图片")), ("video", L.Tr("视频")), ("voice", L.Tr("音声")), ("other", L.Tr("其他"))],
                AppSettings.Instance.HomeMedia, key => AppSettings.Instance.HomeMedia = key));
            if (AppSettings.Instance.HomeDimension != "all" || AppSettings.Instance.HomeMedia != "all")
            {
                var reset = ParkKit.TonalButton(L.Tr("重置"), onClick: () =>
                {
                    AppSettings.Instance.HomeDimension = AppSettings.Instance.HomeMedia = "all";
                    onSelectDomain(null);
                });
                reset.Content = new TextBlock { Text = L.Tr("重置"), TextLineBounds = TextLineBounds.Tight };
                reset.Margin = new Thickness(0, 4, 0, 4);
                reset.CornerRadius = new CornerRadius(17);
                filterBar.Children.Add(reset);
            }
            contentStack.Children.Add(filterBar);
        }

        var domainStripScroll = new HorizontalShelfScroller(L.Tr("分类"), compact: true);
        var domainRow = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
        void AddDomain(string? key, string label)
        {
            var tab = Choice(label, key == activeDomain, domain: true, () => onSelectDomain(key));
            domainRow.Children.Add(tab);
            if (key is not null && key == activeDomain)
            {
                // Reveal a domain reached from the sidebar, but preserve later manual scrolling.
                void Reveal(object sender, RoutedEventArgs args)
                {
                    tab.Loaded -= Reveal;
                    tab.StartBringIntoView(new BringIntoViewOptions { AnimationDesired = false });
                }
                tab.Loaded += Reveal;
            }
        }
        AddDomain(null, L.Tr("全部"));

        var domainOrder = AppSettings.Instance.DomainOrder;
        var visibleDomains = FilterDomains(domainOrder, AppSettings.Instance.HomeDimension, AppSettings.Instance.HomeMedia);
        // 侧栏可以直达首页筛选范围外的分区，仍需显示当前选中的胶囊。
        foreach (var dom in domainOrder)
            if (dom == activeDomain || visibleDomains.Contains(dom))
                AddDomain(dom, L.DomainDisplayName(dom));
        domainStripScroll.ShelfContent = domainRow;
        contentStack.Children.Add(new Border
        {
            BorderBrush = c.OutlineVariant, BorderThickness = new Thickness(0, 0, 0, 1),
            Padding = new Thickness(0, 0, 0, 10), Child = domainStripScroll,
        });
        if (activeDomain != null)
        {
            var search = new AutoSuggestBox
            {
                Header = L.Tr("搜索") + " · " + L.DomainDisplayName(activeDomain) + " (Ctrl+F)",
                QueryIcon = new SymbolIcon(Symbol.Find),
                HorizontalAlignment = HorizontalAlignment.Stretch,
                MaxWidth = 640,
            };
            page.Tag = new MainWindow.LocalSearchPage(() => search.Focus(FocusState.Keyboard));
            SearchSuggestions.Attach(search, category: activeDomain);
            search.QuerySubmitted += (_, query) =>
            {
                if (SearchSuggestions.OpenSelection(search, query)) return;
                onDomainSearch(query.QueryText?.Trim()??"", activeDomain);
            };
            contentStack.Children.Add(search);
        }

        // 4. Continue Reading / Watching Shelf (from real SQLite History)
        var continueHost = new StackPanel { Spacing = 10 };
        contentStack.Children.Add(continueHost);

        // 5. Domain-Grouped Source Shelves
        var interests = AppSettings.Instance.HomeCategories;
        var targetDomains = activeDomain is not null ? [activeDomain] :
            visibleDomains.Where(d => interests.Count == 0 || interests.Contains(d)).ToList();
        var registry = AppHost.Instance.Sources.AllSources;
        var historyScope = PublicContract.Categories.All(targetDomains.Contains) ? null :
            new HistoryDomainScope(targetDomains, registry.ToDictionary(s => s.Key, s => s.Manifest.Category));
        BindContinueShelf(continueHost, callbacks, historyScope, () => onOpenHistory(historyScope), titles);
        var allSources = registry
            .Where(s => s.Enabled && !s.Manifest.Capabilities.MetadataOnly && !s.Manifest.Capabilities.RankingOnly && !s.Manifest.Capabilities.ReverseSearch)
            .ToList();

        var anyRendered = false;
        foreach (var dom in targetDomains)
        {
            var domSources = allSources.Where(s => s.Manifest.Category == dom).ToList();
            var catalogs = registry.Where(s => s.Enabled && s.Manifest.OffersReference(dom)).ToList();
            if (domSources.Count == 0 && catalogs.Count == 0) continue;
            anyRendered = true;

            var sectionBox = new StackPanel { Spacing = 12 };
            var secHeader = new Grid { BorderBrush = c.OutlineVariant, BorderThickness = new Thickness(0, 0, 0, 1), Padding = new Thickness(0, 0, 0, 8) };
            secHeader.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            secHeader.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            secHeader.Children.Add(new TextBlock
            {
                Text = L.DomainDisplayName(dom),
                FontFamily = ParkTheme.SansFont,
                VerticalAlignment = VerticalAlignment.Center,
                FontSize = 20,
                FontWeight = FontWeights.SemiBold,
                Foreground = c.OnSurface,
            });

            if (activeDomain is null)
            {
                var capturedDom = dom;
                var enterBtn = ParkKit.TonalButton($"{L.Tr("进入域")} ({domSources.Count})", onClick: () => onSelectDomain(capturedDom));
                enterBtn.Background = ParkTheme.Brush(Windows.UI.Color.FromArgb(0, 0, 0, 0));
                Grid.SetColumn(enterBtn, 1);
                secHeader.Children.Add(enterBtn);
            }
            sectionBox.Children.Add(secHeader);

            if (domSources.Count != 0)
            {
                var prefs = AppSettings.Instance;
                var siteKeys = domSources.Select(s => s.Key).ToHashSet(StringComparer.Ordinal);
                var sites = new StackPanel { Spacing = 8 };
                var error = new TextBlock { TextWrapping = TextWrapping.Wrap, Visibility = Visibility.Collapsed };
                sectionBox.Children.Add(error);
                if (activeDomain is null && domSources.Count > 1)
                {
                    var siteTools = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
                    var choice = new ComboBox { DisplayMemberPath = "Manifest.Name", ItemsSource = domSources, SelectedIndex = 0 };
                    Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(choice, L.Tr("选择展示站点"));
                    var expand = new CheckBox { Content = L.Tr("展开"), IsChecked = prefs.IsDomainExpanded(dom) };
                    choice.SelectionChanged += async (_, _) =>
                    {
                        if (choice.SelectedItem is not InstalledSourceRecord selected) return;
                        var ordered = AppHost.Instance.Sources.AllSources.Select(s => s.Key).ToList();
                        int first = ordered.FindIndex(siteKeys.Contains);
                        if (first < 0 || first == ordered.IndexOf(selected.Key)) return;
                        ordered.Remove(selected.Key);
                        ordered.Insert(first, selected.Key);
                        try { await AppHost.Instance.Sources.SaveOrderAsync(ordered); error.Visibility = Visibility.Collapsed; DrawSites(refreshOrder: true); }
                        catch { error.Text = L.Tr("保存失败，请重试"); error.Visibility = Visibility.Visible; }
                    };
                    expand.Click += (_, _) => { prefs.ExpandDomain(dom, expand.IsChecked == true); DrawSites(); };
                    siteTools.Children.Add(choice);
                    siteTools.Children.Add(expand);
                    siteTools.HorizontalAlignment = HorizontalAlignment.Left;
                    sectionBox.Children.Add(siteTools);
                }
                sectionBox.Children.Add(sites);
                void DrawSites(bool refreshOrder = false)
                {
                    if (refreshOrder)
                        domSources = AppHost.Instance.Sources.AllSources.Where(s => siteKeys.Contains(s.Key)).ToList();
                    sites.Children.Clear();
                    var ordered = domSources;
                    foreach (var src in activeDomain is null && !prefs.IsDomainExpanded(dom) ? ordered.Take(1) : ordered)
                    {
                        var siteLine = new Grid { ColumnSpacing = 8 };
                        siteLine.ColumnDefinitions.Add(new() { Width = new GridLength(1, GridUnitType.Star) });
                        siteLine.ColumnDefinitions.Add(new() { Width = GridLength.Auto });
                        var tile = new Button
                        {
                            Content = new TextBlock { Text = src.Manifest.Name, FontSize = 16, FontWeight = FontWeights.SemiBold, TextWrapping = TextWrapping.Wrap },
                            Background = ParkTheme.Brush(Windows.UI.Color.FromArgb(0, 0, 0, 0)),
                            BorderThickness = new Thickness(0), Padding = new Thickness(0, 4, 0, 4),
                        };
                        tile.Click += (_, _) => onOpenSource(src, null);
                        siteLine.Children.Add(tile);
                        siteLine.ColumnDefinitions.Add(new() { Width = GridLength.Auto });
                        var visit = ParkKit.TonalButton(L.Tr("进入"), "\uE76C", onClick: () => onOpenSource(src, null));
                        visit.Background = tile.Background;
                        Grid.SetColumn(visit, 2);
                        siteLine.Children.Add(visit);
                        sites.Children.Add(siteLine);
                        var menu = new MenuFlyout();
                        menu.Items.Add(PluginSettings.MenuItem(tile, src));
                        SiteAccountDialog.Attach(menu, tile, src);
                        tile.ContextFlyout = menu;
                        if (src.Manifest.Capabilities.Search && onSearchSource != null)
                        {
                            var searchSite = new MenuFlyoutItem { Text = L.Tr("在此站点搜索") };
                            searchSite.Click += (_, _) => onSearchSource(src);
                            menu.Items.Add(searchSite);
                        }
                        if (!src.Manifest.Capabilities.Feed) continue;
                        var works = new ContentControl { HorizontalContentAlignment = HorizontalAlignment.Stretch };
                        sites.Children.Add(works);
                        var toggle = new MenuFlyoutItem();
                        var visibility = ParkKit.CompactIconButton("\uE7B3", "");
                        Grid.SetColumn(visibility, 1);
                        siteLine.Children.Add(visibility);
                        void ApplyVisibility()
                        {
                            bool visible = prefs.ShowsHomeWorks(src.Key);
                            toggle.Text = L.Tr(visible ? "隐藏该站点的作品并停止自动加载" : "显示该站点的作品并自动加载");
                            ((FontIcon)visibility.Content).Glyph = visible ? "\uE7B3" : "\uED1A";
                            ToolTipService.SetToolTip(visibility, toggle.Text);
                            Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(visibility, toggle.Text);
                            works.Content = visible && !prefs.DataSavingMode ? DiscoveryFeed.Create(src.Key, callbacks, titles, reloadShelves, () => onOpenSource(src, null)) : null;
                        }
                        void ToggleVisibility()
                        {
                            prefs.ShowHomeWorks(src.Key, !prefs.ShowsHomeWorks(src.Key));
                            ApplyVisibility();
                        }
                        visibility.Click += (_, _) => ToggleVisibility();
                        toggle.Click += (_, _) => ToggleVisibility();
                        menu.Items.Insert(0, toggle);
                        ApplyVisibility();
                    }
                }
                DrawSites();
            }
            if (catalogs.Count > 0)
            {
                var panel = new StackPanel { Spacing = 8 };
                var search = new AutoSuggestBox
                {
                    PlaceholderText = L.Tr(dom == "jav" ? "搜索番号、作品名或演员" : "搜索作品名、标签或作者"),
                    QueryIcon = new SymbolIcon(Symbol.Find),
                };
                search.QuerySubmitted += (_, args) =>
                {
                    var term = args.QueryText.Trim();
                    if (term.Length > 0) onReferenceSearch(term, dom);
                };
                panel.Children.Add(search);
                foreach (var source in catalogs)
                    panel.Children.Add(ParkKit.TonalButton(source.Manifest.Name, onClick: () => onOpenSource(source, dom)));
                sectionBox.Children.Add(new Expander { Header = L.Tr("作品资料"), Content = panel });
            }
            contentStack.Children.Add(sectionBox);
        }

        if (!anyRendered)
        {
            contentStack.Children.Add(ParkKit.EmptyState(
                "\uE721",
                L.Tr("没有结果"),
                L.Tr("可切换分类，或通过站点入口浏览和搜索")));
        }

        rootScroll.Content = contentStack;
        return page;
    }

    public static FrameworkElement CreateSourceBrowseView(
        string sourceKey,
        string? initialKeyword,
        WorkNavigationCallbacks callbacks,
        MainWindow window,
        JsonObject? initialFilters = null, string? link = null, WorkPage? initialPage = null, string? category = null,
        bool focusSearch = false, string? initialFeed = null, JsonObject? directoryPreset = null,
        bool? initialListLayout = null, bool forceDirectory = false, string? directoryLabel = null)
    {
        var c = ParkTheme.Current;
        var rec = AppHost.Instance.Sources.GetSource(sourceKey);
        if (rec is null)
            return ParkKit.EmptyState("\uE783", L.Tr("内容不存在"), sourceKey);

        var canBrowseAuthors = rec.Manifest.Capabilities is { SearchAuthors: true, SearchLink: true, ResolveContentLink: true };
        var authorView = canBrowseAuthors && link is not null;
        AuthorDirectoryPage? profile = null;
        var pageGrid = new Grid { Padding = new Thickness(24, 18, 24, 18), RowSpacing = 14 };
        pageGrid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        pageGrid.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });

        // Top source header + in-source search + layout toggle
        var topGrid = new Grid { ColumnSpacing = 12 };
        topGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        topGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(280) });
        topGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

        var brandStack = new Grid { ColumnSpacing = 10, VerticalAlignment = VerticalAlignment.Center };
        brandStack.ColumnDefinitions.Add(new() { Width = GridLength.Auto });
        brandStack.ColumnDefinitions.Add(new() { Width = new GridLength(1, GridUnitType.Star) });
        var avatarColor = ParkTheme.SourceBrush(rec.Manifest.Color, c.Primary);
        brandStack.Children.Add(new Border
        {
            Width = 34,
            Height = 34,
            CornerRadius = new CornerRadius(8),
            Background = avatarColor,
            Child = new TextBlock
            {
                Text = rec.Manifest.Name[..1].ToUpperInvariant(),
                FontWeight = FontWeights.SemiBold,
                Foreground = new SolidColorBrush(Windows.UI.Color.FromArgb(255, 255, 255, 255)),
                HorizontalAlignment = HorizontalAlignment.Center,
                VerticalAlignment = VerticalAlignment.Center,
            },
        });
        var nameCol = new StackPanel { Spacing = 4 };
        nameCol.Children.Add(new TextBlock
        {
            Text = rec.Manifest.Name, FontSize = 26, FontWeight = FontWeights.SemiBold,
            Foreground = c.OnSurface, TextWrapping = TextWrapping.Wrap,
        });
        if (!string.IsNullOrEmpty(rec.Manifest.Description))
        {
            nameCol.Children.Add(new TextBlock
            {
                Text = L.TranslatePlugin(rec.Manifest.I18n, rec.Manifest.Description),
                TextTrimming = TextTrimming.CharacterEllipsis,
                MaxLines = 2,
                TextWrapping = TextWrapping.Wrap,
                FontSize = 12,
                Foreground = c.OnSurfaceVariant,
            });
        }
        var directoryTitle = new TextBlock
        {
            Foreground = c.OnSurfaceVariant, TextTrimming = TextTrimming.CharacterEllipsis, MaxLines = 1,
        };
        nameCol.Children.Add(directoryTitle);
        Grid.SetColumn(nameCol, 1);
        brandStack.Children.Add(nameCol);
        topGrid.Children.Add(brandStack);

        var layoutOverride = initialListLayout;
        var defaultListLayout = rec.Manifest.BrowseLayout == "list" ||
            rec.Manifest.BrowseLayout != "grid" && rec.Manifest.Type is "novel" or "article";
        var isListLayout = layoutOverride ?? defaultListLayout;
        var reference = rec.Manifest.Capabilities.MetadataOnly || rec.Manifest.Capabilities.RankingOnly && rec.Manifest.Capabilities.MetadataDetail;
        var currentKeyword = initialKeyword ?? string.Empty;
        var currentFeed = initialFeed ?? rec.Manifest.OpeningFeed(AppSettings.Instance.HomePreferLatest);
        var currentPage = 0;
        var searching = focusSearch || link is not null || !string.IsNullOrWhiteSpace(currentKeyword) || initialFilters?.Count > 0;
        string? currentCursor = null;
        FeedDefinition? ActiveFeed() => searching ? null : rec.Manifest.Feeds.FirstOrDefault(feed => feed.Key == currentFeed);
        bool HasDirectory() => SourceDirectoryView.Fields(ActiveFeed()).Count > 0;
        var directoryOpen = HasDirectory() && (forceDirectory || directoryPreset == null && ActiveFeed()?.DirectoryFirst == true);

        string FilterScope() => new JsonArray(sourceKey, searching ? null : currentFeed).ToJsonString();
        IReadOnlyList<CommonDimension> Dimensions() =>
            CommonDimension.Read(rec.Manifest.RawManifest, searching, currentFeed);
        IReadOnlyList<FilterOptionDef>? FilterDefinitions() => searching ? rec.Manifest.SearchFilters
            : rec.Manifest.Feeds.FirstOrDefault(f => f.Key == currentFeed)?.Options;
        var settings = AppSettings.Instance;
        // Do not replay a previously saved category as an invisible condition, or persist a password.
        void RetainPreferences(JsonObject values)
        {
            var allowed = (FilterDefinitions() ?? []).Where(f => !f.Sensitive).Select(f => f.Key).ToHashSet();
            allowed.ExceptWith(SourceDirectoryView.Fields(ActiveFeed()).Select(f => f.Key));
            foreach (var key in values.Select(pair => pair.Key).Where(key => !allowed.Contains(key)).ToArray())
                values.Remove(key);
        }
        bool verifyPreset = directoryPreset != null;
        JsonObject LoadPreset()
        {
            var saved = settings.RememberedFilters(FilterScope())?.DeepClone() as JsonObject ?? new JsonObject();
            if (saved["filters"] is JsonObject values)
            {
                RetainPreferences(values);
                foreach (var option in FilterDefinitions() ?? []) option.RestoreSelection(values);
            }
            verifyPreset = saved["filters"] is JsonObject { Count: > 0 };
            saved["common"] = CommonDimension.Restore(Dimensions(), saved["common"] as JsonObject);
            return saved;
        }
        // 作者作品仅由插件返回的栏目地址限定，不能带入此前的关键词筛选或日期范围。
        var preset = directoryPreset?.DeepClone() as JsonObject ?? (initialPage == null && !authorView ? LoadPreset() : new JsonObject());
        if (initialFilters is { Count: > 0 })
        {
            preset = (JsonObject)preset.DeepClone();
            var filters = preset["filters"] as JsonObject;
            if (filters is null) preset["filters"] = filters = new JsonObject();
            foreach (var pair in initialFilters) filters[pair.Key] = pair.Value?.DeepClone();
        }
        int requestGeneration = 0;
        bool pageLoading = false;
        CancellationTokenSource? pageRequest = null;
        CancellationTokenSource? randomRequest = null;
        CancellationTokenSource? linkRequest = null;
        bool completedFirstPage = false;
        Task<bool> Review(SiteVerification uri, CancellationToken ct) => SiteReview.ShowAsync(pageGrid, window, uri, ct);

        var searchBox = new AutoSuggestBox
        {
            Text = currentKeyword,
            PlaceholderText = L.Tr("在此站点搜索"),
            DisplayMemberPath = "Label",
            QueryIcon = new SymbolIcon(Symbol.Find),
            VerticalAlignment = VerticalAlignment.Center,
            Visibility = link is null && (rec.Manifest.Capabilities.Search || reference && rec.Manifest.Capabilities.MetadataSearch) ? Visibility.Visible : Visibility.Collapsed,
        };
        Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(searchBox, searchBox.PlaceholderText);
        SearchSuggestions.Attach(searchBox, site: rec, review: Review);
        // The prompt describes an empty field. A draft may exist before its first submission.
        Border? searchPrompt = null;
        Border SearchPrompt(string? title = null)
        {
            var hint = L.Tr("请先输入搜索关键词");
            searchPrompt = ParkKit.EmptyState("\uE721", title ?? hint, title is null ? null : hint);
            searchPrompt.Visibility = string.IsNullOrWhiteSpace(searchBox.Text) ? Visibility.Visible : Visibility.Collapsed;
            return searchPrompt;
        }
        // A separate navigation entry keeps the directory selection and scroll anchor intact.
        void SearchWorks(bool focusInput)
        {
            var list = layoutOverride;
            window.NavigatePrimary(() =>
            {
                var destination = CreateSourceBrowseView(sourceKey, null, callbacks, window, category: category,
                    focusSearch: true, initialListLayout: list);
                // Only the explicit search command (Ctrl+F or magnifier) requests typing.
                if (focusInput)
                {
                    focusInput = false;
                    void FocusOnce(object sender, RoutedEventArgs args)
                    {
                        destination.Loaded -= FocusOnce;
                        if (window.OwnsActivePage(destination) && destination.Tag is MainWindow.LocalSearchPage local)
                            local.Focus();
                    }
                    destination.Loaded += FocusOnce;
                }
                return destination;
            }, true, pageGrid);
        }
        var searchWorks = ParkKit.TonalButton(L.Tr("搜索作品"), "\uE721", onClick: () => SearchWorks(false));
        searchWorks.HorizontalAlignment = HorizontalAlignment.Right;
        var searchTools=new Grid{ColumnSpacing=4,Visibility=searchBox.Visibility};
        searchTools.Children.Add(searchWorks);
        searchTools.ColumnDefinitions.Add(new(){Width=new GridLength(1,GridUnitType.Star)});
        searchTools.ColumnDefinitions.Add(new(){Width=GridLength.Auto});searchTools.Children.Add(searchBox);
        var recent=new Button {Content=new SymbolIcon(Symbol.Clock)};
        Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(recent,L.Tr("最近搜索"));
        ToolTipService.SetToolTip(recent,L.Tr("最近搜索"));
        recent.Click+=(_,_)=>window.NavigatePrimary(()=>new ScrollViewer {Content=new ScopedSearchHistory(window,null,"",false,sourceKey)
            {Padding=new Thickness(24)}},true,pageGrid);
        Grid.SetColumn(recent,1);searchTools.Children.Add(recent);Grid.SetColumn(searchTools,1);topGrid.Children.Add(searchTools);

        var layoutTools = new FlowWrapPanel { HorizontalSpacing = 6, VerticalSpacing = 6 };
        var showCards = ParkKit.TonalButton(L.Tr("网格"), "\uF0E2");
        var showList = ParkKit.TonalButton(L.Tr("列表"), "\uE8FD");
        showCards.CornerRadius = showList.CornerRadius = new CornerRadius(18);
        var columnsButton = ParkKit.TonalButton(L.Tr("每行封面数"), "\uECA5");
        var columnsMenu = new MenuFlyout();
        columnsButton.Flyout = columnsMenu;
        layoutTools.Children.Add(showCards);
        layoutTools.Children.Add(showList);
        layoutTools.Children.Add(columnsButton);
        Grid.SetRow(layoutTools, 2);
        Grid.SetColumnSpan(layoutTools, 3);
        var titles = new DiscoveryTitles();
        if (reference) layoutTools.Children.Clear();
        layoutTools.Children.Add(titles.Controls);
        topGrid.Children.Add(layoutTools);
        void UpdateLayoutButton()
        {
            ParkKit.SetTonalButtonSelection(showCards, !isListLayout);
            ParkKit.SetTonalButtonSelection(showList, isListLayout);
            columnsButton.Visibility = isListLayout ? Visibility.Collapsed : Visibility.Visible;
        }
        UpdateLayoutButton();
        topGrid.RowDefinitions.Add(new() { Height = GridLength.Auto });
        topGrid.RowDefinitions.Add(new() { Height = GridLength.Auto });
        topGrid.RowDefinitions.Add(new() { Height = GridLength.Auto });
        layoutTools.Margin = new Thickness(0, 12, 0, 0);
        topGrid.SizeChanged += (_, args) =>
        {
            var hasSearch = searchTools.Visibility == Visibility.Visible;
            var stackSearch = hasSearch && args.NewSize.Width < 660 * CoverLayoutHelper.TextScaleFactor();
            topGrid.ColumnDefinitions[1].Width = new GridLength(hasSearch && !stackSearch ? 280 : 0);
            searchTools.Margin = new Thickness(0, stackSearch ? 10 : 0, 0, 0);
            Grid.SetRow(searchTools, stackSearch ? 1 : 0);
            Grid.SetColumn(searchTools, stackSearch ? 0 : 1);
            Grid.SetColumnSpan(searchTools, stackSearch ? 3 : 1);
        };

        // Feed tabs strip
        var feedStrip = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
        var feeds = new HorizontalShelfScroller(shelfName: rec.Manifest.Name) { ShelfContent = feedStrip };
        var feedLine = new Border
        {
            BorderBrush = c.OutlineVariant, BorderThickness = new Thickness(0, 0, 0, 1),
            Padding = new Thickness(0, 0, 0, 10), Child = feeds,
        };
        var header = new SourceHeader(pageGrid, rec.Manifest.Name, brandStack, topGrid, feedLine, searchBox, focusSearch);
        if (searchTools.Visibility == Visibility.Visible || rec.Manifest.Feeds.Any(f => f.DirectoryOption is not null))
            pageGrid.Tag = new MainWindow.LocalSearchPage(header.FocusSearch, () => header.SearchAvailable);

        // Content stage
        var resultsScroll = new ContentControl { HorizontalContentAlignment = HorizontalAlignment.Stretch, VerticalContentAlignment = VerticalAlignment.Stretch };
        Grid.SetRow(resultsScroll, 1);
        pageGrid.Children.Add(resultsScroll);
        HorizontalStrip.ForwardVerticalWheel(feeds, () => InfiniteScrollHelper.FindScrollViewer(resultsScroll));

        var cachedItems = new List<WorkItem>();
        var hasNextPage = false;

        string? nextPageError = null;
        ListViewBase? currentGrid = null;
        Action? reflowCards = null;
        InfiniteScrollHelper? paging = null;
        var seen = new HashSet<string>(StringComparer.Ordinal);
        var cursors = new HashSet<string>(StringComparer.Ordinal);
        double? lockedAspect = null;
        int emptyPages = 0;
        StackPanel? footerPanel = null;
        SourceError? nextVerification = null;

        string? displayed = null;
        string Identity() => new JsonArray(currentFeed, currentKeyword, searching, link, preset.DeepClone(), settings.Incognito).ToJsonString();
        bool retryFirst = false;
        int? failedJump = null;
        var jump = ParkKit.TonalButton(L.Tr("跳转指定页"));
        int? activeJump = null;
        int Anchor() => currentGrid?.ItemsPanelRoot switch
        {
            ItemsWrapGrid panel => panel.FirstVisibleIndex,
            ItemsStackPanel panel => panel.FirstVisibleIndex,
            _ => -1
        };
        void ResetPage()
        {
            currentPage = 0;
            completedFirstPage = false;
            hasNextPage = false;
            currentCursor = null;
            cachedItems.Clear();
            seen.Clear();
            cursors.Clear();
            emptyPages = 0;
            lockedAspect = null;
            currentGrid = null;
            reflowCards = null;
            paging = null;
            footerPanel = null;
            displayed = null;
            retryFirst = false;
        }
        var snapshots = new Dictionary<string, Action>();
        var recentFeeds = new LinkedList<string>();
        void SaveTab()
        {
            if (settings.Incognito) { snapshots.Clear(); recentFeeds.Clear(); return; }
            if (searching || directoryOpen || !completedFirstPage || displayed != Identity() || currentFeed is null || nextVerification is not null) return;
            var key = currentFeed;
            var (term, search, filters, anchor) = (currentKeyword, searching, preset.DeepClone(), Anchor());
            var caption = directoryLabel;
            var (items, cursorSet, page, cursor, more) = (cachedItems.ToArray(), cursors.ToArray(), currentPage, currentCursor, hasNextPage);
            var (aspect, empty, saved) = (lockedAspect, emptyPages, DateTimeOffset.UtcNow);
            var error = nextPageError;
            var first = retryFirst;
            var savedJump = failedJump;
            recentFeeds.Remove(key);
            recentFeeds.AddLast(key);
            if (recentFeeds.Count > 8) { snapshots.Remove(recentFeeds.First!.Value); recentFeeds.RemoveFirst(); }
            snapshots[key] = () => {
                ++requestGeneration;
                pageRequest?.Cancel();
                activeJump = null;
                failedJump = savedJump;
                ParkKit.SetTonalButtonLabel(jump, L.Tr("跳转指定页"));
                pageLoading = false;
                ResetPage();
                currentKeyword = searchBox.Text = term;
                searching = search;
                directoryOpen = false;
                directoryLabel = caption;
                preset = (JsonObject)filters.DeepClone();
                verifyPreset = false;
                RebuildFeedTabs();
                if (DateTimeOffset.UtcNow - saved > TimeSpan.FromMinutes(15)) { _ = LoadPageAsync(false); return; }
                cachedItems.AddRange(items);
                seen.UnionWith(items.Select(item => item.Uid));
                cursors.UnionWith(cursorSet);
                currentPage = page;
                currentCursor = cursor;
                hasNextPage = more;
                lockedAspect = aspect;
                emptyPages = empty;
                completedFirstPage = true;
                displayed = Identity();
                nextVerification = null;
                nextPageError = error;
                retryFirst = first;
                RenderItems();
                RestoreAnchor(anchor);
            };
        }

        static bool MatchesDate(WorkItem work, JsonObject preset)
        {
            var from = preset["start"]?.ToString();
            var to = preset["end"]?.ToString();
            if (from is null && to is null) return true;
            if (!DateTimeOffset.TryParse(work.Uploaded, out var date)) return false;
            var day = date.LocalDateTime.ToString("yyyy-MM-dd", System.Globalization.CultureInfo.InvariantCulture);
            return (from is null || string.CompareOrdinal(day, from) >= 0) &&
                   (to is null || string.CompareOrdinal(day, to) <= 0);
        }

        void UpdateFooter()
        {
            if (footerPanel is null) return;
            footerPanel.Children.Clear();
            if (!hasNextPage && !retryFirst && !pageLoading)
            {
                footerPanel.Visibility = Visibility.Collapsed;
                return;
            }
            footerPanel.Visibility = Visibility.Visible;
            if (pageLoading)
            {
                footerPanel.Children.Add(new ProgressRing { IsActive = true, Width = 28, Height = 28 });
                return;
            }
            if (nextPageError is not null)
                footerPanel.Children.Add(new TextBlock { Text = nextPageError, TextWrapping = TextWrapping.Wrap });
            var manual = nextPageError is not null || retryFirst || failedJump.HasValue || LocalActive() || emptyPages >= 4;
            if (!manual)
            {
                footerPanel.Children.Add(new ProgressRing { IsActive = true, Width = 28, Height = 28 });
            }
            else
            {
                var moreBtn = VerificationView.Action(nextVerification, verified => LoadPageAsync(!retryFirst, verified, target: failedJump))
                    ?? ParkKit.TonalButton(L.Tr(nextPageError is null ? "继续加载" : "重试"), "\uE74B", onClick: () => { emptyPages = 0; _ = LoadPageAsync(append: !retryFirst, target: failedJump); });
                moreBtn.HorizontalAlignment = HorizontalAlignment.Center;
                footerPanel.Children.Add(moreBtn);
            }
        }

        bool showBlocked = false, hidePreviews = false;
        string form = "all", language = "all";
        bool Visible(WorkItem item) => Matches(item, preset, showBlocked, hidePreviews, form, language);
        static bool Matches(WorkItem item, JsonObject preset, bool showBlocked, bool hidePreviews, string form, string language)
        {
            var raw = item.RawJson;
            if (!MatchesDate(item, preset) || (!showBlocked && AppHost.Instance.CurrentBlockEngine.IsBlocked(item))) return false;
            if (hidePreviews && (raw["previewOnly"]?.ToString() == "true" ||
                raw["media"] is JsonArray { Count: > 0 } media && media.All(m => m is JsonObject o && o["previewOnly"]?.ToString() == "true"))) return false;
            return VoiceDirectoryView.Matches(form, raw["voiceMediaForm"]?.ToString(), false)
                && VoiceDirectoryView.Matches(language, raw["voiceLanguageStatus"]?.ToString(), true);
        }

        bool openingClip = false;
        async void OpenClip(WorkItem item, bool background)
        {
            if (background || item.MediaKind != "video") { callbacks.OpenWork(item, background); return; }
            if (openingClip || !window.OwnsActivePage(pageGrid)) return;
            var query = (JsonObject)preset.DeepClone();
            var (feed, term, url, search) = (currentFeed, currentKeyword, link, searching);
            var (blocked, previews, format, lang) = (showBlocked, hidePreviews, form, language);
            var sources = AppHost.Instance.Sources;
            var generation = requestGeneration;
            bool Include(WorkItem row) => Matches(row, query, blocked, previews, format, lang);
            Task<WorkPage> Load(int number, string? cursor, CancellationToken ct) => url != null
                ? sources.SearchLinkAsync(sourceKey, url, number, cursor, ct)
                : search ? sources.SearchSourceAsync(sourceKey, term, number, cursor, query["filters"] as JsonObject,
                    ct, category: category, common: query["common"] as JsonObject)
                : sources.FetchFeedAsync(sourceKey, feed, number, cursor, query["filters"] as JsonObject,
                    ct, common: query["common"] as JsonObject);
            var rows = cachedItems.Where(row => row.MediaKind == "video" && Include(row)).ToList();
            if (!rows.Any(row => row.Uid == item.Uid)) return;
            var queue = new ShortVideoQueue(rows, currentPage, currentCursor, hasNextPage, cursors, Include,
                Load, row => callbacks.OpenWork(row, false));
            var detail = ShortVideoQueue.Detail(item);
            var episode = detail.EffectiveChapters[0];
            openingClip = true;
            try
            {
                var progress = await AppHost.Instance.Library.GetChapterProgressAsync(item.Source, item.Id);
                if (generation != requestGeneration || !window.OwnsActivePage(pageGrid)) return;
                var position = MediaPlayerView.ResumePosition(progress.GetValueOrDefault(episode.Id));
                window.NavigatePrimary(() => MediaPlayerView.CreateMediaPlayerView(detail, episode.Id, episode.Title,
                    position, window, clips: queue), recordHistory: true, returnView: pageGrid);
            }
            catch (Exception)
            {
                if (window.OwnsActivePage(pageGrid)) window.ShowToast(L.Tr("加载失败"), severity: InfoBarSeverity.Error);
            }
            finally { openingClip = false; }
        }
        var cardActions = rec.Manifest is { Category: "shortvideo", Capabilities.Videos: true }
            ? callbacks with { OpenWork = OpenClip } : callbacks;

        bool LocalActive() => form != "all" || language != "all" || hidePreviews;
        void ClearLocal()
        {
            form = language = "all";
            hidePreviews = false;
            RebuildFeedTabs();
            RenderItems();
        }
        void RenderItems(IReadOnlyList<WorkItem>? preview = null)
        {
            if (directoryOpen) return;
            var visible = (preview ?? cachedItems).Where(Visible).ToList();
            if (preview != null && visible.Count == 0) return;
            if (visible.Count == 0 && (!hasNextPage || cachedItems.Count > 0 && LocalActive()))
            {
                currentGrid = null;
                paging = null;
                if (LocalActive() && cachedItems.Count > 0)
                {
                    var empty = new StackPanel { Spacing = 12 };
                    empty.Children.Add(ParkKit.EmptyState("\uE721", L.Tr("已加载的作品中没有符合条件的结果。"),
                        rec.Manifest.Name, ParkKit.TonalButton(L.Tr("清除本组"), onClick: ClearLocal)));
                    empty.Children.Add(footerPanel = new StackPanel { Spacing = 8 });
                    UpdateFooter();
                    resultsScroll.Content = new ScrollViewer { Content = empty };
                }
                else resultsScroll.Content = ParkKit.EmptyState("\uE721", L.Tr("没有结果"), rec.Manifest.Name);
                return;
            }

            ListViewBase view = reference || isListLayout ? new ListView() : new GridView();
            currentGrid = view;
            view.SelectionMode = ListViewSelectionMode.None;
            view.Padding = new Thickness(0, 4, 0, 20);
            // Keep the item as the data context. WinUI restores Content during recycling.
            view.ItemTemplate = (DataTemplate)Microsoft.UI.Xaml.Markup.XamlReader.Load("""
                <DataTemplate xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation">
                    <Border HorizontalAlignment="Stretch"/>
                </DataTemplate>
                """);
            view.ContainerContentChanging += BindItem;
            void BindItem(ListViewBase sender, ContainerContentChangingEventArgs args)
            {
                var box = args.ItemContainer;
                if (box.ContentTemplateRoot is not Border host)
                {
                    if (!args.InRecycleQueue && args.Phase == 0) args.RegisterUpdateCallback(BindItem);
                    return;
                }
                if (args.InRecycleQueue) { host.Child = null; return; }
                if (args.Item is not WorkItem work) return;
                box.Padding = new Thickness(0);
                box.Margin = new Thickness(4);
                box.HorizontalContentAlignment = HorizontalAlignment.Stretch;
                host.Child = reference ? titles.Reference(work.Title, () => callbacks.OpenWork(work, false))
                    : view is ListView ? WorkCardBuilder.CreateListRow(work, cardActions, bindTitle: titles.Bind)
                    : WorkCardBuilder.CreateCard(work, cardActions, width: double.NaN, aspectRatio: lockedAspect, bindTitle: titles.Bind);
                args.Handled = true;
            }
            void Reflow()
            {
                if (view.ItemsPanelRoot is not ItemsWrapGrid panel || view.ActualWidth < 100) return;
                var available = view.ActualWidth - 18;
                var aspect = lockedAspect ?? CoverLayoutHelper.DefaultAspect(rec.Manifest.Type, rec.Manifest.Category);
                var columns = CoverLayoutHelper.ComputeGridColumns(available, aspect);
                panel.ItemWidth = Math.Floor(available / columns);
            }
            reflowCards = Reflow;
            view.SizeChanged += (_, _) => Reflow();
            view.Loaded += (_, _) => Reflow();
            view.Footer = footerPanel = new StackPanel { Spacing = 10, Margin = new Thickness(0, 10, 0, 10) };
            UpdateFooter();
            foreach (var item in visible) view.Items.Add(item);
            resultsScroll.Content = view;
            paging = new InfiniteScrollHelper(view,
                () => currentGrid == view && window.IsActiveWindow && hasNextPage && !pageLoading &&
                      nextPageError == null && emptyPages < 4,
                () => LoadPageAsync(true));
        }

        void ShowPage(WorkPage page, int number, bool append = false, bool previewed = false)
        {
            displayed = Identity();
            currentPage = number;
            completedFirstPage = true;
            currentCursor = page.Cursor;
            hasNextPage = page.HasNext && (string.IsNullOrEmpty(currentCursor) || cursors.Add(currentCursor));
            if (page.HasNext && !hasNextPage)
            {
                nextPageError = L.Tr("分页链接重复，请重试重新加载。");
                retryFirst = true;
            }
            var added = page.Sections.SelectMany(section => section.Items).Concat(page.Items)
                .Where(item => seen.Add(item.Uid)).ToList();
            cachedItems.AddRange(added);
            if (layoutOverride is null && cachedItems.Count == added.Count)
            {
                var list = defaultListLayout || added.Count > 0 && added.All(item => item.MediaKind == "novel");
                if (list != isListLayout)
                {
                    isListLayout = list;
                    header.SetLayout(list);
                    UpdateLayoutButton();
                    append = false;
                }
            }
            var visible = added.Where(Visible).ToList();
            emptyPages = visible.Count > 0 ? 0 : emptyPages + 1;
            if (visible.Count > 0)
                lockedAspect ??= CoverLayoutHelper.ComputeBatchAspect(visible, rec.Manifest.Type, rec.Manifest.Category);
            // Keep the first visible cards and scroll position only if the final result agrees.
            if (previewed && currentGrid != null && currentGrid.Items.Count <= visible.Count &&
                currentGrid.Items.Cast<WorkItem>().Zip(visible).All(pair =>
                    JsonNode.DeepEquals(pair.First.RawJson, pair.Second.RawJson)) &&
                (currentGrid is ListView) == (reference || isListLayout))
            {
                foreach (var item in visible.Skip(currentGrid.Items.Count)) currentGrid.Items.Add(item);
            }
            else if (append && currentGrid != null)
            {
                foreach (var item in visible) currentGrid.Items.Add(item);
                UpdateFooter();
            }
            else RenderItems();
            paging?.NotifyPageLoaded(visible.Count);
        }

        async Task LoadPageAsync(bool append, SiteVerification? resume = null,
            (int Page, string? Cursor)? retryPage = null, int? target = null, bool refresh = false)
        {
            if (append && pageLoading) return;
            pageRequest?.Cancel();
            if (directoryOpen && ActiveFeed() is { } feed)
            {
                ++requestGeneration;
                pageLoading = false;
                ResetPage();
                completedFirstPage = true;
                var saved = preset["filters"] as JsonObject ?? new JsonObject();
                resultsScroll.Content = SourceDirectoryView.Create(rec, feed, saved, (values, caption) =>
                {
                    if (!pageGrid.IsLoaded || feed.Key != currentFeed || !directoryOpen) return;
                    var next = (JsonObject)preset.DeepClone();
                    next["filters"] = values;
                    var list = layoutOverride;
                    window.NavigatePrimary(() => CreateSourceBrowseView(sourceKey, null, callbacks, window, category: category,
                        initialFeed: feed.Key, directoryPreset: next, initialListLayout: list, directoryLabel: caption), true, pageGrid);
                });
                return;
            }
            using var request = new CancellationTokenSource();
            pageRequest = request;
            pageLoading = true;
            var generation = ++requestGeneration;
            failedJump = null;
            activeJump = target;
            ParkKit.SetTonalButtonLabel(jump, L.Tr(target.HasValue ? "取消" : "跳转指定页"));
            var identity = Identity();
            var continueJump = target > currentPage && currentPage > 0 && displayed == identity &&
                hasNextPage && nextPageError == null && !retryPage.HasValue && !retryFirst;
            var requestedPage = retryPage?.Page ?? (append || continueJump ? currentPage + 1 : 1);
            var requestedCursor = retryPage?.Cursor ?? (append || continueJump ? currentCursor : null);
            nextPageError = null;
            nextVerification = null;
            var keep = !append && displayed == Identity() && cachedItems.Count > 0;
            bool previewed = false;
            retryFirst = false;
            if (!append && !keep)
            {
                ResetPage();
                resultsScroll.Content = ParkKit.PageLoading();
            }

            else UpdateFooter();
            try
            {
                if (authorView && profile is null)
                {
                    // 先让插件确定默认栏目，再固定当前链接，避免后续翻页落入别的作品类型。
                    var directory = await AppHost.Instance.Sources.SearchAuthorsAsync(
                        sourceKey, null, 1, link, request.Token, Review);
                    if (request.IsCancellationRequested || generation != requestGeneration) return;
                    profile = directory;
                    link = directory.Selected;
                    identity = Identity();
                    brandStack.Children.Clear();
                    brandStack.ColumnDefinitions.Clear();
                    brandStack.Children.Add(AuthorDirectoryView.Identity(rec.Manifest, directory.Items[0]));
                    RebuildFeedTabs();
                }
                if (!searching && !rec.Manifest.Capabilities.Feed)
                {
                    resultsScroll.Content = rec.Manifest.Capabilities.Subscription
                        ? ParkKit.EmptyState("\uE8F1", L.Tr("订阅"), rec.Manifest.Name,
                            ParkKit.PrimaryButton(L.Tr("订阅目标"), onClick: window.OpenSubscriptionSettings))
                        : SearchPrompt(reference ? L.Tr("搜索作品资料") : null);
                    completedFirstPage = true;
                    return;
                }
                if (!searching && settings.DataSavingLevel == "super")
                {
                    resultsScroll.Content = SearchPrompt(L.Tr("超级省流"));
                    completedFirstPage = true;
                    return;
                }
                if (verifyPreset && link == null && !append && preset["filters"] is JsonObject restored)
                {
                    FilterOptionDef? invalid;
                    try
                    {
                        invalid = await SourceDirectoryView.InvalidSelectionAsync(sourceKey, searching ? null : currentFeed,
                            currentKeyword, FilterDefinitions() ?? [], restored, request.Token);
                    }
                    catch (Exception) when (!request.IsCancellationRequested)
                    {
                        if (generation == requestGeneration)
                            resultsScroll.Content = ParkKit.EmptyState("\uE783", L.Tr("站点加载失败，请重试"), rec.Manifest.Name,
                                ParkKit.TonalButton(L.Tr("筛选"), onClick: () => _ = EditFiltersAsync()));
                        return;
                    }
                    if (request.IsCancellationRequested || generation != requestGeneration) return;
                    if (invalid != null)
                    {
                        var isDirectory = SourceDirectoryView.Fields(ActiveFeed()).Contains(invalid);
                        resultsScroll.Content = ParkKit.EmptyState("\uE783", L.Tr("已失效的选项"),
                            L.TranslatePlugin(rec.Manifest.I18n, invalid.Label),
                            ParkKit.TonalButton(L.Tr(isDirectory ? "目录" : "筛选"), onClick: () =>
                            {
                                if (isDirectory) { directoryOpen = true; RebuildFeedTabs(); _ = LoadPageAsync(false); }
                                else _ = EditFiltersAsync();
                            }));
                        return;
                    }
                    verifyPreset = false;
                }
                var crossed = new HashSet<string>(StringComparer.Ordinal);
                if (continueJump) crossed.UnionWith(cursors);
                if (target.HasValue && !string.IsNullOrEmpty(requestedCursor)) crossed.Add(requestedCursor);
                void Preview(WorkPage batch)
                {
                    if (request.IsCancellationRequested || generation != requestGeneration || !pageGrid.IsLoaded ||
                        identity != Identity() || keep || target.HasValue || append || rec.Manifest.Category == "shortvideo") return;
                    RenderItems(batch.Items.DistinctBy(item => item.Uid).ToArray());
                    previewed = currentGrid != null;
                }
                Task<WorkPage> ReadFeed()
                {
                    var options = preset["filters"] as JsonObject;
                    var common = preset["common"] as JsonObject;
                    if (options is { Count: 0 }) options = null;
                    if (requestedPage == 1 && requestedCursor == null && !target.HasValue && resume == null &&
                        options == null && common is not { Count: > 0 })
                        return DiscoveryFeed.FirstPageAsync(sourceKey, currentFeed, refresh || keep, Preview, request.Token);
                    return AppHost.Instance.Sources.FetchFeedAsync(sourceKey, currentFeed, requestedPage, requestedCursor,
                        options, request.Token, resume, common, firstBatch: target.HasValue ? null : Preview);
                }
                WorkPage page;
                while (true)
                {
                    page = link is not null ? await AppHost.Instance.Sources.SearchLinkAsync(sourceKey, link, requestedPage, requestedCursor, request.Token, resume: resume) : searching
                        ? await AppHost.Instance.Sources.SearchSourceAsync(sourceKey, currentKeyword, requestedPage, requestedCursor, preset["filters"] as JsonObject, request.Token, Review, category, resume, manualVerification: true, common: preset["common"] as JsonObject)
                        : await ReadFeed();
                    if (generation != requestGeneration || request.IsCancellationRequested) return;
                    if (!target.HasValue || !page.HasNext) break;
                    if (!string.IsNullOrEmpty(page.Cursor) && crossed.Contains(page.Cursor))
                    {
                        ShowFailure(L.Tr("分页链接重复，请重试重新加载。"), rec.Manifest.Name);
                        return;
                    }
                    if (requestedPage >= target.Value) break;
                    if (!string.IsNullOrEmpty(page.Cursor)) crossed.Add(page.Cursor);
                    requestedCursor = page.Cursor;
                    requestedPage++;
                    resume = null;
                }

                if (!append && !previewed) ResetPage();
                cursors.UnionWith(crossed);
                if (retryPage.HasValue && !string.IsNullOrEmpty(requestedCursor)) cursors.Add(requestedCursor);
                ShowPage(page, requestedPage, append, previewed);
            }
            catch (Exception) when (request.IsCancellationRequested) { }
            catch (SourceError se)
            {
                var message = se.Verification != null ? L.Tr("站点验证暂未完成") : (se.Code, se.Status) switch
                {
                    ("HTTP", 401) => L.Tr("这个站点需要登录后才能浏览"),
                    ("HTTP", 403) => L.Tr("访问受限，请在原站检查权限"),
                    ("HTTP", 404) => L.Tr("内容不存在或已被删除"),
                    _ => L.TranslatePlugin(rec.Manifest.I18n, se.RawMessage, se.Params),
                };
                ShowFailure(message, rec.Manifest.Name, se);
            }
            catch (Exception)
            {
                ShowFailure(L.Tr("站点加载失败，请重试"), rec.Manifest.Name);
            }
            finally
            {
                if (pageRequest == request) pageRequest = null;
                if (generation == requestGeneration)
                {
                    activeJump = null;
                    ParkKit.SetTonalButtonLabel(jump, L.Tr("跳转指定页"));
                    pageLoading = false;
                    UpdateFooter();
                }
            }

            void ShowFailure(string message, string detail, SourceError? failure = null)
            {
                if (generation != requestGeneration) return;
                failedJump = target;
                var denied = failure?.Status is 401 or 403 or 404 or 423 ||
                    failure?.Code is "LOGIN_REQUIRED" or "AUTH" or "ACCESS_DENIED" or "FORBIDDEN" or "CONFIRM_REQUIRED" or "CLOUDFLARE";
                if (denied)
                {
                    snapshots.Clear();
                    recentFeeds.Clear();
                    ResetPage();
                }
                if (!denied && (append || keep || previewed))
                {
                    retryFirst = !append;
                    nextPageError = message;
                    nextVerification = failure?.Verification != null ? failure : null;
                    if (footerPanel is not null) UpdateFooter();
                    else RenderItems();
                    return;
                }
                // 访问受限时清空旧结果，但验证完成后只能恢复原页，不能拿翻页凭据请求首页。
                var retry = VerificationView.Action(failure, verified =>
                    generation == requestGeneration && identity == Identity()
                        ? LoadPageAsync(false, verified, (requestedPage, requestedCursor), target)
                        : Task.CompletedTask)
                    ?? ParkKit.PrimaryButton(L.Tr("重试"), "\uE72C", () => _ = LoadPageAsync(false, target: target));
                resultsScroll.Content = ParkKit.EmptyState("\uE783", message, detail, retry);
            }
        }

        async Task EditFiltersAsync()
        {
            var scope = FilterScope();
            ContentDialog? filterDialog = null;
            Func<Task>? verifyFilter = null;
            var filters = preset["filters"]?.DeepClone() as JsonObject ?? new JsonObject();
            var fields = new StackPanel { Spacing = 8 };
            var definitions = FilterDefinitions();
            var categoryKeys = SourceDirectoryView.Fields(ActiveFeed()).Select(option => option.Key).ToHashSet();
            var blockedOptions = new HashSet<string>();
            Action? revalidate = null;
            string draftForm = form, draftLanguage = language;
            bool draftPreviews = hidePreviews, draftBlocked = showBlocked;
            fields.Children.Add(ParkKit.SerifHeader(L.Tr("当前结果"), 18));
            var local = new FlowWrapPanel { HorizontalSpacing = 8, VerticalSpacing = 6 };
            fields.Children.Add(local);
            if (rec.Manifest.Type == "voice")
            {
                var formField = VoiceDirectoryView.Filter(false, form, value => draftForm = value);
                var languageField = VoiceDirectoryView.Filter(true, language, value => draftLanguage = value);
                formField.Header = L.Tr("媒体类型");
                languageField.Header = L.Tr("语言");
                local.Children.Add(formField);
                local.Children.Add(languageField);
            }
            var blocked = new CheckBox { Content = L.Tr("显示已屏蔽内容"), IsChecked = showBlocked };
            blocked.Click += (_, _) => draftBlocked = blocked.IsChecked == true;
            local.Children.Add(blocked);
            if (rec.Manifest.Capabilities.PreviewContent)
            {
                var hide = new CheckBox { Content = L.Tr("隐藏预览内容"), IsChecked = hidePreviews };
                hide.Click += (_, _) => draftPreviews = hide.IsChecked == true;
                local.Children.Add(hide);
            }
            local.Children.Add(ParkKit.TonalButton(L.Tr("清除本组"), onClick: () =>
            {
                foreach (var picker in local.Children.OfType<ComboBox>()) picker.SelectedIndex = 0;
                foreach (var toggle in local.Children.OfType<CheckBox>()) toggle.IsChecked = false;
                draftPreviews = draftBlocked = false;
            }));
            fields.Children.Add(ParkKit.SerifHeader(L.Tr("站点条件"), 18));
            using var lifetime = new CancellationTokenSource();
            var controls = new Dictionary<string, Action>();
            Expander? activeChoices = null;
            var choicesCache = new Dictionary<string, (DateTimeOffset Until, IReadOnlyList<FeedChoice> Rows)>();
            void Changed(string key)
            {
                var pending = new Queue<string>();
                var affected = new HashSet<string>();
                pending.Enqueue(key);
                while (pending.TryDequeue(out var parent))
                    foreach (var child in definitions ?? [])
                        if (child.DependsOn?.Contains(parent) == true && affected.Add(child.Key))
                        {
                            filters.Remove(child.Key);
                            pending.Enqueue(child.Key);
                        }
                foreach (var child in affected)
                    if (controls.TryGetValue(child, out var refresh)) refresh();
            }
            foreach (var option in definitions ?? [])
            {
                if (categoryKeys.Contains(option.Key)) continue;
                var label = L.TranslatePlugin(rec.Manifest.I18n, option.Label);
                if (option.Type is "select" or "multi" || option.Dynamic)
                {
                    var binding = false;
                    var multi = option.Type == "multi";
                    var combo = multi ? null : new ComboBox { Header = label, HorizontalAlignment = HorizontalAlignment.Stretch };
                    var search = new TextBox { PlaceholderText = L.Tr("在{category}中搜索").Replace("{category}", label) };
                    Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(search, search.PlaceholderText);
                    var holder = new StackPanel { Spacing = 8 };
                    fields.Children.Add(holder);
                    var list = multi ? new ListView { SelectionMode = ListViewSelectionMode.Multiple,
                        MaxHeight = 240, DisplayMemberPath = nameof(FeedChoice.Label) } : null;
                    Control picker = (Control?)list ?? combo!;
                    var retry = ParkKit.TonalButton(L.Tr("重试"));
                    Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(picker, label);
                    Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(retry, L.Tr("重试") + " · " + label);
                    retry.Visibility = Visibility.Collapsed;
                    var group = new Expander {
                        HorizontalAlignment = HorizontalAlignment.Stretch,
                        HorizontalContentAlignment = HorizontalAlignment.Stretch
                    };
                    var body = new StackPanel { Spacing = 8 };
                    body.Children.Add(search);
                    group.Content = body;
                    group.Expanding += (_, _) =>
                    {
                        if (activeChoices != null && activeChoices != group) activeChoices.IsExpanded = false;
                        activeChoices = group;
                    };
                    group.Collapsed += (_, _) =>
                    {
                        if (activeChoices == group) activeChoices = null;
                        search.Text = string.Empty;
                    };
                    search.KeyDown += (_, e) =>
                    {
                        if (e.Key == Windows.System.VirtualKey.Enter) e.Handled = true;
                        if (e.Key != Windows.System.VirtualKey.Escape) return;
                        e.Handled = true;
                        if (search.Text.Length > 0) search.Text = string.Empty;
                        else { group.IsExpanded = false; group.Focus(FocusState.Keyboard); }
                    };
                    var noMatch = new TextBlock { Text = L.Tr("没有结果"), Visibility = Visibility.Collapsed };
                    fields.Children.Add(retry);
                    var stale = new TextBlock { TextWrapping = TextWrapping.Wrap, Visibility = Visibility.Collapsed };
                    var discard = ParkKit.TonalButton(L.Tr("移除"));
                    discard.Visibility = Visibility.Collapsed;
                    fields.Children.Add(stale);
                    fields.Children.Add(discard);
                    void Validity(bool valid)
                    {
                        if (valid) blockedOptions.Remove(option.Key);
                        else blockedOptions.Add(option.Key);
                        revalidate?.Invoke();
                    }
                    CancellationTokenSource? pending = null;
                    FeedChoice[] choices = [];
                    IReadOnlyList<FeedChoice> originals = [];
                    JsonArray Selected() => filters[option.Key] as JsonArray ?? option.DefaultSelections ?? new JsonArray();
                    void UpdateGroup()
                    {
                        var summary = multi ? L.Tr("已选 {count}").Replace("{count}", Selected().Count.ToString())
                            : choices.FirstOrDefault(row => JsonNode.DeepEquals(row.Value,
                                filters[option.Key] ?? option.DefaultChoice))?.Label;
                        group.Header = string.IsNullOrEmpty(summary) ? label : label + " · " + summary;
                    }
                    void Inspect()
                    {
                        UpdateGroup();
                        var selected = multi ? Selected() : filters[option.Key] is JsonValue current
                            ? new JsonArray(current.DeepClone()) : new JsonArray();
                        var missing = selected.Where(v => !choices.Any(c => JsonNode.DeepEquals(c.Value, v))).ToList();
                        stale.Visibility = discard.Visibility = missing.Count == 0 ? Visibility.Collapsed : Visibility.Visible;
                        stale.Text = L.Tr("已失效的选项") + " · " + string.Join("、", missing);
                        Validity(missing.Count == 0);
                    }
                    discard.Click += (_, _) =>
                    {
                        if (multi) filters[option.Key] = new JsonArray(Selected().Where(v => choices.Any(c =>
                            JsonNode.DeepEquals(c.Value, v))).Select(v => v?.DeepClone()).ToArray());
                        else filters.Remove(option.Key);
                        Inspect();
                        Display();
                        Changed(option.Key);
                    };
                    void Display()
                    {
                        binding = true;
                        try
                        {
                            var term = search.Text.Trim();
                            var shown = choices.Where((c, index) => c.Label.Contains(term, StringComparison.CurrentCultureIgnoreCase)
                                || originals[index].Label.Contains(term, StringComparison.CurrentCultureIgnoreCase)).ToArray();
                            if (list != null)
                            {
                                var selected = Selected();
                                list.ItemsSource = shown;
                                foreach (var row in shown)
                                    if (selected.Any(v => JsonNode.DeepEquals(v, row.Value))) list.SelectedItems.Add(row);
                            }
                            else if (combo != null)
                            {
                                combo.DisplayMemberPath = nameof(FeedChoice.Label);
                                combo.ItemsSource = shown;
                                combo.SelectedItem = shown.FirstOrDefault(c =>
                                    JsonNode.DeepEquals(c.Value, filters[option.Key] ?? option.DefaultChoice));
                            }
                            picker.IsEnabled = shown.Length > 0;
                            noMatch.Visibility = term.Length > 0 && shown.Length == 0 ? Visibility.Visible : Visibility.Collapsed;
                        }
                        finally { binding = false; }
                    }
                    search.TextChanged += (_, _) => Display();
                    void Bind(IReadOnlyList<FeedChoice> values, Dictionary<(string, string), string>? labels = null)
                    {
                        originals = values;
                        choices = values.Select(c => c with {
                            Label = labels?.GetValueOrDefault((option.Key, c.Label))
                                ?? (option.Dynamic ? c.Label : L.TranslatePlugin(rec.Manifest.I18n, c.Label))
                        }).ToArray();
                        group.IsExpanded = false;
                        holder.Children.Clear();
                        body.Children.Remove(picker);
                        body.Children.Remove(noMatch);
                        if (choices.Length > 8)
                        {
                            if (combo != null) combo.Header = null;
                            body.Children.Add(noMatch);
                            body.Children.Add(picker);
                            holder.Children.Add(group);
                            UpdateGroup();
                        }
                        else
                        {
                            if (combo != null) combo.Header = label;
                            else holder.Children.Add(new TextBlock { Text = label });
                            holder.Children.Add(picker);
                        }
                        search.Text = string.Empty;
                        Display();
                    }
                    if (list != null) list.SelectionChanged += (_, args) =>
                    {
                        if (binding) return;
                        var selected = (JsonArray)Selected().DeepClone();
                        foreach (var row in args.RemovedItems.Cast<FeedChoice>())
                            for (var i = selected.Count - 1; i >= 0; i--)
                                if (JsonNode.DeepEquals(selected[i], row.Value)) selected.RemoveAt(i);
                        foreach (var row in args.AddedItems.Cast<FeedChoice>())
                            if (!selected.Any(v => JsonNode.DeepEquals(v, row.Value))) selected.Add(row.Value.DeepClone());
                        filters[option.Key] = selected;
                        Inspect();
                        Changed(option.Key);
                    };
                    SiteVerification? verification = null;
                    async Task RefreshAsync(SiteVerification? resume = null)
                    {
                        pending?.Cancel();
                        verification = null;
                        retry.Visibility = stale.Visibility = discard.Visibility = Visibility.Collapsed;
                        Validity(!filters.ContainsKey(option.Key) || filters[option.Key] is JsonArray { Count: 0 });
                        Bind([]);
                        var parents = SourceDirectoryView.Parents(option, definitions ?? [], filters);
                        if (parents == null || option.KeywordDependent && string.IsNullOrWhiteSpace(currentKeyword))
                        {
                            stale.Text = L.Tr("请先选择上级条件或输入关键词");
                            stale.Visibility = Visibility.Visible;
                            discard.Visibility = filters.ContainsKey(option.Key) ? Visibility.Visible : Visibility.Collapsed;
                            return;
                        }
                        if (!option.Dynamic) { Bind(option.Values); Inspect(); return; }
                        var query = new JsonObject { ["scope"] = searching ? "search" : "feed", ["filter"] = option.Key, ["values"] = parents };
                        if (!searching) query["feed"] = currentFeed;
                        else if (option.KeywordDependent)
                        {
                            if (string.IsNullOrWhiteSpace(currentKeyword)) return;
                            query["keyword"] = currentKeyword;
                        }
                        var identity = query.ToJsonString();
                        using var request = pending = CancellationTokenSource.CreateLinkedTokenSource(lifetime.Token);
                        try
                        {
                            if (!choicesCache.TryGetValue(identity, out var saved) || saved.Until <= DateTimeOffset.UtcNow)
                            {
                                var choices = await AppHost.Instance.Sources.FilterChoicesAsync(sourceKey, query, request.Token, resume);
                                if (request.IsCancellationRequested) return;
                                choicesCache[identity] = saved = (DateTimeOffset.UtcNow.AddMinutes(2), choices);
                            }
                            var labels = await DetailTagMenu.ReadChoicesAsync(sourceKey, saved.Rows.Select(row => (option.Key, row.Label)), request.Token);
                            if (request.IsCancellationRequested) return;
                            Bind(saved.Rows, labels);
                            Inspect();
                        }
                        catch (Exception) when (request.IsCancellationRequested) { }
                        catch (Exception ex)
                        {
                            verification = (ex as SourceError)?.Verification;
                            var action = L.Tr(verification == null ? "重试" : "去验证");
                            retry.Content = action;
                            Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(retry, action + " · " + label);
                            retry.Visibility = Visibility.Visible;
                        }
                        finally { if (pending == request) pending = null; }
                    }
                    if (combo != null) combo.SelectionChanged += (_, _) =>
                    {
                        if (binding || combo.SelectedItem is not FeedChoice selected) return;
                        filters[option.Key] = selected.Value.DeepClone();
                        Inspect();
                        Changed(option.Key);
                    };
                    retry.Click += (_, _) =>
                    {
                        if (verification is not { } grant) { _ = RefreshAsync(); return; }
                        // 先退出模态窗口再打开原站，保留未应用的筛选条件。
                        verifyFilter = async () =>
                        {
                            if (!pageGrid.IsLoaded || window.IsGated || window.HasVerification ||
                                !grant.CanOpen(rec.Key, rec.ScriptSha256, rec.Enabled, AppSettings.Instance.AdultConfirmed)) return;
                            using var visit = CancellationTokenSource.CreateLinkedTokenSource(lifetime.Token, grant.Session);
                            void Leave(object sender, RoutedEventArgs e) => visit.Cancel();
                            pageGrid.Unloaded += Leave;
                            try
                            {
                                if (!await VerificationView.OpenAsync(window, grant, visit) || visit.IsCancellationRequested ||
                                    !pageGrid.IsLoaded || scope != FilterScope() || verification != grant) return;
                                if (grant.CanResume) await RefreshAsync(grant);
                                else
                                {
                                    verification = null;
                                    retry.Content = L.Tr("重试");
                                    Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(retry, L.Tr("重试") + " · " + label);
                                }
                            }
                            finally { pageGrid.Unloaded -= Leave; }
                        };
                        filterDialog?.Hide();
                    };
                    controls[option.Key] = () => _ = RefreshAsync();
                }
                else if (option.Type == "number" && option.Minimum is double min && option.Maximum is double max && max > min && option.Step > 0)
                {
                    var culture = System.Globalization.CultureInfo.InvariantCulture;
                    var slider = new Slider { Minimum = min, Maximum = max, StepFrequency = option.Step, SmallChange = option.Step };
                    slider.Value = double.TryParse(filters[option.Key]?.ToString() ?? option.DefaultValue, culture, out var initial)
                        ? Math.Clamp(initial, min, max) : min;
                    var digits = option.Step.ToString(culture).Split('.').ElementAtOrDefault(1)?.Length ?? 0;
                    var heading = new Grid();
                    heading.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                    heading.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
                    heading.Children.Add(new TextBlock { Text = label });
                    var number = new TextBlock { Text = slider.Value.ToString($"F{digits}") };
                    Grid.SetColumn(number, 1);
                    heading.Children.Add(number);
                    Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(slider, label);
                    slider.ValueChanged += (_, args) => {
                        number.Text = args.NewValue.ToString($"F{digits}");
                        filters[option.Key] = Math.Round(args.NewValue, digits);
                        Changed(option.Key);
                    };
                    fields.Children.Add(heading);
                    fields.Children.Add(slider);
                }
                else if (option.Type == "number")
                {
                    var input = new NumberBox { Header = label, Minimum = option.Minimum ?? 0,
                        Maximum = option.Maximum ?? double.MaxValue, SmallChange = 1,
                        SpinButtonPlacementMode = NumberBoxSpinButtonPlacementMode.Compact };
                    if (double.TryParse(filters[option.Key]?.ToString() ?? option.DefaultValue,
                        System.Globalization.CultureInfo.InvariantCulture, out var initial) && initial != 0) input.Value = initial;
                    input.ValueChanged += (_, args) => {
                        if (double.IsNaN(args.NewValue)) filters.Remove(option.Key);
                        else filters[option.Key] = Math.Truncate(args.NewValue);
                        Changed(option.Key);
                    };
                    fields.Children.Add(input);
                }
                else if (option.Type == "switch")
                {
                    var toggle = new CheckBox
                    {
                        Content = label,
                        IsChecked = (filters[option.Key] ?? option.DefaultChoice) is JsonValue raw
                            && raw.TryGetValue<bool>(out var value) && value,
                    };
                    toggle.Click += (_, _) =>
                    {
                        filters[option.Key] = toggle.IsChecked == true;
                        Changed(option.Key);
                    };
                    fields.Children.Add(toggle);
                }
                else if (option.Sensitive)
                {
                    var input = new PasswordBox { Header = label, Password = filters[option.Key]?.ToString() ?? "" };
                    input.PasswordChanged += (_, _) =>
                    {
                        if (string.IsNullOrEmpty(input.Password)) filters.Remove(option.Key);
                        else filters[option.Key] = input.Password;
                        Changed(option.Key);
                    };
                    fields.Children.Add(input);
                }
                else if (option.Type == "text")
                {
                    var input = new TextBox { Header = label, Text = filters[option.Key]?.ToString() ?? option.DefaultValue };
                    input.TextChanged += (_, _) => { filters[option.Key] = input.Text; Changed(option.Key); };
                    fields.Children.Add(input);
                }
            }
            var common = new CommonFilterEditor(fields, Dimensions(), preset["common"] as JsonObject);
            CalendarDatePicker DateField(string key, string label)
            {
                var picker = new CalendarDatePicker { Header = L.Tr(label) };
                if (DateTimeOffset.TryParse(preset[key]?.ToString(), out var date)) picker.Date = date;
                fields.Children.Add(picker);
                return picker;
            }
            var from = DateField("start", "起始日期");
            var to = DateField("end", "结束日期");
            fields.Children.Add(ParkKit.TonalButton(L.Tr("清除日期"), onClick: () => { from.Date = null; to.Date = null; }));
            var remember = new CheckBox { Content = L.Tr("记住筛选项"), IsChecked = settings.RememberedFilters(scope) is not null };
            fields.Children.Add(remember);
            var dialog = filterDialog = new ContentDialog {
                Title = L.Tr("筛选"), XamlRoot = pageGrid.XamlRoot, RequestedTheme = pageGrid.ActualTheme,
                Content = new ScrollViewer { Content = fields },
                PrimaryButtonText = L.Tr("应用筛选"), SecondaryButtonText = L.Tr("清除全部筛选"), CloseButtonText = L.Tr("取消"),
                DefaultButton = ContentDialogButton.Primary,
            };
            void Validate() => dialog.IsPrimaryButtonEnabled = blockedOptions.Count == 0 && common.Valid &&
                (from.Date is null || to.Date is null || from.Date <= to.Date);
            revalidate = Validate;
            common.Changed += Validate;
            Validate();
            from.DateChanged += (_, _) => Validate();
            to.DateChanged += (_, _) => Validate();
            foreach (var refresh in controls.Values) refresh();
            ContentDialogResult response;
            try
            {
                do
                {
                    verifyFilter = null;
                    response = await dialog.ShowAsync();
                    if (verifyFilter == null) break;
                    await verifyFilter();
                    if (!pageGrid.IsLoaded || scope != FilterScope()) return;
                } while (true);
            }
            finally { lifetime.Cancel(); }
            if (response == ContentDialogResult.None || scope != FilterScope() || !pageGrid.IsLoaded) return;
            if (response == ContentDialogResult.Secondary)
            {
                draftForm = draftLanguage = "all";
                draftBlocked = draftPreviews = false;
                filters = preset["filters"]?.DeepClone() as JsonObject ?? new JsonObject();
                foreach (var key in filters.Select(entry => entry.Key).Where(key => !categoryKeys.Contains(key)).ToArray())
                    filters.Remove(key);
            }
            var remote = response == ContentDialogResult.Primary ? common.Value : new JsonObject();
            var changed = !JsonNode.DeepEquals(filters, preset["filters"] ?? new JsonObject()) ||
                !JsonNode.DeepEquals(remote, preset["common"] ?? new JsonObject());
            var anchor = Anchor();
            form = draftForm;
            language = draftLanguage;
            showBlocked = draftBlocked;
            hidePreviews = draftPreviews;
            preset = new JsonObject { ["filters"] = filters, ["common"] = remote };
            if (response == ContentDialogResult.Primary)
            {
                if (from.Date is { } start) preset["start"] = start.ToString("yyyy-MM-dd", System.Globalization.CultureInfo.InvariantCulture);
                if (to.Date is { } end) preset["end"] = end.ToString("yyyy-MM-dd", System.Globalization.CultureInfo.InvariantCulture);
            }
            if (response == ContentDialogResult.Primary)
            {
                var remembered = (JsonObject)preset.DeepClone();
                RetainPreferences(remembered["filters"]!.AsObject());
                settings.RememberFilters(scope, remember.IsChecked == true ? remembered : null);
            }
            header.Collapse();
            RebuildFeedTabs();
            // Fields visible in this dialog have just been validated. Recheck hidden directory choices on retry.
            verifyPreset = verifyPreset && categoryKeys.Any(key => filters.ContainsKey(key));
            if (changed || !completedFirstPage) await LoadPageAsync(false);
            else
            {
                displayed = Identity();
                RenderItems();
                RestoreAnchor(anchor);
            }
        }

        jump.Click += async (_, _) =>
        {
            if (activeJump.HasValue) { pageRequest?.Cancel(); return; }
            var number = new NumberBox { Minimum = 1, Maximum = int.MaxValue, Value = Math.Max(1, currentPage), Header = L.Tr("页码") };
            var dialog = new ContentDialog { Title = L.Tr("跳转指定页"), XamlRoot = pageGrid.XamlRoot, Content = number, RequestedTheme = pageGrid.ActualTheme,
                PrimaryButtonText = L.Tr("跳转"), CloseButtonText = L.Tr("取消") };
            number.ValueChanged += (_, _) => dialog.IsPrimaryButtonEnabled = double.IsFinite(number.Value) && number.Value == Math.Truncate(number.Value);
            var before = Identity();
            if (await dialog.ShowAsync() == ContentDialogResult.Primary && pageGrid.IsLoaded && before == Identity() &&
                number.Value >= 1 && number.Value <= int.MaxValue && number.Value == Math.Truncate(number.Value))
            {
                header.Collapse();
                await LoadPageAsync(false, target: (int)number.Value);
            }
        };

        void RebuildFeedTabs()
        {
            feedStrip.Children.Clear();
            var canSearch = searchTools.Visibility == Visibility.Visible;
            searchBox.Visibility = canSearch && !directoryOpen ? Visibility.Visible : Visibility.Collapsed;
            searchWorks.Visibility = canSearch && directoryOpen ? Visibility.Visible : Visibility.Collapsed;
            header.DirectorySearch = canSearch && directoryOpen ? () => SearchWorks(true) : null;
            var title = !searching && !directoryOpen && HasDirectory() ? directoryLabel ?? "" : "";
            directoryTitle.Text = title;
            directoryTitle.Visibility = title.Length == 0 ? Visibility.Collapsed : Visibility.Visible;
            ToolTipService.SetToolTip(directoryTitle, title);
            var hasList = searching || rec.Manifest.Capabilities.Feed || initialPage != null;
            layoutTools.Visibility = hasList && !directoryOpen ? Visibility.Visible : Visibility.Collapsed;
            if (profile is { } directory)
            {
                var author = directory.Items[0];
                feedLine.Visibility = Visibility.Visible;
                header.SetActions(true, true, false, isListLayout, $"{author.Name} · UID {author.Id}");
                foreach (var tab in directory.Tabs)
                {
                    var label = L.TranslatePlugin(rec.Manifest.I18n, tab.Label);
                    feedStrip.Children.Add(ParkKit.TabButton(label, tab.Url == link, () =>
                    {
                        if (tab.Url == link) return;
                        link = tab.Url;
                        RebuildFeedTabs();
                        // 非续页请求会取消旧请求并清掉上一栏的游标与去重集。
                        _ = LoadPageAsync(false);
                    }));
                }
                var original = ParkKit.TonalButton(L.Tr("打开原站"), "\uE8A7");
                original.Click += async (_, _) =>
                {
                    try
                    {
                        if (await Windows.System.Launcher.LaunchUriAsync(new Uri(author.Url))) return;
                    }
                    catch (Exception) { /* 系统未能启动浏览器，与返回 false 共用错误提示。 */ }
                    if (original.IsLoaded)
                        new Flyout { Content = new TextBlock { Text = L.Tr("无法打开原站") } }.ShowAt(original);
                };
                feedStrip.Children.Add(original);
                return;
            }
            feedLine.Visibility = hasList && link is null ? Visibility.Visible : Visibility.Collapsed;
            header.SetActions(hasList && !reference && !directoryOpen, feedLine.Visibility == Visibility.Visible,
                !directoryOpen, isListLayout, searching ? currentKeyword : title);
            if (!hasList || link is not null) return;
            if (canBrowseAuthors)
            {
                feedStrip.Children.Add(ParkKit.TonalButton(L.Tr("作者"), "\uE77B", onClick: () =>
                    window.NavigatePrimary(() => AuthorDirectoryView.Create(rec, window), true, pageGrid)));
            }
            if (!directoryOpen)
            {
                var keys = SourceDirectoryView.Fields(ActiveFeed()).Select(field => field.Key).ToHashSet();
                var count = (FilterDefinitions() ?? []).Count(field => !keys.Contains(field.Key)
                        && preset["filters"]?[field.Key] is { } value
                        && !JsonNode.DeepEquals(value, (JsonNode?)field.DefaultSelections ?? field.DefaultChoice)
                        && (value is not JsonArray items || items.Count > 0 || field.DefaultSelections?.Count > 0)
                        && (value.ToString().Length > 0 || field.DefaultValue.Length > 0))
                    + (preset["common"]?.AsObject().Count ?? 0) + (preset["start"] != null ? 1 : 0) + (preset["end"] != null ? 1 : 0)
                    + (showBlocked ? 1 : 0) + (hidePreviews ? 1 : 0) + (form != "all" ? 1 : 0) + (language != "all" ? 1 : 0);
                var caption = L.Tr("筛选") + (count > 0 ? $" · {count}" : "");
                feedStrip.Children.Add(ParkKit.TonalButton(caption, "\uE71C", onClick: () => _ = EditFiltersAsync()));
                ToolTipService.SetToolTip(header.Filter, caption);
                Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(header.Filter, caption);
                if (HasDirectory())
                    feedStrip.Children.Add(ParkKit.TonalButton(L.Tr("目录"), onClick: () =>
                    {
                        var id = currentFeed;
                        var saved = (JsonObject)preset.DeepClone();
                        var list = layoutOverride;
                        window.NavigatePrimary(() => CreateSourceBrowseView(sourceKey, null, callbacks, window, category: category,
                            initialFeed: id, directoryPreset: saved, initialListLayout: list, forceDirectory: true), true, pageGrid);
                    }));
                feedStrip.Children.Add(jump);
            }
            // 仅显示当前栏目或搜索选项支持的相册。
            if (rec.Manifest.Capabilities.Album && ActiveFeed()?.AlbumAvailable != false &&
                FilterDefinitions()?.Any(option => option.Values.Any(choice => !choice.AlbumAvailable &&
                    JsonNode.DeepEquals(choice.Value, preset["filters"]?[option.Key] ?? option.DefaultChoice))) != true)
            {
                feedStrip.Children.Add(ParkKit.TonalButton(
                    L.Tr("打开相册"), "\uE91B",
                    onClick: () => window.NavigatePrimary(
                        () => AlbumViews.Create(sourceKey, callbacks, window, searching ? new JsonObject {
                            ["search"] = new JsonObject { ["keyword"] = currentKeyword, ["filters"] = preset["filters"]?.DeepClone() ?? new JsonObject(),
                                ["common"] = preset["common"]?.DeepClone() ?? new JsonObject() }
                        } : new JsonObject {
                            ["feed"] = currentFeed ?? "latest",
                            ["options"] = preset["filters"]?.DeepClone() ?? new JsonObject(),
                            ["common"] = preset["common"]?.DeepClone() ?? new JsonObject()
                        }), recordHistory: true, returnView: pageGrid)));
            }
            if (rec.Manifest.Capabilities.Random)
            {
                var random = ParkKit.TonalButton(L.Tr("随机一部"));
                random.Click += async (_, _) =>
                {
                    randomRequest?.Cancel();
                    using var request = new CancellationTokenSource();
                    randomRequest = request;
                    random.IsEnabled = false;
                    try
                    {
                        var work = await AppHost.Instance.Sources.RandomWorkAsync(sourceKey, request.Token, Review);
                        if (!request.IsCancellationRequested) callbacks.OpenWork(work, false);
                    }
                    catch (Exception) when (request.IsCancellationRequested) { }
                    catch (Exception)
                    {
                        var notice = new Flyout { Content = new TextBlock { Text = L.Tr("站点加载失败，请重试") } };
                        if (random.IsLoaded) notice.ShowAt(random);
                    }
                    finally
                    {
                        if (randomRequest == request) randomRequest = null;
                        random.IsEnabled = true;
                    }
                };
                feedStrip.Children.Add(random);
            }
            var toolCount = feedStrip.Children.Count;
            if (toolCount > 0 && rec.Manifest.Feeds.Count > 0)
            {
                feedStrip.Children.Add(new Border
                {
                    Width = 1,
                    Height = 20,
                    Background = c.OutlineVariant,
                    VerticalAlignment = VerticalAlignment.Center,
                    Margin = new Thickness(4, 0, 4, 0),
                });
            }
            foreach (var f in rec.Manifest.Feeds)
            {
                var fKey = f.Key;
                var label = L.TranslatePlugin(rec.Manifest.I18n, f.Label);
                feedStrip.Children.Add(ParkKit.TabButton(
                    label,
                    selected: !searching && currentFeed == fKey,
                    onClick: () =>
                    {
                        header.Collapse();
                        bool switching = fKey != currentFeed;
                        if (switching) SaveTab();
                        currentFeed = fKey;
                        if (switching && !settings.Incognito && snapshots.Remove(fKey, out var restore))
                        {
                            recentFeeds.Remove(fKey);
                            restore();
                            return;
                        }
                        currentKeyword = string.Empty;
                        searchBox.Text = string.Empty;
                        searching = false;
                        directoryLabel = null;
                        directoryOpen = HasDirectory() && f.DirectoryFirst;
                        preset = LoadPreset();
                        RebuildFeedTabs();
                        _ = LoadPageAsync(append: false, refresh: !switching);
                    }));
            }
        }

        void RestoreAnchor(int anchor)
        {
            if (currentGrid is not { } view || anchor < 0 || anchor >= view.Items.Count) return;
            void Scroll()
            {
                if (currentGrid == view && view.IsLoaded && anchor < view.Items.Count)
                    view.ScrollIntoView(view.Items[anchor], ScrollIntoViewAlignment.Leading);
            }
            void Once(object sender, RoutedEventArgs args)
            {
                view.Loaded -= Once;
                view.DispatcherQueue.TryEnqueue(Scroll);
            }
            if (view.IsLoaded) view.DispatcherQueue.TryEnqueue(Scroll);
            else view.Loaded += Once;
        }

        header.Filter.Click += (_, _) => _ = EditFiltersAsync();
        columnsMenu.Opening += (_, _) =>
        {
            columnsMenu.Items.Clear();
            for (var i = 0; i <= 10; i++)
            {
                var count = i;
                var option = new MenuFlyoutItem
                {
                    Text = L.Tr("每行封面数") + " · " + (count == 0 ? L.Tr("自动") : count.ToString()),
                };
                if (settings.GridColumns == count)
                {
                    option.Background = c.SecondaryContainer;
                    option.Foreground = c.OnSecondaryContainer;
                }
                option.Click += (_, _) =>
                {
                    header.Collapse();
                    if (settings.GridColumns == count) return;
                    var anchor = Anchor();
                    settings.GridColumns = count;
                    if (currentGrid is not GridView) return;
                    reflowCards?.Invoke();
                    RestoreAnchor(anchor);
                };
                columnsMenu.Items.Add(option);
            }
        };

        void SwitchLayout(bool list)
        {
            header.Collapse();
            layoutOverride = list;
            if (list == isListLayout) return;
            var anchor = Anchor();
            isListLayout = list;
            header.SetLayout(list);
            UpdateLayoutButton();
            if (completedFirstPage && (cachedItems.Count > 0 || hasNextPage))
            {
                RenderItems();
                RestoreAnchor(anchor);
            }
        }
        header.Layout.Click += (_, _) => SwitchLayout(!isListLayout);
        showCards.Click += (_, _) => SwitchLayout(false);
        showList.Click += (_, _) => SwitchLayout(true);

        void SubmitSearch(string term)
        {
            header.Collapse();
            var previousScope = FilterScope();
            var oldKeyword = currentKeyword;
            currentKeyword = term;
            searchBox.Text = term;
            searching = !string.IsNullOrWhiteSpace(currentKeyword);
            if (searching || FilterScope() != previousScope) directoryLabel = null;
            directoryOpen = HasDirectory() && ActiveFeed()?.DirectoryFirst == true;
            if(searching && !settings.Incognito) _=RememberQuery(currentKeyword,settings.BeginPlaybackHistory());
            if (FilterScope() != previousScope) preset = LoadPreset();
            if (searching && oldKeyword != currentKeyword && preset["filters"] is JsonObject selected)
            {
                preset = (JsonObject)preset.DeepClone();
                selected = (JsonObject)preset["filters"]!;
                var reset = rec.Manifest.SearchFilters.Where(f => f.KeywordDependent).Select(f => f.Key).ToHashSet();
                while (rec.Manifest.SearchFilters.Any(f => f.DependsOn?.Any(reset.Contains) == true && reset.Add(f.Key))) { }
                foreach (var key in reset) selected.Remove(key);
            }
            RebuildFeedTabs();
            _ = LoadPageAsync(append: false);
        }
        searchBox.QuerySubmitted += async (_, e) =>
        {
            var term = (e.ChosenSuggestion as SearchSuggestionItem)?.Keyword ?? e.QueryText?.Trim() ?? string.Empty;
            linkRequest?.Cancel();
            if (!reference && rec.Manifest.Capabilities.ResolveContentLink &&
                Uri.TryCreate(term, UriKind.Absolute, out var uri) && uri.Scheme == "https" &&
                uri.UserInfo.Length == 0 && uri.IsDefaultPort && !term.Any(char.IsWhiteSpace))
            {
                using var request = new CancellationTokenSource();
                linkRequest = request;
                try
                {
                    var target = await AppHost.Instance.Sources.ResolveContentLinkAsync(
                        sourceKey, term, request.Token, Review, currentSiteOnly: true);
                    if (request.IsCancellationRequested) return;
                    if (target.Kind == "work")
                    {
                        var item = WorkItem.FromJson(sourceKey, new JsonObject { ["id"] = target.Target });
                        callbacks.OpenWork(item, false);
                        return;
                    }
                    if (canBrowseAuthors && target.Kind == "search")
                    {
                        window.OpenSource(sourceKey, link: target.Target, returnView: pageGrid);
                        return;
                    }
                }
                catch (Exception) when (request.IsCancellationRequested) { return; }
                catch (Exception)
                {
                    var notice = new Flyout { Content = new TextBlock { Text = L.Tr("站点加载失败，请重试") } };
                    if (searchBox.IsLoaded) notice.ShowAt(searchBox);
                    return;
                }
                finally { if (linkRequest == request) linkRequest = null; }
            }
            SubmitSearch(term);
        };
        // Clearing the field exits search. Editing a draft never resubmits it.
        var applied = new TextBlock { Foreground = c.OnSurfaceVariant, TextWrapping = TextWrapping.Wrap, Visibility = Visibility.Collapsed };
        nameCol.Children.Add(applied);
        searchBox.TextChanged += (_, e) =>
        {
            if (e.Reason == AutoSuggestionBoxTextChangeReason.UserInput) linkRequest?.Cancel();
            if (searchPrompt != null && ReferenceEquals(resultsScroll.Content, searchPrompt))
                searchPrompt.Visibility = string.IsNullOrWhiteSpace(searchBox.Text) ? Visibility.Visible : Visibility.Collapsed;
            if (e.Reason == AutoSuggestionBoxTextChangeReason.UserInput && searchBox.Text.Length == 0 && currentKeyword.Length > 0)
                SubmitSearch("");
            applied.Text = $"{L.Tr("搜索")} · {currentKeyword}";
            applied.Visibility = currentKeyword.Length > 0 && searchBox.Text.Trim() != currentKeyword
                ? Visibility.Visible : Visibility.Collapsed;
        };

        async Task RememberQuery(string term,AppSettings.PlaybackHistoryScope permission){
            try {await AppHost.Instance.Database.KeywordsAsync(["source",sourceKey],new Park.Native.Bindings.KeywordHistoryEdit.Remember(term),permission);}
            catch(Exception){if(pageGrid.IsLoaded&&settings.MaySavePlayback(permission))ToolTipService.SetToolTip(recent,L.Tr("保存失败，请重试"));}
        }
        RebuildFeedTabs();
        void Reactivate(object sender, WindowActivatedEventArgs args) => paging?.CheckTrigger();
        if (initialPage != null) ShowPage(initialPage, 1);
        pageGrid.Loaded += (_, _) =>
        {
            window.Activated += Reactivate;
            if (focusSearch)
            {
                focusSearch = false;
                completedFirstPage = true;
                resultsScroll.Content = SearchPrompt();
                return;
            }
            if (!completedFirstPage && !pageLoading) _ = LoadPageAsync(false);
        };
        pageGrid.Unloaded += (_, _) =>
        {
            window.Activated -= Reactivate;
            requestGeneration++;
            pageRequest?.Cancel();
            randomRequest?.Cancel();
            linkRequest?.Cancel();
            pageLoading = false;
        };
        return pageGrid;
    }

    public static FrameworkElement CreateAggregateSearchView(string initialKeyword, WorkNavigationCallbacks callbacks, MainWindow window, string? category = null, bool metadataOnly = false,bool remember=false)
    {
        var c = ParkTheme.Current;
        var scroll = new ScrollViewer { VerticalScrollBarVisibility = ScrollBarVisibility.Auto };
        var stack = new StackPanel { Spacing = 18, Padding = new Thickness(0, 0, 0, 36) };
        var searchPage = new WorkspacePage();
        var title = ParkKit.SerifHeader(string.IsNullOrWhiteSpace(initialKeyword) ? L.Tr("最近搜索") : $"{L.Tr("搜索")} · {initialKeyword}", 24);
        title.MaxLines = 2;
        title.TextTrimming = TextTrimming.CharacterEllipsis;
        ToolTipService.SetToolTip(title, title.Text);
        var headerTools = new FlowWrapPanel { HorizontalSpacing = 8, VerticalSpacing = 8 };
        if (!metadataOnly && !string.IsNullOrWhiteSpace(initialKeyword))
            headerTools.Children.Add(new ScopedSearchHistory(window, category, initialKeyword, remember));
        searchPage.SetScrollingBody(title, string.IsNullOrWhiteSpace(initialKeyword) ? null : headerTools, scroll);
        if (!metadataOnly && string.IsNullOrWhiteSpace(initialKeyword))
            stack.Children.Add(new ScopedSearchHistory(window, category, initialKeyword, remember));

        var resultsHost = new StackPanel { Spacing = 20 };
        stack.Children.Add(resultsHost);
        scroll.Content = stack;
        if (string.IsNullOrWhiteSpace(initialKeyword)) return searchPage;

        var titles = new DiscoveryTitles();
        headerTools.Children.Add(titles.Controls);
        var searchable = SearchSuggestions.Targets(category, metadataOnly);

        var slots = new SemaphoreSlim(4);
        var available = SearchSuggestions.Targets(category, metadataOnly, all: true);
        var retryScope = ParkKit.PrimaryButton(L.Tr("搜索"), "\uE721", onClick: () =>
        {
            if (SearchSuggestions.Targets(category, metadataOnly).Count > 0)
                window.SearchAcrossSources(initialKeyword, category, metadataOnly, returnView: searchPage);
        });
        retryScope.IsEnabled = searchable.Count > 0;
        var scopeEditor = SearchSuggestions.ExclusionControl(category, metadataOnly, n => retryScope.IsEnabled = n > 0);
        var scopeRow = new Grid { ColumnSpacing = 10 };
        scopeRow.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        scopeRow.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        scopeRow.Children.Add(scopeEditor);
        retryScope.VerticalAlignment = VerticalAlignment.Top;
        Grid.SetColumn(retryScope, 1);
        scopeRow.Children.Add(retryScope);
        resultsHost.Children.Add(scopeRow);
        if (searchable.Count == 0)
        {
            resultsHost.Children.Add(new TextBlock { Text = L.Tr(available.Count > 0
                ? "没有可参与本次聚合搜索的站点，请重新选择范围。" : "这个范围没有可搜索的站点"), TextWrapping = TextWrapping.Wrap });
            scopeEditor.IsExpanded = true;
        }
        // Reposition only the completed shelf. Other rows may own a live verification webview.
        var order = new List<(StackPanel Panel, int Rank, int Index)>();
        int firstGroup = resultsHost.Children.Count;
        foreach (var src in searchable)
        {
            var groupBox = new StackPanel { Spacing = 8 };
            var statusTitle = new TextBlock
            {
                Text = $"{src.Manifest.Name} · …",
                FontFamily = ParkTheme.SansFont,
                FontSize = 15,
                FontWeight = FontWeights.SemiBold,
                Foreground = c.OnSurface,
            };
            groupBox.Children.Add(statusTitle);
            var rowScroll = new HorizontalShelfScroller(shelfName: src.Manifest.Name);
            groupBox.Children.Add(rowScroll);
            var reviewHost = new Grid();
            groupBox.Children.Add(reviewHost);
            resultsHost.Children.Add(groupBox);
            int index = order.Count;
            order.Add((groupBox, 3, index));
            void Place(int rank)
            {
                var before = order.FindIndex(x => x.Panel == groupBox);
                order[before] = (groupBox, rank, index);
                order.Sort((a, b) => a.Rank == b.Rank ? a.Index.CompareTo(b.Index) : a.Rank.CompareTo(b.Rank));
                var after = order.FindIndex(x => x.Panel == groupBox);
                if (before == after) return;
                resultsHost.Children.RemoveAt(firstGroup + before);
                resultsHost.Children.Insert(firstGroup + after, groupBox);
            }

            CancellationTokenSource? pending = null;
            bool complete = false;
            async Task LoadAsync(SiteVerification? resume = null)
            {
                if (pending != null || complete || !groupBox.IsLoaded) return;
                using var request = new CancellationTokenSource();
                pending = request;
                statusTitle.Text = $"{src.Manifest.Name} · …";
                rowScroll.ShelfContent = null;
                try
                {
                    await slots.WaitAsync(request.Token);
                    IReadOnlyList<string> terms = [initialKeyword];
                    var pages = new List<(string Word, WorkPage Page)>();
                    try
                    {
                        if (AppSettings.Instance.AggregateExcluded.Contains(src.Key))
                        {
                            groupBox.Visibility = Visibility.Collapsed;
                            return;
                        }
                        var language = src.Manifest.RawManifest["language"]?.ToString();
                        if (!metadataOnly && AppSettings.Instance.AutoTranslateSearch && !AppSettings.Instance.Incognito
                            && !string.IsNullOrWhiteSpace(language) && AppHost.Instance.TextService is { } translator)
                        {
                            using var call = new Park.Native.Bindings.Request();
                            using var registration = request.Token.Register(call.Cancel);
                            terms = await Task.Run(() => translator.SearchTerms(initialKeyword, language, call), request.Token);
                        }
                        foreach (var word in terms)
                        {
                            request.Token.ThrowIfCancellationRequested();
                            try
                            {
                                var result = await AppHost.Instance.Sources.SearchSourceAsync(src.Key, word, ct: request.Token, category: category,
                                    review: (uri, token) => SiteReview.ShowAsync(reviewHost, window, uri, token),
                                    resume: word == initialKeyword ? resume : null, manualVerification: true);
                                pages.Add((word, result));
                            }
                            catch (Exception) when (pages.Count > 0 && !request.IsCancellationRequested) { break; }
                        }
                    }
                    finally { slots.Release(); }
                    request.Token.ThrowIfCancellationRequested();
                    int Rank(WorkItem item)
                    {
                        if (terms.Any(term => new[] { item.Id, item.WorkCode, item.Title }.Contains(term, StringComparer.OrdinalIgnoreCase))) return 0;
                        return terms.Any(term => item.Title.Contains(term, StringComparison.OrdinalIgnoreCase) ||
                            item.Tags.Any(tag => tag.Contains(term, StringComparison.OrdinalIgnoreCase))) ? 1 : 2;
                    }
                    var visible = pages.SelectMany(p => p.Page.Items.Concat(p.Page.Sections.SelectMany(section => section.Items)))
                        .DistinctBy(w => w.Uid).Where(w => !AppHost.Instance.CurrentBlockEngine.IsBlocked(w)).OrderBy(Rank).ToList();
                    statusTitle.Text = $"{src.Manifest.Name} ({visible.Count})";
                    var row = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 10 };
                    var aspect = CoverLayoutHelper.ComputeBatchAspect(visible, src.Manifest.Type, src.Manifest.Category);
                    foreach (var item in visible)
                        row.Children.Add(metadataOnly
                            ? titles.Reference(item.Title, () => callbacks.OpenWork(item, false))
                            : WorkCardBuilder.CreateCard(item, callbacks, width: CoverLayoutHelper.ComputeShelfCardWidth(rowScroll.ActualWidth, aspect), aspectRatio: aspect, bindTitle: titles.Bind));
                    foreach (var (word, result) in pages)
                        row.Children.Add(ParkKit.TonalButton(pages.Count == 1 ? L.Tr("全部") : $"{L.Tr("全部")} · {word}", onClick: () =>
                            window.OpenSource(src.Key, word, initialPage: result, category: category)));
                    rowScroll.ShelfContent = row;
                    complete = true;
                    Place(visible.Count == 0 ? 4 : Rank(visible[0]));
                }
                catch (Exception) when (request.IsCancellationRequested) { }
                catch (Exception error)
                {
                    // 等候用户操作期间已归还并发名额，重读只替换本组结果。
                    var verify = VerificationView.Action(error, LoadAsync);
                    statusTitle.Text = src.Manifest.Name + " · " + (verify == null ? L.Tr("站点加载失败，请重试") : L.Tr("站点验证暂未完成"));
                    rowScroll.ShelfContent = verify ?? ParkKit.TonalButton(L.Tr("重试"), onClick: () => _ = LoadAsync());
                }
                finally
                {
                    if (ReferenceEquals(pending, request))
                    {
                        pending = null;
                        reviewHost.Children.Clear();
                    }
                }
            }
            groupBox.Loaded += (_, _) => _ = LoadAsync();
            groupBox.Unloaded += (_, _) => { pending?.Cancel(); pending = null; reviewHost.Children.Clear(); };
        }

        return searchPage;
    }

    public static FrameworkElement CreateReverseSearchView(MainWindow host) => new ReverseImageSearchView(host);

    public static FrameworkElement CreateRankingsView(WorkNavigationCallbacks callbacks, MainWindow window, string? domain)
        => new RankingsView(window, domain);

    private static void BindContinueShelf(StackPanel host, WorkNavigationCallbacks callbacks, HistoryDomainScope? scope, Action openHistory, DiscoveryTitles titles)
    {
        var library = AppHost.Instance.Library;
        var queue = host.DispatcherQueue;
        IReadOnlyList<HistoryEntry>? history = null;
        int? focusAfterRemoval = null;
        var revision = 0;

        // 后退会复用原发现页。离开时停止监听，返回时补读期间发生的历史变更。
        host.Loaded += (_, _) =>
        {
            library.CollectionChanged += Changed;
            _ = RefreshAsync();
        };
        host.Unloaded += (_, _) =>
        {
            library.CollectionChanged -= Changed;
            revision++;
            focusAfterRemoval = null;
            history = null;
            host.Children.Clear();
        };

        void Changed(LibraryCollection collection)
        {
            if (collection == LibraryCollection.History)
                queue.TryEnqueue(() => { if (host.IsLoaded) _ = RefreshAsync(); });
        }

        async Task RefreshAsync()
        {
            var current = ++revision;
            IReadOnlyList<HistoryEntry> fresh;
            try
            {
                fresh = await library.GetHistoryAsync(limit: Math.Clamp((int)Math.Ceiling(host.ActualWidth / 152) + 4, 12, 48), scope: scope);
            }
            catch
            {
                if (current != revision || !host.IsLoaded) return;
                history = null;
                focusAfterRemoval = null;
                host.Children.Clear();
                host.Children.Add(ParkKit.TonalButton(L.Tr("历史") + " · " + L.Tr("重试"), onClick: () => _ = RefreshAsync()));
                return;
            }
            if (current != revision || !host.IsLoaded) return;
            var previous = history;
            history = fresh;
            var restoreFocus = focusAfterRemoval;
            focusAfterRemoval = null;
            // 播放进度写回时更新删除所需的快照，卡片未变就保留原来的横向滚动和焦点。
            if (previous != null && restoreFocus == null && previous.Count == history.Count &&
                previous.Zip(history).All(pair => pair.First.Item.Uid == pair.Second.Item.Uid &&
                    JsonNode.DeepEquals(pair.First.Item.RawJson, pair.Second.Item.RawJson))) return;
            host.Children.Clear();
            if (history.Count == 0) return;
            var header = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 12 };
            header.Children.Add(new TextBlock
            {
                Text = L.Tr("历史"),
                FontFamily = ParkTheme.SansFont,
                FontSize = 19,
                FontWeight = FontWeights.SemiBold,
                Foreground = ParkTheme.Current.OnSurface,
            });
            header.Children.Add(ParkKit.TonalButton(L.Tr("查看全部"), onClick: openHistory));
            host.Children.Add(header);

            var hScroll = new HorizontalShelfScroller(shelfName: L.Tr("历史"));
            var row = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 10 };
            foreach (var entry in history)
            {
                // Align mixed portrait, square and landscape artwork along a common baseline.
                var aspect = CoverLayoutHelper.ItemAspect(entry.Item,
                    AppHost.Instance.Sources.GetSource(entry.Item.Source)?.Manifest.Category);
                var card = WorkCardBuilder.CreateCard(entry.Item, callbacks,
                    width: Math.Round(164 * aspect) + 12, aspectRatio: aspect, bindTitle: titles.Bind);
                card.VerticalAlignment = VerticalAlignment.Top;
                var index = row.Children.Count;
                var menu = (MenuFlyout)card.ContextFlyout;
                var remove = new MenuFlyoutItem { Text = L.Tr("移除"), Icon = new FontIcon { Glyph = "\uE74D" } };
                remove.Click += async (_, _) =>
                {
                    if (!remove.IsEnabled || !card.IsLoaded || card.XamlRoot is not { } root ||
                        history == null || index >= history.Count || history[index].Item.Uid != entry.Item.Uid) return;
                    var snapshot = history[index];
                    remove.IsEnabled = false;
                    try
                    {
                        if (!await HistoryRemovalDialog.ConfirmAsync(root, [snapshot]) || !card.IsLoaded) return;
                        focusAfterRemoval = index;
                        try { await library.RemoveHistoryAsync([snapshot]); }
                        catch (Park.Native.Bindings.StorageException.Conflict)
                        {
                            if (!card.IsLoaded) return;
                            await new ContentDialog
                            {
                                XamlRoot = root, Content = L.Tr("历史记录已变化，本次未删除。请核对后重试。"),
                                CloseButtonText = L.Tr("确定")
                            }.ShowAsync();
                            if (host.IsLoaded) await RefreshAsync();
                        }
                    }
                    catch
                    {
                        focusAfterRemoval = null;
                        if (card.IsLoaded)
                            await new ContentDialog { XamlRoot = root, Content = L.Tr("保存失败，请重试"), CloseButtonText = L.Tr("确定") }.ShowAsync();
                    }
                    finally { remove.IsEnabled = true; }
                };
                menu.Items.Add(new MenuFlyoutSeparator());
                menu.Items.Add(remove);
                if (restoreFocus is int target && index == Math.Min(target, history.Count - 1))
                {
                    void RestoreOnce(object sender, RoutedEventArgs args)
                    {
                        card.Loaded -= RestoreOnce;
                        card.Focus(FocusState.Keyboard);
                    }
                    card.Loaded += RestoreOnce;
                }
                row.Children.Add(card);
            }
            hScroll.ShelfContent = row;
            host.Children.Add(hScroll);
        }
    }

    private static List<string> FilterDomains(IReadOnlyList<string> domains, string dimension, string media)
    {
        return domains.Where(d =>
        {
            // 与共享核心一致，未指定维度的分区同时匹配二次元和三次元。
            var dimOk = dimension switch
            {
                "twoD" => !PublicContract.ThreeDDomains.Contains(d),
                "threeD" => !PublicContract.TwoDDomains.Contains(d),
                _ => true,
            };
            if (!dimOk) return false;

            return media switch
            {
                "image" => PublicContract.ImageMediaDomains.Contains(d),
                "video" => PublicContract.VideoMediaDomains.Contains(d),
                "voice" => PublicContract.VoiceMediaDomains.Contains(d),
                "other" => !PublicContract.VoiceMediaDomains.Contains(d) && !PublicContract.ImageMediaDomains.Contains(d) && !PublicContract.VideoMediaDomains.Contains(d),
                _ => true,
            };
        }).ToList();
    }
}
