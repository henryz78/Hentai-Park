using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Park.App.Controls;
using Park.App.Services;
using Park.App.Shell;
using Park.App.Theme;
using Park.Core.Configuration;
using Park.Core.Localization;
using Park.Core.Models;
using Park.Library;
using Park.Native.Bindings;

namespace Park.App.Views;

internal sealed class FavoriteShelfView(bool showHistory = false, HistoryDomainScope? historyScope = null)
{
    private enum HistoryFocus { None, Selection, Filter, Previous, Next }
    private bool history = showHistory;
    private readonly Stack<HistoryEntry> historyPages = new();
    private string historyKeyword = "";
    private string? historySource;
    private string keyword = "";
    private string? category;
    private int revision;
    private static AppSettings Settings => AppSettings.Instance;

    internal FrameworkElement Create(WorkNavigationCallbacks navigation, MainWindow window)
    {
        var layout = new StackPanel { Spacing = 12, Padding = new Thickness(24, 18, 24, 36) };
        var scroll = new ScrollViewer { Content = layout };
        var page = new Grid();
        page.RowDefinitions.Add(new() { Height = GridLength.Auto });
        page.RowDefinitions.Add(new() { Height = new GridLength(1, GridUnitType.Star) });
        var c = ParkTheme.Current;
        var selectionBar = new FlowWrapPanel { HorizontalSpacing = 8, VerticalSpacing = 8 };
        var selectionSurface = new Border
        {
            Background = c.Card,
            BorderBrush = c.OutlineVariant,
            BorderThickness = new Thickness(1),
            CornerRadius = new CornerRadius(10),
            Padding = new Thickness(14, 10, 14, 10),
            Margin = new Thickness(24, 12, 24, 4),
            Child = selectionBar,
            Visibility = Visibility.Collapsed,
        };
        var selectionHost = new ScrollViewer
        {
            Content = selectionSurface, HorizontalContentAlignment = HorizontalAlignment.Stretch,
            VerticalScrollBarVisibility = ScrollBarVisibility.Auto
        };
        page.SizeChanged += (_, _) => selectionHost.MaxHeight = Math.Max(72, page.ActualHeight * 0.45);
        page.Children.Add(selectionHost);
        Grid.SetRow(scroll, 1);
        page.Children.Add(scroll);
        Action? updateSelection = null;
        var toolbar = new FlowWrapPanel { HorizontalSpacing = 8, VerticalSpacing = 8 };
        var status = new TextBlock { TextWrapping = TextWrapping.Wrap, Foreground = c.OnSurfaceVariant };
        status.Visibility = Visibility.Collapsed;
        status.RegisterPropertyChangedCallback(TextBlock.TextProperty, (_, _) =>
            status.Visibility = string.IsNullOrWhiteSpace(status.Text) ? Visibility.Collapsed : Visibility.Visible);
        Microsoft.UI.Xaml.Automation.AutomationProperties.SetLiveSetting(status,
            Microsoft.UI.Xaml.Automation.Peers.AutomationLiveSetting.Polite);
        var body = new StackPanel { Spacing = 12 };
        var reviewHost = new Grid();
        var recentHost = new Grid();
        var selected = new HashSet<string>(StringComparer.Ordinal);
        var historySelection = new Dictionary<string, HistoryEntry>(StringComparer.Ordinal);
        var targets = new List<WorkItem>();
        var selecting = false;
        var editing = false;
        IReadOnlyList<string> shelfSources = [];
        var library = AppHost.Instance.Library;

        var headerRow = new Grid { ColumnSpacing = 12 };
        headerRow.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        headerRow.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

        var tabs = new FlowWrapPanel { HorizontalSpacing = 4, VerticalSpacing = 4, VerticalAlignment = VerticalAlignment.Center };
        headerRow.Children.Add(tabs);

        var headerTools = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8, VerticalAlignment = VerticalAlignment.Center };
        var translations = new DiscoveryTitles();
        headerTools.Children.Add(translations.Controls);
        var shortcuts = ParkKit.TonalButton(L.Tr("更多"), "\uE712");
        var destinations = new MenuFlyout();
        var categories = new MenuFlyoutItem { Text = L.Tr("管理分类") };
        destinations.Items.Add(categories);
        destinations.Items.Add(new MenuFlyoutSeparator());
        void Destination(string title, Func<FrameworkElement> create)
        {
            var item = new MenuFlyoutItem { Text = title };
            item.Click += (_, _) => window.NavigatePrimary(create, true, page);
            destinations.Items.Add(item);
        }
        Destination(L.Tr("角色卡与世界书"), () => TavernCatalogView.Create(window));
        Destination(L.Tr("播放列表"), () => AuthorPlaylistViews.Shelf(window));
        if (AppHost.Instance.Sources.AllSources.Any(site => site.Enabled &&
            site.Manifest.RawManifest["capabilities"]?["favorites"]?.GetValue<bool>() == true))
            Destination(L.Tr("原站收藏"), () => SiteShelf(navigation));
        shortcuts.Flyout = destinations;
        headerTools.Children.Add(shortcuts);
        Grid.SetColumn(headerTools, 1);
        headerRow.Children.Add(headerTools);

        var headerBorder = new Border
        {
            BorderBrush = c.OutlineVariant,
            BorderThickness = new Thickness(0, 0, 0, 1),
            Padding = new Thickness(0, 0, 0, 10),
            Child = headerRow,
        };
        categories.Click += async (_, _) =>
        {
            if (editing) return;
            editing = true;
            try { await CategoryManagerDialog.ShowAsync(layout.XamlRoot, library); await Refresh(); }
            catch { status.Text = L.Tr("加载失败"); }
            finally { editing = false; }
        };
        layout.Children.Add(headerBorder);
        layout.Children.Add(toolbar);
        layout.Children.Add(status);
        layout.Children.Add(recentHost);
        layout.Children.Add(reviewHost);
        layout.Children.Add(body);
        page.KeyDown += (_, e) =>
        {
            if (selecting && !editing && e.Key == Windows.System.VirtualKey.Escape)
            {
                e.Handled = true;
                EndSelection();
            }
        };
        page.Tag = new MainWindow.LocalSearchPage(
            () => { _ = history ? FilterHistory(focusSearch: true) : Filter(focusSearch: true); },
            () => !selecting && !editing);
        _ = Refresh();
        return page;

