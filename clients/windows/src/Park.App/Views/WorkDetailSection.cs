using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Park.App.Controls;
using Park.App.Services;
using Park.App.Theme;
using Park.Core.Localization;
using Park.Core.Models;
using Park.Engine.Runtime;

namespace Park.App.Views;

internal static class WorkDetailSection
{
    internal static TextBlock Heading(string title) => new()
    {
        Text = title, FontSize = 18, FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
        TextWrapping = TextWrapping.Wrap, Margin = new Thickness(0, 10, 0, 0),
    };

    internal static FlowWrapPanel Cards(IReadOnlyList<WorkItem> works, SourceManifest? source,
        WorkNavigationCallbacks navigation, DiscoveryTitles titles)
    {
        var aspect = CoverLayoutHelper.ComputeBatchAspect(works, source?.Type, source?.Category);
        var grid = new FlowWrapPanel { HorizontalSpacing = 10, VerticalSpacing = 14, Tag = aspect };
        AppendCards(grid, works, navigation, titles);
        grid.SizeChanged += (_, args) =>
        {
            var available = args.NewSize.Width;
            if (available <= 0 || available == args.PreviousSize.Width) return;
            var columns = CoverLayoutHelper.ComputeGridColumns(available, aspect);
            var width = CoverLayoutHelper.ComputeFluidItemWidth(available, columns, grid.HorizontalSpacing);
            foreach (FrameworkElement card in grid.Children) card.Width = width;
        };
        return grid;
    }

    private static void AppendCards(FlowWrapPanel grid, IReadOnlyList<WorkItem> works, WorkNavigationCallbacks navigation, DiscoveryTitles titles)
    {
        var width = grid.Children.FirstOrDefault() is FrameworkElement first ? first.Width : 186;
        foreach (var work in works)
            grid.Children.Add(WorkCardBuilder.CreateCard(work, navigation, width, showSource: false, aspectRatio: (double)grid.Tag, bindTitle: titles.Bind));
    }

