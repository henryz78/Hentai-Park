using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Park.App.Controls;
using Park.App.Services;
using Park.App.Theme;
using Park.Core.Localization;
using Park.Core.Models;
using Park.Engine.Sources;

namespace Park.App.Views;

/// <summary>A feed's declared taxonomy. A local lookup never changes the candidate set.</summary>
internal static class SourceDirectoryView
{
    internal static IReadOnlyList<FilterOptionDef> Fields(FeedDefinition? feed)
    {
        var field = feed?.Options.FirstOrDefault(item => item.Key == feed.DirectoryOption && item.Type is "select" or "multi");
        if (feed == null || field == null) return [];
        var ordered = new List<FilterOptionDef>();
        var visited = new HashSet<string>();
        void Add(FilterOptionDef item)
        {
            if (!visited.Add(item.Key)) return;
            foreach (var key in item.DependsOn ?? [])
                if (feed.Options.FirstOrDefault(parent => parent.Key == key) is { } parent) Add(parent);
            ordered.Add(item);
        }
        Add(field);
        return ordered;
    }

    // Resolve the raw values used by both the editor and first-page restore.
    internal static JsonObject? Parents(FilterOptionDef option, IReadOnlyList<FilterOptionDef> fields, JsonObject values)
    {
        var parents = new JsonObject();
        foreach (var key in option.DependsOn ?? [])
        {
            var value = values[key] ?? fields.FirstOrDefault(f => f.Key == key)?.DefaultChoice;
            if (value is not JsonValue || value.ToString().Length == 0) return null;
            parents[key] = value.DeepClone();
        }
        return parents;
    }

    internal static async Task<FilterOptionDef?> InvalidSelectionAsync(string source, string? feed, string keyword,
        IReadOnlyList<FilterOptionDef> fields, JsonObject values, CancellationToken ct)
    {
        foreach (var option in fields)
        {
            if (option.Type is not ("multi" or "select")) continue;
            var raw = values[option.Key];
            if (raw is null or JsonArray { Count: 0 } || raw.ToString().Length == 0) continue;
            var parents = Parents(option, fields, values);
            if (parents == null || option.KeywordDependent && string.IsNullOrWhiteSpace(keyword)) return option;
            var choices = option.Values;
            if (option.Dynamic)
            {
                var input = new JsonObject { ["scope"] = feed == null ? "search" : "feed",
                    ["filter"] = option.Key, ["values"] = parents };
                if (feed != null) input["feed"] = feed;
                else if (option.KeywordDependent) input["keyword"] = keyword;
                choices = await AppHost.Instance.Sources.FilterChoicesAsync(source, input, ct);
                ct.ThrowIfCancellationRequested();
            }
            bool Missing(JsonNode? value) => !choices.Any(row => JsonNode.DeepEquals(row.Value, value));
            if (raw is JsonArray items ? items.Any(Missing) : Missing(raw)) return option;
        }
        return null;
    }

