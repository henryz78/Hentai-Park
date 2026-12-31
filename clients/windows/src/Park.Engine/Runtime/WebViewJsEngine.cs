using System.Collections.Concurrent;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using Microsoft.Web.WebView2.Core;
using Park.Core.Configuration;
using Park.Core.Diagnostics;
using Park.Core.Models;
// 声明式确认和独立窗口共用就绪检查。
using Park.Engine.Access;
using Park.Engine.Network;
using Park.Engine.Security;

namespace Park.Engine.Runtime;

public delegate Task<bool> ReviewSitePage(SiteVerification verification, CancellationToken cancellation);

public sealed record ScriptProbeResult(string Key, SourceManifest Manifest);

/// <summary>
/// Hosts each source plugin in its own isolated headless WebView2 instance with:
/// - Strict CSP (default-src 'none'; script-src 'unsafe-inline' 'unsafe-eval')
/// - Unique virtual origin https://&lt;source&gt;.source.park.invalid/
/// - Zero direct browser network loads (all WebResourceRequested aborted except initial sandbox document)
/// - Attributed Park.__native postMessage bridge
/// - Pool cap of 6 active runtimes and 5-minute idle LRU eviction per SOURCE_API.md
/// - Multi-profile isolation helper for WebGames (park_game_&lt;sha256&gt;) and WebVideo (InPrivate)
/// </summary>
public sealed partial class WebViewJsEngine : IAsyncDisposable
{
    private const int MaxPoolSize = 6;
    private static readonly TimeSpan IdleTimeout = TimeSpan.FromMinutes(5);

    private readonly ParkHttpService _http;
    private readonly SourceCookieStore _cookies;
    private readonly Func<string, JsonObject, bool, Task>? _onPersist;
    private readonly SemaphoreSlim _envLock = new(1, 1);
    private CoreWebView2Environment? _environment;
    private bool _environmentFailed;
    /// <summary>Raised on the UI thread with the failure reason and whether the runtime is not installed.
    /// The reason is null once the environment works again.</summary>
    public event Action<string?, bool>? BrowserStatus;
    private string? _runtimeJs;
    private string? _runtimeSha256;
    private bool _suspended;
    private bool _disposed;
    private readonly int _ownerThread = Environment.CurrentManagedThreadId;
    private readonly TaskFactory? _ui = SynchronizationContext.Current is null ? null
        : new TaskFactory(CancellationToken.None, TaskCreationOptions.DenyChildAttach, TaskContinuationOptions.None,
            TaskScheduler.FromCurrentSynchronizationContext());
    // 图片控制器独立于插件池。UI 线程登记正在创建、排队及读取的任务，退出时等控制器释放。
    private readonly Dictionary<CancellationTokenSource, TaskCompletionSource> _browserImages = new();
    private nint _parent;
    private bool NeedsDispatch => _ui is not null && Environment.CurrentManagedThreadId != _ownerThread;

    public void ChangeParent(nint parent)
    {
        _parent = parent;
        foreach (var session in _mediaSessions.Values) session.ChangeParent(parent);
        _ = CancelBrowserImagesAsync();
        foreach (var runtime in _pool.Values) runtime.ChangeParent(parent);
    }

    private Task CancelBrowserImagesAsync()
    {
        var pending = _browserImages.ToArray();
        foreach (var (lifetime, _) in pending) lifetime.Cancel();
        return Task.WhenAll(pending.Select(pair => pair.Value.Task));
    }

    private readonly ConcurrentDictionary<string, IsolatedSourceRuntime> _pool = new(StringComparer.Ordinal);
    // All pool transitions run on the UI dispatcher. Reserve capacity before the first await.
    private sealed class Creation
    {
        public readonly CancellationTokenSource Lifetime = new();
        public readonly TaskCompletionSource<IsolatedSourceRuntime> Result =
            new(TaskCreationOptions.RunContinuationsAsynchronously);
        public int Waiters;
    }
    private readonly Dictionary<string, Creation> _creating = new(StringComparer.Ordinal);
    private TaskCompletionSource _changed = new(TaskCreationOptions.RunContinuationsAsynchronously);

    private void PoolChanged()
    {
        var pending = _changed;
        _changed = new(TaskCreationOptions.RunContinuationsAsynchronously);
        pending.TrySetResult();
    }

    private async Task CancelCreationsAsync(string? key = null)
    {
        var pending = _creating.Where(x => key == null || x.Key == key).Select(x => x.Value).ToArray();
        foreach (var item in pending) item.Lifetime.Cancel();
        PoolChanged();
        foreach (var item in pending)
        {
            try { await item.Result.Task.WaitAsync(TimeSpan.FromSeconds(3)); }
            catch { /* Creation owns cleanup, even if WebView2 finishes after shutdown. */ }
        }
    }

    public WebViewJsEngine(
        ParkHttpService http,
        SourceCookieStore cookies,
        Func<string, JsonObject, bool, Task>? onPersist = null)
    {
        _http = http;
        _cookies = cookies;
        _onPersist = onPersist;
    }

    // 图片缓存未命中时可能来自后台线程。离屏浏览器与插件控制器共用同一 UI 线程和环境。
    public async Task<byte[]> ReadBrowserImageAsync(SourceManifest source, Uri address,
        IReadOnlyDictionary<string, string> headers, nint parent, CancellationToken ct)
    {
        if (NeedsDispatch)
            return await _ui!.StartNew(() => ReadBrowserImageAsync(source, address, headers, parent, ct), ct).Unwrap();
        if (_disposed || _suspended) throw new SourceError("CANCELLED", "应用正在关闭");
        using var lifetime = CancellationTokenSource.CreateLinkedTokenSource(ct);
        var released = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        _browserImages.Add(lifetime, released);
        try
        {
            var env = await EnsureEnvironmentAsync();
            lifetime.Token.ThrowIfCancellationRequested();
            var response = await BrowserRead.GetAsync(env, _parent == 0 ? parent : _parent, _cookies, source,
                address, 20_000, headers, lifetime.Token);
            if (response.Status is < 200 or >= 300)
                throw new SourceError("HTTP", "站点返回 HTTP {status}",
                    new Dictionary<string, string> { ["status"] = response.Status.ToString() }, status: response.Status);
            return Convert.FromBase64String(response.Body);
        }
        finally
        {
            _browserImages.Remove(lifetime);
            released.TrySetResult();
        }
    }

    internal async Task<JsonObject> ReverseImagePageAsync(SourceManifest source, JsonObject spec,
        byte[] image, nint parent, CancellationToken ct)
    {
        if (NeedsDispatch)
            return await _ui!.StartNew(() => ReverseImagePageAsync(source, spec, image, parent, ct), ct).Unwrap();
        if (_disposed || _suspended) throw new SourceError("CANCELLED", "应用正在关闭");
        using var lifetime = CancellationTokenSource.CreateLinkedTokenSource(ct);
        var released = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        _browserImages.Add(lifetime, released);
        try
        {
            var env = await EnsureEnvironmentAsync().WaitAsync(lifetime.Token);
            return await ReverseBrowser.ReadAsync(env, _parent == 0 ? parent : _parent, source, spec, image, lifetime.Token);
        }
        finally
        {
            _browserImages.Remove(lifetime);
            released.TrySetResult();
        }
    }

    public async Task<string> GetRuntimeHashAsync(CancellationToken ct = default)
    {
        if (_runtimeSha256 is not null) return _runtimeSha256;
        var code = await GetRuntimeCodeAsync(ct).ConfigureAwait(false);
        _runtimeSha256 = Convert.ToHexStringLower(SHA256.HashData(Encoding.UTF8.GetBytes(code)));
        return _runtimeSha256;
    }

