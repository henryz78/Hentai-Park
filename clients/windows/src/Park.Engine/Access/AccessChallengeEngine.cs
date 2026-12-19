using System.Diagnostics;
using System.Drawing;
using System.Reflection;
using System.Security.Cryptography;
using System.Text.Json;
using System.Text.Json.Nodes;
using Microsoft.Web.WebView2.Core;
using Park.Core.Configuration;
using Park.Core.Models;
using Park.Engine.Network;

namespace Park.Engine.Access;

public sealed record AgeGateRule(
    string Selector,
    string ReadySelector,
    IReadOnlyList<string> RequiredCookies,
    string? ClickSelector = null,
    string? CheckSelector = null,
    string? DateSelector = null,
    string? RawRuleJson = null,
    bool HasAuto = false,
    bool IsMultiStage = false);

/// <summary>
/// Browser interaction & challenge-detection engine aligned across Android, Apple, Windows, and Web:
/// - Shares the exact single-source-of-truth declarative confirmation script (native/park-ffi/src/confirmation.js)
///   with multi-stage state machine (click, checkbox, single/split birthDate, questionnaire), 4-submission cap,
///   same-document re-entry lock, 500ms READY stability, and requiredCookies verification.
/// - Shares identical Cloudflare firewall (1006/1009/1020), full-page challenge (with 10-language titles),
///   and zero-false-positive embedded Turnstile detection rules.
/// - Preserves bounded offscreen CoreWebView2CompositionController.SendMouseInput handling on Windows.
/// </summary>
public static class AccessChallengeEngine
{
    public const string FixedAdultBirthDate = "1999-12-31";
    private static string EmbeddedScript(string name)
    {
        var assembly = typeof(AccessChallengeEngine).Assembly;
        using var stream = assembly.GetManifestResourceStream("Park.Engine.Resources." + name)
            ?? throw new InvalidOperationException($"Missing embedded resource {name}");
        using var reader = new StreamReader(stream);
        return reader.ReadToEnd();
    }

    public static string DocumentConfirmationScript { get; } = EmbeddedScript("confirmation.js");
    public static string PageReadyCheckScript { get; } = EmbeddedScript("verification-ready.js");

    private static bool SecurePage(Uri uri) => uri.Scheme == Uri.UriSchemeHttps && uri.IsDefaultPort &&
        uri.UserInfo.Length == 0 && uri.HostNameType == UriHostNameType.Dns;

    public static bool IsFirewallBlocked(int status, string body) => SiteVerification.IsFirewallBlocked(status, body);

    public static bool IsVerificationTitle(string title, string html) =>
        SiteVerification.IsVerificationTitle(title, html);

    public static bool IsEmbeddedTurnstileHtml(string body) =>
        SiteVerification.IsEmbeddedTurnstileHtml(body);

    public static bool IsCloudflareChallenge(int status, IReadOnlyDictionary<string, string> headers, string body)
    {
        headers.TryGetValue("content-type", out var contentType);
        headers.TryGetValue("cf-mitigated", out var mitigated);
        return SiteVerification.IsChallenge(status, contentType ?? "text/html", mitigated, body);
    }

