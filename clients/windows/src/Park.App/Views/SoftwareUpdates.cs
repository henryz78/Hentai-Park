using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Park.App.Services;
using Park.App.Shell;
using Park.App.Theme;
using Park.Core;
using Park.Core.Configuration;
using Park.Core.Localization;
using Park.Native.Bindings;
using System.Runtime.InteropServices;
using System.Text.Json.Nodes;

namespace Park.App.Views;

public static partial class LibraryAndSettingsViews
{
    private static bool startupChecked;
    private static bool checkingApp, checkingPlugins;

    internal static async void CheckAtStartup(MainWindow window, FrameworkElement root)
    {
        if (startupChecked || window.IsGated || AppSettings.Instance.Incognito) return;
        if (!root.IsLoaded) return;
        startupChecked = true;
        if (AppSettings.Instance.AutoAppUpdates) await CheckSoftware(window, root, true);
        if (AppSettings.Instance.AutoSourceUpdates && !window.IsGated && !AppSettings.Instance.Incognito)
            await ReviewOfficialUpdates(root, true, CancellationToken.None, key => window.ShowToast(L.Tr(key)));
    }

    private static FrameworkElement UpdateControls(MainWindow window)
    {
        var settings = AppSettings.Instance;
        var controls = new StackPanel { Spacing = 6 };
        void Option(string key, bool value, Action<bool> save)
        {
            var toggle = new ToggleSwitch { IsOn = value, OnContent = "", OffContent = "" };
            toggle.Toggled += (_, _) => save(toggle.IsOn);
            controls.Children.Add(MakeSettingRow(L.Tr(key), toggle));
        }
        Option("启动时检查软件更新", settings.AutoAppUpdates, v => settings.AutoAppUpdates = v);
        Option("启动时检查插件更新", settings.AutoSourceUpdates, v => settings.AutoSourceUpdates = v);
        var check = ParkKit.TonalButton(L.Tr("检查软件更新"));
        check.Click += async (_, _) =>
        {
            check.IsEnabled = false;
            try { await CheckSoftware(window, check, false); }
            finally { check.IsEnabled = true; }
        };
        controls.Children.Add(check);
        return controls;
    }

    private static async Task ReviewOfficialUpdates(FrameworkElement owner, bool automatic, CancellationToken token, Action<string> notify)
    {
        if (checkingPlugins) return;
        checkingPlugins = true;
        try
        {
            var manager = AppHost.Instance.Sources;
            var (items, incomplete) = await manager.OfficialUpdatesAsync(token);
            if (!owner.IsLoaded || MainWindow.OwnerOf(owner) is not { } window ||
                automatic && (!AppSettings.Instance.AutoSourceUpdates || AppSettings.Instance.Incognito)) return;
            var skipped = AppSettings.Instance.IgnoredSourceUpdates;
            if (automatic) items.RemoveAll(item => skipped[item.Key]?.ToString() == item.Version);
            if (items.Count == 0)
            {
                if (!automatic) notify(incomplete ? "无法检查官方插件更新，请检查网络后重试" : "官方站点已是最新版本");
                return;
            }
            var list = new StackPanel { Spacing = 6 };
            list.Children.Add(new TextBlock { Text = L.Tr("确认后下载并安装以下官方插件，保留登录状态与设置。"), TextWrapping = TextWrapping.Wrap });
            var rows = items.Select(item => (item, box: new CheckBox {
                Content = $"{item.Name}   {manager.GetSource(item.Key)?.Manifest.Version} → {item.Version}", IsChecked = true
            })).ToArray();
            foreach (var row in rows) list.Children.Add(row.box);
            var review = new ContentDialog {
                XamlRoot = owner.XamlRoot, Title = L.Tr("发现 {count} 个插件更新").Replace("{count}", items.Count.ToString()),
                Content = new ScrollViewer { MaxHeight = 380, Content = list },
                PrimaryButtonText = L.Tr("确认升级"), SecondaryButtonText = L.Tr("不再提醒"),
                CloseButtonText = L.Tr("稍后")
            };
            var action = await window.ShowPromptAsync(review, () => owner.IsLoaded &&
                (automatic ? AppSettings.Instance.AutoSourceUpdates && !AppSettings.Instance.Incognito
                           : window.OwnsActivePage(owner)), token);
            if (action == ContentDialogResult.Secondary)
            {
                foreach (var (item, box) in rows) if (box.IsChecked == true) skipped[item.Key] = item.Version;
                AppSettings.Instance.IgnoredSourceUpdates = skipped;
                return;
            }
            if (action != ContentDialogResult.Primary || !rows.Any(row => row.box.IsChecked == true)) return;
            foreach (var (item, box) in rows)
            {
                if (box.IsChecked != true) continue;
                token.ThrowIfCancellationRequested();
                try { await manager.InstallAsync(item, token); }
                catch when (!token.IsCancellationRequested) { incomplete = true; }
            }
            notify(incomplete ? "部分站点更新失败" : "已更新");
        }
        catch (OperationCanceledException) { }
        catch { if (!automatic) notify("无法检查官方插件更新，请检查网络后重试"); }
        finally { checkingPlugins = false; }
    }