    public async Task<string> GetRuntimeCodeAsync(CancellationToken ct = default)
    {
        if (_runtimeJs is not null) return _runtimeJs;
        var path = Path.Combine(AppPaths.AssetsRoot, "runtime", "park_runtime.js");
        _runtimeJs = await File.ReadAllTextAsync(path, Encoding.UTF8, ct).ConfigureAwait(false);
        return _runtimeJs;
    }

    public async Task<CoreWebView2Environment> EnsureEnvironmentAsync()
    {
        if (_environment is not null) return _environment;
        await _envLock.WaitAsync();
        try
        {
            if (_environment is not null) return _environment;
            AppPaths.EnsureDirectories();
            try
            {
                var opts = new CoreWebView2EnvironmentOptions
                {
                    AreBrowserExtensionsEnabled = false,
                };
                if (HttpProxy.Override is { } proxy)
                    opts.AdditionalBrowserArguments = $"--proxy-server=\"{proxy.GetLeftPart(UriPartial.Authority)}\"";
                _environment = await CoreWebView2Environment.CreateAsync(
                    browserExecutableFolder: null,
                    userDataFolder: AppPaths.WebViewProfilesDir,
                    options: opts);
            }
            catch (Exception error)
            {
                // 所有插件都依赖这个环境。不缓存失败，用户装好组件后重试即可恢复。
                var missing = error is WebView2RuntimeNotFoundException;
                var message = missing
                    ? "电脑缺少 Microsoft Edge WebView2 组件，所有站点都无法加载。安装后点“重试”即可"
                    : "Microsoft Edge WebView2 组件启动失败，所有站点都无法加载。请重启电脑后再试";
                // 界面提示不含异常类型，权限或磁盘错误另记一条便于排查。
                if (!missing) AppLog.Instance.Error(error);
                _environmentFailed = true;
                BrowserStatus?.Invoke(message, missing);
                throw new SourceError("CONFIG", message,
                    diagnostics: new Dictionary<string, string> { ["reason"] = "INITIALIZATION_FAILURE" });
            }
            if (_environmentFailed)
            {
                _environmentFailed = false;
                BrowserStatus?.Invoke(null, false);
            }
            return _environment;
        }
        finally
        {
            _envLock.Release();
        }
    }

    /// <summary>
    /// Creates a verified persistent profile name for an online game per DEVELOPMENT.md:
    /// Caller must verify CoreWebView2.Profile.ProfileName == ExpectedGameProfileName before navigating!
    /// </summary>
    public static string BuildGameProfileName(string sourceKey, string storageId)
    {
        var digest = Convert.ToHexStringLower(SHA256.HashData(Encoding.UTF8.GetBytes($"{sourceKey}:{storageId}")));
        // WebView2 limits the complete profile name to 64 ASCII characters.
        return $"park_game_{digest[..54]}";
    }

    /// <summary>
    /// Evaluates an untrusted plugin script inside a throwaway sandboxed WebView2 that refuses all bridge calls.
    /// Must be invoked on the UI DispatcherQueue thread.
    /// </summary>
    public async Task<ScriptProbeResult> ProbeScriptAsync(string scriptCode, nint hostWindowHandle, CancellationToken ct = default)
    {
        if (NeedsDispatch) return await _ui!.StartNew(() => ProbeScriptAsync(scriptCode, hostWindowHandle, ct), ct).Unwrap();
        if (_disposed || _suspended) throw new SourceError("CANCELLED", "应用正在关闭");
        var env = await EnsureEnvironmentAsync().WaitAsync(ct);
        var runtimeJs = await GetRuntimeCodeAsync(ct);

        await using var sandbox = new IsolatedSourceRuntime(string.Empty, sandboxed: true, env, runtimeJs, _http, _cookies, _onPersist);
        return await sandbox.LoadAndProbeAsync(scriptCode, hostWindowHandle, ct);
    }

    internal Task<bool> ReviewAsync(ReviewSitePage review, SiteVerification verification, CancellationToken ct) =>
        NeedsDispatch ? _ui!.StartNew(() => review(verification, ct), ct).Unwrap() : review(verification, ct);

    public async Task<JsonNode?> InvokeAsync(
        string sourceKey,
        string scriptCode,
        JsonObject initialState,
        string method,
        object?[] args,
        nint hostWindowHandle,
        CancellationToken ct = default,
        Action<SourceManifest>? loaded = null, bool requireCurrentScript = false,
        SiteVerification? resume = null, bool manualVerification = false, Action<JsonArray>? firstBatch = null)
    {
        if (NeedsDispatch) return await _ui!.StartNew(() => InvokeAsync(sourceKey, scriptCode, initialState, method, args, hostWindowHandle, ct, loaded, requireCurrentScript, resume, manualVerification, firstBatch), ct).Unwrap();
        if (_disposed || _suspended) throw new SourceError("CANCELLED", "应用正在关闭");
        if (_parent == 0) _parent = hostWindowHandle;

        while (true)
        {
            ct.ThrowIfCancellationRequested();
            if (_disposed || _suspended) throw new SourceError("CANCELLED", "应用正在关闭");
            if (_pool.TryGetValue(sourceKey, out var runtime))
            {
                try
                {
                    if (requireCurrentScript && !runtime.MatchesScript(scriptCode))
                        throw new SourceError("CONFIG", "站点脚本已更改，请重新打开资源");
                    if (initialState["settings"] is JsonObject settings)
                        await runtime.ApplySettingsAsync(settings, ct);
                    if (_disposed || _suspended || !_pool.TryGetValue(sourceKey, out var current) || current != runtime)
                        throw new SourceError("CANCELLED", "已取消");
                    loaded?.Invoke(runtime.Manifest);
                    return await runtime.InvokeMethodAsync(method, args, ct, resume, manualVerification, firstBatch);
                }
                finally { PoolChanged(); }
            }

            if (!_creating.TryGetValue(sourceKey, out var creation))
            {
                var full = _pool.Count + _creating.Count >= MaxPoolSize;
                var oldest = _pool.Where(pair => !pair.Value.IsBusy)
                    .OrderBy(pair => pair.Value.LastUsedUtc).FirstOrDefault();
                if (oldest.Key != null && (full || DateTimeOffset.UtcNow - oldest.Value.LastUsedUtc > IdleTimeout))
                {
                    if (_pool.TryRemove(oldest.Key, out var stale))
                    {
                        try { await stale.DisposeAsync(); }
                        finally { PoolChanged(); }
                    }
                    continue;
                }
                if (full)
                {
                    // Wait for an invocation or creation to finish, without polling WebView2.
                    try { await _changed.Task.WaitAsync(TimeSpan.FromSeconds(30), ct); }
                    catch (TimeoutException) { throw new SourceError("TIMEOUT", "请求超时"); }
                    continue;
                }
                creation = new Creation();
                _creating.Add(sourceKey, creation);
                _ = CreateRuntimeAsync(sourceKey, scriptCode, initialState, hostWindowHandle, creation);
            }
            creation.Waiters++;
            try { await creation.Result.Task.WaitAsync(ct); }
            finally
            {
                if (--creation.Waiters == 0 && !creation.Result.Task.IsCompleted)
                    creation.Lifetime.Cancel();
            }
        }
    }

