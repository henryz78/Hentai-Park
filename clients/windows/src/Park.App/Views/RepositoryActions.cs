using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Park.App.Controls;
using Park.App.Theme;
using Park.App.Services;
using Park.Core.Configuration;
using Park.Core.Localization;
using Park.Engine.Sources;

namespace Park.App.Views;

public static partial class LibraryAndSettingsViews
{
    private sealed class SiteFilters
    {
        private readonly TextBox search = new() { PlaceholderText = L.Tr("搜索站点") };
        private readonly ComboBox category = new() { MaxWidth = 160 };
        public Grid Bar { get; } = new() { ColumnSpacing = 8 };
        public bool Active => category.SelectedIndex > 0 || !string.IsNullOrWhiteSpace(search.Text);
        public event Action? Changed;

        public void FocusSearch() => search.Focus(FocusState.Keyboard);

        public SiteFilters()
        {
            Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(search, search.PlaceholderText);
            Bar.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            Bar.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            Bar.Children.Add(search);
            Grid.SetColumn(category, 1);
            Bar.Children.Add(category);
            search.TextChanged += (_, _) => Changed?.Invoke();
            category.SelectionChanged += (_, _) => { if (!updating) Changed?.Invoke(); };
        }

        private bool updating;
        private string[] ids = [];
        public void Categories(IEnumerable<string?> categories)
        {
            var next = categories.Select(id => string.IsNullOrWhiteSpace(id) ? "other" : id)
                .Distinct().OrderBy(id => L.DomainDisplayName(id)).ToArray();
            if (category.ItemsSource != null && ids.SequenceEqual(next)) return;
            var previous = category.SelectedIndex > 0 ? ids[category.SelectedIndex - 1] : "";
            updating = true;
            ids = next;
            category.ItemsSource = new[] { L.Tr("全部分类") }.Concat(ids.Select(id => L.DomainDisplayName(id))).ToArray();
            category.SelectedIndex = Array.IndexOf(ids, previous) + 1;
            updating = false;
        }

        public bool Matches(string key, string name, string? domain, string? description)
        {
            if (string.IsNullOrWhiteSpace(domain)) domain = "other";
            if (category.SelectedIndex > 0 && ids[category.SelectedIndex - 1] != domain) return false;
            var q = search.Text.Trim();
            return q.Length == 0 || new[] { key, name, domain, L.DomainDisplayName(domain), description }
                .Any(value => value?.Contains(q, StringComparison.OrdinalIgnoreCase) == true);
        }

        public bool Matches(InstalledSourceRecord site) =>
            Matches(site.Key, site.Manifest.Name, site.Manifest.Category, site.Manifest.Description);
    }

