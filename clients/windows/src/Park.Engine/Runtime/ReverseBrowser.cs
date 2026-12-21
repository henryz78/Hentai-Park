using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using Microsoft.Web.WebView2.Core;
using Park.Core.Models;
using Park.Engine.Network;

namespace Park.Engine.Runtime;

// 每次反搜单独创建无痕会话。仅宿主提交一次选中的 PNG，插件只提供声明和解析函数。
internal static class ReverseBrowser
{
    private static SourceError Invalid() => new("PARSE", "反搜服务返回无效数据");
    private static SourceError Blocked() => new("BLOCKED", "访问受限，请在原站检查权限");

    internal static bool Allowed(SourceManifest source, string raw) =>
        Uri.TryCreate(raw, UriKind.Absolute, out var url) && url.Scheme == "https" && url.IsDefaultPort &&
        url.UserInfo.Length == 0 && url.HostNameType == UriHostNameType.Dns &&
        PublicAddressValidator.HostInDomains(url.IdnHost, source.Domains);

    private static string Field(JsonObject obj, string key, int max, bool optional = false)
    {
        if (optional && obj[key] == null) return "";
        if (obj[key] is not JsonValue v || !v.TryGetValue<string>(out var text) ||
            string.IsNullOrWhiteSpace(text) || text.Length > max || text.Any(char.IsControl)) throw Invalid();
        return text;
    }