        async Task CheckUpdates()
        {
            if (editing) return;
            editing = true;
            var requestedCategory = category;
            var host = AppHost.Instance;
            using var pending = new CancellationTokenSource();
            void Leave(object sender, RoutedEventArgs args) => pending.Cancel();
            layout.Unloaded += Leave;
            try
            {
                long? id = requestedCategory is null ? null :
                    (await library.GetCategoriesAsync(pending.Token)).Single(group => group.Name == requestedCategory).Id;
                status.Text = L.Tr("正在检查书库更新");
                Task<bool> Review(SiteVerification url, CancellationToken ct) => SiteReview.ShowAsync(reviewHost, window, url, ct);
                var result = await host.LibraryUpdates.CheckAsync(id, Review, pending.Token);
                if (result == null) { status.Text = L.Tr("正在检查书库更新"); return; }
                var (updated, chapters, failures) = result.Value;
                if (category != requestedCategory || history || pending.IsCancellationRequested) return;
                await Refresh();
                if (category != requestedCategory || history || pending.IsCancellationRequested) return;
                string failed = failures == 0 ? "" : L.Tr("（{value0} 部检查失败）", new Dictionary<string, object?> { ["value0"] = failures });
                status.Text = chapters == 0 ? L.Tr("没有新章节{value0}", new Dictionary<string, object?> { ["value0"] = failed }) :
                    L.Tr("{value0} 部作品有 {value1} 个新章节", new Dictionary<string, object?> { ["value0"] = updated, ["value1"] = chapters }) +
                        (failed.Length > 0 ? " " + failed : "");
            }
            catch (OperationCanceledException) when (pending.IsCancellationRequested) { }
            catch { status.Text = L.Tr("加载失败"); }
            finally
            {
                layout.Unloaded -= Leave;
                editing = false;
            }
        }

        void EndSelection()
        {
            selected.Clear();
            historySelection.Clear();
            selecting = false;
            _ = Refresh(history ? HistoryFocus.Selection : HistoryFocus.None);
        }

