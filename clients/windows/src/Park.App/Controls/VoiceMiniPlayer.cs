using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Park.App.Services;
using Park.App.Theme;
using Park.Core.Configuration;
using Park.Core.Lifecycle;
using Park.Core.Localization;
using Park.Core.Models;
using Windows.Media.Playback;

namespace Park.App.Controls;

// A window can own at most one detached voice track. No reader view is kept alive.
internal sealed class VoiceMiniPlayer : Grid
{
    private sealed record Track(DesktopAudio Audio, Park.Native.VideoPlayback Playback, WorkItem Work,
        string Episode, string Title, AppSettings.PlaybackHistoryScope Scope);

    private readonly TextBlock _title;
    private readonly Button _toggle;
    private Track? _current;

    internal VoiceMiniPlayer()
    {
        Visibility = Visibility.Collapsed;
        Background = ParkTheme.Current.ContainerHigh;
        Padding = new Thickness(16, 8, 16, 8);
        ColumnSpacing = 8;
        ColumnDefinitions.Add(new ColumnDefinition());
        ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        _title = new TextBlock { TextTrimming = TextTrimming.CharacterEllipsis, VerticalAlignment = VerticalAlignment.Center };
        Children.Add(_title);
        _toggle = ParkKit.TonalButton(L.Tr("暂停"), onClick: () =>
        {
            if (_current is not { } track) return;
            if (track.Audio.Player.PlaybackSession.PlaybackState == MediaPlaybackState.Playing) track.Audio.Player.Pause();
            else track.Audio.Play();
        });
        SetColumn(_toggle, 1);
        Children.Add(_toggle);
        var close = ParkKit.TonalButton(L.Tr("关闭"), onClick: Stop);
        SetColumn(close, 2);
        Children.Add(close);
    }

    internal void Adopt(DesktopAudio audio, Park.Native.VideoPlayback playback,
        WorkItem work, string episode, string title, AppSettings.PlaybackHistoryScope scope)
    {
        Stop();
        _current = new(audio, playback, work, episode, title, scope);
        _title.Text = $"{work.Title} · {title}";
        _current.Audio.Replaced = Stop;
        audio.Player.MediaEnded += Ended;
        audio.Player.MediaFailed += Failed;
        audio.Player.PlaybackSession.PlaybackStateChanged += Changed;
        audio.DetachElement();
        audio.Play();
        Visibility = Visibility.Visible;
        Changed(audio.Player.PlaybackSession, EventArgs.Empty);
    }

    private void Changed(MediaPlaybackSession session, object args) => DispatcherQueue.TryEnqueue(() =>
    {
        if (_current?.Audio.Player.PlaybackSession != session) return;
        bool playing = session.PlaybackState == MediaPlaybackState.Playing;
        ParkKit.SetTonalButtonLabel(_toggle, L.Tr(playing ? "暂停" : "播放"));
        if (session.PlaybackState == MediaPlaybackState.Paused) Save(_current);
    });

    private void Ended(MediaPlayer player, object args) => DispatcherQueue.TryEnqueue(() =>
    {
        if (_current?.Audio.Player == player) Stop();
    });
    private void Failed(MediaPlayer player, MediaPlayerFailedEventArgs args) => Ended(player, args);

    private static void Save(Track track)
    {
        var session = track.Audio.Player.PlaybackSession;
        PendingDisposals.Instance.Add(AppHost.Instance.Library.RecordPlaybackPositionAsync(track.Work,
            track.Episode, track.Title, (int)session.Position.TotalSeconds, (int)session.NaturalDuration.TotalSeconds,
            false, historyScope: track.Scope));
    }

    internal void Stop()
    {
        if (_current is not { } track) return;
        _current = null;
        Visibility = Visibility.Collapsed;
        _title.Text = "";
        var player = track.Audio.Player;
        player.MediaEnded -= Ended;
        player.MediaFailed -= Failed;
        player.PlaybackSession.PlaybackStateChanged -= Changed;
        Save(track);
        track.Audio.Dispose();
        PendingDisposals.Instance.Add(Task.Run(track.Playback.Dispose));
    }
}
