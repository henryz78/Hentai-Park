using System.Reflection;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using Park.Core;
using Park.Core.Localization;

namespace Park.App.Services;

internal static class ContentTranslation
{
    private static readonly Lazy<Dictionary<int, string>> TraditionalToSimplifiedMap = new(() =>
    {
        var map = new Dictionary<int, string>();
        using var stream = Assembly.GetExecutingAssembly().GetManifestResourceStream("Park.Search.TSCharacters.txt");
        if (stream is null) return map;
        using var reader = new StreamReader(stream, Encoding.UTF8);
        while (reader.ReadLine() is { } line)
        {
            if (line.Length == 0 || line[0] == '#') continue;
            var tab = line.IndexOf('\t');
            if (tab <= 0 || tab + 1 >= line.Length) continue;
            var key = Rune.GetRuneAt(line, 0).Value;
            var rest = line.AsSpan(tab + 1).Trim();
            var space = rest.IndexOfAny(' ', '\t');
            var value = (space >= 0 ? rest[..space] : rest).ToString();
            if (value.Length > 0) map[key] = value;
        }
        return map;
    });

    internal static string TraditionalToSimplified(string text)
    {
        var map = TraditionalToSimplifiedMap.Value;
        if (map.Count == 0 || text.Length == 0) return text;
        var builder = new StringBuilder(text.Length);
        foreach (var rune in text.EnumerateRunes())
        {
            if (map.TryGetValue(rune.Value, out var replacement))
                builder.Append(replacement);
            else
                builder.Append(rune);
        }
        return builder.ToString();
    }

    internal static async Task<string> TranslateAsync(string text, CancellationToken ct)
    {
        var language = PublicContract.Languages.First(language => language.Id == L.CurrentLocale).TranslationId;
        var url = "https://translate.googleapis.com/translate_a/t?client=gtx&sl=auto&dt=t&tl=" +
            Uri.EscapeDataString(language) + "&q=" + Uri.EscapeDataString(text);
        var options = JsonSerializer.SerializeToElement(new { url, followRedirects = false, timeout = 12000 });
        var response = await AppHost.Instance.Http.SendSourceRequestAsync("_translation", ["translate.googleapis.com"], "native", options, ct);
        if (response.Status is < 200 or >= 300 || response.Body.Length > 512000 ||
            JsonNode.Parse(response.Body) is not JsonArray rows)
            throw new InvalidDataException();
        if (rows.FirstOrDefault() is not JsonArray sentences) throw new InvalidDataException();
        var translated = sentences.FirstOrDefault() is JsonValue textValue
            ? textValue.GetValue<string>()
            : string.Concat(sentences.OfType<JsonArray>().Select(row => row.FirstOrDefault()?.GetValue<string>()));
        translated = translated.Trim();
        if (translated.Length == 0) throw new InvalidDataException();
        if (language.Equals("zh-CN", StringComparison.OrdinalIgnoreCase) || language.Equals("zh-Hans", StringComparison.OrdinalIgnoreCase))
            translated = TraditionalToSimplified(translated);
        return translated;
    }
}
