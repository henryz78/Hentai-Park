using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Park.App.Controls;
using Park.App.Theme;
using Park.Core.Localization;

namespace Park.App.Views;

// Bound the toolbar independently of the virtualized results. Keep the same search
// box, feed and menu instances across resizes so in-progress input survives.
internal sealed class SourceHeader
{
    private readonly Grid _page;
    private readonly Grid _brand;
    private readonly Grid _strip = new() { ColumnSpacing = 6 };
    private readonly AutoSuggestBox _input;
    private readonly Button _expand;
    private readonly Button _search;
    private readonly bool _canSearch;
    private readonly ScrollViewer _viewport;
    private readonly StackPanel _tools;
    private readonly Border _feeds;
    private bool _expanded;
    private bool _canFilter;
    private bool _canSwitch;
    private readonly TextBlock _name;
    private readonly string _title;

    internal Button Layout { get; } = ParkKit.CompactIconButton("\uE8FD", L.Tr("列表"));
    internal Button Filter { get; } = ParkKit.CompactIconButton("\uE71C", L.Tr("筛选"));

    internal SourceHeader(Grid page, string title, Grid brand, Grid tools, Border feeds,
        AutoSuggestBox input, bool expand)
    {
        _page = page;
        _brand = brand;
        _input = input;
        _expanded = expand;
        _tools = new StackPanel { Children = { tools, feeds } };
        _feeds = feeds;
        _viewport = new ScrollViewer
        {
            Content = _tools,
            HorizontalScrollMode = ScrollMode.Disabled,
            HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled,
            VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
            HorizontalContentAlignment = HorizontalAlignment.Stretch,
        };
        _strip.ColumnDefinitions.Add(new ColumnDefinition());
        _strip.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        _title = title;
        _name = new TextBlock
        {
            Text = title, TextTrimming = TextTrimming.CharacterEllipsis, FontSize = 17,
            FontWeight = Microsoft.UI.Text.FontWeights.SemiBold, VerticalAlignment = VerticalAlignment.Center,
        };
        ToolTipService.SetToolTip(_name, title);
        _strip.Children.Add(_name);
        _canSearch = input.Visibility == Visibility.Visible;
        _search = ParkKit.CompactIconButton("\uE721", L.Tr("在此站点搜索"), FocusSearch);
        ToolTipService.SetToolTip(_search, L.Tr("在此站点搜索") + " (Ctrl+F)");
        Microsoft.UI.Xaml.Automation.AutomationProperties.SetAcceleratorKey(_search, "Ctrl+F");
        _expand = ParkKit.CompactIconButton("\uE712", L.Tr("更多"), () =>
        {
            _expanded = !_expanded;
            Arrange();
        });
        var buttons = new StackPanel
        {
            Orientation = Orientation.Horizontal, Spacing = 4,
            Children = { _search, Layout, Filter, _expand },
        };
        Grid.SetColumn(buttons, 1);
        _strip.Children.Add(buttons);
        page.Children.Add(new StackPanel { Spacing = 4, Children = { _strip, _viewport } });
        page.SizeChanged += (_, _) => Arrange();
        Arrange();
    }

    internal void SetLayout(bool list)
    {
        var label = L.Tr(list ? "网格" : "列表");
        ((FontIcon)Layout.Content).Glyph = list ? "\uF0E2" : "\uE8FD";
        Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(Layout, label);
        ToolTipService.SetToolTip(Layout, label);
    }

    internal void SetActions(bool layout, bool feeds, bool canFilter, bool list, string query)
    {
        _name.Text = query.Length == 0 ? _title : $"{query} · {_title}";
        ToolTipService.SetToolTip(_name, _name.Text);
        SetLayout(list);
        _canSwitch = layout;
        Layout.Visibility = _canSwitch && !_expanded ? Visibility.Visible : Visibility.Collapsed;
        _canFilter = canFilter;
        Filter.Visibility = _canFilter && feeds && !_expanded ? Visibility.Visible : Visibility.Collapsed;
        _expand.Visibility = layout || feeds || _input.Visibility == Visibility.Visible
            ? Visibility.Visible : Visibility.Collapsed;
    }

    internal Action? DirectorySearch { get; set; }

    internal bool SearchAvailable => DirectorySearch != null || _canSearch;

    internal void FocusSearch()
    {
        if (DirectorySearch is { } open)
        {
            open();
            return;
        }
        _expanded = true;
        Arrange();
        // Realize the editor before focusing it. Queued focus can override a later Ctrl+K.
        _viewport.UpdateLayout();
        _viewport.ChangeView(null, 0, null, true);
        _input.Focus(FocusState.Keyboard);
    }

    internal void Collapse()
    {
        if (!_expanded) return;
        _expanded = false;
        Arrange();
    }

    private void Arrange()
    {
        var height = Math.Max(0, _page.ActualHeight - _page.Padding.Top - _page.Padding.Bottom - _page.RowSpacing);
        var scale = CoverLayoutHelper.TextScaleFactor();
        var compact = height < 340 * scale || (_page.ActualWidth < 710 * scale && height < 480 * scale);
        _tools.Spacing = compact ? 6 : _page.RowSpacing;
        _feeds.Padding = new Thickness(0, 0, 0, compact ? 2 : 10);
        _strip.Visibility = compact ? Visibility.Visible : Visibility.Collapsed;
        _brand.Visibility = compact ? Visibility.Collapsed : Visibility.Visible;
        _viewport.Visibility = !compact || _expanded ? Visibility.Visible : Visibility.Collapsed;
        _search.Visibility = _canSearch && !_expanded ? Visibility.Visible : Visibility.Collapsed;
        _viewport.MaxHeight = Math.Floor(compact ? Math.Max(64, height - 56) : height * 0.48);
        Layout.Visibility = _canSwitch && !_expanded ? Visibility.Visible : Visibility.Collapsed;
        Filter.Visibility = _canFilter && _feeds.Visibility == Visibility.Visible && !_expanded ? Visibility.Visible : Visibility.Collapsed;
        var label = L.Tr(_expanded ? "收起" : "更多");
        ((FontIcon)_expand.Content).Glyph = _expanded ? "\uE70E" : "\uE712";
        Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(_expand, label);
        ToolTipService.SetToolTip(_expand, label);
    }
}
