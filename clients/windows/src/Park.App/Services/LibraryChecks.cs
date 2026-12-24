using System.Text.Json.Nodes;
using Park.Core.Configuration;
using Park.Core.Models;
using Park.Engine.Runtime;
using Park.Engine.Sources;
using Park.Library;

namespace Park.App.Services;

internal sealed class LibraryChecks(LibraryStore library, SourceManager sources, DownloadCoordinator downloads)
{
    private CancellationTokenSource? _owner;
    private Task? _worker;
    private readonly SemaphoreSlim _checking = new(1, 1);

    internal void Start()
    {
        if (_owner != null) return;
        _owner = new CancellationTokenSource();
        _worker = TickAsync(_owner.Token);
    }

    internal async Task StopAsync()
    {
        var owner = Interlocked.Exchange(ref _owner, null);
        if (owner == null) return;
        var worker = Interlocked.Exchange(ref _worker, null);
        await owner.CancelAsync();
        try { if (worker != null) await worker; }
        catch (OperationCanceledException) when (owner.IsCancellationRequested) { }
        finally
        {
            await _checking.WaitAsync();
            _checking.Release();
            owner.Dispose();
        }
    }

    private async Task TickAsync(CancellationToken ct)
    {
        using var timer = new PeriodicTimer(TimeSpan.FromMinutes(1));
        var settings = AppSettings.Instance;
        while (await timer.WaitForNextTickAsync(ct))
        {
            if (sources.HostWindowHandle == 0 || !settings.AdultConfirmed || !settings.Onboarded ||
                settings.Incognito || settings.LibraryUpdateHours <= 0 ||
                DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() - settings.LastLibraryUpdate <
                    settings.LibraryUpdateHours * 3_600_000L) continue;
            try { await CheckAsync(null, null, ct); }
            catch (Exception) when (!ct.IsCancellationRequested) { /* Retry at the next due check. */ }
        }
    }

    internal async Task<(int Updated, int Chapters, int Failures)?> CheckAsync(long? category, ReviewSitePage? review, CancellationToken ct)
    {
        if (!_checking.Wait(0)) return null;
        try
        {
            var owner = _owner;
            if (owner == null) return null;
            using var run = CancellationTokenSource.CreateLinkedTokenSource(ct, owner.Token);
            return await CheckCoreAsync(category, review, run);
        }
        finally { _checking.Release(); }
    }

    private async Task<(int Updated, int Chapters, int Failures)?> CheckCoreAsync(long? category, ReviewSitePage? review, CancellationTokenSource run)
    {
        var settings = AppSettings.Instance;
        void PrivacyChanged() => run.Cancel();
        if (review == null) settings.HistoryPrivacyChanged += PrivacyChanged;
        try
        {
            if (review == null && settings.Incognito) return null;
            var token = run.Token;
            var manifests = new JsonObject();
            foreach (var site in sources.AllSources.Where(site => site.Enabled))
                manifests[site.Key] = site.Manifest.RawManifest.DeepClone();
            using var batch = await library.BeginFavoriteCheckAsync(category, manifests.ToJsonString(), token);
            if (batch == null) return null;
            var books = await Task.Run(() => JsonNode.Parse(batch.Targets())!.AsArray(), token);
            int updated = 0, chapters = 0, failures = 0;
            for (int i = 0; i < books.Count; i++)
            {
                token.ThrowIfCancellationRequested();
                var row = books[i]!;
                string source = row["source"]!.GetValue<string>(), work = row["id"]!.GetValue<string>();
                try
                {
                    var preview = WorkItem.FromJson(source, row["item"]!.AsObject());
                    var detail = await sources.FetchDetailAsync(source, work, preview, token, review);
                    token.ThrowIfCancellationRequested();
                    var result = await library.ApplyFavoriteDetailAsync(batch, i, detail, token);
                    var fresh = result["chapters"]!.AsArray();
                    if (fresh.Count == 0) continue;
                    updated++;
                    chapters += fresh.Count;
                    if ((bool?)result["autoDownload"] == true)
                        await downloads.AdoptFavoriteChaptersAsync(detail.Item,
                            fresh.Select(ch => ch!["id"]!.GetValue<string>()).ToArray(), sources.GetSource(source)?.Manifest.Type);
                }
                catch (Exception) when (!token.IsCancellationRequested) { failures++; }
            }
            token.ThrowIfCancellationRequested();
            if (category == null) settings.MarkLibraryChecked();
            return (updated, chapters, failures);
        }
        finally { if (review == null) settings.HistoryPrivacyChanged -= PrivacyChanged; }
    }
}
