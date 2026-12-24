using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Markup;
using Park.Library;

namespace Park.App.Views;

internal sealed class DownloadList : ListView
{
    internal sealed record Row(FrameworkElement Content, Action Refresh);
    private readonly HashSet<string> _pending = new(StringComparer.Ordinal);
    private readonly Dictionary<string, (Border Host, Row Row)> _visible = new(StringComparer.Ordinal);
    private readonly Func<DownloadTaskItem, Row> _build;

    public DownloadList(DownloadCoordinator manager, Func<DownloadTaskItem, Row> build, Action<DownloadList> reload)
    {
        _build = build;
        SelectionMode = ListViewSelectionMode.Extended;
        HorizontalContentAlignment = HorizontalAlignment.Stretch;
        ItemTemplate = (DataTemplate)XamlReader.Load("""
            <DataTemplate xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation">
                <Border HorizontalAlignment="Stretch"/>
            </DataTemplate>
            """);
        ContainerContentChanging += Bind;

        var dispatcher = DispatcherQueue;
        var timer = dispatcher.CreateTimer();
        timer.Interval = TimeSpan.FromMilliseconds(50);
        timer.IsRepeating = false;
        bool scheduled = false, structural = false;
        void Schedule(string? uid)
        {
            lock (_pending)
            {
                if (uid is null) structural = true;
                else _pending.Add(uid);
                if (scheduled) return;
                scheduled = dispatcher.TryEnqueue(() => { if (IsLoaded) timer.Start(); });
            }
        }
        void Changed() => Schedule(null);
        timer.Tick += (_, _) =>
        {
            bool reset;
            string[] ids;
            lock (_pending)
            {
                reset = structural;
                ids = [.. _pending];
                _pending.Clear();
                structural = scheduled = false;
            }
            if (!IsLoaded) return;
            if (reset) reload(this);
            else RefreshProgress(ids);
        };
        Loaded += (_, _) =>
        {
            manager.TasksChanged += Changed;
            manager.ProgressChanged += Schedule;
            reload(this);
        };
        Unloaded += (_, _) =>
        {
            manager.TasksChanged -= Changed;
            manager.ProgressChanged -= Schedule;
            timer.Stop();
            lock (_pending)
            {
                _pending.Clear();
                scheduled = structural = false;
            }
        };
    }

    private void RefreshProgress(string[] ids)
    {
        foreach (var uid in ids)
            if (_visible.TryGetValue(uid, out var current))
                current.Row.Refresh();
    }

    private void Bind(ListViewBase sender, ContainerContentChangingEventArgs args)
    {
        var box = args.ItemContainer;
        if (box.ContentTemplateRoot is not Border host)
        {
            if (!args.InRecycleQueue && args.Phase == 0) args.RegisterUpdateCallback(Bind);
            return;
        }
        if (host.Tag is string prior && _visible.TryGetValue(prior, out var old) && old.Host == host)
            _visible.Remove(prior);
        host.Child = null;
        host.Tag = null;
        if (args.InRecycleQueue || args.Item is not DownloadTaskItem task) return;
        box.HorizontalContentAlignment = HorizontalAlignment.Stretch;
        box.Padding = new Thickness(24, 8, 24, 8);
        var row = _build(task);
        _visible[task.Uid] = (host, row);
        host.Tag = task.Uid;
        host.Child = row.Content;
        row.Refresh();
        args.Handled = true;
    }
}
