using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Park.App.Services;
using Park.App.Shell;
using Park.Core.Configuration;
using Park.Core.Localization;
using Park.Engine.Runtime;
using Park.Engine.Sources;
using Park.Native.Bindings;

namespace Park.App.Views;

internal sealed record SearchSuggestionItem(string Source, string Keyword, string Label);

internal static class SearchSuggestions
{
    internal static List<InstalledSourceRecord> Targets(string? category, bool metadataOnly, bool all = false)
    {
        var excluded = AppSettings.Instance.AggregateExcluded.ToHashSet(StringComparer.Ordinal);
        return AppHost.Instance.Sources.AllSources
            .Where(s => s.Enabled && s.Manifest.Capabilities.MetadataOnly == metadataOnly && !s.Manifest.Capabilities.RankingOnly
                && (s.Manifest.Capabilities.Search || metadataOnly && s.Manifest.Capabilities.MetadataSearch))
            .Where(s => (category == null || s.Manifest.Category == category) && (all || !excluded.Contains(s.Key)))
            .ToList();
    }

    internal static Expander ExclusionControl(string? category = null, bool metadataOnly = false, Action<int>? changed = null)
    {
        var panel = new StackPanel { Spacing = 6 };
        var control = new Expander { Header = L.Tr("参与搜索的站点"), Content = panel,
            HorizontalContentAlignment = HorizontalAlignment.Stretch, HorizontalAlignment = HorizontalAlignment.Stretch };
        void Update()
        {
            int active = Targets(category, metadataOnly).Count;
            int available = Targets(category, metadataOnly, all: true).Count;
            control.Header = $"{L.Tr("参与搜索的站点")} · {active} / {available}";
            changed?.Invoke(active);
        }
        Update();
        control.Expanding += (_, _) =>
        {
            panel.Children.Clear();
            var settings = AppSettings.Instance;
            var excluded = settings.AggregateExcluded.ToHashSet(StringComparer.Ordinal);
            foreach (var source in Targets(category, metadataOnly, all: true))
            {
                var check = new CheckBox { Content = source.Manifest.Name, IsChecked = !excluded.Contains(source.Key) };
                check.Click += (_, _) =>
                {
                    var current = settings.AggregateExcluded.ToHashSet(StringComparer.Ordinal);
                    if (check.IsChecked == true) current.Remove(source.Key);
                    else current.Add(source.Key);
                    settings.AggregateExcluded = current.Order(StringComparer.Ordinal).ToArray();
                    Update();
                };
                panel.Children.Add(check);
            }
        };
        return control;
    }

    internal static bool OpenSelection(AutoSuggestBox box, AutoSuggestBoxQuerySubmittedEventArgs query)
    {
        if (query.ChosenSuggestion is not SearchSuggestionItem row || MainWindow.OwnerOf(box) is not { } window) return false;
        if (!AppSettings.Instance.AggregateExcluded.Contains(row.Source)) window.OpenSource(row.Source, row.Keyword);
        return true;
    }

    private static TextBox? Editor(DependencyObject root)
    {
        if (root is TextBox editor) return editor;
        for (int i = 0; i < VisualTreeHelper.GetChildrenCount(root); i++)
            if (Editor(VisualTreeHelper.GetChild(root, i)) is { } found) return found;
        return null;
    }

    private static async Task<JsonArray> DictionaryAsync(string source, string query, string locale, CancellationToken ct)
    {
        try
        {
            var bytes = await AppHost.Instance.Database.DictionaryAsync(source, locale, ct).ConfigureAwait(false);
            if (bytes != null)
            {
                using var dictionary = new SearchDictionary(bytes, source, locale);
                ct.ThrowIfCancellationRequested();
                return JsonNode.Parse(dictionary.Suggestions(query))!.AsArray();
            }
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or PreferenceException or StorageException) { }
        return [];
    }