    private async Task CreateRuntimeAsync(string sourceKey, string scriptCode, JsonObject initialState,
        nint hostWindowHandle, Creation creation)
    {
        using var deadline = CancellationTokenSource.CreateLinkedTokenSource(creation.Lifetime.Token);
        deadline.CancelAfter(TimeSpan.FromSeconds(45));
        var ct = deadline.Token;
        try
        {
            var env = await EnsureEnvironmentAsync().WaitAsync(ct);
            var runtimeJs = await GetRuntimeCodeAsync(ct);
            ct.ThrowIfCancellationRequested();
            var runtime = new IsolatedSourceRuntime(sourceKey, sandboxed: false, env, runtimeJs, _http, _cookies, _onPersist);
            try
            {
                await runtime.LoadAndSetupAsync(scriptCode, initialState, _parent == 0 ? hostWindowHandle : _parent, ct);
                ct.ThrowIfCancellationRequested();
                if (_disposed || _suspended) throw new OperationCanceledException();
                if (_parent != 0) runtime.ChangeParent(_parent);
                if (!_pool.TryAdd(sourceKey, runtime)) throw new InvalidOperationException();
                creation.Result.TrySetResult(runtime);
            }
            catch
            {
                await runtime.DisposeAsync();
                throw;
            }
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested && !creation.Lifetime.IsCancellationRequested)
        {
            creation.Result.TrySetException(new SourceError("TIMEOUT", "请求超时"));
        }
        catch (OperationCanceledException) { creation.Result.TrySetCanceled(); }
        catch (Exception ex) { creation.Result.TrySetException(ex); }
        finally
        {
            _creating.Remove(sourceKey);
            creation.Lifetime.Dispose();
            PoolChanged();
        }
    }

    public async Task SuspendAsync()
    {
        if (NeedsDispatch) { await _ui!.StartNew(SuspendAsync).Unwrap(); return; }
        _suspended = true;
        CloseMediaSessions();
        await Task.WhenAll(CancelBrowserImagesAsync(), CancelCreationsAsync());
        foreach (var rt in _pool.Values)
            rt.CancelPendingForSuspend();
        await Task.WhenAll(_pool.Values.Select(rt => rt.WaitPendingBridgeCallsAsync(TimeSpan.FromSeconds(3))));
    }

    public void Resume()
    {
        _suspended = false;
        foreach (var rt in _pool.Values)
            rt.ResetSuspend();
    }

    public async Task DisposeRuntimeAsync(string sourceKey)
    {
        if (NeedsDispatch) { await _ui!.StartNew(() => DisposeRuntimeAsync(sourceKey)).Unwrap(); return; }
        await CancelCreationsAsync(sourceKey);
        if (_pool.TryRemove(sourceKey, out var rt))
        {
            try { await rt.DisposeAsync(); }
            finally { PoolChanged(); }
        }
    }

    public async ValueTask DisposeAsync()
    {
        if (NeedsDispatch) { await _ui!.StartNew(() => DisposeAsync().AsTask()).Unwrap(); return; }
        _disposed = true;
        CloseMediaSessions();
        await Task.WhenAll(CancelBrowserImagesAsync(), CancelCreationsAsync());
        foreach (var (key, runtime) in _pool.ToArray())
        {
            await runtime.DisposeAsync();
            _pool.TryRemove(key, out _);
        }
    }
}

internal sealed class IsolatedSourceRuntime : IAsyncDisposable
{
    private const string BootstrapJs = """
        (function () {
          let seq = 0;
          const pending = new Map();
          window.chrome.webview.addEventListener('message', (ev) => {
            const msg = typeof ev.data === 'string' ? JSON.parse(ev.data) : ev.data;
            if (!msg || !msg.id) return;
            const entry = pending.get(msg.id);
            if (!entry) return;
            pending.delete(msg.id);
            if (msg.__error) entry.reject(msg.__error);
            else entry.resolve(msg.__value ?? null);
          });
          function call(name, payload) {
            return new Promise((resolve, reject) => {
              const id = String(++seq);
              pending.set(id, { resolve, reject });
              window.chrome.webview.postMessage(JSON.stringify({ id, name, payload }));
            });
          }
          function post(name, payload) {
            window.chrome.webview.postMessage(JSON.stringify({ id: '', name, payload }));
          }
          window.Park = { __native: {
            authorSearch: true,
            mixedNovel: true,
            preferDocumentNavigation: true,
            sleep: ms => call('park_sleep', { ms }),
            request: (o) => call('park_request', o),
            chatRequest: (o) => call('park_chat_request', o),
            crypto: (op, args) => call('park_crypto', { op, args }),
            cookies: (op, args) => call('park_cookies', { op, args }),
            persist: (key, data, flush = false) => call('park_persist', { data, flush }),
            log: (key, level, message) => post('park_log', { level, message }),
          } };
        })();
        """;

    private readonly string _sourceKey;
    private readonly bool _sandboxed;
    private readonly CoreWebView2Environment _env;
    private readonly string _runtimeJs;
    private readonly ParkHttpService _http;
    private readonly SourceCookieStore _cookies;
    private readonly Func<string, JsonObject, bool, Task>? _onPersist;
    private readonly ConcurrentDictionary<Task, byte> _bridgeTasks = new();

    private sealed class Invocation(CancellationToken token, string operation, SiteVerification? resume)
    {
        public Action<JsonArray>? FirstBatch { get; set; }
        public CancellationToken Token { get; } = token;
        public string Operation { get; } = operation;
        public bool ManualVerification { get; init; }
        public SiteVerification? Resume { get; } = resume;
        public Uri? FinalPage { get; set; }
        public Uri? ConfirmationHome { get; set; }
        public bool Challenge { get; set; }
        public bool SuccessfulPage { get; set; }
        public bool BrowserFallback { get; set; }
        public string? UserAgent { get; set; }
        public string? RequestIdentity { get; set; }
        public bool AwaitingBrowserFallback { get; set; }
        public Uri? ReadAddress { get; set; }
        public string? ReadMethod { get; set; }
        public int Requests { get; set; }
        public bool Replaying => Resume != null;
        public bool HasSideEffects { get; private set; }

        public void MarkSideEffect()
        {
            if (Replaying) throw new SourceError("BLOCKED", "访问受限");
            HasSideEffects = true;
        }
    }

    private readonly Dictionary<string, Invocation> _invocations = new(StringComparer.Ordinal);
    private readonly ConcurrentDictionary<string, TaskCompletionSource<JsonNode?>> _pendingEvals = new(StringComparer.Ordinal);
    private readonly CancellationTokenSource _lifetime = new();
    private CancellationTokenSource _suspendCts = new();

    internal bool IsBusy => _invocations.Count > 0 || !_bridgeTasks.IsEmpty || !_pendingEvals.IsEmpty;

    internal void CancelPendingForSuspend()
    {
        try { _suspendCts.Cancel(); } catch (ObjectDisposedException) { }
    }

    internal void ResetSuspend()
    {
        if (_disposed) return;
        if (_suspendCts.IsCancellationRequested)
        {
            var prev = _suspendCts;
            _suspendCts = new CancellationTokenSource();
            prev.Dispose();
        }
    }

    private void FailPendingEvals(Exception error)
    {
        foreach (var (key, tcs) in _pendingEvals)
        {
            if (_pendingEvals.TryRemove(key, out _))
                tcs.TrySetException(error);
        }
    }

    private void OnProcessFailed(object? sender, CoreWebView2ProcessFailedEventArgs e) =>
        FailPendingEvals(new SourceError("NETWORK", "站点运行环境异常终止"));

    private CoreWebView2Controller? _controller;
    internal void ChangeParent(nint window)
    {
        if (_controller is not null) _controller.ParentWindow = window;
    }
    private CoreWebView2? _webView;
    private SourceManifest? _manifest;
    internal SourceManifest Manifest => _manifest ?? throw new SourceError("CONFIG", "站点未加载");
    private byte[]? _scriptDigest;
    internal bool MatchesScript(string code) => _scriptDigest is not null &&
        _scriptDigest.AsSpan().SequenceEqual(SHA256.HashData(Encoding.UTF8.GetBytes(code)));
    private bool _disposed;

