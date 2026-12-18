using Microsoft.Web.WebView2.Core;

namespace Park.Engine.Network;

// 只用于一次性无痕控制器。以浏览器实际接受的条目为基线，避免把拒收或规范化当成站点删除或刷新。
public sealed class BrowserCookieSession
{
    private readonly CoreWebView2CookieManager _manager;
    private readonly IReadOnlyList<StoredCookie> _initial;
    private readonly Dictionary<(string, string, string), StoredCookie> _accepted;

    private static (string, string, string) Key(StoredCookie c) => (c.Name, c.Domain, c.Path);

    private BrowserCookieSession(CoreWebView2CookieManager manager, IReadOnlyList<StoredCookie> initial,
        IReadOnlyList<StoredCookie> accepted)
    {
        _manager = manager;
        _initial = initial;
        _accepted = accepted.ToDictionary(Key);
    }

    private static async Task<List<StoredCookie>> ReadAsync(CoreWebView2CookieManager manager, CancellationToken ct)
    {
        var items = await manager.GetCookiesAsync(string.Empty).WaitAsync(ct);
        return items.Select(c => new StoredCookie(c.Name, c.Value, c.Domain.TrimStart('.').ToLowerInvariant(),
            c.Path, c.IsSecure, c.IsHttpOnly, c.IsSession ? null : new DateTimeOffset(c.Expires.ToUniversalTime()).ToUnixTimeMilliseconds(),
            !c.Domain.StartsWith('.'))).ToList();
    }

    public static async Task<BrowserCookieSession> StartAsync(CoreWebView2CookieManager manager,
        IReadOnlyList<StoredCookie> initial, CancellationToken ct)
    {
        ct.ThrowIfCancellationRequested();
        foreach (var item in initial)
        {
            var cookie = manager.CreateCookie(item.Name, item.Value, item.HostOnly ? item.Domain : "." + item.Domain, item.Path);
            cookie.IsHttpOnly = item.HttpOnly;
            cookie.IsSecure = item.Secure;
            if (item.ExpiresAtMs is long expiry) cookie.Expires = DateTimeOffset.FromUnixTimeMilliseconds(expiry).UtcDateTime;
            manager.AddOrUpdateCookie(cookie);
        }
        return new(manager, initial, initial.Count == 0 ? [] : await ReadAsync(manager, ct));
    }

    public async Task<IReadOnlyList<StoredCookie>> SnapshotAsync(CancellationToken ct)
    {
        var result = (await ReadAsync(_manager, ct)).ToDictionary(Key);
        foreach (var original in _initial)
        {
            var key = Key(original);
            if (result.GetValueOrDefault(key) == _accepted.GetValueOrDefault(key))
                result[key] = original;
        }
        return result.Values.ToList();
    }
}
