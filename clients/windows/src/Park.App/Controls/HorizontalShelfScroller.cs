using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Park.App.Theme;
using Park.Core.Localization;

namespace Park.App.Controls;

/// <summary>
/// Reusable horizontal shelf container aligned with WINDOWS.md:
/// - Horizontal wheel and Shift+wheel, with ordinary wheel scrolling left to the page
/// - Subtle Left / Right boundary navigation arrow buttons appearing when scrollable
/// - Optional near-end callback for horizontal auto-pagination
/// </summary>
public sealed class HorizontalShelfScroller : Grid
{
    private readonly ScrollView _scrollViewer;
    private readonly Button _leftArrow;
    private readonly Button _rightArrow;
    private readonly string _shelfName;
    private readonly bool _compact;
    private bool _checkQueued;

    public ScrollView ScrollViewer => _scrollViewer;

    public UIElement? ShelfContent
    {
        get => _scrollViewer.Content as UIElement;
        set
        {
            _scrollViewer.Content = value;
            UpdateArrows();
        }
    }

    public event Action? NearEndReached;

    public HorizontalShelfScroller(string shelfName, bool compact = false)
    {
        _shelfName = shelfName;
        _compact = compact;
        HorizontalAlignment = HorizontalAlignment.Stretch;

        _scrollViewer = HorizontalStrip.Create(wheelHost: this);
        Children.Add(_scrollViewer);

        _leftArrow = CreateArrowButton("\uE76B", HorizontalAlignment.Left, () => PageBy(-0.78));
        _rightArrow = CreateArrowButton("\uE76C", HorizontalAlignment.Right, () => PageBy(0.78));
        // Keep paging controls outside the scrollable area, including over text-only cards.
        ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        Grid.SetColumn(_leftArrow, 0);
        Grid.SetColumn(_scrollViewer, 1);
        Grid.SetColumn(_rightArrow, 2);
        _leftArrow.Margin = new Thickness(0, 0, 8, 0);
        _rightArrow.Margin = new Thickness(8, 0, 0, 0);
        Children.Add(_leftArrow);
        Children.Add(_rightArrow);

        _scrollViewer.ViewChanged += (_, _) =>
        {
            UpdateArrows();
            // Instant scrolls can change the offset without leaving Idle.
            if (_scrollViewer.State == ScrollingInteractionState.Idle) QueueNearEndCheck();
        };
        _scrollViewer.StateChanged += (_, _) =>
        {
            UpdateItemClip();
            if (_scrollViewer.State == ScrollingInteractionState.Idle) QueueNearEndCheck();
        };
        _scrollViewer.SizeChanged += (_, size) =>
        {
            if (_compact && ShelfContent is StackPanel items && size.NewSize.Width > 0)
                foreach (var item in items.Children.OfType<FrameworkElement>())
                    item.MaxWidth = size.NewSize.Width;
            LayoutChanged();
        };
        _scrollViewer.ExtentChanged += (_, _) => LayoutChanged();
        Loaded += (_, _) => DispatcherQueue.TryEnqueue(LayoutChanged);
    }

    private void LayoutChanged()
    {
        UpdateArrows();
        QueueNearEndCheck();
    }

    // An unchanged extent can still need another page after filtering or returning to a shelf.
    public void QueueNearEndCheck()
    {
        if (NearEndReached is null || _checkQueued) return;
        _checkQueued = DispatcherQueue.TryEnqueue(Microsoft.UI.Dispatching.DispatcherQueuePriority.Low, () =>
        {
            _checkQueued = false;
            CheckNearEnd();
        });
    }

    private Button CreateArrowButton(string glyph, HorizontalAlignment alignment, Action onClick)
    {
        var c = ParkTheme.Current;
        var btn = new Button
        {
            Content = new FontIcon { Glyph = glyph, FontSize = 13, Foreground = c.OnSurface },
            Width = _compact ? 34 : 44,
            Height = _compact ? 34 : 44,
            Padding = new Thickness(0),
            CornerRadius = new CornerRadius(_compact ? 17 : 15),
            Background = _compact ? c.ContainerHigh : ParkKit.AcrylicSurfaceBrush(),
            BorderBrush = c.OutlineVariant,
            BorderThickness = new Thickness(_compact ? 0 : 1),
            HorizontalAlignment = alignment,
            VerticalAlignment = VerticalAlignment.Center,
            Margin = new Thickness(alignment == HorizontalAlignment.Left ? 4 : 0, 0, alignment == HorizontalAlignment.Right ? 4 : 0, 0),
            Visibility = Visibility.Collapsed,
        };
        if (_compact)
        {
            btn.Resources["ButtonBackgroundDisabled"] = btn.Background;
            ((FontIcon)btn.Content).MirroredWhenRightToLeft = true;
        }
        btn.Resources["ButtonBackgroundPointerOver"] = c.ContainerHighestPointerOver;
        btn.Resources["ButtonBackgroundPressed"] = c.ContainerHighestPressed;
        btn.Resources["ButtonForegroundPointerOver"] = c.OnSurface;
        btn.Resources["ButtonForegroundPressed"] = c.OnSurface;
        var label = L.Tr(alignment == HorizontalAlignment.Left ? "上一页" : "下一页");
        if (!string.IsNullOrWhiteSpace(_shelfName)) label += " · " + _shelfName;
        Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(btn, label);
        ToolTipService.SetToolTip(btn, label);
        btn.Click += (_, _) => onClick();
        return btn;
    }