    public DateTimeOffset LastUsedUtc { get; private set; } = DateTimeOffset.UtcNow;

    public IsolatedSourceRuntime(
        string sourceKey,
        bool sandboxed,
        CoreWebView2Environment env,
        string runtimeJs,
        ParkHttpService http,
        SourceCookieStore cookies,
        Func<string, JsonObject, bool, Task>? onPersist)
    {
        _sourceKey = sourceKey;
        _sandboxed = sandboxed;
        _env = env;
        _runtimeJs = runtimeJs;
        _http = http;
        _cookies = cookies;
        _onPersist = onPersist;
    }

    private async Task EnsureWebViewAsync(nint hostHwnd, CancellationToken ct)
    {
        if (_webView is not null) return;
        var opts = _env.CreateCoreWebView2ControllerOptions();
        // InPrivate 仅控制持久化。同一环境下的不同控制器仍可共享具名 Profile。
        opts.ProfileName = _sandboxed ? "park_probe" :
            Convert.ToHexStringLower(SHA256.HashData(Encoding.UTF8.GetBytes($"runtime\0{_sourceKey}")));
        opts.IsInPrivateModeEnabled = true;

        try { _controller = await PrivateBrowser.CreateAsync(_env, hostHwnd, opts, ct); }
        catch (TimeoutException) { throw new SourceError("TIMEOUT", "请求超时"); }
        ct.ThrowIfCancellationRequested();
        _controller.IsVisible = false;
        // 隐藏的控制器窗口仍保留默认尺寸，主窗口调整大小后可能位于内容区之上并吞掉鼠标输入（#116）。
        _controller.Bounds = System.Drawing.Rectangle.Empty;
        _webView = _controller.CoreWebView2;
        if (!_webView.Profile.IsInPrivateModeEnabled ||
            !string.Equals(_webView.Profile.ProfileName, opts.ProfileName, StringComparison.OrdinalIgnoreCase))
            throw new SourceError("CONFIG", "站点运行环境初始化失败");

        // Sync real system WebView2 User-Agent to native HTTP client
        var ua = _webView.Settings.UserAgent;
        if (!string.IsNullOrWhiteSpace(ua))
            _http.DefaultUserAgent = ua;

        _webView.Settings.AreDevToolsEnabled = false;
        _webView.Settings.AreDefaultContextMenusEnabled = false;
        _webView.Settings.IsStatusBarEnabled = false;
        _webView.Settings.IsWebMessageEnabled = true;

        var safeHost = string.IsNullOrEmpty(_sourceKey) ? "probe" : _sourceKey.ToLowerInvariant();
        var originHtml = "<!doctype html><html><head><meta charset=\"utf-8\">" +
                         "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; script-src 'unsafe-inline' 'unsafe-eval'; connect-src 'none'; img-src 'none'; frame-src 'none'; worker-src 'none'\">" +
                         "</head><body></body></html>";

        // Block all external network loads from JS sandbox WebView
        _webView.AddWebResourceRequestedFilter("*", CoreWebView2WebResourceContext.All);
        var initialServed = false;
        var virtualOrigin = $"https://{safeHost}.source.park.invalid/";

        _webView.WebResourceRequested += (_, e) =>
        {
            if (!initialServed && string.Equals(e.Request.Uri, virtualOrigin, StringComparison.OrdinalIgnoreCase))
            {
                initialServed = true;
                var stream = new MemoryStream(Encoding.UTF8.GetBytes(originHtml));
                e.Response = _env.CreateWebResourceResponse(stream, 200, "OK", "Content-Type: text/html; charset=utf-8");
                return;
            }
            e.Response = _env.CreateWebResourceResponse(Stream.Null, 403, "Blocked", string.Empty);
        };

        _webView.NavigationStarting += (_, e) =>
        {
            if (!string.Equals(e.Uri, virtualOrigin, StringComparison.OrdinalIgnoreCase))
                e.Cancel = true;
        };

        _webView.WebMessageReceived += OnWebMessageReceived;
        _webView.ProcessFailed += OnProcessFailed;

        var navDone = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        void Handler(object? s, CoreWebView2NavigationCompletedEventArgs args)
        {
            if (s is CoreWebView2 view) view.NavigationCompleted -= Handler;
            if (args.IsSuccess) navDone.TrySetResult();
            else navDone.TrySetException(new SourceError("CONFIG", "站点运行环境初始化失败"));
        }
        _webView.NavigationCompleted += Handler;
        _webView.Navigate(virtualOrigin);
        await navDone.Task.WaitAsync(ct);

        await _webView.ExecuteScriptAsync(BootstrapJs).WaitAsync(ct);
        await _webView.ExecuteScriptAsync(_runtimeJs).WaitAsync(ct);
    }

    public async Task<ScriptProbeResult> LoadAndProbeAsync(string scriptCode, nint hostHwnd, CancellationToken ct)
    {
        await EnsureWebViewAsync(hostHwnd, ct);
        var evalExpr = $$"""
            (() => {
              Park.__pending = null;
              (0, eval)({{JsonSerializer.Serialize(scriptCode)}});
              const def = Park.__pending;
              return def ? { key: def.key, manifest: Park.manifest(def.key) } : null;
            })()
            """;
        var raw = await _webView!.ExecuteScriptAsync(evalExpr).WaitAsync(ct);
        var node = JsonNode.Parse(raw) as JsonObject
                   ?? throw new SourceError("CONFIG", "脚本没有调用 Park.register");

        var key = node["key"]?.GetValue<string>() ?? string.Empty;
        var manifestObj = node["manifest"] as JsonObject ?? throw new SourceError("CONFIG", "站点清单无效");
        var manifest = SourceManifest.FromJson(manifestObj);
        _manifest = manifest;
        return new ScriptProbeResult(key, manifest);
    }

    public async Task<SourceManifest> LoadAndSetupAsync(string scriptCode, JsonObject state, nint hostHwnd, CancellationToken ct)
    {
        var probed = await LoadAndProbeAsync(scriptCode, hostHwnd, ct);
        _scriptDigest = SHA256.HashData(Encoding.UTF8.GetBytes(scriptCode));
        if (!string.IsNullOrEmpty(_sourceKey) && !string.Equals(probed.Key, _sourceKey, StringComparison.Ordinal))
        {
            throw new SourceError("CONFIG", "脚本注册的标识与安装记录不一致");
        }

        var setupScript = $$"""
            Park.setup({{JsonSerializer.Serialize(_sourceKey)}}, {{state.ToJsonString()}}, { waitForInit: true })
            """;
        // Execute async setup via Promise wrapper into WebMessage or polling helper
        var raw = await EvaluateAsyncPromiseAsync(setupScript, ct);
        if (raw is JsonObject updatedManifest)
            _manifest = SourceManifest.FromJson(updatedManifest);

        _appliedSettings = state["settings"]?.ToJsonString() ?? "{}";
        return _manifest!;
    }

    private string _appliedSettings = "{}";

    internal async Task ApplySettingsAsync(JsonObject settings, CancellationToken ct)
    {
        var json = settings.ToJsonString();
        if (_appliedSettings == json) return;
        await EvaluateAsyncPromiseAsync($"Park.updateSettings({JsonSerializer.Serialize(_sourceKey)}, {json})", ct);
        _appliedSettings = json;
    }