    // The isolated browser and the visible verification window share the same
    // declarative confirmation state machine. Pages without a safe automatic
    // rule remain available through the visible verification flow.
    public static async Task<bool> IsStablePageAsync(CoreWebView2 web, AgeGateRule? gate,
        IReadOnlyList<string> domains, Func<bool> isCurrent, CancellationToken ct)
    {
        ct.ThrowIfCancellationRequested();
        if (!isCurrent() || !Uri.TryCreate(web.Source, UriKind.Absolute, out var origin) || !SecurePage(origin) ||
            !PublicAddressValidator.HostInDomains(origin.IdnHost, domains)) return false;
        bool Current() => isCurrent() && Uri.TryCreate(web.Source, UriKind.Absolute, out var page) &&
            SecurePage(page) && page.IdnHost == origin.IdnHost;
        if (gate is { HasAuto: true } && AppSettings.Instance.AdultConfirmed &&
            !await TryHandleAgeGateAsync(web, gate, ct, isCurrent: Current)) return false;
        var address = web.Source;
        ulong generation = 0;
        void Navigating(object? sender, CoreWebView2NavigationStartingEventArgs args) => generation++;
        web.NavigationStarting += Navigating;
        var rule = gate == null ? "null" : JsonSerializer.Serialize(new { gate = gate.Selector, ready = gate.ReadySelector });
        using var deadline = CancellationTokenSource.CreateLinkedTokenSource(ct);
        deadline.CancelAfter(TimeSpan.FromSeconds(4));
        var token = deadline.Token;
        var stable = false;
        try
        {
            while (generation == 0 && Current() && web.Source == address)
            {
                token.ThrowIfCancellationRequested();
                if (await web.ExecuteScriptAsync($"({PageReadyCheckScript})({rule})").WaitAsync(token) != "true" ||
                    gate is { RequiredCookies.Count: > 0 } &&
                    !await HasRequiredCookiesAsync(web, origin.AbsoluteUri, gate.RequiredCookies, token))
                {
                    stable = false;
                    await Task.Delay(200, token);
                    continue;
                }
                token.ThrowIfCancellationRequested();
                if (stable) return generation == 0 && Current() && web.Source == address;
                stable = true;
                await Task.Delay(500, token);
            }
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested) { }
        finally { web.NavigationStarting -= Navigating; }
        return false;
    }

    public static AgeGateRule? ParseConfirmation(JsonObject? networkNode)
    {
        if (networkNode?["confirmation"] is not JsonObject conf) return null;
        var selector = conf["selector"]?.GetValue<string>()?.Trim() ?? string.Empty;
        var ready = conf["readySelector"]?.GetValue<string>()?.Trim() ?? string.Empty;
        if (string.IsNullOrEmpty(selector) || selector.Length > 1024 || selector.Contains('\r') || selector.Contains('\n'))
            return null;
        if (ready.Length > 1024 || ready.Contains('\r') || ready.Contains('\n'))
            return null;

        var reqCookies = new List<string>();
        if (conf["requiredCookies"] is JsonArray rc)
        {
            foreach (var c in rc)
                if (c is JsonValue v && v.TryGetValue<string>(out var s) && !string.IsNullOrWhiteSpace(s))
                    reqCookies.Add(s.Trim());
        }

        var auto = conf["auto"] as JsonObject;
        var click = auto?["clickSelector"]?.GetValue<string>();
        var check = auto?["checkSelector"]?.GetValue<string>();
        var birth = auto?["birthDate"] as JsonObject;
        var dateSel = birth?["dateSelector"]?.GetValue<string>();
        var isMultiStage = auto?["questionnaire"] is JsonObject;
        return new AgeGateRule(
            selector, ready, reqCookies, click, check, dateSel,
            RawRuleJson: conf.ToJsonString(),
            HasAuto: auto is not null,
            IsMultiStage: isMultiStage);
    }

    public static async Task<bool> HasRequiredCookiesAsync(
        CoreWebView2 webView,
        string url,
        IReadOnlyList<string> requiredCookies,
        CancellationToken ct)
    {
        if (requiredCookies.Count == 0) return true;
        var cookies = await webView.CookieManager.GetCookiesAsync(url).WaitAsync(ct);
        var present = new HashSet<string>(StringComparer.Ordinal);
        foreach (var cookie in cookies)
        {
            if (!string.IsNullOrEmpty(cookie.Name) && !string.IsNullOrEmpty(cookie.Value))
                present.Add(cookie.Name);
        }
        return requiredCookies.All(present.Contains);
    }

