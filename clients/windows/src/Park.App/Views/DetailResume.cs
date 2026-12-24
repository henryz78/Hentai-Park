using Microsoft.UI.Xaml;
using Park.App.Services;
using Park.App.Shell;
using Park.Core.Models;
using Park.Library;

namespace Park.App.Views;

/// <summary>One retained detail view owns one local progress snapshot.</summary>
internal sealed class DetailResume
{
    private readonly FrameworkElement owner;
    private readonly MainWindow window;
    private readonly WorkDetail detail;
    private HistoryEntry? history;
    private IReadOnlyDictionary<string, ChapterProgressSnapshot> chapters;
    private CancellationTokenSource? reading;
    private Action? waiting;
    private bool stale;

    internal event Action? Changed;
    internal event Action? ReadMarksChanged;
    internal event Action? Failed;

    internal DetailResume(FrameworkElement owner, MainWindow window, WorkDetail detail,
        HistoryEntry? history, IReadOnlyDictionary<string, ChapterProgressSnapshot> chapters)
    {
        this.owner = owner;
        this.window = window;
        this.detail = detail;
        this.history = history;
        this.chapters = chapters;
        if (!detail.HasChapterConsumption && detail.Item.MediaKind != "article") return;
        owner.Unloaded += (_, _) =>
        {
            stale = true;
            waiting = null;
            reading?.Cancel();
        };
        owner.Loaded += (_, _) =>
        {
            if (stale) _ = RefreshAsync();
        };
    }

    internal ContinueTarget Target => PlaybackResolver.Resolve(detail, history, chapters);
    internal bool Continuing => history?.ChapterId is { } id && id == Target.ChapterId;
    internal ChapterProgressSnapshot? Chapter(string id) => chapters.GetValueOrDefault(id);

    internal void Open(Action navigate)
    {
        if (!window.OwnsActivePage(owner)) return;
        if (reading != null || stale)
        {
            waiting = navigate;
            if (reading == null) _ = RefreshAsync();
            return;
        }
        navigate();
    }

    internal async Task RefreshAsync()
    {
        reading?.Cancel();
        using var request = new CancellationTokenSource();
        reading = request;
        var work = detail.Item;
        try
        {
            var library = AppHost.Instance.Library;
            var updated = await library.GetChapterProgressAsync(work.Source, work.Id, request.Token);
            var recent = await library.GetWorkHistoryAsync(work, request.Token);
            if (request.IsCancellationRequested || !owner.IsLoaded) return;
            bool changed = ReadMarksChanged != null &&
                (updated.Any(p => p.Value.Read != (Chapter(p.Key)?.Read ?? false)) ||
                 chapters.Any(p => p.Value.Read && !updated.ContainsKey(p.Key)));
            chapters = updated;
            history = recent;
            stale = false;
            Changed?.Invoke();
            if (changed) ReadMarksChanged?.Invoke();
        }
        catch (OperationCanceledException) when (request.IsCancellationRequested) { return; }
        catch
        {
            if (!request.IsCancellationRequested && owner.IsLoaded)
            {
                stale = true;
                waiting = null;
                Failed?.Invoke();
            }
            return;
        }
        finally
        {
            if (reading == request) reading = null;
        }
        var next = waiting;
        waiting = null;
        if (window.OwnsActivePage(owner)) next?.Invoke();
    }
}
