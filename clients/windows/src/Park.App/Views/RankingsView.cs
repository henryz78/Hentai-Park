using System.Text.Json.Nodes;
using System.Text.RegularExpressions;
using Microsoft.UI.Text;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Park.App.Controls;
using Park.App.Services;
using Park.App.Shell;
using Park.App.Theme;
using Park.Core.Configuration;
using Park.Core.Localization;
using Park.Core.Models;
using Park.Engine.Network;
using Park.Engine.Sources;
using Windows.System;

namespace Park.App.Views;

internal sealed class RankingsView : UserControl
{
    private static readonly string[] SectionOrder = ["market", "site"];
    private static readonly string[] KindOrder = ["work", "actress", "genre", "seller"];

    private readonly MainWindow _window;
    private readonly DiscoveryTitles _titles = new();
    private readonly List<RankingBoard> _allBoards;
    private readonly List<string> _categories;
    private readonly StackPanel _body = new() { Spacing = 14 };
    private readonly StackPanel _selectorCardContent = new() { Spacing = 12 };
    private readonly FlowWrapPanel _boardSelectors = new() { HorizontalSpacing = 12, VerticalSpacing = 10 };
    private readonly FlowWrapPanel _optionSelectors = new() { HorizontalSpacing = 12, VerticalSpacing = 10 };
    private readonly TextBlock _metricText = new()
    {
        FontFamily = ParkTheme.SansFont,
        FontSize = 13,
        Foreground = ParkTheme.Current.OnSurfaceVariant,
        TextWrapping = TextWrapping.Wrap,
        Visibility = Visibility.Collapsed,
    };
    private readonly TextBlock _hiddenNotice = new()
    {
        FontFamily = ParkTheme.SansFont,
        FontSize = 13,
        Foreground = ParkTheme.Current.OnSurfaceVariant,
        HorizontalAlignment = HorizontalAlignment.Center,
        Visibility = Visibility.Collapsed,
    };
    private readonly StackPanel _rows = new() { Spacing = 0 };
    private readonly StackPanel _footer = new() { Spacing = 10, HorizontalAlignment = HorizontalAlignment.Center };
    private readonly Button _blockedButton;
    private readonly Button _refreshButton;
    private readonly Button _configButton;

    private readonly Dictionary<string, Func<JsonNode?>> _optionReaders = [];
    private readonly List<WorkItem> _loadedItems = [];
    private readonly HashSet<string> _seen = new(StringComparer.Ordinal);
    private readonly HashSet<string> _cursors = new(StringComparer.Ordinal);

    private RankingBoard? _board;
    private JsonObject? _options;
    private JsonNode? _cursor;
    private int _page = 1, _offset;
    private bool _hasNext = true;
    private bool _showBlocked;
    private bool _suppressSelectors;
    private int _generation;
    private CancellationTokenSource? _pending;
    private CancellationTokenSource? _lifetime;

    internal RankingsView(MainWindow window, RankingBoard board)
        : this(window, board.Category, board) { }

    internal RankingsView(MainWindow window, string? initialDomain = null, RankingBoard? initialBoard = null)
    {
        _window = window;
        _allBoards = AppHost.Instance.Sources.RankingBoards()
            .Where(b => SectionOrder.Contains(b.Section) && KindOrder.Contains(b.Kind))
            .ToList();
        var domainOrder = AppSettings.Instance.DomainOrder;
        _categories = domainOrder.Concat(_allBoards.Select(b => b.Category))
            .Distinct(StringComparer.Ordinal)
            .Where(cat => _allBoards.Any(b => b.Category == cat))
            .ToList();

        _blockedButton = ParkKit.CompactIconButton("\uED1A", L.Tr("显示已屏蔽内容"), ToggleBlocked);
        _refreshButton = ParkKit.CompactIconButton("\uE72C", L.Tr("刷新"), () => _ = LoadAsync(reset: true));
        _configButton = ParkKit.CompactIconButton("\uE713", L.Tr("排行榜配置"), () => _ = OpenConfigurationAsync());
        _configButton.IsEnabled = _allBoards.Count > 0;

        var header = new Grid { ColumnSpacing = 12 };
        header.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        header.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        header.Children.Add(ParkKit.SerifHeader(L.Tr("排行榜"), 26));

        var tools = new StackPanel
        {
            Orientation = Orientation.Horizontal,
            Spacing = 6,
            VerticalAlignment = VerticalAlignment.Center,
            Children = { _titles.Controls, _blockedButton, _refreshButton, _configButton },
        };
        Grid.SetColumn(tools, 1);
        header.Children.Add(tools);
        _body.Children.Add(header);

        if (_allBoards.Count == 0)
        {
            _body.Children.Add(ParkKit.EmptyState(
                "\uE8CB",
                L.Tr("暂无可用排行榜"),
                L.Tr("在站点管理中启用或安装站点"),
                ParkKit.TonalButton(L.Tr("查看全部"), onClick: () => _window.OpenSourceManagement())));
        }
        else
        {
            var c = ParkTheme.Current;
            _selectorCardContent.Children.Add(_boardSelectors);
            _selectorCardContent.Children.Add(_optionSelectors);
            _selectorCardContent.Children.Add(_metricText);
            var selectorCard = new Border
            {
                Background = c.Card,
                BorderBrush = c.OutlineVariant,
                BorderThickness = new Thickness(1),
                CornerRadius = new CornerRadius(12),
                Padding = new Thickness(16, 14, 16, 14),
                Child = _selectorCardContent,
            };
            _body.Children.Add(selectorCard);
            _body.Children.Add(_hiddenNotice);
            _body.Children.Add(_rows);
            _body.Children.Add(_footer);

            var saved = AppSettings.Instance.GetRankingSelection();
            var startCategory = !string.IsNullOrWhiteSpace(initialDomain) && _categories.Contains(initialDomain)
                ? initialDomain
                : saved["category"]?.ToString() is { Length: > 0 } savedCat && _categories.Contains(savedCat)
                    ? savedCat
                    : _categories[0];
            _board = initialBoard is not null && _allBoards.Any(b => b.Id == initialBoard.Id)
                ? initialBoard
                : ChooseBoard(saved, startCategory);
            RebuildBoardSelectors();
        }

        var container = new Grid { Padding = new Thickness(24, 18, 24, 36) };
        container.Children.Add(_body);
        SizeChanged += (_, e) =>
        {
            var compact = e.NewSize.Width < 720;
            container.Padding = compact ? new Thickness(16, 14, 16, 28) : new Thickness(24, 18, 24, 36);
        };

        Content = new ScrollViewer { Content = container };
        Loaded += (_, _) =>
        {
            _lifetime = new CancellationTokenSource();
            if (_board != null && _loadedItems.Count == 0 && _pending == null)
                _ = LoadAsync(reset: true);
        };
        Unloaded += (_, _) =>
        {
            _lifetime?.Cancel();
            _lifetime?.Dispose();
            _lifetime = null;
            _pending?.Cancel();
            _pending = null;
        };
    }

