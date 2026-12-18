using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Park.App.Services;
using Park.App.Theme;
using Park.Core.Localization;
using Park.Core.Models;
using Park.Engine.Runtime;
using Park.Engine.Sources;

namespace Park.App.Views;

internal static class VoiceDirectoryView
{
    // 每次只读取当前目录的一页。上一级保留加载进度，切换作品时取消未完成的读取。
    internal static FrameworkElement Create(WorkDetail detail, string rootId, string script,
        ReviewSitePage review, Action<WorkDetail, ChapterInfo> play)
    {
        var panel = new StackPanel { Spacing = 10 };
        var parents = new Stack<(VoiceFolder Folder, string Name)>();
        var folder = VoiceFolder.Open(rootId);
        var name = L.Tr("目录");
        CancellationTokenSource? pending = null;
        panel.Unloaded += (_, _) => { pending?.Cancel(); pending = null; };
        panel.Loaded += (_, _) =>
        {
            if (folder.NextPage == 1) _ = LoadAsync();
            else Render();
        };

        async Task LoadAsync()
        {
            if (pending != null || folder.NextPage == null) return;
            using var request = new CancellationTokenSource();
            pending = request;
            Render();
            var failed = false;
            try
            {
                var next = await AppHost.Instance.Sources.ReadVoiceFolderAsync(detail, folder, script, request.Token, review);
                request.Token.ThrowIfCancellationRequested();
                folder = next;
            }
            catch (OperationCanceledException) when (request.IsCancellationRequested) { }
            catch (Exception) { failed = true; }
            finally
            {
                if (pending == request)
                {
                    pending = null;
                    Render(failed);
                }
            }
        }

        void Render(bool failed = false)
        {
            panel.Children.Clear();
            if (parents.Count != 0)
            {
                var back = ParkKit.TonalButton(L.Tr("返回"), "\uE72B", onClick: () =>
                {
                    (folder, name) = parents.Pop();
                    Render();
                });
                back.IsEnabled = pending == null;
                panel.Children.Add(back);
            }
            panel.Children.Add(new TextBlock { Text = name, TextWrapping = TextWrapping.Wrap });
            var tracks = folder.Entries.Where(x => x.Type is "audio" or "video")
                .Select(x => new ChapterInfo(x.Id, x.Name)).ToList();
            var album = detail with { Chapters = tracks };
            var rows = new List<UIElement>();
            foreach (var node in folder.Entries)
            {
                var directory = node.Type == "directory";
                if (!directory && node.Type is not ("audio" or "video")) continue;
                var row = new Grid { ColumnSpacing = 12 };
                row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
                row.Children.Add(new TextBlock { Text = node.Name, TextWrapping = TextWrapping.Wrap,
                    VerticalAlignment = VerticalAlignment.Center });
                var label = directory ? L.Tr("目录") : L.Tr("播放");
                var open = ParkKit.TonalButton(label, directory ? "\uE8B7" : "\uE768", onClick: () =>
                {
                    if (!directory) { play(album, new ChapterInfo(node.Id, node.Name)); return; }
                    parents.Push((folder, name));
                    folder = VoiceFolder.Open(node.Id);
                    name = node.Name;
                    _ = LoadAsync();
                });
                open.IsEnabled = pending == null && (!directory || (node.Id != folder.Id && parents.Count < 64 &&
                    !parents.Any(p => p.Folder.Id == node.Id)));
                Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(open, label + " " + node.Name);
                Grid.SetColumn(open, 1);
                row.Children.Add(open);
                rows.Add(row);
            }
            if (rows.Count > 0) panel.Children.Add(ParkKit.RowGroupCard($"{rows.Count}", rows));
            if (pending != null) panel.Children.Add(new ProgressRing { IsActive = true, Width = 32, Height = 32 });
            else
            {
                if (failed) panel.Children.Add(new TextBlock { Text = L.Tr("章节目录暂不可用") });
                if (folder.NextPage != null)
                    panel.Children.Add(ParkKit.TonalButton(failed ? L.Tr("重试") : L.Tr("加载更多"), onClick: () => _ = LoadAsync()));
                else if (rows.Count == 0) panel.Children.Add(new TextBlock { Text = L.Tr("目录为空") });
            }
        }
        return panel;
    }
}