    internal static void Attach(AutoSuggestBox box, string? category = null,
        InstalledSourceRecord? site = null, ReviewSitePage? review = null)
    {
        var settings = AppSettings.Instance;
        CancellationTokenSource? pending = null;
        bool composing = false;
        TextBox? editor = null;
        box.DisplayMemberPath = nameof(SearchSuggestionItem.Label);
        box.TextMemberPath = nameof(SearchSuggestionItem.Keyword);
        void Cancel()
        {
            pending?.Cancel();
            pending = null;
            box.ItemsSource = null;
        }
        void Changed(SettingsDomain domain, string key)
        {
            if (key is "incognito" or "aggregateExcluded" or "onlineSearchSuggestions")
                box.DispatcherQueue.TryEnqueue(Cancel);
        }
        void CompositionStarted(TextBox sender, TextCompositionStartedEventArgs args) { composing = true; Cancel(); }
        void CompositionEnded(TextBox sender, TextCompositionEndedEventArgs args) { composing = false; _ = Refresh(); }
        box.Loaded += (_, _) =>
        {
            settings.Changed += Changed;
            if ((editor = Editor(box)) == null) return;
            editor.TextCompositionStarted += CompositionStarted;
            editor.TextCompositionEnded += CompositionEnded;
        };
        box.Unloaded += (_, _) =>
        {
            settings.Changed -= Changed;
            Cancel();
            composing = false;
            if (editor == null) return;
            editor.TextCompositionStarted -= CompositionStarted;
            editor.TextCompositionEnded -= CompositionEnded;
            editor = null;
        };
        box.LostFocus += (_, _) => box.DispatcherQueue.TryEnqueue(() =>
        {
            if (!box.IsSuggestionListOpen && editor?.FocusState == FocusState.Unfocused) Cancel();
        });
        box.QuerySubmitted += (_, _) => Cancel();
        box.TextChanged += (sender, args) =>
        {
            if (args.Reason == AutoSuggestionBoxTextChangeReason.UserInput) _ = Refresh();
            else if (args.Reason == AutoSuggestionBoxTextChangeReason.ProgrammaticChange) Cancel();
        };

        async Task Refresh()
        {
            Cancel();
            bool Allowed() => box.IsLoaded && !composing && settings.OnlineSearchSuggestions && !settings.Incognito
                && (box.FocusState != FocusState.Unfocused || editor is { FocusState: not FocusState.Unfocused });
            if (!Allowed() || string.IsNullOrWhiteSpace(box.Text) || char.IsWhiteSpace(box.Text[^1])) return;
            string keyword = box.Text.Trim();
            if (site == null && AppHost.Instance.Sources.TryResolveDirectInput(keyword) != null) return;
            using var request = new CancellationTokenSource();
            pending = request;
            try
            {
                await Task.Delay(300, request.Token);
                if (!Allowed()) return;
                var sites = (site == null ? Targets(category, false) : [site])
                    .Where(s => s.Enabled && s.Manifest.Capabilities.SearchSuggestions).ToArray();
                var locale = L.CurrentLocale;
                var groups = new Dictionary<string, SearchSuggestionItem[]>();
                using var slots = new SemaphoreSlim(4);
                async Task Load(InstalledSourceRecord source)
                {
                    await slots.WaitAsync(request.Token);
                    try
                    {
                        var local = await Task.Run(() => DictionaryAsync(source.Key, keyword, locale, request.Token), request.Token);
                        if (!Allowed() || request.IsCancellationRequested) return;
                        var rows = await AppHost.Instance.Sources.SearchSuggestionsAsync(source.Key, keyword, request.Token, review, local);
                        if (!Allowed() || pending != request || request.IsCancellationRequested || box.Text.Trim() != keyword) return;
                        groups[source.Key] = rows.Select(row => new SearchSuggestionItem(source.Key, row["keyword"]!.ToString(),
                            string.Join(" · ", new[] { row["label"]?.ToString(), site == null ? source.Manifest.Name : null,
                                row["subtitle"]?.ToString() }.Where(s => !string.IsNullOrWhiteSpace(s)))))
                            .DistinctBy(row => row.Keyword).Take(20).ToArray();
                        box.ItemsSource = sites.SelectMany(s => groups.GetValueOrDefault(s.Key) ?? []).ToList();
                    }
                    catch (Exception) { /* A failed source must not clear another group's suggestions. */ }
                    finally { slots.Release(); }
                }
                await Task.WhenAll(sites.Select(Load));
            }
            catch (OperationCanceledException) { }
            finally { if (pending == request) pending = null; }
        }
    }
}
