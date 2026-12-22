using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Park.App.Controls;
using Park.App.Services;
using Park.App.Shell;
using Park.App.Theme;
using Park.Core.Localization;
using Park.Core.Models;
using Park.Engine.Network;
using Park.Engine.Sources;
using Windows.System;

namespace Park.App.Views;

internal sealed class RankingsView : UserControl
{
    private readonly MainWindow _window;
    private readonly RankingBoard _board;
    private readonly FlowWrapPanel _filters = new();
    private readonly StackPanel _rows = new() { Spacing = 12 };
    private readonly ProgressRing _initialLoad = ParkKit.PageLoading();
    private readonly StackPanel _footer = new() { Spacing = 8 };
    private readonly Dictionary<string, Func<JsonNode?>> _values = [];
    private readonly HashSet<string> _seen = new(StringComparer.Ordinal);
    private readonly HashSet<string> _cursors = new(StringComparer.Ordinal);
    private CancellationTokenSource? _pending;
    private CancellationTokenSource? _lifetime;
    private JsonObject? _options;
    private JsonNode? _cursor;
    private int _page = 1, _offset;

    internal RankingsView(MainWindow window, RankingBoard board)
    {
        _window = window;
        _board = board;
        var body = new StackPanel { Padding = new Thickness(24, 18, 24, 36), Spacing = 16 };
        body.Children.Add(ParkKit.SerifHeader(board.Source.Name + " · " + Translate(board.Label), 26));
        if (board.Metric.Length > 0) body.Children.Add(Label(Translate(board.Metric)));
        body.Children.Add(_filters);
        body.Children.Add(_rows);
        body.Children.Add(_footer);
        _initialLoad.Visibility = Visibility.Collapsed;
        Content = new Grid { Children = { new ScrollViewer { Content = body }, _initialLoad } };
        Loaded += (_, _) =>
        {
            _lifetime = new CancellationTokenSource();
            if (_footer.Children.Count == 0 && (_rows.Children.Count == 0 || _pending != null))
                _ = LoadAsync();
        };
        Unloaded += (_, _) =>
        {
            _lifetime?.Cancel();
            _lifetime?.Dispose();
            _lifetime = null;
            if (_pending != null)
            {
                _pending = null;
                _initialLoad.Visibility = Visibility.Collapsed;
                _footer.Children.Clear();
                _footer.Children.Add(ParkKit.TonalButton(L.Tr("重试"), onClick: () => _ = LoadAsync()));
            }
        };
    }

    private string Translate(string value) => L.TranslatePlugin(_board.Source.I18n, value);
    private static TextBlock Label(string text) => new() { Text = text, TextWrapping = TextWrapping.Wrap };

