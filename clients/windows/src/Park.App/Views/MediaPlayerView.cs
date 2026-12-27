using System.Runtime.InteropServices.WindowsRuntime;
using Microsoft.UI.Text;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Animation;
using Microsoft.UI.Xaml.Media.Imaging;
using Park.App.Controls;
using Park.App.Interop;
using Park.App.Services;
using Park.App.Shell;
using Park.App.Theme;
using Park.Core.Configuration;
using Park.Core.Localization;
using Park.Core.Models;
using Park.Library;
using Windows.Media.Core;
using Windows.Storage.Streams;
using Windows.System;

namespace Park.App.Views;

internal static class MediaPlayerView
{
    // Only the playlist owns embedded replacement. A tab route must not retain
    // controls from the previous episode or the previous player's event handlers.
    internal static void Open(MainWindow window, WorkDetail detail, ChapterInfo episode, int position,
        bool offline = false, bool replace = false, AppSettings.PlaybackHistoryScope? scope = null,
        Action<FrameworkElement>? embedded = null, VoiceTimeline? timeline = null,
        (double Volume, bool Muted, double Rate)? preferences = null, bool clean = false)
    {
        FrameworkElement Create() => CreateMediaPlayerView(detail, episode.Id, episode.Title,
            position, window, offline, scope, embedded, timeline, preferences, clean);
        if (embedded is null) window.NavigatePrimary(Create, recordHistory: !replace);
        else embedded(Create());
    }

