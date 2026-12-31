// 仅为清单声明的公开页面和图片执行同源 GET 或 HEAD。在独立的无痕环境中读取限长响应。
// 明确请求 HTML 时允许加载无脚本主文档，其余请求由本地空白文档使用 fetch 读取。
// 先检查站点授权，再由 UI 线程创建并释放 WebView2，结果回到原有验证和图片处理流程。
using System.Text.Json;
using Microsoft.Web.WebView2.Core;
// 使用插件的域名与网络声明，仅向调用方返回受控的站点错误。
using Park.Core.Models;
// 沿用图片体积上限与图片域声明校验。
using Park.Engine.Images;
// 复用 DNS 校验、分区 Cookie 和公开读取的响应结构。
using Park.Engine.Network;
using Park.Engine.Access;

namespace Park.Engine.Runtime;

public static class BrowserProgress
{
    public static event Action<Guid, string?>? Changed;
    internal static void Report(Guid request, string? stage) => Changed?.Invoke(request, stage);
}

internal static class BrowserRead
{
    // 一屏封面同时加载时限制无痕控制器数量，避免为每张图片同时创建一个浏览器进程。
    private static readonly SemaphoreSlim Slots = new(3, 3);

    // 目录与图片独立授权。只接受运行时显式发起的同源浏览器读取。
    // 跨域 API、账号凭据、指定连接、写操作、专用请求头仍由原网络层处理。
    internal static bool IsPublicPage(SourceManifest source, Uri target, JsonElement request) =>
        AllowsPage(source, target, request, "browser");

    internal static bool AllowsPassiveRead(SourceManifest source, Uri target, JsonElement request, ParkHttpResponse response) =>
        AllowsFallback(source, target, request) && !response.CrossedOrigin && IsSameOrigin(target, response.FinalUrl) &&
        SiteVerification.IsChallenge(response.Status, response.Headers.GetValueOrDefault("content-type"),
            response.Headers.GetValueOrDefault("cf-mitigated"), response.Body);

    internal static bool AllowsFallback(SourceManifest source, Uri target, JsonElement request) =>
        source.NetworkMode == "auto" && AllowsPage(source, target, request, "native");

    private static bool AllowsPage(SourceManifest source, Uri target, JsonElement request, string transport) =>
        source.NetworkMode is "auto" or "browser" &&
        target.Scheme == "https" && target.IsDefaultPort && target.HostNameType == UriHostNameType.Dns &&
        target.UserInfo.Length == 0 && target.Fragment.Length == 0 &&
        PublicAddressValidator.HostInDomains(target.IdnHost, source.Domains) &&
        AllowsPageOrigin(source, target, request) &&
        request.TryGetProperty("origin", out var origin) && origin.GetString() == target.GetLeftPart(UriPartial.Authority) &&
        request.TryGetProperty("mode", out var mode) && mode.GetString() == transport &&
        (!request.TryGetProperty("method", out var method) ||
            method.ValueKind == JsonValueKind.String && (string.Equals(method.GetString(), "GET", StringComparison.OrdinalIgnoreCase) ||
                string.Equals(method.GetString(), "HEAD", StringComparison.OrdinalIgnoreCase) &&
                (!request.TryGetProperty("document", out var document) || document.ValueKind != JsonValueKind.True))) &&
        !request.EnumerateObject().Any(p => p.Value.ValueKind != JsonValueKind.Null &&
            p.Name is "body" or "bodyBase64" or "multipart" or "json" or "form" or "connectAddress") &&
        (!request.TryGetProperty("headers", out var headers) ||
            headers.ValueKind == JsonValueKind.Object && !headers.EnumerateObject().Any()) &&
        (!request.TryGetProperty("followRedirects", out var redirects) || redirects.ValueKind == JsonValueKind.True) &&
        (!request.TryGetProperty("responseType", out var type) || type.GetString() == "text");

    private static bool AllowsPageOrigin(SourceManifest source, Uri target, JsonElement request)
    {
        if (source.RawManifest["network"]?["origin"]?.ToString() is not { Length: > 0 } declared)
            return source.NetworkMode == "auto";
        if (declared == target.GetLeftPart(UriPartial.Authority)) return true;

        // 主站不可用时，允许插件在明确声明的备用域名上独立读取公开文档。
        // 请求 origin 仍须与目标完全一致，不能从主站跨域导航或沿用其会话。
        return source.NetworkMode == "browser" &&
            request.TryGetProperty("document", out var document) && document.ValueKind == JsonValueKind.True &&
            source.Domains.Contains(target.IdnHost, StringComparer.OrdinalIgnoreCase) &&
            Uri.TryCreate(declared, UriKind.Absolute, out var primary) &&
            primary.Scheme == "https" && primary.IsDefaultPort && primary.UserInfo.Length == 0 &&
            primary.GetLeftPart(UriPartial.Authority) == declared &&
            PublicAddressValidator.HostInDomains(primary.IdnHost, source.Domains);
    }