        async Task Refresh(HistoryFocus focus = HistoryFocus.None)
        {
            var current = ++revision;
            updateSelection = null;
            selectionBar.Children.Clear();
            selectionSurface.Visibility = Visibility.Collapsed;
            headerBorder.Visibility = selecting ? Visibility.Collapsed : Visibility.Visible;
            shortcuts.Visibility = history ? Visibility.Collapsed : Visibility.Visible;
            if (!history && !selecting && recentHost.Children.Count == 0)
                recentHost.Children.Add(window.RecentFavoritesPanel(() => { if (!editing) _ = Refresh(); }, shortcuts));
            recentHost.Visibility = history || selecting ? Visibility.Collapsed : Visibility.Visible;
            reviewHost.Visibility = history ? Visibility.Collapsed : Visibility.Visible;
            translations.Controls.Visibility = Visibility.Collapsed;
            status.Text = "";
            tabs.Children.Clear();
            Button ShelfTab(bool isHistory, string title) =>
                ParkKit.TabButton(L.Tr(title), selected: history == isHistory, onClick: () =>
                {
                    history = isHistory;
                    historyPages.Clear();
                    historySelection.Clear();
                    selected.Clear();
                    selecting = false;
                    _ = Refresh();
                });
            tabs.Children.Add(ShelfTab(false, "收藏"));
            tabs.Children.Add(ParkKit.TabButton(L.Tr("更新"), selected: false, onClick: () =>
                FavoriteUpdatesView.Open(window, category)));
            var historyTab = ShelfTab(true, "历史");
            tabs.Children.Add(historyTab);
            try
            {
                if (history)
                {
                    const int pageSize = 40;
                    historyPages.TryPeek(out var before);
                    var previousFocus = page.XamlRoot is { } root ? FocusManager.GetFocusedElement(root) : null;
                    var items = await library.GetHistoryAsync(pageSize + 1, before: before, source: historySource, keyword: historyKeyword, scope: historyScope);
                    var hasFilter = historySource is not null || historyKeyword.Length > 0 || historyScope is not null;
                    if (current != revision) return;
                    // A user who moved away during the read owns the new focus.
                    var restore = focus != HistoryFocus.None && page.IsLoaded &&
                        Equals(previousFocus, FocusManager.GetFocusedElement(page.XamlRoot));
                    Button? filter = null, selection = null, previous = null, next = null;
                    var checks = new Dictionary<CheckBox, string>();
                    toolbar.Children.Clear();
                    translations.Controls.Visibility = items.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
                    if (!selecting && (items.Count > 0 || hasFilter || before is not null))
                        toolbar.Children.Add(filter = ParkKit.TonalButton(L.Tr("筛选"), onClick: async () => await FilterHistory()));
                    if (!selecting && (historySource is not null || historyKeyword.Length > 0))
                    {
                        toolbar.Children.Add(ParkKit.TonalButton(L.Tr("清除筛选"), onClick: async () =>
                        {
                            if (editing || current != revision) return;
                            historyKeyword = "";
                            historySource = null;
                            historyPages.Clear();
                            historySelection.Clear();
                            await Refresh(HistoryFocus.Filter);
                        }));
                    }
                    status.Text = string.Join(" · ", new[] {
                        historySource is null ? null : AppHost.Instance.Sources.GetSource(historySource)?.Manifest.Name ?? historySource,
                        historyKeyword
                    }.Where(value => !string.IsNullOrEmpty(value)));
                    body.Children.Clear();
                    if (items.Count == 0)
                    {
                        body.Children.Add(hasFilter || before is not null
                            ? ParkKit.EmptyState("\uE81C", L.Tr("没有符合条件的作品"), L.Tr("调整搜索或筛选条件试试"))
                            : ParkKit.EmptyState("\uE81C", L.Tr("尚无浏览历史")));
                    }
                    var pageItems = items.Take(pageSize).ToList();
                    var visible = pageItems.Select(entry => entry.Item.Uid).ToHashSet(StringComparer.Ordinal);
                    foreach (var id in historySelection.Keys.Where(key => !visible.Contains(key)).ToArray()) historySelection.Remove(id);
                    if (selecting)
                    {
                        selection = BeginBar(() => historySelection.Count, pageItems.Count, () =>
                        {
                            if (historySelection.Count == pageItems.Count) historySelection.Clear();
                            else foreach (var entry in pageItems) historySelection[entry.Item.Uid] = entry;
                            foreach (var (check, uid) in checks)
                                check.IsChecked = historySelection.ContainsKey(uid);
                            updateSelection?.Invoke();
                        }, [("删除", () => _ = RemoveSelectedHistory())]);
                    }
                    else if (items.Count > 0)
                    {
                        var switchView = ParkKit.TonalButton(L.Tr(Settings.HistoryGrid ? "列表" : "网格"),
                            Settings.HistoryGrid ? "\uE8FD" : "\uF0E2", onClick: () =>
                        {
                            Settings.HistoryGrid = !Settings.HistoryGrid;
                            _ = Refresh();
                        });
                        var viewLabel = L.Tr(Settings.HistoryGrid ? "切换为列表" : "切换为网格");
                        ToolTipService.SetToolTip(switchView, viewLabel);
                        Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(switchView, viewLabel);
                        toolbar.Children.Add(switchView);
                        selection = ParkKit.TonalButton(L.Tr("批量选择"), onClick: () => { selecting = true; _ = Refresh(HistoryFocus.Selection); });
                        toolbar.Children.Add(historyKeyword.Length == 0
                            ? ParkKit.ToolGroup(8, selection, ParkKit.RemovalMenu(L.Tr("清空历史"), () => _ = ClearHistoryScope()))
                            : selection);
                    }
                    var historyCards = Settings.HistoryGrid ? CreateCardGrid(Settings.GridColumns, scroll) : null;
                    var historyCardWidth = historyCards == null ? 186 : ComputeCardWidth(scroll, Settings.GridColumns);
                    foreach (var entry in pageItems)
                    {
                        var work = entry.Item;
                        var card = historyCards == null
                            ? WorkCardBuilder.CreateListRow(work, navigation, bindTitle: translations.Bind)
                            : WorkCardBuilder.CreateCard(work, navigation, historyCardWidth, bindTitle: translations.Bind, aspectRatio: 0.7);
                        FrameworkElement row = selecting ? Selectable(card, work, historySelection.ContainsKey(work.Uid), value =>
                        {
                            if (value) historySelection[work.Uid] = entry;
                            else historySelection.Remove(work.Uid);
                        }, checks) : card;
                        if (historyCards == null) body.Children.Add(row);
                        else historyCards.Children.Add(row);
                    }
                    if (historyCards != null) body.Children.Add(historyCards);
                    if (before is not null)
                        toolbar.Children.Add(previous = ParkKit.TonalButton(L.Tr("上一页"), onClick: () =>
                        {
                            if (editing || current != revision) return;
                            historyPages.Pop();
                            _ = Refresh(HistoryFocus.Previous);
                        }));
                    if (items.Count > pageSize)
                        toolbar.Children.Add(next = ParkKit.TonalButton(L.Tr("下一页"), onClick: () =>
                        {
                            if (editing || current != revision) return;
                            historyPages.Push(items[pageSize - 1]);
                            _ = Refresh(HistoryFocus.Next);
                        }));
                    if (restore)
                    {
                        var preferred = focus switch
                        {
                            HistoryFocus.Selection => selection,
                            HistoryFocus.Previous => previous ?? next,
                            HistoryFocus.Next => next ?? previous,
                            _ => filter
                        };
                        var target = preferred ?? filter ?? historyTab;
                        var beforeFocus = FocusManager.GetFocusedElement(page.XamlRoot);
                        void RestoreFocus()
                        {
                            if (current == revision && target.IsEnabled && page.IsLoaded &&
                                Equals(beforeFocus, FocusManager.GetFocusedElement(page.XamlRoot)))
                                target.Focus(FocusState.Keyboard);
                        }
                        void RestoreOnce(object sender, RoutedEventArgs args)
                        {
                            target.Loaded -= RestoreOnce;
                            RestoreFocus();
                        }
                        if (target.IsLoaded) RestoreFocus();
                        else target.Loaded += RestoreOnce;
                    }
                    return;
                }
                var entries = await library.GetFavoritesAsync();
                var stats = await library.FavoriteCardStatsAsync();
                if (current != revision) return;
                JsonNode? Info(FavoriteWorkEntry entry) => stats[entry.Item.Uid];
                var chosenSources = Settings.LibraryFilterSources.ToHashSet(StringComparer.Ordinal);
                shelfSources = entries.Select(e => e.Item.Source).Concat(chosenSources).Distinct(StringComparer.Ordinal).Order().ToArray();
                var completed = AppHost.Instance.Downloads.Snapshot()
                    .Where(d => d.Status == DownloadStatus.Completed).Select(d => d.Work.Uid).ToHashSet(StringComparer.Ordinal);
                bool Downloaded(WorkItem work) => completed.Contains(work.Uid) || (bool?)stats[work.Uid]?["downloaded"] == true;
                var matches = entries.Where(entry =>
                    (category is null || entry.Categories.Contains(category)) &&
                    (keyword.Length == 0 || entry.Item.Title.Contains(keyword, StringComparison.OrdinalIgnoreCase)
                        || entry.Item.Subtitle.Contains(keyword, StringComparison.OrdinalIgnoreCase)) &&
                    (chosenSources.Count == 0 || chosenSources.Contains(entry.Item.Source)) &&
                    (Settings.LibraryFilterKind == "all" || entry.Item.MediaKind == Settings.LibraryFilterKind) &&
                    (!Settings.LibraryFilterUnread || ((long?)Info(entry)?["unread"] ?? 0) > 0) &&
                    (!Settings.LibraryFilterDownloaded || Downloaded(entry.Item)));
                var sorted = Settings.LibrarySort switch
                {
                    "title" => Settings.LibrarySortAsc ? matches.OrderBy(e => e.Item.Title, StringComparer.CurrentCultureIgnoreCase)
                        : matches.OrderByDescending(e => e.Item.Title, StringComparer.CurrentCultureIgnoreCase),
                    _ => Settings.LibrarySortAsc ? matches.OrderBy(e => SortValue(e, Info(e))) : matches.OrderByDescending(e => SortValue(e, Info(e)))
                };
                targets = sorted.ThenBy(e => e.Item.Title, StringComparer.CurrentCultureIgnoreCase)
                    .ThenBy(e => e.Item.Uid, StringComparer.Ordinal).Select(e => e.Item).ToList();
                selected.IntersectWith(targets.Select(w => w.Uid));
                var visibleChecks = new Dictionary<CheckBox, string>();
                body.Children.Clear();
                toolbar.Children.Clear();
                if (selecting)
                {
                    BeginBar(() => selected.Count, targets.Count, () =>
                    {
                        if (selected.Count == targets.Count) selected.Clear();
                        else selected.UnionWith(targets.Select(item => item.Uid));
                        foreach (var (check, uid) in visibleChecks.ToArray())
                            check.IsChecked = selected.Contains(uid);
                        updateSelection?.Invoke();
                    }, [("分类", () => _ = Edit(0)), ("标为已读", () => _ = Edit(1)),
                        ("迁移到其他站点", () => _ = Edit(3)), ("取消收藏", () => _ = Edit(2))]);
                    if (Settings.Incognito) status.Text = L.Tr("无痕模式下无法更改已读状态");
                }
                else
                {
                    translations.Controls.Visibility = entries.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
                    if (entries.Count > 0) toolbar.Children.Add(ParkKit.TonalButton(L.Tr("筛选与排序"), onClick: () => _ = Filter()));
                    if (entries.Count == 0)
                    {
                        var discover = ParkKit.PrimaryButton(L.Tr("发现"), onClick: () => window.OpenDiscoverDomain(null));
                        body.Children.Add(ParkKit.EmptyState("\uE8F1", L.Tr("还没有收藏"),
                            L.Tr("在作品详情页点“收藏”，作品就会出现在这里"), discover));
                        return;
                    }
                    toolbar.Children.Add(ParkKit.TonalButton(L.Tr(category is null ? "检查全部更新" : "检查当前分类的更新"), onClick: () => _ = CheckUpdates()));
                    toolbar.Children.Add(ParkKit.TonalButton(L.Tr("批量选择"), onClick: () => { selecting = true; _ = Refresh(); }));
                    toolbar.Children.Add(ParkKit.TonalButton(L.Tr(Settings.LibraryGrid ? "切换为列表" : "切换为网格"), onClick: () =>
                    {
                        Settings.LibraryGrid = !Settings.LibraryGrid;
                        _ = Refresh();
                    }));
                }
                var grid = Settings.LibraryGrid;
                var cardWidth = grid ? ComputeCardWidth(scroll, Settings.GridColumns) : 186;
                FrameworkElement CreateRow(WorkItem work)
                {
                    var labels = new List<string>();
                    var unreadCount = (long?)stats[work.Uid]?["unread"] ?? 0;
                    if (Settings.BadgeUnread && unreadCount > 0 && (bool?)stats[work.Uid]?["oneShot"] != true)
                        labels.Add($"{L.Tr("未读数")} {unreadCount}");
                    if (Settings.BadgeDownloaded && Downloaded(work)) labels.Add(L.Tr("已下载"));
                    var summary = string.Join(" · ", labels);
                    var card = !grid
                        ? WorkCardBuilder.CreateListRow(work, navigation, Settings.BadgeSource, summary, bindTitle: translations.Bind)
                        : WorkCardBuilder.CreateCard(work, navigation, cardWidth, Settings.BadgeSource, summary, bindTitle: translations.Bind, aspectRatio: 0.7);
                    FrameworkElement row = selecting ? Selectable(card, work, selected.Contains(work.Uid), value =>
                    {
                        if (value) selected.Add(work.Uid);
                        else selected.Remove(work.Uid);
                    }, visibleChecks) : card;
                    return row;
                }
                if (targets.Count > 0)
                {
                    var items = targets;
                    var repeater = new ItemsRepeater
                    {
                        Layout = grid
                            ? new UniformGridLayout { MinItemWidth = cardWidth, MinColumnSpacing = 12, MinRowSpacing = 12 }
                            : new StackLayout { Spacing = 12 },
                        ItemTemplate = (DataTemplate)Microsoft.UI.Xaml.Markup.XamlReader.Load(
                            "<DataTemplate xmlns='http://schemas.microsoft.com/winfx/2006/xaml/presentation'><Border/></DataTemplate>"),
                        ItemsSource = items
                    };
                    repeater.ElementPrepared += (_, args) => ((Border)args.Element).Child = CreateRow(items[args.Index]);
                    repeater.ElementClearing += (_, args) => ((Border)args.Element).Child = null;
                    body.Children.Add(repeater);
                }
                if (targets.Count == 0) body.Children.Add(ParkKit.EmptyState("\uE8F1", L.Tr("没有符合条件的作品"), L.Tr("调整搜索或筛选条件试试")));
            }
            catch
            {
                if (current != revision) return;
                body.Children.Clear();
                status.Text = L.Tr("加载失败");
                toolbar.Children.Clear();
                toolbar.Children.Add(ParkKit.TonalButton(L.Tr("重试"), onClick: () => _ = Refresh()));
            }
        }

