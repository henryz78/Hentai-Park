using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.Web.WebView2.Core;
using Park.App.Interop;
using Park.App.Services;
using Park.App.Shell;
using Park.Core.Configuration;
using Park.Core.Localization;
using Park.Engine.Network;
using Park.Native.Bindings;

namespace Park.App.Views;

// 播放页独占一次性无痕环境。导航由共享核心判断，网页与插件之间没有桥或 Cookie 交换。
internal static class WebVideoView
{
    internal static async Task ShowAsync(MainWindow window, Border frame, WebPlayback entry,
        string key, string script, CancellationToken cancellation)
    {
        using var grant = entry;
        await ShowIsolatedAsync(window,frame,key,script,cancellation,entry.Url(),entry.AllowsNavigation,entry.AllowsResource);
    }

    internal static async Task ShowIsolatedAsync(MainWindow window, Border frame, string key, string script,
        CancellationToken cancellation, string address, Func<string,bool,bool> navigation, Func<string,bool> resource,
        OnlineGame? game = null, Action<CoreWebView2>? ready = null)
    {
        var app = AppHost.Instance;
        using var lifetime = CancellationTokenSource.CreateLinkedTokenSource(cancellation, app.Cookies.Session(key));
        var token = lifetime.Token;
        var viewport = new Grid();
        CoreWebView2Controller? controller = null;
        var stopped = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        using var registration = token.Register(() => stopped.TrySetResult(true));
        bool Current() => !token.IsCancellationRequested && !window.IsGated && AppSettings.Instance.AdultConfirmed &&
            app.Sources.GetSource(key) is { Enabled: true } source && source.ScriptSha256 == script;
        void Stop()
        {
            if (controller != null) controller.IsVisible = false;
            lifetime.Cancel();
        }
        void CheckSource()
        {
            if (!window.DispatcherQueue.HasThreadAccess) { window.DispatcherQueue.TryEnqueue(CheckSource); return; }
            if (!token.IsCancellationRequested && !Current()) Stop();
        }
        void Layout(object? sender, object args)
        {
            if (controller == null || token.IsCancellationRequested) return;
            if (!Current() || viewport.XamlRoot == null) { Stop(); return; }
            if (frame.Visibility != Visibility.Visible) { controller.IsVisible = false; return; }
            var rect = viewport.TransformToVisual(window.Content).TransformBounds(
                new Windows.Foundation.Rect(0, 0, viewport.ActualWidth, viewport.ActualHeight));
            var scale = viewport.XamlRoot.RasterizationScale;
            controller.Bounds = new System.Drawing.Rectangle((int)(rect.X * scale), (int)(rect.Y * scale),
                (int)(rect.Width * scale), (int)(rect.Height * scale));
            controller.IsVisible = rect.Width > 0 && rect.Height > 0;
        }
        void Leave(object sender, RoutedEventArgs e) => Stop();
        var visibility = frame.RegisterPropertyChangedCallback(UIElement.VisibilityProperty, (_, _) => Layout(null, EventArgs.Empty));
        try
        {
            if (!Current()) return;
            frame.Child = viewport;
            viewport.Unloaded += Leave;
            viewport.LayoutUpdated += Layout;
            window.StopVerification += Stop;
            app.Sources.SourcesChanged += CheckSource;
            var initial = new Uri(address);
            await PublicAddressValidator.ResolveValidatedAddressesAsync(initial.IdnHost, true, token);
            var env = await app.JsEngine.EnsureEnvironmentAsync();
            if (!Current()) return;
            var options = env.CreateCoreWebView2ControllerOptions();
            bool temporary = game == null || AppSettings.Instance.Incognito;
            options.ProfileName = temporary ? "video_" + Guid.NewGuid().ToString("N") : Park.Engine.Runtime.WebViewJsEngine.BuildGameProfileName(key, game!.StorageId());
            options.IsInPrivateModeEnabled = temporary;
            controller = await env.CreateCoreWebView2ControllerAsync(NativeWindowHelper.GetHwnd(window), options);
            controller.IsVisible = false;
            if (!Current()) return;
            var web = controller.CoreWebView2;
            if (web.Profile.IsInPrivateModeEnabled != temporary || web.Profile.ProfileName != options.ProfileName)
                throw new InvalidOperationException();
            web.Settings.IsWebMessageEnabled = false;
            web.Settings.AreHostObjectsAllowed = false;
            web.Settings.AreDevToolsEnabled = false;
            web.Settings.AreDefaultContextMenusEnabled = false;
            web.Settings.IsGeneralAutofillEnabled = false;
            web.Settings.IsPasswordAutosaveEnabled = false;
            web.PermissionRequested += (_, e) => e.State = CoreWebView2PermissionState.Deny;
            web.NewWindowRequested += (_, e) => e.Handled = true;
            web.DownloadStarting += (_, e) => e.Cancel = true;
            web.BasicAuthenticationRequested += (_, e) => e.Cancel = true;
            web.ServerCertificateErrorDetected += (_, e) => e.Action = CoreWebView2ServerCertificateErrorAction.Cancel;
            web.NavigationStarting += (_, e) => e.Cancel = !Current() || !navigation(e.Uri, false);
            web.FrameNavigationStarting += (_, e) => e.Cancel = !Current() ||
                !(navigation(e.Uri, true) || (game == null && Uri.TryCreate(e.Uri, UriKind.Absolute, out var uri) &&
                  uri.IdnHost == "challenges.cloudflare.com" && resource(e.Uri)));
            web.AddWebResourceRequestedFilter("*", CoreWebView2WebResourceContext.All);
            web.WebResourceRequested += async (_, e) =>
            {
                using var deferral = e.GetDeferral();
                try
                {
                    if (Current() && resource(e.Request.Uri))
                    {
                        var uri = new Uri(e.Request.Uri);
                        await PublicAddressValidator.ResolveValidatedAddressesAsync(uri.IdnHost, true, token);
                        if (Current())
                        {
                            if (game?.Player() is { } player && uri == initial && e.ResourceContext == CoreWebView2WebResourceContext.Document)
                            {
                                var args = System.Text.Json.JsonSerializer.Serialize(new[] { player, game.Movie(), L.Tr("游戏加载失败") });
                                var html = File.ReadAllText(Path.Combine(AppPaths.AssetsRoot,"runtime","ruffle.html")).Replace("__PARK_ARGUMENTS__",args);
                                e.Response = env.CreateWebResourceResponse(new MemoryStream(System.Text.Encoding.UTF8.GetBytes(html)),200,"OK","Content-Type: text/html; charset=utf-8");
                            }
                            return;
                        }
                    }
                }
                catch (Exception) { /* 解析失败时禁止发出请求。 */ }
                // DNS 等待期间可能已取消播放，结束延迟处理前仍需拒绝该请求。
                try { e.Response = env.CreateWebResourceResponse(Stream.Null, 403, "Forbidden", ""); }
                catch (Exception) when (token.IsCancellationRequested) { /* 控制器已关闭。 */ }
            };
            web.NavigationCompleted += (_, e) =>
            {
                if (e.IsSuccess && Current() && navigation(web.Source,false)) ready?.Invoke(web);
                if (!e.IsSuccess && e.WebErrorStatus != CoreWebView2WebErrorStatus.OperationCanceled)
                    stopped.TrySetResult(false);
            };
            web.ProcessFailed += (_, _) => stopped.TrySetResult(false);
            Layout(null, EventArgs.Empty);
            if (!Current()) return;
            web.Navigate(initial.AbsoluteUri);
            if (!await stopped.Task) throw new InvalidOperationException();
        }
        catch (Exception)
        {
            if (Current()) frame.Child = new TextBlock { Text = L.Tr("加载失败"),
                HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center };
        }
        finally
        {
            window.StopVerification -= Stop;
            app.Sources.SourcesChanged -= CheckSource;
            frame.UnregisterPropertyChangedCallback(UIElement.VisibilityProperty, visibility);
            viewport.LayoutUpdated -= Layout;
            viewport.Unloaded -= Leave;
            lifetime.Cancel();
            controller?.Close();
            if (ReferenceEquals(frame.Child, viewport)) frame.Child = null;
        }
    }
}
