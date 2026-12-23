using System.Text;
using Park.Core;
using Park.Core.Configuration;
using Park.Core.Localization;
using Park.Native.Bindings;

namespace Park.App.Services;

internal static class ContentTranslation
{
    internal static Task<string> TranslateAsync(string text, CancellationToken ct)
    {
        var language = PublicContract.Languages.First(language => language.Id == L.CurrentLocale).TranslationId;
        return Task.Run(() =>
        {
            var service = AppHost.Instance.TextService ?? throw new InvalidOperationException();
            service.SetSiteDnsFallback(AppSettings.Instance.SiteDnsFallback);
            using var request = new Request();
            using var registration = ct.Register(request.Cancel);
            var output = new StringBuilder();
            // The shared translator accepts up to 1,000 UTF-16 units per request.
            for (var start = 0; start < text.Length;)
            {
                ct.ThrowIfCancellationRequested();
                var end = Math.Min(start + 1000, text.Length);
                if (end < text.Length && char.IsLowSurrogate(text[end])) end--;
                var chunk = text.AsSpan(start, end - start);
                var content = chunk.Trim();
                if (content.IsEmpty) output.Append(chunk);
                else
                {
                    output.Append(chunk[..(chunk.Length - chunk.TrimStart().Length)]);
                    output.Append(service.TranslateText(content.ToString(), language, request));
                    output.Append(chunk[chunk.TrimEnd().Length..]);
                }
                start = end;
            }
            ct.ThrowIfCancellationRequested();
            return output.ToString();
        }, ct);
    }
}