        Button BeginBar(Func<int> count, int total, Action toggleAll, (string Title, Action Run)[] commands)
        {
            selectionSurface.Visibility = Visibility.Visible;
            var counter = new TextBlock
            {
                VerticalAlignment = VerticalAlignment.Center,
                FontFamily = ParkTheme.SansFont,
                FontSize = 14,
                FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
                Foreground = ParkTheme.Current.OnSurface,
                Margin = new Thickness(4, 0, 8, 0),
            };
            var cancel = ParkKit.TonalButton(L.Tr("取消选择"), "\uE711", onClick: EndSelection);
            var all = ParkKit.TonalButton(L.Tr("全选"), "\uE762", onClick: toggleAll);
            selectionBar.Children.Add(cancel);
            selectionBar.Children.Add(counter);
            selectionBar.Children.Add(all);
            var buttons = commands.Select(command => ParkKit.TonalButton(L.Tr(command.Title), onClick: command.Run)).ToArray();
            foreach (var button in buttons) selectionBar.Children.Add(button);
            updateSelection = () =>
            {
                var n = count();
                counter.Text = L.Tr("已选 {count}").Replace("{count}", n.ToString());
                ParkKit.SetTonalButtonLabel(all, L.Tr(n > 0 && n == total ? "取消全选" : "全选"));
                all.IsEnabled = total > 0 && !editing;
                cancel.IsEnabled = !editing;
                for (int i = 0; i < buttons.Length; i++)
                    buttons[i].IsEnabled = !editing && n > 0 && (commands[i].Title != "标为已读" || !Settings.Incognito);
            };
            updateSelection();
            return all;
        }

        FrameworkElement Selectable(Button card, WorkItem work, bool initial, Action<bool> toggle, Dictionary<CheckBox, string>? visible = null)
        {
            // Keep the real card, its badges and title binding. Only the checkbox receives input in selection mode.
            card.IsHitTestVisible = false;
            card.IsTabStop = false;
            card.ContextFlyout = null;
            Microsoft.UI.Xaml.Automation.AutomationProperties.SetAccessibilityView(card, Microsoft.UI.Xaml.Automation.Peers.AccessibilityView.Raw);
            var name = HistoryRemovalDialog.Label(work);
            var check = new CheckBox {
                IsChecked = initial, MinWidth = 0, Padding = new Thickness(0), Width = 32, Height = 32
            };
            if (visible != null)
            {
                check.Loaded += (_, _) =>
                {
                    visible[check] = work.Uid;
                    check.IsChecked = history ? historySelection.ContainsKey(work.Uid) : selected.Contains(work.Uid);
                };
                check.Unloaded += (_, _) => visible.Remove(check);
            }
            Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(check, name);
            ToolTipService.SetToolTip(check, name);
            var border = new Border {
                BorderThickness = new Thickness(3), CornerRadius = new CornerRadius(12),
                Background = new Microsoft.UI.Xaml.Media.SolidColorBrush(Microsoft.UI.Colors.Transparent)
            };
            var indicator = new Border {
                Background = ParkTheme.Current.Surface, CornerRadius = new CornerRadius(8),
                HorizontalAlignment = HorizontalAlignment.Right, VerticalAlignment = VerticalAlignment.Top,
                Margin = new Thickness(6), Child = check
            };
            border.Tapped += (_, e) => {
                if (editing) return;
                check.IsChecked = check.IsChecked != true;
                check.Focus(FocusState.Pointer);
                e.Handled = true;
            };
            void Sync()
            {
                var value = check.IsChecked == true;
                border.BorderBrush = value ? ParkTheme.Current.Primary : null;
                toggle(value);
                updateSelection?.Invoke();
            }
            border.BorderBrush = initial ? ParkTheme.Current.Primary : null;
            check.Checked += (_, _) => Sync();
            check.Unchecked += (_, _) => Sync();
            var wrapper = new Grid { Children = { card, border, indicator } };
            if (!double.IsNaN(card.Width) && card.Width > 0)
            {
                wrapper.Width = card.Width;
                card.Width = double.NaN;
                card.HorizontalAlignment = HorizontalAlignment.Stretch;
            }
            return wrapper;
        }

