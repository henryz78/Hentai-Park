using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls.Primitives;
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
        // The web player is a child HWND. Keep controls outside its bounds and
        // reserve the same twelve slots in both modes so games do not resize.
        var bar = new FlowWrapPanel { HorizontalSpacing = 4, VerticalSpacing = 4 };
        var dock = new StackPanel { Spacing = 4 };
        dock.Children.Add(bar);
        var scroller = new ScrollViewer
        {
            Content = dock, MaxHeight = 188,
            HorizontalScrollMode = ScrollMode.Disabled,
            HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled,
            VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
        };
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
                    var status = new TextBlock { VerticalAlignment = VerticalAlignment.Center, TextWrapping = TextWrapping.Wrap };
                    AutomationProperties.SetLiveSetting(status, Microsoft.UI.Xaml.Automation.Peers.AutomationLiveSetting.Polite);
                    status.Visibility = Visibility.Collapsed;
                    status.RegisterPropertyChangedCallback(TextBlock.TextProperty, (_, _) =>
                        status.Visibility = string.IsNullOrEmpty(status.Text) ? Visibility.Collapsed : Visibility.Visible);
                    dock.Children.Add(status);
                    var keys = new List<Button>();
                    var arrows = new FlowWrapPanel
                    {
                        HorizontalSpacing = 4, VerticalSpacing = 4,
                        FlowDirection = FlowDirection.LeftToRight, Visibility = Visibility.Collapsed,
                    };
                    var title = new TextBlock
                    {
                        Text = work.Title, TextTrimming = TextTrimming.CharacterEllipsis,
                        VerticalAlignment = VerticalAlignment.Center, MaxLines = 1, Margin = new Thickness(8, 0, 0, 0),
                    };
                    ToolTipService.SetToolTip(title, work.Title);
                    void ArrangeDock()
                    {
                        if (bar.ActualWidth <= 0) return;
                        var columns = Math.Max(1, (int)((bar.ActualWidth + 4) / 48));
                        // The four directions wrap as one group.
                        var rows = columns == 4 ? 4 : Math.Ceiling(12d / columns);
                        bar.MinHeight = rows * 48 - 4;
                        title.MaxWidth = Math.Max(0, bar.ActualWidth - 154);
                    }
                    void ResizeDock(object sender, SizeChangedEventArgs args) => ArrangeDock();
                    bar.SizeChanged += ResizeDock;
                    ArrangeDock();
                    var saving = false;
                    var pressed = new HashSet<string>();
                    var releases = new List<Action>();
                    void ReleaseKeys() { foreach (var release in releases) release(); }
                    void Activation(object sender, WindowActivatedEventArgs e)
                    {
                        if (e.WindowActivationState == WindowActivationState.Deactivated) ReleaseKeys();
                    }
                    static void Label(Control control, string label)
                    {
                        ToolTipService.SetToolTip(control, label);
                        AutomationProperties.SetName(control, label);
                    }
                    var fullScreen = ParkKit.CompactIconButton("\uE740", L.Tr("全屏"), () => NativeWindowHelper.ToggleFullScreen(window));
                    fullScreen.Width = fullScreen.Height = 44;
                    void LabelFullScreen()
                    {
                        var full = window.AppWindow.Presenter.Kind == Microsoft.UI.Windowing.AppWindowPresenterKind.FullScreen;
                        var label = L.Tr(full ? "退出全屏" : "全屏");
                        ((FontIcon)fullScreen.Content).Glyph = full ? "\uE73F" : "\uE740";
                        Label(fullScreen, label);
                    }
                    void WindowChanged(Microsoft.UI.Windowing.AppWindow sender, Microsoft.UI.Windowing.AppWindowChangedEventArgs args)
                    {
                        if (args.DidPresenterChange) LabelFullScreen();
                    }
                    LabelFullScreen();
                    window.AppWindow.Changed += WindowChanged;
                    window.Activated += Activation;
                    clearControls = () =>
                    {
                        window.AppWindow.Changed -= WindowChanged;
                        window.Activated -= Activation;
                        ReleaseKeys();
                        bar.SizeChanged -= ResizeDock;
                        dock.Children.Remove(status);
                    };
                    var document = web.Source;
                    bool Current() => active && !token.IsCancellationRequested && !window.IsGated && bar.IsLoaded &&
                        web.Source == document && game.AllowsDocument(web.Source);
                    foreach (var (name, key) in new[]
                    {
                        ("Enter", "Enter"), ("Esc", "Escape"), ("Ctrl", "Control"),
                        ("←", "ArrowLeft"), ("↑", "ArrowUp"), ("↓", "ArrowDown"), ("→", "ArrowRight"),
                        ("Z", "z"), ("X", "x"),
                    })
                    {
                        var button = new Button
                        {
                            Content = new TextBlock
                            {
                                Text = name, FontSize = name.Length > 1 ? 13 : 16,
                                FlowDirection = FlowDirection.LeftToRight, TextTrimming = TextTrimming.CharacterEllipsis,
                            },
                            Width = 44, Height = 44, Padding = new Thickness(1),
                            Visibility = Visibility.Collapsed,
                        };
                        var label = key switch
                        {
                            "ArrowLeft" => L.Tr("左"), "ArrowRight" => L.Tr("右"),
                            "ArrowUp" => L.Tr("上"), "ArrowDown" => L.Tr("下"), _ => name,
                        };
                        Label(button, label);
                        async void Send(bool down)
                        {
                            try
                            {
                                if (down ? saving || !Current() || !pressed.Add(key) : !pressed.Remove(key)) return;
                                if (!active || token.IsCancellationRequested || web.Source != document || !game.AllowsDocument(web.Source)) return;
                                var ctrl = pressed.Contains("Control") ? "true" : "false";
                                var code = key == "Control" ? "ControlLeft" : key.Length == 1 ? "Key" + key.ToUpperInvariant() : key;
                                await web.ExecuteScriptAsync($"(document.activeElement||document.body).dispatchEvent(new KeyboardEvent('{(down ? "keydown" : "keyup")}',{{key:'{key}',code:'{code}',ctrlKey:{ctrl},bubbles:true,cancelable:true}}))");
                            }
                            catch { status.Text = L.Tr("操作失败，请重试"); }
                        }
                        button.RegisterPropertyChangedCallback(Microsoft.UI.Xaml.Controls.Primitives.ButtonBase.IsPressedProperty, (_, _) => Send(button.IsPressed));
                        // Automation and Enter can invoke a button without a pressed-state transition.
                        button.ClickMode = ClickMode.Press;
                        button.Click += (_, _) =>
                        {
                            if (button.IsPressed || pressed.Contains(key)) return;
                            Send(true);
                            Send(false);
                        };
                        releases.Add(() => Send(false));
                        if (key.StartsWith("Arrow", StringComparison.Ordinal)) arrows.Children.Add(button);
                        keys.Add(button);
                    }
                    var toggle = new ToggleButton
                    {
                        Width = 44, Height = 44, Padding = new Thickness(0),
                        Content = new FontIcon { Glyph = "\uE765", FontSize = 18 },
                    };
                    Label(toggle, L.Tr("显示虚拟按键"));
                    void ShowKeys(bool show)
                    {
                        if (!show) ReleaseKeys();
                        Label(toggle, L.Tr(show ? "隐藏虚拟按键" : "显示虚拟按键"));
                        title.Visibility = show ? Visibility.Collapsed : Visibility.Visible;
                        arrows.Visibility = show ? Visibility.Visible : Visibility.Collapsed;
                        foreach (var button in keys)
                            button.Visibility = show ? Visibility.Visible : Visibility.Collapsed;
                    }
                    toggle.Checked += (_, _) => ShowKeys(true);
                    toggle.Unchecked += (_, _) => ShowKeys(false);
                    async Task Save(bool import)
                    {
                        if (saving || !Current()) return;
                        saving = true;
                        ReleaseKeys();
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
                                    CloseButtonText = L.Tr("取消"),
                                    DefaultButton = ContentDialogButton.Close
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
                        finally
                        {
                            saving = false;
                            bar.IsHitTestVisible = true;
                            frame.Visibility = Visibility.Visible;
                        }
                    }
                    var saves = new MenuFlyout();
                    var exportSave = new MenuFlyoutItem { Text = L.Tr("导出游戏存档（仅 localStorage）") };
                    var importSave = new MenuFlyoutItem { Text = L.Tr("导入游戏存档（仅 localStorage）") };
                    exportSave.Click += async (_, _) => await Save(false);
                    importSave.Click += async (_, _) => await Save(true);
                    saves.Items.Add(exportSave);
                    saves.Items.Add(importSave);
                    var manage = ParkKit.CompactIconButton("\uE74E", L.Tr("游戏存档"));
                    manage.Width = manage.Height = 44;
                    manage.Flyout = saves;
                    bar.Children.Add(ParkKit.ToolGroup(4, fullScreen, manage, toggle));
                    bar.Children.Add(title);
                    foreach (var button in keys)
                    {
                        if (button == arrows.Children[0]) bar.Children.Add(arrows);
                        else if (!arrows.Children.Contains(button)) bar.Children.Add(button);
                    }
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