    private string TranslateBoard(RankingBoard board, string value) => L.TranslatePlugin(board.Source.I18n, value);
    private static string SectionLabel(string section) => L.Tr(section == "market" ? "市场排行榜" : "站点排行榜");
    private static string KindLabel(string kind) => L.Tr(kind switch
    {
        "actress" => "女优榜",
        "genre" => "分类榜",
        "seller" => "卖家榜",
        _ => "作品榜",
    });

    private RankingBoard ChooseBoard(JsonObject saved, string category, string? section = null, string? kind = null)
    {
        var nav = saved["navigation"] as JsonObject;
        var inCat = _allBoards.Where(b => b.Category == category).ToList();
        var sections = SectionOrder.Where(s => inCat.Any(b => b.Section == s)).ToList();
        var preferredSection = section ?? nav?[$"section-{category}"]?.ToString() ?? saved["section"]?.ToString() ?? "market";
        var activeSection = sections.Contains(preferredSection) ? preferredSection : sections[0];
        var inSection = inCat.Where(b => b.Section == activeSection).ToList();
        var kinds = KindOrder.Where(k => inSection.Any(b => b.Kind == k)).ToList();
        var preferredKind = kind ?? nav?[$"kind-{category}-{activeSection}"]?.ToString() ?? saved["kind"]?.ToString() ?? "work";
        var activeKind = kinds.Contains(preferredKind) ? preferredKind : kinds[0];
        var matching = inSection.Where(b => b.Kind == activeKind).ToList();
        var preferredId = nav?[$"board-{category}-{activeSection}-{activeKind}"]?.ToString() ?? saved["selected"]?.ToString();
        return matching.FirstOrDefault(b => b.Id == preferredId) ?? matching[0];
    }

    private static JsonObject EnsureGroup(JsonObject root, string name)
    {
        if (root[name] is JsonObject existing) return existing;
        var created = new JsonObject();
        root[name] = created;
        return created;
    }

    private static void RememberBoard(JsonObject state, RankingBoard board)
    {
        state["category"] = board.Category;
        state["section"] = board.Section;
        state["kind"] = board.Kind;
        state["selected"] = board.Id;
        var nav = EnsureGroup(state, "navigation");
        nav[$"section-{board.Category}"] = board.Section;
        nav[$"kind-{board.Category}-{board.Section}"] = board.Kind;
        nav[$"board-{board.Category}-{board.Section}-{board.Kind}"] = board.Id;
    }

    private void SelectBoard(RankingBoard next)
    {
        if (_board?.Id == next.Id) return;
        _board = next;
        AppSettings.Instance.UpdateRankingSelection(state => RememberBoard(state, next));
        _options = null;
        _optionReaders.Clear();
        _optionSelectors.Children.Clear();
        RebuildBoardSelectors();
        _ = LoadAsync(reset: true);
    }

    private void RebuildBoardSelectors()
    {
        if (_board == null) return;
        _suppressSelectors = true;
        try
        {
            _boardSelectors.Children.Clear();
            var board = _board;

            var catBox = new ComboBox { Header = L.Tr("分类"), MinWidth = 140, MaxWidth = 240 };
            foreach (var cat in _categories) catBox.Items.Add(L.DomainDisplayName(cat));
            catBox.SelectedIndex = Math.Max(0, _categories.IndexOf(board.Category));
            catBox.SelectionChanged += (_, _) =>
            {
                if (_suppressSelectors || catBox.SelectedIndex < 0) return;
                var chosenCat = _categories[catBox.SelectedIndex];
                if (chosenCat != _board?.Category)
                    SelectBoard(ChooseBoard(AppSettings.Instance.GetRankingSelection(), chosenCat));
            };
            _boardSelectors.Children.Add(catBox);

            var inCat = _allBoards.Where(b => b.Category == board.Category).ToList();
            var sections = SectionOrder.Where(s => inCat.Any(b => b.Section == s)).ToList();
            var secBox = new ComboBox { Header = L.Tr("来源"), MinWidth = 140, MaxWidth = 220 };
            foreach (var s in sections) secBox.Items.Add(SectionLabel(s));
            secBox.SelectedIndex = Math.Max(0, sections.IndexOf(board.Section));
            secBox.SelectionChanged += (_, _) =>
            {
                if (_suppressSelectors || secBox.SelectedIndex < 0 || _board == null) return;
                var chosenSec = sections[secBox.SelectedIndex];
                if (chosenSec != _board.Section)
                    SelectBoard(ChooseBoard(AppSettings.Instance.GetRankingSelection(), _board.Category, section: chosenSec));
            };
            _boardSelectors.Children.Add(secBox);

            var inSection = inCat.Where(b => b.Section == board.Section).ToList();
            var kinds = KindOrder.Where(k => inSection.Any(b => b.Kind == k)).ToList();
            var kindBox = new ComboBox { Header = L.Tr("类型"), MinWidth = 130, MaxWidth = 200 };
            foreach (var k in kinds) kindBox.Items.Add(KindLabel(k));
            kindBox.SelectedIndex = Math.Max(0, kinds.IndexOf(board.Kind));
            kindBox.SelectionChanged += (_, _) =>
            {
                if (_suppressSelectors || kindBox.SelectedIndex < 0 || _board == null) return;
                var chosenKind = kinds[kindBox.SelectedIndex];
                if (chosenKind != _board.Kind)
                    SelectBoard(ChooseBoard(AppSettings.Instance.GetRankingSelection(), _board.Category, _board.Section, chosenKind));
            };
            _boardSelectors.Children.Add(kindBox);

            var matching = inSection.Where(b => b.Kind == board.Kind).ToList();
            var boardBox = new ComboBox { Header = L.Tr("榜单"), MinWidth = 200, MaxWidth = 340 };
            foreach (var item in matching) boardBox.Items.Add($"{item.Source.Name} · {TranslateBoard(item, item.Label)}");
            boardBox.SelectedIndex = Math.Max(0, matching.FindIndex(b => b.Id == board.Id));
            boardBox.SelectionChanged += (_, _) =>
            {
                if (_suppressSelectors || boardBox.SelectedIndex < 0) return;
                var chosen = matching[boardBox.SelectedIndex];
                if (chosen.Id != _board?.Id) SelectBoard(chosen);
            };
            _boardSelectors.Children.Add(boardBox);

            var metric = TranslateBoard(board, board.Metric);
            _metricText.Text = metric;
            _metricText.Visibility = string.IsNullOrWhiteSpace(metric) ? Visibility.Collapsed : Visibility.Visible;
        }
        finally
        {
            _suppressSelectors = false;
        }
    }