    public async Task<JsonNode?> InvokeMethodAsync(string method, object?[] args, CancellationToken ct, SiteVerification? resume, bool manualVerification, Action<JsonArray>? firstBatch)
    {
        LastUsedUtc = DateTimeOffset.UtcNow;
        var session = _cookies.Session(_sourceKey);
        if (resume != null && resume.Session != session) throw new SourceError("CANCELLED", "已取消");
        using var operation = CancellationTokenSource.CreateLinkedTokenSource(ct, _lifetime.Token, _suspendCts.Token, session);
        operation.Token.ThrowIfCancellationRequested();
        var invocation = Guid.NewGuid().ToString("N");
        var scope = new Invocation(operation.Token, method, resume) {
            FirstBatch = method == "feed" && resume == null ? firstBatch : null,
            ManualVerification = manualVerification && SiteVerification.IsPublicRead(method)
        };
        _invocations.Add(invocation, scope);
        try
        {
            var argsJson = JsonSerializer.Serialize(args);
            string ArgumentIdentity() => Convert.ToHexStringLower(SHA256.HashData(Encoding.UTF8.GetBytes(argsJson)));
            if (resume != null && (!resume.CanResume || !scope.ManualVerification || resume.Source != _sourceKey ||
                resume.Operation != method || _scriptDigest == null || resume.ScriptIdentity != Convert.ToHexStringLower(_scriptDigest) ||
                resume.ArgumentIdentity != ArgumentIdentity() || resume.RequestIdentity == null))
                throw new SourceError("BLOCKED", "访问受限");
            var preview = scope.FirstBatch == null ? "" : $$"""
                , items => window.chrome.webview.postMessage(JSON.stringify({
                  name:'park_first_batch', payload:{invocation:'{{invocation}}', items}
                }))
                """;
            var expr = $"Park.__invokeEncoded({JsonSerializer.Serialize(_sourceKey)}, {JsonSerializer.Serialize(method)}, {argsJson}, {JsonSerializer.Serialize(invocation)}{preview})";
            async Task<JsonNode?> Evaluate()
            {
                var envelope = await EvaluateAsyncPromiseAsync(expr, operation.Token) as JsonObject
                    ?? throw new SourceError("PARSE", "站点返回了无效结果");
                if (envelope["ok"]?.GetValue<bool>() == true)
                {
                    operation.Token.ThrowIfCancellationRequested();
                    if (resume != null && scope.Requests != 1) throw new SourceError("BLOCKED", "访问受限");
                    if (envelope["json"]?.GetValue<string>() is not { } encoded)
                        throw new SourceError("PARSE", "站点返回了无效结果");
                    try { return JsonNode.Parse(encoded); }
                    catch (JsonException) { throw new SourceError("PARSE", "站点返回了无效结果"); }
                }
                using var errDoc = JsonDocument.Parse(envelope["error"]?.ToJsonString() ?? "{}");
                throw SourceError.FromJson(errDoc.RootElement);
            }

            try { return await Evaluate(); }
            // 让调用先结束，聚合搜索的其他站点无需等待用户。仅接受本次真实请求的同源页面。
            catch (SourceError error) when (scope.ManualVerification && !scope.HasSideEffects && resume == null && _scriptDigest != null &&
                scope.Requests == 1 && scope.ReadAddress is {} originalRead && scope.FinalPage is {} finalPage &&
                error.Code is "CONFIRM_REQUIRED" or "CLOUDFLARE" &&
                (scope.Challenge || (scope.SuccessfulPage && Uri.TryCreate(error.Url, UriKind.Absolute, out var gate) &&
                    (gate == finalPage || gate == originalRead) &&
                    AccessChallengeEngine.ParseConfirmation(Manifest.RawManifest["network"] as JsonObject) != null)))
            {
                operation.Token.ThrowIfCancellationRequested();
                throw new SourceError(error.Code, error.RawMessage, error.Params, error.Status, diagnostics: error.Diagnostics)
                {
                    Verification = new SiteVerification(_sourceKey, method, originalRead, scope.ReadMethod!, scope.ConfirmationHome ?? finalPage,
                        scope.UserAgent, !scope.Challenge, session, Convert.ToHexStringLower(_scriptDigest))
                        { BrowserFallback = scope.BrowserFallback, RequestIdentity = scope.RequestIdentity, ArgumentIdentity = ArgumentIdentity() }
                };
            }
        }
        finally
        {
            _invocations.Remove(invocation);
            operation.Cancel();
        }
    }

    private async Task<JsonNode?> EvaluateAsyncPromiseAsync(string promiseExpression, CancellationToken ct)
    {
        var callId = $"__eval_{Guid.NewGuid():N}";
        var tcs = new TaskCompletionSource<JsonNode?>(TaskCreationOptions.RunContinuationsAsynchronously);
        _pendingEvals[callId] = tcs;
        var callIdJson = JsonSerializer.Serialize(callId);
        var script = $$"""
            (() => {
              const post = (payload) => {
                try {
                  window.chrome.webview.postMessage(JSON.stringify({ id: '', name: 'park_eval_done', payload }));
                } catch (err) {
                  window.chrome.webview.postMessage(JSON.stringify({
                    id: '',
                    name: 'park_eval_done',
                    payload: { callId: {{callIdJson}}, ok: false, error: String(err && err.message || err) }
                  }));
                }
              };
              try {
                Promise.resolve({{promiseExpression}}).then(
                  v => post({ callId: {{callIdJson}}, ok: true, value: v ?? null }),
                  e => post({ callId: {{callIdJson}}, ok: false, error: String(e && e.message || e) })
                );
              } catch (e) {
                post({ callId: {{callIdJson}}, ok: false, error: String(e && e.message || e) });
              }
            })()
            """;
        try
        {
            await _webView!.ExecuteScriptAsync(script).WaitAsync(ct);
            return await tcs.Task.WaitAsync(ct);
        }
        finally
        {
            _pendingEvals.TryRemove(callId, out _);
        }
    }

    private void OnWebMessageReceived(object? sender, CoreWebView2WebMessageReceivedEventArgs args)
    {
        if (sender is not CoreWebView2 wv) return;
        var json = args.TryGetWebMessageAsString();
        if (string.IsNullOrEmpty(json)) return;

        var task = HandleBridgeMessageAsync(wv, json);
        _bridgeTasks[task] = 0;
        _ = task.ContinueWith(t => _bridgeTasks.TryRemove(t, out _), TaskScheduler.Default);
    }