    internal static async Task<JsonObject> ReadAsync(CoreWebView2Environment env, nint parent,
        SourceManifest source, JsonObject spec, byte[]? image, CancellationToken ct, SourceCookieStore? cookies = null)
    {
        // A protocol upload may return a script-rendered results page. In that case
        // this isolated controller only reads the document, with no upload grant.
        var start = Field(spec, "url", 8192);
        var upload = image == null ? start : Field(spec, "uploadUrl", 8192);
        if (!Allowed(source, start) || !Allowed(source, upload) || start.Contains('#') || upload.Contains('#')) throw Blocked();
        var field = Field(spec, "fileField", 128, optional: image == null);
        var path = image == null ? new Uri(start).AbsolutePath : Field(spec, "resultPath", 256);
        var query = Field(spec, "resultQuery", 128, optional: image == null);
        if (!path.StartsWith('/') || path.Contains('?') || path.Contains('#') ||
            field.Contains('"') || field.Contains('\\')) throw Invalid();
        var parameters = spec["resultParams"] == null ? new JsonObject() : spec["resultParams"] as JsonObject;
        if (parameters == null || parameters.Count > 8 || parameters.ContainsKey(query) ||
            parameters.Any(p => p.Key.Length is 0 or > 128 || p.Value is not JsonValue v ||
                !v.TryGetValue<string>(out var text) || text.Length > 256)) throw Invalid();
        var resultSelector = Field(spec, "resultSelector", 1024, optional: true);
        var emptySelector = Field(spec, "emptySelector", 1024, optional: true);
        var emptyText = Field(spec, "emptyText", 256, optional: true);
        if ((emptySelector.Length == 0) != (emptyText.Length == 0)) throw Invalid();
        var selectors = JsonSerializer.Serialize(new { result = resultSelector, empty = emptySelector, text = emptyText });

        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
        timeout.CancelAfter(TimeSpan.FromSeconds(120));
        var token = timeout.Token;
        CoreWebView2Controller? controller = null;
        try
        {
            var options = env.CreateCoreWebView2ControllerOptions();
            options.ProfileName = "reverse_" + Guid.NewGuid().ToString("N");
            options.IsInPrivateModeEnabled = true;
            controller = await PrivateBrowser.CreateAsync(env, parent, options, token);
            // Keep the isolated page rendered off-screen. A fully hidden WebView2
            // can suspend layout and visibility callbacks, which stalls result
            // pages that finish through client-side rendering or a challenge flow.
            controller.Bounds = new System.Drawing.Rectangle(-1280, -800, 1280, 800);
            controller.IsVisible = true;
            var web = controller.CoreWebView2;
            if (!web.Profile.IsInPrivateModeEnabled || web.Profile.ProfileName != options.ProfileName) throw Blocked();
            web.Settings.AreHostObjectsAllowed = false;
            web.Settings.AreDevToolsEnabled = false;
            web.Settings.AreDefaultScriptDialogsEnabled = false;
            web.Settings.IsWebMessageEnabled = false;
            web.Settings.IsGeneralAutofillEnabled = false;
            web.Settings.IsPasswordAutosaveEnabled = false;
            web.PermissionRequested += (_, e) => e.State = CoreWebView2PermissionState.Deny;
            web.NewWindowRequested += (_, e) => e.Handled = true;
            web.DownloadStarting += (_, e) => e.Cancel = true;
            web.BasicAuthenticationRequested += (_, e) => e.Cancel = true;
            web.ServerCertificateErrorDetected += (_, e) => e.Action = CoreWebView2ServerCertificateErrorAction.Cancel;
            web.FrameNavigationStarting += (_, e) => e.Cancel = e.Uri != "about:blank" && !Allowed(source, e.Uri);
            await web.CallDevToolsProtocolMethodAsync("Network.setCacheDisabled", "{\"cacheDisabled\":true}").WaitAsync(token);
            var hosts = new Dictionary<string, Task<System.Net.IPAddress[]>>(StringComparer.OrdinalIgnoreCase);
            bool posting = false;
            var sent = false;
            ulong uploadNavigation = 0;
            var uploadDone = false;
            var requestId = Guid.NewGuid().ToString("N");
            var uploadUri = new Uri(upload);
            if (image == null && cookies != null)
            {
                // Only seed cookies that apply to this result origin in the uploading source's partition.
                var initial = cookies.VerificationCookies(source.Key, uploadUri, source.Domains);
                await BrowserCookieSession.StartAsync(web.CookieManager, initial, token);
            }
            var completed = new TaskCompletionSource<int>(TaskCreationOptions.RunContinuationsAsynchronously);
            ulong navigation = 0;
            web.WebResourceResponseReceived += (_, e) =>
            {
                if (e.Request.Method == "POST" && e.Request.Uri == uploadUri.AbsoluteUri) uploadDone = true;
            };
            web.NavigationStarting += (_, e) =>
            {
                if (token.IsCancellationRequested || !Allowed(source, e.Uri) ||
                    image == null && !BrowserRead.IsSameOrigin(uploadUri, e.Uri))
                {
                    e.Cancel = true;
                    completed.TrySetException(Blocked());
                }
                else
                {
                    navigation = e.NavigationId;
                    if (posting && !e.IsRedirected && uploadNavigation == 0 && new Uri(e.Uri) == uploadUri)
                        uploadNavigation = navigation;
                    if (posting && e.IsRedirected) uploadDone = true;
                }
            };
            web.NavigationCompleted += (_, e) =>
            {
                if (navigation != e.NavigationId) return;
                if (!e.IsSuccess || e.HttpStatusCode is < 200 or >= 300)
                    completed.TrySetException(new SourceError("HTTP", "反搜服务返回无效数据", status: e.HttpStatusCode));
                else completed.TrySetResult(e.HttpStatusCode);
            };
            web.AddWebResourceRequestedFilter("*", CoreWebView2WebResourceContext.All);
            web.WebResourceRequested += async (_, e) =>
            {
                using var wait = e.GetDeferral();
                var raw = e.Request.Uri;
                var method = e.Request.Method;
                var allowed = !token.IsCancellationRequested && Allowed(source, raw);
                if (allowed && method != "GET")
                {
                    // 同一次导航可能多次触发 WebResourceRequested。仅接受宿主创建的原始上传导航。
                    allowed = posting && !uploadDone && method == "POST" && uploadNavigation == navigation &&
                        e.Request.Headers.Contains("X-Park-Upload") && e.Request.Headers.GetHeader("X-Park-Upload") == requestId &&
                        e.ResourceContext == CoreWebView2WebResourceContext.Document && new Uri(raw) == uploadUri;
                    if (allowed)
                    {
                        sent = true;
                        e.Request.Headers.RemoveHeader("X-Park-Upload");
                    }
                }
                if (allowed)
                {
                    try
                    {
                        var host = new Uri(raw).IdnHost;
                        if (!hosts.TryGetValue(host, out var task))
                            hosts[host] = task = PublicAddressValidator.ResolveValidatedAddressesAsync(host, allowFakeIp: true, token);
                        await task;
                        if (!token.IsCancellationRequested) return;
                    }
                    catch (Exception) { }
                }
                try { e.Response = env.CreateWebResourceResponse(Stream.Null, 403, "Forbidden", ""); }
                catch (Exception) when (token.IsCancellationRequested) { }
            };

            token.ThrowIfCancellationRequested();
            web.Navigate(start);
            await completed.Task.WaitAsync(token);
            if (!Allowed(source, web.Source) || new Uri(web.Source).GetLeftPart(UriPartial.Authority) !=
                new Uri(start).GetLeftPart(UriPartial.Authority)) throw Blocked();
            if (SiteVerification.IsVerificationTitle(web.DocumentTitle, "")) throw Blocked();

            if (image != null)
            {
                using var form = new MultipartFormDataContent();
                using var file = new ByteArrayContent(image);
                file.Headers.ContentType = new("image/png");
                form.Add(file, field, "image.png");
                using var stream = new MemoryStream(await form.ReadAsByteArrayAsync(token));
                var headers = $"X-Park-Upload: {requestId}\r\nContent-Type: {form.Headers.ContentType}\r\nOrigin: {new Uri(start).GetLeftPart(UriPartial.Authority)}\r\n";
                var request = env.CreateWebResourceRequest(upload, "POST", stream, headers);
                token.ThrowIfCancellationRequested();
                completed = new(TaskCreationOptions.RunContinuationsAsynchronously);
                posting = true;
                web.NavigateWithWebResourceRequest(request);
                await completed.Task.WaitAsync(token);
                posting = false;
                if (!sent) throw Blocked();
            }

            bool adjusted = false;
            string? session = null;
            (ulong Navigation, string Url, string State)? previous = null;
            int missing = 0;
            while (true)
            {
                await Task.Delay(400, token);
                var id = navigation;
                var current = web.Source;
                if (!Allowed(source, current) || SiteVerification.IsVerificationTitle(web.DocumentTitle, "")) throw Blocked();
                var result = new Uri(current);
                var args = System.Web.HttpUtility.ParseQueryString(result.Query, Encoding.UTF8);
                if (image == null)
                {
                    if (result.AbsolutePath != path) throw Invalid();
                }
                else
                {
                    if (result.AbsolutePath != path || string.IsNullOrWhiteSpace(args[query])) { previous = null; continue; }
                    if (args.GetValues(query)?.Length != 1 || session != null && args[query] != session) throw Invalid();
                    session = args[query];
                }
                if (parameters.Any(p => args.GetValues(p.Key)?.Length != 1 || args[p.Key] != p.Value!.GetValue<string>()))
                {
                    if (adjusted) throw Invalid();
                    foreach (var p in parameters) args[p.Key] = p.Value!.GetValue<string>();
                    var target = new UriBuilder(result) { Query = args.ToString() }.Uri;
                    if (target.AbsoluteUri.Length > 4096) throw Invalid();
                    adjusted = true;
                    completed = new(TaskCreationOptions.RunContinuationsAsynchronously);
                    web.Navigate(target.AbsoluteUri);
                    await completed.Task.WaitAsync(token);
                    continue;
                }
                var check = await web.ExecuteScriptAsync($"({Check})({selectors})").WaitAsync(token);
                if (id != navigation || web.Source != current || check == "null") { previous = null; continue; }
                if (current.Length > 4096 || check == "-1") throw Invalid();
                var state = (id, current, check);
                if (previous != state) { previous = state; missing = 0; continue; }
                // 空结果文案可能随语言变化。只将稳定且加载完毕的文档交给插件核验。
                if (check == "-2" && ++missing < 50) continue;
                var raw = await web.ExecuteScriptAsync(ReadDocument).WaitAsync(token);
                if (id != navigation || web.Source != current) { previous = null; continue; }
                var html = JsonSerializer.Deserialize<string>(raw);
                if (string.IsNullOrWhiteSpace(html) || Encoding.UTF8.GetByteCount(html) > 4 * 1024 * 1024) throw Invalid();
                return new JsonObject { ["url"] = current, ["html"] = html };
            }
        }
        catch (Exception ex) when (ex is TimeoutException or OperationCanceledException && !ct.IsCancellationRequested)
        {
            throw new SourceError("TIMEOUT", "网络请求超时");
        }
        finally
        {
            timeout.Cancel();
            controller?.Close();
        }
    }

    private const string ReadDocument = """
        (() => {
          const root = document.documentElement;
          const encoder = new TextEncoder();
          const fits = html => html.length <= 4194304 && encoder.encode(html).length <= 4194304;
          const html = root.outerHTML;
          if (fits(html)) return html;
          const copy = root.cloneNode(true);
          copy.querySelectorAll('script,style,noscript,template').forEach(node => node.remove());
          const compact = copy.outerHTML;
          return fits(compact) ? compact : null;
        })()
        """;

    private const string Check = """
        p => {
          if (document.readyState !== 'complete') return null;
          if (!p.result && !p.empty) return 1;
          try {
            const count = p.result ? document.querySelectorAll(p.result).length : 0;
            if (count) return count;
            return p.empty && document.querySelector(p.empty)?.innerText?.includes(p.text) ? 0 : -2;
          } catch { return -1; }
        }
        """;
}