    private void BuildFilters(RankingBoard board, JsonArray definitions, Dictionary<(string, string), string> labels)
    {
        _optionReaders.Clear();
        _optionSelectors.Children.Clear();
        var savedAll = AppSettings.Instance.GetRankingSelection();
        var savedBoard = savedAll["options"] is JsonObject map ? map[board.Id] as JsonObject : null;
        var hasManualTrigger = false;

        foreach (var option in definitions.OfType<JsonObject>())
        {
            var key = option["key"]?.ToString();
            if (string.IsNullOrWhiteSpace(key)) continue;
            var label = TranslateBoard(board, option["label"]?.ToString() ?? key);
            var fallback = option["default"];
            var choices = (option["values"] as JsonArray)?.OfType<JsonObject>().ToList() ?? [];
            var savedVal = savedBoard?[key];
            string Choice(JsonObject row)
            {
                var name = row["label"]?.ToString() ?? row["value"]?.ToString() ?? "";
                return labels.GetValueOrDefault((key, name)) ?? TranslateBoard(board, name);
            }

            switch (option["type"]?.ToString())
            {
                case "multi":
                    if (choices.Count == 0) continue;
                    var initialMulti = savedVal is JsonArray sa && sa.All(v => choices.Any(c => JsonNode.DeepEquals(v, c["value"])))
                        ? sa
                        : fallback as JsonArray ?? new JsonArray();
                    var selectedFlags = choices.Select(c => initialMulti.Any(v => JsonNode.DeepEquals(v, c["value"]))).ToArray();
                    var multiGroup = new StackPanel { Spacing = 6 };
                    multiGroup.Children.Add(new TextBlock
                    {
                        Text = label,
                        FontFamily = ParkTheme.SansFont,
                        FontSize = 12,
                        Foreground = ParkTheme.Current.OnSurfaceVariant,
                    });
                    var chips = new FlowWrapPanel { HorizontalSpacing = 6, VerticalSpacing = 6 };
                    for (var i = 0; i < choices.Count; i++)
                    {
                        var idx = i;
                        var chip = ParkKit.TonalButton(Choice(choices[idx]), selected: selectedFlags[idx]);
                        chip.Click += (_, _) =>
                        {
                            selectedFlags[idx] = !selectedFlags[idx];
                            ParkKit.SetTonalButtonSelection(chip, selectedFlags[idx]);
                            _ = LoadAsync(reset: true);
                        };
                        chips.Children.Add(chip);
                    }
                    multiGroup.Children.Add(chips);
                    _optionSelectors.Children.Add(multiGroup);
                    _optionReaders[key] = () => new JsonArray(
                        choices.Where((_, i) => selectedFlags[i]).Select(c => c["value"]?.DeepClone()).ToArray());
                    break;

                case "switch":
                    var initialFlag = savedVal?.GetValue<bool>() ?? fallback?.GetValue<bool>() ?? false;
                    var toggle = new CheckBox { Content = label, IsChecked = initialFlag, VerticalAlignment = VerticalAlignment.Bottom };
                    toggle.Checked += (_, _) => _ = LoadAsync(reset: true);
                    toggle.Unchecked += (_, _) => _ = LoadAsync(reset: true);
                    _optionSelectors.Children.Add(toggle);
                    _optionReaders[key] = () => JsonValue.Create(toggle.IsChecked == true);
                    break;

                case "text":
                    var text = new TextBox { Header = label, Text = savedVal?.ToString() ?? fallback?.ToString() ?? "", MinWidth = 140 };
                    _optionSelectors.Children.Add(text);
                    _optionReaders[key] = () => JsonValue.Create(text.Text);
                    hasManualTrigger = true;
                    break;

                case "number":
                    var initialNum = savedVal?.GetValue<double>() ?? fallback?.GetValue<double>() ?? 0;
                    var number = new NumberBox
                    {
                        Header = label,
                        Value = initialNum,
                        Minimum = option["min"]?.GetValue<double>() ?? double.MinValue,
                        Maximum = option["max"]?.GetValue<double>() ?? double.MaxValue,
                        SpinButtonPlacementMode = NumberBoxSpinButtonPlacementMode.Inline,
                    };
                    _optionSelectors.Children.Add(number);
                    _optionReaders[key] = () => double.IsFinite(number.Value) ? JsonValue.Create(number.Value) : fallback?.DeepClone();
                    hasManualTrigger = true;
                    break;

                default:
                    if (choices.Count == 0) continue;
                    var select = new ComboBox { Header = label, MinWidth = 140, MaxWidth = 280 };
                    foreach (var c in choices) select.Items.Add(Choice(c));
                    var savedIdx = savedVal is not null ? choices.FindIndex(c => JsonNode.DeepEquals(savedVal, c["value"])) : -1;
                    var defaultIdx = choices.FindIndex(c => JsonNode.DeepEquals(fallback, c["value"]));
                    select.SelectedIndex = savedIdx >= 0 ? savedIdx : Math.Max(0, defaultIdx);
                    select.SelectionChanged += (_, _) =>
                    {
                        if (!_suppressSelectors) _ = LoadAsync(reset: true);
                    };
                    _optionSelectors.Children.Add(select);
                    _optionReaders[key] = () => choices[Math.Clamp(select.SelectedIndex, 0, choices.Count - 1)]["value"]?.DeepClone();
                    break;
            }
        }
        if (hasManualTrigger)
        {
            var apply = ParkKit.PrimaryButton(L.Tr("筛选"), onClick: () => _ = LoadAsync(reset: true));
            apply.VerticalAlignment = VerticalAlignment.Bottom;
            _optionSelectors.Children.Add(apply);
        }
        _optionSelectors.Visibility = _optionSelectors.Children.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
    }

