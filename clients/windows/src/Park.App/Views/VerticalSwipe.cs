using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Windows.Foundation;

namespace Park.App.Views;

internal static class VerticalSwipe
{
    internal static void Attach(Border frame, FrameworkElement picture, Func<object, bool> allowed, Action<int> move)
    {
        uint? pointer = null;
        Point start = default;
        bool vertical = false;
        var offset = new TranslateTransform();
        picture.RenderTransform = offset;

        void Cancel()
        {
            pointer = null;
            offset.Y = 0;
            vertical = false;
        }
        frame.AddHandler(UIElement.PointerPressedEvent, new PointerEventHandler((_, e) =>
        {
            if (pointer != null) { Cancel(); frame.ReleasePointerCaptures(); return; }
            var point = e.GetCurrentPoint(frame);
            if (!point.Properties.IsLeftButtonPressed || !allowed(e.OriginalSource)) return;
            pointer = e.Pointer.PointerId;
            start = point.Position;
        }), true);
        frame.AddHandler(UIElement.PointerMovedEvent, new PointerEventHandler((_, e) =>
        {
            if (pointer != e.Pointer.PointerId) return;
            var point = e.GetCurrentPoint(frame).Position;
            var dx = Math.Abs(point.X - start.X);
            var dy = point.Y - start.Y;
            if (!vertical)
            {
                if (Math.Max(dx, Math.Abs(dy)) < 12) return;
                if (Math.Abs(dy) < dx * 1.35 || !frame.CapturePointer(e.Pointer)) { Cancel(); return; }
                vertical = true;
            }
            offset.Y = Math.Clamp(dy * .35, -80, 80);
            e.Handled = true;
        }), true);
        frame.AddHandler(UIElement.PointerReleasedEvent, new PointerEventHandler((_, e) =>
        {
            if (pointer != e.Pointer.PointerId) return;
            var dy = e.GetCurrentPoint(frame).Position.Y - start.Y;
            var commit = vertical && Math.Abs(dy) >= Math.Clamp(frame.ActualHeight * .15, 48, 120);
            e.Handled |= vertical;
            Cancel();
            frame.ReleasePointerCapture(e.Pointer);
            if (commit) move(-Math.Sign(dy));
        }), true);
        void Lost(object sender, PointerRoutedEventArgs e)
        {
            if (pointer == e.Pointer.PointerId) Cancel();
        }
        frame.PointerCanceled += Lost;
        frame.PointerCaptureLost += Lost;
        frame.PointerExited += (_, e) => { if (!vertical) Lost(frame, e); };
        frame.Unloaded += (_, _) => Cancel();
    }
}