        void EnableToolbar(bool enabled)
        {
            void EnableControls(Panel panel)
            {
                foreach (var child in panel.Children)
                {
                    if (child is Control control) control.IsEnabled = enabled;
                    else if (child is FlowWrapPanel group) EnableControls(group);
                }
            }
            EnableControls(toolbar);
            body.IsHitTestVisible = enabled;
            EnableControls(tabs);
            updateSelection?.Invoke();
        }

        async Task ReviewChangedHistory(int snapshot)
        {
            if (snapshot != revision || !layout.IsLoaded) return;
            selected.Clear();
            historySelection.Clear();
            historyPages.Clear();
            selecting = false;
            await Refresh(HistoryFocus.Selection);
            if (revision == snapshot + 1 && layout.IsLoaded && history)
                status.Text = string.Join("\n", new[] { status.Text, L.Tr("历史记录已变化，本次未删除。请核对后重试。") }
                    .Where(value => !string.IsNullOrWhiteSpace(value)));
        }

        async Task RemoveSelectedHistory()
        {
            if (editing || historySelection.Count == 0) return;
            editing = true;
            var entries = historySelection.Values.ToArray();
            var current = revision;
            try
            {
                if (!await HistoryRemovalDialog.ConfirmAsync(layout.XamlRoot, entries) || current != revision || !layout.IsLoaded) return;
                EnableToolbar(false);
                await library.RemoveHistoryAsync(entries);
                historyPages.Clear();
                EndSelection();
            }
            catch (StorageException.Conflict) { await ReviewChangedHistory(current); }
            catch { status.Text = L.Tr("保存失败，请重试"); }
            finally { editing = false; EnableToolbar(true); }
        }

        async Task ClearHistoryScope()
        {
            if (editing || historyKeyword.Length > 0) return;
            editing = true;
            var current = revision;
            try
            {
                var positions = await library.GetHistoryScopePositionsAsync(historySource, historyScope);
                if (current != revision || !layout.IsLoaded) return;
                if (positions.Length == 0)
                {
                    status.Text = L.Tr("没有结果");
                    return;
                }
                var domains = historyScope is null ? L.Tr("全部分类") : string.Join(" · ", historyScope.Categories.Select(L.DomainDisplayName));
                var label = historySource is null ? domains : domains + " · " + (AppHost.Instance.Sources.GetSource(historySource)?.Manifest.Name ?? historySource);
                var message = L.Tr("仅清空“{scope}”的浏览与阅读位置记录，章节已读状态保留。", new Dictionary<string, object?> { ["scope"] = label });
                var content = new TextBlock {
                    Text = $"{message} ({positions.Length})",
                    TextWrapping = TextWrapping.Wrap
                };
                if (await Dialog("清空历史记录？", content, "清空") != ContentDialogResult.Primary || current != revision) return;
                await library.RemoveHistoryAsync(positions);
                historyPages.Clear();
                await Refresh(HistoryFocus.Filter);
            }
            catch (StorageException.Conflict) { await ReviewChangedHistory(current); }
            catch { status.Text = L.Tr("保存失败，请重试"); }
            finally { editing = false; }
        }

        async Task FilterHistory(bool focusSearch = false)
        {
            if (editing) return;
            editing = true;
            var current = revision;
            try
            {
                var sources = await library.GetHistorySourcesAsync(scope: historyScope);
                if (current != revision || !layout.IsLoaded) return;
                var search = new TextBox { Header = L.Tr("搜索"), Text = historyKeyword };
                if (focusSearch) search.Loaded += (_, _) => search.Focus(FocusState.Keyboard);
                var sites = new ComboBox { Header = L.Tr("站点") };
                sites.Items.Add(new ComboBoxItem { Content = L.Tr("全部") });
                sites.SelectedIndex = 0;
                foreach (var source in sources)
                {
                    var item = new ComboBoxItem { Tag = source, Content = AppHost.Instance.Sources.GetSource(source)?.Manifest.Name ?? source };
                    sites.Items.Add(item);
                    if (source == historySource) sites.SelectedItem = item;
                }
                var fields = new StackPanel { Spacing = 8 };
                if (!focusSearch) sites.Loaded += (_, _) => sites.Focus(FocusState.Programmatic);
                fields.Children.Add(search);
                fields.Children.Add(sites);
                if (await Dialog("筛选", fields, "应用筛选") != ContentDialogResult.Primary || current != revision) return;
                historyKeyword = search.Text.Trim();
                historySource = (sites.SelectedItem as ComboBoxItem)?.Tag as string;
                historySelection.Clear();
                selecting = false;
                historyPages.Clear();
                await Refresh(HistoryFocus.Filter);
            }
            catch { status.Text = L.Tr("加载失败"); }
            finally { editing = false; }
        }