    private void ToggleBlocked()
    {
        _showBlocked = !_showBlocked;
        var tooltip = L.Tr(_showBlocked ? "隐藏已屏蔽内容" : "显示已屏蔽内容");
        var c = ParkTheme.Current;
        var fg = _showBlocked ? c.OnSecondaryContainer : c.OnSurfaceVariant;
        _blockedButton.Content = new FontIcon { Glyph = _showBlocked ? "\uE7B3" : "\uED1A", FontSize = 14, Foreground = fg };
        _blockedButton.Background = _showBlocked ? c.SecondaryContainer : new SolidColorBrush(Windows.UI.Color.FromArgb(0, 0, 0, 0));
        _blockedButton.Foreground = fg;
        ToolTipService.SetToolTip(_blockedButton, tooltip);
        AutomationProperties.SetName(_blockedButton, tooltip);
        RenderVisibleRows();
    }

    private void RenderVisibleRows()
    {
        _rows.Children.Clear();
        if (_board == null) return;
        var blocker = AppHost.Instance.CurrentBlockEngine;
        var visible = _showBlocked ? _loadedItems : _loadedItems.Where(x => !blocker.IsBlocked(x)).ToList();
        var hidden = Math.Max(0, _loadedItems.Count - visible.Count);
        if (hidden > 0)
        {
            _hiddenNotice.Text = L.Tr("（已屏蔽 {value0} 部）").Replace("{value0}", hidden.ToString());
            _hiddenNotice.Visibility = Visibility.Visible;
        }
        else
        {
            _hiddenNotice.Visibility = Visibility.Collapsed;
        }
        foreach (var item in visible) _rows.Children.Add(RenderRow(_board, item));
    }

    private async Task LoadAsync(SiteVerification? resume = null, bool reset = false)
    {
        if (_lifetime == null || _board == null) return;
        var board = _board;
        if (reset)
        {
            _pending?.Cancel();
            _pending = null;
            _generation++;
        }
        else if (_pending != null) return;

        var gen = _generation;
        using var request = CancellationTokenSource.CreateLinkedTokenSource(_lifetime.Token);
        _pending = request;
        _footer.Children.Clear();
        _footer.Children.Add(new ProgressRing
        {
            IsActive = true,
            Width = 28,
            Height = 28,
            Margin = new Thickness(0, 16, 0, 16),
            HorizontalAlignment = HorizontalAlignment.Center,
        });

        try
        {
            var sources = AppHost.Instance.Sources;
            if (_options == null)
            {
                _suppressSelectors = true;
                var definitions = await sources.RankingOptionsAsync(board, request.Token, resume);
                request.Token.ThrowIfCancellationRequested();
                if (gen != _generation || _board?.Id != board.Id) return;
                var labels = await DetailTagMenu.ReadChoicesAsync(board.Source.Key,
                    definitions.OfType<JsonObject>().SelectMany(option =>
                        (option["values"] as JsonArray ?? []).OfType<JsonObject>().Select(row =>
                            (option["key"]?.ToString() ?? "", row["label"]?.ToString() ?? ""))), request.Token);
                request.Token.ThrowIfCancellationRequested();
                if (gen != _generation || _board?.Id != board.Id) return;
                BuildFilters(board, definitions, labels);
                _suppressSelectors = false;
                resume = null;
                reset = true;
            }
            if (reset)
            {
                var selected = new JsonObject();
                foreach (var (name, read) in _optionReaders) selected[name] = read();
                _options = selected;
                AppSettings.Instance.UpdateRankingSelection(state =>
                {
                    RememberBoard(state, board);
                    EnsureGroup(state, "options")[board.Id] = selected.DeepClone();
                });
                _loadedItems.Clear();
                _rows.Children.Clear();
                _hiddenNotice.Visibility = Visibility.Collapsed;
                _seen.Clear();
                _cursors.Clear();
                _page = 1;
                _offset = 0;
                _cursor = null;
                _hasNext = true;
            }
            if (!_hasNext)
            {
                _footer.Children.Clear();
                return;
            }
            var result = await sources.FetchRankingAsync(board, _page, _offset, _cursor, _options!, request.Token, resume);
            request.Token.ThrowIfCancellationRequested();
            if (gen != _generation || _board?.Id != board.Id) return;

            foreach (var item in result.Items)
            {
                if (_seen.Add(item.Uid)) _loadedItems.Add(item);
            }
            _offset += result.Items.Count;
            _page++;
            _cursor = result.Cursor;
            _hasNext = result.HasNext && (_cursor == null || _cursors.Add(_cursor.ToJsonString()));

            RenderVisibleRows();
            _footer.Children.Clear();
            if (_rows.Children.Count == 0 && !_hasNext)
            {
                _footer.Children.Add(ParkKit.EmptyState("\uE8CB", L.Tr("暂无可用排行榜")));
            }
            else if (_hasNext)
            {
                _footer.Children.Add(ParkKit.TonalButton(L.Tr("加载更多"), onClick: () => _ = LoadAsync()));
            }
        }
        catch (Exception) when (request.IsCancellationRequested || gen != _generation)
        {
            _suppressSelectors = false;
        }
        catch (Exception error)
        {
            _suppressSelectors = false;
            if (gen != _generation) return;
            _footer.Children.Clear();
            _footer.Children.Add(new TextBlock
            {
                Text = error is SourceError se
                    ? L.TranslatePlugin(board.Source.I18n, se.RawMessage, se.Params)
                    : L.Tr("排行榜解析失败"),
                Foreground = ParkTheme.Current.OnSurfaceVariant,
                TextWrapping = TextWrapping.Wrap,
                HorizontalAlignment = HorizontalAlignment.Center,
            });
            _footer.Children.Add(VerificationView.Action(error, verified => LoadAsync(verified))
                ?? ParkKit.TonalButton(L.Tr("重试"), onClick: () => _ = LoadAsync()));
        }
        finally
        {
            if (ReferenceEquals(request, _pending)) _pending = null;
        }
    }