    private async Task HandleBridgeMessageAsync(CoreWebView2 sender, string rawJson)
    {
        using var doc = JsonDocument.Parse(rawJson);
        var root = doc.RootElement;
        var id = root.TryGetProperty("id", out var idEl) ? idEl.GetString() ?? string.Empty : string.Empty;
        var name = root.GetProperty("name").GetString() ?? string.Empty;
        var payload = root.TryGetProperty("payload", out var pEl) ? pEl : default;

        if (name == "park_first_batch")
        {
            if (!_disposed && !_sandboxed && rawJson.Length <= 1_048_576 &&
                payload.ValueKind == JsonValueKind.Object &&
                payload.TryGetProperty("invocation", out var call) && call.ValueKind == JsonValueKind.String &&
                _invocations.TryGetValue(call.GetString()!, out var scope) && !scope.Token.IsCancellationRequested &&
                scope.FirstBatch is { } show && payload.TryGetProperty("items", out var items) &&
                items.ValueKind == JsonValueKind.Array && items.GetArrayLength() is > 0 and <= 100)
            {
                scope.FirstBatch = null;
                show(items.Deserialize<JsonArray>()!);
            }
            return;
        }

        if (name == "park_log")
        {
            if (payload.ValueKind == JsonValueKind.Object &&
                payload.TryGetProperty("message", out var msgObj) &&
                msgObj.ValueKind == JsonValueKind.Object)
            {
                var dict = new Dictionary<string, object?>(StringComparer.Ordinal)
                {
                    ["event"] = "plugin",
                    ["site"] = string.IsNullOrEmpty(_sourceKey) ? "probe" : _sourceKey,
                };
                foreach (var p in msgObj.EnumerateObject())
                    if (DiagnosticsSanitizer.IsPluginField(p.Name) &&
                        p.Value.ValueKind is JsonValueKind.String or JsonValueKind.Number)
                        dict[p.Name] = p.Value.ToString();
                AppLog.Instance.Record(dict);
            }
            return;
        }

        if (name == "park_eval_done")
        {
            if (payload.ValueKind == JsonValueKind.Object &&
                payload.TryGetProperty("callId", out var callIdEl) &&
                callIdEl.GetString() is { } evalId &&
                _pendingEvals.TryRemove(evalId, out var evalTcs))
            {
                var ok = payload.TryGetProperty("ok", out var okEl) && okEl.ValueKind == JsonValueKind.True;
                if (ok)
                {
                    JsonNode? valueNode = payload.TryGetProperty("value", out var valEl) &&
                        valEl.ValueKind is not (JsonValueKind.Null or JsonValueKind.Undefined)
                        ? valEl.Deserialize<JsonNode>()
                        : null;
                    evalTcs.TrySetResult(valueNode);
                }
                else
                {
                    var msg = payload.TryGetProperty("error", out var errEl) && errEl.ValueKind == JsonValueKind.String
                        ? errEl.GetString()
                        : null;
                    evalTcs.TrySetException(new SourceError("PARSE", string.IsNullOrEmpty(msg) ? "站点调用失败" : msg));
                }
            }
            return;
        }

        if (string.IsNullOrEmpty(id)) return;

        try
        {
            if (_disposed) throw new SourceError("CONFIG", "站点运行环境已关闭");
            if (_sandboxed) throw new SourceError("CONFIG", "安装前预览时不允许访问网络与存储");

            object? result = name switch
            {
                "park_sleep" => await SleepAsync(payload),
                "park_crypto" => CryptoBridge.Invoke(
                    payload.GetProperty("op").GetString() ?? string.Empty,
                    payload.TryGetProperty("args", out var ca) ? ca : default),
                "park_cookies" => await HandleCookiesAsync(payload),
                "park_persist" => await HandlePersistAsync(payload),
                "park_request" or "park_chat_request" => await HandleHttpAsync(payload, name == "park_chat_request"),
                _ => throw new SourceError("UNSUPPORTED", $"Unknown bridge handler {name}"),
            };

            var reply = JsonSerializer.Serialize(new { id, __value = result });
            TryPostMessage(sender, reply);
        }
        catch (SourceError se)
        {
            var errReply = JsonSerializer.Serialize(new
            {
                id,
                __error = new
                {
                    code = se.Code,
                    message = se.RawMessage,
                    @params = se.Params,
                    status = se.Status,
                    url = se.Url,
                    diagnostics = se.Diagnostics,
                },
            });
            TryPostMessage(sender, errReply);
        }
        catch (Exception ex)
        {
            var storage = name == "park_persist" || ex is Park.Native.Bindings.StorageException;
            var errReply = JsonSerializer.Serialize(new
            {
                id,
                __error = new
                {
                    code = storage ? "STORAGE" : "NETWORK",
                    message = storage ? Park.Core.Localization.L.Tr("无法打开本地数据。请检查磁盘空间和数据目录的读写权限，再重试。")
                        : Park.Core.Localization.L.Tr("站点加载失败，请重试"),
                },
            });
            TryPostMessage(sender, errReply);
        }
    }

    private void TryPostMessage(CoreWebView2 sender, string json)
    {
        if (_disposed || _webView is null) return;
        try { sender.PostWebMessageAsJson(json); } catch { }
    }

    // 只保留请求摘要。浏览器回退可改变传输方式，不得改变目标、正文、头或响应格式。
    private static string ReadIdentity(JsonElement payload)
    {
        var request = payload.EnumerateObject()
            .Where(p => p.Name is not ("invocation" or "mode" or "timeout"))
            .OrderBy(p => p.Name, StringComparer.Ordinal)
            .Select(p => new { p.Name, p.Value });
        return Convert.ToHexStringLower(SHA256.HashData(JsonSerializer.SerializeToUtf8Bytes(request)));
    }

    private Invocation? FindInvocation(JsonElement payload)
    {
        Invocation? scope = null;
        if (payload.TryGetProperty("invocation", out var id) &&
            (id.ValueKind != JsonValueKind.String || !_invocations.TryGetValue(id.GetString()!, out scope)))
            throw new SourceError("CANCELLED", "请求已取消");
        if (scope == null && _invocations.Values.Any(active => active.Replaying))
            throw new SourceError("BLOCKED", "访问受限");
        scope?.Token.ThrowIfCancellationRequested();
        return scope;
    }