    private static FrameworkElement RepositoryActions(TextBlock status, Action refresh, SiteFilters filters)
    {
        var manager = AppHost.Instance.Sources;
        var tools = new FlowWrapPanel { HorizontalSpacing = 8, VerticalSpacing = 8 };
        var lifetime = new CancellationTokenSource();
        var updates = new TextBlock { VerticalAlignment = VerticalAlignment.Center };
        var timer = new DispatcherTimer { Interval = TimeSpan.FromHours(6) };
        var scanning = false;
        async Task CountUpdates()
        {
            if (scanning || lifetime.IsCancellationRequested) return;
            scanning = true;
            var token = lifetime.Token;
            var count = 0;
            try
            {
                foreach (var url in manager.RepositoryUrls)
                {
                    if (token.IsCancellationRequested) return;
                    using var timeout = CancellationTokenSource.CreateLinkedTokenSource(token);
                    timeout.CancelAfter(TimeSpan.FromSeconds(20));
                    try
                    {
                        var rows = await manager.CheckRepositoryAsync(url, timeout.Token);
                        count += rows.Count(row => manager.IsRegistered(row.Key));
                    }
                    catch (Exception) { continue; }
                }
                if (!token.IsCancellationRequested)
                    updates.Text = count > 0 ? L.Tr("更新全部") + $" ({count})" : "";
            }
            finally { scanning = false; }
        }
        timer.Tick += async (_, _) => await CountUpdates();
        tools.Loaded += async (_, _) =>
        {
            if (lifetime.IsCancellationRequested) lifetime = new CancellationTokenSource();
            timer.Start();
            await CountUpdates();
        };
        tools.Unloaded += (_, _) => { timer.Stop(); lifetime.Cancel(); };
        var buttons = new List<Button>();
        void AddAction(string label, Func<Task> run)
        {
            var button = ParkKit.TonalButton(L.Tr(label));
            button.Content = new TextBlock
            {
                Text = L.Tr(label), TextWrapping = TextWrapping.Wrap,
                TextAlignment = TextAlignment.Center, TextLineBounds = TextLineBounds.Tight,
            };
            buttons.Add(button);
            tools.Children.Add(button);
            button.Click += async (_, _) =>
            {
                foreach (var b in buttons) b.IsEnabled = false;
                status.Visibility = Visibility.Collapsed;
                try { await run(); }
                catch (OperationCanceledException) { }
                catch { ShowStatus("加载失败"); }
                finally
                {
                    foreach (var b in buttons) b.IsEnabled = true;
                    if (tools.IsLoaded) refresh();
                }
            };
        }
        void ShowStatus(string key)
        {
            status.Text = L.Tr(key);
            status.Visibility = Visibility.Visible;
        }
        async Task<bool> Confirm(string title, UIElement body, string action)
        {
            var dialog = new ContentDialog {
                XamlRoot = tools.XamlRoot, Title = L.Tr(title), Content = body,
                PrimaryButtonText = L.Tr(action), CloseButtonText = L.Tr("取消")
            };
            return await dialog.ShowAsync() == ContentDialogResult.Primary;
        }
        async Task Browse(Uri? newIndex)
        {
            var entries = new List<RepositoryItem>();
            var failures = false;
            IReadOnlyList<Uri> urls = newIndex == null ? manager.RepositoryUrls : [newIndex];
            foreach (var url in urls)
            {
                using var timeout = CancellationTokenSource.CreateLinkedTokenSource(lifetime.Token);
                timeout.CancelAfter(TimeSpan.FromSeconds(20));
                try
                {
                    var candidates = await manager.CheckRepositoryAsync(url, timeout.Token);
                    entries.AddRange(candidates.Where(item => newIndex != null || manager.IsRegistered(item.Key)));
                }
                catch when (!lifetime.IsCancellationRequested) { failures = true; }
            }
            lifetime.Token.ThrowIfCancellationRequested();
            if (entries.Count == 0)
            {
                ShowStatus(failures ? "加载失败" : "站点已是最新版本");
                return;
            }
            var items = new StackPanel { Spacing = 4 };
            var rows = new List<(RepositoryItem Item, CheckBox Check, bool Default)>();
            var filter = new SiteFilters();
            filter.Categories(entries.Select(item => item.Category));
            var all = new CheckBox { Content = L.Tr("全选") };
            var count = new TextBlock { VerticalAlignment = VerticalAlignment.Center };
            var only = ParkKit.TonalButton(L.Tr("仅选当前结果"));
            var empty = new TextBlock { Text = L.Tr("没有找到") };
            var content = new StackPanel { Spacing = 8 };
            if (newIndex != null) content.Children.Add(new TextBlock {
                Text = L.Tr("新站点默认全选，安装后启用。"), TextWrapping = TextWrapping.Wrap
            });
            content.Children.Add(filter.Bar);
            content.Children.Add(new StackPanel { Orientation = Orientation.Horizontal, Spacing = 12, Children = { all, count } });
            content.Children.Add(only);
            content.Children.Add(empty);
            content.Children.Add(new ScrollViewer { MaxHeight = 320, Content = items });
            var dialog = new ContentDialog {
                XamlRoot = tools.XamlRoot, Title = L.Tr(newIndex == null ? "第三方站点更新" : "选择要安装的站点"),
                Content = content, PrimaryButtonText = L.Tr(newIndex == null ? "更新全部" : "安装"),
                CloseButtonText = L.Tr("取消")
            };
            static string TypeLabel(string? type) => type switch
            {
                "video" => L.Tr("视频"),
                "comic" => L.Tr("漫画"),
                "novel" => L.Tr("小说"),
                "voice" => L.Tr("音频"),
                "game" => L.Tr("游戏"),
                "tavern" => L.Tr("酒馆"),
                "article" => L.Tr("文章"),
                _ => type ?? ""
            };
            foreach (var item in entries)
            {
                var box = new StackPanel { Spacing = 2, Padding = new Thickness(0, 4, 0, 4) };
                box.Children.Add(new TextBlock { Text = $"{item.Name} · {item.Key}", TextWrapping = TextWrapping.Wrap });
                var meta = string.Join(" · ", new[]
                {
                    string.IsNullOrWhiteSpace(item.Category) ? null : L.DomainDisplayName(item.Category),
                    string.IsNullOrWhiteSpace(item.Version) ? null : $"v{item.Version}",
                    string.IsNullOrWhiteSpace(item.Type) ? null : TypeLabel(item.Type),
                    item.RepositoryUrl.Host
                }.Where(part => !string.IsNullOrWhiteSpace(part)));
                box.Children.Add(new TextBlock
                {
                    Text = meta,
                    FontSize = 12,
                    Foreground = ParkTheme.Current.OnSurfaceVariant,
                    TextWrapping = TextWrapping.Wrap
                });
                if (!string.IsNullOrWhiteSpace(item.Description))
                {
                    box.Children.Add(new TextBlock
                    {
                        Text = item.Description,
                        FontSize = 12,
                        Foreground = ParkTheme.Current.OnSurfaceVariant,
                        TextWrapping = TextWrapping.Wrap,
                        MaxLines = 2,
                        TextTrimming = TextTrimming.CharacterEllipsis
                    });
                }
                var initial = newIndex == null || !manager.IsRegistered(item.Key);
                if (!initial) box.Children.Add(new TextBlock { Text = L.Tr("已安装") });
                var check = new CheckBox { Content = box, IsChecked = initial, HorizontalAlignment = HorizontalAlignment.Stretch };
                check.Click += (_, _) => Sync();
                rows.Add((item, check, initial));
                items.Children.Add(check);
            }
            void Sync()
            {
                var n = rows.Count(r => r.Check.IsChecked == true);
                var defaults = rows.Where(r => r.Default).ToArray();
                dialog.IsPrimaryButtonEnabled = n > 0;
                count.Text = L.Tr("已选 {count}").Replace("{count}", n.ToString());
                all.IsEnabled = defaults.Length > 0 || n > 0;
                all.IsChecked = defaults.Length == 0 ? n > 0 : defaults.All(r => r.Check.IsChecked == true);
            }
            void ApplyFilter()
            {
                foreach (var (item, check, _) in rows)
                    check.Visibility = filter.Matches(item.Key, item.Name, item.Category, item.Description)
                        ? Visibility.Visible : Visibility.Collapsed;
                empty.Visibility = rows.Any(r => r.Check.Visibility == Visibility.Visible) ? Visibility.Collapsed : Visibility.Visible;
                only.Visibility = filter.Active ? Visibility.Visible : Visibility.Collapsed;
                only.IsEnabled = rows.Any(r => r.Default && r.Check.Visibility == Visibility.Visible);
            }
            filter.Changed += ApplyFilter;
            all.Click += (_, _) => {
                foreach (var (_, check, initial) in rows)
                    if (initial || all.IsChecked != true) check.IsChecked = all.IsChecked;
                Sync();
            };
            only.Click += (_, _) => {
                foreach (var (_, check, initial) in rows)
                    check.IsChecked = initial && check.Visibility == Visibility.Visible;
                Sync();
            };
            ApplyFilter();
            Sync();
            if (await dialog.ShowAsync() != ContentDialogResult.Primary) return;
            var selected = rows.Where(r => r.Check.IsChecked == true).Select(r => r.Item).ToList();
            foreach (var item in selected)
            {
                using var timeout = CancellationTokenSource.CreateLinkedTokenSource(lifetime.Token);
                timeout.CancelAfter(TimeSpan.FromSeconds(30));
                try { await manager.InstallAsync(item, timeout.Token); }
                catch when (!lifetime.IsCancellationRequested) { failures = true; }
            }
            if (failures) ShowStatus("部分站点更新失败");
            if (selected.Count > 0) await CountUpdates();
        }
        AddAction("添加站点", async () =>
        {
            var address = new TextBox { PlaceholderText = "https://…/index.json" };
            if (await Confirm("添加站点", address, "确定"))
                await Browse(new Uri(address.Text.Trim(), UriKind.Absolute));
        });
        AddAction("检查官方插件更新", () => ReviewOfficialUpdates(tools, false, lifetime.Token, ShowStatus));
        AddAction("第三方站点更新", () => Browse(null));
        AddAction("批量操作", async () =>
        {
            var available = manager.AllSources.Where(filters.Matches).ToList();
            if (available.Count == 0) { ShowStatus("没有找到"); return; }
            var list = new ListView { MaxHeight = 320, SelectionMode = ListViewSelectionMode.Multiple };
            foreach (var site in available) list.Items.Add($"{site.Manifest.Name} ({site.Key})");
            var operation = new ComboBox { HorizontalAlignment = HorizontalAlignment.Stretch };
            foreach (var label in new[] { "启用", "停用", "置顶", "置底", "选择分类", "卸载" })
                operation.Items.Add(L.Tr(label));
            operation.SelectedIndex = 0;
            var domains = AppSettings.Instance.DomainOrder.ToArray();
            var picker = new ComboBox {
                ItemsSource = new[] { L.Tr("使用站点默认") }.Concat(domains.Select(x => L.DomainDisplayName(x))).ToArray(),
                SelectedIndex = 0, Visibility = Visibility.Collapsed, HorizontalAlignment = HorizontalAlignment.Stretch
            };
            var all = new CheckBox { Content = L.Tr("全选") };
            var count = new TextBlock { VerticalAlignment = VerticalAlignment.Center };
            var selection = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 12, Children = { all, count } };
            var content = new StackPanel { Spacing = 8, Children = { operation, picker, selection, list } };
            var confirm = new ContentDialog {
                XamlRoot = tools.XamlRoot, Title = L.Tr("批量操作"), Content = content,
                PrimaryButtonText = L.Tr("确定"), CloseButtonText = L.Tr("取消"), IsPrimaryButtonEnabled = false
            };
            string? Override() => picker.SelectedIndex > 0 ? domains[picker.SelectedIndex - 1] : null;
            HashSet<string> Targets() => list.SelectedItems.Select(row => available[list.Items.IndexOf(row)])
                .Where(site => operation.SelectedIndex switch {
                    0 => !site.Enabled, 1 => site.Enabled, 4 => picker.SelectedIndex >= 0 && site.CategoryOverride != Override(),
                    5 => !site.IsBuiltIn, _ => true
                }).Select(site => site.Key).ToHashSet(StringComparer.Ordinal);
            List<string> Reordered(HashSet<string> keys) => manager.ManualOrder
                .OrderBy(s => keys.Contains(s.Key) == (operation.SelectedIndex == 3)).Select(s => s.Key).ToList();
            void UpdateSelection()
            {
                picker.Visibility = operation.SelectedIndex == 4 ? Visibility.Visible : Visibility.Collapsed;
                var n = list.SelectedItems.Count;
                all.IsChecked = n == 0 ? false : n == available.Count ? true : null;
                count.Text = $"{n} / {available.Count}";
                var targets = Targets();
                confirm.IsPrimaryButtonEnabled = targets.Count > 0 && (operation.SelectedIndex is not (2 or 3) ||
                    !Reordered(targets).SequenceEqual(manager.ManualOrder.Select(site => site.Key)));
                confirm.PrimaryButtonText = confirm.IsPrimaryButtonEnabled ? $"{L.Tr("确定")} ({targets.Count})" : L.Tr("确定");
            }
            all.Click += (_, _) => {
                if (list.SelectedItems.Count < available.Count) list.SelectAll();
                else list.SelectedItems.Clear();
                UpdateSelection();
            };
            list.SelectionChanged += (_, _) => UpdateSelection();
            picker.SelectionChanged += (_, _) => UpdateSelection();
            operation.SelectionChanged += (_, _) => UpdateSelection();
            UpdateSelection();
            if (await confirm.ShowAsync() != ContentDialogResult.Primary) return;
            var keys = Targets();
            if (keys.Count == 0) return;
            switch (operation.SelectedIndex)
            {
                case 0:
                case 1:
                    foreach (var key in keys) await manager.SetSourceEnabledAsync(key, operation.SelectedIndex == 0);
                    break;
                case 2:
                case 3:
                    await manager.SaveOrderAsync(Reordered(keys));
                    break;
                case 4 when picker.SelectedIndex >= 0:
                    foreach (var key in keys) await manager.SetCategoryAsync(key, Override());
                    break;
                case 5:
                    var uninstall = available.Where(s => !s.IsBuiltIn && keys.Contains(s.Key)).ToList();
                    if (uninstall.Count == 0) { ShowStatus("第三方站点"); break; }
                    var names = new ListView { MaxHeight=320, ItemsSource=uninstall.Select(s => s.Manifest.Name).ToList() };
                    if (await Confirm("卸载所选第三方站点？", names, "卸载"))
                        foreach (var site in uninstall) await manager.UninstallAsync(site.Key);
                    break;
            }
        });
        tools.Children.Add(updates);
        return tools;
    }
}