    private UIElement RenderRow(RankingBoard board, WorkItem item)
    {
        var c = ParkTheme.Current;
        var data = item.RawJson;
        var rankStr = data["rank"]?.ToString() ?? "";
        var itemKind = data["kind"]?.ToString() is { Length: > 0 } k ? k : board.Kind;
        var subtitle = !string.IsNullOrWhiteSpace(item.Subtitle)
            ? item.Subtitle
            : data["description"]?.ToString() ?? "";
        var workCount = data["workCount"]?.ToString() ?? "";
        var expanded = false;

        Action? openDetail = itemKind == "work" ? () => OpenDetail(board, item) : null;
        Action? openSearch = board.Kind != "seller" && !board.OpensWork ? () => OpenSearch(board, item) : null;
        Uri? externalUri = Uri.TryCreate(data["url"]?.ToString(), UriKind.Absolute, out var parsed) &&
            parsed.Scheme == Uri.UriSchemeHttps && parsed.IsDefaultPort && parsed.UserInfo.Length == 0 &&
            parsed.HostNameType == UriHostNameType.Dns
            ? parsed
            : null;

        var outer = new StackPanel();
        var rowGrid = new Grid { Padding = new Thickness(0, 12, 0, 12) };
        rowGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(44) });
        rowGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });

        var rankBlock = new TextBlock
        {
            Text = rankStr,
            FontFamily = ParkTheme.SansFont,
            FontSize = 16,
            FontWeight = FontWeights.SemiBold,
            Foreground = c.OnSurface,
            VerticalAlignment = VerticalAlignment.Top,
        };
        if (!string.IsNullOrEmpty(rankStr))
            AutomationProperties.SetName(rankBlock, L.Tr("第 {rank} 名").Replace("{rank}", rankStr));
        rowGrid.Children.Add(rankBlock);

        var contentStack = new StackPanel { Spacing = 10 };
        Grid.SetColumn(contentStack, 1);
        rowGrid.Children.Add(contentStack);

        var mainGrid = new Grid { ColumnSpacing = 12 };
        var hasCover = !string.IsNullOrWhiteSpace(item.Cover);
        if (hasCover) mainGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        mainGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        contentStack.Children.Add(mainGrid);

        if (hasCover)
        {
            var coverWidth = board.Category == "jav" ? 120.0 : 76.0;
            var slot = new Border
            {
                Width = coverWidth,
                Height = 104,
                CornerRadius = new CornerRadius(10),
                Background = c.ContainerHigh,
                BorderBrush = c.SubtleBorder,
                BorderThickness = new Thickness(0.8),
                VerticalAlignment = VerticalAlignment.Top,
            };
            slot.EffectiveViewportChanged += (_, e) =>
            {
                var rect = e.EffectiveViewport;
                if (rect.Width <= 0 || rect.Height <= 0 || rect.Bottom <= 0 || rect.Top >= slot.Height)
                    slot.Child = null;
                else if (slot.Child == null)
                {
                    var image = new Image { Stretch = Stretch.Uniform };
                    WorkCardBuilder.BindCover(board.Source, item.Cover, image, forced: item.CoverBlurred, decodePixelWidth: 240);
                    slot.Child = image;
                }
            };
            if (openDetail != null)
            {
                var coverButton = new Button
                {
                    Content = slot,
                    Padding = new Thickness(0),
                    Background = new SolidColorBrush(Windows.UI.Color.FromArgb(0, 0, 0, 0)),
                    BorderThickness = new Thickness(0),
                    VerticalAlignment = VerticalAlignment.Top,
                };
                AutomationProperties.SetName(coverButton, item.Title);
                coverButton.Click += (_, _) => openDetail();
                mainGrid.Children.Add(coverButton);
            }
            else
            {
                mainGrid.Children.Add(slot);
            }
        }

        var infoStack = new StackPanel { Spacing = 10 };
        Grid.SetColumn(infoStack, hasCover ? 1 : 0);
        mainGrid.Children.Add(infoStack);

        var infoTop = new Grid { ColumnSpacing = 8 };
        infoTop.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        if (externalUri != null) infoTop.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

        var titleText = new TextBlock
        {
            Text = item.Title,
            FontFamily = ParkTheme.SansFont,
            FontSize = 14,
            FontWeight = FontWeights.SemiBold,
            Foreground = c.OnSurface,
            TextWrapping = TextWrapping.Wrap,
            MaxLines = 3,
            TextTrimming = TextTrimming.CharacterEllipsis,
        };
        TextBlock? subtitleText = string.IsNullOrWhiteSpace(subtitle) ? null : new TextBlock
        {
            Text = subtitle,
            FontFamily = ParkTheme.SansFont,
            FontSize = 12,
            Foreground = c.OnSurfaceVariant,
            TextWrapping = TextWrapping.Wrap,
            MaxLines = 2,
            TextTrimming = TextTrimming.CharacterEllipsis,
        };
        var textStack = new StackPanel { Spacing = 3 };
        textStack.Children.Add(titleText);
        if (subtitleText != null) textStack.Children.Add(subtitleText);
        if (!string.IsNullOrWhiteSpace(workCount))
        {
            textStack.Children.Add(new TextBlock
            {
                Text = L.Tr("作品数：{count}").Replace("{count}", workCount),
                FontFamily = ParkTheme.SansFont,
                FontSize = 12,
                Foreground = c.OnSurfaceVariant,
            });
        }

        var expandBtn = new Button
        {
            Content = textStack,
            Padding = new Thickness(0),
            Background = new SolidColorBrush(Windows.UI.Color.FromArgb(0, 0, 0, 0)),
            BorderThickness = new Thickness(0),
            HorizontalAlignment = HorizontalAlignment.Stretch,
            HorizontalContentAlignment = HorizontalAlignment.Stretch,
        };
        expandBtn.Click += (_, _) =>
        {
            expanded = !expanded;
            titleText.MaxLines = expanded ? 0 : 3;
            if (subtitleText != null) subtitleText.MaxLines = expanded ? 0 : 2;
        };
        if (itemKind is "work" or "genre") _titles.Bind(expandBtn, titleText);
        infoTop.Children.Add(expandBtn);

        if (externalUri != null)
        {
            Button? openBtn = null;
            openBtn = ParkKit.CompactIconButton("\uE8A7", L.Tr("打开原站"), async () =>
            {
                if (_lifetime == null || openBtn == null || !openBtn.IsEnabled) return;
                openBtn.IsEnabled = false;
                try
                {
                    if (PublicAddressValidator.HostInDomains(externalUri.IdnHost, board.Source.Domains))
                        await VerificationView.BrowseAsync(_window, board.Source.Key, board.Script, externalUri, _lifetime.Token);
                    else if (!await Launcher.LaunchUriAsync(externalUri))
                        ToolTipService.SetToolTip(openBtn, L.Tr("无法打开原站"));
                }
                catch (Exception)
                {
                    ToolTipService.SetToolTip(openBtn, L.Tr("无法打开原站"));
                }
                finally { openBtn.IsEnabled = true; }
            });
            openBtn.VerticalAlignment = VerticalAlignment.Top;
            Grid.SetColumn(openBtn, 1);
            infoTop.Children.Add(openBtn);
        }

        infoStack.Children.Add(infoTop);

        var actionDefs = new List<(string Label, Action Handler)>();
        if (openDetail != null) actionDefs.Add((L.Tr("详情"), openDetail));
        if (openSearch != null) actionDefs.Add((L.Tr("搜索"), openSearch));
        if (actionDefs.Count > 0)
        {
            var inlineBar = BuildActionBar(actionDefs);
            var belowBar = BuildActionBar(actionDefs);
            belowBar.Visibility = Visibility.Collapsed;
            infoStack.Children.Add(inlineBar);
            contentStack.Children.Add(belowBar);
            rowGrid.SizeChanged += (_, e) =>
            {
                var moveBelow = hasCover && actionDefs.Count > 1 && e.NewSize.Width < 460;
                inlineBar.Visibility = moveBelow ? Visibility.Collapsed : Visibility.Visible;
                belowBar.Visibility = moveBelow ? Visibility.Visible : Visibility.Collapsed;
            };
        }

        outer.Children.Add(rowGrid);
        outer.Children.Add(new Border { Height = 1, Background = c.OutlineVariant });
        return outer;
    }

    private static Grid BuildActionBar(IReadOnlyList<(string Label, Action Handler)> actions)
    {
        var bar = new Grid
        {
            ColumnSpacing = 8,
            MaxWidth = actions.Count == 1 ? 180 : 340,
            HorizontalAlignment = HorizontalAlignment.Left,
        };
        for (var i = 0; i < actions.Count; i++)
        {
            bar.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            var btn = ParkKit.TonalButton(actions[i].Label, onClick: actions[i].Handler);
            btn.HorizontalAlignment = HorizontalAlignment.Stretch;
            btn.MinWidth = 88;
            Grid.SetColumn(btn, i);
            bar.Children.Add(btn);
        }
        return bar;
    }

    private void OpenSearch(RankingBoard board, WorkItem item)
    {
        var keyword = item.RawJson["keyword"]?.ToString()?.Trim();
        var query = string.IsNullOrEmpty(keyword) ? item.Title : keyword;
        var sites = SearchSitesFor(board.Category);
        var preference = AppSettings.Instance.MetadataSearchDestination(board.Category);
        var chosen = preference == "preferred"
            ? sites.FirstOrDefault()
            : sites.FirstOrDefault(s => s.Key == preference);
        if (chosen != null)
            _window.OpenSource(chosen.Key, query, category: board.Category, returnView: this);
        else
            _window.SearchAcrossSources(query, board.Category, returnView: this);
    }

    private void OpenDetail(RankingBoard board, WorkItem item)
    {
        var preferred = AppSettings.Instance.RankingDetailDestination(board.Category);
        var candidates = DetailSitesFor(board.Category, board.Source.Key);
        var pinned = !string.IsNullOrEmpty(preferred) && candidates.Any(s => s.Key == preferred) ? preferred : null;

        if ((pinned == null || pinned == board.Source.Key) && board.OpensWork)
        {
            var workId = item.RawJson["workId"]?.ToString();
            _window.OpenWork(string.IsNullOrWhiteSpace(workId) ? item : item with { Id = workId }, this);
            return;
        }
        if ((pinned == null || pinned == board.Source.Key) && board.Source.Capabilities.MetadataDetail)
        {
            _window.NavigatePrimary(() => WorkInformation.Create(item, board.Source, _window, board), true, this);
            return;
        }
        _window.NavigatePrimary(() => CreateDetailResolver(board, item, candidates, pinned), true, this);
    }

    private FrameworkElement CreateDetailResolver(RankingBoard board, WorkItem item, List<InstalledSourceRecord> candidates, string? pinned)
    {
        var host = new Grid { Padding = new Thickness(24, 18, 24, 32) };
        var ordered = candidates.OrderBy(s => s.Key == board.Source.Key ? 0 : 1).ToList();
        var choice = pinned ?? ordered.FirstOrDefault()?.Key;
        var keyword = item.RawJson["keyword"]?.ToString()?.Trim();
        var query = string.IsNullOrEmpty(keyword) ? item.Title : keyword;
        CancellationTokenSource? active = null;

        static string Normalize(string text) =>
            Regex.Replace(text.ToLowerInvariant(), @"[\s_\-:：/\\.,，。!?！？()（）\[\]【】]", "");

        async Task ResolveAsync(string? sourceKey, SiteVerification? resume = null)
        {
            active?.Cancel();
            active?.Dispose();
            active = null;
            choice = sourceKey;
            host.Children.Clear();
            var site = ordered.FirstOrDefault(s => s.Key == sourceKey);
            if (site == null)
            {
                host.Children.Add(ParkKit.EmptyState("\uE721", L.Tr("未找到作品资料")));
                return;
            }
            if (site.Key == board.Source.Key && board.OpensWork)
            {
                var workId = item.RawJson["workId"]?.ToString();
                _window.OpenWork(string.IsNullOrWhiteSpace(workId) ? item : item with { Id = workId }, this);
                return;
            }
            if (site.Key == board.Source.Key && site.Manifest.Capabilities.MetadataDetail)
            {
                host.Children.Add(WorkInformation.Create(item, site.Manifest, _window, board));
                return;
            }
            host.Children.Add(ParkKit.PageLoading());
            var cts = new CancellationTokenSource();
            active = cts;
            try
            {
                var isMeta = site.Manifest.Capabilities.MetadataDetail && site.Manifest.Capabilities.MetadataSearch;
                var page = await AppHost.Instance.Sources.SearchSourceAsync(
                    site.Key,
                    query,
                    page: 1,
                    ct: cts.Token,
                    review: (p, t) => SiteReview.ShowAsync(host, _window, p, t),
                    category: board.Category,
                    resume: resume,
                    manualVerification: true);
                cts.Token.ThrowIfCancellationRequested();

                var titleKey = Normalize(item.Title);
                var queryKey = Normalize(query);
                var exact = page.Items.Where(w =>
                    (!string.IsNullOrEmpty(titleKey) && Normalize(w.Title) == titleKey) ||
                    (!string.IsNullOrEmpty(queryKey) && (
                        Normalize(w.RawJson["code"]?.ToString() ?? "") == queryKey ||
                        (!isMeta && Normalize(w.Id) == queryKey)))).ToList();
                if (exact.Count == 1)
                {
                    var match = exact[0];
                    if (isMeta)
                    {
                        host.Children.Clear();
                        host.Children.Add(WorkInformation.Create(match, site.Manifest, _window));
                    }
                    else
                    {
                        _window.OpenWork(match, this);
                    }
                    return;
                }
                if (page.Items.Count == 0 && pinned == null)
                {
                    var idx = ordered.FindIndex(s => s.Key == site.Key);
                    if (idx >= 0 && idx + 1 < ordered.Count)
                    {
                        await ResolveAsync(ordered[idx + 1].Key);
                        return;
                    }
                }
                RenderCandidates(site, isMeta, page.Items, null);
            }
            catch (OperationCanceledException) when (cts.IsCancellationRequested) { }
            catch (Exception error)
            {
                if (!cts.IsCancellationRequested) RenderCandidates(site, false, [], error);
            }
        }

        void RenderCandidates(InstalledSourceRecord site, bool isMeta, IReadOnlyList<WorkItem> items, Exception? error)
        {
            host.Children.Clear();
            var content = new StackPanel { Spacing = 14, MaxWidth = 860, HorizontalAlignment = HorizontalAlignment.Left };
            content.Children.Add(ParkKit.SerifHeader(L.Tr("作品资料"), 24));
            content.Children.Add(new TextBlock
            {
                Text = item.Title,
                FontFamily = ParkTheme.SansFont,
                FontSize = 18,
                FontWeight = FontWeights.SemiBold,
                Foreground = ParkTheme.Current.OnSurface,
                TextWrapping = TextWrapping.Wrap,
            });
            if (error != null)
            {
                var verify = VerificationView.Action(error, v => ResolveAsync(site.Key, v));
                content.Children.Add(ParkKit.EmptyState(
                    "\uE783",
                    error is SourceError se ? L.TranslatePlugin(site.Manifest.I18n, se.RawMessage, se.Params) : L.Tr("站点加载失败，请重试"),
                    site.Manifest.Name,
                    verify ?? ParkKit.TonalButton(L.Tr("重试"), onClick: () => _ = ResolveAsync(site.Key))));
            }
            else if (items.Count == 0)
            {
                content.Children.Add(ParkKit.EmptyState("\uE721", L.Tr("未找到作品资料")));
            }
            else
            {
                content.Children.Add(new TextBlock
                {
                    Text = L.Tr("选择作品"),
                    FontFamily = ParkTheme.SansFont,
                    FontSize = 15,
                    FontWeight = FontWeights.SemiBold,
                    Foreground = ParkTheme.Current.OnSurfaceVariant,
                });
                var rows = items.Select(candidate =>
                {
                    var code = candidate.RawJson["code"]?.ToString();
                    var sub = string.IsNullOrWhiteSpace(code) ? candidate.Id : code;
                    var rowStack = new StackPanel { Spacing = 2 };
                    rowStack.Children.Add(new TextBlock
                    {
                        Text = candidate.Title,
                        FontFamily = ParkTheme.SansFont,
                        FontWeight = FontWeights.Medium,
                        Foreground = ParkTheme.Current.OnSurface,
                        TextWrapping = TextWrapping.Wrap,
                    });
                    if (!string.IsNullOrWhiteSpace(sub))
                    {
                        rowStack.Children.Add(new TextBlock
                        {
                            Text = sub,
                            FontFamily = ParkTheme.MonoFont,
                            FontSize = 12,
                            Foreground = ParkTheme.Current.OnSurfaceVariant,
                        });
                    }
                    var btn = new Button
                    {
                        Content = rowStack,
                        HorizontalAlignment = HorizontalAlignment.Stretch,
                        HorizontalContentAlignment = HorizontalAlignment.Left,
                        Background = new SolidColorBrush(Windows.UI.Color.FromArgb(0, 0, 0, 0)),
                        BorderThickness = new Thickness(0),
                        Padding = new Thickness(0),
                    };
                    btn.Click += (_, _) =>
                    {
                        if (isMeta) _window.NavigatePrimary(() => WorkInformation.Create(candidate, site.Manifest, _window), true, host);
                        else _window.OpenWork(candidate, host);
                    };
                    return (UIElement)btn;
                });
                content.Children.Add(ParkKit.RowGroupCard(null, rows));
            }
            if (pinned == null)
            {
                var altWrap = new FlowWrapPanel { HorizontalSpacing = 8, VerticalSpacing = 8 };
                foreach (var other in ordered.Where(s => s.Key != site.Key))
                {
                    var targetKey = other.Key;
                    altWrap.Children.Add(ParkKit.TonalButton(other.Manifest.Name, onClick: () => _ = ResolveAsync(targetKey)));
                }
                if (altWrap.Children.Count > 0) content.Children.Add(altWrap);
            }
            host.Children.Add(new ScrollViewer { Content = content });
        }

        host.Loaded += (_, _) => _ = ResolveAsync(choice);
        host.Unloaded += (_, _) => { active?.Cancel(); active?.Dispose(); active = null; };
        return host;
    }

    private List<InstalledSourceRecord> DetailSitesFor(string category, string? origin) =>
        AppHost.Instance.Sources.AllSources.Where(s =>
            s.Enabled &&
            (s.Manifest.Category == category || _allBoards.Any(b => b.Source.Key == s.Key && b.Category == category)) &&
            ((s.Manifest.Capabilities.MetadataDetail && (s.Manifest.Capabilities.MetadataSearch || s.Key == origin)) ||
             (!s.Manifest.Capabilities.RankingOnly && s.Manifest.Capabilities.Search && s.Manifest.Capabilities.Detail)))
        .ToList();

    private static List<InstalledSourceRecord> SearchSitesFor(string category) =>
        AppHost.Instance.Sources.AllSources.Where(s =>
            s.Enabled &&
            s.Manifest.Category == category &&
            s.Manifest.Capabilities is { Search: true, MetadataOnly: false, RankingOnly: false } &&
            !(s.Manifest.RawManifest["reverseSearchOnly"] is JsonValue rv && rv.TryGetValue<bool>(out var only) && only))
        .ToList();

    private async Task OpenConfigurationAsync()
    {
        if (XamlRoot is null || _categories.Count == 0) return;
        var saved = AppSettings.Instance.GetRankingSelection();
        var savedDetails = saved["detailSources"] as JsonObject;
        var savedSearches = saved["searchSources"] as JsonObject;
        var groups = new StackPanel { Spacing = 16, MinWidth = 420 };

        foreach (var category in _categories)
        {
            var cat = category;
            var originForCat = _board != null && _allBoards.Any(b => b.Source.Key == _board.Source.Key && b.Category == cat)
                ? _board.Source.Key
                : null;
            var detailSites = DetailSitesFor(cat, originForCat);
            var detailKeys = new List<string> { "" };
            var detailBox = new ComboBox { MinWidth = 220, HorizontalAlignment = HorizontalAlignment.Stretch };
            detailBox.Items.Add(L.Tr("源站优先"));
            foreach (var s in detailSites)
            {
                detailKeys.Add(s.Key);
                detailBox.Items.Add(s.Manifest.Name);
            }
            var currentDetail = savedDetails?[cat]?.ToString() ?? "";
            detailBox.SelectedIndex = Math.Max(0, detailKeys.IndexOf(currentDetail));
            detailBox.SelectionChanged += (_, _) =>
            {
                if (detailBox.SelectedIndex < 0) return;
                var value = detailKeys[detailBox.SelectedIndex];
                AppSettings.Instance.UpdateRankingSelection(state =>
                {
                    var map = EnsureGroup(state, "detailSources");
                    if (string.IsNullOrEmpty(value)) map.Remove(cat);
                    else map[cat] = value;
                });
            };

            var searchSites = SearchSitesFor(cat);
            var searchKeys = new List<string> { "", "preferred" };
            var searchBox = new ComboBox { MinWidth = 220, HorizontalAlignment = HorizontalAlignment.Stretch };
            searchBox.Items.Add(L.Tr("全部"));
            searchBox.Items.Add(L.Tr("域首选项"));
            foreach (var s in searchSites)
            {
                searchKeys.Add(s.Key);
                searchBox.Items.Add(s.Manifest.Name);
            }
            var currentSearch = savedSearches?[cat]?.ToString() ?? "";
            searchBox.SelectedIndex = Math.Max(0, searchKeys.IndexOf(currentSearch));
            searchBox.SelectionChanged += (_, _) =>
            {
                if (searchBox.SelectedIndex < 0) return;
                var value = searchKeys[searchBox.SelectedIndex];
                AppSettings.Instance.UpdateRankingSelection(state =>
                {
                    EnsureGroup(state, "searchSources")[cat] = value;
                });
            };

            static Grid SettingRow(string title, ComboBox picker)
            {
                var g = new Grid { ColumnSpacing = 12 };
                g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(220) });
                g.Children.Add(new TextBlock
                {
                    Text = title,
                    FontFamily = ParkTheme.SansFont,
                    VerticalAlignment = VerticalAlignment.Center,
                    Foreground = ParkTheme.Current.OnSurface,
                });
                Grid.SetColumn(picker, 1);
                g.Children.Add(picker);
                return g;
            }

            groups.Children.Add(ParkKit.RowGroupCard(
                L.DomainDisplayName(cat),
                [SettingRow(L.Tr("详情站点"), detailBox), SettingRow(L.Tr("搜索站点"), searchBox)]));
        }

        var dialog = new ContentDialog
        {
            XamlRoot = XamlRoot,
            RequestedTheme = ParkTheme.DialogTheme,
            Title = L.Tr("排行榜配置"),
            CloseButtonText = L.Tr("关闭"),
            DefaultButton = ContentDialogButton.Close,
            Content = new ScrollViewer { Content = groups, MaxHeight = 520 },
        };
        await dialog.ShowAsync();
    }
}