        async Task Filter(bool focusSearch = false)
        {
            if (editing) return;
            editing = true;
            EnableToolbar(false);
            try
            {
                var groups = await library.GetCategoriesAsync();
                var search = new TextBox { Header = L.Tr("搜索"), Text = keyword };
                if (focusSearch) search.Loaded += (_, _) => search.Focus(FocusState.Keyboard);
                var group = new ComboBox { Header = L.Tr("分类") };
                if (!focusSearch) group.Loaded += (_, _) => group.Focus(FocusState.Programmatic);
                group.Items.Add(L.Tr("全部分类"));
                foreach (var g in groups) group.Items.Add(g.Name);
                group.SelectedIndex = Math.Max(0, groups.ToList().FindIndex(g => g.Name == category) + 1);
                var sort = new ComboBox { Header = L.Tr("排序") };
                var keys = new[] { "added", "title", "read", "updated" };
                foreach (var title in new[] { "添加时间", "标题", "最近阅读", "最近更新" }) sort.Items.Add(L.Tr(title));
                sort.SelectedIndex = Math.Max(0, Array.IndexOf(keys, Settings.LibrarySort));
                var ascending = new CheckBox { Content = L.Tr("升序"), IsChecked = Settings.LibrarySortAsc };
                var unread = new CheckBox { Content = L.Tr("有未读"), IsChecked = Settings.LibraryFilterUnread };
                var downloaded = new CheckBox { Content = L.Tr("已下载"), IsChecked = Settings.LibraryFilterDownloaded };
                var fields = new StackPanel { Spacing = 8 };
                foreach (var field in new FrameworkElement[] { search, group, sort, ascending, unread, downloaded }) fields.Children.Add(field);
                var kinds = new[] { "all", "comic", "video", "voice", "novel", "game", "article" };
                var media = new ComboBox { Header = L.Tr("媒体类型") };
                foreach (var label in new[] { "全部", "漫画", "视频", "音声", "小说", "游戏", "文章" }) media.Items.Add(L.Tr(label));
                media.SelectedIndex = Math.Max(0, Array.IndexOf(kinds, Settings.LibraryFilterKind));
                fields.Children.Add(media);
                var sources = new ListView { Header = L.Tr("站点"), SelectionMode = ListViewSelectionMode.Multiple, MaxHeight = 180 };
                var selectedSources = Settings.LibraryFilterSources;
                foreach (var key in shelfSources)
                {
                    var item = new ListViewItem { Content = AppHost.Instance.Sources.GetSource(key)?.Manifest.Name ?? key, Tag = key };
                    sources.Items.Add(item);
                    if (selectedSources.Contains(key)) sources.SelectedItems.Add(item);
                }
                fields.Children.Add(sources);
                var columns = new ComboBox { Header = L.Tr("每行封面数") };
                columns.Items.Add(L.Tr("自动"));
                for (int count = 1; count <= 10; count++) columns.Items.Add(count.ToString());
                columns.SelectedIndex = Settings.GridColumns;
                fields.Children.Add(columns);
                var badgeUnread = new CheckBox { Content = L.Tr("未读数徽标"), IsChecked = Settings.BadgeUnread };
                var badgeDownloaded = new CheckBox { Content = L.Tr("已下载徽标"), IsChecked = Settings.BadgeDownloaded };
                var badgeSource = new CheckBox { Content = L.Tr("站点图标"), IsChecked = Settings.BadgeSource };
                foreach (var field in new[] { badgeUnread, badgeDownloaded, badgeSource }) fields.Children.Add(field);
                if (await Dialog("筛选与排序", fields, "应用筛选") != ContentDialogResult.Primary) return;
                keyword = search.Text.Trim();
                category = group.SelectedIndex <= 0 ? null : groups[group.SelectedIndex - 1].Name;
                Settings.LibrarySort = keys[sort.SelectedIndex];
                Settings.LibrarySortAsc = ascending.IsChecked == true;
                Settings.LibraryFilterUnread = unread.IsChecked == true;
                Settings.LibraryFilterDownloaded = downloaded.IsChecked == true;
                Settings.LibraryFilterKind = kinds[media.SelectedIndex];
                Settings.LibraryFilterSources = sources.SelectedItems.Cast<ListViewItem>().Select(item => (string)item.Tag).ToArray();
                Settings.GridColumns = columns.SelectedIndex;
                Settings.BadgeUnread = badgeUnread.IsChecked == true;
                Settings.BadgeDownloaded = badgeDownloaded.IsChecked == true;
                Settings.BadgeSource = badgeSource.IsChecked == true;
                await Settings.FlushAsync();
                await Refresh();
            }
            catch { status.Text = L.Tr("保存失败，请重试"); }
            finally { editing = false; EnableToolbar(true); }
        }

        async Task Edit(int operation)
        {
            var works = targets.Where(w => selected.Contains(w.Uid)).ToList();
            if (editing || operation < 0 || works.Count == 0) return;
            if (operation == 1 && Settings.Incognito) { status.Text = L.Tr("无痕模式下无法更改已读状态"); return; }
            editing = true;
            EnableToolbar(false);
            try
            {
                if (operation == 3)
                {
                    string message = "";
                    foreach (var from in works)
                    {
                        var outcome = await Migrate(from);
                        if (outcome is null) { message = status.Text; break; }
                        selected.Remove(from.Uid);
                        message = outcome;
                    }
                    selecting = selected.Count > 0;
                    await Refresh();
                    status.Text = message;
                    return;
                }
                FavoriteEdit action;
                if (operation == 0)
                {
                    var groups = await library.GetCategoriesAsync();
                    var group = new ComboBox { Header = L.Tr("分类"), ItemsSource = groups.Select(g => g.Name).ToList() };
                    var name = new TextBox { Header = L.Tr("新建分类") };
                    var fields = new StackPanel { Spacing = 8, Children = { group, name } };
                    var dialog = new ContentDialog { XamlRoot = layout.XamlRoot, Title = L.Tr("分类"), Content = fields,
                        PrimaryButtonText = L.Tr("保存"), CloseButtonText = L.Tr("取消"), IsPrimaryButtonEnabled = false };
                    void Validate() => dialog.IsPrimaryButtonEnabled = !string.IsNullOrWhiteSpace(name.Text) || group.SelectedIndex >= 0;
                    name.TextChanged += (_, _) => Validate();
                    group.SelectionChanged += (_, _) => Validate();
                    if (await dialog.ShowAsync() != ContentDialogResult.Primary) return;
                    if (!string.IsNullOrWhiteSpace(name.Text))
                    {
                        var newName = name.Text.Trim();
                        await library.CreateCategoryAsync(newName);
                        action = new FavoriteEdit.AddCategory((await library.GetCategoriesAsync()).Single(g => g.Name == newName).Id);
                    }
                    else if (group.SelectedIndex >= 0) action = new FavoriteEdit.AddCategory(groups[group.SelectedIndex].Id);
                    else return;
                }
                else if (operation == 1) action = new FavoriteEdit.MarkRead();
                else
                {
                    var question = L.Tr("取消收藏 {value0} 部作品？").Replace("{value0}", works.Count.ToString());
                    if (await Dialog("取消收藏", new TextBlock { Text = question }, "取消收藏") != ContentDialogResult.Primary) return;
                    action = new FavoriteEdit.Remove();
                }
                await library.EditFavoritesAsync(works, action);
                selected.Clear();
                selecting = false;
                await Refresh();
            }
            catch (InvalidOperationException error) when (error.Message == "incognito_read_state")
            { status.Text = L.Tr("无痕模式下无法更改已读状态"); }
            catch { status.Text = L.Tr("保存失败，请重试"); }
            finally { editing = false; EnableToolbar(true); }
        }