    private async Task<object?> HandleHttpAsync(JsonElement payload, bool chat)
    {
        var domains = _manifest?.Domains ?? [];
        var mode = _manifest?.NetworkMode ?? "auto";
        var scope = FindInvocation(payload);
        if (chat) scope?.MarkSideEffect();
        using var fallbackCts = scope is null ? CancellationTokenSource.CreateLinkedTokenSource(_lifetime.Token, _suspendCts.Token) : null;
        var cancellation = scope?.Token ?? fallbackCts!.Token;
        cancellation.ThrowIfCancellationRequested();
        Uri? originalRead = null, browserTarget = null;
        if (scope != null)
        {
            var method = payload.TryGetProperty("method", out var verb) ? verb.GetString()?.ToUpperInvariant() : "GET";
            var readOnly = method is "GET" or "HEAD" && !new[] { "body", "json", "form", "multipart", "bodyBase64", "connectAddress" }
                .Any(k => payload.TryGetProperty(k, out var value) && value.ValueKind != JsonValueKind.Null);
            Uri.TryCreate(payload.GetProperty("url").GetString(), UriKind.Absolute, out var address);
            // 共享运行时把连接失败或 403/429 的同一请求再交给浏览器，仍属于原来的读取。
            var identity = readOnly && scope.ManualVerification ? ReadIdentity(payload) : null;
            var fallback = scope.AwaitingBrowserFallback && scope.Requests == 1 && identity != null &&
                scope.RequestIdentity == identity && address != null && BrowserRead.IsPublicPage(Manifest, address, payload);
            scope.AwaitingBrowserFallback = false;
            if (fallback) scope.BrowserFallback = true;
            else scope.Requests++;
            if (scope.Resume is { } verified &&
                (verified.RequestIdentity != identity ||
                 !verified.TryBeginReplay(_sourceKey, scope.Operation, method, address, scope.Requests, readOnly)))
                throw new SourceError("BLOCKED", "访问受限");
            if (readOnly) browserTarget = address;
            scope.ReadMethod = method;
            if (!scope.Replaying)
            {
                originalRead = readOnly ? address : null;
                scope.RequestIdentity = identity;
            }
        }
        // 浏览入口的辅助查询也遵循站点的公开页面传输声明，不授予验证后重放权限。
        var publicRead = scope is { HasSideEffects: false } && (SiteVerification.IsPublicRead(scope.Operation) ||
            scope.Operation is "filterOptions" or "searchSuggestions") &&
            browserTarget != null && _http.SiteRequestHeaders?.Invoke(_sourceKey).Count is not > 0;
        var inspect = publicRead && scope is { ManualVerification: true, Requests: 1 } &&
            AppSettings.Instance.AdultConfirmed;
        var gate = inspect ? AccessChallengeEngine.ParseConfirmation(Manifest.RawManifest["network"] as JsonObject) : null;
        async Task<bool> NeedsConfirmationAsync(ParkHttpResponse page, CoreWebView2CookieManager? manager, CancellationToken token)
        {
            if (gate == null || page.CrossedOrigin || page.Status != 200 || page.Body.Length > 2 * 1024 * 1024 ||
                !BrowserRead.IsSameOrigin(browserTarget!, page.FinalUrl) ||
                page.Headers.GetValueOrDefault("content-type")?.StartsWith("text/html", StringComparison.OrdinalIgnoreCase) != true)
                return false;
            bool cookiesReady;
            if (manager == null)
            {
                var active = _cookies.GetCookies(_sourceKey, new Uri(page.FinalUrl));
                cookiesReady = gate.RequiredCookies.All(name => !string.IsNullOrEmpty(active.GetValueOrDefault(name)));
            }
            else
            {
                var active = await manager.GetCookiesAsync(page.FinalUrl).WaitAsync(token);
                cookiesReady = gate.RequiredCookies.All(name => active.Any(c => c.Name == name && c.Value.Length > 0));
            }
            var args = JsonSerializer.Serialize(new { html = page.Body, selector = gate.Selector, ready = gate.ReadySelector, cookiesReady });
            // 离线 DOM 只判断声明的选择器。插件沙箱禁止加载页面资源，原站脚本不运行。
            var result = await _webView!.ExecuteScriptAsync($"({DeclaredGateScript})({args})").WaitAsync(token);
            return result == "true";
        }
        bool browserGate = false;
        async Task<bool> PendingGateAsync(ParkHttpResponse page, CoreWebView2CookieManager manager, CancellationToken token) =>
            browserGate = await NeedsConfirmationAsync(page, manager, token);
        Task<ParkHttpResponse> ReadPageAsync(Uri target, bool follow = false, AgeGateRule? passive = null)
        {
            var timeout = payload.TryGetProperty("timeout", out var ms) && ms.TryGetInt32(out int value)
                ? Math.Clamp(value, 1000, 120_000) : 20_000;
            browserGate = false;
            var document = payload.TryGetProperty("document", out var flag) && flag.ValueKind == JsonValueKind.True;
            return BrowserRead.GetAsync(_env, _controller!.ParentWindow, _cookies, Manifest, target, timeout, null, cancellation, follow,
                document, payload.TryGetProperty("method", out var verb) &&
                    string.Equals(verb.GetString(), "HEAD", StringComparison.OrdinalIgnoreCase), PendingGateAsync, passive,
                allowChallenge: inspect && scope is { Replaying: false, Resume: null, ReadMethod: "GET" });
        }
        ParkHttpResponse resp;
        if (scope is { Operation: "reverseSearch", ReadMethod: "GET" } && !chat &&
            browserTarget != null && Manifest.Capabilities.ReverseSearch &&
            payload.TryGetProperty("document", out var documentFlag) && documentFlag.ValueKind == JsonValueKind.True &&
            BrowserRead.IsPublicPage(Manifest, browserTarget, payload) &&
            _http.SiteRequestHeaders?.Invoke(_sourceKey).Count is not > 0)
        {
            var spec = new JsonObject { ["url"] = browserTarget.AbsoluteUri };
            if (payload.TryGetProperty("resultSelector", out var selector) && selector.ValueKind == JsonValueKind.String)
                spec["resultSelector"] = selector.GetString();
            using var limit = CancellationTokenSource.CreateLinkedTokenSource(cancellation);
            limit.CancelAfter(payload.TryGetProperty("timeout", out var timeout) && timeout.TryGetInt32(out var ms)
                ? Math.Clamp(ms, 1000, 120_000) : 20_000);
            var page = await ReverseBrowser.ReadAsync(_env, _controller!.ParentWindow, Manifest, spec, null, limit.Token, _cookies);
            return new { status = 200, headers = new Dictionary<string, string> { ["content-type"] = "text/html" },
                body = page["html"]!.GetValue<string>(), url = page["url"]!.GetValue<string>() };
        }
        if (scope?.Resume?.BrowserFallback == true)
        {
            // 保留验证时的浏览器身份。声明或请求已变化时禁止改走另一种传输。
            if (!publicRead || !BrowserRead.AllowsFallback(Manifest, browserTarget!, payload))
                throw new SourceError("BLOCKED", "访问受限");
            resp = await ReadPageAsync(browserTarget!, follow: false);
        }
        else if (publicRead && BrowserRead.IsPublicPage(Manifest, browserTarget!, payload))
            resp = await ReadPageAsync(browserTarget!, follow: scope?.Replaying == false);
        else
        {
            var mayFallback = inspect && scope is { Replaying: false } &&
                BrowserRead.AllowsFallback(Manifest, browserTarget!, payload);
            try
            {
                resp = await _http.SendSourceRequestAsync(_sourceKey, domains, mode, payload, cancellation,
                    replay: scope?.Replaying == true);
                if (mayFallback && !resp.CrossedOrigin && resp.Status is 403 or 429 &&
                    BrowserRead.IsSameOrigin(browserTarget!, resp.FinalUrl) && !SiteVerification.IsFirewallBlocked(resp.Status, resp.Body))
                    scope!.AwaitingBrowserFallback = true;
            }
            catch (SourceError error) when (mayFallback && error.Code == "NETWORK" &&
                error.Diagnostics.GetValueOrDefault("reason") == "CONNECTION")
            {
                scope!.AwaitingBrowserFallback = true;
                throw;
            }
        }
        var declaredGate = browserGate || await NeedsConfirmationAsync(resp, null, cancellation);
        var observeBrowserGate = declaredGate && gate is { ReadySelector.Length: > 0 } &&
            BrowserRead.IsPublicPage(Manifest, browserTarget!, payload) &&
            scope?.ReadMethod == "GET";
        if (inspect && scope is { Replaying: false } &&
            (observeBrowserGate || declaredGate && BrowserRead.AllowsFallback(Manifest, browserTarget!, payload) ||
             BrowserRead.AllowsPassiveRead(Manifest, browserTarget!, payload, resp)))
        {
            try
            {
                var passive = declaredGate && gate is { ReadySelector.Length: > 0 } && scope.ReadMethod == "GET" ? gate : null;
                var target = observeBrowserGate && browserGate
                    ? BrowserRead.ConfirmationResource(browserTarget!, resp)
                    : browserTarget!;
                var browser = await ReadPageAsync(target, follow: false, passive: passive);
                if (passive != null || browser.Status is >= 200 and < 300 ||
                    AccessChallengeEngine.IsCloudflareChallenge(browser.Status, browser.Headers, browser.Body) ||
                    SiteVerification.IsFirewallBlocked(browser.Status, browser.Body))
                {
                    resp = browser;
                    scope.BrowserFallback |= !observeBrowserGate;
                    if (passive != null) scope.AwaitingBrowserFallback = false;
                    declaredGate = browserGate;
                }
            }
            catch (SourceError error) when (error.Code == "CONFIRM_REQUIRED")
            {
                // 浏览器暂不可用时保留最初的验证文档，取消则直接退出。
                cancellation.ThrowIfCancellationRequested();
            }
        }
        // 最多恢复一次。再次遇到挑战时直接报告，避免共享运行时对 403 再请求一次。
        if (scope?.Resume != null && (declaredGate || SiteVerification.IsChallenge(resp.Status,
            resp.Headers.GetValueOrDefault("content-type"), resp.Headers.GetValueOrDefault("cf-mitigated"), resp.Body)))
            throw new SourceError("CONFIRM_REQUIRED", "站点验证暂未完成", status: resp.Status);
        if (scope != null && originalRead != null && Uri.TryCreate(resp.FinalUrl, UriKind.Absolute, out var final) &&
            originalRead.GetLeftPart(UriPartial.Authority) == final.GetLeftPart(UriPartial.Authority))
        {
            scope.ReadAddress = originalRead;
            if (scope.ManualVerification && !resp.CrossedOrigin && scope.Requests == 1 &&
                originalRead.Scheme == "https" && originalRead.IsDefaultPort && originalRead.UserInfo.Length == 0 &&
                final.UserInfo.Length == 0 && final.HostNameType == UriHostNameType.Dns &&
                PublicAddressValidator.HostInDomains(final.IdnHost, domains))
            {
                scope.FinalPage = final;
                scope.SuccessfulPage = resp.Status is >= 200 and < 300;
                scope.UserAgent = resp.UserAgent;
                scope.Challenge = SiteVerification.IsChallenge(resp.Status,
                    resp.Headers.GetValueOrDefault("content-type"), resp.Headers.GetValueOrDefault("cf-mitigated"), resp.Body);
                if (scope.Challenge || declaredGate)
                    throw new SourceError("CONFIRM_REQUIRED", "站点验证暂未完成", status: resp.Status, url: resp.FinalUrl);
            }
        }
        else if (scope is { ManualVerification: true, Replaying: false, Requests: 1 } &&
            publicRead && originalRead != null && resp.CrossedOrigin && resp.Status == 200 &&
            resp.Headers.GetValueOrDefault("content-type")?.StartsWith("text/html", StringComparison.OrdinalIgnoreCase) == true &&
            Uri.TryCreate(resp.FinalUrl, UriKind.Absolute, out var landing) &&
            ConfirmationHome(Manifest, originalRead, landing) is { } home)
        {
            // API 跳回声明的主站确认页时，只有插件也识别出确认页才提供主页入口。
            // 不把 API 参数、跳转地址或访问身份传入窗口，不授予重放权限。
            scope.ReadAddress = originalRead;
            scope.FinalPage = landing;
            scope.SuccessfulPage = true;
            scope.ConfirmationHome = home;
        }
        return new
        {
            status = resp.Status,
            headers = resp.Headers,
            body = resp.Body,
            url = resp.FinalUrl,
        };
    }

