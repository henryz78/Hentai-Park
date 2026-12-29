namespace Park.App.Views;

internal static class PlaybackClock
{
    internal static string FormatTime(double seconds)
    {
        if (!double.IsFinite(seconds) || seconds < 0) return "0:00";
        var value = TimeSpan.FromSeconds(seconds);
        return value.TotalHours >= 1 ? $"{(int)value.TotalHours}:{value.Minutes:00}:{value.Seconds:00}" : value.ToString(@"m\:ss");
    }
}
