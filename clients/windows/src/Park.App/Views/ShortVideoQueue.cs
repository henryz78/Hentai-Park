using Park.Core.Models;

namespace Park.App.Views;

// Keep the source query and cursor independent of the directory's subsequent navigation.
internal sealed class ShortVideoQueue(
    IEnumerable<WorkItem> items, int page, string? cursor, bool hasMore,
    IEnumerable<string> previousCursors, Func<WorkItem, bool> visible,
    Func<int, string?, CancellationToken, Task<WorkPage>> load, Action<WorkItem> details)
{
    private readonly HashSet<string> cursors = new(previousCursors, StringComparer.Ordinal);
    private readonly HashSet<string> seen = new(items.Select(item => item.Uid), StringComparer.Ordinal);
    internal List<WorkItem> Items { get; } = items.ToList();
    internal bool AutoPlay { get; set; }
    internal bool HasMore => hasMore;
    internal void Details(WorkItem item) => details(item);

    internal static WorkDetail Detail(WorkItem item) =>
        new(item, "", "", [], null, item.RawJson["singleChapterId"]?.ToString() ?? "_", [], [], [], []);

    internal async Task<WorkDetail?> AtAsync(int index, CancellationToken token)
    {
        // Bound empty or entirely filtered pages per gesture. Manual retry can continue.
        for (var attempt = 0; index == Items.Count && hasMore && attempt < 4; ++attempt)
        {
            var result = await load(page + 1, cursor, token);
            token.ThrowIfCancellationRequested();
            page++;
            cursor = result.Cursor;
            hasMore = result.HasNext && (string.IsNullOrEmpty(cursor) || cursors.Add(cursor));
            foreach (var item in result.Sections.SelectMany(section => section.Items).Concat(result.Items))
                if (item.Source == Items[0].Source && item.MediaKind == "video" && seen.Add(item.Uid) && visible(item))
                    Items.Add(item);
        }
        return index < Items.Count && visible(Items[index]) ? Detail(Items[index]) : null;
    }
}
