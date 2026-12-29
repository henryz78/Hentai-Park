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
    internal static void Open(MainWindow window, WorkDetail detail, ChapterInfo episode, double position,
        bool offline = false, bool replace = false, AppSettings.PlaybackHistoryScope? scope = null,
        Action<FrameworkElement>? embedded = null, VoiceTimeline? timeline = null,
        (double Volume, bool Muted, double Rate)? preferences = null, bool clean = false, bool startPaused = false)
    {
        FrameworkElement Create() => CreateMediaPlayerView(detail, episode.Id, episode.Title,
            position, window, offline, scope, embedded, timeline, preferences, clean, startPaused);
        if (embedded is null) window.NavigatePrimary(Create, recordHistory: !replace);
        else embedded(Create());
    }

    public static FrameworkElement CreateMediaPlayerView(
        WorkDetail detail,
        string episodeId,
        string episodeTitle,
        double startPositionSec,
        MainWindow hostWindow, bool offline = false, AppSettings.PlaybackHistoryScope? queueScope = null,
        Action<FrameworkElement>? replaceEpisode = null, VoiceTimeline? timeline=null,
        (double Volume, bool Muted, double Rate)? previousPlayback = null, bool videoOnly = false, bool startPaused = false)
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
        var episodeKind = detail.EffectiveChapters.FirstOrDefault(chapter => chapter.Id == episodeId)?.Kind;
        var isAudio = detail.Item.MediaKind == "voice" && episodeKind != "video";
        if (isAudio) stageCol.RowDefinitions[0].Height = GridLength.Auto;
        var playerElement = new MediaPlayerElement
        {
            AreTransportControlsEnabled = false,
            AutoPlay = false,
            HorizontalAlignment = HorizontalAlignment.Stretch,
            VerticalAlignment = VerticalAlignment.Stretch,
        };

        var audio = new DesktopAudio(playerElement, hostWindow);
        var opened = false;
        var historyScope = queueScope ?? AppSettings.Instance.BeginPlaybackHistory();
        var checkpoint = new PlaybackCheckpoint(
            (position, duration) => AppHost.Instance.Library.RecordPlaybackPositionAsync(
                detail.Item, episodeId, episodeTitle, position, duration, false, historyScope: historyScope),
            () => hostWindow.ShowToast(L.Tr("保存失败，请重试"), severity: InfoBarSeverity.Error));
        if (previousPlayback is { } prefs)
        {
            audio.Player.Volume = prefs.Volume;
            audio.Player.IsMuted = prefs.Muted;
        }
        double savedPlaybackRate = 1.0;
        uint? speedPointer = null;
        (double, bool, double) CapturePlayback() => (audio.Player.Volume, audio.Player.IsMuted,
            speedPointer == null ? audio.Player.PlaybackSession.PlaybackRate : savedPlaybackRate);
        var playerSurface = new Grid
        {
            RequestedTheme = isAudio ? ElementTheme.Default : ElementTheme.Dark,
            Background = isAudio ? c.Card : new SolidColorBrush(Microsoft.UI.Colors.Black),
        };
        playerSurface.Children.Add(playerElement);
        Action<double>? layoutAudio = null;
        if (isAudio)
        {
            // Keep the media session alive behind an opaque, theme-aware audio layout.
            var audioInfo = new Grid { Background = c.Card, ColumnSpacing = 18, Padding = new Thickness(20, 8, 20, 104) };
            audioInfo.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });
            audioInfo.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            audioInfo.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            audioInfo.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            var artwork = new Grid
            {
                Width = 84, Height = 84, CornerRadius = new CornerRadius(8),
                Background = c.ContainerHigh, VerticalAlignment = VerticalAlignment.Center,
            };
            var fallback = new FontIcon { Glyph = "\uE8D6", FontSize = 36, Foreground = c.Primary };
            artwork.Children.Add(fallback);
            var hasCover = !offline && !string.IsNullOrEmpty(detail.Item.Cover);
            if (hasCover && detail.Item.Cover is { Length: > 0 } url)
            {
                var cover = new Image { Stretch = Stretch.UniformToFill };
                artwork.Children.Add(cover);
                WorkCardBuilder.BindCover(liveSource?.Manifest, url, cover, fallback, detail.Item.CoverBlurred, 480);
            }
            var titles = new StackPanel { Spacing = 6, VerticalAlignment = VerticalAlignment.Center };
            var track = new TextBlock
            {
                Text = string.IsNullOrWhiteSpace(episodeTitle) ? detail.Item.Title : episodeTitle,
                FontSize = 18, FontWeight = FontWeights.SemiBold, Foreground = c.OnSurface,
                TextWrapping = TextWrapping.Wrap, TextTrimming = TextTrimming.CharacterEllipsis, MaxLines = 2,
            };
            var album = new TextBlock
            {
                Text = detail.Item.Title, Foreground = c.OnSurfaceVariant,
                TextTrimming = TextTrimming.CharacterEllipsis, MaxLines = 1,
            };
            titles.Children.Add(track);
            if (track.Text != album.Text) titles.Children.Add(album);
            layoutAudio = height =>
            {
                var stacked = height >= 400;
                Grid.SetColumn(titles, stacked ? 0 : 1);
                Grid.SetRow(titles, stacked ? 1 : 0);
                Grid.SetColumnSpan(titles, stacked ? 2 : 1);
                Grid.SetColumnSpan(artwork, stacked ? 2 : 1);
                artwork.Width = artwork.Height = stacked ? Math.Min(height - 242, hasCover ? 244 : 144) : 84;
                fallback.FontSize = stacked ? 56 : 36;
                audioInfo.Padding = stacked ? new Thickness(32, 16, 32, 126) : new Thickness(20, 8, 20, 104);
                audioInfo.RowSpacing = stacked ? 16 : 0;
                track.FontSize = stacked ? 22 : 17;
                track.TextAlignment = album.TextAlignment = stacked ? TextAlignment.Center : TextAlignment.Start;
            };
            ToolTipService.SetToolTip(titles, episodeTitle == detail.Item.Title ? episodeTitle : $"{detail.Item.Title}\n{episodeTitle}");
            Grid.SetColumn(titles, 1);
            audioInfo.Children.Add(artwork);
            audioInfo.Children.Add(titles);
            playerSurface.Children.Add(audioInfo);
        }
        var playerScrim = new Border
        {
            Height = 156,
            VerticalAlignment = VerticalAlignment.Bottom,
            IsHitTestVisible = false,
            Background = new LinearGradientBrush
            {
                StartPoint = new Windows.Foundation.Point(0.5, 0),
                EndPoint = new Windows.Foundation.Point(0.5, 1),
                GradientStops =
                {
                    new GradientStop { Color = Windows.UI.Color.FromArgb(0, 0, 0, 0), Offset = 0 },
                    new GradientStop { Color = Windows.UI.Color.FromArgb(142, 0, 0, 0), Offset = .58 },
                    new GradientStop { Color = Windows.UI.Color.FromArgb(235, 0, 0, 0), Offset = 1 },
                },
            },
        };
        if (!isAudio) playerSurface.Children.Add(playerScrim);
        var overlay = new StackPanel
        {
            VerticalAlignment = VerticalAlignment.Bottom,
            Spacing = 4,
            Padding = new Thickness(16, 0, 16, 12),
            IsHitTestVisible = true,
        };
        var positionRow = new Grid { ColumnSpacing = 10 };
        positionRow.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        positionRow.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        var seekSlider = new SeekSlider { Minimum = 0, Maximum = 1, StepFrequency = 1, MinHeight = 32, IsEnabled = false,
            Visibility = isLive ? Visibility.Collapsed : Visibility.Visible };
        Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(seekSlider, L.Tr("播放位置"));
        var timeLabel = new TextBlock
        {
            Text = isLive ? L.Tr("直播") : "0:00",
            FlowDirection = FlowDirection.LeftToRight,
            FontFamily = ParkTheme.MonoFont,
            FontSize = 13,
            Foreground = isAudio ? c.OnSurfaceVariant : new SolidColorBrush(Microsoft.UI.Colors.White),
            VerticalAlignment = VerticalAlignment.Center,
        };
        Grid.SetColumn(seekSlider, 0);
        Grid.SetColumn(timeLabel, isLive ? 0 : 1);
        positionRow.Children.Add(seekSlider);
        positionRow.Children.Add(timeLabel);
        overlay.Children.Add(positionRow);
        var actionRow = new Grid { ColumnSpacing = 4 };
        actionRow.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        actionRow.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        actionRow.ColumnDefinitions.Add(new ColumnDefinition { Width = isAudio ? new GridLength(1, GridUnitType.Star) : GridLength.Auto });
        var leading = new StackPanel { Orientation = Orientation.Horizontal, VerticalAlignment = VerticalAlignment.Center, Spacing = 4 };
        var transport = new StackPanel { Orientation = Orientation.Horizontal, VerticalAlignment = VerticalAlignment.Center, Spacing = 6 };
        var secondary = new StackPanel { Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Right, VerticalAlignment = VerticalAlignment.Center };
        Grid.SetColumn(transport, 1);
        Grid.SetColumn(secondary, 2);
        actionRow.Children.Add(leading);
        actionRow.Children.Add(transport);
        actionRow.Children.Add(secondary);
        static void NameControl(FrameworkElement control, string label)
        {
            ToolTipService.SetToolTip(control, label);
            Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(control, label);
        }
        Button MediaIconButton(string glyph, string label, Action? action = null)
        {
            var button = new Button
            {
                Content = new FontIcon { Glyph = glyph, FontSize = 19 },
                Background = new SolidColorBrush(Microsoft.UI.Colors.Transparent),
                BorderThickness = new Thickness(0),
                Padding = new Thickness(0),
                Width = 40, Height = 40,
            };
            NameControl(button, label);
            if (action != null) button.Click += (_, _) => action();
            return button;
        }
        void TogglePlayback()
        {
            if (audio.Player.PlaybackSession.PlaybackState == Windows.Media.Playback.MediaPlaybackState.Playing)
            {
                audio.Player.Pause();
                SavePosition();
            }
            else audio.Play();
        }
        void ToggleMute()
        {
            if (audio.Player.Volume == 0)
            {
                audio.Player.Volume = .5;
                audio.Player.IsMuted = false;
            }
            else audio.Player.IsMuted = !audio.Player.IsMuted;
        }
        var playButton = MediaIconButton("\uE768", L.Tr("播放"), TogglePlayback);
        var muteButton = MediaIconButton("\uE767", L.Tr("静音"), ToggleMute);
        var fullButton = MediaIconButton("\uE740", L.Tr("全屏"), () => NativeWindowHelper.ToggleFullScreen(hostWindow));
        if (isAudio) fullButton.Visibility = Visibility.Collapsed;
        if (!isAudio) leading.Children.Add(playButton);
        leading.Children.Add(muteButton);
        var volumeSlider = new Slider { Minimum = 0, Maximum = 1, StepFrequency = .05, Width = 110, Value = audio.Player.Volume, VerticalAlignment = VerticalAlignment.Center };
        var syncingVolume = false;
        NameControl(volumeSlider, L.Tr("音量"));
        volumeSlider.FlowDirection = FlowDirection.LeftToRight;
        volumeSlider.ValueChanged += (_, e) =>
        {
            if (syncingVolume) return;
            audio.Player.IsMuted = false;
            audio.Player.Volume = e.NewValue;
        };
        leading.Children.Add(volumeSlider);
        var skipButtons = new List<Button>(2);
        if (isAudio)
        {
            playButton.Width = playButton.Height = 48;
            playButton.CornerRadius = new CornerRadius(24);
            playButton.Background = c.Primary;
            playButton.Foreground = c.OnPrimary;
            string SkipLabel(string key) => L.Tr(key, new Dictionary<string, object?> { ["seconds"] = 15 });
            foreach (var step in new[] { -15, 15 })
            {
                var label = SkipLabel(step < 0 ? "快退 {seconds} 秒" : "快进 {seconds} 秒");
                var skip = MediaIconButton("", label, () => Skip(step));
                skip.Content = new TextBlock
                {
                    Text = step < 0 ? "−15" : "+15",
                    FontSize = 14,
                    FlowDirection = FlowDirection.LeftToRight,
                };
                skip.IsEnabled = false;
                skipButtons.Add(skip);
                transport.Children.Add(skip);
                if (step < 0) transport.Children.Add(playButton);
            }
        }
        long lastInput = Environment.TickCount64;
        TextBlock? speedLabel = null;
        double displayedRate = 0;
        bool choosingRate = false;
        if (!isLive)
        {
            var speed = MediaIconButton("", L.Tr("播放速度"));
            speed.Width = 52;
            speedLabel = new TextBlock
            {
                Text = "1×",
                FlowDirection = FlowDirection.LeftToRight,
                FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
                FontSize = 14,
            };
            speed.Content = speedLabel;
            var rates = new MenuFlyout();
            rates.Opening += (_, _) => choosingRate = true;
            rates.Closed += (_, _) =>
            {
                choosingRate = false;
                ShowControls();
            };
            foreach (var rate in new[] { .5, .75, 1, 1.25, 1.5, 1.75, 2 })
            {
                var option = new RadioMenuFlyoutItem { Text = $"{rate:0.##}×" };
                option.Click += (_, _) => audio.Player.PlaybackSession.PlaybackRate = rate;
                rates.Opening += (_, _) => option.IsChecked = Math.Abs(audio.Player.PlaybackSession.PlaybackRate - rate) < .01;
                rates.Items.Add(option);
            }
            speed.Flyout = rates;
            secondary.Children.Add(speed);
        }
        actionRow.SizeChanged += (_, e) =>
        {
            var available = isAudio ? (e.NewSize.Width - 148) / 2 - 44 : e.NewSize.Width - 280;
            volumeSlider.Visibility = available < 56 ? Visibility.Collapsed : Visibility.Visible;
            volumeSlider.Width = Math.Clamp(available, 56, 110);
        };
        overlay.Children.Add(actionRow);
        playerSurface.Children.Add(overlay);
        var videoFrame = new Border
        {
            Background = isAudio ? c.Card : new SolidColorBrush(Microsoft.UI.Colors.Black),
            BorderThickness = new Thickness(isAudio ? 1 : 0), BorderBrush = c.OutlineVariant,
            CornerRadius = new CornerRadius(12),
            Height = isAudio ? 300 : double.NaN,
            VerticalAlignment = isAudio ? VerticalAlignment.Top : VerticalAlignment.Stretch,
            Child = playerSurface,
        };
        stageCol.Children.Add(videoFrame);

        seekSlider.Commit = value =>
        {
            if (!isLive && seekSlider.IsEnabled && audio.Player.PlaybackSession.CanSeek)
            {
                audio.Player.PlaybackSession.Position = TimeSpan.FromSeconds(value);
                SavePosition(target: value);
            }
        };
        var pictureClick = rootGrid.DispatcherQueue.CreateTimer();
        pictureClick.Interval = TimeSpan.FromMilliseconds(NativeWindowHelper.GetDoubleClickTime());
        pictureClick.IsRepeating = false;
        pictureClick.Tick += (_, _) =>
        {
            if (rootGrid.IsLoaded && hostWindow.OwnsActivePage(rootGrid) && OnPicture(playerSurface))
                TogglePlayback();
        };
        rootGrid.Unloaded += (_, _) => pictureClick.Stop();
        rootGrid.AddHandler(UIElement.PointerPressedEvent,
            new PointerEventHandler((_, _) => pictureClick.Stop()), true);
        bool pointerOverControls = false;
        void ShowControls()
        {
            lastInput = Environment.TickCount64;
            playerScrim.Visibility = overlay.Visibility = Visibility.Visible;
        }
        overlay.PointerEntered += (_, _) => { pointerOverControls = true; ShowControls(); };
        overlay.PointerExited += (_, _) => pointerOverControls = false;
        overlay.GotFocus += (_, _) => ShowControls();
        playerSurface.PointerMoved += (_, _) => ShowControls();
        playerSurface.Tapped += (_, e) =>
        {
            ShowControls();
            if (!isAudio && e.PointerDeviceType == Microsoft.UI.Input.PointerDeviceType.Mouse && OnPicture(e.OriginalSource))
                pictureClick.Start();
        };
        bool? wasPlaying = null, wasMuted = null, wasFull = null;
        var playbackUiTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(200) };
        playbackUiTimer.Tick += (_, _) =>
        {
            if (!playerSurface.IsLoaded || playerElement.MediaPlayer == null) return;
            var session = audio.Player.PlaybackSession;
            var playing = session.PlaybackState == Windows.Media.Playback.MediaPlaybackState.Playing;
            var muted = audio.Player.IsMuted || audio.Player.Volume == 0;
            var full = hostWindow.AppWindow.Presenter.Kind == Microsoft.UI.Windowing.AppWindowPresenterKind.FullScreen;
            if (playing) SavePosition(periodic: true);
            else if (wasPlaying == true && session.PlaybackState == Windows.Media.Playback.MediaPlaybackState.Paused) SavePosition();
            if (playing != wasPlaying)
            {
                wasPlaying = playing;
                ((FontIcon)playButton.Content).Glyph = playing ? "\uE769" : "\uE768";
                NameControl(playButton, L.Tr(playing ? "暂停" : "播放"));
                ShowControls();
            }
            if (muted != wasMuted)
            {
                wasMuted = muted;
                ((FontIcon)muteButton.Content).Glyph = muted ? "\uE74F" : "\uE767";
                NameControl(muteButton, L.Tr(muted ? "取消静音" : "静音"));
            }
            if (full != wasFull)
            {
                wasFull = full;
                ((FontIcon)fullButton.Content).Glyph = full ? "\uE73F" : "\uE740";
                NameControl(fullButton, L.Tr(full ? "退出全屏" : "全屏"));
            }
            if (!isLive)
            {
                var total = session.NaturalDuration.TotalSeconds;
                if (speedLabel != null && Math.Abs(displayedRate - session.PlaybackRate) > .001)
                {
                    displayedRate = session.PlaybackRate;
                    speedLabel.Text = $"{displayedRate:0.##}×";
                    Microsoft.UI.Xaml.Automation.AutomationProperties.SetHelpText(speedLabel, speedLabel.Text);
                }
                seekSlider.IsEnabled = session.CanSeek && total > 0;
                if (!seekSlider.IsEnabled) seekSlider.CancelPreview();
                foreach (var skip in skipButtons) skip.IsEnabled = seekSlider.IsEnabled;
                seekSlider.Sync(session.Position.TotalSeconds, total);
                var elapsed = PlaybackClock.FormatTime(seekSlider.Previewing ? seekSlider.Value : session.Position.TotalSeconds);
                timeLabel.Text = total > 0 ? $"{elapsed} / {PlaybackClock.FormatTime(total)}" : elapsed;
            }
            syncingVolume = true;
            volumeSlider.Value = muted ? 0 : audio.Player.Volume;
            syncingVolume = false;
            if (!isAudio && playing && !choosingRate && !pointerOverControls && !seekSlider.Previewing &&
                Environment.TickCount64 - lastInput > 2800 &&
                FocusManager.GetFocusedElement(rootGrid.XamlRoot) is not Control { FocusState: FocusState.Keyboard })
                playerScrim.Visibility = overlay.Visibility = Visibility.Collapsed;
        };
        rootGrid.Loaded += (_, _) => playbackUiTimer.Start();
        rootGrid.Unloaded += (_, _) => playbackUiTimer.Stop();

        var controlsBar = new FlowWrapPanel { HorizontalSpacing = 8, VerticalSpacing = 8 };
        var playingTitle = ParkKit.SerifHeader($"{detail.Item.Title} · {episodeTitle}", 18);
        playingTitle.Margin = new Thickness(0, 0, 12, 0);
        playingTitle.MaxLines = 2;
        playingTitle.TextWrapping = TextWrapping.Wrap;
        ToolTipService.SetToolTip(playingTitle, playingTitle.Text);
        playingTitle.TextTrimming = TextTrimming.CharacterEllipsis;

        var pipBtn = MediaIconButton("\uE8A7", L.Tr("置顶画中画"), () => hostWindow.TogglePlayerOverlay(videoFrame));
        var theater = false;
        var episodes = detail.Item.MediaKind == "article"
            ? new List<ChapterInfo> { new(episodeId, episodeTitle) }
            : detail.EffectiveChapters.ToList();
        // Native list virtualization keeps long queues cheap and keyboard navigable.
        var epSidebar = new ListView
        {
            ItemsSource = episodes,
            ItemTemplate = (DataTemplate)Microsoft.UI.Xaml.Markup.XamlReader.Load("""
                <DataTemplate xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation">
                    <TextBlock Text="{Binding Title}" TextWrapping="Wrap" MaxLines="2"
                               TextTrimming="CharacterEllipsis" Margin="0,8,0,8"/>
                </DataTemplate>
                """),
            SelectionMode = ListViewSelectionMode.None, IsItemClickEnabled = true,
            CornerRadius = new CornerRadius(10), Background = c.Card, Padding = new Thickness(4),
            VerticalAlignment = VerticalAlignment.Top,
        };
        var clean = isShort && videoOnly;
        var theaterBtn = MediaIconButton("\uE7F4", L.Tr("剧场宽屏"));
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
        controlsBar.Children.Add(playingTitle);
        if (isShort) controlsBar.Children.Add(cleanBtn);
        if (!isAudio)
        {
            secondary.Children.Add(pipBtn);
            secondary.Children.Add(theaterBtn);
            secondary.Children.Add(fullButton);
        }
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
            catch (OperationCanceledException) when (!hostWindow.OwnsActivePage(rootGrid)) { }
            catch (Exception error)
            {
                Park.Core.Diagnostics.AppLog.Instance.Error(error, action: "videos");
                if (hostWindow.OwnsActivePage(rootGrid) && !hostWindow.IsGated)
                    hostWindow.ShowToast($"{L.Tr("加载失败")} · {selected.Title}", severity: InfoBarSeverity.Error);
            }
            finally { switching = false; }
        }
        void LabelEpisodes()
        {
            var label = L.Tr(detail.Item.MediaKind == "voice" ? "当前曲目" : "选集");
            epSidebar.Header = new TextBlock
            {
                Text = label, FontWeight = FontWeights.SemiBold, Foreground = c.OnSurfaceVariant,
                Margin = new Thickness(12, 8, 12, 6),
            };
            Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(epSidebar, label);
        }
        LabelEpisodes();
        epSidebar.ContainerContentChanging += (_, args) =>
        {
            if (args.InRecycleQueue || args.Item is not ChapterInfo item) return;
            var current = item.Id == episodeId;
            var row = args.ItemContainer;
            row.Background = current ? c.SecondaryContainer : null;
            row.Foreground = current ? c.OnSecondaryContainer : c.OnSurface;
            row.FontWeight = current ? FontWeights.SemiBold : FontWeights.Normal;
            ToolTipService.SetToolTip(row, item.Title);
            Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(row, current ? L.Tr("正在播放") + " " + item.Title : item.Title);
        };
        epSidebar.ItemClick += async (_, args) =>
        {
            if (args.ClickedItem is ChapterInfo chapter) await SelectEpisode(episodes.IndexOf(chapter));
        };
        epSidebar.Loaded += (_, _) =>
        {
            if (episodeIndex >= 0) epSidebar.ScrollIntoView(episodes[episodeIndex]);
        };
        if (isShort && episodeIndex >= 0 && episodeIndex + 1 < episodes.Count)
            audio.Player.MediaEnded += (_, _) => rootGrid.DispatcherQueue.TryEnqueue(() => _ = SelectEpisode(episodeIndex + 1, true));
        rootGrid.RowDefinitions.Add(new RowDefinition { Height = isAudio ? GridLength.Auto : new GridLength(1, GridUnitType.Star) });
        rootGrid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        void ArrangeEpisodes()
        {
            var narrow = rootGrid.ActualWidth < 840;
            var full = !isAudio && hostWindow.AppWindow.Presenter.Kind == Microsoft.UI.Windowing.AppWindowPresenterKind.FullScreen;
            var compact = hostWindow.AppWindow.Presenter.Kind == Microsoft.UI.Windowing.AppWindowPresenterKind.CompactOverlay;
            fullButton.Visibility = compact || isAudio ? Visibility.Collapsed : Visibility.Visible;
            controlsBar.Visibility = full ? Visibility.Collapsed : Visibility.Visible;
            rootGrid.Padding = full ? new Thickness(0) : new Thickness(20, 14, 20, 20);
            videoFrame.CornerRadius = new CornerRadius(full ? 0 : 12);
            var hideEpisodes = full || clean || theater || isLive || episodes.Count < 2;
            playingTitle.Visibility = clean || isAudio ? Visibility.Collapsed : Visibility.Visible;
            theaterBtn.Visibility = compact || full || clean || isAudio || isLive || episodes.Count < 2 ? Visibility.Collapsed : Visibility.Visible;
            pipBtn.Visibility = compact || full || clean || isAudio ? Visibility.Collapsed : Visibility.Visible;
            rootGrid.ColumnSpacing = narrow || hideEpisodes ? 0 : 18;
            rootGrid.ColumnDefinitions[1].Width = new GridLength(narrow || hideEpisodes ? 0 : isAudio ? Math.Min(480, rootGrid.ActualWidth * .40) : 280);
            Grid.SetRow(epSidebar, narrow ? 1 : 0);
            Grid.SetColumn(epSidebar, narrow ? 0 : 1);
            if (isAudio)
            {
                // Reserve room for the joined timeline and captions, and the queue when it sits below.
                var available = rootGrid.ActualHeight;
                videoFrame.Height = (!narrow || hideEpisodes) && available >= 620
                    ? Math.Clamp(available - 208, 400, 536)
                    : Math.Clamp(available * .38, 218, 296);
                layoutAudio?.Invoke(videoFrame.Height);
            }
            epSidebar.Margin = narrow ? new Thickness(0, 8, 0, 0) : new Thickness(0);
            epSidebar.MaxHeight = narrow ? rootGrid.ActualHeight * (isAudio ? .42 : .32) :
                Math.Max(0, rootGrid.ActualHeight - 34);
            epSidebar.Visibility = hideEpisodes ? Visibility.Collapsed : Visibility.Visible;
        }
        rootGrid.SizeChanged += (_, _) => ArrangeEpisodes();
        playerSurface.Loaded += (_, _) => ArrangeEpisodes();
        rootGrid.Loaded += (_, _) => hostWindow.AppWindow.Changed += OnWindowChanged;
        void OnWindowChanged(Microsoft.UI.Windowing.AppWindow sender, Microsoft.UI.Windowing.AppWindowChangedEventArgs args)
        {
            if (args.DidPresenterChange && rootGrid.IsLoaded) ArrangeEpisodes();
        }
        rootGrid.Unloaded += (_, _) => hostWindow.AppWindow.Changed -= OnWindowChanged;
        rootGrid.RefreshLabels = () =>
        {
            ParkKit.SetTonalButtonLabel(cleanBtn, L.Tr(clean ? "带信息" : "仅视频"));
            NameControl(pipBtn, L.Tr("置顶画中画"));
            NameControl(theaterBtn, L.Tr("剧场宽屏"));
            LabelEpisodes();
        };
        Grid.SetColumn(epSidebar, 1);
        rootGrid.Children.Add(epSidebar);

        Park.Native.VideoPlayback? playback = null;
        void Skip(double seconds)
        {
            var session = audio.Player.PlaybackSession;
            if (isLive || !session.CanSeek || session.NaturalDuration <= TimeSpan.Zero) return;
            var target = Math.Clamp(session.Position.TotalSeconds + seconds, 0, session.NaturalDuration.TotalSeconds);
            session.Position = TimeSpan.FromSeconds(target);
            SavePosition(target: target);
        }
        rootGrid.PreviewKeyDown += (_, e) =>
        {
            if (videoFrame.Child != playerSurface || !ReaderSurface.AcceptsShortcut(hostWindow, e)) return;
            var mp = audio.Player;
            pictureClick.Stop();
            ShowControls();
            bool first = !e.KeyStatus.WasKeyDown;
            switch (e.Key)
            {
                case VirtualKey.Left or VirtualKey.Right:
                    Skip(e.Key == VirtualKey.Right ? 10 : -10);
                    break;
                case VirtualKey.Space or VirtualKey.K:
                    if (!first) break;
                    TogglePlayback();
                    break;
                case VirtualKey.Up or VirtualKey.Down:
                    mp.IsMuted = false;
                    mp.Volume = Math.Clamp(mp.Volume + (e.Key == VirtualKey.Up ? .05 : -.05), 0, 1);
                    break;
                case VirtualKey.M:
                    if (first) ToggleMute();
                    break;
                case VirtualKey.PageUp or VirtualKey.PageDown when isShort && episodeIndex >= 0:
                    if (first) _ = SelectEpisode(episodeIndex + (e.Key == VirtualKey.PageDown ? 1 : -1));
                    break;
                case VirtualKey.T when !isAudio && !isLive && episodes.Count > 1:
                    if (first) { theater = !theater; ArrangeEpisodes(); }
                    break;
                case VirtualKey.F when !isAudio:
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
            if (videoFrame.Child != playerSurface || hostWindow.IsGated || !hostWindow.IsActiveWindow) return false;
            for (var node = source as DependencyObject; node != null && node != videoFrame; node = VisualTreeHelper.GetParent(node))
                if (node == overlay || node is Microsoft.UI.Xaml.Controls.Primitives.ButtonBase or Slider or ComboBox or TextBox) return false;
            return true;
        }
        long lastWheel = 0;
        int wheelDelta = 0;
        bool stepped = false;
        videoFrame.PointerWheelChanged += (_, e) =>
        {
            if (!OnPicture(e.OriginalSource)) return;
            var point = e.GetCurrentPoint(videoFrame);
            var delta = point.Properties.MouseWheelDelta;
            if (delta == 0 || point.Properties.IsHorizontalMouseWheel) return;
            e.Handled = true;
            var now = Environment.TickCount64;
            if (now - lastWheel > 200 || wheelDelta * delta < 0)
            {
                wheelDelta = 0;
                stepped = false;
            }
            lastWheel = now;
            wheelDelta += delta;
            if (Math.Abs(wheelDelta) < 120) return;
            ShowControls();
            if (isShort && episodes.Count > 1 && episodeIndex >= 0)
            {
                if (stepped && Math.Abs(delta) < 120) return;
                stepped = true;
                _ = SelectEpisode(episodeIndex - Math.Sign(delta));
            }
            else
            {
                wheelDelta %= 120;
                audio.Player.IsMuted = false;
                audio.Player.Volume = Math.Clamp(audio.Player.Volume + Math.Sign(delta) * .05, 0, 1);
            }
        };
        videoFrame.DoubleTapped += (_, e) =>
        {
            pictureClick.Stop();
            if (!OnPicture(e.OriginalSource) || videoFrame.ActualWidth <= 0) return;
            if (e.PointerDeviceType == Microsoft.UI.Input.PointerDeviceType.Mouse)
            {
                if (!isAudio) NativeWindowHelper.ToggleFullScreen(hostWindow);
                e.Handled = true;
                return;
            }
            var x = e.GetPosition(videoFrame).X / videoFrame.ActualWidth;
            if (x < .2 || x > .8) Skip(x < .2 ? -5 : 5);
            else TogglePlayback();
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
            void Jump(ChapterInfo chapter,double pos,bool paused){
                if (!hostWindow.OwnsActivePage(rootGrid) || token.IsCancellationRequested) return;
                if(chapter.Id==episodeId){
                    if (audio.Player.PlaybackSession.CanSeek)
                    {
                        audio.Player.PlaybackSession.Position = TimeSpan.FromSeconds(pos);
                        SavePosition(target: pos);
                    }
                    return;
                }
                switching = true;
                try { Open(hostWindow, detail, chapter, pos, offline, true, queueScope, replaceEpisode, timeline, CapturePlayback(), startPaused: paused); }
                catch (Exception error)
                {
                    Park.Core.Diagnostics.AppLog.Instance.Error(error, action: "videos");
                    if (hostWindow.OwnsActivePage(rootGrid) && !hostWindow.IsGated)
                        hostWindow.ShowToast($"{L.Tr("加载失败")} · {chapter.Title}", severity: InfoBarSeverity.Error);
                }
                finally { switching = false; }
            }
            timeline.Attach(controlsBar,audio.Player,detail,episodeId,Jump,token);
        }
        if (!isLive && detail.Item.MediaKind == "video" &&
            liveSource?.Manifest.RawManifest["capabilities"]?["danmaku"]?.GetValue<bool>() == true)
        {
            var clip = new RectangleGeometry();
            var canvas = new Canvas { IsHitTestVisible = false, Clip = clip };
            canvas.SizeChanged += (_, e) => clip.Rect = new Windows.Foundation.Rect(0, 0, e.NewSize.Width, e.NewSize.Height);
            playerSurface.Children.Insert(1, canvas);
            var motion = new Windows.UI.ViewManagement.UISettings();
            var lanes = new HashSet<int>();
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
                var session = audio.Player.PlaybackSession;
                if (!hostWindow.IsActiveWindow || hostWindow.IsGated || !hostWindow.OwnsActivePage(rootGrid) ||
                    session.PlaybackState != Windows.Media.Playback.MediaPlaybackState.Playing)
                {
                    timer.Stop();
                    return;
                }
                var now = session.Position.TotalSeconds;
                var width = canvas.ActualWidth;
                lanes.Clear();
                var animate = motion.AnimationsEnabled && AppSettings.Instance.ReaderAnimate;
                int lo = 0, hi = lines.Count;
                while (lo < hi)
                {
                    int mid = (lo + hi) / 2;
                    if (lines[mid].Time <= now - 6) lo = mid + 1; else hi = mid;
                }
                int shown = 0;
                int end = lo;
                while (end < lines.Count && lines[end].Time <= now) end++;
                for (int i = end - 1; i >= lo; i--)
                {
                    var row = lines[i];
                    if (row.Lane < 0 || 40 + row.Lane * 28 > canvas.ActualHeight - 90 ||
                        (!animate && !lanes.Add(row.Lane))) continue;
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
                    Canvas.SetLeft(text, animate ? width - (width + text.ActualWidth) * (now - row.Time) / 6 : 12);
                }
                for (;shown < labels.Count;shown++) labels[shown].Visibility = Visibility.Collapsed;
            };
            playbackUiTimer.Tick += (_, _) =>
            {
                if (timer.IsEnabled || !canvas.IsLoaded || lines.Count == 0 || !hostWindow.IsActiveWindow ||
                    hostWindow.IsGated || !hostWindow.OwnsActivePage(rootGrid) ||
                    audio.Player.PlaybackSession.PlaybackState != Windows.Media.Playback.MediaPlaybackState.Playing) return;
                timer.Interval = TimeSpan.FromMilliseconds(motion.AnimationsEnabled && AppSettings.Instance.ReaderAnimate ? 33 : 250);
                timer.Start();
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
        void Opened(Windows.Media.Playback.MediaPlayer sender, object args) => rootGrid.DispatcherQueue.TryEnqueue(() =>
        {
            if (token.IsCancellationRequested) return;
            opened = true;
            if (!isLive && previousPlayback is { Rate: > 0 } prior)
                sender.PlaybackSession.PlaybackRate = prior.Rate;
            if (!isLive && startPositionSec > 0 && sender.PlaybackSession.CanSeek)
                sender.PlaybackSession.Position = TimeSpan.FromSeconds(startPositionSec);
            if (!startPaused && hostWindow.OwnsActivePage(rootGrid)) audio.Play();
        });
        audio.Player.MediaOpened += Opened;
        void SavePosition(bool periodic = false, double? target = null)
        {
            if (isLive || !opened || playerElement.MediaPlayer is not { } mp ||
                !AppSettings.Instance.MaySavePlayback(historyScope)) return;
            var session = mp.PlaybackSession;
            checkpoint.Sample((int)(target ?? session.Position.TotalSeconds),
                (int)session.NaturalDuration.TotalSeconds, periodic);
        }
        void PlaybackWindowActivity(object sender, WindowActivatedEventArgs e)
        {
            if (e.WindowActivationState != WindowActivationState.Deactivated) return;
            EndTemporarySpeed();
            seekSlider.CancelPreview();
            SavePosition();
        }
        void PlaybackTabChanged()
        {
            if (hostWindow.OwnsActivePage(rootGrid)) return;
            seekSlider.CancelPreview();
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
                                videoFrame.Child = playerSurface;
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
                        videoFrame.Child = playerSurface;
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
                            videoFrame.Child = playerSurface;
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
