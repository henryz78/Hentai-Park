using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media.Imaging;
using Park.App.Shell;
using Park.App.Theme;
using Park.Core.Configuration;
using Park.Core.Localization;
using Park.Core.Models;
using Park.Native.Bindings;
using Windows.Media.Core;

namespace Park.App.Views;

internal static class BundleView
{
    internal static FrameworkElement Create(WorkItem work, ChapterInfo chapter, MainWindow window)
    {
        var body = new StackPanel { Spacing = 12, Padding = new Thickness(24) };
        var result = new ScrollViewer { Content = body };
        var status = new TextBlock { Text = L.Tr("加载中…"), TextWrapping = TextWrapping.Wrap };
        body.Children.Add(ParkKit.SerifHeader(work.Title, 22));
        var preview = new TextBlock { TextWrapping = TextWrapping.Wrap, Visibility = Visibility.Collapsed };
        body.Children.Add(preview);
        body.Children.Add(status);
        bool rendered = false;
        var image = new Image();
        body.Children.Add(image);
        var key = new ChapterKey(work.Source, work.Id, chapter.Id);
        var player = new MediaPlayerElement { AreTransportControlsEnabled = true, Height = 260, Visibility = Visibility.Collapsed };
        var caption = new TextBlock { TextWrapping = TextWrapping.Wrap };
        var timer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(150) };
        VoiceCue[] cues = [];
        timer.Tick += (_, _) =>
        {
            var ms = player.MediaPlayer?.PlaybackSession.Position.TotalMilliseconds ?? 0;
            var cue = cues.LastOrDefault(c => c.StartMs <= ms);
            caption.Text = cue != null && (cue.EndMs == null || cue.EndMs > ms) ? cue.Text : "";
        };
        body.Children.Add(player);
        body.Children.Add(caption);
        PlaybackSession? playback = null;
        CancellationTokenSource? active = null;
        void Close()
        {
            active?.Cancel();
            timer.Stop();
            player.MediaPlayer?.Pause();
            image.Source = null;
            player.Source = null;
            playback?.Revoke();
            playback?.Dispose();
            playback = null;
        }
        result.Unloaded += (_, _) => Close();
        ProgressStore Store() => ProgressStore.OpenWindowsDatabase(AppPaths.DatabaseFile);
        async Task Open(BundleEntry item)
        {
            Close();
            var current = active = new();
            var token = current.Token;
            var error = L.Tr("离线文件不可用，请检查存储位置后重试");
            status.Text = "";
            caption.Text = "";
            player.Visibility = Visibility.Collapsed;
            try
            {
                if (item.Kind is "audio" or "video")
                {
                    var media = await Task.Run(() =>
                    {
                        using var store = Store();
                        using var request = new Request();
                        using var stop = token.Register(request.Cancel);
                        return store.OfflineBundleMedia(key, item.Id, request);
                    }, token);
                    if (token.IsCancellationRequested || window.IsGated) { media.Revoke(); media.Dispose(); return; }
                    playback = media;
                    player.Visibility = Visibility.Visible;
                    player.Source = MediaSource.CreateFromUri(new Uri(media.LocalUrl()));
                    player.MediaPlayer.Play();
                    if (item.Subtitles.Length > 0)
                    {
                        var subtitles = await Task.Run(() => { using var store = Store(); return store.OfflineSubtitles(key, item.Subtitles[0]); }, token);
                        if (!token.IsCancellationRequested) { cues = subtitles; timer.Start(); }
                    }
                }
                else
                {
                    var path = await Task.Run(() => { using var store = Store(); return store.BundleFile(key, item.Id).Path; }, token);
                    if (token.IsCancellationRequested || window.IsGated) return;
                    if (item.Kind == "image") image.Source = new BitmapImage(new Uri(path));
                    else if (item.Kind is "subtitle" or "script") status.Text = await File.ReadAllTextAsync(path, token);
                    else
                    {
                        var picker = new Windows.Storage.Pickers.FileSavePicker { SuggestedFileName = Path.GetFileNameWithoutExtension(item.Name) };
                        picker.FileTypeChoices.Add(L.Tr("文件"), [Path.GetExtension(path)]);
                        WinRT.Interop.InitializeWithWindow.Initialize(picker, Park.App.Interop.NativeWindowHelper.GetHwnd(window));
                        var target = await picker.PickSaveFileAsync();
                        if (target != null && !token.IsCancellationRequested) File.Copy(path, target.Path, true);
                    }
                }
            }
            catch { if (!token.IsCancellationRequested) status.Text = error; }
        }
        result.Loaded += async (_, _) =>
        {
            if (rendered) return;
            try
            {
                var bundle = await Task.Run(() => { using var store = Store(); return store.OfflineBundle(key); });
                if (!result.IsLoaded) return;
                rendered = true;
                status.Text = "";
                if (bundle.PreviewOnly)
                {
                    preview.Text = L.Tr("受限内容，仅展示原站公开预览");
                    preview.Visibility = Visibility.Visible;
                }
                var seen = new HashSet<string>();
                void Entry(BundleEntry item)
                {
                    seen.Add(item.Id);
                    if (item.Kind == "directory") body.Children.Add(ParkKit.SerifHeader(item.Name, 18));
                    else body.Children.Add(ParkKit.TonalButton(item.Name, onClick: async () => await Open(item)));
                }
                foreach (var block in bundle.Blocks)
                {
                    if (!string.IsNullOrEmpty(block.Text)) body.Children.Add(new TextBlock { Text = block.Text, TextWrapping = TextWrapping.Wrap, IsTextSelectionEnabled = true });
                    if (block.Asset != null && bundle.Entries.FirstOrDefault(e => e.Id == block.Asset) is { } asset) Entry(asset);
                }
                foreach (var item in bundle.Entries.Where(i => !seen.Contains(i.Id))) Entry(item);
            }
            catch { status.Text = L.Tr("离线文件不可用，请检查存储位置后重试"); }
        };
        return result;
    }
}