    /// <summary>
    /// Runs the shared native/park-ffi/src/confirmation.js state machine inside WebView2.
    /// Supports single/multi-stage age gates, split birthDate, questionnaire, requiredCookies,
    /// same-document re-entry locking, 4-submission cap, and 500ms READY stability.
    /// </summary>
    public static async Task<bool> TryHandleAgeGateAsync(
        CoreWebView2 webView,
        AgeGateRule rule,
        CancellationToken ct,
        TimeSpan? timeout = null, Func<bool>? isCurrent = null)
    {
        if (!AppSettings.Instance.AdultConfirmed || !rule.HasAuto) return false;

        var ruleJson = !string.IsNullOrWhiteSpace(rule.RawRuleJson)
            ? rule.RawRuleJson
            : JsonSerializer.Serialize(new
            {
                selector = rule.Selector,
                readySelector = rule.ReadySelector,
                requiredCookies = rule.RequiredCookies,
                auto = new
                {
                    clickSelector = rule.ClickSelector,
                    checkSelector = rule.CheckSelector,
                    birthDate = rule.DateSelector is { Length: > 0 } ? new { dateSelector = rule.DateSelector } : null,
                },
            });

        var targetUrl = webView.Source;
        if (!Uri.TryCreate(targetUrl, UriKind.Absolute, out var targetUri) || !SecurePage(targetUri))
            return false;

        var budget = timeout ?? (rule.IsMultiStage ? TimeSpan.FromSeconds(24) : TimeSpan.FromSeconds(18));
        var sw = Stopwatch.StartNew();
        long generation = 0;
        var navigating = false;
        long? submittedGeneration = null;
        var submissions = 0;
        const int maxSubmissions = 4;
        string? stableMarker = null;
        long stableSinceMs = 0;

        ulong navigation = 0;
        void OnStarting(object? _, CoreWebView2NavigationStartingEventArgs e)
        {
            navigation = e.NavigationId;
            Interlocked.Increment(ref generation);
            Volatile.Write(ref navigating, true);
        }
        void OnCompleted(object? _, CoreWebView2NavigationCompletedEventArgs e)
        {
            if (e.NavigationId == navigation) Volatile.Write(ref navigating, false);
        }

        webView.NavigationStarting += OnStarting;
        webView.NavigationCompleted += OnCompleted;
        try
        {
            var scriptBody = DocumentConfirmationScript;
            var quotedRule = JsonSerializer.Serialize(ruleJson);
            var quotedTarget = JsonSerializer.Serialize(targetUrl);

            while (!ct.IsCancellationRequested && sw.Elapsed < budget)
            {
                if (Volatile.Read(ref navigating))
                {
                    stableMarker = null;
                    await Task.Delay(250, ct);
                    continue;
                }

                var currentGen = Interlocked.Read(ref generation);
                var currentUrl = webView.Source;
                if (!Uri.TryCreate(currentUrl, UriKind.Absolute, out var curUri) || !SecurePage(curUri) ||
                    curUri.IdnHost != targetUri.IdnHost || isCurrent?.Invoke() == false) return false;

                var alreadySubmitted = submittedGeneration == currentGen || submissions >= maxSubmissions;
                var evalScript = $"{scriptBody}(JSON.parse({quotedRule}), {quotedTarget}, {(alreadySubmitted ? "true" : "false")})";
                var raw = await webView.ExecuteScriptAsync(evalScript).WaitAsync(ct);
                var state = raw is null or "null" ? null : JsonSerializer.Deserialize<string>(raw);
                var changed = currentGen != Interlocked.Read(ref generation) || !string.Equals(webView.Source, currentUrl, StringComparison.Ordinal);

                if (state == "SUBMITTED")
                {
                    submittedGeneration = currentGen;
                    submissions++;
                }
                else if (state is null || changed)
                {
                    submittedGeneration = currentGen;
                }

                if (!changed && state is not null && state.StartsWith("READY:", StringComparison.Ordinal) &&
                    await HasRequiredCookiesAsync(webView, targetUrl, rule.RequiredCookies, ct))
                {
                    var marker = $"{currentGen}:{currentUrl}:{state}";
                    if (stableMarker != marker)
                    {
                        stableMarker = marker;
                        stableSinceMs = sw.ElapsedMilliseconds;
                    }
                    if (sw.ElapsedMilliseconds - stableSinceMs >= 500 && currentGen == generation &&
                        webView.Source == currentUrl && !navigating && isCurrent?.Invoke() != false)
                        return true;
                }
                else
                {
                    stableMarker = null;
                }

                await Task.Delay(state == "SUBMITTED" ? 350 : 250, ct);
            }
            return false;
        }
        finally
        {
            webView.NavigationStarting -= OnStarting;
            webView.NavigationCompleted -= OnCompleted;
        }
    }