    internal static FrameworkElement Create(InstalledSourceRecord site, FeedDefinition feed,
        JsonObject saved, Action<JsonObject, string> open)
    {
        var fields = Fields(feed);
        var field = fields[^1];
        var multi = field.Type == "multi";
        var values = (JsonObject)saved.DeepClone();
        var root = new Grid();
        root.RowDefinitions.Add(new() { Height = GridLength.Auto });
        root.RowDefinitions.Add(new() { Height = new GridLength(1, GridUnitType.Star) });
        root.RowDefinitions.Add(new() { Height = GridLength.Auto });
        var parentTools = new FlowWrapPanel { HorizontalSpacing = 10, VerticalSpacing = 8 };
        var title = L.TranslatePlugin(site.Manifest.I18n, field.Label);
        var search = new TextBox {
            PlaceholderText = L.Tr("在{category}中搜索").Replace("{category}", title),
            MinWidth = 130, Visibility = Visibility.Collapsed,
        };
        Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(search, search.PlaceholderText);
        var state = new StackPanel { Spacing = 6 };
        var header = new StackPanel { Spacing = 12, Margin = new Thickness(0, 0, 0, 8) };
        void UpdateHeader()
        {
            state.Visibility = state.Children.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
            header.Visibility = header.Children.Any(item => item.Visibility == Visibility.Visible)
                ? Visibility.Visible : Visibility.Collapsed;
        }
        if (title != L.TranslatePlugin(site.Manifest.I18n, feed.Label))
            header.Children.Add(ParkKit.SerifHeader(title, 20));
        if (fields.Count > 1) header.Children.Add(parentTools);
        header.Children.Add(search);
        header.Children.Add(state);
        root.Children.Add(header);
        var list = new ListView {
            SelectionMode = multi ? ListViewSelectionMode.Multiple : ListViewSelectionMode.None,
            IsItemClickEnabled = !multi, DisplayMemberPath = nameof(FeedChoice.Label)
        };
        Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(list, title);
        Grid.SetRow(list, 1);
        root.Children.Add(list);
        var actions = new FlowWrapPanel { HorizontalSpacing = 8, VerticalSpacing = 6 };
        Grid.SetRow(actions, 2);
        root.Children.Add(actions);
        var confirm = ParkKit.PrimaryButton(L.Tr("查看结果"));
        var counter = new TextBlock { VerticalAlignment = VerticalAlignment.Center };
        var clear = ParkKit.TonalButton(L.Tr("清除本组"));
        if (multi)
        {
            actions.Margin = new Thickness(0, 8, 0, 0);
            actions.Children.Add(counter);
            actions.Children.Add(clear);
            actions.Children.Add(confirm);
        }
        var selected = new JsonArray();
        if ((values[field.Key] as JsonArray ?? field.DefaultSelections) is { } initial)
            selected = (JsonArray)initial.DeepClone();
        var rows = Array.Empty<FeedChoice>();
        IReadOnlyList<FeedChoice> originals = [];
        var binding = false;
        var loaded = false;
        CancellationTokenSource? pending = null;
        bool Known(JsonNode? value) => rows.Any(row => JsonNode.DeepEquals(row.Value, value));

        void Validate()
        {
            if (!loaded) return;
            state.Children.Clear();
            var lost = multi ? selected.Where(v => !Known(v)).ToList()
                : values[field.Key] is { } single && !Known(single) ? [single] : new List<JsonNode?>();
            if (lost.Count > 0)
            {
                state.Children.Add(new TextBlock { Text = L.Tr("已失效的选项") + " · " + string.Join("、", lost), TextWrapping = TextWrapping.Wrap });
                state.Children.Add(ParkKit.TonalButton(L.Tr("移除"), onClick: () =>
                {
                    values.Remove(field.Key);
                    selected = new JsonArray(selected.Where(Known).Select(v => v?.DeepClone()).ToArray());
                    Validate();
                }));
            }
            if (list.Items.Count == 0) state.Children.Add(new TextBlock { Text = L.Tr("没有结果") });
            UpdateHeader();
            counter.Text = L.Tr("已选 {count}").Replace("{count}", selected.Count.ToString());
            clear.IsEnabled = selected.Count > 0;
            confirm.IsEnabled = rows.Length > 0 && lost.Count == 0;
        }
        void Display()
        {
            if (!loaded) return;
            binding = true;
            try
            {
                var term = search.Text.Trim();
                var shown = rows.Where((row, index) => row.Label.Contains(term, StringComparison.CurrentCultureIgnoreCase)
                    || originals[index].Label.Contains(term, StringComparison.CurrentCultureIgnoreCase)).ToArray();
                list.ItemsSource = shown;
                if (multi)
                    foreach (var row in shown)
                        if (selected.Any(v => JsonNode.DeepEquals(row.Value, v))) list.SelectedItems.Add(row);
            }
            finally { binding = false; }
            Validate();
        }

        async Task LoadAsync(SiteVerification? resume = null)
        {
            pending?.Cancel();
            using var request = pending = new CancellationTokenSource();
            loaded = false;
            search.Visibility = Visibility.Collapsed;
            confirm.IsEnabled = clear.IsEnabled = search.IsEnabled = false;
            list.ItemsSource = null;
            parentTools.Children.Clear();
            state.Children.Clear();
            state.Children.Add(new ProgressRing { IsActive = true, Width = 26, Height = 26 });
            UpdateHeader();
            try
            {
                foreach (var option in fields)
                {
                    var parents = Parents(option, fields, values);
                    if (parents == null)
                    {
                        state.Children.Clear();
                        state.Children.Add(new TextBlock { Text = L.Tr("请先选择上级条件或输入关键词") });
                        return;
                    }
                    IReadOnlyList<FeedChoice> choices = option.Values;
                    if (option.Dynamic)
                    {
                        var input = new JsonObject { ["scope"] = "feed", ["feed"] = feed.Key, ["filter"] = option.Key, ["values"] = parents };
                        choices = await AppHost.Instance.Sources.FilterChoicesAsync(site.Key, input, request.Token, resume);
                        request.Token.ThrowIfCancellationRequested();
                    }
                    var labels = await DetailTagMenu.ReadChoicesAsync(site.Key, choices.Select(row => (option.Key, row.Label)), request.Token);
                    request.Token.ThrowIfCancellationRequested();
                    var displayed = choices.Select(row => row with {
                        Label = labels.GetValueOrDefault((option.Key, row.Label))
                            ?? (option.Dynamic ? row.Label : L.TranslatePlugin(site.Manifest.I18n, row.Label))
                    }).ToArray();
                    if (option == field) { originals = choices; rows = displayed; break; }
                    choices = displayed;
                    var picker = new ComboBox {
                        Header = L.TranslatePlugin(site.Manifest.I18n, option.Label), ItemsSource = choices,
                        DisplayMemberPath = nameof(FeedChoice.Label), MinWidth = 140
                    };
                    var match = choices.FirstOrDefault(row => JsonNode.DeepEquals(row.Value, values[option.Key] ?? option.DefaultChoice));
                    picker.SelectedItem = match;
                    parentTools.Children.Add(picker);
                    picker.SelectionChanged += (_, _) =>
                    {
                        if (picker.SelectedItem is not FeedChoice choice) return;
                        values[option.Key] = choice.Value.DeepClone();
                        var changed = new HashSet<string> { option.Key };
                        while (feed.Options.Any(child => child.DependsOn?.Any(changed.Contains) == true &&
                            changed.Add(child.Key))) { }
                        foreach (var key in changed.Where(key => key != option.Key)) values.Remove(key);
                        selected.Clear();
                        search.Text = "";
                        _ = LoadAsync();
                    };
                    if (match == null)
                    {
                        state.Children.Clear();
                        state.Children.Add(new TextBlock { Text = values.ContainsKey(option.Key)
                            ? L.Tr("已失效的选项") + " · " + values[option.Key] : L.Tr("请先选择上级条件或输入关键词") });
                        return;
                    }
                }
                loaded = true;
                search.Visibility = rows.Length > 8 || search.Text.Length > 0 ? Visibility.Visible : Visibility.Collapsed;
                search.IsEnabled = true;
                Display();
            }
            catch (Exception) when (request.IsCancellationRequested) { }
            catch (Exception error)
            {
                state.Children.Clear();
                state.Children.Add(new TextBlock { Text = L.Tr("加载失败") });
                state.Children.Add(VerificationView.Action(error, LoadAsync) ?? ParkKit.TonalButton(L.Tr("重试"), onClick: () => _ = LoadAsync()));
            }
            finally { if (pending == request) pending = null; }
        }

        search.TextChanged += (_, _) => Display();
        void ClearDependentValues()
        {
            var changed = new HashSet<string> { field.Key };
            while (feed.Options.Any(child => child.DependsOn?.Any(changed.Contains) == true &&
                changed.Add(child.Key))) { }
            foreach (var key in changed.Where(key => key != field.Key)) values.Remove(key);
        }
        list.ItemClick += (_, args) =>
        {
            if (multi || !loaded || args.ClickedItem is not FeedChoice row) return;
            if (!JsonNode.DeepEquals(values[field.Key], row.Value)) ClearDependentValues();
            values[field.Key] = row.Value.DeepClone();
            open((JsonObject)values.DeepClone(), row.Label);
        };
        list.SelectionChanged += (_, args) =>
        {
            if (!multi || !loaded || binding) return;
            foreach (var row in args.RemovedItems.OfType<FeedChoice>())
                for (var i = selected.Count - 1; i >= 0; i--)
                    if (JsonNode.DeepEquals(row.Value, selected[i])) selected.RemoveAt(i);
            foreach (var row in args.AddedItems.OfType<FeedChoice>())
                if (!selected.Any(v => JsonNode.DeepEquals(row.Value, v))) selected.Add(row.Value.DeepClone());
            Validate();
        };
        clear.Click += (_, _) => { selected.Clear(); Display(); };
        confirm.Click += (_, _) =>
        {
            if (!loaded || rows.Length == 0 || !selected.All(Known)) return;
            if (!JsonNode.DeepEquals(values[field.Key], selected)) ClearDependentValues();
            values[field.Key] = selected.DeepClone();
            var label = selected.Count switch
            {
                0 => L.Tr("全部"),
                1 or 2 => string.Join(" · ", rows.Where(row => selected.Any(value => JsonNode.DeepEquals(row.Value, value))).Select(row => row.Label)),
                _ => counter.Text,
            };
            open((JsonObject)values.DeepClone(), label);
        };
        root.Loaded += (_, _) => { if (!loaded && pending == null) _ = LoadAsync(); };
        root.Unloaded += (_, _) => pending?.Cancel();
        return root;
    }
}
