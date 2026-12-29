using Park.Core.Lifecycle;

namespace Park.App.Views;

// Called on the player dispatcher. Keep only the newest sample while storage is busy.
internal sealed class PlaybackCheckpoint(Func<int, int, Task> write, Action reportError)
{
    private (int Position, int Duration)? confirmed, pending;
    private long nextSample = Environment.TickCount64 + 5000;
    private bool writing, reported;

    public void Sample(int position, int duration, bool periodic)
    {
        var now = Environment.TickCount64;
        if (periodic && now < nextSample) return;
        nextSample = now + 5000;
        pending = (position, duration);
        if (!writing) PendingDisposals.Instance.Add(FlushAsync());
    }

    private async Task FlushAsync()
    {
        writing = true;
        try
        {
            while (pending is { } sample)
            {
                pending = null;
                if (confirmed == sample) continue;
                try
                {
                    await write(sample.Position, sample.Duration);
                }
                catch
                {
                    if (pending != null) continue;
                    try { await write(sample.Position, sample.Duration); }
                    catch
                    {
                        if (!reported) reportError();
                        reported = true;
                        continue;
                    }
                }
                confirmed = sample;
                reported = false;
            }
        }
        finally { writing = false; }
    }
}
