using System.Collections.Concurrent;
using System.Text.Json;
using Microsoft.Web.WebView2.Core;
using Park.Core.Models;
using Park.Engine.Network;
using Park.Native.Bindings;

namespace Park.Engine.Runtime;

// 仅供播放核心调用。插件不持有此接口，也不能向播放器提供浏览器脚本。
public sealed partial class WebViewJsEngine : SourceBrowser
{
    private readonly ConcurrentDictionary<(string Source, string Id), CancellationTokenSource> _mediaRequests = new();
    private readonly Dictionary<(string Source, string Session), MediaSession> _mediaSessions = new();

    private void CloseMediaSessions()
    {
        foreach (var session in _mediaSessions.Values) session.Close();
        _mediaSessions.Clear();
    }

    string SourceBrowser.Request(string source, string payload)
    {
        const string cancelled = """{"error":"CANCELLED"}""";
        try
        {
            var input = JsonSerializer.Deserialize<JsonElement>(payload);
            if (input.TryGetProperty("cancelRequest", out var cancel))
            {
                if (_mediaRequests.TryGetValue((source, cancel.GetString()!), out var pending)) pending.Cancel();
                return "{}";
            }
            if (_ui == null) return cancelled;
            if (input.TryGetProperty("closeSession", out var close))
            {
                // 释放回环会话时可能正在等待核心退出，不能同步等待窗口线程。
                _ = _ui.StartNew(() =>
                {
                    if (_mediaSessions.Remove((source, close.GetString()!), out var session)) session.Close();
                });
                return "{}";
            }
            if (!NeedsDispatch) return cancelled;
            var id = input.GetProperty("requestId").GetString()!;
            var timeout = Math.Min(input.GetProperty("timeoutMs").GetInt32(), input.GetProperty("remainingMs").GetInt32());
            if (timeout <= 0) throw new TimeoutException();
            using var deadline = new CancellationTokenSource(Math.Min(timeout, 35_000));
            using var lifetime = CancellationTokenSource.CreateLinkedTokenSource(_cookies.Session(source), deadline.Token);
            if (!_mediaRequests.TryAdd((source, id), lifetime)) return cancelled;
            try
            {
                var token = lifetime.Token;
                return _ui.StartNew(() => ReadMediaAsync(source, input, token), token).Unwrap()
                    .WaitAsync(token).GetAwaiter().GetResult();
            }
            catch (OperationCanceledException) when (deadline.IsCancellationRequested) { throw new TimeoutException(); }
            finally { _mediaRequests.TryRemove((source, id), out _); }
        }
        catch (OperationCanceledException) { return cancelled; }
        catch (TimeoutException) { return """{"error":"TIMEOUT"}"""; }
        catch (SourceError error) when (error.Diagnostics.GetValueOrDefault("reason") == "DNS")
        {
            return """{"error":"DNS"}""";
        }
        catch (SourceError) { return """{"error":"BLOCKED"}"""; }
        catch { return """{"error":"NETWORK"}"""; }
    }

    private async Task<string> ReadMediaAsync(string source, JsonElement input, CancellationToken token)
    {
        static bool Secure(Uri uri) => uri.Scheme == "https" && uri.IsDefaultPort && uri.UserInfo.Length == 0 &&
            uri.Fragment.Length == 0 && uri.HostNameType == UriHostNameType.Dns;
        if (_disposed || _suspended || _parent == 0) throw new OperationCanceledException();
        var origin = new Uri(input.GetProperty("origin").GetString()!);
        var target = new Uri(input.GetProperty("url").GetString()!);
        var key = (source, input.GetProperty("mediaSession").GetString()!);
        int limit = input.GetProperty("maxBytes").GetInt32();
        if (!Secure(origin) || !Secure(target) || limit is <= 0 or > 32 * 1024 * 1024 ||
            input.GetProperty("method").GetString() != "GET" || input.GetProperty("credentials").GetString() != "omit" ||
            input.GetProperty("redirect").GetString() != "error" ||
            !PublicAddressValidator.HostInDomains(origin.IdnHost, input.GetProperty("documentDomains").Deserialize<string[]>()!))
            return """{"error":"BLOCKED"}""";

        // Origin 和 Referer 由浏览器从核心校验过的启动来源生成。只接收两种协商头。
        var headers = input.GetProperty("headers").EnumerateObject()
            .Where(h => h.Name is "accept" or "accept-language").ToDictionary(h => h.Name, h => h.Value.GetString());
        var document = origin.GetLeftPart(UriPartial.Authority) + "/.park-media";
        if (!_mediaSessions.TryGetValue(key, out var session))
        {
            if (_mediaSessions.Count >= 12) return """{"error":"LIMIT"}""";
            _mediaSessions.Add(key, session = new MediaSession(document));
        }
        if (session.Document != document) return """{"error":"BLOCKED"}""";
        var args = JsonSerializer.Serialize(new { media = true, url = target.AbsoluteUri, limit, headers });
        return await session.ReadAsync(this, target, args, token);
    }

