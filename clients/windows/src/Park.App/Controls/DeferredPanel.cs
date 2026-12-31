using Microsoft.UI.Dispatching;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace Park.App.Controls;

// Reserve scroll space without constructing the controls of distant sections.
// Once materialized, keep the section (including edits and focus) with its page.
internal sealed class DeferredPanel : StackPanel
{
    private Action<StackPanel>? _build;
    private bool _near, _queued;

    internal DeferredPanel(double estimatedHeight, Action<StackPanel> build)
    {
        _build = build;
        MinHeight = estimatedHeight;
        EffectiveViewportChanged += ViewportChanged;
        Loaded += OnLoaded;
    }

    private void ViewportChanged(FrameworkElement sender, EffectiveViewportChangedEventArgs args)
    {
        var rect = args.EffectiveViewport;
        _near = rect.Bottom > -200 && rect.Top < ActualHeight + 200 && rect.Right > 0 && rect.Left < ActualWidth;
        Schedule();
    }

    private void OnLoaded(object sender, RoutedEventArgs args) => Schedule();

    private void Schedule()
    {
        if (!_near || !IsLoaded || _queued || _build == null) return;
        _queued = DispatcherQueue.TryEnqueue(DispatcherQueuePriority.Low, () =>
        {
            _queued = false;
            if (_near && IsLoaded) Materialize();
        });
    }

    internal bool Pending => _build != null;

    internal void Materialize()
    {
        if (_build is not { } build) return;
        _build = null;
        EffectiveViewportChanged -= ViewportChanged;
        Loaded -= OnLoaded;
        MinHeight = 0;
        build(this);
    }
}