    internal static FrameworkElement Create(WorkDetail detail, SourceManifest? source, bool comments,
        WorkNavigationCallbacks navigation, ReviewSitePage review, Func<string, string, FrameworkElement> contentLink, DiscoveryTitles titles, JsonObject? parent = null)
    {
        var panel = new StackPanel { Spacing = 8 };
        var rows = new StackPanel { Spacing = 8 };
        var actions = new StackPanel { Spacing = 6 };
        var contents = new StackPanel { Spacing = 8, Visibility = Visibility.Collapsed };
        var sorting = new ComboBox { Header = L.Tr("排序"), Visibility = Visibility.Collapsed };
        contents.Children.Add(sorting);
        contents.Children.Add(rows);
        contents.Children.Add(actions);
        int page = 1;
        JsonNode? cursor = null;
        bool loaded = false;
        bool buildingSorts = false;
        string sort = "default";
        var initial = comments ? Enumerable.Empty<string>() : detail.Related.Select(work => work.Id);
        var seen = new HashSet<string>(initial, StringComparer.Ordinal);
        CancellationTokenSource? pending = null;
        bool? interrupted = null;
        var inline = parent?["replies"] as JsonArray;
        bool remote = parent is null || (bool?)parent["repliesAvailable"] == true;
        string heading = parent is null ? L.Tr(comments ? "评论" : "相关作品") :
            L.Tr("查看回复 · {count}", new Dictionary<string, object?> { ["count"] = parent["replyCount"]?.ToString() ?? (inline?.Count ?? 0).ToString() });
        var recommendations = comments ? new List<WorkItem>() :
            detail.Related.Where(w => !AppHost.Instance.CurrentBlockEngine.IsBlocked(w)).ToList();
        var header = ParkKit.TonalButton(heading, onClick: () =>
        {
            var open = contents.Visibility == Visibility.Collapsed;
            contents.Visibility = open ? Visibility.Visible : Visibility.Collapsed;
            if (open && interrupted.HasValue) ResumeInterrupted();
            else if (open && !loaded)
            {
                if (inline is not null && rows.Children.Count == 0)
                    foreach (var reply in inline.OfType<JsonObject>())
                        if (reply["id"]?.ToString() is { Length: > 0 } key && seen.Add(key))
                            rows.Children.Add(CommentWithReplies(reply));
                if (remote) _ = Load();
                else loaded = true;
            }
        });
        if (comments) panel.Children.Add(header);
        else
        {
            panel.Children.Add(Heading(heading));
            contents.Visibility = Visibility.Visible;
            if (recommendations.Count > 0) rows.Children.Add(Cards(recommendations, source, navigation, titles));
        }
        panel.Children.Add(contents);
        sorting.SelectionChanged += (_, _) =>
        {
            if (buildingSorts || sorting.SelectedItem is not ComboBoxItem { Tag: string next } || next == sort) return;
            pending?.Cancel();
            pending = null;
            interrupted = null;
            sort = next;
            page = 1;
            cursor = null;
            loaded = false;
            seen.Clear();
            rows.Children.Clear();
            _ = Load();
        };
        panel.Unloaded += (_, _) => pending?.Cancel();
        panel.Loaded += (_, _) =>
        {
            if (!comments && !loaded && interrupted is null) _ = Load();
            else ResumeInterrupted();
        };
        return panel;

        void ResumeInterrupted()
        {
            if (interrupted is not bool refresh || pending is not null || !panel.IsLoaded || contents.Visibility != Visibility.Visible) return;
            interrupted = null;
            _ = Load(refresh);
        }

        FrameworkElement CommentWithReplies(JsonObject row)
        {
            var comment = Comment(row, source, contentLink, titles);
            if ((bool?)row["repliesAvailable"] == true || row["replies"] is JsonArray { Count: > 0 })
                comment.Children.Add(Create(detail, source, true, navigation, review, contentLink, titles, row));
            return comment;
        }

        async Task Load(bool refresh = false)
        {
            if (pending is not null) return;
            using var active = new CancellationTokenSource();
            pending = active;
            actions.Children.Clear();
            actions.Children.Add(new ProgressRing { IsActive = true, Width = 24, Height = 24 });
            try
            {
                var requestedPage = refresh ? 1 : page;
                var result = await AppHost.Instance.Sources.ReadDetailSectionAsync(detail, comments, requestedPage, refresh ? null : cursor, active.Token, review, sort, (string?)parent?["id"]);
                active.Token.ThrowIfCancellationRequested();
                var replace = refresh || result.Reset;
                var ids = new HashSet<string>(replace ? Enumerable.Empty<string>() : seen, StringComparer.Ordinal);
                var incoming = new List<WorkItem>();
                var added = new List<UIElement>();
                var fresh = false;
                foreach (var row in result.Items)
                {
                    if (!ids.Add(row["id"]!.ToString())) continue;
                    fresh = true;
                    if (comments) added.Add(CommentWithReplies(row));
                    else
                    {
                        var work = WorkItem.FromJson(detail.Item.Source, row, source?.Type);
                        if (!AppHost.Instance.CurrentBlockEngine.IsBlocked(work)) incoming.Add(work);
                    }
                }
                var more = result.HasNext && (fresh || requestedPage == 1);
                var nextPage = checked(result.Page + 1);
                if (comments)
                {
                    if (replace) rows.Children.Clear();
                    foreach (var row in added) rows.Children.Add(row);
                }
                else
                {
                    if (replace) rows.Children.Clear();
                    if (rows.Children.FirstOrDefault() is FlowWrapPanel grid) AppendCards(grid, incoming, navigation, titles);
                    else if (incoming.Count > 0) rows.Children.Add(Cards(incoming, source, navigation, titles));
                }
                if (result.Sorts is { Count: > 0 } options && parent is null)
                {
                    buildingSorts = true;
                    try
                    {
                        sorting.Items.Clear();
                        foreach (var option in options.OfType<JsonObject>())
                        {
                            if (option["value"]?.ToString() is not { Length: > 0 } value) continue;
                            var label = option["label"]?.ToString() ?? value;
                            sorting.Items.Add(new ComboBoxItem { Tag = value, Content = L.TranslatePlugin(source?.I18n, label) });
                        }
                        sorting.SelectedItem = sorting.Items.OfType<ComboBoxItem>().FirstOrDefault(item => Equals(item.Tag, sort));
                        sorting.Visibility = sorting.Items.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
                    }
                    finally { buildingSorts = false; }
                }
                seen = ids;
                cursor = result.Cursor;
                page = nextPage;
                loaded = true;
                actions.Children.Clear();
                if (more) actions.Children.Add(ParkKit.TonalButton(L.Tr("加载更多"), onClick: () => _ = Load()));
                else if (rows.Children.Count == 0)
                    actions.Children.Add(new TextBlock { Text = L.Tr(comments ? "暂无评论" : "暂无内容") });
                if (comments && remote) actions.Children.Add(ParkKit.TonalButton(L.Tr("刷新"), onClick: () => _ = Load(true)));
            }
            catch (Exception) when (active.IsCancellationRequested)
            {
                if (ReferenceEquals(pending, active)) interrupted = refresh;
            }
            catch
            {
                actions.Children.Clear();
                actions.Children.Add(new TextBlock { Text = L.Tr("站点加载失败，请重试") });
                actions.Children.Add(ParkKit.TonalButton(L.Tr("重试"), onClick: () => _ = Load(refresh)));
            }
            finally
            {
                if (ReferenceEquals(pending, active))
                {
                    pending = null;
                    ResumeInterrupted();
                }
            }
        }
    }

