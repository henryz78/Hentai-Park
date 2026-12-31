using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Park.App.Theme;
using Park.Core.Localization;
using Windows.Foundation;
using Windows.System;

namespace Park.App.Controls;

internal sealed class ComicZoom : StackPanel
{
    private const float Minimum = 0.5f, Maximum = 4f;
    private readonly Button smaller = ParkKit.CompactIconButton("\uE738", L.Tr("缩小"));
    private readonly Button larger = ParkKit.CompactIconButton("\uE710", L.Tr("放大"));
    private readonly Button reset = new() { MinWidth = 62, Padding = new Thickness(6, 4, 6, 4) };
    private ScrollViewer? viewport;
    private UIElement? content;
    private float displayed;
    private float? pending;
    private Point? pendingFocus;

    internal ComicZoom()
    {
        Orientation = Orientation.Horizontal;
        Spacing = 2;
        VerticalAlignment = VerticalAlignment.Center;
        FlowDirection = FlowDirection.LeftToRight;
        Children.Add(smaller);
        Children.Add(reset);
        Children.Add(larger);
        smaller.Click += (_, _) => Step(-1);
        larger.Click += (_, _) => Step(1);
        reset.Click += (_, _) => SetZoom(1);
        RefreshLabels();
    }

    internal void RefreshLabels()
    {
        ToolTipService.SetToolTip(smaller, $"{L.Tr("缩小")} (Ctrl+{L.Tr("滚轮")} ↓)");
        ToolTipService.SetToolTip(larger, $"{L.Tr("放大")} (Ctrl+{L.Tr("滚轮")} ↑)");
        ToolTipService.SetToolTip(reset, L.Tr("重置缩放"));
        AutomationProperties.SetName(smaller, L.Tr("缩小"));
        AutomationProperties.SetName(larger, L.Tr("放大"));
        UpdateButtons();
    }

    internal void Attach(ScrollViewer view)
    {
        if (viewport != view)
        {
            if (viewport != null) viewport.ViewChanged -= OnViewChanged;
            viewport = view;
            pending = null;
            view.MinZoomFactor = Minimum;
            view.MaxZoomFactor = Maximum;
            view.ZoomMode = ZoomMode.Enabled;
            view.HorizontalScrollMode = ScrollMode.Enabled;
            view.HorizontalScrollBarVisibility = ScrollBarVisibility.Auto;
            view.ViewChanged += OnViewChanged;
        }
        // 在滚轮事件冒泡到 ScrollViewer 的内置缩放逻辑前处理。
        if (content != null) content.PointerWheelChanged -= OnWheel;
        content = (UIElement)view.Content;
        content.PointerWheelChanged += OnWheel;
        UpdateButtons();
    }

    private void OnViewChanged(object? sender, ScrollViewerViewChangedEventArgs args)
    {
        if (viewport == null || displayed == viewport.ZoomFactor) return;
        UpdateButtons();
        if (pending is not { } target) return;
        pending = null;
        if (target != displayed) SetZoom(target, pendingFocus);
    }

    private void UpdateButtons()
    {
        displayed = viewport?.ZoomFactor ?? 1;
        smaller.IsEnabled = viewport != null && displayed > Minimum;
        larger.IsEnabled = viewport != null && displayed < Maximum;
        reset.IsEnabled = viewport != null;
        reset.Content = $"{Math.Round(displayed * 100)}%";
        AutomationProperties.SetName(reset, $"{L.Tr("重置缩放")} {reset.Content}");
    }

    internal void OnWheel(object sender, PointerRoutedEventArgs args)
    {
        if (args.Handled || viewport == null || args.KeyModifiers != VirtualKeyModifiers.Control) return;
        var pointer = args.GetCurrentPoint(viewport);
        var wheel = pointer.Properties;
        if (wheel.IsHorizontalMouseWheel || wheel.MouseWheelDelta == 0) return;
        args.Handled = true;
        ZoomWheel(wheel.MouseWheelDelta, pointer.Position);
    }

    internal void ZoomWheel(int delta, Point focus) => Step(delta / 120d, focus);

    private void Step(double steps, Point? focus = null)
    {
        if (viewport == null) return;
        // ChangeView 异步更新 ZoomFactor，连续滚动时从上次请求的比例累加。
        SetZoom((float)Math.Round((pending ?? viewport.ZoomFactor) + steps * 0.1, 4), focus);
    }

    internal void SetZoom(float factor, Point? focus = null)
    {
        if (viewport is not { } view) return;
        var queued = pending.HasValue;
        pending = Math.Clamp(factor, Minimum, Maximum);
        pendingFocus = focus;
        if (queued) return;
        // 合并同一轮输入，等滚动位置和比例都更新后再计算焦点。
        if (!DispatcherQueue.TryEnqueue(() =>
        {
            if (viewport != view || pending is not { } target) return;
            if (view.ZoomFactor == target || !ApplyZoom(view, target, pendingFocus)) pending = null;
        })) pending = null;
    }

    private static bool ApplyZoom(ScrollViewer view, float factor, Point? focus)
    {
        double ratio = factor / view.ZoomFactor;
        // 缩小后内容居中，指针坐标要扣除画布两侧的空白。
        double Offset(double offset, double size, double extent, double point)
        {
            double margin = Math.Max(0, (size - extent) / 2);
            return Math.Max(0, (offset + point - margin) * ratio - point);
        }
        var x = Offset(view.HorizontalOffset, view.ViewportWidth, view.ExtentWidth, focus?.X ?? view.ViewportWidth / 2);
        var y = Offset(view.VerticalOffset, view.ViewportHeight, view.ExtentHeight, focus?.Y ?? view.ViewportHeight / 2);
        return view.ChangeView(x, y, factor, true);
    }
}