        async Task<string?> Migrate(WorkItem from)
        {
            var sources = AppHost.Instance.Sources;
            var sites = sources.AllSources.Where(s => s.Enabled && s.Key != from.Source && s.Manifest.Type == from.MediaKind
                && s.Manifest.Capabilities.Search && s.Manifest.Capabilities.Detail).ToList();
            if (sites.Count == 0) { status.Text = L.Tr("没有结果"); return null; }
            var site = new ComboBox { Header = L.Tr("站点"), ItemsSource = sites.Select(s => s.Manifest.Name).ToArray(), SelectedIndex = 0 };
            var query = new TextBox { Header = L.Tr("搜索"), Text = from.Title };
            var fields = new StackPanel { Spacing = 8, Children = { new TextBlock { Text = from.Title }, site, query } };
            if (await Dialog("迁移到其他站点", fields, "搜索") != ContentDialogResult.Primary || string.IsNullOrWhiteSpace(query.Text)) return null;
            var destination = sites[site.SelectedIndex];
            using var pending = new CancellationTokenSource();
            void Leave(object sender, RoutedEventArgs args) => pending.Cancel();
            layout.Unloaded += Leave;
            try
            {
                Task<bool> Review(SiteVerification url, CancellationToken token) => SiteReview.ShowAsync(reviewHost, window, url, token);
                var results = new List<WorkItem>();
                WorkPage page;
                int number = 1;
                string? cursor = null;
                WorkItem target;
                while (true)
                {
                    page = await sources.SearchSourceAsync(destination.Key, query.Text.Trim(), number, cursor, ct: pending.Token, review: Review);
                    pending.Token.ThrowIfCancellationRequested();
                    results.AddRange(page.Items);
                    if (results.Count == 0 && !page.HasNext) { status.Text = L.Tr("没有结果"); return null; }
                    var choices = new ListView { MaxHeight = 320, ItemsSource = results.Select(w => w.Title).ToArray() };
                    var dialog = new ContentDialog { XamlRoot = layout.XamlRoot, Title = destination.Manifest.Name, Content = choices,
                        PrimaryButtonText = L.Tr("下一步"), SecondaryButtonText = page.HasNext ? L.Tr("加载更多") : "",
                        CloseButtonText = L.Tr("取消"), IsPrimaryButtonEnabled = false };
                    choices.SelectionChanged += (_, _) => dialog.IsPrimaryButtonEnabled = choices.SelectedIndex >= 0;
                    var choice = await dialog.ShowAsync();
                    if (choice == ContentDialogResult.None) return null;
                    if (choice == ContentDialogResult.Primary) { target = results[choices.SelectedIndex]; break; }
                    number++;
                    cursor = page.Cursor;
                }
                var detail = await sources.FetchDetailAsync(destination.Key, target.Id, target, pending.Token, Review);
                pending.Token.ThrowIfCancellationRequested();
                if (detail.Item.Id != target.Id) throw new InvalidDataException();
                var categories = new CheckBox { Content = L.Tr("复制分类"), IsChecked = true };
                var copyProgress = !Settings.Incognito && from.MediaKind != "game";
                var progress = new CheckBox { Content = L.Tr("复制已读章节"), IsChecked = copyProgress, IsEnabled = copyProgress };
                var options = new StackPanel { Spacing = 8, Children = { new TextBlock { Text = from.Title + " → " + detail.Item.Title }, categories, progress } };
                var confirm = new ContentDialog { XamlRoot = layout.XamlRoot, Title = L.Tr("迁移到其他站点"), Content = options,
                    PrimaryButtonText = L.Tr("迁移"), SecondaryButtonText = L.Tr("复制"), CloseButtonText = L.Tr("取消") };
                var answer = await confirm.ShowAsync();
                if (answer == ContentDialogResult.None) return null;
                bool remove = answer == ContentDialogResult.Primary;
                var removed = await library.MigrateFavoriteAsync(from, detail, destination.Manifest.Category, categories.IsChecked == true,
                    progress.IsChecked == true && !Settings.Incognito, remove, pending.Token);
                return L.Tr(removed ? "已迁移到新的站点" : remove ? "已复制到新的站点；未匹配的进度保留在原收藏中" : "已复制到新的站点");
            }
            finally { layout.Unloaded -= Leave; }
        }

