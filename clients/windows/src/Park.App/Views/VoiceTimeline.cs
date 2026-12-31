using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Park.App.Services;
using Park.App.Shell;
using Park.Core.Localization;
using Park.Core.Models;
using Park.Native.Bindings;
using Windows.Media.Playback;
using System.Collections.Concurrent;

namespace Park.App.Views;

public sealed class VoiceTimeline
{
    readonly Dictionary<string, double> durations = new();
    readonly Dictionary<string, VoiceCue[]> subtitles = new();
    readonly Dictionary<string, string> choices = new();
    bool joined;
    bool autoplay = true;

    internal void Attach(Panel bar, MediaPlayer player, WorkDetail detail, string id, Action<ChapterInfo, double, bool> jump, CancellationToken ct, bool offline, ChapterKey? bundle)
    {
        var tracks = (bundle != null ? detail.Chapters ?? [] : detail.EffectiveChapters).ToList();
        var index = tracks.FindIndex(c => c.Id == id);
        if (index < 0) return;
        var current = tracks[index];
        var captions = current.Subtitles.ToList();
        if (!offline && captions.Count == 0 && detail.Item.RawJson["voiceSubtitles"]?[id] is System.Text.Json.Nodes.JsonArray map)
            captions.AddRange(map.Select(x => x?.ToString()).OfType<string>().Select(x => (x, x)));
        var line = new TextBlock { MaxWidth = 540, TextWrapping = TextWrapping.Wrap, MaxLines = 4, IsTextSelectionEnabled = true };
        var picker = new ComboBox { PlaceholderText = L.Tr("字幕"), MaxWidth = 220, ItemsSource = captions.Select(c => c.Name).ToList() };
        var revision = 0;
        picker.SelectionChanged += async (_, _) =>
        {
            if (picker.SelectedIndex < 0) return;
            var node = captions[picker.SelectedIndex].Id;
            var version = ++revision;
            choices[id] = node;
            line.Text = L.Tr("加载中…");
            try
            {
                if (!subtitles.ContainsKey(node))
                {
                    var cues = offline ? await Task.Run(() =>
                    {
                        using var store = ProgressStore.OpenWindowsDatabase(Park.Core.Configuration.AppPaths.DatabaseFile);
                        return store.OfflineSubtitles(bundle ?? new ChapterKey(detail.Item.Source, detail.Item.Id, id), node);
                    }, ct) : await AppHost.Instance.Sources.NativeOperationAsync(detail.Item.Source,
                        (host, r) => host.VoiceSubtitles(detail.Item.Source, detail.Item.Id, node, r), ct);
                    if (ct.IsCancellationRequested) return;
                    subtitles[node] = cues.OrderBy(c => c.StartMs).ToArray();
                }
                if (version == revision) line.Text = subtitles[node].Length == 0 ? L.Tr("暂无字幕") : "";
            }
            catch { if (!ct.IsCancellationRequested && version == revision) line.Text = L.Tr("加载失败"); }
        };
        if (captions.Count > 0)
        {
            bar.Children.Add(picker);
            bar.Children.Add(line);
            picker.SelectedIndex = Math.Max(0, captions.FindIndex(c => c.Id == choices.GetValueOrDefault(id)));
        }
        var merge = new CheckBox { Content = L.Tr("合并曲目时间轴与字幕"), IsChecked = joined };
        var slider = new SeekSlider { HorizontalAlignment = HorizontalAlignment.Stretch, Minimum = 0, Visibility = Visibility.Collapsed };
        Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(slider, L.Tr("整部播放位置"));
        var stamp = new TextBlock { VerticalAlignment = VerticalAlignment.Center, FlowDirection = FlowDirection.LeftToRight };
        var cueMenu = new ComboBox { PlaceholderText = L.Tr("字幕时间轴"), MaxWidth = 280, Visibility = Visibility.Collapsed };
        var links = new List<(ChapterInfo Track, double Second)>();
        void RefreshCues()
        {
            links.Clear();
            var labels = new List<string>();
            var elapsed = 0d;
            bool ready = tracks.All(t => durations.ContainsKey(t.Id));
            foreach (var t in tracks)
            {
                links.Add((t, 0)); labels.Add(t.Title);
                if (choices.TryGetValue(t.Id, out var selected) && subtitles.TryGetValue(selected, out var lines))
                    foreach (var cue in lines)
                    {
                        var second = cue.StartMs / 1000d;
                        links.Add((t, second));
                        labels.Add(PlaybackClock.FormatTime(elapsed + second) + " · " + cue.Text);
                    }
                if (ready) elapsed += durations[t.Id];
            }
            cueMenu.ItemsSource = labels;
        }
        cueMenu.DropDownOpened += (_, _) => RefreshCues();
        cueMenu.SelectionChanged += (_, _) =>
        {
            if (cueMenu.SelectedIndex < 0) return;
            var link = links[cueMenu.SelectedIndex];
            cueMenu.SelectedIndex = -1;
            jump(link.Track, link.Second, player.PlaybackSession.PlaybackState == MediaPlaybackState.Paused);
        };
        var timeline = new StackPanel { Visibility = Visibility.Collapsed };
        if (tracks.Count > 1)
        {
            var advance = new CheckBox { Content = L.Tr("自动连播"), IsChecked = autoplay };
            advance.Click += (_, _) => autoplay = advance.IsChecked == true;
            bar.Children.Add(advance);
            bar.Children.Add(merge);
            bar.Children.Add(cueMenu);
            timeline.Children.Add(stamp);
            timeline.Children.Add(slider);
            bar.Children.Add(timeline);
            bar.SizeChanged += (_, e) => timeline.Width = Math.Max(0, e.NewSize.Width);
            if (bar.ActualWidth > 0) timeline.Width = bar.ActualWidth;
        }
        merge.Click += (_, _) => { slider.CancelPreview(); joined = merge.IsChecked == true; };
        slider.Commit = seconds =>
        {
            if (!joined || ct.IsCancellationRequested) return;
            foreach (var track in tracks)
            {
                if (!durations.TryGetValue(track.Id, out var length)) return;
                if (seconds < length || track == tracks[^1]) { jump(track, seconds, player.PlaybackSession.PlaybackState == MediaPlaybackState.Paused); return; }
                seconds -= length;
            }
        };
        var known = tracks.Count(t => durations.ContainsKey(t.Id));
        var prefix = tracks.Take(index).Sum(t => durations.GetValueOrDefault(t.Id));
        var total = tracks.Sum(t => durations.GetValueOrDefault(t.Id));
        var timer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(200) };
        timer.Tick += (_, _) =>
        {
            if (ct.IsCancellationRequested) return;
            var session = player.PlaybackSession;
            var duration = session.NaturalDuration.TotalSeconds;
            if (duration > 0 && durations.GetValueOrDefault(id) != duration)
            {
                if (!durations.TryGetValue(id, out var old)) known++;
                durations[id] = duration;
                total += duration - old;
            }
            var seconds = session.Position.TotalSeconds;
            var combined = joined && known == tracks.Count;
            if (choices.TryGetValue(id, out var node) && subtitles.TryGetValue(node, out var cues) && cues.Length > 0)
            {
                var now = seconds * 1000;
                int low = 0, high = cues.Length;
                while (low < high)
                {
                    var mid = low + (high - low) / 2;
                    if (cues[mid].StartMs <= now) low = mid + 1;
                    else high = mid;
                }
                var cue = low == 0 ? null : cues[low - 1];
                line.Text = cue != null && (cue.EndMs == null || cue.EndMs > now) ? cue.Text : "";
            }
            cueMenu.Visibility = joined ? Visibility.Visible : Visibility.Collapsed;
            timeline.Visibility = joined ? Visibility.Visible : Visibility.Collapsed;
            slider.Visibility = combined ? Visibility.Visible : Visibility.Collapsed;
            if (!combined) { stamp.Text = joined ? $"{known} / {tracks.Count}" : ""; return; }
            slider.Sync(prefix + seconds, total);
            stamp.Text = $"{index + 1}/{tracks.Count}  ·  " + PlaybackClock.FormatTime(slider.Value) + " / " + PlaybackClock.FormatTime(slider.Maximum);
        };
        void Ended(MediaPlayer sender, object args) => bar.DispatcherQueue.TryEnqueue(() =>
        {
            if (autoplay && index + 1 < tracks.Count && !ct.IsCancellationRequested) jump(tracks[index + 1], 0, false);
        });
        player.MediaEnded += Ended;
        ct.Register(() => { timer.Stop(); player.MediaEnded -= Ended; });
        timer.Start();
    }

    sealed class MessagesSink : LiveChatOutput
    {
        public readonly ConcurrentQueue<string> Queue = new();
        public void Connected() { }
        public void Messages(ChatMessage[] rows)
        {
            foreach (var row in rows)
            {
                Queue.Enqueue(row.Author.Length == 0 ? row.Text : row.Author + " · " + row.Text);
                while (Queue.Count > 100) Queue.TryDequeue(out _);
            }
        }
    }

    internal static void Chat(Panel bar, WorkItem item, MainWindow window, CancellationToken token)
    {
        var toggle = new CheckBox { Content = L.Tr("直播弹幕") };
        var text = new TextBlock { MaxWidth = 480, MaxLines = 3, TextWrapping = TextWrapping.Wrap };
        bar.Children.Add(toggle);
        bar.Children.Add(text);
        CancellationTokenSource? active = null;
        var timer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(450) };
        MessagesSink? sink = null;
        timer.Tick += (_, _) =>
        {
            if (window.IsGated) { toggle.IsChecked = false; return; }
            if (sink != null && sink.Queue.TryDequeue(out var line)) text.Text = line;
        };
        toggle.Unchecked += (_, _) => { active?.Cancel(); timer.Stop(); text.Text = ""; };
        toggle.Checked += async (_, _) =>
        {
            using var session = CancellationTokenSource.CreateLinkedTokenSource(token);
            active = session;
            var output = sink = new MessagesSink();
            timer.Start();
            var failed = false;
            try
            {
                await AppHost.Instance.Sources.NativeOperationAsync(item.Source, (host, r) =>
                {
                    host.ListenLiveChat(item.Source, item.Id, r, output);
                    return true;
                }, session.Token);
            }
            catch { failed = !session.IsCancellationRequested; }
            if (active == session)
            {
                active = null; timer.Stop(); toggle.IsChecked = false;
                if (failed) text.Text = L.Tr("加载失败");
            }
        };
        token.Register(() => timer.Stop());
    }
}
