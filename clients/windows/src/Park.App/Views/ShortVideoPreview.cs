using Park.App.Services;
using Park.Core.Configuration;
using Park.Core.Lifecycle;
using Park.Core.Models;
using Park.Native;

namespace Park.App.Views;

// A neighbouring episode can claim this route once. Unclaimed routes are revoked on unload.
internal sealed class ShortVideoPreview
{
    private VideoPlayback? playback;
    private (string Source, string Work, string Chapter, string Script) identity;
    private long created;
    private AppSettings.PlaybackHistoryScope? scope;

    internal async Task PrepareAsync(WorkItem item, string chapter, CancellationToken token)
    {
        var host = AppHost.Instance;
        var settings = AppSettings.Instance;
        if (scope != null || settings.Incognito || settings.ShortVideoAhead == 0 || host.CurrentBlockEngine.IsBlocked(item) ||
            host.Sources.GetSource(item.Source) is not { Enabled: true } source) return;
        scope = settings.BeginPlaybackHistory();
        identity = (item.Source, item.Id, chapter, source.ScriptSha256);
        try
        {
            var route = await host.Sources.OpenVideoAsync(item.Source, item.Id, chapter, token);
            created = Environment.TickCount64;
            playback = route;
            token.Register(Discard);
        }
        catch (Exception)
        {
            // A foreground open can offer retry or site verification.
        }
    }

    internal VideoPlayback? Take(WorkItem item, string chapter)
    {
        if (scope is { } history && AppSettings.Instance.MaySavePlayback(history) &&
            AppSettings.Instance.ShortVideoAhead > 0 && !AppHost.Instance.CurrentBlockEngine.IsBlocked(item) &&
            Environment.TickCount64 - created < 60_000 &&
            AppHost.Instance.Sources.GetSource(item.Source) is { Enabled: true } source &&
            identity == (item.Source, item.Id, chapter, source.ScriptSha256))
            return Interlocked.Exchange(ref playback, null);
        Discard();
        return null;
    }

    private void Discard()
    {
        if (Interlocked.Exchange(ref playback, null) is { } route)
            PendingDisposals.Instance.Add(Task.Run(route.Dispose));
    }
}
