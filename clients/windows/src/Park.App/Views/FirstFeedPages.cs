using System.Diagnostics;
using Park.Core.Models;

namespace Park.App.Views;

// Shared by the discovery shelves and site tabs. Only completed first pages are reusable.
internal sealed class FirstFeedPages
{
    internal sealed record Key(string Source, string Feed, string Context, CancellationToken Session);
    private sealed class Flight
    {
        internal readonly CancellationTokenSource Lifetime = new();
        internal readonly TaskCompletionSource<WorkPage> Result = new(TaskCreationOptions.RunContinuationsAsynchronously);
        internal readonly List<Action<WorkPage>> Listeners = [];
        internal WorkPage? Preview;
    }

    private readonly Lock _sync = new();
    private readonly Dictionary<Key, Flight> _pending = [];
    private readonly Dictionary<Key, (long Saved, WorkPage Page)> _ready = [];

    internal WorkPage? Cached(Key key)
    {
        lock (_sync) return Find(key);
    }

    private WorkPage? Find(Key key) =>
        !key.Session.IsCancellationRequested && _ready.TryGetValue(key, out var saved) &&
        Stopwatch.GetElapsedTime(saved.Saved) < TimeSpan.FromMinutes(1) ? saved.Page : null;

    internal void Clear(string? source = null)
    {
        lock (_sync)
        {
            foreach (var key in _ready.Keys.Where(key => source == null || key.Source == source).ToArray())
                _ready.Remove(key);
            foreach (var key in _pending.Keys.Where(key => source == null || key.Source == source).ToArray())
            {
                _pending.Remove(key, out var flight);
                _ = flight!.Lifetime.CancelAsync();
            }
        }
    }

    internal async Task<WorkPage> ReadAsync(Key key, bool refresh, bool retain,
        Func<CancellationToken, Action<WorkPage>, Task<WorkPage>> load, Action<WorkPage> show,
        CancellationToken ct)
    {
        ct.ThrowIfCancellationRequested();
        key.Session.ThrowIfCancellationRequested();
        Flight flight;
        WorkPage? preview;
        bool start;
        lock (_sync)
        {
            if (!refresh && Find(key) is { } saved) return saved;
            _ready.Remove(key);
            start = !_pending.TryGetValue(key, out flight!);
            if (start) _pending[key] = flight = new Flight();
            flight.Listeners.Add(show);
            preview = flight.Preview;
        }
        try
        {
            if (start) _ = RunAsync(key, flight, retain, load);
            else if (preview != null) show(preview);
            return await flight.Result.Task.WaitAsync(ct);
        }
        finally
        {
            lock (_sync)
            {
                flight.Listeners.Remove(show);
                if (flight.Listeners.Count == 0 && !flight.Result.Task.IsCompleted)
                    _ = CancelIfUnusedAsync(key, flight);
            }
        }
    }

    private async Task CancelIfUnusedAsync(Key key, Flight flight)
    {
        // Navigation can unload the shelf just before the site tab subscribes.
        await Task.Delay(200);
        lock (_sync)
        {
            if (flight.Listeners.Count != 0 || _pending.GetValueOrDefault(key) != flight) return;
            _pending.Remove(key);
            _ = flight.Lifetime.CancelAsync();
        }
    }

    private async Task RunAsync(Key key, Flight flight, bool retain,
        Func<CancellationToken, Action<WorkPage>, Task<WorkPage>> load)
    {
        using var request = CancellationTokenSource.CreateLinkedTokenSource(key.Session, flight.Lifetime.Token);
        void Preview(WorkPage page)
        {
            Action<WorkPage>[] listeners;
            lock (_sync)
            {
                if (_pending.GetValueOrDefault(key) != flight || request.IsCancellationRequested) return;
                flight.Preview = page;
                listeners = flight.Listeners.ToArray();
            }
            foreach (var listener in listeners) listener(page);
        }
        try
        {
            var page = await load(request.Token, Preview);
            lock (_sync)
            {
                request.Token.ThrowIfCancellationRequested();
                if (_pending.GetValueOrDefault(key) != flight) throw new OperationCanceledException();
                if (retain && page.Items.Count + page.Sections.Sum(s => s.Items.Count) is > 0 and <= 200)
                {
                    if (_ready.Count >= 32) _ready.Remove(_ready.MinBy(pair => pair.Value.Saved).Key);
                    _ready[key] = (Stopwatch.GetTimestamp(), page);
                }
                flight.Result.TrySetResult(page);
            }
        }
        catch (OperationCanceledException) { flight.Result.TrySetCanceled(); }
        catch (Exception ex) { flight.Result.TrySetException(ex); }
        finally
        {
            lock (_sync)
                if (_pending.GetValueOrDefault(key) == flight) _pending.Remove(key);
            flight.Lifetime.Dispose();
        }
    }
}
