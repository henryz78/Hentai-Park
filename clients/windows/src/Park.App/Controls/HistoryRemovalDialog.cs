using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Park.App.Services;
using Park.Core.Localization;
using Park.Core.Models;
using Park.Library;

namespace Park.App.Controls;

internal static class HistoryRemovalDialog
{
    internal static async Task<bool> ConfirmAsync(XamlRoot root, IReadOnlyList<HistoryEntry> entries)
    {
        if (entries.Count == 0) return false;
        var content = new StackPanel { Spacing = 8 };
        if (entries.Count > 1)
            content.Children.Add(new TextBlock {
                Text = L.Tr("已选 {count}", new Dictionary<string, object?> { ["count"] = entries.Count }),
                FontWeight = Microsoft.UI.Text.FontWeights.SemiBold, TextWrapping = TextWrapping.Wrap
            });
        content.Children.Add(new TextBlock {
            Text = L.Tr("从继续阅读与历史中移除，章节的已读状态会保留。"), TextWrapping = TextWrapping.Wrap
        });
        content.Children.Add(new TextBlock {
            Text = string.Join("\n", entries.Select(entry => Label(entry.Item))), TextWrapping = TextWrapping.Wrap
        });
        var dialog = new ContentDialog
        {
            XamlRoot = root,
            FlowDirection = L.IsRtl ? FlowDirection.RightToLeft : FlowDirection.LeftToRight,
            Title = L.Tr(entries.Count == 1 ? "移除记录" : "删除选中的历史记录？"),
            Content = new ScrollViewer { Content = content },
            PrimaryButtonText = L.Tr("删除"), CloseButtonText = L.Tr("取消"),
            DefaultButton = ContentDialogButton.Close
        };
        return await dialog.ShowAsync() == ContentDialogResult.Primary;
    }

    internal static string Label(WorkItem work)
    {
        var site = AppHost.Instance.Sources.GetSource(work.Source)?.Manifest.Name;
        var source = string.IsNullOrWhiteSpace(site) || site == work.Source ? work.Source : $"{site} ({work.Source})";
        return $"{work.Title} · {source} · {work.Id}";
    }
}
