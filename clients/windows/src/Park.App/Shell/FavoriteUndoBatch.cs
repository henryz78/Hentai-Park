using Park.Core.Configuration;
using Park.Core.Localization;
using Park.Native.Bindings;

namespace Park.App.Shell;

internal interface IUndoBatch
{
    int Count { get; }
    string Message { get; }
    string FailureKey { get; }
}

internal abstract class UndoBatch<T>(T first, long now) : IUndoBatch where T : class
{
    private readonly List<T> _changes = [first];
    private long _last = now;
    public int Count => _changes.Count;
    public abstract string Message { get; }
    public abstract string FailureKey { get; }
    protected T Latest => _changes[^1];
    protected abstract bool SameKind(T next);
    protected abstract bool SameTarget(T current, T next);

    internal void ForgetWhere(Predicate<T> matches) => _changes.RemoveAll(matches);
    internal void RemoveSuperseded(T next) => _changes.RemoveAll(change => SameTarget(change, next));
    internal void Forget(T completed) => _changes.RemoveAll(change => ReferenceEquals(change, completed));

    internal bool TryAppend(T change, long timestamp)
    {
        if (Count is 0 or >= 8 || !SameKind(change) || timestamp - _last > 3500) return false;
        _changes.Add(change);
        _last = timestamp;
        return true;
    }

    // A batch may be invalidated part way through by locking or switching privacy modes.
    internal async Task<int> RestoreAsync(Func<T, Task<bool>> restore, Func<bool> available)
    {
        var failed = 0;
        foreach (var change in _changes)
        {
            if (!available()) break;
            try { if (!await restore(change)) failed++; }
            catch (Exception) { failed++; }
        }
        return failed;
    }
}

internal sealed class FavoriteUndoBatch(FavoriteUndo first, long now) : UndoBatch<FavoriteUndo>(first, now)
{
    internal bool Added { get; } = first.Favorite;
    protected override bool SameKind(FavoriteUndo next) => next.Favorite == Added;
    protected override bool SameTarget(FavoriteUndo current, FavoriteUndo next) =>
        current.Source == next.Source && current.Work == next.Work;
    public override string Message => Count == 1
        ? L.Tr(Added ? "已在本地收藏" : "已取消本地收藏")
        : L.Tr(Added ? "已收藏 {count} 项" : "已取消收藏 {count} 项", new Dictionary<string, object?> { ["count"] = Count });
    public override string FailureKey => "有 {count} 项未能撤销，请核对收藏。";
}

internal sealed record BlockEdit(AppSettings.BlockChange Change, string Source, string Name)
{
    internal bool SameTarget(BlockEdit other) => Change.Authors == other.Change.Authors && Change.Identity == other.Change.Identity;
    internal string Description => L.Tr(Change.Authors ? "已屏蔽作者" : "已屏蔽作品") + " · " + Name;
}

internal sealed class BlockUndoBatch(BlockEdit first, long now) : UndoBatch<BlockEdit>(first, now)
{
    protected override bool SameKind(BlockEdit next) => Latest.Change.Authors == next.Change.Authors;
    protected override bool SameTarget(BlockEdit current, BlockEdit next) => current.SameTarget(next);
    public override string Message => Count == 1 ? Latest.Description :
        L.Tr(Latest.Change.Authors ? "已屏蔽作者 · {count}" : "已屏蔽作品 · {count}", new Dictionary<string, object?> { ["count"] = Count });
    public override string FailureKey => "有 {count} 项未能撤销，请核对屏蔽规则。";
}