    // 一个 HLS 会话复用一个离屏无痕控制器，串行授予每次 GET 的确切地址。
    private sealed class MediaSession(string document)
    {
        public string Document { get; } = document;
        private readonly SemaphoreSlim _slot = new(1, 1);
        private readonly CancellationTokenSource _closed = new();
        private CoreWebView2Controller? _controller;
        private string? _allowed;
        private TaskCompletionSource<string>? _response;

        public void Close()
        {
            _closed.Cancel();
            _closed.Dispose();
            Reset();
        }

        public void ChangeParent(nint parent)
        {
            if (_controller != null) _controller.ParentWindow = parent;
        }

        private void Reset()
        {
            try { _controller?.Close(); }
            catch (Exception) { /* 宿主窗口已经关闭。 */ }
            _controller = null;
        }

        public async Task<string> ReadAsync(WebViewJsEngine owner, Uri target, string args, CancellationToken ct)
        {
            using var lifetime = CancellationTokenSource.CreateLinkedTokenSource(ct, _closed.Token);
            var token = lifetime.Token;
            await _slot.WaitAsync(token);
            try
            {
                await PublicAddressValidator.ResolveValidatedAddressesAsync(target.IdnHost, allowFakeIp: true, token);
                if (_controller == null) await InitializeAsync(owner, token);
                token.ThrowIfCancellationRequested();
                _allowed = target.AbsoluteUri;
                _response = new(TaskCreationOptions.RunContinuationsAsynchronously);
                await _controller!.CoreWebView2.ExecuteScriptAsync($"({BrowserRead.ReadScript})({args})").WaitAsync(token);
                return await _response.Task.WaitAsync(token);
            }
            catch
            {
                // 取消时中止实际传输，迟到的消息不能完成下一次请求。
                Reset();
                throw;
            }
            finally
            {
                _allowed = null;
                _response = null;
                _slot.Release();
            }
        }

        private async Task InitializeAsync(WebViewJsEngine owner, CancellationToken token)
        {
            var env = await owner.EnsureEnvironmentAsync().WaitAsync(token);
            var options = env.CreateCoreWebView2ControllerOptions();
            options.ProfileName = "media_" + Guid.NewGuid().ToString("N");
            options.IsInPrivateModeEnabled = true;
            var parent = owner._parent;
            _controller = await PrivateBrowser.CreateAsync(env, parent, options, token);
            token.ThrowIfCancellationRequested();
            _controller.IsVisible = false;
            if (owner._parent != parent) ChangeParent(owner._parent);
            var web = _controller.CoreWebView2;
            if (!web.Profile.IsInPrivateModeEnabled || web.Profile.ProfileName != options.ProfileName)
                throw new SourceError("CONFIG", "站点运行环境初始化失败");
            web.Settings.AreHostObjectsAllowed = false;
            web.Settings.AreDevToolsEnabled = false;
            web.Settings.IsBuiltInErrorPageEnabled = false;
            web.PermissionRequested += (_, e) => e.State = CoreWebView2PermissionState.Deny;
            web.NewWindowRequested += (_, e) => e.Handled = true;
            web.DownloadStarting += (_, e) => e.Cancel = true;
            web.BasicAuthenticationRequested += (_, e) => e.Cancel = true;
            web.ServerCertificateErrorDetected += (_, e) => e.Action = CoreWebView2ServerCertificateErrorAction.Cancel;
            web.FrameNavigationStarting += (_, e) => e.Cancel = true;
            var ready = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
            web.ProcessFailed += (_, _) =>
            {
                if (_controller?.CoreWebView2 != web) return;
                ready.TrySetResult(false);
                _response?.TrySetException(new InvalidOperationException());
                Reset();
            };
            web.NavigationStarting += (_, e) => e.Cancel = ready.Task.IsCompleted || e.Uri != Document;
            web.NavigationCompleted += (_, e) => ready.TrySetResult(e.IsSuccess && web.Source == Document);
            web.AddWebResourceRequestedFilter("*", CoreWebView2WebResourceContext.All, CoreWebView2WebResourceRequestSourceKinds.All);
            web.WebResourceRequested += (_, e) =>
            {
                if (e.ResourceContext == CoreWebView2WebResourceContext.Document && e.Request.Uri == Document)
                {
                    e.Response = env.CreateWebResourceResponse(new MemoryStream("<!doctype html>"u8.ToArray()), 200, "OK",
                        "Content-Type: text/html\r\nContent-Security-Policy: default-src 'none'; connect-src https:");
                    return;
                }
                if (e.Request.Method == "GET" && e.Request.Uri == _allowed && web.Source == Document &&
                    e.ResourceContext is CoreWebView2WebResourceContext.Fetch or CoreWebView2WebResourceContext.XmlHttpRequest)
                {
                    _allowed = null;
                    return;
                }
                e.Response = env.CreateWebResourceResponse(Stream.Null, 403, "Forbidden", "");
            };
            web.WebMessageReceived += (_, e) =>
            {
                if (_controller?.CoreWebView2 == web && e.Source == Document && web.Source == Document)
                    _response?.TrySetResult(e.WebMessageAsJson);
            };
            web.Navigate(Document);
            if (!await ready.Task.WaitAsync(token)) throw new InvalidOperationException();
        }
    }
}
