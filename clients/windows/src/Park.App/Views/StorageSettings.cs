using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Automation.Peers;
using Park.App.Services;
using Park.App.Theme;
using Park.Core.Configuration;
using Park.Core.Localization;
using Park.Library;

namespace Park.App.Views;

internal static class StorageSettings
{
    internal static FrameworkElement Create()
    {
        var host = AppHost.Instance;
        var panel = new StackPanel { Spacing = 8 };
        var actions = new List<UIElement>();
        var controls = new ContentControl { Content = panel, HorizontalContentAlignment = HorizontalAlignment.Stretch };
        var feedback = new TextBlock { TextWrapping = TextWrapping.Wrap, IsTextSelectionEnabled = true };
        AutomationProperties.SetLiveSetting(feedback, AutomationLiveSetting.Polite);

        async Task<ulong> EstimateAsync(bool home)
        {
            var bytes = await host.Database.StorageCacheBytesAsync(AppPaths.CacheDir, home);
            if (!home) bytes += (ulong)await host.Images.CacheBytesAsync();
            return bytes;
        }

        void Add(string title, Func<Task<string?>> operation)
        {
            var label = title is "主页数据缓存" or "媒体缓存" ? L.Tr("清除") + " · " + L.Tr(title) : L.Tr(title);
            var button = ParkKit.TonalButton(label);
            button.Content = new TextBlock { Text = label, TextWrapping = TextWrapping.Wrap, FontFamily = ParkTheme.SansFont };
            AutomationProperties.SetName(button, label);
            button.Click += async (_, _) =>
            {
                if (!controls.IsEnabled) return;
                var focus = button.FocusState;
                bool restoreFocus = false;
                controls.IsEnabled = false;
                feedback.Text = L.Tr("计算中…");
                try
                {
                    var result = await operation();
                    restoreFocus = result == null;
                    feedback.Text = result ?? "";
                }
                catch
                {
                    restoreFocus = true;
                    feedback.Text = L.Tr("未完成：{items}").Replace("{items}", L.Tr(title));
                }
                finally
                {
                    controls.IsEnabled = true;
                    if (button.IsLoaded && restoreFocus)
                        button.Focus(focus == FocusState.Keyboard ? FocusState.Keyboard : FocusState.Programmatic);
                }
            };
            actions.Add(button);
        }
        foreach (var (label, home) in new[] { ("主页数据缓存", true), ("媒体缓存", false) })
        {
            Add(label, async () =>
            {
                var bytes = await EstimateAsync(home);
                if (!panel.IsLoaded) return null;
                var size = bytes < 1024 ? $"{bytes} B" : bytes < 1048576
                    ? $"{bytes / 1024d:N1} KiB" : $"{bytes / 1048576d:N1} MiB";
                var preview = L.Tr("预计可释放 {size}").Replace("{size}", size);
                if (bytes == 0) return L.Tr(label) + " · " + preview;
                feedback.Text = "";
                var confirm = new ContentDialog
                {
                    XamlRoot = panel.XamlRoot, Title = L.Tr("清除") + " · " + L.Tr(label),
                    Content = preview,
                    PrimaryButtonText = L.Tr("清除"), CloseButtonText = L.Tr("取消"),
                    DefaultButton = ContentDialogButton.Close
                };
                if (await confirm.ShowAsync() != ContentDialogResult.Primary || !panel.IsLoaded) return null;
                if (await EstimateAsync(home) != bytes) return L.Tr("缓存大小已变化，请重新确认。");
                if (!panel.IsLoaded) return null;
                await host.Database.ClearStorageCacheAsync(AppPaths.CacheDir, home);
                if (home) DiscoveryFeed.InvalidateAll();
                else await host.Images.ClearCacheAsync();
                return L.Tr("缓存已清除");
            });
        }
        Add("删除已读章节的下载", async () =>
        {
            var accepted = await host.Downloads.ReadDownloadsAsync(host.Library);
            if (accepted.Count == 0) return L.Tr("没有可删除的已读章节");
            if (!panel.IsLoaded) return null;
            feedback.Text = "";
            var dialog = new ContentDialog { XamlRoot = panel.XamlRoot, Title = L.Tr("删除已读章节的下载"),
                Content = L.Tr("只删除标记为已读的漫画章节，本地导入不受影响"),
                PrimaryButtonText = L.Tr("删除 {value0} 个章节").Replace("{value0}", DownloadCoordinator.ChapterCount(accepted).ToString()),
                CloseButtonText = L.Tr("取消"), DefaultButton = ContentDialogButton.Close };
            if (await dialog.ShowAsync() != ContentDialogResult.Primary || !panel.IsLoaded) return null;
            var count = await host.Downloads.DeleteReadChaptersAsync(host.Library, confirmed: accepted);
            var result = L.Tr("已删除 {value0} 个章节").Replace("{value0}", count.ToString());
            return count == DownloadCoordinator.ChapterCount(accepted)
                ? result : result + " · " + L.Tr("选择已变化，请重新确认。");
        });
        Add("清除某个站点的 Cookie", async () =>
        {
            feedback.Text = "";
            var sites = new ComboBox { Header = L.Tr("站点"), HorizontalAlignment = HorizontalAlignment.Stretch };
            foreach (var site in host.Sources.AllSources)
                sites.Items.Add(new ComboBoxItem { Tag = site.Key, Content = site.Manifest.Name });
            if (sites.Items.Count == 0) return L.Tr("没有可用站点，请先启用或添加。");
            var dialog = new ContentDialog { XamlRoot = panel.XamlRoot, Title = L.Tr("清除哪个站点的 Cookie？"),
                Content = sites, PrimaryButtonText = L.Tr("清除"), CloseButtonText = L.Tr("取消"), IsPrimaryButtonEnabled = false, DefaultButton = ContentDialogButton.Close };
            sites.SelectionChanged += (_, _) => dialog.IsPrimaryButtonEnabled = sites.SelectedItem != null;
            if (await dialog.ShowAsync() != ContentDialogResult.Primary || !panel.IsLoaded || sites.SelectedItem is not ComboBoxItem selected) return null;
            await host.Cookies.ClearAsync((string)selected.Tag);
            DiscoveryFeed.InvalidateSource((string)selected.Tag);
            return L.Tr("已清除 {value0} 的 Cookie").Replace("{value0}", selected.Content.ToString());
        });
        var card = LibraryAndSettingsViews.SettingsCard(L.Tr("存储空间"), actions);
        panel.Children.Add(card);
        panel.Children.Add(feedback);
        controls.Tag = card.Tag;
        return controls;
    }
}
