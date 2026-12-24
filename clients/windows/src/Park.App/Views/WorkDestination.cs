using Microsoft.UI.Xaml;
using Park.App.Controls;
using Park.App.Services;
using Park.App.Shell;
using Park.App.Theme;
using Park.Core.Localization;
using Park.Core.Models;
using Park.Library;

namespace Park.App.Views;

internal static class WorkDestination
{
    internal static FrameworkElement Create(WorkItem item, MainWindow window, WorkNavigationCallbacks callbacks)
    {
        if (item.Source == "tavern-session") return TavernCatalogView.Create(window, item.Id);
        if (item.Source != "local" && AppHost.Instance.Sources.GetSource(item.Source)?.Enabled == true)
            return WorkDetailAndReadersViews.CreateWorkDetailView(item, window, callbacks);
        return Offline(item, window);
    }

    internal static void PlayArticle(WorkDetail post, ChapterInfo video, int position, MainWindow window) =>
        window.NavigatePrimary(() => MediaPlayerView.CreateMediaPlayerView(
            post, video.Id, video.Title, position, window));

    internal static void OpenConsumptionView(WorkDetail detail, string chapterId, string chapterTitle,
        int startPage, int startPositionSec, MainWindow window)
    {
        var chapter = new ChapterInfo(chapterId, chapterTitle);
        switch (detail.Item.MediaKind)
        {
            case "novel":
                NovelReaderView.Open(window, detail, chapter);
                break;
            case "video" or "voice":
                MediaPlayerView.Open(window, detail, chapter, startPositionSec);
                break;
            case "comic":
                ComicReaderView.Open(window, detail.Item, chapter, startPage, detail.EffectiveChapters);
                break;
        }
    }

    private static FrameworkElement Offline(WorkItem item, MainWindow window)
    {
        var host = new ReaderSurface();
        var lifetime = new CancellationTokenSource();
        host.Children.Add(ParkKit.PageLoading());
        host.Unloaded += (_, _) => lifetime.Cancel();
        host.Loaded += async (_, _) =>
        {
            try
            {
                var app = AppHost.Instance;
                var history = await app.Library.GetWorkHistoryAsync(item);
                var progress = await app.Library.GetChapterProgressAsync(item.Source, item.Id, lifetime.Token);
                lifetime.Token.ThrowIfCancellationRequested();
                bool Matches(WorkItem work) => work.Source == item.Source && work.Id == item.Id;
                var comics = app.Downloads.Snapshot().Where(task =>
                    task.Status == DownloadStatus.Completed && Matches(task.Work)).ToArray();
                var movie = app.Downloads.StoredMovies.FirstOrDefault(entry => Matches(entry.Work));
                var work = comics.FirstOrDefault()?.Work ?? movie?.Work ?? throw new InvalidDataException();
                IReadOnlyList<ChapterInfo> chapters = comics.Length > 0
                    ? comics.Select(t => new ChapterInfo(t.ChapterId, t.ChapterTitle)).ToArray()
                    : movie!.Available;
                if (chapters.Count == 0) throw new InvalidDataException();
                var detail = new WorkDetail(work, "", "", [], chapters, "", [], [], [], []);
                var target = work.MediaKind == "bundle" ? null : PlaybackResolver.Resolve(detail, history, progress);
                var chapter = chapters.FirstOrDefault(c => c.Id == (target?.ChapterId ?? history?.ChapterId)) ?? chapters[0];
                FrameworkElement view = work.MediaKind switch
                {
                    "comic" => ComicReaderView.CreateComicReaderView(work, chapter.Id, chapter.Title,
                        target!.Page, window, comics.First(task => task.ChapterId == chapter.Id), chapters),
                    "novel" => NovelReaderView.CreateNovelReaderView(detail, chapter.Id, chapter.Title,
                        window, offlineNovel: true),
                    "video" or "voice" => MediaPlayerView.CreateMediaPlayerView(detail, chapter.Id,
                        chapter.Title, target!.PositionSeconds, window, offline: true),
                    "bundle" => BundleView.Create(work, chapter, window),
                    _ => throw new InvalidDataException(),
                };
                host.Children.Clear();
                host.Children.Add(view);
                host.RefreshLabels = (view as ReaderSurface)?.RefreshLabels;
            }
            catch (OperationCanceledException) when (lifetime.IsCancellationRequested) { }
            catch
            {
                if (lifetime.IsCancellationRequested) return;
                host.Children.Clear();
                host.Children.Add(ParkKit.EmptyState("\uE783", L.Tr("离线文件不可用，请检查存储位置后重试"), item.Title));
            }
        };
        return host;
    }
}
