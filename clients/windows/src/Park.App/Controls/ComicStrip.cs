using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Markup;
using Microsoft.UI.Xaml.Media;
using Park.Core.Models;
using Park.Core.Configuration;

namespace Park.App.Controls;

internal sealed class ComicStrip : ListView
{
    private readonly IReadOnlyList<ChapterPage> pages;
    private readonly Action<int, bool> pageChanged;
    private readonly Func<ChapterPage, ComicPageView> createPage;
    private readonly Dictionary<int, double> pageHeights = [];
    private ScrollViewer? scroller;
    private double? scrollTarget;
    private readonly Windows.UI.ViewManagement.UISettings uiSettings = new();
    private int requested;
    private bool reachedRequested;
    private double lastExtent = -1;
    private bool repositionQueued;
    private int scrollRevision;

    internal ComicStrip(IReadOnlyList<ChapterPage> pages, int page, Func<ChapterPage, ComicPageView> createPage,
        Action<int, bool> pageChanged, ComicZoom zoom)
    {
        this.pages = pages;
        this.createPage = createPage;
        this.pageChanged = pageChanged;
        requested=page;
        SelectionMode=ListViewSelectionMode.None;
        HorizontalContentAlignment=HorizontalAlignment.Stretch;
        ItemTemplate=(DataTemplate)XamlReader.Load("""
            <DataTemplate xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation">
                <Grid MinHeight="320" MaxWidth="980" />
            </DataTemplate>
            """);
        ContainerContentChanging+=BindPage;
        AddHandler(PointerWheelChangedEvent, new PointerEventHandler((_, args) =>
        {
            if (args.KeyModifiers == Windows.System.VirtualKeyModifiers.None) requested = -1;
        }), true);
        AddHandler(PointerPressedEvent, new PointerEventHandler((_, args) =>
        {
            for (var element = args.OriginalSource as DependencyObject; element != null && element != this; element = VisualTreeHelper.GetParent(element))
            {
                if (element is ScrollBar) { CancelAnchor(); break; }
            }
        }), true);
        ItemsSource=pages;
        Loaded+=(_,_)=>{
            scroller=FindScroll(this);
            // Handle the wheel on the items panel before it bubbles to the ListView's ScrollViewer.
            if (ItemsPanelRoot is { } panel) panel.PointerWheelChanged += OnWheel;
            if(scroller!=null) {
                if (scroller.Content is FrameworkElement presenter)
                    presenter.HorizontalAlignment = HorizontalAlignment.Center;
                zoom.Attach(scroller);
                scroller.ViewChanged+=OnScrolled;
                scroller.DirectManipulationStarted+=OnManipulationStarted;
            }
            MoveTo(page);
        };
        Unloaded+=(_,_)=>{
            if(scroller!=null) {
                scroller.ViewChanged-=OnScrolled;
                scroller.DirectManipulationStarted-=OnManipulationStarted;
            }
            if (ItemsPanelRoot is { } panel) panel.PointerWheelChanged -= OnWheel;
            scrollTarget = null;
            scroller=null;
        };
    }

    private static ScrollViewer? FindScroll(DependencyObject parent)
    {
        for(int i=0;i<VisualTreeHelper.GetChildrenCount(parent);i++){
            var child=VisualTreeHelper.GetChild(parent,i);
            if(child is ScrollViewer scroll)return scroll;
            if(FindScroll(child) is {} nested)return nested;
        }
        return null;
    }

    private void BindPage(ListViewBase sender,ContainerContentChangingEventArgs args)
    {
        if(args.ItemContainer.ContentTemplateRoot is not Grid panel) {
            if(!args.InRecycleQueue && args.Phase==0)args.RegisterUpdateCallback(BindPage);
            return;
        }
        if (panel.Children.FirstOrDefault() is ComicPageView previous)
        {
            previous.ContextFlyout?.Hide();
            previous.Cancel();
            panel.Children.Clear();
        }
        if (args.InRecycleQueue || args.Item is not ChapterPage page) return;
        panel.Margin = new Thickness(0, 0, 0, AppSettings.Instance.ReaderGap);
        var view = createPage(page);
        // 回收后先沿用已测得的高度，避免前面的长图反复缩回占位高度，把目标页挤出视口。
        view.MinHeight = pageHeights.GetValueOrDefault(page.Index);
        view.SizeChanged += (_, e) =>
        {
            if (view.Ready) pageHeights[page.Index] = e.NewSize.Height;
            if (requested >= 0) QueueReposition();
        };
        panel.Children.Add(view);
        args.Handled = true;
    }

    private Grid? PanelAt(int index) =>
        (ContainerFromIndex(index) as ListViewItem)?.ContentTemplateRoot as Grid;

    internal bool IsReady(int index) =>
        ItemsPanelRoot is ItemsStackPanel panel && panel.FirstVisibleIndex >= 0 &&
        index >= panel.FirstVisibleIndex && index <= panel.LastVisibleIndex &&
        PanelAt(index)?.Children.FirstOrDefault() is ComicPageView { Ready: true, IsLoaded: true };

