using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;

namespace Park.App.Views;

// Slider consumes pointer events internally. Mark the drag before the base
// class changes Value, including when the user presses the track directly.
internal sealed class SeekSlider : Slider
{
    private uint? _pointer;
    private bool _syncing;
    private bool _releasing;
    internal bool Previewing => _pointer.HasValue;
    internal Action<double>? Commit { get; set; }

    internal SeekSlider()
    {
        FlowDirection = FlowDirection.LeftToRight;
        ValueChanged += (_, e) =>
        {
            if (!_syncing && !Previewing) Commit?.Invoke(e.NewValue);
        };
        LostFocus += (_, _) => CancelPreview();
        Unloaded += (_, _) => CancelPreview();
    }

    internal void Sync(double value, double duration)
    {
        if (Previewing) return;
        _syncing = true;
        try
        {
            Maximum = Math.Max(1, duration);
            Value = duration > 0 ? Math.Clamp(value, 0, Maximum) : 0;
        }
        finally { _syncing = false; }
    }

    internal Action? PreviewCanceled { get; set; }
    internal void CancelPreview()
    {
        if (!Previewing || _releasing) return;
        _pointer = null;
        PreviewCanceled?.Invoke();
    }

    protected override void OnPointerPressed(PointerRoutedEventArgs e)
    {
        if (e.GetCurrentPoint(this).Properties.IsLeftButtonPressed) _pointer = e.Pointer.PointerId;
        base.OnPointerPressed(e);
    }

    protected override void OnPointerReleased(PointerRoutedEventArgs e)
    {
        bool commit = _pointer == e.Pointer.PointerId;
        // Release may synchronously raise CaptureLost inside Slider.
        _releasing = commit;
        try { base.OnPointerReleased(e); }
        finally { _releasing = false; }
        if (!commit) return;
        _pointer = null;
        Commit?.Invoke(Value);
    }

    protected override void OnPointerCanceled(PointerRoutedEventArgs e)
    {
        base.OnPointerCanceled(e);
        CancelPreview();
    }

    protected override void OnPointerCaptureLost(PointerRoutedEventArgs e)
    {
        base.OnPointerCaptureLost(e);
        CancelPreview();
    }
}