    private void BuildFilters(JsonArray definitions)
    {
        _values.Clear();
        _filters.Children.Clear();
        foreach (var option in definitions.OfType<JsonObject>())
        {
            var key = option["key"]!.ToString();
            var label = Translate(option["label"]?.ToString() ?? key);
            var initial = option["default"];
            var choices = (option["values"] as JsonArray)?.OfType<JsonObject>().ToList() ?? [];
            string Choice(JsonObject row) => Translate(row["label"]?.ToString() ?? row["value"]!.ToString());
            switch (option["type"]?.ToString())
            {
                case "multi":
                    var boxes = choices.Select(c => new CheckBox
                    {
                        Content = Choice(c), IsChecked = initial is JsonArray values && values.Any(v => JsonNode.DeepEquals(v, c["value"]))
                    }).ToList();
                    var group = new FlowWrapPanel();
                    foreach (var box in boxes) group.Children.Add(box);
                    _filters.Children.Add(new Expander { Header = label, Content = group });
                    _values[key] = () => new JsonArray(choices.Where((_, i) => boxes[i].IsChecked == true)
                        .Select(c => c["value"]?.DeepClone()).ToArray());
                    break;
                case "switch":
                    var toggle = new CheckBox { Content = label, IsChecked = initial?.GetValue<bool>() == true };
                    _filters.Children.Add(toggle);
                    _values[key] = () => JsonValue.Create(toggle.IsChecked == true);
                    break;
                case "text":
                    var text = new TextBox { Header = label, Text = initial?.ToString() ?? "", MinWidth = 140 };
                    _filters.Children.Add(text);
                    _values[key] = () => JsonValue.Create(text.Text);
                    break;
                case "number":
                    var number = new NumberBox
                    {
                        Header = label, Value = initial?.GetValue<double>() ?? 0, Minimum = option["min"]?.GetValue<double>() ?? double.MinValue,
                        Maximum = option["max"]?.GetValue<double>() ?? double.MaxValue, SpinButtonPlacementMode = NumberBoxSpinButtonPlacementMode.Inline
                    };
                    _filters.Children.Add(number);
                    _values[key] = () => double.IsFinite(number.Value) ? JsonValue.Create(number.Value) : initial?.DeepClone();
                    break;
                default:
                    if (choices.Count == 0) throw new InvalidDataException();
                    var select = new ComboBox { Header = label, MinWidth = 130, MaxWidth = 280 };
                    foreach (var c in choices) select.Items.Add(Choice(c));
                    select.SelectedIndex = Math.Max(0, choices.FindIndex(c => JsonNode.DeepEquals(initial, c["value"])));
                    _filters.Children.Add(select);
                    _values[key] = () => choices[select.SelectedIndex]["value"]?.DeepClone();
                    break;
            }
        }
        if (_values.Count > 0)
            _filters.Children.Add(ParkKit.PrimaryButton(L.Tr("筛选"), onClick: () => _ = LoadAsync(reset: true)));
    }

    private async Task LoadAsync(SiteVerification? resume = null, bool reset = false)
    {
        if (_lifetime == null || _pending != null) return;
        using var request = CancellationTokenSource.CreateLinkedTokenSource(_lifetime.Token);
        _pending = request;
        _footer.Children.Clear();
        if (_rows.Children.Count == 0) _initialLoad.Visibility = Visibility.Visible;
        else _footer.Children.Add(new ProgressRing
            { IsActive = true, Width = 24, Height = 24, HorizontalAlignment = HorizontalAlignment.Center });
        try
        {
            var sources = AppHost.Instance.Sources;
            if (_options == null)
            {
                var definitions = await sources.RankingOptionsAsync(_board, request.Token, resume);
                request.Token.ThrowIfCancellationRequested();
                BuildFilters(definitions);
                resume = null;
                reset = true;
            }
            if (reset)
            {
                var selected = new JsonObject();
                foreach (var (name, read) in _values) selected[name] = read();
                _options = selected;
                _rows.Children.Clear();
                _seen.Clear();
                _cursors.Clear();
                _page = 1;
                _offset = 0;
                _cursor = null;
            }
            var result = await sources.FetchRankingAsync(_board, _page, _offset, _cursor, _options!, request.Token, resume);
            request.Token.ThrowIfCancellationRequested();
            var fresh = result.Items.DistinctBy(x => x.Uid).Where(x => !_seen.Contains(x.Uid) &&
                !AppHost.Instance.CurrentBlockEngine.IsBlocked(x)).Select(x => (x.Uid, Row: Render(x))).ToList();
            foreach (var (id, element) in fresh)
            {
                _seen.Add(id);
                _rows.Children.Add(element);
            }
            // 名次偏移按原始条数推进，屏蔽和去重只影响当前显示。
            _offset += result.Items.Count;
            _page++;
            _cursor = result.Cursor;
            _footer.Children.Clear();
            if (_rows.Children.Count == 0) _footer.Children.Add(Label(L.Tr("没有结果")));
            if (result.HasNext && (_cursor == null || _cursors.Add(_cursor.ToJsonString())))
                _footer.Children.Add(ParkKit.TonalButton(L.Tr("加载更多"), onClick: () => _ = LoadAsync()));
        }
        catch (Exception) when (request.IsCancellationRequested) { }
        catch (Exception error)
        {
            _footer.Children.Clear();
            _footer.Children.Add(Label(error is SourceError se ? L.TranslatePlugin(_board.Source.I18n, se.RawMessage, se.Params)
                : L.Tr("排行榜解析失败")));
            _footer.Children.Add(VerificationView.Action(error, verified => LoadAsync(verified)) ??
                ParkKit.TonalButton(L.Tr("重试"), onClick: () => _ = LoadAsync()));
        }
        finally
        {
            if (ReferenceEquals(request, _pending))
            {
                _pending = null;
                _initialLoad.Visibility = Visibility.Collapsed;
            }
        }
    }