    public static FrameworkElement CreateMediaPlayerView(
        WorkDetail detail,
        string episodeId,
        string episodeTitle,
        int startPositionSec,
        MainWindow hostWindow, bool offline = false, AppSettings.PlaybackHistoryScope? queueScope = null,
        Action<FrameworkElement>? replaceEpisode = null, VoiceTimeline? timeline=null,
        (double Volume, bool Muted, double Rate)? previousPlayback = null, bool videoOnly = false)
    {
        if(detail.Item.MediaKind=="voice" && !offline)timeline??=new();
        var c = ParkTheme.Current;
        var rootGrid = new ReaderSurface { ColumnSpacing = 18, Padding = new Thickness(20, 14, 20, 20), IsTabStop = true };
        rootGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        rootGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(280) });

        var stageCol = new Grid { RowSpacing = 12 };
        stageCol.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });
        stageCol.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });

        var liveSource = offline ? null : AppHost.Instance.Sources.GetSource(detail.Item.Source);
        var isShort = liveSource?.Manifest.Category is "shortvideo" or "aiDrama";
        var isLive = liveSource?.Manifest.Category == "live" && liveSource.Manifest.Capabilities.Videos;
        var playerElement = new MediaPlayerElement
        {
            AreTransportControlsEnabled = true,
            TransportControls = new MediaTransportControls
            {
                IsPlaybackRateButtonVisible = !isLive,
                IsPlaybackRateEnabled = !isLive,
                IsSeekBarVisible = !isLive,
                IsSeekEnabled = !isLive,
                IsFastForwardButtonVisible = false,
                IsFastRewindButtonVisible = false
            },
            AutoPlay = false,
            HorizontalAlignment = HorizontalAlignment.Stretch,
            VerticalAlignment = VerticalAlignment.Stretch,
        };

        playerElement.Resources["SliderHorizontalThumbWidth"] = 12.0;
        playerElement.Resources["SliderHorizontalThumbHeight"] = 12.0;
        var audio = new DesktopAudio(playerElement, hostWindow);
        if (previousPlayback is { } prefs)
        {
            audio.Player.Volume = prefs.Volume;
            audio.Player.IsMuted = prefs.Muted;
        }
        double savedPlaybackRate = 1.0;
        uint? speedPointer = null;
        (double, bool, double) CapturePlayback() => (audio.Player.Volume, audio.Player.IsMuted,
            speedPointer == null ? audio.Player.PlaybackSession.PlaybackRate : savedPlaybackRate);
        var videoFrame = new Border
        {
            Background = new SolidColorBrush(Windows.UI.Color.FromArgb(255, 0, 0, 0)),
            CornerRadius = new CornerRadius(12),
            Child = playerElement,
        };
        stageCol.Children.Add(videoFrame);

        var controlsBar = new FlowWrapPanel { HorizontalSpacing = 8, VerticalSpacing = 8 };
        var playingTitle = ParkKit.SerifHeader($"{detail.Item.Title} · {episodeTitle}", 18);
        playingTitle.MaxLines = 1;
        playingTitle.TextTrimming = TextTrimming.CharacterEllipsis;

        var pipBtn = ParkKit.TonalButton(L.Tr("置顶画中画"), "\uE8A7", onClick: () => hostWindow.TogglePlayerOverlay(videoFrame));
        var epSidebar = new ScrollViewer();
        var theater = false;
        var episodes = detail.Item.MediaKind == "article"
            ? new List<ChapterInfo> { new(episodeId, episodeTitle) }
            : detail.EffectiveChapters.ToList();
        var clean = isShort && videoOnly;
        var theaterBtn = ParkKit.TonalButton(L.Tr("剧场宽屏"), "\uE740");
        var cleanBtn = ParkKit.TonalButton(L.Tr(clean ? "带信息" : "仅视频"));
        cleanBtn.Click += (_, _) =>
        {
            clean = !clean;
            ParkKit.SetTonalButtonLabel(cleanBtn, L.Tr(clean ? "带信息" : "仅视频"));
            ArrangeEpisodes();
        };
        theaterBtn.Click += (_, _) =>
        {
            theater = !theater;
            ArrangeEpisodes();
        };
        if (isShort) controlsBar.Children.Add(cleanBtn);
        controlsBar.Children.Add(pipBtn);
        controlsBar.Children.Add(theaterBtn);
        controlsBar.Children.Add(playingTitle);
        Grid.SetRow(controlsBar, 1);
        stageCol.Children.Add(controlsBar);
        rootGrid.Children.Add(stageCol);

        var episodeIndex = episodes.FindIndex(item => item.Id == episodeId);
        var switching = false;
        async Task SelectEpisode(int index, bool auto = false)
        {
            if (switching || index < 0 || index >= episodes.Count || index == episodeIndex ||
                    !hostWindow.OwnsActivePage(rootGrid) || (auto && !hostWindow.IsActiveWindow)) return;
            var selected = episodes[index];
            switching = true;
            try
            {
                var progress = await AppHost.Instance.Library.GetChapterProgressAsync(detail.Item.Source, detail.Item.Id);
                if (!hostWindow.OwnsActivePage(rootGrid) || (auto && !hostWindow.IsActiveWindow)) return;
                var prefs = CapturePlayback();
                var position = auto ? 0 : progress.GetValueOrDefault(selected.Id)?.Position ?? 0;
                Open(hostWindow, detail, selected, position, offline, true, queueScope, replaceEpisode, timeline, prefs, clean);
            }
            catch (Exception error) { Park.Core.Diagnostics.AppLog.Instance.Error(error, action: "videos"); }
            finally { switching = false; }
        }
        var epRows = episodes.Select((ep, index) => (UIElement)ParkKit.TonalButton(
            ep.Title, selected: ep.Id == episodeId, onClick: async () => await SelectEpisode(index)));
        if (isShort && episodeIndex >= 0 && episodeIndex + 1 < episodes.Count)
            audio.Player.MediaEnded += (_, _) => rootGrid.DispatcherQueue.TryEnqueue(() => _ = SelectEpisode(episodeIndex + 1, true));
        epSidebar.Content = ParkKit.RowGroupCard(L.Tr(detail.Item.MediaKind == "voice" ? "当前曲目" : "选集"), epRows);
        rootGrid.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });
        rootGrid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        void ArrangeEpisodes()
        {
            var narrow = rootGrid.ActualWidth < 840;
            var hideEpisodes = clean || theater || isLive || episodes.Count < 2;
            playingTitle.Visibility = clean ? Visibility.Collapsed : Visibility.Visible;
            theaterBtn.Visibility = clean || isLive || episodes.Count < 2 ? Visibility.Collapsed : Visibility.Visible;
            pipBtn.Visibility = clean || detail.Item.MediaKind == "voice" ? Visibility.Collapsed : Visibility.Visible;
            rootGrid.ColumnSpacing = narrow || hideEpisodes ? 0 : 18;
            rootGrid.ColumnDefinitions[1].Width = new GridLength(narrow || hideEpisodes ? 0 : 280);
            Grid.SetRow(epSidebar, narrow ? 1 : 0);
            Grid.SetColumn(epSidebar, narrow ? 0 : 1);
            epSidebar.MaxHeight = narrow ? rootGrid.ActualHeight * .32 : double.PositiveInfinity;
            epSidebar.Visibility = hideEpisodes ? Visibility.Collapsed : Visibility.Visible;
        }
        rootGrid.SizeChanged += (_, _) => ArrangeEpisodes();
        rootGrid.RefreshLabels = () =>
        {
            ParkKit.SetTonalButtonLabel(cleanBtn, L.Tr(clean ? "带信息" : "仅视频"));
            ParkKit.SetTonalButtonLabel(pipBtn, L.Tr("置顶画中画"));
            ParkKit.SetTonalButtonLabel(theaterBtn, L.Tr("剧场宽屏"));
            epSidebar.Content = ParkKit.RowGroupCard(L.Tr(detail.Item.MediaKind == "voice" ? "当前曲目" : "选集"), epRows);
        };
        Grid.SetColumn(epSidebar, 1);
        rootGrid.Children.Add(epSidebar);

        Park.Native.VideoPlayback? playback = null;
        var historyScope = queueScope ?? AppSettings.Instance.BeginPlaybackHistory();
        void Skip(double seconds)
        {
            var session = audio.Player.PlaybackSession;
            if (isLive || !session.CanSeek || session.NaturalDuration <= TimeSpan.Zero) return;
            session.Position = TimeSpan.FromSeconds(Math.Clamp(session.Position.TotalSeconds + seconds, 0, session.NaturalDuration.TotalSeconds));
        }
        rootGrid.PreviewKeyDown += (_, e) =>
        {
            if (videoFrame.Child != playerElement || !ReaderSurface.AcceptsShortcut(hostWindow, e)) return;
            var mp = audio.Player;
            bool first = !e.KeyStatus.WasKeyDown;
            switch (e.Key)
            {
                case VirtualKey.Left or VirtualKey.Right:
                    Skip(e.Key == VirtualKey.Right ? 10 : -10);
                    break;
                case VirtualKey.Space or VirtualKey.K:
                    if (!first) break;
                    if (mp.PlaybackSession.PlaybackState == Windows.Media.Playback.MediaPlaybackState.Playing) mp.Pause();
                    else audio.Play();
                    break;
                case VirtualKey.Up or VirtualKey.Down:
                    mp.IsMuted = false;
                    mp.Volume = Math.Clamp(mp.Volume + (e.Key == VirtualKey.Up ? .05 : -.05), 0, 1);
                    break;
                case VirtualKey.M:
                    if (first) mp.IsMuted = !mp.IsMuted;
                    break;
                case VirtualKey.PageUp or VirtualKey.PageDown when isShort && episodeIndex >= 0:
                    if (first) _ = SelectEpisode(episodeIndex + (e.Key == VirtualKey.PageDown ? 1 : -1));
                    break;
                case VirtualKey.T:
                    if (first) { theater = !theater; ArrangeEpisodes(); }
                    break;
                case VirtualKey.F:
                    if (first) NativeWindowHelper.ToggleFullScreen(hostWindow);
                    break;
                case VirtualKey.Escape when hostWindow.AppWindow.Presenter.Kind == Microsoft.UI.Windowing.AppWindowPresenterKind.FullScreen:
                    if (first) NativeWindowHelper.ToggleFullScreen(hostWindow);
                    break;
                default: return;
            }
            e.Handled = true;
        };

        bool OnPicture(object source)
        {
            if (videoFrame.Child != playerElement || hostWindow.IsGated || !hostWindow.IsActiveWindow) return false;
            for (var node = source as DependencyObject; node != null && node != videoFrame; node = VisualTreeHelper.GetParent(node))
                if (node is Microsoft.UI.Xaml.Controls.Primitives.ButtonBase or Slider or ComboBox or TextBox) return false;
            return true;
        }
        long lastStep = 0;
        videoFrame.PointerWheelChanged += (_, e) =>
        {
            if (!OnPicture(e.OriginalSource)) return;
            var point = e.GetCurrentPoint(videoFrame);
            var delta = point.Properties.MouseWheelDelta;
            if (delta == 0 || point.Properties.IsHorizontalMouseWheel) return;
            if (isShort && episodes.Count > 1 && episodeIndex >= 0)
            {
                if (Environment.TickCount64 - lastStep < 400) return;
                lastStep = Environment.TickCount64;
                _ = SelectEpisode(episodeIndex - Math.Sign(delta));
            }
            else
            {
                audio.Player.IsMuted = false;
                audio.Player.Volume = Math.Clamp(audio.Player.Volume + Math.Sign(delta) * .05, 0, 1);
            }
            e.Handled = true;
        };
        videoFrame.DoubleTapped += (_, e) =>
        {
            if (!OnPicture(e.OriginalSource) || videoFrame.ActualWidth <= 0) return;
            var x = e.GetPosition(videoFrame).X / videoFrame.ActualWidth;
            if (x < .2 || x > .8) Skip(x < .2 ? -5 : 5);
            else if (audio.Player.PlaybackSession.PlaybackState == Windows.Media.Playback.MediaPlaybackState.Playing)
                audio.Player.Pause();
            else audio.Play();
            e.Handled = true;
        };
        void EndTemporarySpeed()
        {
            if (speedPointer is null) return;
            speedPointer = null;
            if (playerElement.MediaPlayer is { } mp) mp.PlaybackSession.PlaybackRate = savedPlaybackRate;
            videoFrame.ReleasePointerCaptures();
        }
        videoFrame.AddHandler(UIElement.PointerPressedEvent, new PointerEventHandler((_, e) =>
        {
            if (!isLive && OnPicture(e.OriginalSource) && speedPointer is null && e.GetCurrentPoint(videoFrame).Properties.IsRightButtonPressed &&
                playerElement.MediaPlayer is { } mp && mp.PlaybackSession.PlaybackState==Windows.Media.Playback.MediaPlaybackState.Playing &&
                videoFrame.CapturePointer(e.Pointer))
            {
                speedPointer = e.Pointer.PointerId;
                savedPlaybackRate = mp.PlaybackSession.PlaybackRate;
                mp.PlaybackSession.PlaybackRate = 2.0;
                e.Handled = true;
            }
        }),true);
        void EndPointer(object sender, PointerRoutedEventArgs args)
        {
            if (args.Pointer.PointerId == speedPointer) EndTemporarySpeed();
        }
        videoFrame.AddHandler(UIElement.PointerReleasedEvent,new PointerEventHandler(EndPointer),true);
        videoFrame.PointerCaptureLost += EndPointer;
        videoFrame.PointerCanceled += EndPointer;

        var cancellation = new CancellationTokenSource();
        var token = cancellation.Token;
        if(timeline!=null){
            void Jump(ChapterInfo chapter,int pos){
                if (!hostWindow.OwnsActivePage(rootGrid) || token.IsCancellationRequested) return;
                if(chapter.Id==episodeId){
                    if(audio.Player.PlaybackSession.CanSeek)audio.Player.PlaybackSession.Position=TimeSpan.FromSeconds(pos);
                    return;
                }
                Open(hostWindow, detail, chapter, pos, offline, true, queueScope, replaceEpisode, timeline, CapturePlayback());
            }
            timeline.Attach(controlsBar,audio.Player,detail,episodeId,Jump,token);
        }
        if (!isLive && detail.Item.MediaKind == "video" &&
            liveSource?.Manifest.RawManifest["capabilities"]?["danmaku"]?.GetValue<bool>() == true)
        {
            var canvas = new Canvas { IsHitTestVisible = false };
            stageCol.Children.Add(canvas);
            var toggle = new Microsoft.UI.Xaml.Controls.Primitives.ToggleButton { Content = L.Tr("弹幕") };
            controlsBar.Children.Add(toggle);
            var timer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(33) };
            var lines = new List<(double Time, int Lane, string Text)>();
            var labels = new List<TextBlock>();
            CancellationTokenSource? current = null;
            void Stop()
            {
                timer.Stop();
                current?.Cancel();
                current?.Dispose();
                current = null;
                lines.Clear();
                canvas.Children.Clear();
                labels.Clear();
            }
            timer.Tick += (_, _) =>
            {
                var now = audio.Player.PlaybackSession.Position.TotalSeconds;
                var width = canvas.ActualWidth;
                canvas.Clip = new RectangleGeometry { Rect = new Windows.Foundation.Rect(0,0,width,canvas.ActualHeight) };
                int lo = 0, hi = lines.Count;
                while (lo < hi)
                {
                    int mid = (lo + hi) / 2;
                    if (lines[mid].Time <= now - 6) lo = mid + 1; else hi = mid;
                }
                int shown = 0;
                for (int i = lo; i < lines.Count && lines[i].Time <= now; i++)
                {
                    var row = lines[i];
                    if (shown == labels.Count)
                    {
                        var label = new TextBlock { FontSize = 18, FontWeight = FontWeights.SemiBold,
                            Foreground = new SolidColorBrush(Microsoft.UI.Colors.White) };
                        labels.Add(label);
                        canvas.Children.Add(label);
                    }
                    var text = labels[shown++];
                    text.Visibility = Visibility.Visible;
                    if (text.Text != row.Text) text.Text = row.Text;
                    Canvas.SetTop(text, 12 + 28 * row.Lane);
                    Canvas.SetLeft(text, width - (width + text.ActualWidth) * (now - row.Time) / 6);
                }
                for (;shown < labels.Count;shown++) labels[shown].Visibility = Visibility.Collapsed;
            };
            toggle.Click += async (_, _) =>
            {
                Stop();
                toggle.Content = L.Tr("弹幕");
                if (toggle.IsChecked != true || token.IsCancellationRequested) return;
                current = CancellationTokenSource.CreateLinkedTokenSource(token);
                var ct = current.Token;
                try
                {
                    var rows = await AppHost.Instance.Sources.TimedMessagesAsync(detail.Item.Source, detail.Item.Id, episodeId, ct);
                    if (ct.IsCancellationRequested) return;
                    lines = rows;
                    if (lines.Count > 0) timer.Start();
                }
                catch (Exception) when (ct.IsCancellationRequested) { }
                catch (Exception) { toggle.IsChecked = false; toggle.Content = L.Tr("重试弹幕"); }
            };
            canvas.Unloaded += (_, _) => { Stop(); toggle.IsChecked = false; };
        }
        if(isLive && liveSource?.Manifest.RawManifest["capabilities"]?["liveChat"]?.ToString().Equals("true",StringComparison.OrdinalIgnoreCase)==true)
            VoiceTimeline.Chat(controlsBar,detail.Item,hostWindow,token);
        if(isLive){
            var manager=AppHost.Instance.LiveCaptures;var button=ParkKit.TonalButton(L.Tr("开始录制"));var note=new TextBlock{VerticalAlignment=VerticalAlignment.Center,TextWrapping=TextWrapping.Wrap};
            controlsBar.Children.Add(button);controlsBar.Children.Add(note);
            var timer=new DispatcherTimer{Interval=TimeSpan.FromMilliseconds(500)};bool changing=false;string? startedHere=null;
            void Refresh(){
                var mine=manager.FindRoom(detail.Item.Source,detail.Item.Id)!=null;
                if(startedHere!=null&&!mine&&manager.Failed(startedHere))note.Text=L.Tr("录制失败，已保存已有内容");
                ParkKit.SetTonalButtonLabel(button,L.Tr(mine?"停止录制":"开始录制"));button.IsEnabled=!changing&&(mine||playback?.OffersRecording==true);
            }
            timer.Tick+=(_,_)=>Refresh();rootGrid.Loaded+=(_,_)=>{Refresh();timer.Start();};rootGrid.Unloaded+=(_,_)=>timer.Stop();
            button.Click+=async(_,_)=>{
                if(changing||token.IsCancellationRequested)return;
                changing=true;Refresh();
                try{
                    var job=manager.FindRoom(detail.Item.Source,detail.Item.Id);
                    if(job!=null){if(await manager.StopAsync(job))note.Text=L.Tr("录制已完成");}
                    else if(playback is {} selected){
                        startedHere=await manager.StartAsync(detail.Item.Source,detail.Item.Id,
                            ct=>selected.HasUnusedCaptureGrant?selected.CreateCaptureAsync(AppPaths.DatabaseFile,detail.Item.Title,AppSettings.Instance.DownloadDirectory,ct):
                                AppHost.Instance.Sources.RenewLiveCaptureAsync(detail.Item,AppSettings.Instance.DownloadDirectory,ct),token);
                        if(!token.IsCancellationRequested)note.Text=L.Tr("已开始录制，可在下载页管理");
                    }
                }catch(OperationCanceledException)when(token.IsCancellationRequested){}
                catch{if(!token.IsCancellationRequested)note.Text=L.Tr("录制失败，已保存已有内容");}
                finally{changing=false;if(!token.IsCancellationRequested)Refresh();}
            };
        }
        var opened = false;
        void Opened(Windows.Media.Playback.MediaPlayer sender, object args) => rootGrid.DispatcherQueue.TryEnqueue(() =>
        {
            if (token.IsCancellationRequested) return;
            opened = true;
            if (!isLive && previousPlayback is { Rate: > 0 } prior)
                sender.PlaybackSession.PlaybackRate = prior.Rate;
            if (!isLive && startPositionSec > 0 && sender.PlaybackSession.CanSeek)
                sender.PlaybackSession.Position = TimeSpan.FromSeconds(startPositionSec);
            if (hostWindow.OwnsActivePage(rootGrid)) audio.Play();
        });
        audio.Player.MediaOpened += Opened;
        void SavePosition()
        {
            if (!isLive && opened && playerElement.MediaPlayer is { } mp)
            {
                var posSec = (int)mp.PlaybackSession.Position.TotalSeconds;
                var durSec = (int)mp.PlaybackSession.NaturalDuration.TotalSeconds;
                Park.Core.Lifecycle.PendingDisposals.Instance.Add(AppHost.Instance.Library.RecordPlaybackPositionAsync(detail.Item, episodeId, episodeTitle, posSec, durSec, false, historyScope: historyScope));
            }
        }
        void PlaybackWindowActivity(object sender, WindowActivatedEventArgs e)
        {
            if (e.WindowActivationState != WindowActivationState.Deactivated) return;
            EndTemporarySpeed();
            SavePosition();
        }
        void PlaybackTabChanged()
        {
            if (hostWindow.OwnsActivePage(rootGrid)) return;
            EndTemporarySpeed();
            if (detail.Item.MediaKind == "voice" && !AppSettings.Instance.VoiceBackgroundPlayback)
                audio.Player.Pause();
            SavePosition();
        }
        rootGrid.Loaded += (_, _) =>
        {
            hostWindow.Activated += PlaybackWindowActivity;
            hostWindow.ActiveTabChanged += PlaybackTabChanged;
        };
        rootGrid.Unloaded += (_, _) =>
        {
            cancellation.Cancel();
            hostWindow.Activated -= PlaybackWindowActivity;
            hostWindow.ActiveTabChanged -= PlaybackTabChanged;
            audio.Player.MediaOpened -= Opened;
            EndTemporarySpeed();
            SavePosition();
            if (detail.Item.MediaKind == "voice" && opened && audio.Active && playback != null &&
                !switching && !hostWindow.IsGated && AppSettings.Instance.VoiceBackgroundPlayback &&
                audio.Player.PlaybackSession.PlaybackState is Windows.Media.Playback.MediaPlaybackState.Playing
                    or Windows.Media.Playback.MediaPlaybackState.Buffering)
            {
                hostWindow.VoiceBar.Adopt(audio, playback, detail.Item, episodeId, episodeTitle, historyScope);
                playback = null;
                return;
            }
            audio.Dispose();
            // Revoking a native playback session can wait for outstanding network work.
            if (playback is { } old)
            {
                playback = null;
                Park.Core.Lifecycle.PendingDisposals.Instance.Add(Task.Run(old.Dispose));
            }
        };

        Task StartPlayer(SiteVerification? resume = null) => Task.Run(async () =>
        {
            try
            {
                Park.Native.VideoPlayback session;
                if (offline)
                    session = await Park.Native.VideoPlayback.OpenOfflineAsync(AppPaths.DatabaseFile,
                        new Park.Native.Bindings.ChapterKey(detail.Item.Source, detail.Item.Id, episodeId), token);
                else
                {
                    var sources = AppHost.Instance.Sources;
                    var key = detail.Item.Source;
                    var script = sources.GetSource(key)?.ScriptSha256 ?? throw new InvalidOperationException();
                    var result = await sources.OpenPlayerAsync(key, detail.Item.Id, episodeId, token, resume);
                    if (result.Web is { } web)
                    {
                        if (!rootGrid.DispatcherQueue.TryEnqueue(async () =>
                        {
                            await WebVideoView.ShowAsync(hostWindow, videoFrame, web, key, script, token);
                            if (token.IsCancellationRequested) return;
                            var retry = ParkKit.PrimaryButton(L.Tr("重试"));
                            retry.HorizontalAlignment = HorizontalAlignment.Center;
                            retry.VerticalAlignment = VerticalAlignment.Center;
                            retry.Click += (_, _) =>
                            {
                                if (token.IsCancellationRequested || hostWindow.IsGated) return;
                                videoFrame.Child = playerElement;
                                _ = StartPlayer();
                            };
                            videoFrame.Child = retry;
                        })) web.Dispose();
                        return;
                    }
                    session = result.Native!;
                }
                if (!rootGrid.DispatcherQueue.TryEnqueue(() =>
                {
                    if (token.IsCancellationRequested)
                    {
                        Park.Core.Lifecycle.PendingDisposals.Instance.Add(Task.Run(session.Dispose));
                        return;
                    }
                    playback = session;
                    audio.Player.Source = MediaSource.CreateFromUri(session.Address);
                    if (hostWindow.OwnsActivePage(rootGrid)) rootGrid.Focus(FocusState.Programmatic);
                })) session.Dispose();
            }
            catch (Exception) when (token.IsCancellationRequested) { }
            catch (Exception ex)
            {
                Park.Core.Diagnostics.AppLog.Instance.Error(ex, site: detail.Item.Source, action: "videos");
                rootGrid.DispatcherQueue.TryEnqueue(() =>
                {
                    if (token.IsCancellationRequested) return;
                    if (VerificationView.Action(ex, verified =>
                    {
                        videoFrame.Child = playerElement;
                        return StartPlayer(verified);
                    }) is { } verify)
                    {
                        verify.HorizontalAlignment = HorizontalAlignment.Center;
                        verify.VerticalAlignment = VerticalAlignment.Center;
                        videoFrame.Child = verify;
                    }
                    else
                    {
                        var retry = ParkKit.PrimaryButton(L.Tr("重试"), "\uE72C", () =>
                        {
                            if (token.IsCancellationRequested || hostWindow.IsGated) return;
                            videoFrame.Child = playerElement;
                            _ = StartPlayer();
                        });
                        var failure = new StackPanel
                        {
                            Spacing = 12, Padding = new Thickness(16),
                            HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center,
                        };
                        failure.Children.Add(new TextBlock
                        {
                            Text = L.Tr(offline ? "离线文件不可用，请检查存储位置后重试" : "加载失败"),
                            Foreground = new SolidColorBrush(Microsoft.UI.Colors.White),
                            TextWrapping = TextWrapping.Wrap, TextAlignment = TextAlignment.Center,
                        });
                        retry.HorizontalAlignment = HorizontalAlignment.Center;
                        failure.Children.Add(retry);
                        videoFrame.Child = failure;
                    }
                });
            }
        });

        _ = StartPlayer();
        return rootGrid;
    }
}
