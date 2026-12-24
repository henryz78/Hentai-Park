using System.Text.Json.Nodes;
using Park.Core.Models;

namespace Park.Engine.Sources;

public sealed record RankingBoard(SourceManifest Source, string Script, string Key, string Label,
    string Category, string Section, string Metric, string Kind, string Feed, JsonArray Options)
{
    public string Id => Source.Key + ":" + Key;
    public bool OpensWork => Feed.Length > 0 && Kind == "work";
}

public sealed record RankingPage(IReadOnlyList<WorkItem> Items, bool HasNext, JsonNode? Cursor);

public sealed partial class SourceManager
{
    public IEnumerable<RankingBoard> RankingBoards(string? category = null)
    {
        var commercial = new List<RankingBoard>();
        var community = new List<RankingBoard>();
        foreach (var source in AllSources)
        {
            var manifest = source.Manifest;
            if (!source.Enabled || !manifest.Capabilities.Rankings ||
                manifest.RawManifest["rankings"] is not JsonArray boards) continue;
            foreach (var board in boards.OfType<JsonObject>())
            {
                var domain = board["category"]?.ToString() ?? manifest.Category;
                if (category != null && domain != category || board["key"]?.ToString() is not { Length: > 0 } key) continue;
                var rawSection = board["section"]?.ToString();
                var section = string.IsNullOrWhiteSpace(rawSection)
                    ? (manifest.Capabilities.RankingOnly ? "market" : "site")
                    : rawSection;
                var rawKind = board["kind"]?.ToString();
                var kind = string.IsNullOrWhiteSpace(rawKind) ? "work" : rawKind;
                var entry = new RankingBoard(
                    manifest,
                    source.ScriptSha256,
                    key,
                    board["label"]?.ToString() ?? key,
                    domain,
                    section,
                    board["metric"]?.ToString() ?? "",
                    kind,
                    board["feed"]?.ToString() ?? "",
                    board["options"] as JsonArray ?? []);
                if (section == "market") commercial.Add(entry);
                else community.Add(entry);
            }
        }
        return commercial.Concat(community);
    }

    public async Task<JsonArray> RankingOptionsAsync(RankingBoard board, CancellationToken ct, SiteVerification? resume = null)
    {
        var source = RequireSource(board.Source.Key);
        if (!board.Options.OfType<JsonObject>().Any(o => o["dynamic"]?.ToString() == "true"))
            return board.Options;
        return await InvokeRawAsync(source, "rankingOptions", [board.Key], ct, expectedScript: board.Script,
            resume: resume, manualVerification: true) as JsonArray ?? throw new SourceError("PARSE", "排行榜解析失败");
    }

    public async Task<RankingPage> FetchRankingAsync(RankingBoard board, int page, int offset, JsonNode? cursor,
        JsonObject options, CancellationToken ct, SiteVerification? resume = null)
    {
        var source = RequireSource(board.Source.Key);
        var request = new JsonObject { ["page"] = page, ["offset"] = offset, ["options"] = options.DeepClone() };
        if (cursor != null) request["cursor"] = cursor.DeepClone();
        var result = await InvokeRawAsync(source, "ranking", [board.Key, request], ct, expectedScript: board.Script,
            resume: resume, manualVerification: true) as JsonObject;
        if (result?["items"] is not JsonArray rows) throw new SourceError("PARSE", "排行榜解析失败");
        var items = new List<WorkItem>(rows.Count);
        foreach (var value in rows)
        {
            if (value is not JsonObject row || string.IsNullOrWhiteSpace(row["id"]?.ToString()) ||
                string.IsNullOrWhiteSpace(row["title"]?.ToString()))
                throw new SourceError("PARSE", "排行榜解析失败");
            row["rank"] ??= checked(offset + items.Count + 1);
            items.Add(WorkItem.FromJson(source.Key, row, board.Source.Type));
        }
        return new(items, result["hasNext"]?.GetValue<bool>() == true, result["cursor"]);
    }
}