    private static StackPanel Comment(JsonObject row, SourceManifest? source, Func<string, string, FrameworkElement> contentLink, DiscoveryTitles titles)
    {
        if (row["body"] is not JsonArray body) throw new FormatException();
        var view = new StackPanel { Spacing = 4 };
        if (row["author"]?["name"]?.ToString() is { Length: > 0 } author)
            view.Children.Add(new TextBlock { Text = author, FontWeight = Microsoft.UI.Text.FontWeights.SemiBold });
        const int previewLength = 800;
        var content = new StackPanel { Spacing = 4 };
        view.Children.Add(content);
        if ((bool?)row["spoiler"] == true)
            content.Children.Add(ParkKit.TonalButton(L.Tr("显示剧透评论"), onClick: () => Render(false)));
        else Render(false);
        return view;

        async Task ShowImage(StackPanel frame, Image image, string address)
        {
            await WorkCardBuilder.LoadCoverIntoImageAsync(source, address, image);
            if (image.Source is null)
            {
                frame.Children.Clear();
                frame.Children.Add(contentLink(address, L.Tr("查看图片")));
            }
        }

        void Render(bool expanded)
        {
            content.Children.Clear();
            var remaining = expanded ? int.MaxValue : previewLength;
            foreach (var part in body.OfType<JsonObject>())
            {
                if (remaining <= 0) break;
                var text = (string?)part["text"];
                var address = (string?)part["url"];
                if ((string?)part["type"] == "image" && !string.IsNullOrEmpty(address))
                {
                    var image = new Image { MaxHeight = 460, Stretch = Stretch.Uniform, HorizontalAlignment = HorizontalAlignment.Left };
                    var frame = new StackPanel();
                    frame.Children.Add(image);
                    content.Children.Add(frame);
                    _ = ShowImage(frame, image, address);
                }
                else if ((text ?? address) is { Length: > 0 } value)
                {
                    var length = Math.Min(remaining,value.Length);
                    if (length < value.Length && char.IsHighSurrogate(value[length - 1])) length--;
                    var preview = value[..length];
                    if ((string?)part["type"] == "link" && !string.IsNullOrEmpty(address))
                        content.Children.Add(contentLink(address, preview));
                    else
                    {
                        var block = new TextBlock { Text = preview, TextWrapping = TextWrapping.Wrap, IsTextSelectionEnabled = true };
                        if (!string.IsNullOrWhiteSpace(text)) titles.BindText(block);
                        content.Children.Add(block);
                    }
                }
                remaining -= text?.Length ?? 0;
            }
            if (body.OfType<JsonObject>().Sum(part => ((string?)part["text"])?.Length ?? 0) > previewLength)
                content.Children.Add(ParkKit.TonalButton(L.Tr(expanded ? "收起" : "展开全文"), onClick: () => Render(!expanded)));
        }
    }
}