    private sealed class DownloadProgress(ProgressBar bar) : UpdateProgress
    {
        private readonly Microsoft.UI.Dispatching.DispatcherQueue queue = bar.DispatcherQueue;
        public void Received(ulong bytes, ulong total) =>
            queue.TryEnqueue(() => bar.Value = 100d * bytes / total);
    }

    private static async Task CheckSoftware(MainWindow window, FrameworkElement owner, bool automatic)
    {
        if (checkingApp) return;
        checkingApp = true;
        var settings = AppSettings.Instance;
        var error = "无法检查软件更新，请检查网络后重试";
        try
        {
            using var request = new Request();
            var service = AppHost.Instance.TextService ?? throw new InvalidOperationException();
            using var release = await Task.Run(() => service.CheckAppRelease(PublicContract.AppVersion, !automatic, request));
            if (!owner.IsLoaded || automatic && (!settings.AutoAppUpdates || settings.Incognito)) return;
            if (release == null)
            {
                if (!automatic) window.ShowToast(L.Tr("软件已是最新版本"));
                return;
            }
            using var alternate = release.Latest();
            var chosen = release;
            var platform = "windows-" + RuntimeInformation.ProcessArchitecture.ToString().ToLowerInvariant()
                + (AppPaths.IsPortable ? "-portable" : "-setup");
            while (true)
            {
                var info = JsonNode.Parse(chosen.Description(L.CurrentLocale.StartsWith("zh"), []))!;
                var version = info["version"]!.ToString();
                if (automatic && settings.IgnoredAppUpdate == version) return;
                var name = chosen.PackageName(platform);
                var body = new StackPanel { Spacing = 8 };
                void Text(string text) => body.Children.Add(new TextBlock { Text = text, TextWrapping = TextWrapping.Wrap });
                Text($"{PublicContract.AppVersion} → {version}");
                if (info["downgrade"]!.GetValue<bool>())
                    Text(L.Tr("官方最新版本的版本号低于当前已安装版本。继续将回退版本号，请确认后再安装。"));
                Text(name ?? L.Tr("没有适合此设备的安装包，请前往官方发布页下载"));
                if (name?.EndsWith("-unsigned.exe") == true || name?.EndsWith("-unsigned.zip") == true)
                    Text(L.Tr("此安装包未签名，请确认信任发布来源后继续。"));
                if (name != null && !AppPaths.IsPortable) Text(L.Tr("确认后下载并校验安装包，打开系统安装程序并退出应用；请按安装程序提示完成升级。"));
                if (AppPaths.IsPortable && name != null) Text(L.Tr("退出后更新便携版并重新启动，保留数据目录。"));
                body.Children.Add(new HyperlinkButton { Content = L.Tr("官方发布页"), NavigateUri = new Uri(info["url"]!.ToString()) });
                Text(info["notes"]!.ToString());
                var dialog = new ContentDialog {
                    XamlRoot = owner.XamlRoot, Title = L.Tr("发现软件新版本"),
                    Content = new ScrollViewer { MaxHeight = 370, Content = body },
                    PrimaryButtonText = name == null ? "" : L.Tr("下载并安装"),
                    SecondaryButtonText = alternate != null ? L.Tr("切换版本") : L.Tr("不再提醒"),
                    CloseButtonText = L.Tr("稍后")
                };
                var result = await window.ShowPromptAsync(dialog, () => owner.IsLoaded &&
                    (automatic ? settings.AutoAppUpdates && !settings.Incognito && settings.IgnoredAppUpdate != version
                               : window.OwnsActivePage(owner)));
                if (result == ContentDialogResult.Secondary)
                {
                    if (alternate == null) { settings.IgnoredAppUpdate = version; return; }
                    chosen = chosen == release ? alternate : release;
                    continue;
                }
                if (result != ContentDialogResult.Primary || name == null) return;
                break;
            }
            automatic = false;
            if (!window.CanUpgrade) { window.ShowToast(L.Tr("请先关闭其他窗口")); return; }
            error = "无法下载或安装更新，请重试或前往官方发布页";
            var bar = new ProgressBar { Maximum = 100 };
            var progress = new DownloadProgress(bar);
            var downloading = new ContentDialog { XamlRoot = owner.XamlRoot, Title = L.Tr("正在下载并校验安装包…"),
                Content = bar, CloseButtonText = L.Tr("取消") };
            var completed = false;
            var cancelled = false;
            downloading.Closing += (_, _) => { if (!completed) { cancelled = true; request.Cancel(); } };
            var showing = downloading.ShowAsync();
            string path;
            try { path = await Task.Run(() => chosen.PreparePackage(platform, progress, request)); }
            catch when (cancelled) { return; }
            finally { completed = true; downloading.Hide(); await showing; }
            if (cancelled || window.IsGated) return;
            if (!window.CanUpgrade) { window.ShowToast(L.Tr("请先关闭其他窗口")); return; }
            var launch = await Task.Run(() => PackageInstaller.Prepare(path));
            await window.ExitForUpdateAsync(launch);
        }
        catch { if (!automatic) window.ShowToast(L.Tr(error)); }
        finally { checkingApp = false; }
    }
}
