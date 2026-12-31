using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Park.Core.Configuration;
using Park.Core.Localization;
using Park.Native.Bindings;

namespace Park.App.Shell;

// Window-local only. A backup or a privacy change invalidates both this list and the toasts.
internal sealed class RecentFavoriteChanges : RecentChanges<FavoriteUndo>
{
    protected override string Heading => L.Tr("最近的收藏操作");
    protected override bool SameTarget(FavoriteUndo a, FavoriteUndo b) => a.Source == b.Source && a.Work == b.Work;
    protected override string Label(FavoriteUndo change, string title)
    {
        var text = L.Tr(change.Favorite ? "撤销收藏「{title}」" : "将「{title}」恢复到收藏",
            new Dictionary<string, object?> { ["title"] = string.IsNullOrWhiteSpace(title) ? change.Work : title });
        return $"{text} · \u2068{change.Source}\u2069";
    }
}

internal sealed class RecentBlockChanges : RecentChanges<BlockEdit>
{
    protected override string Heading => L.Tr("最近的屏蔽操作");
    protected override bool SameTarget(BlockEdit a, BlockEdit b) => a.SameTarget(b);
    protected override string Label(BlockEdit change, string title) =>
        $"{L.Tr("撤销")} · {change.Description} · \u2068{change.Source}\u2069";
}

internal abstract class RecentChanges<T> where T : class
{
    protected abstract string Heading { get; }
    protected abstract bool SameTarget(T a, T b);
    protected abstract string Label(T change, string title);
    private sealed record Entry(T Change, string Title);
    private readonly List<Entry> _entries = [];
    private event Action? Changed;

    internal void Remember(T change, string title)
    {
        if (AppSettings.Instance.Incognito) return;
        _entries.RemoveAll(e => SameTarget(e.Change, change));
        _entries.Insert(0, new(change, title));
        if (_entries.Count > 8) _entries.RemoveAt(8);
        Changed?.Invoke();
    }

    internal void Forget(T change)
    {
        if (_entries.RemoveAll(e => ReferenceEquals(e.Change, change)) > 0) Changed?.Invoke();
    }

    internal void ForgetWhere(Predicate<T> matches)
    {
        if (_entries.RemoveAll(e => matches(e.Change)) > 0) Changed?.Invoke();
    }

    internal void Clear()
    {
        _entries.Clear();
        Changed?.Invoke();
    }

    internal FrameworkElement CreatePanel(Func<T, Task> undo, Action refresh, Control fallback)
    {
        var rows = new StackPanel { Spacing = 6 };
        var panel = new Expander
        {
            Header = new TextBlock { Text = Heading, TextWrapping = TextWrapping.Wrap },
            HorizontalAlignment = HorizontalAlignment.Stretch,
            HorizontalContentAlignment = HorizontalAlignment.Stretch,
            Content = rows, Visibility = Visibility.Collapsed,
        };
        void Render()
        {
            ((TextBlock)panel.Header).Text = Heading;
            AutomationProperties.SetName(panel, Heading);
            rows.Children.Clear();
            if (_entries.Count == 0 || AppSettings.Instance.Incognito)
            {
                panel.IsExpanded = false;
                panel.Visibility = Visibility.Collapsed;
                return;
            }
            panel.Visibility = Visibility.Visible;
            foreach (var entry in _entries)
            {
                var change = entry.Change;
                var text = Label(change, entry.Title);
                var button = new Button
                {
                    HorizontalAlignment = HorizontalAlignment.Stretch, MinHeight = 44,
                    HorizontalContentAlignment = L.IsRtl ? HorizontalAlignment.Right : HorizontalAlignment.Left,
                    Content = new TextBlock { Text = text, TextWrapping = TextWrapping.Wrap },
                };
                AutomationProperties.SetName(button, text);
                button.Click += async (_, _) =>
                {
                    var index = rows.Children.IndexOf(button);
                    if (index < 0 || !button.IsEnabled || !_entries.Contains(entry)) return;
                    var keyboard = button.FocusState == FocusState.Keyboard;
                    button.IsEnabled = false;
                    await undo(change);
                    button.IsEnabled = true;
                    if (!panel.IsLoaded) return;
                    refresh();
                    if (!keyboard) return;
                    if (rows.Children.Count > 0 && panel.IsExpanded)
                        ((Button)rows.Children[Math.Min(index, rows.Children.Count - 1)]).Focus(FocusState.Keyboard);
                    else fallback.Focus(FocusState.Keyboard);
                };
                rows.Children.Add(button);
            }
        }
        panel.Loaded += (_, _) => { Changed += Render; Render(); };
        panel.Unloaded += (_, _) =>
        {
            Changed -= Render;
            rows.Children.Clear();
            panel.IsExpanded = false;
        };
        return panel;
    }
}