    private const string DeclaredGateScript = """
        ({html, selector, ready, cookiesReady}) => {
          const doc = new DOMParser().parseFromString(html, 'text/html');
          const gates = Array.from(doc.querySelectorAll(selector));
          return gates.length > 0 && !(ready && doc.querySelector(ready) && cookiesReady &&
            gates.every(el => el.closest('[hidden]') || el.style.display === 'none'));
        }
        """;

    internal static Uri? ConfirmationHome(SourceManifest source, Uri request, Uri landing)
    {
        if (source.NetworkMode != "browser" || source.RawManifest["network"] is not JsonObject network ||
            AccessChallengeEngine.ParseConfirmation(network) == null ||
            !Uri.TryCreate(source.Homepage, UriKind.Absolute, out var home) ||
            home.Scheme != "https" || !home.IsDefaultPort || home.UserInfo.Length != 0 ||
            home.HostNameType != UriHostNameType.Dns ||
            home.AbsoluteUri != home.GetLeftPart(UriPartial.Authority) + "/" ||
            home.GetLeftPart(UriPartial.Authority) != network["origin"]?.ToString() ||
            request.Scheme != "https" || !request.IsDefaultPort || request.UserInfo.Length != 0 ||
            request.HostNameType != UriHostNameType.Dns || request.IdnHost == home.IdnHost ||
            !BrowserRead.IsSameOrigin(home, landing.AbsoluteUri) ||
            !source.Domains.Any(domain => PublicAddressValidator.HostInDomains(request.IdnHost, [domain]) &&
                PublicAddressValidator.HostInDomains(home.IdnHost, [domain]))) return null;
        return home;
    }

    private async Task<object?> HandleCookiesAsync(JsonElement payload)
    {
        var op = payload.GetProperty("op").GetString();
        var args = payload.GetProperty("args");
        var scope = FindInvocation(args);
        if (op is "set" or "clear") scope?.MarkSideEffect();
        var uri = new Uri(args.GetProperty("url").GetString()!);
        if (!PublicAddressValidator.HostInDomains(uri.IdnHost, Manifest.Domains))
            throw new SourceError("BLOCKED", "访问受限");

        switch (op)
        {
            case "get":
                return _cookies.GetCookies(_sourceKey, uri);
            case "set":
            {
                var map = new Dictionary<string, string>(StringComparer.Ordinal);
                if (args.TryGetProperty("cookies", out var cObj) && cObj.ValueKind == JsonValueKind.Object)
                {
                    foreach (var kv in cObj.EnumerateObject())
                        map[kv.Name] = kv.Value.ToString();
                }
                await _cookies.SetCookiesAsync(_sourceKey, uri, map, ct: scope?.Token ?? _lifetime.Token);
                return true;
            }
            case "clear":
                await _cookies.ClearAsync(_sourceKey, uri, scope?.Token ?? _lifetime.Token);
                return true;
            default:
                return null;
        }
    }

    private int _sleepers;

    private async Task<bool> SleepAsync(JsonElement payload)
    {
        // Keep only plugin waits precise. Browser pages and idle profiles retain Chromium throttling.
        if (_sleepers >= 32 || !payload.TryGetProperty("ms", out var delay) ||
            !delay.TryGetInt32(out var ms) || ms is < 1 or > 60_000)
            throw new SourceError("CONFIG", "参数无效");
        using var lifetime = CancellationTokenSource.CreateLinkedTokenSource(_lifetime.Token, _suspendCts.Token);
        _sleepers++;
        try { await Task.Delay(ms, lifetime.Token); return true; }
        finally { _sleepers--; }
    }

    private async Task<object?> HandlePersistAsync(JsonElement payload)
    {
        if (_onPersist is null) return null;
        var flush = payload.TryGetProperty("flush", out var f) && f.ValueKind == JsonValueKind.True;
        var dataNode = payload.TryGetProperty("data", out var d)
            ? d.Deserialize<JsonObject>() ?? []
            : [];
        await _onPersist(_sourceKey, dataNode, flush);
        return null;
    }

    public async Task WaitPendingBridgeCallsAsync(TimeSpan? timeout = null)
    {
        var pending = _bridgeTasks.Keys.ToArray();
        if (pending.Length == 0) return;
        try
        {
            var all = Task.WhenAll(pending);
            if (timeout is { } limit)
                await all.WaitAsync(limit).ConfigureAwait(false);
            else
                await all.ConfigureAwait(false);
        }
        catch
        {
            // Shutdown/eviction must not propagate cancelled or timed-out bridge exceptions.
        }
    }

    public async ValueTask DisposeAsync()
    {
        if (_disposed) return;
        _disposed = true;
        try { _lifetime.Cancel(); } catch (ObjectDisposedException) { }
        CancelPendingForSuspend();
        FailPendingEvals(new SourceError("CANCELLED", "站点运行环境已关闭"));
        try
        {
            await WaitPendingBridgeCallsAsync(TimeSpan.FromSeconds(3));
        }
        finally
        {
            if (_webView is not null)
            {
                _webView.WebMessageReceived -= OnWebMessageReceived;
                _webView.ProcessFailed -= OnProcessFailed;
                _webView = null;
            }
            _controller?.Close();
            _controller = null;
            _lifetime.Dispose();
            _suspendCts.Dispose();
        }
    }
}