    private Grid Render(WorkItem item)
    {
        var grid = new Grid { ColumnSpacing = 12 };
        grid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        grid.ColumnDefinitions.Add(new ColumnDefinition());
        var data = item.RawJson;
        var info = new StackPanel { Spacing = 6 };
        Grid.SetColumn(info, 1);
        grid.Children.Add(info);
        info.Children.Add(Label($"{data["rank"]}  {item.Title}"));
        if (item.Subtitle.Length > 0) info.Children.Add(Label(item.Subtitle));
        if (item.Cover.Length > 0)
        {
            var slot = new Border { Width = 88, Height = 116, Background = ParkTheme.Current.Card };
            slot.EffectiveViewportChanged += (_, e) =>
            {
                var rect = e.EffectiveViewport;
                if (rect.Width <= 0 || rect.Height <= 0 || rect.Bottom <= 0 || rect.Top >= slot.Height)
                    slot.Child = null;
                else if (slot.Child == null)
                {
                    var image = new Image { Stretch = Stretch.Uniform };
                    WorkCardBuilder.BindCover(_board.Source, item.Cover, image, forced: item.CoverBlurred, decodePixelWidth: 176);
                    slot.Child = image;
                }
            };
            grid.Children.Add(slot);
        }
        var actions = new FlowWrapPanel();
        info.Children.Add(actions);
        if (_board.Kind != "seller")
        {
            if (_board.Kind != "actress" && data["workId"]?.ToString() is { Length: > 0 } id)
                actions.Children.Add(ParkKit.TonalButton(L.Tr("详情"), onClick: () =>
                    _window.OpenWork(item with { Id = id }, this)));
            else if (_board.Kind != "actress" && _board.Source.Capabilities.MetadataDetail)
                actions.Children.Add(ParkKit.TonalButton(L.Tr("详情"), onClick: () =>
                    _window.NavigatePrimary(() => WorkInformation.Create(item, _board.Source, _window, _board))));
            var keyword = data["keyword"]?.ToString()?.Trim();
            actions.Children.Add(ParkKit.TonalButton(L.Tr("搜索资源"), onClick: () =>
                _window.SearchAcrossSources(string.IsNullOrEmpty(keyword) ? item.Title : keyword, _board.Category, returnView: this)));
        }
        if (Uri.TryCreate(data["url"]?.ToString(), UriKind.Absolute, out var uri) &&
            uri.Scheme == Uri.UriSchemeHttps && uri.IsDefaultPort && uri.UserInfo.Length == 0 &&
            uri.HostNameType == UriHostNameType.Dns)
        {
            var open = ParkKit.TonalButton(L.Tr("打开原站"));
            open.Click += async (_, _) =>
            {
                if (_lifetime == null || !open.IsEnabled) return;
                open.IsEnabled = false;
                try
                {
                    if (PublicAddressValidator.HostInDomains(uri.IdnHost, _board.Source.Domains))
                        await VerificationView.BrowseAsync(_window, _board.Source.Key, _board.Script, uri, _lifetime.Token);
                    else if (!await Launcher.LaunchUriAsync(uri)) open.Content = L.Tr("无法打开原站");
                }
                catch (Exception) { open.Content = L.Tr("无法打开原站"); }
                finally { open.IsEnabled = true; }
            };
            actions.Children.Add(open);
        }
        return grid;
    }
}