    // Use the actual label widths. The remaining space at either edge must
    // not show a fragment of the neighbouring choice when scrolling settles.
    private void UpdateItemClip()
    {
        if (!_compact || ShelfContent is not StackPanel items) return;
        if (_scrollViewer.State != ScrollingInteractionState.Idle || _scrollViewer.ScrollableWidth <= 0)
        {
            items.Clip = null;
            return;
        }

        var start = _scrollViewer.HorizontalOffset;
        var end = start + _scrollViewer.ViewportWidth;
        double left = 0, right = items.ActualWidth;
        bool hasWholeItem = false;
        foreach (var item in items.Children)
        {
            var x = item.ActualOffset.X;
            var far = x + item.ActualSize.X;
            if (x < start - 1) left = far;
            if (far > end + 1)
            {
                // A touch gesture can stop between two long labels. Keep one
                // whole choice visible even at the narrowest supported width.
                if (!hasWholeItem && x > start + 1 && item.ActualSize.X <= _scrollViewer.ViewportWidth + 1)
                {
                    items.Clip = null;
                    _scrollViewer.ScrollTo(Math.Min(x, _scrollViewer.ScrollableWidth), 0,
                        new ScrollingScrollOptions(ScrollingAnimationMode.Disabled));
                    return;
                }
                right = x;
                break;
            }
            if (x >= start - 1) hasWholeItem = true;
        }
        items.Clip = right > left ? new RectangleGeometry
        {
            Rect = new Windows.Foundation.Rect(left, -4, right - left, items.ActualHeight + 8),
        } : null;
    }

    private void PageBy(double viewportFraction)
    {
        if (_scrollViewer.ScrollableWidth <= 0) return;
        var step = Math.Max(180, _scrollViewer.ViewportWidth * Math.Abs(viewportFraction));
        var target = Math.Clamp(
            _scrollViewer.HorizontalOffset + (viewportFraction > 0 ? step : -step),
            0,
            _scrollViewer.ScrollableWidth);
        if (_compact && ShelfContent is StackPanel items)
        {
            var start = _scrollViewer.HorizontalOffset;
            var width = _scrollViewer.ViewportWidth;
            // Align the first unseen item to the leading edge, or the last
            // preceding item to the trailing edge when travelling backwards.
            foreach (var item in items.Children)
            {
                var x = item.ActualOffset.X;
                var far = x + item.ActualSize.X;
                if (viewportFraction > 0 && far > start + width + 1)
                {
                    target = Math.Min(x, _scrollViewer.ScrollableWidth);
                    break;
                }
                if (viewportFraction < 0 && x < start - 1) target = Math.Max(0, far - width);
            }
        }
        _scrollViewer.ScrollTo(target, 0);
    }

    private void UpdateArrows()
    {
        UpdateItemClip();
        var tolerance = _compact ? 1 : 4;
        var canLeft = _scrollViewer.HorizontalOffset > tolerance;
        var canRight = _scrollViewer.HorizontalOffset < _scrollViewer.ScrollableWidth - tolerance;
        var overflow = (canLeft || canRight) && _scrollViewer.ExtentWidth > ActualWidth + tolerance;
        // Move keyboard focus before the current button becomes unavailable at an endpoint.
        if (overflow && !canLeft && _leftArrow.FocusState == FocusState.Keyboard)
        {
            _rightArrow.IsEnabled = true;
            _rightArrow.Focus(FocusState.Keyboard);
        }
        if (overflow && !canRight && _rightArrow.FocusState == FocusState.Keyboard)
        {
            _leftArrow.IsEnabled = true;
            _leftArrow.Focus(FocusState.Keyboard);
        }
        _leftArrow.IsEnabled = canLeft;
        _rightArrow.IsEnabled = canRight;
        if (_compact)
        {
            _leftArrow.Opacity = canLeft ? 1 : 0.4;
            _rightArrow.Opacity = canRight ? 1 : 0.4;
        }
        _leftArrow.Visibility = _rightArrow.Visibility = overflow ? Visibility.Visible : Visibility.Collapsed;
    }

    private void CheckNearEnd()
    {
        if (NearEndReached is null || !IsLoaded) return;
        if (_scrollViewer.ViewportWidth <= 0) return;
        var threshold = Math.Max(220, _scrollViewer.ViewportWidth * 0.5);
        var nearEnd = _scrollViewer.ScrollableWidth <= 1 ||
                      _scrollViewer.HorizontalOffset + _scrollViewer.ViewportWidth >= _scrollViewer.ExtentWidth - threshold;
        if (nearEnd) NearEndReached.Invoke();
    }
}