    // 外部图片域永远不使用源站 Cookie。只在请求与声明完全同源时复制当前站点可用的条目。
    public static async Task<ParkHttpResponse> GetAsync(CoreWebView2Environment env, nint parent,
        SourceCookieStore cookies, SourceManifest source, Uri target, int timeoutMs,
        IReadOnlyDictionary<string, string>? imageHeaders, CancellationToken ct, bool followPageRedirects = false,
        bool readDocument = false, bool head = false,
        Func<ParkHttpResponse, CoreWebView2CookieManager, CancellationToken, Task<bool>>? pendingGate = null, AgeGateRule? passive = null, bool allowChallenge = false)
    {
        using var session = CancellationTokenSource.CreateLinkedTokenSource(ct, cookies.Session(source.Key));
        if (passive != null)
        {
            if (imageHeaders != null || head || followPageRedirects) throw new SourceError("BLOCKED", "访问受限");
            var budget = Math.Min(45_000, timeoutMs + (passive.IsMultiStage ? 24_000 : 18_000));
            await RunAsync(passive, budget);
            session.Token.ThrowIfCancellationRequested();
        }
        // Release the observation controller and slot before a single exact read in a fresh profile.
        return await RunAsync(null, timeoutMs) ?? throw new SourceError("NETWORK", "网络请求失败");

        Task<ParkHttpResponse?> RunAsync(AgeGateRule? gate, int budget) =>
            RunControllerAsync(env, parent, cookies, source, target, budget, imageHeaders, session.Token,
                followPageRedirects, readDocument, head, pendingGate, gate, allowChallenge && passive == null);
    }

