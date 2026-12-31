using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Windows.System;

namespace Park.App.Controls;

internal static class HorizontalStrip
{
    public static ScrollView Create(UIElement? content = null, UIElement? wheelHost = null)
    {
        // Opt out before WinUI can map a vertical wheel to the only enabled axis.
        // Touch and precision touchpad panning stay with the native presenter.
        var strip = new ScrollView
        {
            Content = content,
            ContentOrientation = ScrollingContentOrientation.Horizontal,
            HorizontalScrollBarVisibility = wheelHost is null
                ? ScrollingScrollBarVisibility.Auto : ScrollingScrollBarVisibility.Hidden,
            VerticalScrollBarVisibility = ScrollingScrollBarVisibility.Hidden,
            VerticalScrollMode = ScrollingScrollMode.Disabled,
            IgnoredInputKinds = ScrollingInputKinds.MouseWheel,
        };
        // Even instant scrolls complete asynchronously. High-resolution wheels
        // can deliver several deltas before HorizontalOffset catches up.
        var wheelOptions = new ScrollingScrollOptions(ScrollingAnimationMode.Disabled);
        int pendingId = -1;
        double pendingOffset = 0;
        strip.ScrollCompleted += (_, args) =>
        {
            if (args.CorrelationId == pendingId) pendingId = -1;
        };
        strip.Unloaded += (_, _) => pendingId = -1;

        // A shelf's paging buttons are siblings of the viewport.
        (wheelHost ?? strip).PointerWheelChanged += (_, e) =>
        {
            var wheel = e.GetCurrentPoint(strip).Properties;
            if (wheel.MouseWheelDelta == 0) return;
            if (e.KeyModifiers == VirtualKeyModifiers.Control && !wheel.IsHorizontalMouseWheel)
            {
                // MainWindow listens to handled events for Ctrl+wheel zoom.
                // Keep the containing ScrollViewer from also moving the page.
                e.Handled = true;
                return;
            }
            if (e.KeyModifiers is not (VirtualKeyModifiers.None or VirtualKeyModifiers.Shift)) return;
            if (!wheel.IsHorizontalMouseWheel && e.KeyModifiers != VirtualKeyModifiers.Shift) return;

            // Explicit horizontal gestures stay on this axis even at an edge.
            e.Handled = true;
            var delta = wheel.IsHorizontalMouseWheel ? wheel.MouseWheelDelta : -wheel.MouseWheelDelta;
            var offset = pendingId >= 0 ? pendingOffset : strip.HorizontalOffset;
            var next = Math.Clamp(offset + delta * 1.15, 0, strip.ScrollableWidth);
            if (Math.Abs(next - offset) < 0.5) return;
            pendingOffset = next;
            pendingId = strip.ScrollTo(next, 0, wheelOptions);
        };
        return strip;
    }

    // Fixed headers have no scrolling page ancestor. Resolve the current body
    // on demand because a site can replace its results when changing feeds.
    public static void ForwardVerticalWheel(UIElement header, Func<ScrollViewer?> body)
    {
        header.PointerWheelChanged += (_, e) =>
        {
            if (e.KeyModifiers != VirtualKeyModifiers.None) return;
            var wheel = e.GetCurrentPoint(header).Properties;
            if (wheel.IsHorizontalMouseWheel || wheel.MouseWheelDelta == 0 ||
                body() is not { ScrollableHeight: > 0 } scroll) return;
            var step = Math.Min(96, scroll.ViewportHeight * 0.16) * wheel.MouseWheelDelta / 120.0;
            var next = Math.Clamp(scroll.VerticalOffset - step, 0, scroll.ScrollableHeight);
            if (next != scroll.VerticalOffset)
                e.Handled = scroll.ChangeView(null, next, null, disableAnimation: true);
        };
    }
}