    public static async Task<bool> TrySolveTurnstileOffscreenAsync(
        CoreWebView2CompositionController compositionController,
        string expectedUrl,
        int viewportWidth,
        int viewportHeight,
        CancellationToken ct)
    {
        var webView = compositionController.CoreWebView2;

        // Maximum 3 attempts on the same document, spaced at least 8 seconds apart per DEVELOPMENT.md
        for (var attempt = 0; attempt < 3; attempt++)
        {
            if (attempt > 0)
            {
                await Task.Delay(TimeSpan.FromSeconds(8.2), ct);
            }

            if (!string.Equals(webView.Source, expectedUrl, StringComparison.Ordinal))
                return true; // Navigated past challenge page

            var oneTimeToken = Convert.ToHexStringLower(RandomNumberGenerator.GetBytes(20));
            var snapshotScript = $$"""
                (() => {
                  const token = {{JsonSerializer.Serialize(oneTimeToken)}};
                  const frames = [...document.querySelectorAll('iframe[src^="https://challenges.cloudflare.com/"]')];
                  const frame = frames.find(item => {
                    const rect = item.getBoundingClientRect();
                    const style = getComputedStyle(item);
                    return rect.width >= 40 && rect.height >= 24 &&
                      style.display !== 'none' && style.visibility !== 'hidden' &&
                      style.pointerEvents !== 'none' && rect.right > 0 && rect.bottom > 0 &&
                      rect.left < window.innerWidth && rect.top < window.innerHeight;
                  });
                  if (!frame) return null;
                  const rect = frame.getBoundingClientRect();
                  if (rect.width < 40 || rect.height < 24) return null;
                  const x = rect.left + Math.min(34, rect.width * 0.18);
                  const y = rect.top + rect.height * 0.5;
                  return {
                    token,
                    url: location.href,
                    frame: frame.src,
                    width: window.innerWidth,
                    height: window.innerHeight,
                    x,
                    y
                  };
                })()
                """;

            var raw = await webView.ExecuteScriptAsync(snapshotScript).WaitAsync(ct);
            if (string.IsNullOrEmpty(raw) || raw == "null") continue;

            using var doc = JsonDocument.Parse(raw);
            var root = doc.RootElement;
            if (root.GetProperty("token").GetString() != oneTimeToken ||
                root.GetProperty("url").GetString() != expectedUrl)
                continue;

            var frameSrc = root.GetProperty("frame").GetString() ?? string.Empty;
            if (!Uri.TryCreate(frameSrc, UriKind.Absolute, out var frameUri) ||
                frameUri.Scheme != Uri.UriSchemeHttps ||
                frameUri.Host != "challenges.cloudflare.com")
                continue;

            var cssW = root.GetProperty("width").GetDouble();
            var cssH = root.GetProperty("height").GetDouble();
            var cssX = root.GetProperty("x").GetDouble();
            var cssY = root.GetProperty("y").GetDouble();
            if (cssW <= 0 || cssH <= 0 || cssX <= 0 || cssX >= cssW || cssY <= 0 || cssY >= cssH)
                continue;

            var scale = viewportWidth / cssW;
            var pt = new Point((int)Math.Round(cssX * scale), (int)Math.Round(cssY * scale));

            // Dispatch trusted pointer input strictly inside the offscreen CompositionController
            compositionController.SendMouseInput(
                CoreWebView2MouseEventKind.Move,
                CoreWebView2MouseEventVirtualKeys.None,
                0,
                pt);
            compositionController.SendMouseInput(
                CoreWebView2MouseEventKind.LeftButtonDown,
                CoreWebView2MouseEventVirtualKeys.LeftButton,
                0,
                pt);
            await Task.Delay(45, ct);
            compositionController.SendMouseInput(
                CoreWebView2MouseEventKind.LeftButtonUp,
                CoreWebView2MouseEventVirtualKeys.None,
                0,
                pt);

            // Wait to verify whether challenge document disappeared (never treat click dispatch alone as success)
            for (var check = 0; check < 14; check++)
            {
                await Task.Delay(500, ct);
                var stillChallenge = await webView.ExecuteScriptAsync(
                    "Boolean(document.querySelector('iframe[src^=\"https://challenges.cloudflare.com/\"]') || window._cf_chl_opt)").WaitAsync(ct);
                if (stillChallenge == "false")
                    return true;
            }
        }

        return false;
    }
}
