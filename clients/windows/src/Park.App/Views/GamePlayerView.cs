using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.Web.WebView2.Core;
using Park.App.Controls;
using Park.App.Interop;
using Park.App.Services;
using Park.App.Shell;
using Park.App.Theme;
using Park.Core.Localization;
using Park.Core.Models;
using System.Text.Json;
using Windows.Storage.Pickers;
using WinRT.Interop;

namespace Park.App.Views;

internal static class GamePlayerView
{
    private sealed record Snapshot(string source, string game, string origin, Dictionary<string, string> localStorage);

    internal static FrameworkElement Create(WorkItem work, string digest, MainWindow window)
    {
        var root = new Grid { RowSpacing = 8 };
        root.RowDefinitions.Add(new RowDefinition());
        root.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        var frame = new Border { Child = ParkKit.PageLoading() };
        var bar = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
        var scroller = new HorizontalShelfScroller(true) { ShelfContent = bar };
        Grid.SetRow(scroller, 1);
        root.Children.Add(frame);
        root.Children.Add(scroller);
        var lifetime = new CancellationTokenSource();
        var token = lifetime.Token;
        root.Unloaded += (_, _) => lifetime.Cancel();
        root.Loaded += async (_, _) =>
        {
            Action? clearControls = null;
            try
            {
                using var game = await AppHost.Instance.Sources.NativeOperationAsync(work.Source,
                    (host, request) => host.OnlineGame(work.Source, work.Id, request), token);
                token.ThrowIfCancellationRequested();
                bool active = true;
                var storageId = game.StorageId();
                await WebVideoView.ShowIsolatedAsync(window, frame, work.Source, digest, token, game.Url(),
                    (url, _) => game.AllowsDocument(url), game.AllowsResource, game, web =>
                {
                    clearControls?.Invoke();
                    bar.Children.Clear();
                    var status = new TextBlock { VerticalAlignment = VerticalAlignment.Center };
                    // WebView2 owns a child HWND. Keep the pad in the same-height command row
                    // so native content cannot cover it and toggling never resizes the game.
                    var keys = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 4, Visibility = Visibility.Collapsed };
                    var pressed = new HashSet<string>();
                    var releases = new List<Action>();
                    void ReleaseKeys() { foreach (var release in releases) release(); }
                    void Activation(object sender, WindowActivatedEventArgs e)
                    {
                        if (e.WindowActivationState == WindowActivationState.Deactivated) ReleaseKeys();
                    }
                    window.Activated += Activation;
                    clearControls = () =>
                    {
                        window.Activated -= Activation;
                    };
                    var document = web.Source;
                    bool Current() => active && !token.IsCancellationRequested && !window.IsGated && bar.IsLoaded &&
                        web.Source == document && game.AllowsDocument(web.Source);
                    foreach (var (name, key) in new[] { ("←", "ArrowLeft"), ("↑", "ArrowUp"), ("↓", "ArrowDown"), ("→", "ArrowRight"), ("Z", "z"), ("X", "x"), ("Enter", "Enter"), ("Esc", "Escape"), ("Ctrl", "Control") })
                    {
                        var button = ParkKit.TonalButton(name);
                        async void Send(bool down)
                        {
                            try
                            {
                                if (down ? !Current() || !pressed.Add(key) : !pressed.Remove(key)) return;
                                if (!active || token.IsCancellationRequested || web.Source != document || !game.AllowsDocument(web.Source)) return;
                                var ctrl = pressed.Contains("Control") ? "true" : "false";
                                var code = key == "Control" ? "ControlLeft" : key.Length == 1 ? "Key" + key.ToUpperInvariant() : key;
                                await web.ExecuteScriptAsync($"(document.activeElement||document.body).dispatchEvent(new KeyboardEvent('{(down ? "keydown" : "keyup")}',{{key:'{key}',code:'{code}',ctrlKey:{ctrl},bubbles:true,cancelable:true}}))");
                            }
                            catch { status.Text = L.Tr("操作失败，请重试"); }
                        }
                        button.RegisterPropertyChangedCallback(Microsoft.UI.Xaml.Controls.Primitives.ButtonBase.IsPressedProperty, (_, _) => Send(button.IsPressed));
                        releases.Add(() => Send(false));
                        keys.Children.Add(button);
                    }
                    var toggle = ParkKit.TonalButton(L.Tr("显示虚拟按键"));
                    toggle.Click += (_, _) =>
                    {
                        var show = keys.Visibility != Visibility.Visible;
                        if (!show) ReleaseKeys();
                        keys.Visibility = show ? Visibility.Visible : Visibility.Collapsed;
                        ParkKit.SetTonalButtonLabel(toggle, L.Tr(show ? "隐藏虚拟按键" : "显示虚拟按键"));
                    };
                    bar.Children.Add(toggle);
                    bar.Children.Add(keys);
                    bar.Children.Add(ParkKit.TonalButton(L.Tr("全屏"), onClick: () => NativeWindowHelper.ToggleFullScreen(window)));
                    async Task Save(bool import)
                    {
                        if (!Current()) return;
                        ReleaseKeys();
                        keys.IsHitTestVisible = false;
                        bar.IsHitTestVisible = false;
                        try
                        {
                            string origin = new Uri(web.Source).GetLeftPart(UriPartial.Authority);
                            var expected = JsonSerializer.Serialize(origin);
                            if (!import)
                            {
                                var raw = await web.ExecuteScriptAsync($"location.origin==={expected}?Object.fromEntries(Object.entries(localStorage)):null");
                                var data = JsonSerializer.Deserialize<Dictionary<string, string>>(raw) ?? throw new InvalidDataException();
                                var save = new Snapshot(work.Source, storageId, origin, data);
                                var payload = JsonSerializer.SerializeToUtf8Bytes(save);
                                if (payload.Length > 12 * 1024 * 1024 || !Current()) throw new InvalidDataException();
                                var picker = new FileSavePicker { SuggestedFileName = "save" };
                                picker.FileTypeChoices.Add(L.Tr("游戏存档"), [".json"]);
                                InitializeWithWindow.Initialize(picker, NativeWindowHelper.GetHwnd(window));
                                var file = await picker.PickSaveFileAsync();
                                if (file == null || !Current()) return;
                                await File.WriteAllBytesAsync(file.Path, payload, token);
                                status.Text = L.Tr("已导出游戏存档");
                            }
                            else
                            {
                                var picker = new FileOpenPicker();
                                picker.FileTypeFilter.Add(".json");
                                InitializeWithWindow.Initialize(picker, NativeWindowHelper.GetHwnd(window));
                                var file = await picker.PickSingleFileAsync();
                                if (file == null || !Current()) return;
                                if (new FileInfo(file.Path).Length > 12 * 1024 * 1024) throw new InvalidDataException();
                                var save = JsonSerializer.Deserialize<Snapshot>(await File.ReadAllTextAsync(file.Path, token));
                                if (!Current() || save == null || save.source != work.Source || save.game != storageId ||
                                    save.origin != origin || save.localStorage == null || save.localStorage.Values.Any(v => v == null)) throw new InvalidDataException();
                                var previous = await web.ExecuteScriptAsync("JSON.stringify(Object.entries(localStorage))");
                                if (!Current() || previous == "null") return;
                                var confirm = new ContentDialog
                                {
                                    XamlRoot = root.XamlRoot,
                                    Title = L.Tr("导入游戏存档"),
                                    Content = file.Name,
                                    PrimaryButtonText = L.Tr("导入"),
                                    CloseButtonText = L.Tr("取消")
                                };
                                frame.Visibility = Visibility.Collapsed;
                                var decision = await confirm.ShowAsync();
                                frame.Visibility = Visibility.Visible;
                                if (decision != ContentDialogResult.Primary || !Current()) return;
                                var input = JsonSerializer.Serialize(JsonSerializer.Serialize(save.localStorage));
                                var ok = await web.ExecuteScriptAsync("(()=>{if(location.origin!==" + expected + ")return false;const old=Object.entries(localStorage);if(JSON.stringify(old)!==" + previous + ")return false;function put(a){localStorage.clear();for(const [k,v] of a)localStorage.setItem(k,v)}try{put(Object.entries(JSON.parse(" + input + ")));return true}catch{put(old);return false}})()");
                                if (!Current() || ok != "true") throw new InvalidDataException();
                                web.Reload();
                            }
                        }
                        catch { status.Text = L.Tr("游戏存档操作失败"); }
                        finally { keys.IsHitTestVisible = true; bar.IsHitTestVisible = true; frame.Visibility = Visibility.Visible; }
                    }
                    bar.Children.Add(ParkKit.TonalButton(L.Tr("导出游戏存档（仅 localStorage）"), onClick: async () => await Save(false)));
                    bar.Children.Add(ParkKit.TonalButton(L.Tr("导入游戏存档（仅 localStorage）"), onClick: async () => await Save(true)));
                    bar.Children.Add(status);
                });
                active = false;
                bar.Children.Clear();
            }
            catch { if (!token.IsCancellationRequested) frame.Child = new TextBlock { Text = L.Tr("游戏加载失败") }; }
            finally { clearControls?.Invoke(); }
        };
        return root;
    }
}
