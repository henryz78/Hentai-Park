using Park.Core.Configuration;
using Park.Core.Models;
using Park.Native.Bindings;

namespace Park.Library;

public sealed partial class DownloadCoordinator
{
    private sealed class NativeTransfer(WorkItem work)
    {
        public WorkItem Work { get; } = work;
        public CancellationTokenSource Cancel { get; } = new();
        public TaskCompletionSource Settled { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
    }
    private readonly Dictionary<string, NativeTransfer> _native = [];
    private readonly HashSet<string> _changingNative = new(StringComparer.Ordinal);
    public Func<WorkItem, CancellationToken, Task<bool>>? ExecuteNative { get; set; }

    public static bool IsAttachmentBundle(WorkItem work) =>
        work.MediaKind is "voice" or "article" or "mixed" || work.RawJson["downloadScope"] != null;

    public async Task EnqueueNativeAsync(WorkItem work, IReadOnlyList<ChapterInfo> chapters,
        VideoLines? lines = null, uint? index = null)
    {
        var settings = AppSettings.Instance;
        lock (_lock) if (_suspended) throw new OperationCanceledException();
        await Task.Run(() =>
        {
            using var store = ProgressStore.OpenWindowsDatabase(AppPaths.DatabaseFile);
            var book = new DownloadBook(work.Source, work.Id, work.Title, work.MediaKind, work.Category,
                work.Cover, work.RawJson["singleChapterId"]?.ToString());
            if (IsAttachmentBundle(work))
                store.EnqueueAttachmentBundle(book, work.RawJson["voiceRoot"]?.ToJsonString(),
                    work.RawJson["downloadScope"]?.ToJsonString(), settings.DownloadDirectory);
            else store.EnqueueDownload(book, chapters.Select(c => new OfflineChapter(c.Id, c.Title)).ToArray(),
                settings.DownloadDirectory, lines, index);
        });
        await RefreshNativeAsync(work);
        PumpQueue();
    }

    public Task SetNativeQueuedAsync(WorkItem work, bool resume) => ChangeNativeAsync(work, resume);
    public Task RemoveNativeAsync(WorkItem work) => ChangeNativeAsync(work, null);

    public Task RetryDeletionAsync(StoredMovie movie) =>
        ChangeNativeAsync(movie.Work, null, movie.PendingDeletion ?? throw new InvalidOperationException());

    private async Task ChangeNativeAsync(WorkItem work, bool? resume, long? retry = null)
    {
        NativeTransfer? active;
        lock (_lock)
        {
            if (_suspended || !_changingNative.Add(work.Uid)) throw new OperationCanceledException();
            _native.TryGetValue(work.Uid, out active);
        }
        try
        {
            if (resume != true) active?.Cancel.Cancel();
            if (active != null) await active.Settled.Task;
            var removed = await Task.Run(() =>
            {
                using var store = ProgressStore.OpenWindowsDatabase(AppPaths.DatabaseFile);
                if (retry is long stamp) return store.RetryDownloadDeletion(work.Source, work.Id, stamp);
                if (resume.HasValue)
                {
                    store.SetDownloadQueued(work.Source, work.Id, resume.Value);
                    return false;
                }
                if (!store.DeleteDownload(work.Source, work.Id, [])) throw new IOException();
                return true;
            });
            if (!removed) await RefreshNativeAsync(work);
            else
            {
                lock (_lock) _movies = _movies.Where(m => m.Work.Uid != work.Uid).ToArray();
                TasksChanged?.Invoke();
            }
        }
        catch when (!resume.HasValue && !retry.HasValue)
        {
            // A failed file operation can leave an already committed deletion intent.
            await RefreshNativeAsync(work);
            throw;
        }
        finally
        {
            lock (_lock) _changingNative.Remove(work.Uid);
            PumpQueue();
        }
    }

    private async Task RefreshNativeAsync(WorkItem work, DownloadStatus? force = null)
    {
        var item = await _db.ReadAsync<StoredMovie?>(async connection =>
        {
            await using var command = connection.CreateCommand();
            command.CommandText = "SELECT uid,source,json,dir,created_at FROM download_tasks WHERE uid=$id";
            command.Parameters.AddWithValue("$id", work.Uid);
            await using var reader = await command.ExecuteReaderAsync();
            if (!await reader.ReadAsync()) return null;
            ReadRecord(reader, out var row);
            return row;
        }, CancellationToken.None).ConfigureAwait(false);
        if (item == null) throw new InvalidDataException();
        if (force != null && item.Status != DownloadStatus.Completed) item = item with { Status = force.Value };
        lock (_lock) _movies = _movies.Where(m => m.Work.Uid != work.Uid).Prepend(item).ToArray();
        TasksChanged?.Invoke();
    }

    private async Task RunNativeAsync(NativeTransfer job)
    {
        var work = job.Work;
        try
        {
            await RefreshNativeAsync(work, DownloadStatus.Running);
            var execute = ExecuteNative ?? throw new InvalidOperationException();
            var done = await execute(work, job.Cancel.Token).ConfigureAwait(false);
            // A busy slot or updated line choice returns false. Re-read the persisted state.
            if (!done) await Task.Delay(750, job.Cancel.Token).ConfigureAwait(false);
            await RefreshNativeAsync(work);
        }
        catch
        {
            var status = job.Cancel.IsCancellationRequested ? DownloadStatus.Paused : DownloadStatus.Failed;
            lock (_lock)
            {
                if (_suspended) status = DownloadStatus.Queued;
                _movies = _movies.Select(m => m.Work.Uid == work.Uid ? m with { Status = status } : m).ToArray();
            }
            TasksChanged?.Invoke();
        }
        finally
        {
            lock (_lock)
            {
                _native.Remove(work.Uid);
                ReleaseSite(work.Source);
                job.Settled.TrySetResult();
            }
            PumpQueue();
        }
    }
}