    internal void RefreshPages(bool gapOnly)
    {
        if (ItemsPanelRoot is not ItemsStackPanel items) return;
        for (int i = Math.Max(0, items.FirstCacheIndex); i <= items.LastCacheIndex; i++)
        {
            if (PanelAt(i) is not { } panel) continue;
            if (gapOnly) panel.Margin = new Thickness(0, 0, 0, AppSettings.Instance.ReaderGap);
            else if (panel.Children.FirstOrDefault() is ComicPageView page) page.Reload();
        }
    }

    internal void MoveTo(int page)
    {
        scrollTarget = null;
        requested=page;
        reachedRequested=false;
        ScrollIntoView(pages[page],ScrollIntoViewAlignment.Leading);
    }

    private void QueueReposition()
    {
        if (repositionQueued) return;
        repositionQueued = true;
        DispatcherQueue.TryEnqueue(Microsoft.UI.Dispatching.DispatcherQueuePriority.Low, () =>
        {
            repositionQueued = false;
            if (requested < 0 || !IsLoaded || ItemsPanelRoot is not ItemsStackPanel panel) return;
            if (panel.FirstVisibleIndex <= requested && requested <= panel.LastVisibleIndex) return;
            ScrollIntoView(pages[requested], ScrollIntoViewAlignment.Leading);
        });
    }

    internal void ScrollViewport(int direction)
    {
        if (scroller is null || scroller.ViewportHeight <= 0) return;
        ScrollBy(direction * scroller.ViewportHeight * 0.8);
    }

    private void ScrollBy(double delta)
    {
        if (scroller is null) return;
        requested = -1;
        var offset = scroller.VerticalOffset;
        var target = scrollTarget ?? offset;
        // 同方向的连续翻页从目标位置累加，反向时立即从当前位置回滚。
        if ((target - offset) * delta < 0) target = offset;
        target = Math.Clamp(target + delta, 0, scroller.ScrollableHeight);
        var animate = AppSettings.Instance.ReaderAnimate && uiSettings.AnimationsEnabled;
        scrollTarget = target;
        if (!scroller.ChangeView(null, target, null, !animate)) scrollTarget = null;
    }

    private void CancelAnchor()
    {
        requested = -1;
        scrollTarget = null;
    }

    private void OnManipulationStarted(object? sender, object args) => CancelAnchor();

    private void OnWheel(object sender, PointerRoutedEventArgs args)
    {
        if (scroller is null || scroller.ScrollableHeight <= 0 ||
            args.KeyModifiers != Windows.System.VirtualKeyModifiers.None) return;
        var wheel = args.GetCurrentPoint(this).Properties;
        if (wheel.IsHorizontalMouseWheel || wheel.MouseWheelDelta == 0) return;
        args.Handled = true;
        ScrollBy(-Math.Min(96, scroller.ViewportHeight * 0.16) * wheel.MouseWheelDelta / 120.0);
    }

    private void OnScrolled(object? sender,ScrollViewerViewChangedEventArgs args)
    {
        scrollRevision++;
        if (!args.IsIntermediate) scrollTarget = null;
        // 跳页和续读定位期间保留目标页，手动滚动则实时跟随可见页。
        if (args.IsIntermediate && requested >= 0) return;
        if (!args.IsIntermediate && requested < 0)
        {
            // 连续跳动时列表可能仍报告旧页或 -1，等布局完成再保存最后一次滚动的位置。
            var revision = scrollRevision;
            DispatcherQueue.TryEnqueue(Microsoft.UI.Dispatching.DispatcherQueuePriority.Low, () =>
            {
                if (revision == scrollRevision && IsLoaded && requested < 0 &&
                    ItemsPanelRoot is ItemsStackPanel { FirstVisibleIndex: >= 0 } current)
                    UpdateVisiblePage(current, isIntermediate: false);
            });
            return;
        }
        if (ItemsPanelRoot is ItemsStackPanel { FirstVisibleIndex: >= 0 } panel)
            UpdateVisiblePage(panel, args.IsIntermediate);
    }

    private void UpdateVisiblePage(ItemsStackPanel panel, bool isIntermediate)
    {
        int index=panel.FirstVisibleIndex;
        double extent = scroller?.ScrollableHeight ?? 0;
        bool layoutChanged = Math.Abs(extent - lastExtent) > 0.5;
        lastExtent = extent;
        if(requested>=0) {
            // 图片解码可能连续改变可视范围。明确选择的页在用户滚动前仍是续读位置。
            if(index<=requested && requested<=panel.LastVisibleIndex) {
                reachedRequested=true;
                index=requested;
            } else if(layoutChanged || !reachedRequested) {
                reachedRequested = false;
                QueueReposition();
                return;
            } else {
                requested=-1;
            }
        }
        else if(scroller is { ScrollableHeight: > 0 } && scroller.VerticalOffset >= scroller.ScrollableHeight - 1)
            index=pages.Count-1;
        pageChanged(index, isIntermediate);
    }
}
