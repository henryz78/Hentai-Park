// 单站作者目录。仅在用户提交后查询，候选与分页状态随页面保留，不写入作品或搜索历史。
// 点击候选或粘贴作者链接后交给站点浏览页，复用其作品分页、屏蔽与阅读导航。
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
// 使用已有的图片分区、封面隐私与取消机制加载头像。
using Park.App.Controls;
// 通过当前宿主访问启用的插件。
using Park.App.Services;
// 沿用当前窗口的返回栈和站点导航。
using Park.App.Shell;
// 复用原生按钮、文字与状态样式。
using Park.App.Theme;
// 界面文案使用应用译文，站点内容保留原文。
using Park.Core.Localization;
// 从插件错误中区分站点登录要求和其他失败。
using Park.Core.Models;
// 使用插件返回的作者身份及本站地址。
using Park.Engine.Sources;

namespace Park.App.Views;

internal static class AuthorDirectoryView
{
    /// <summary>作者候选与主页共用身份行，图片不可用时仍保留昵称与 UID。</summary>
    internal static Grid Identity(SourceManifest manifest, SourceAuthor author)
    {
        var row = new Grid { ColumnSpacing = 12 };
        row.ColumnDefinitions.Add(new() { Width = GridLength.Auto });
        row.ColumnDefinitions.Add(new());
        if (author.Avatar is { } address)
        {
            var image = new Image { Width = 44, Height = 44, Stretch = Stretch.UniformToFill };
            WorkCardBuilder.BindCover(manifest, address, image, decodePixelWidth: 88);
            row.Children.Add(new Border { CornerRadius = new CornerRadius(22), Child = image });
        }
        var caption = new StackPanel { Spacing = 2, VerticalAlignment = VerticalAlignment.Center };
        caption.Children.Add(new TextBlock
        {
            Text = author.Name, FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
            TextWrapping = TextWrapping.Wrap, TextTrimming = TextTrimming.CharacterEllipsis, MaxLines = 2,
        });
        caption.Children.Add(new TextBlock
        {
            Text = $"UID {author.Id}", FlowDirection = FlowDirection.LeftToRight,
            Foreground = ParkTheme.Current.OnSurfaceVariant, FontSize = 12,
        });
        Grid.SetColumn(caption, 1);
        row.Children.Add(caption);
        return row;
    }

