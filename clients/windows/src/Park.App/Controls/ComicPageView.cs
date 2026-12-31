using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Park.App.Theme;
using Park.Core.Localization;
using Park.Core.Models;

namespace Park.App.Controls;

// 条漫和分页共用同一套加载状态。每次刷新只允许最后一次请求更新这一页。
internal sealed class ComicPageView : Grid
{
    private readonly Image image = new() { Stretch = Stretch.Uniform };
    private readonly ProgressRing spinner = ParkKit.PageLoading();
    private readonly TextBlock message = new()
    {
        TextWrapping = TextWrapping.Wrap, TextAlignment = TextAlignment.Center,
        Foreground = ParkTheme.Current.OnSurface
    };
    private readonly Button retry = ParkKit.TonalButton(L.Tr("重试"));
    private readonly Border status;
    private readonly Func<CancellationToken, Task<ImageSource>> decode;
    private readonly Action ready;
    private readonly CancellationToken lifetime;
    private readonly bool offline;
    private CancellationTokenSource? request;

    internal bool Ready { get; private set; }

    internal ComicPageView(Func<CancellationToken, Task<ImageSource>> decode, Action ready,
        CancellationToken lifetime, bool offline)
    {
        this.decode = decode;
        this.ready = ready;
        this.lifetime = lifetime;
        this.offline = offline;
        retry.HorizontalAlignment = HorizontalAlignment.Center;
        retry.Click += (_, _) => Reload();
        status = new Border
        {
            Background = ParkTheme.Current.Surface, Padding = new Thickness(16, 12, 16, 12),
            CornerRadius = new CornerRadius(12), MaxWidth = 320,
            HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center,
            Child = new StackPanel { Spacing = 8, Children = { spinner, message, retry } }
        };
        Children.Add(image);
        Children.Add(status);
        Loaded += (_, _) => { if (!Ready) Reload(); };
        Unloaded += (_, _) => Cancel();
    }

    internal void Cancel()
    {
        var previous = request;
        request = null;
        previous?.Cancel();
    }

    internal void Reload()
    {
        Cancel();
        Ready = false;
        if (!IsLoaded || lifetime.IsCancellationRequested) return;
        _ = LoadAsync();
    }

    private async Task LoadAsync()
    {
        using var current = CancellationTokenSource.CreateLinkedTokenSource(lifetime);
        request = current;
        current.CancelAfter(TimeSpan.FromSeconds(60));
        // 滤镜更新期间保留旧图及其布局，避免整页闪黑。
        status.Visibility = image.Source == null ? Visibility.Visible : Visibility.Collapsed;
        spinner.IsActive = true;
        spinner.Visibility = Visibility.Visible;
        message.Text = L.Tr("正在加载");
        retry.Visibility = Visibility.Collapsed;
        try
        {
            var source = await decode(current.Token).WaitAsync(current.Token);
            if (request != current || lifetime.IsCancellationRequested) return;
            image.Source = source;
            Ready = true;
            status.Visibility = Visibility.Collapsed;
        }
        catch (Exception error)
        {
            if (request != current || lifetime.IsCancellationRequested) return;
            message.Text = current.IsCancellationRequested ||
                error is TimeoutException or OperationCanceledException or SourceError { Code: "TIMEOUT" }
                ? L.Tr("请求超时")
                : offline ? L.Tr("离线文件不可用，请检查存储位置后重试") : L.Tr("图片加载失败");
            spinner.Visibility = Visibility.Collapsed;
            retry.Visibility = status.Visibility = Visibility.Visible;
            return;
        }
        finally
        {
            if (request == current)
            {
                request = null;
                MinHeight = 0;
                spinner.IsActive = false;
            }
        }
        ready();
    }
}
