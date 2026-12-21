using System.Text.Json.Nodes;
using Park.Core.Models;
using Park.Engine.Runtime;

namespace Park.Engine.Sources;

public sealed record VoiceEntry(string Id, string Name, string Type, string? Language, string? SubtitleLanguage, string[] SubtitleIds);

public sealed record VoiceFolder(string Id, IReadOnlyList<VoiceEntry> Entries, int? NextPage)
{
    public static VoiceFolder Open(string id) => new(id, [], 1);

    internal VoiceFolder Append(JsonNode? result)
    {
        static SourceError Invalid() => new("PARSE", "章节目录暂不可用");
        if (NextPage is not int page || result is not JsonObject obj ||
            obj["items"] is not JsonArray rows || rows.Count > 1000 ||
            obj["hasNext"] is not JsonValue flag || !flag.TryGetValue<bool>(out var more))
            throw Invalid();

        var seen = Entries.Select(x => x.Id).ToHashSet(StringComparer.Ordinal);
        var entries = Entries.ToList();
        foreach (var row in rows)
        {
            if (row is not JsonObject item ||
                item["id"] is not JsonValue key || !key.TryGetValue<string>(out var id) || string.IsNullOrWhiteSpace(id) ||
                item["name"] is not JsonValue label || !label.TryGetValue<string>(out var name) || string.IsNullOrWhiteSpace(name) ||
                item["type"] is not JsonValue kind || !kind.TryGetValue<string>(out var type) ||
                type is not ("directory" or "audio" or "video" or "subtitle" or "image" or "script" or "other"))
                throw Invalid();
            if (seen.Add(id)) entries.Add(new(id, name, type,
                item["voiceLanguageStatus"]?.ToString(), item["subtitleLanguage"]?.ToString(),
                (item["subtitleIds"] as JsonArray)?.OfType<JsonValue>().Select(v => v.ToString()).ToArray() ?? []));
        }
        if (entries.Count > 10000 || more && (entries.Count == Entries.Count || page >= 1000)) throw Invalid();
        return new(Id, entries, more ? page + 1 : null);
    }
}

public sealed partial class SourceManager
{
    public async Task<VoiceFolder> ReadVoiceFolderAsync(WorkDetail detail, VoiceFolder folder,
        string script, CancellationToken ct, ReviewSitePage? review = null)
    {
        var source = RequireSource(detail.Item.Source);
        if (detail.Item.MediaKind != "voice" || source.Manifest.RawManifest["capabilities"]?["voiceDirectory"]?.GetValue<bool>() != true)
            throw new SourceError("UNSUPPORTED", "此站点不支持目录浏览");
        if (folder.NextPage is not int page || page is < 1 or > 1000 || string.IsNullOrWhiteSpace(folder.Id))
            throw new SourceError("CONFIG", "章节目录暂不可用");
        var result = await InvokeRawAsync(source, "voiceDirectory", [detail.Item.Id, folder.Id, new { page }],
            ct, review: review, expectedScript: script);
        return folder.Append(result);
    }
}
