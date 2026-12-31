// 通过已启用的插件读取作者候选和主页。作者 ID 不进入作品模型或书库，
// 栏目地址由插件产生，后续作品请求继续使用带游标的 SearchLinkAsync。
using System.Text.Json.Nodes;
// 沿用站点清单、读取验证与插件错误类型。
using Park.Core.Models;
// 让只读请求沿用当前窗口的站点验证回调。
using Park.Engine.Runtime;

namespace Park.Engine.Sources;

/// <summary>同名作者按源内 ID 区分，头像交给站点图片管线加载。</summary>
public sealed record SourceAuthor(string Id, string Name, string Url, string? Avatar);

/// <summary>作者主页的一个作品分类，地址同时作为选中标识。</summary>
public sealed record AuthorTab(string Label, string Url);

/// <summary>候选按页读取，主页仅返回一名作者及其可选栏目。</summary>
public sealed record AuthorDirectoryPage(IReadOnlyList<SourceAuthor> Items, bool HasNext, int? Total,
    IReadOnlyList<AuthorTab> Tabs, string? Selected);

public sealed partial class SourceManager
{
    /// <summary>提供主页链接时只请求该作者，否则由插件解释昵称或 UID，页码从 1 开始。</summary>
    public async Task<AuthorDirectoryPage> SearchAuthorsAsync(string source, string? keyword, int page,
        string? url, CancellationToken ct, ReviewSitePage review)
    {
        var record = RequireSource(source);
        var manifest = await ReadPluginManifestAsync(record, ct);
        if (!manifest.Capabilities.SearchAuthors || !manifest.Capabilities.SearchLink)
            throw new SourceError("UNSUPPORTED", "此站点不支持此操作");

        static SourceError Invalid() => new("PARSE", "站点返回了无效结果");
        static string Text(JsonNode? field, int limit)
        {
            if (field is not JsonValue value || !value.TryGetValue<string>(out var text) ||
                string.IsNullOrWhiteSpace(text) || text.Length > limit || text.Any(char.IsControl))
                throw Invalid();
            return text;
        }
        string Profile(string address)
        {
            if (!Uri.TryCreate(address, UriKind.Absolute, out var target) || !OwnsContentUrl(manifest, target))
                throw Invalid();
            return target.AbsoluteUri;
        }

        var request = url is null
            ? new JsonObject { ["keyword"] = keyword, ["page"] = page }
            : new JsonObject { ["url"] = Profile(url) };
        var response = await InvokeRawAsync(record, "searchAuthors", [request], ct, review: review) as JsonObject;
        if (response?["items"] is not JsonArray rows || rows.Count > 100 ||
            response["hasNext"] is not JsonValue flag || !flag.TryGetValue<bool>(out var hasNext))
            throw Invalid();
        var authors = new List<SourceAuthor>(rows.Count);
        foreach (var row in rows)
        {
            if (row is not JsonObject item) throw Invalid();
            authors.Add(new SourceAuthor(Text(item["id"], 128), Text(item["name"], 512),
                Profile(Text(item["url"], 8192)), item["avatar"] is null ? null : Text(item["avatar"], 8192)));
        }
        if (url is null)
        {
            int? total = response["total"] is JsonValue count && count.TryGetValue<int>(out var n) && n >= 0 ? n : null;
            return new(authors, hasNext, total, [], null);
        }

        // 只允许自动打开完整、且确实存在于本次响应中的默认栏目。
        if (authors.Count != 1 || response["tabs"] is not JsonArray tabs || tabs.Count is < 1 or > 32)
            throw Invalid();
        var categories = new List<AuthorTab>(tabs.Count);
        foreach (var tab in tabs)
        {
            if (tab is not JsonObject item) throw Invalid();
            categories.Add(new AuthorTab(Text(item["label"], 128), Profile(Text(item["url"], 8192))));
        }
        var selected = Profile(Text(response["selected"], 8192));
        if (!categories.Any(tab => tab.Url == selected)) throw Invalid();
        return new(authors, false, null, categories, selected);
    }
}
