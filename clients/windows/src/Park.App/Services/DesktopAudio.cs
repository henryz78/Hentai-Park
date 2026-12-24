using Microsoft.UI.Xaml.Controls;
using Park.App.Shell;
using Windows.Media;
using Windows.Media.Playback;

namespace Park.App.Services;

// 视频、朗读和系统媒体键共用同一音频所有者，窗口关闭时解除系统控制。
internal sealed class DesktopAudio : IDisposable
{
    private static DesktopAudio? _owner;
    private MediaPlayerElement? _element;
    internal Action? Replaced { get; set; }
    internal bool Active => _owner == this && !_disposed;
    private readonly MainWindow _window;
    private readonly Microsoft.UI.Dispatching.DispatcherQueue _dispatcher;
    private bool _disposed;
    internal MediaPlayer Player { get; } = new();

    public DesktopAudio(MediaPlayerElement element, MainWindow window)
    {
        _element = element;
        _window = window;
        _dispatcher = element.DispatcherQueue;
        Player.AutoPlay = false;
        Player.CommandManager.IsEnabled = false;
        SetTransportMetadata(false);
        element.SetMediaPlayer(Player);
        Player.PlaybackSession.PlaybackStateChanged += OnStateChanged;
    }

    public void Play()
    {
        if (_disposed || _window.IsGated) return;
        TakeOwnership();
        Player.Play();
    }

    private void TakeOwnership()
    {
        if (_owner == this) return;
        var previous = _owner;
        Pause();
        _owner = this;
        previous?.Replaced?.Invoke();
        Player.CommandManager.IsEnabled = true;
        SetTransportMetadata(true);
    }

    private void SetTransportMetadata(bool active)
    {
        var controls = Player.SystemMediaTransportControls;
        controls.IsEnabled = active;
        if (!active)
        {
            controls.DisplayUpdater.ClearAll();
            controls.DisplayUpdater.Update();
            return;
        }
        // System media surfaces are shared with the lock screen and taskbar.
        // Keep source titles, chapter names and cover art out of that surface.
        controls.DisplayUpdater.Type = MediaPlaybackType.Music;
        controls.DisplayUpdater.MusicProperties.Title = "HentaiPark";
        controls.DisplayUpdater.MusicProperties.Artist = "HentaiPark";
        controls.DisplayUpdater.Update();
    }

    private void OnStateChanged(MediaPlaybackSession session, object args)
    {
        _dispatcher.TryEnqueue(() =>
        {
            if (_disposed || session.PlaybackState != MediaPlaybackState.Playing) return;
            if (_window.IsGated) Player.Pause();
            else TakeOwnership();
        });
    }

    public static void Pause()
    {
        if (_owner is not { } current) return;
        _owner = null;
        current.Player.CommandManager.IsEnabled = false;
        current.SetTransportMetadata(false);
        current.Player.Pause();
    }

    internal void DetachElement()
    {
        _element?.SetMediaPlayer(null);
        _element = null;
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        if (_owner == this) Pause();
        Player.PlaybackSession.PlaybackStateChanged -= OnStateChanged;
        DetachElement();
        Replaced = null;
        Player.Source = null;
        Player.Dispose();
    }
}