    /// <summary>作者搜索独立于作品搜索，数字在本页交给插件按 UID 解释。</summary>
    internal static FrameworkElement Create(InstalledSourceRecord source, MainWindow window)
    {
        var root = new WorkspacePage { Padding = new Thickness(24, 18, 24, 18), RowSpacing = 12 };
        root.RowDefinitions.Add(new() { Height = GridLength.Auto });
        root.RowDefinitions.Add(new());
        var heading = new StackPanel { Spacing = 12 };
        heading.Children.Add(root.WithHistory(ParkKit.SerifHeader($"{source.Manifest.Name} · {L.Tr("作者")}")));
        var input = new AutoSuggestBox
        {
            PlaceholderText = L.Tr("作者昵称、UID 或主页链接"),
            QueryIcon = new SymbolIcon(Symbol.Find),
        };
        root.Tag = new MainWindow.LocalSearchPage(() => input.Focus(FocusState.Keyboard));
        AutomationProperties.SetName(input, input.PlaceholderText);
        heading.Children.Add(input);
        root.Children.Add(heading);

        var candidates = new StackPanel { Spacing = 6 };
        var actions = new StackPanel { Spacing = 8 };
        var results = new ScrollViewer
        {
            HorizontalContentAlignment = HorizontalAlignment.Stretch,
            Content = new StackPanel { Spacing = 12, Children = { candidates, actions } },
        };
        Grid.SetRow(results, 1);
        root.Children.Add(results);
        var ids = new HashSet<string>(StringComparer.Ordinal);
        var stalledPages = 0;
        var sources = AppHost.Instance.Sources;
        CancellationTokenSource? pending = null;
        Task<bool> Review(SiteVerification page, CancellationToken token) =>
            SiteReview.ShowAsync(root, window, page, token);
        void Notice(string text) => actions.Children.Add(new TextBlock { Text = text, TextWrapping = TextWrapping.Wrap });

        void Reset()
        {
            pending?.Cancel();
            pending = null;
            ids.Clear();
            stalledPages = 0;
            candidates.Children.Clear();
            actions.Children.Clear();
            results.ChangeView(null, 0, null, true);
        }

        async Task Search(string keyword, int page)
        {
            if (page == 1) Reset();
            if (keyword.Length == 0 || pending != null) return;
            using var request = new CancellationTokenSource();
            pending = request;
            actions.Children.Clear();
            actions.Children.Add(ParkKit.PageLoading());
            try
            {
                // URL 先交给本站链接解析器，不把未知链接当昵称发送给站点。
                if (keyword.Contains("://", StringComparison.Ordinal))
                {
                    if (Uri.TryCreate(keyword, UriKind.Absolute, out var uri) && uri.Scheme == "https" &&
                        uri.UserInfo.Length == 0 && uri.IsDefaultPort && !keyword.Any(char.IsWhiteSpace))
                    {
                        var target = await sources.ResolveContentLinkAsync(source.Key, keyword, request.Token, Review, currentSiteOnly: true);
                        request.Token.ThrowIfCancellationRequested();
                        if (target.Kind == "search")
                        {
                            actions.Children.Clear();
                            window.OpenSource(source.Key, link: target.Target, returnView: root);
                            return;
                        }
                    }
                    actions.Children.Clear();
                    Notice(L.Tr("无法识别作者主页链接"));
                    return;
                }

                var result = await sources.SearchAuthorsAsync(source.Key, keyword, page, null, request.Token, Review);
                request.Token.ThrowIfCancellationRequested();
                actions.Children.Clear();
                var previous = ids.Count;
                foreach (var author in result.Items)
                {
                    if (!ids.Add(author.Id)) continue;
                    var button = new Button
                    {
                        Content = Identity(source.Manifest, author), Padding = new Thickness(12, 8, 12, 8),
                        HorizontalAlignment = HorizontalAlignment.Stretch, HorizontalContentAlignment = HorizontalAlignment.Stretch,
                    };
                    AutomationProperties.SetName(button, $"{author.Name} · UID {author.Id}");
                    button.Click += (_, _) => window.OpenSource(source.Key, link: author.Url, returnView: root);
                    candidates.Children.Add(button);
                }
                stalledPages = ids.Count > previous ? 0 : stalledPages + 1;
                if (result.HasNext && stalledPages < 3 && (result.Total is null || ids.Count < result.Total))
                    actions.Children.Add(ParkKit.TonalButton(L.Tr("加载更多"), onClick: () => _ = Search(keyword, page + 1)));
                else if (ids.Count == 0) Notice(L.Tr("没有找到匹配的作者"));
            }
            catch (Exception) when (request.IsCancellationRequested)
            {
                // 切换标签或打开前一页候选会卸载当前视图。回来时可继续同一页，不自动重发。
                if (pending == request)
                {
                    actions.Children.Clear();
                    actions.Children.Add(ParkKit.TonalButton(L.Tr("重试"), onClick: () => _ = Search(keyword, page)));
                }
            }
            catch (Exception error)
            {
                actions.Children.Clear();
                if (error is SourceError { Code: "LOGIN_REQUIRED" })
                {
                    Notice(L.Tr("昵称搜索需要登录，仍可输入 UID 或主页链接。"));
                    var login = ParkKit.TonalButton(L.Tr("登录"));
                    login.Click += async (_, _) =>
                    {
                        if (root.XamlRoot is { } xaml) await SiteAccountDialog.ShowAsync(xaml, source);
                    };
                    actions.Children.Add(login);
                }
                else Notice(error is SourceError failure
                    ? L.TranslatePlugin(source.Manifest.I18n, failure.RawMessage, failure.Params)
                    : L.Tr("站点加载失败，请重试"));
                actions.Children.Add(ParkKit.TonalButton(L.Tr("重试"), onClick: () => _ = Search(keyword, page)));
            }
            finally
            {
                if (pending == request) pending = null;
            }
        }

        input.TextChanged += (_, e) =>
        {
            if (e.Reason == AutoSuggestionBoxTextChangeReason.UserInput) Reset();
        };
        input.QuerySubmitted += async (_, e) => await Search(e.QueryText.Trim(), 1);
        root.Unloaded += (_, _) => pending?.Cancel();
        return root;
    }
}
