using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Park.Core.Configuration;
using Park.Core.Localization;
using Park.Native.Bindings;
using System.Text.Json.Nodes;

namespace Park.App.Views;

internal static class PresetRules
{
    public static FrameworkElement Create()
    {
        var groups = new StackPanel { Spacing = 8 };
        var settings = AppSettings.Instance;
        var presets = settings.BlockPresets;
        foreach (var def in JsonNode.Parse(ParkFfiMethods.BlockVocabulary())!["presets"]!.AsArray())
        {
            var id = def!["id"]!.ToString();
            var config = presets[id] as JsonObject ?? new();
            var header = L.Tr(def["name"]!.ToString());
            var open = new Button { Content = header };
            groups.Children.Add(open);
            open.Click += async (_, _) =>
            {
                var pane = new StackPanel { Spacing = 8 };
                CheckBox Flag(string name, string key)
                {
                    var box = new CheckBox { Content = L.Tr(name), IsChecked = config[key]?.GetValue<bool>() == true };
                    pane.Children.Add(box);
                    return box;
                }
                var on = Flag("已启用", "on");
                var title = Flag("同时匹配标题", "title");
                var strong = Flag("强力模式", "strong");
                var fields = new List<(TextBox Rule, TextBox Aliases, string Section)>();
                foreach (var section in new[] { "entries", "strongEntries" })
                {
                    var block = new StackPanel { Spacing = 6 };
                    pane.Children.Add(new TextBlock { Text = L.Tr(section == "entries" ? "普通规则" : "扩大范围规则") });
                    pane.Children.Add(block);
                    void Add(string name)
                    {
                        var rule = new TextBox { Text = name, PlaceholderText = L.Tr("屏蔽标签") };
                        var aliases = new TextBox
                        {
                            AcceptsReturn = true,
                            MaxHeight = 100,
                            PlaceholderText = L.Tr("多语言别名（每行一个）"),
                            Text = string.Join("\n", config["aliases"]?[name]?.AsArray().Select(n => n!.ToString()) ?? [])
                        };
                        var remove = new Button { Content = L.Tr("删除") };
                        var row = new Grid { ColumnSpacing = 6, ColumnDefinitions = { new(), new(), new() { Width = GridLength.Auto } }, Children = { rule, aliases, remove } };
                        Grid.SetColumn(aliases, 1); Grid.SetColumn(remove, 2);
                        fields.Add((rule, aliases, section));
                        remove.Click += (_, _) => { fields.RemoveAll(f => f.Rule == rule); block.Children.Remove(row); };
                        block.Children.Add(row);
                    }
                    foreach (var r in (config[section] ?? def[section])!.AsArray()) Add(r!.ToString());
                    var add = new Button { Content = L.Tr("添加") };
                    add.Click += (_, _) => Add("");
                    pane.Children.Add(add);
                }
                var status = new TextBlock { TextWrapping = TextWrapping.Wrap };
                var dialog = new ContentDialog
                {
                    Title = header,
                    XamlRoot = open.XamlRoot,
                    Content = new StackPanel
                    {
                        Spacing = 6,
                        Children ={
                    status,new ScrollViewer{Content=pane,MaxHeight=Math.Max(180,open.XamlRoot.Size.Height*.56)}}
                    },
                    PrimaryButtonText = L.Tr("保存"),
                    CloseButtonText = L.Tr("取消")
                };
                dialog.PrimaryButtonClick += (_, args) =>
                {
                    var aliases = new JsonObject();
                    var next = new JsonObject
                    {
                        ["on"] = on.IsChecked == true,
                        ["title"] = title.IsChecked == true,
                        ["strong"] = strong.IsChecked == true,
                        ["entries"] = new JsonArray(),
                        ["strongEntries"] = new JsonArray(),
                        ["aliases"] = aliases
                    };
                    foreach (var f in fields)
                    {
                        var rule = f.Rule.Text.Trim();
                        var words = f.Aliases.Text.Split(['\r', '\n'], StringSplitOptions.TrimEntries | StringSplitOptions.RemoveEmptyEntries).Distinct().ToArray();
                        if (rule.Length == 0 && words.Length == 0) continue;
                        if (rule.Length == 0 || ParkFfiMethods.BlockRuleError(rule) != null || aliases.ContainsKey(rule) ||
                           words.Any(a => a.Length > 256 || a.IndexOfAny(['*', '?', ':']) >= 0))
                        {
                            status.Text = L.Tr("屏蔽规则无效"); args.Cancel = true; return;
                        }
                        next[f.Section]!.AsArray().Add(rule);
                        aliases[rule] = new JsonArray(words.Select(v => JsonValue.Create(v)).ToArray());
                    }
                    config = next;
                };
                if (await dialog.ShowAsync() == ContentDialogResult.Primary)
                {
                    presets[id] = config;
                    settings.BlockPresets = presets;
                    await settings.FlushAsync();
                }
            };
        }
        return new Expander { Header = L.Tr("预设屏蔽"), Content = groups };
    }
}