    private static async Task<ParkHttpResponse?> RunControllerAsync(CoreWebView2Environment env, nint parent,
        SourceCookieStore cookies, SourceManifest source, Uri target, int timeoutMs,
        IReadOnlyDictionary<string, string>? imageHeaders, CancellationToken session, bool followPageRedirects,
        bool readDocument, bool head,
        Func<ParkHttpResponse, CoreWebView2CookieManager, CancellationToken, Task<bool>>? pendingGate, AgeGateRule? passive, bool allowChallenge)
    {
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(session);
        if (imageHeaders == null) timeout.CancelAfter(allowChallenge ? Math.Min(45_000, timeoutMs + 25_000) : timeoutMs);
        var token = timeout.Token;
        CoreWebView2Controller? controller = null;
        CoreWebView2CompositionController? compositionController = null;
        bool entered = false;
        var progress = Guid.Empty;
        void Report(string stage)
        {
            if (progress == Guid.Empty) progress = Guid.NewGuid();
            BrowserProgress.Report(progress, stage);
        }
        try
        {
            var image = imageHeaders != null;
            if (head && (image || readDocument) || parent == 0 || target.Scheme != "https" || !target.IsDefaultPort || target.UserInfo.Length != 0 ||
                target.HostNameType != UriHostNameType.Dns || (image && !ImagePipeline.AllowsBrowserImage(source, target)))
                throw new SourceError("CONFIG", "无效的请求地址");
            var site = PublicAddressValidator.HostInDomains(target.IdnHost, source.Domains);
            if (!site && !image) throw new SourceError("BLOCKED", "访问受限");
            await Slots.WaitAsync(token);
            entered = true;
            // 整屏封面可能分多批进入。排队时响应调用方和会话取消，单图超时从实际读取开始。
            if (image) timeout.CancelAfter(timeoutMs);
            await PublicAddressValidator.ResolveValidatedAddressesAsync(target.IdnHost, allowFakeIp: true, token);
            var options = env.CreateCoreWebView2ControllerOptions();
            options.ProfileName = "read_" + Guid.NewGuid().ToString("N");
            options.IsInPrivateModeEnabled = true;
            if (allowChallenge && site && !image && !head)
            {
                compositionController = await PrivateBrowser.CreateCompositionAsync(env, parent, options, token);
                controller = compositionController;
                // Keep a real composition surface. The host window itself is moved off-screen,
                // while a non-negative local bounds rectangle is required for hit testing.
                controller.Bounds = new System.Drawing.Rectangle(0, 0, 1024, 768);
                controller.IsVisible = true;
            }
            else
            {
                controller = await PrivateBrowser.CreateAsync(env, parent, options, token);
                controller.Bounds = passive == null ? System.Drawing.Rectangle.Empty : new System.Drawing.Rectangle(-1024, -768, 1024, 768);
                controller.IsVisible = passive != null;
            }
            token.ThrowIfCancellationRequested();
            var web = controller.CoreWebView2;
            if (!web.Profile.IsInPrivateModeEnabled || web.Profile.ProfileName != options.ProfileName)
                throw new SourceError("CONFIG", "站点运行环境初始化失败");

            web.Settings.AreHostObjectsAllowed = false;
            web.Settings.AreDevToolsEnabled = false;
            web.Settings.IsGeneralAutofillEnabled = false;
            web.Settings.IsPasswordAutosaveEnabled = false;
            web.PermissionRequested += (_, e) => e.State = CoreWebView2PermissionState.Deny;
            web.NewWindowRequested += (_, e) => e.Handled = true;
            web.DownloadStarting += (_, e) => e.Cancel = true;
            web.BasicAuthenticationRequested += (_, e) => e.Cancel = true;
            web.ServerCertificateErrorDetected += (_, e) => e.Action = CoreWebView2ServerCertificateErrorAction.Cancel;
            var initial = site ? cookies.VerificationCookies(source.Key, target, source.Domains) : [];
            var browserCookies = await BrowserCookieSession.StartAsync(web.CookieManager, initial, token);
            async Task<ParkHttpResponse> FinishAsync(ParkHttpResponse response)
            {
                token.ThrowIfCancellationRequested();
                // 仅同步成功的站内公开读取。图片和临时验证页面不能修改分区。
                if (site && !image && response.Status is >= 200 and < 300 &&
                    IsSameOrigin(target, response.FinalUrl) &&
                    !SiteVerification.IsChallenge(response.Status, response.Headers.GetValueOrDefault("content-type"),
                        response.Headers.GetValueOrDefault("cf-mitigated"), response.Body) &&
                    (pendingGate == null || !await pendingGate(response, web.CookieManager, token)))
                {
                    var after = await browserCookies.SnapshotAsync(token);
                    await cookies.CompleteVerificationAsync(source.Key, target, source.Domains, initial, after, token);
                }
                token.ThrowIfCancellationRequested();
                return response;
            }
            if (passive != null)
            {
                Report("正在处理站点确认");
                await ObserveDocumentAsync(web, env, target, passive, source.Domains, token);
                var address = web.Source;
                using var stable = CancellationTokenSource.CreateLinkedTokenSource(token);
                void CancelNavigation(object? sender, CoreWebView2NavigationStartingEventArgs args)
                {
                    args.Cancel = true;
                    stable.Cancel();
                }
                web.NavigationStarting += CancelNavigation;
                try
                {
                    var after = await browserCookies.SnapshotAsync(stable.Token);
                    if (web.Source != address || !IsSameOrigin(target, address) ||
                        !await AccessChallengeEngine.HasRequiredCookiesAsync(web, target.AbsoluteUri, passive.RequiredCookies, stable.Token))
                        throw new SourceError("CONFIRM_REQUIRED", "站点验证暂未完成");
                    await cookies.CompleteVerificationAsync(source.Key, target, source.Domains, initial, after, stable.Token);
                    stable.Token.ThrowIfCancellationRequested();
                }
                catch (OperationCanceledException) when (!token.IsCancellationRequested)
                {
                    throw new SourceError("CONFIRM_REQUIRED", "站点验证暂未完成");
                }
                finally { web.NavigationStarting -= CancelNavigation; }
                return null;
            }
            ParkHttpResponse? firstDocument = null;
            if (readDocument && site && !image)
            {
                firstDocument = await ReadDocumentAsync(web, env, target, followPageRedirects, token);
                if (!allowChallenge || firstDocument.FinalUrl != target.AbsoluteUri || !AccessChallengeEngine.IsCloudflareChallenge(firstDocument.Status, firstDocument.Headers, firstDocument.Body))
                    return await FinishAsync(firstDocument);
                web.Settings.IsScriptEnabled = true;
            }
            // 只有本地文档发起一次 fetch。首次页面读取允许同源跳转，图片和验证重读禁止跳转。
            var document = target.GetLeftPart(UriPartial.Authority) + "/.park-read";
            var follow = followPageRedirects && !image;
            int sent = 0;
            var recovering = false;
            var reading = false;
            var recovery = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
            var challengeLoaded = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
            ulong? navigation = null;
            int navigations = 0;
            bool loaded = false;
            Task<ParkHttpResponse>? recoveredDocument = null;
            web.NavigationStarting += (_, e) =>
            {
                if (!recovering)
                {
                    e.Cancel = e.Uri != document;
                    return;
                }
                loaded = false;
                recoveredDocument = null;
                if (token.IsCancellationRequested || e.Uri != target.AbsoluteUri || ++navigations > 5)
                {
                    e.Cancel = true;
                    recovery.TrySetResult(false);
                    return;
                }
                navigation = e.NavigationId;
            };
            web.FrameNavigationStarting += (_, e) => e.Cancel = !recovering || !ChallengeOrigin(e.Uri);
            web.AddWebResourceRequestedFilter("*", CoreWebView2WebResourceContext.All, CoreWebView2WebResourceRequestSourceKinds.All);
            web.WebResourceRequested += (_, e) =>
            {
                if (recovering)
                {
                    var url = e.Request.Uri;
                    var provider = ChallengeOrigin(url);
                    var same = IsSameOrigin(target, url);
                    var challengePath = same && new Uri(url).AbsolutePath.StartsWith("/cdn-cgi/challenge-platform/", StringComparison.Ordinal);
                    if (!token.IsCancellationRequested && (provider || same) &&
                        (e.Request.Method == "GET" || e.Request.Method == "POST" && (provider || challengePath))) return;
                    e.Response = env.CreateWebResourceResponse(Stream.Null, 403, "Forbidden", "");
                    return;
                }
                if (e.ResourceContext == CoreWebView2WebResourceContext.Document && e.Request.Uri == document)
                {
                    e.Response = env.CreateWebResourceResponse(new MemoryStream("<!doctype html><title></title>"u8.ToArray()),
                        200, "OK", "Content-Type: text/html\r\nContent-Security-Policy: default-src 'none'; connect-src 'self'");
                    return;
                }
                if (reading && !token.IsCancellationRequested &&
                    e.Request.Method == (head ? "HEAD" : "GET") &&
                    (sent == 0 ? e.Request.Uri == target.AbsoluteUri :
                        follow && sent <= 5 && e.ResourceContext is CoreWebView2WebResourceContext.Fetch or CoreWebView2WebResourceContext.XmlHttpRequest &&
                        IsSameOrigin(target, e.Request.Uri)))
                {
                    sent++;
                    if (imageHeaders != null)
                        foreach (var (name, value) in imageHeaders)
                            if (name is "referer" or "origin" or "accept" or "accept-language" or "user-agent")
                                e.Request.Headers.SetHeader(name, value);
                    return;
                }
                e.Response = env.CreateWebResourceResponse(Stream.Null, 403, "Forbidden", "");
            };
            if (firstDocument != null)
            {
                web.WebResourceResponseReceived += (_, e) =>
                {
                    if (recovering && navigation != null && e.Request.Method == "GET" &&
                        e.Request.Uri == target.AbsoluteUri && e.Response.StatusCode == 200)
                        recoveredDocument ??= DocumentResponseAsync(web, e, target.AbsoluteUri, token);
                };
            }
            var ready = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
            var result = new TaskCompletionSource<string>(TaskCreationOptions.RunContinuationsAsynchronously);
            web.NavigationCompleted += (_, e) =>
            {
                if (recovering)
                {
                    if (navigation != e.NavigationId) return;
                    if (web.Source == target.AbsoluteUri && e.HttpStatusCode is 403 or 429 or 503)
                        challengeLoaded.TrySetResult(true);
                    loaded = e.IsSuccess && e.HttpStatusCode == 200 && web.Source == target.AbsoluteUri;
                    if (loaded || e.HttpStatusCode is not (403 or 429 or 503)) recovery.TrySetResult(loaded);
                }
                else ready.TrySetResult(e.IsSuccess && web.Source == document);
            };
            web.WebMessageReceived += (_, e) =>
            {
                if (reading && e.Source == document && web.Source == document)
                    result.TrySetResult(e.WebMessageAsJson);
            };
            async Task<ParkHttpResponse> ReadOnceAsync()
            {
                web.Navigate(document);
                if (!await ready.Task.WaitAsync(token)) throw new SourceError("NETWORK", "网络请求失败");
                var args = JsonSerializer.Serialize(new
                {
                    url = target.AbsoluteUri, site, image, head, follow, limit = image ? ImagePipeline.MaxImageBytes : 24 * 1024 * 1024
                });
                reading = true;
                await web.ExecuteScriptAsync($"({ReadScript})({args})").WaitAsync(token);
                using var json = JsonDocument.Parse(await result.Task.WaitAsync(token));
                reading = false;
                var data = json.RootElement;
                if (data.TryGetProperty("oversized", out _)) throw new SourceError("BLOCKED", "响应体积超过安全上限");
                if (sent == 0 || !data.TryGetProperty("status", out var status)) throw new SourceError("NETWORK", "网络请求失败");
                var final = follow ? data.GetProperty("url").GetString() : target.AbsoluteUri;
                if (!IsSameOrigin(target, final)) throw new SourceError("BLOCKED", "访问受限");
                var headers = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase)
                {
                    ["content-type"] = data.GetProperty("type").GetString() ?? "",
                    ["cf-mitigated"] = data.GetProperty("challenge").GetString() ?? ""
                };
                return new ParkHttpResponse(status.GetInt32(), headers, data.GetProperty("body").GetString() ?? "", final!)
                {
                    UserAgent = web.Settings.UserAgent
                };
            }

            var response = firstDocument ?? await ReadOnceAsync();
            if (allowChallenge && site && !image && !head && response.FinalUrl == target.AbsoluteUri &&
                !SiteVerification.IsFirewallBlocked(response.Status, response.Body) &&
                AccessChallengeEngine.IsCloudflareChallenge(response.Status, response.Headers, response.Body))
            {
                Report("正在自动处理人机验证");
                // 保留原始验证响应，等待超时或再次遇到验证时仍可打开原站。
                web.Settings.IsWebMessageEnabled = false;
                web.Settings.AreDefaultScriptDialogsEnabled = false;
                web.IsMuted = true;
                controller.Bounds = new System.Drawing.Rectangle(0, 0, 1024, 768);
                controller.IsVisible = true;
                using var wait = CancellationTokenSource.CreateLinkedTokenSource(token);
                wait.CancelAfter(TimeSpan.FromSeconds(22));
                bool Current() => loaded && !token.IsCancellationRequested && web.Source == target.AbsoluteUri;
                try
                {
                    await PublicAddressValidator.ResolveValidatedAddressesAsync("challenges.cloudflare.com", allowFakeIp: true, wait.Token);
                    recovering = true;
                    web.Navigate(target.AbsoluteUri);
                    if (compositionController != null)
                    {
                        await challengeLoaded.Task.WaitAsync(wait.Token);
                        if (!await AccessChallengeEngine.TrySolveTurnstileOffscreenAsync(
                                compositionController, target.AbsoluteUri, 1024, 768, wait.Token))
                            return response;
                    }
                    if (!await recovery.Task.WaitAsync(wait.Token) || !Current() ||
                        !await AccessChallengeEngine.IsStablePageAsync(web, null, source.Domains, Current, wait.Token) || !Current())
                        return response;
                }
                catch (OperationCanceledException) when (!session.IsCancellationRequested) { return response; }
                if (firstDocument != null)
                {
                    // 直接取本次原地址导航的真实 HTML 响应，不再以 fetch 重发文档请求。
                    if (recoveredDocument == null) return response;
                    var page = await recoveredDocument.WaitAsync(token);
                    if (!Current() || string.IsNullOrWhiteSpace(page.Body)) return response;
                    recovering = false;
                    return await FinishAsync(page);
                }
                recovering = false;
                follow = false;
                ready = new(TaskCreationOptions.RunContinuationsAsynchronously);
                result = new(TaskCreationOptions.RunContinuationsAsynchronously);
                sent = 0;
                web.Settings.IsWebMessageEnabled = true;
                Report("正在重新请求内容");
                response = await ReadOnceAsync();
            }
            return await FinishAsync(response);
        }
        catch (Exception error) when (error is TimeoutException || error is OperationCanceledException && !session.IsCancellationRequested)
        {
            throw new SourceError("TIMEOUT", "网络请求超时");
        }
        finally
        {
            if (progress != Guid.Empty) BrowserProgress.Report(progress, null);
            try { controller?.Close(); }
            finally { if (entered) Slots.Release(); }
        }
    }

    // Only the first browser GET can pin the resource it already fetched. Do not take a
    // URL from confirmation navigation, replace query parameters or follow a new redirect.
    internal static Uri ConfirmationResource(Uri original, ParkHttpResponse first)
    {
        if (first.Status != 200 || first.CrossedOrigin || original.Query.Length != 0 ||
            !IsSameOrigin(original, first.FinalUrl)) return original;
        var resource = new Uri(first.FinalUrl);
        if (resource.Query.Length != 0 || resource.Fragment.Length != 0 ||
            !resource.AbsolutePath.EndsWith(original.AbsolutePath, StringComparison.Ordinal)) return original;
        var prefix = resource.AbsolutePath[..^original.AbsolutePath.Length];
        return prefix.Length == 3 && prefix[0] == '/' && char.IsAsciiLetterLower(prefix[1]) &&
            char.IsAsciiLetterLower(prefix[2]) ? resource : original;
    }

    private static bool ChallengeOrigin(string address) =>
        Uri.TryCreate(address, UriKind.Absolute, out var uri) && uri.Scheme == "https" &&
        uri.UserInfo.Length == 0 && uri.IsDefaultPort && uri.IdnHost == "challenges.cloudflare.com";

    internal static bool IsSameOrigin(Uri target, string? address) =>
        Uri.TryCreate(address, UriKind.Absolute, out var next) && next.Scheme == "https" && next.IsDefaultPort &&
        next.UserInfo.Length == 0 && next.IdnHost == target.IdnHost && next.HostNameType == UriHostNameType.Dns;

    // 只允许确认层的同源脚本和样式。内置声明的按钮可以在当前页更新状态，
    // 或访问一次已核对的同源链接并返回原址。禁止子框架、接口调用、POST 和宿主桥。
    private static async Task ObserveDocumentAsync(CoreWebView2 web, CoreWebView2Environment env,
        Uri target, AgeGateRule gate, IReadOnlyList<string> domains, CancellationToken token)
    {
        web.Settings.IsWebMessageEnabled = false;
        web.Settings.IsBuiltInErrorPageEnabled = false;
        web.Settings.AreDefaultScriptDialogsEnabled = false;
        web.IsMuted = true;
        var loaded = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        ulong? navigation = null;
        bool requested = false, invalid = false;
        SourceError? failure = null;
        var address = target.AbsoluteUri;
        var expected = address;
        bool complete = false;
        var redirects = 0;
        bool Current() => !invalid && !token.IsCancellationRequested && web.Source == expected;
        web.NavigationStarting += (_, e) =>
        {
            var allowed = navigation == null ? e.Uri == address :
                gate.HasAuto && IsSameOrigin(target, e.Uri) && ++redirects <= 5;
            if (!allowed || invalid || token.IsCancellationRequested)
            {
                if (!IsSameOrigin(target, e.Uri)) failure = new SourceError("BLOCKED", "访问受限");
                e.Cancel = invalid = true;
                loaded.TrySetResult(false);
                return;
            }
            navigation = e.NavigationId;
            expected = e.Uri;
            requested = complete = false;
        };
        web.FrameNavigationStarting += (_, e) => e.Cancel = true;
        web.AddWebResourceRequestedFilter("*", CoreWebView2WebResourceContext.All, CoreWebView2WebResourceRequestSourceKinds.All);
        web.WebResourceRequested += (_, e) =>
        {
            if (!invalid && !token.IsCancellationRequested && e.Request.Method == "GET" && navigation != null)
            {
                if (!requested && e.ResourceContext == CoreWebView2WebResourceContext.Document && e.Request.Uri == expected)
                {
                    requested = true;
                    return;
                }
                if (requested && e.ResourceContext is CoreWebView2WebResourceContext.Script or CoreWebView2WebResourceContext.Stylesheet &&
                    IsSameOrigin(target, e.Request.Uri)) return;
            }
            e.Response = env.CreateWebResourceResponse(Stream.Null, 403, "Forbidden", "");
        };
        web.WebResourceResponseReceived += (_, e) =>
        {
            if (e.Request.Uri != expected || e.Request.Method != "GET" || e.Response.StatusCode is >= 300 and < 400) return;
            var headers = e.Response.Headers;
            if (headers.Contains("cf-mitigated") && headers.GetHeader("cf-mitigated").Trim().Equals("challenge", StringComparison.OrdinalIgnoreCase))
                invalid = true;
            else if (e.Response.StatusCode != 200)
            {
                invalid = true;
                failure = new SourceError("HTTP", "站点返回 HTTP {status}",
                    new Dictionary<string, string> { ["status"] = e.Response.StatusCode.ToString() }, status: e.Response.StatusCode);
            }
            else if (!headers.Contains("content-type") ||
                !headers.GetHeader("content-type").Split(';')[0].Trim().Equals("text/html", StringComparison.OrdinalIgnoreCase))
                invalid = true;
        };
        web.NavigationCompleted += (_, e) =>
        {
            if (e.NavigationId != navigation) return;
            if (!invalid && !e.IsSuccess && e.HttpStatusCode == 0)
                failure = new SourceError("NETWORK", "网络请求失败");
            complete = requested && e.IsSuccess && e.HttpStatusCode == 200 && !invalid && web.Source == expected;
            loaded.TrySetResult(complete);
        };
        web.Navigate(address);
        bool Stable() => complete && Current();
        if (await loaded.Task.WaitAsync(token) && Stable() &&
            await AccessChallengeEngine.IsStablePageAsync(web, gate, domains, Stable, token) && Stable())
        {
            token.ThrowIfCancellationRequested();
            return;
        }
        token.ThrowIfCancellationRequested();
        throw failure ?? new SourceError("CONFIRM_REQUIRED", "站点验证暂未完成");
    }

    private static async Task<ParkHttpResponse> DocumentResponseAsync(CoreWebView2 web,
        CoreWebView2WebResourceResponseReceivedEventArgs e, string final, CancellationToken token)
    {
        var status = e.Response.StatusCode;
        var headers = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        foreach (var name in new[] { "content-type", "cf-mitigated" })
            if (e.Response.Headers.Contains(name)) headers[name] = e.Response.Headers.GetHeader(name);
        var mime = headers.GetValueOrDefault("content-type")?.Split(';', 2)[0].Trim();
        if (status is >= 200 and < 300 && !string.Equals(mime, "text/html", StringComparison.OrdinalIgnoreCase) &&
            !string.Equals(mime, "application/xhtml+xml", StringComparison.OrdinalIgnoreCase))
            throw new SourceError("BLOCKED", "访问受限");
        const int limit = 24 * 1024 * 1024;
        if (e.Response.Headers.Contains("content-length") &&
            long.TryParse(e.Response.Headers.GetHeader("content-length"), out var length) && length > limit)
            throw new SourceError("BLOCKED", "响应体积超过安全上限");
        using var stream = await e.Response.GetContentAsync().WaitAsync(token);
        if (stream == null) throw new InvalidDataException();
        using var data = new MemoryStream();
        var buffer = new byte[64 * 1024];
        int read;
        while ((read = await stream.ReadAsync(buffer, token)) > 0)
        {
            if (data.Length + read > limit) throw new SourceError("BLOCKED", "响应体积超过安全上限");
            data.Write(buffer, 0, read);
        }
        token.ThrowIfCancellationRequested();
        return new ParkHttpResponse(status, headers, System.Text.Encoding.UTF8.GetString(data.GetBuffer(), 0, (int)data.Length), final)
            { UserAgent = web.Settings.UserAgent };
    }

    private static async Task<ParkHttpResponse> ReadDocumentAsync(CoreWebView2 web, CoreWebView2Environment env,
        Uri target, bool follow, CancellationToken token)
    {
        web.Settings.IsScriptEnabled = false;
        web.Settings.IsWebMessageEnabled = false;
        web.Settings.IsBuiltInErrorPageEnabled = false;
        web.Settings.AreDefaultScriptDialogsEnabled = false;
        var response = new TaskCompletionSource<ParkHttpResponse>(TaskCreationOptions.RunContinuationsAsynchronously);
        // 无痕控制器只允许目标文档及其同源重定向。页面脚本、子框架、子资源和消息桥全部关闭。
        var address = target;
        ulong? navigation = null;
        int redirects = 0;
        bool requested = false;
        bool reading = false;
        void NavigationStarting(object? sender, CoreWebView2NavigationStartingEventArgs e)
        {
            if (reading || token.IsCancellationRequested || !IsSameOrigin(target, e.Uri) ||
                (navigation == null ? e.Uri != target.AbsoluteUri : !follow || e.NavigationId != navigation || !e.IsRedirected || ++redirects > 5))
            {
                e.Cancel = true;
                if (!reading) response.TrySetException(new SourceError("BLOCKED", "访问受限"));
                return;
            }
            navigation = e.NavigationId;
            address = new Uri(e.Uri);
            requested = false;
        }
        void FrameNavigationStarting(object? sender, CoreWebView2NavigationStartingEventArgs e) => e.Cancel = true;
        void WebResourceRequested(object? sender, CoreWebView2WebResourceRequestedEventArgs e)
        {
            if (!token.IsCancellationRequested && navigation != null && !requested &&
                e.ResourceContext == CoreWebView2WebResourceContext.Document && e.Request.Method == "GET" &&
                e.Request.Uri == address.AbsoluteUri)
            {
                requested = true;
                return;
            }
            e.Response = env.CreateWebResourceResponse(Stream.Null, 403, "Forbidden", "");
        }
        async void WebResourceResponseReceived(object? sender, CoreWebView2WebResourceResponseReceivedEventArgs e)
        {
            if (reading || !requested || token.IsCancellationRequested || response.Task.IsCompleted || e.Request.Uri != address.AbsoluteUri ||
                e.Request.Method != "GET" || e.Response.StatusCode is 301 or 302 or 303 or 307 or 308) return;
            // 页面可能引用与自身同址的资源，只读取主文档的首个最终响应。
            reading = true;
            try
            {
                var final = address.AbsoluteUri;
                var page = await DocumentResponseAsync(web, e, final, token);
                if (final == address.AbsoluteUri) response.TrySetResult(page);
            }
            catch (SourceError error) { response.TrySetException(error); }
            catch (Exception) { response.TrySetException(new SourceError("NETWORK", "网络请求失败")); }
        }
        void NavigationCompleted(object? sender, CoreWebView2NavigationCompletedEventArgs e)
        {
            if (e.NavigationId == navigation && !e.IsSuccess && e.HttpStatusCode == 0)
                response.TrySetException(new SourceError("NETWORK", "网络请求失败"));
        }
        web.AddWebResourceRequestedFilter("*", CoreWebView2WebResourceContext.All);
        web.NavigationStarting += NavigationStarting;
        web.FrameNavigationStarting += FrameNavigationStarting;
        web.WebResourceRequested += WebResourceRequested;
        web.WebResourceResponseReceived += WebResourceResponseReceived;
        web.NavigationCompleted += NavigationCompleted;
        try
        {
            web.Navigate(target.AbsoluteUri);
            return await response.Task.WaitAsync(token);
        }
        finally
        {
            web.NavigationStarting -= NavigationStarting;
            web.FrameNavigationStarting -= FrameNavigationStarting;
            web.WebResourceRequested -= WebResourceRequested;
            web.WebResourceResponseReceived -= WebResourceResponseReceived;
            web.NavigationCompleted -= NavigationCompleted;
            web.RemoveWebResourceRequestedFilter("*", CoreWebView2WebResourceContext.All);
        }
    }

    // 按解压后的流式字节数限制响应，不依赖可能缺失或不准确的 Content-Length。
    internal const string ReadScript = """
        async ({url,site,image,head,follow,limit,media,headers}) => {
          const reply = value => window.chrome.webview.postMessage(value);
          try {
            const r = await fetch(url, {method:head?'HEAD':'GET', mode:media?'cors':'same-origin', headers, credentials: site ? 'same-origin' : 'omit',
              redirect: follow ? 'follow' : 'error', cache:'no-store'});
            const reader = r.body?.getReader(), chunks = [];
            let size = 0;
            while (reader) {
              const {value,done} = await reader.read();
              if (done) break;
              size += value.length;
              if (size > limit) { reader.cancel(); reply(media ? {error:'LIMIT'} : {oversized:true}); return; }
              chunks.push(value);
            }
            const blob = new Blob(chunks);
            const send = body => reply(media
              ? {url:r.url, status:r.status, headers:{'content-type':r.headers.get('content-type')}, bodyBase64:body}
              : {url:r.url, status:r.status, type:r.headers.get('content-type'), challenge:r.headers.get('cf-mitigated'), body});
            if (!image && !media) { send(await blob.text()); return; }
            if (!r.ok) { send(''); return; }
            const file = new FileReader();
            file.onload = () => send(file.result.split(',')[1]);
            file.onerror = () => reply({});
            file.readAsDataURL(blob);
          } catch { reply({}); }
        }
        """;
}