        async Task<ContentDialogResult> Dialog(string title, FrameworkElement content, string confirm) =>
            await new ContentDialog { XamlRoot = layout.XamlRoot, FlowDirection = layout.FlowDirection, Title = L.Tr(title), Content = new ScrollViewer { Content = content },
                PrimaryButtonText = L.Tr(confirm), CloseButtonText = L.Tr("取消"),
                DefaultButton = confirm is "清空" or "删除" or "取消收藏" ? ContentDialogButton.Close : ContentDialogButton.None }.ShowAsync();
    }

    private static FrameworkElement SiteShelf(WorkNavigationCallbacks navigation)
    {
        var manager = AppHost.Instance.Sources;
        var sources = manager.AllSources.Where(site => site.Enabled &&
            site.Manifest.RawManifest["capabilities"]?["favorites"]?.GetValue<bool>() == true).ToArray();
        var root = new StackPanel { Padding = new Thickness(24), Spacing = 12 };
        var scroll = new ScrollViewer { Content = root };
        var site = new ComboBox { ItemsSource = sources.Select(s => s.Manifest.Name).ToList(), PlaceholderText = L.Tr("选择站点"), SelectedIndex = -1 };
        var folder = new ComboBox { Visibility = Visibility.Collapsed };
        var search = new TextBox { PlaceholderText = L.Tr("搜索已加载的收藏"), MinWidth = 200 };
        scroll.Tag = new MainWindow.LocalSearchPage(() => search.Focus(FocusState.Keyboard));
        var tools = new FlowWrapPanel { HorizontalSpacing = 8, VerticalSpacing = 8 };
        var status = new TextBlock { TextWrapping = TextWrapping.Wrap };
        var cards = CreateCardGrid(Settings.GridColumns, scroll);
        var list = new StackPanel { Spacing = 8 };
        var more = new Button { Content = L.Tr("加载更多"), Visibility = Visibility.Collapsed };
        var login = new Button { Content = L.Tr("去登录"), Visibility = Visibility.Collapsed };
        login.Click += async (_, _) =>
        {
            if (scroll.XamlRoot is { } root && site.SelectedIndex >= 0)
                await SiteAccountDialog.ShowAsync(root, sources[site.SelectedIndex]);
        };
        search.IsEnabled = false;
        var works = new List<WorkItem>();
        var folders = new List<(string Id, string Name)>();
        var seen = new HashSet<string>(StringComparer.Ordinal);
        int page = 0;
        string? cursor = null;
        bool resetting = false;
        CancellationTokenSource? pending = null;
        void Render()
        {
            cards.Children.Clear();
            list.Children.Clear();
            var width = ComputeCardWidth(scroll, Settings.GridColumns);
            foreach (var item in works.Where(row => row.Title.Contains(search.Text.Trim(), StringComparison.CurrentCultureIgnoreCase)
                && !AppHost.Instance.CurrentBlockEngine.IsBlocked(row)))
            {
                if (Settings.LibraryGrid) cards.Children.Add(WorkCardBuilder.CreateCard(item, navigation, width, aspectRatio: 0.7));
                else list.Children.Add(WorkCardBuilder.CreateListRow(item, navigation));
            }
            status.Text = cards.Children.Count + list.Children.Count == 0 ? L.Tr("暂无内容") : "";
        }
        async Task Load(bool resetSite, bool append = false)
        {
            if (site.SelectedIndex < 0) return;
            pending?.Cancel();
            login.Visibility = Visibility.Collapsed;
            using var request = new CancellationTokenSource();
            pending = request;
            var ct = request.Token;
            more.IsEnabled = false;
            more.Visibility = Visibility.Collapsed;
            if (!append) { works.Clear(); seen.Clear(); page = 0; cursor = null; Render(); }
            status.Text = L.Tr("正在加载");
            try
            {
                var key = sources[site.SelectedIndex].Key;
                if (resetSite)
                {
                    folder.Visibility = Visibility.Collapsed;
                    var previous = folder.SelectedIndex > 0 ? folders[folder.SelectedIndex - 1].Id : null;
                    var groups = await manager.SiteFoldersAsync(key, ct);
                    ct.ThrowIfCancellationRequested();
                    resetting = true;
                    folders = groups;
                    folder.ItemsSource = new[] { L.Tr("全部收藏") }.Concat(groups.Select(x => x.Name)).ToList();
                    folder.SelectedIndex = previous == null ? 0 : groups.ToList().FindIndex(g => g.Id == previous) + 1;
                    folder.Visibility = groups.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
                    resetting = false;
                }
                var group = folder.SelectedIndex > 0 ? folders[folder.SelectedIndex - 1].Id : null;
                var result = await manager.SiteFavoritesAsync(key, group, page + 1, cursor, ct);
                ct.ThrowIfCancellationRequested();
                page++;
                works.AddRange(result.Items.Where(row => seen.Add(row.Uid)));
                Render();
                if (result.HasNext && (result.Cursor == null || result.Cursor != cursor)) more.Visibility = Visibility.Visible;
                cursor = result.Cursor;
                more.Content = L.Tr("加载更多");
            }
            catch (Exception) when (ct.IsCancellationRequested) { }
            catch (Exception error)
            {
                bool needsLogin = error is SourceError { Code: "LOGIN_REQUIRED" or "AUTH" } or SourceError { Status: 401 };
                status.Text = L.Tr(needsLogin ? "登录后可使用原站收藏" : "操作失败，请重试");
                login.Visibility = needsLogin ? Visibility.Visible : Visibility.Collapsed;
                more.Content = L.Tr("重试");
                more.Visibility = Visibility.Visible;
            }
            finally { if (pending == request) { more.IsEnabled = true; pending = null; } }
        }
        var refresh = ParkKit.TonalButton(L.Tr("刷新"), onClick: () => _ = Load(true));
        refresh.IsEnabled = false;
        site.SelectionChanged += (_, _) =>
        {
            refresh.IsEnabled = search.IsEnabled = site.SelectedIndex >= 0;
            resetting = true;
            folder.SelectedIndex = -1;
            resetting = false;
            search.Text = "";
            _ = Load(true);
        };
        folder.SelectionChanged += (_, _) => { if (!resetting) _ = Load(false); };
        search.TextChanged += (_, _) => { if (pending == null) Render(); };
        more.Click += (_, _) => _ = Load(folder.Visibility != Visibility.Visible && page == 0, page > 0);
        tools.Children.Add(site);
        tools.Children.Add(folder);
        tools.Children.Add(search);
        tools.Children.Add(refresh);
        tools.Children.Add(login);
        root.Children.Add(ParkKit.SerifHeader(L.Tr("原站收藏"), 26));
        root.Children.Add(tools);
        root.Children.Add(cards);
        root.Children.Add(list);
        root.Children.Add(status);
        root.Children.Add(more);
        void Changed(string key) => scroll.DispatcherQueue.TryEnqueue(() =>
        {
            if (scroll.IsLoaded && site.SelectedIndex >= 0 && sources[site.SelectedIndex].Key == key) _ = Load(true);
        });
        scroll.Loaded += (_, _) =>
        {
            manager.AccountChanged += Changed;
            if (site.SelectedIndex >= 0) _ = Load(true);
        };
        scroll.Unloaded += (_, _) => { manager.AccountChanged -= Changed; pending?.Cancel(); };
        return scroll;
    }

    private static double ComputeCardWidth(ScrollViewer scroll, int columns)
    {
        var viewport = scroll.ActualWidth > 100 ? scroll.ActualWidth - 48 : 960;
        var count = columns > 0 ? columns : CoverLayoutHelper.ComputeGridColumns(viewport, 0.7);
        const double gap = 12;
        return Math.Max(148, Math.Floor((viewport - Math.Max(0, count - 1) * gap) / count));
    }

    private static FlowWrapPanel CreateCardGrid(int columns, ScrollViewer scroll)
    {
        var panel = new FlowWrapPanel { HorizontalSpacing = 12, VerticalSpacing = 16 };
        void Reflow()
        {
            var width = ComputeCardWidth(scroll, columns);
            foreach (var child in panel.Children)
            {
                if (child is FrameworkElement el && Math.Abs(el.Width - width) > 0.5)
                    el.Width = width;
            }
        }
        scroll.SizeChanged += (_, _) =>
        {
            if (panel.IsLoaded) Reflow();
        };
        panel.Loaded += (_, _) => Reflow();
        return panel;
    }

    private static long SortValue(FavoriteWorkEntry work, JsonNode? stats) =>
        Settings.LibrarySort switch { "updated" => (long?)stats?["updated"] ?? 0, "read" => work.LastRead, _ => work.FavoritedAt ?? 0 };
}
