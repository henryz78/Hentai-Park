using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Park.App.Theme;
using Park.Core.Localization;
using Park.Core.Models;

namespace Park.App.Views;

internal sealed class CommonFilterEditor
{
    internal event Action? Changed;
    internal bool Valid { get; private set; }
    internal JsonObject Value { get; private set; } = new();
    private readonly List<(CommonDimension Rule, TextBox? Min, TextBox? Max, ComboBox? Order)> _fields = [];
    private readonly TextBlock _error = new() { Foreground = ParkTheme.Current.Error, TextWrapping = TextWrapping.Wrap };

    internal CommonFilterEditor(StackPanel panel, IReadOnlyList<CommonDimension> rules, JsonObject? saved)
    {
        bool heading = false;
        foreach (var rule in rules)
        {
            if (rule.Shared && !heading)
            {
                heading = true;
                panel.Children.Add(ParkKit.SerifHeader(L.Tr("通用筛选"), 18));
            }
            var values = saved?[rule.Key] as JsonObject;
            panel.Children.Add(new TextBlock { Text = L.Tr(rule.Title), FontWeight = Microsoft.UI.Text.FontWeights.SemiBold });
            var row = new Park.App.Controls.FlowWrapPanel { HorizontalSpacing = 8, VerticalSpacing = 6 };
            panel.Children.Add(row);
            TextBox? Field(bool enabled, string key, string label)
            {
                if (!enabled) return null;
                var box = new TextBox { Header = L.Tr(label), MinWidth = 124, Text = values?[key]?.ToString() ?? "" };
                box.TextChanged += (_, _) => Validate();
                row.Children.Add(box);
                return box;
            }
            var min = Field(rule.Min, "min", "最小值");
            var max = Field(rule.Max, "max", "最大值");
            ComboBox? order = null;
            if (rule.Asc || rule.Desc)
            {
                order = new ComboBox { Header = L.Tr("排序"), MinWidth = 124 };
                order.Items.Add(new ComboBoxItem { Content = L.Tr("默认") });
                if (rule.Asc) order.Items.Add(new ComboBoxItem { Content = L.Tr("升序"), Tag = "asc" });
                if (rule.Desc) order.Items.Add(new ComboBoxItem { Content = L.Tr("降序"), Tag = "desc" });
                order.SelectedItem = order.Items.OfType<ComboBoxItem>().FirstOrDefault(i => Equals(i.Tag, values?["order"]?.ToString())) ?? order.Items[0];
                order.SelectionChanged += (_, _) =>
                {
                    if (order.SelectedIndex > 0)
                        foreach (var other in _fields)
                            if (other.Order != null && other.Order != order) other.Order.SelectedIndex = 0;
                    Validate();
                };
                row.Children.Add(order);
            }
            _fields.Add((rule, min, max, order));
        }
        if (rules.Count > 0) panel.Children.Add(_error);
        Validate();
    }

    private void Validate()
    {
        var selected = new JsonObject();
        string? error = null;
        foreach (var (rule, lower, upper, order) in _fields)
        {
            var values = new JsonObject();
            var min = rule.Bound(lower?.Text);
            var max = rule.Bound(upper?.Text);
            if ((!string.IsNullOrWhiteSpace(lower?.Text) && min == null) ||
                (!string.IsNullOrWhiteSpace(upper?.Text) && max == null))
                error = L.Tr("筛选参数无效");
            else if (min > max) error = L.Tr("最小值不能大于最大值");
            if (min != null) values["min"] = min.Value;
            if (max != null) values["max"] = max.Value;
            if ((order?.SelectedItem as ComboBoxItem)?.Tag is string direction) values["order"] = direction;
            if (values.Count > 0) selected[rule.Key] = values;
        }
        Value = selected;
        Valid = error == null;
        _error.Text = error ?? "";
        _error.Visibility = Valid ? Visibility.Collapsed : Visibility.Visible;
        Changed?.Invoke();
    }
}
