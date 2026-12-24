using System.Globalization;
using System.Text.Json.Nodes;

namespace Park.Core.Models;

// The runtime still validates the outgoing request. This describes only controls the source declared.
public sealed record CommonDimension(string Key, string Title, bool Min, bool Max, bool Asc, bool Desc, bool Shared)
{
    private static readonly (string Key, string Label)[] Keys =
        [("pages", "页数"), ("likes", "点赞数"), ("duration", "时长（秒）"), ("score", "分数"), ("favorites", "收藏数")];

    public static IReadOnlyList<CommonDimension> Read(JsonObject manifest, bool search, string? feed)
    {
        var feeds = (manifest["feeds"] as JsonArray)?.OfType<JsonObject>().ToList() ?? [];
        var selected = search ? manifest["searchCommonFilters"] as JsonObject
            : feeds.FirstOrDefault(f => f["key"]?.ToString() == feed)?["commonFilters"] as JsonObject;
        if (selected == null) return [];
        var result = new List<CommonDimension>();
        foreach (var (key, label) in Keys)
        {
            static bool Allows(JsonNode? node, string field) => node switch
            {
                JsonArray array => array.Any(entry => entry?.ToString() == field),
                JsonValue value => value.TryGetValue<bool>(out var flag) && flag,
                _ => false,
            };
            CommonDimension Parse(JsonObject? group)
            {
                var definition = group?[key] as JsonObject;
                return new(key, label, Allows(definition?["range"], "min"), Allows(definition?["range"], "max"),
                    Allows(definition?["sort"], "asc"), Allows(definition?["sort"], "desc"), false);
            }
            var dimension = Parse(selected);
            if (!dimension.Min && !dimension.Max && !dimension.Asc && !dimension.Desc) continue;
            bool shared = search || feeds.All(f => Parse(f["commonFilters"] as JsonObject) == dimension);
            result.Add(dimension with { Shared = shared });
        }
        return result.OrderBy(d => d.Shared).ToList();
    }

    public double? Bound(string? text) =>
        double.TryParse(text, NumberStyles.Float, CultureInfo.InvariantCulture, out var number) &&
        double.IsFinite(number) && (Key == "score" || number >= 0) &&
        (Key == "duration" || (number == Math.Truncate(number) && Math.Abs(number) <= 9007199254740991))
            ? number : null;

    public static JsonObject Restore(IReadOnlyList<CommonDimension> rules, JsonObject? saved)
    {
        var result = new JsonObject();
        bool sorted = false;
        foreach (var rule in rules)
        {
            if (saved?[rule.Key] is not JsonObject fields) continue;
            var value = new JsonObject();
            var min = rule.Min ? rule.Bound(fields["min"]?.ToString()) : null;
            var max = rule.Max ? rule.Bound(fields["max"]?.ToString()) : null;
            if (!(min > max))
            {
                if (min != null) value["min"] = min.Value;
                if (max != null) value["max"] = max.Value;
            }
            string? order = fields["order"]?.ToString();
            if (!sorted && ((order == "asc" && rule.Asc) || (order == "desc" && rule.Desc)))
            {
                value["order"] = order;
                sorted = true;
            }
            if (value.Count > 0) result[rule.Key] = value;
        }
        return result;
    }
}
