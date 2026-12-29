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
using NoteEntry = Park.Native.Bindings.NovelNote;
using Windows.Media.Core;
using Windows.Media.SpeechSynthesis;
using Windows.Storage.Streams;
using Windows.System;

namespace Park.App.Views;

public static class WorkDetailAndReadersViews
{
    public static FrameworkElement CreateWorkDetailView(
        WorkItem initialWork,
        MainWindow hostWindow,
        WorkNavigationCallbacks callbacks,
        WorkDetail? openedDetail = null)
    {
        var record = AppHost.Instance.Sources.GetSource(initialWork.Source);
        if (record is not null && (record.Manifest.Capabilities.MetadataOnly ||
            record.Manifest.Capabilities is { RankingOnly: true, MetadataDetail: true }))
            return WorkInformation.Create(initialWork, record.Manifest, hostWindow);
        var c = ParkTheme.Current;
        var stageHost = new Grid { Padding = new Thickness(24, 18, 24, 32) };

        var revealBlockedTemporarily = false;
        int generation = 0;
        bool rendered = false;
        CancellationTokenSource? pending = null;

        async Task LoadDetailAsync(SiteVerification? resume = null)
        {
            if (!stageHost.IsLoaded) return;
            int current = ++generation;
            pending?.Cancel();
            rendered = false;
            stageHost.Children.Clear();
            stageHost.Children.Add(ParkKit.PageLoading());
            using var request = new CancellationTokenSource();
            pending = request;
            bool CanRender() => stageHost.IsLoaded && generation == current;
            try
            {
                var srcRec = AppHost.Instance.Sources.GetSource(initialWork.Source);
                var detail = openedDetail ?? await AppHost.Instance.Sources.FetchDetailAsync(initialWork.Source, initialWork.Id, initialWork, request.Token,
                    review: (page, token) => SiteReview.ShowAsync(stageHost, hostWindow, page, token),
                    resume: resume, manualVerification: true);
                request.Token.ThrowIfCancellationRequested();
                var isFav = await AppHost.Instance.Library.IsFavoriteAsync(detail.Item.Source, detail.Item.Id);
                request.Token.ThrowIfCancellationRequested();
                var chProgress = await AppHost.Instance.Library.GetChapterProgressAsync(detail.Item.Source, detail.Item.Id, request.Token);
                request.Token.ThrowIfCancellationRequested();
                var recentHist = await AppHost.Instance.Library.GetWorkHistoryAsync(detail.Item, request.Token);
                request.Token.ThrowIfCancellationRequested();
                var tagLabels = await DetailTagMenu.ReadLabelsAsync(detail, request.Token);
                request.Token.ThrowIfCancellationRequested();
                stageHost.DispatcherQueue.TryEnqueue(() =>
                {
                    if (!CanRender()) return;
                    rendered = true;
                    stageHost.Children.Clear();
                    if (!revealBlockedTemporarily && AppHost.Instance.CurrentBlockEngine.IsBlocked(detail))
                    {
                        var revealBtn = ParkKit.TonalButton(L.Tr("临时显示本页已屏蔽内容"), "\uE7B3", onClick: () =>
                        {
                            revealBlockedTemporarily = true;
                            _ = LoadDetailAsync();
                        });
                        stageHost.Children.Add(ParkKit.EmptyState("\uE7BA", L.Tr("已隐藏屏蔽内容"), detail.Item.Source, revealBtn));
                        return;
                    }

                    var scroll = new ScrollViewer { VerticalScrollBarVisibility = ScrollBarVisibility.Auto };
                    var outer = new StackPanel { Spacing = 24, MaxWidth = 1220 };

                    var aspect = CoverLayoutHelper.ItemAspect(detail.Item, srcRec?.Manifest.Category);
                    double coverWidth = aspect > 1.15 ? 320 : 220;
                    const double columnSpacing = 20;
                    var heroGrid = new Grid { ColumnSpacing = columnSpacing };
                    heroGrid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
                    heroGrid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
                    heroGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(coverWidth) });
                    heroGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });

                    var coverBox = new Grid
                    {
                        Width = coverWidth,
                        VerticalAlignment = VerticalAlignment.Top,
                        MaxHeight = 420,
                        CornerRadius = new CornerRadius(12),
                        Background = c.Card,
                        BorderBrush = c.OutlineVariant,
                        BorderThickness = new Thickness(1),
                    };
                    var phIcon = new FontIcon
                    {
                        Glyph = ParkKit.MediaSemanticGlyph(detail.Item.MediaKind),
                        FontSize = 40,
                        Foreground = c.OnSurfaceVariant,
                    };
                    var coverImg = new Image { Stretch = Stretch.Uniform };
                    coverBox.Children.Add(phIcon);
                    coverBox.Children.Add(coverImg);
                    var previewCover = initialWork.Cover;
                    var detailCover = detail.Item.Cover;
                    var blurred = initialWork.CoverBlurred || detail.Item.CoverBlurred;
                    if (!string.IsNullOrEmpty(previewCover) && !string.IsNullOrEmpty(detailCover) && previewCover != detailCover)
                    {
                        PrivatePreview.Bind(coverImg, async (_, ct) =>
                        {
                            var images = AppHost.Instance.Images;
                            try { return await images.FetchImageBytesAsync(srcRec?.Manifest, previewCover, ct: ct); }
                            catch (Exception) when (!ct.IsCancellationRequested)
                            {
                                return await images.FetchImageBytesAsync(srcRec?.Manifest, detailCover, ct: ct);
                            }
                        }, blurred, phIcon);
                    }
                    else if ((string.IsNullOrEmpty(previewCover) ? detailCover : previewCover) is { Length: > 0 } cover)
                        WorkCardBuilder.BindCover(srcRec?.Manifest, cover, coverImg, phIcon, blurred);
                    heroGrid.Children.Add(coverBox);

                    var rightCol = new StackPanel { Spacing = 14 };
                    var title = new TextBlock
                    {
                        Text = detail.Item.Title, FontFamily = ParkTheme.SansFont, FontSize = 26, FontWeight = FontWeights.SemiBold,
                        Foreground = c.OnSurface, TextWrapping = TextWrapping.Wrap,
                    };
                    void FullText(TextBlock block)
                    {
                        ToolTipService.SetToolTip(block, new TextBlock
                        {
                            Text = block.Text, TextWrapping = TextWrapping.Wrap, MaxWidth = 480,
                        });
                        rightCol.Children.Add(block);
                    }
                    FullText(title);
                    var titles = new DiscoveryTitles();
                    titles.BindText(title);
                    rightCol.Children.Add(titles.Controls);
                    bool hasSubtitle = !string.IsNullOrWhiteSpace(detail.Item.Subtitle) && detail.Item.Subtitle != detail.Item.Title;
                    if (hasSubtitle)
                    {
                        FullText(new TextBlock
                        {
                            Text = detail.Item.Subtitle, FontFamily = ParkTheme.SansFont, FontSize = 14,
                            Foreground = c.OnSurfaceVariant, MaxLines = 1, TextTrimming = TextTrimming.CharacterEllipsis,
                        });
                    }

                    // Primary + Secondary Action Bar
                    var actionRow = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 10 };
                    if (srcRec?.Manifest is { Category: "onlineGame", Capabilities.OnlineGame: true })
                        actionRow.Children.Add(ParkKit.PrimaryButton(L.Tr("开始游戏"), onClick: () =>
                            hostWindow.NavigatePrimary(() => GamePlayerView.Create(detail.Item,srcRec.ScriptSha256,hostWindow))));
                    if (srcRec?.Manifest is { Category:"game",Capabilities.GameResources:true })
                        actionRow.Children.Add(ParkKit.TonalButton(L.Tr("查看游戏资源"), onClick:() =>
                            hostWindow.NavigatePrimary(() => new GameResourceView(detail.Item,hostWindow))));

                    // Back reuses this view and its scroll offset. Refresh only the local
                    // progress for this work, without reloading the plugin or all chapter views.
                    var positions = new DetailResume(scroll, hostWindow, detail, recentHist, chProgress);
                    var positionsStatus = new TextBlock { TextWrapping = TextWrapping.Wrap, Visibility = Visibility.Collapsed };
                    positions.Failed += () =>
                    {
                        positionsStatus.Text = L.Tr("操作失败，请重试");
                        positionsStatus.Visibility = Visibility.Visible;
                    };
                    positions.Changed += () => positionsStatus.Visibility = Visibility.Collapsed;
                    var primaryLabel = detail.Item.MediaKind is "video" or "voice" ? L.Tr("播放") : L.Tr("阅读");
                    var articleStack = new StackPanel { Spacing = 14, MaxWidth = 820 };
                    if (detail.Item.MediaKind == "article" && detail.Blocks.Count > 0)
                        actionRow.Children.Add(ParkKit.PrimaryButton(L.Tr("阅读"), "\uE8F1", () => articleStack.StartBringIntoView()));
                    if (detail.Item.MediaKind == "tavern" && srcRec?.Manifest.RawManifest["capabilities"]?["tavernAsset"]?.GetValue<bool>() == true)
                        actionRow.Children.Add(TavernSourceView.Entry(detail.Item, hostWindow));

                    FrameworkElement? voiceDirectory = null;
                    if (detail.Item.MediaKind == "voice" && detail.Item.RawJson["voiceRoot"] is System.Text.Json.Nodes.JsonObject root &&
                        root["type"]?.ToString() == "directory" && root["id"]?.ToString() is { Length: > 0 } rootId && srcRec != null)
                    {
                        voiceDirectory = VoiceDirectoryView.Create(detail, rootId, srcRec.ScriptSha256, ReviewSection, (album, track) =>
                        {
                            positions.Open(() => WorkDestination.OpenConsumptionView(album, track.Id, track.Title,
                                0, positions.Chapter(track.Id)?.Position ?? 0, hostWindow));
                        });
                        actionRow.Children.Add(ParkKit.PrimaryButton(L.Tr("目录"), "\uE8FD", () => voiceDirectory.StartBringIntoView()));
                    }
                    else if (detail.EffectiveChapters.Count > 0)
                    {
                        string PrimaryLabel() => positions.Continuing && detail.Item.MediaKind is "comic" or "novel"
                            ? L.Tr("继续阅读") : primaryLabel;
                        var primary = ParkKit.PrimaryButton(PrimaryLabel(), "\uE768", () => positions.Open(() =>
                        {
                            var target = positions.Target;
                            WorkDestination.OpenConsumptionView(detail, target.ChapterId, target.ChapterTitle,
                                target.Page, target.PositionSeconds, hostWindow);
                        }));
                        positions.Changed += () => ParkKit.SetTonalButtonLabel(primary, PrimaryLabel());
                        actionRow.Children.Add(primary);
                    }

                    var favBtn = ParkKit.TonalButton(L.Tr("本地收藏"), isFav ? "\uE735" : "\uE734", selected: isFav);
                    var favoriteStatus = new TextBlock { TextWrapping = TextWrapping.Wrap, Visibility = Visibility.Collapsed };
                    int favoriteRevision = 0;
                    async Task ReadFavoriteAsync()
                    {
                        int revision = ++favoriteRevision;
                        try
                        {
                            bool current = await AppHost.Instance.Library.IsFavoriteAsync(detail.Item.Source, detail.Item.Id);
                            if (!favBtn.IsLoaded || favoriteRevision != revision) return;
                            ParkKit.SetTonalButtonSelection(favBtn, current, current ? "\uE735" : "\uE734");
                        }
                        catch (Exception) { if (favBtn.IsLoaded) FavoriteError(); }
                    }
                    void FavoriteError()
                    {
                        favoriteStatus.Text = L.Tr("操作失败，请重试");
                        favoriteStatus.Visibility = Visibility.Visible;
                    }
                    void WorkChanged(string uid)
                    {
                        if (uid == detail.Item.Uid) favBtn.DispatcherQueue.TryEnqueue(() => _ = ReadFavoriteAsync());
                    }
                    favBtn.Loaded += (_, _) => { AppHost.Instance.Library.WorkChanged += WorkChanged; _ = ReadFavoriteAsync(); };
                    favBtn.Unloaded += (_, _) => { favoriteRevision++; AppHost.Instance.Library.WorkChanged -= WorkChanged; };
                    favBtn.Click += async (_, _) =>
                    {
                        if (!favBtn.IsEnabled) return;
                        favBtn.IsEnabled = false;
                        favoriteStatus.Visibility = Visibility.Collapsed;
                        try { await FavoriteCommand.ToggleAsync(favBtn, detail.Item, callbacks); }
                        catch (Exception) { if (favBtn.IsLoaded) FavoriteError(); }
                        finally { favBtn.IsEnabled = true; }
                    };
                    actionRow.Children.Add(favBtn);
                    if (srcRec?.Manifest.Capabilities.Interaction == true &&
                        srcRec.Manifest.RawManifest["capabilities"]?["favorites"]?.GetValue<bool>() == true)
                    {
                        var original = ParkKit.TonalButton(L.Tr("原站收藏"));
                        original.Click += async (_, _) =>
                        {
                            if (original.XamlRoot is { } root) await SiteInteractionDialog.ShowAsync(root, detail.Item);
                        };
                        actionRow.Children.Add(original);
                    }
                    if (detail.Chapters is { Count: > 0 } && detail.CanSubscribeWork)
                    {
                        var subscribe=ParkKit.TonalButton(L.Tr("订阅作品更新"));
                        Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(subscribe,L.Tr("订阅作品更新"));
                        CancellationTokenSource? saving=null;
                        subscribe.Unloaded+=(_,_)=>saving?.Cancel();
                        subscribe.Click+=async (_,_) => {
                            if(saving is not null)return;
                            using var request=new CancellationTokenSource();saving=request;subscribe.IsEnabled=false;
                            try {
                                var app=AppHost.Instance;
                                var normalize = (string source, string dimension, string input, CancellationToken token) =>
                                    app.Sources.NormalizeSubscriptionAsync(source, dimension, input, token,
                                        (page, reviewToken) => SiteReview.ShowAsync(stageHost, hostWindow, page, reviewToken));
                                var result=await DetailSubscriptions.SaveAsync(app.Database,detail.Item.Source,"work",detail.Item.Id,
                                    detail.Item.Title,normalize,request.Token);
                                if(!request.IsCancellationRequested){
                                    favoriteStatus.Text=result.Added?L.Tr("已添加更新订阅"):L.Tr("该订阅目标已存在");
                                    favoriteStatus.Visibility=Visibility.Visible;
                                }
                            }
                            catch(OperationCanceledException) when(request.IsCancellationRequested){ }
                            catch(Exception){if(subscribe.IsLoaded)FavoriteError();}
                            finally{saving=null;subscribe.IsEnabled=true;}
                        };
                        actionRow.Children.Add(subscribe);
                    }

                    bool descending = false;
                    var capabilities = srcRec?.Manifest.Capabilities;
                    if (Park.Library.DownloadCoordinator.IsAttachmentBundle(detail.Item))
                    {
                        var bundleButton = ParkKit.TonalButton(L.Tr("下载"));
                        bundleButton.Click += async (_, _) =>
                        {
                            bundleButton.IsEnabled = false;
                            try
                            {
                                await AppHost.Instance.Downloads.EnqueueNativeAsync(detail.Item, []);
                                ParkKit.SetTonalButtonLabel(bundleButton,L.Tr("已加入下载队列"));
                            }
                            catch { ParkKit.SetTonalButtonLabel(bundleButton,L.Tr("重试")); bundleButton.IsEnabled = true; }
                        };
                        actionRow.Children.Add(bundleButton);
                    }
                    else if ((capabilities?.Chapter == true || capabilities?.TextChapter == true ||
                        detail.Item.MediaKind == "video" && capabilities?.Videos == true && srcRec?.Manifest.Category != "live") && detail.EffectiveChapters.Count > 0)
                    {
                        actionRow.Children.Add(ParkKit.TonalButton(L.Tr("下载"), "\uE896", onClick: async () =>
                            await ChapterDirectory.ChooseAsync(hostWindow, detail, true, descending, () => Task.CompletedTask)));
                    }

                    if (!string.IsNullOrEmpty(detail.Url) && Uri.TryCreate(detail.Url, UriKind.Absolute, out var origUri))
                    {
                        actionRow.Children.Add(ParkKit.TonalButton("URL", "\uE8A7", onClick: () => _ = Launcher.LaunchUriAsync(origUri)));
                    }

                    foreach (var button in actionRow.Children.OfType<Button>())
                        button.CornerRadius = new CornerRadius(20);
                    rightCol.Children.Add(actionRow);
                    rightCol.Children.Add(favoriteStatus);
                    rightCol.Children.Add(positionsStatus);

                    // Keep the synopsis and tags aligned with the full-width chapter section.
                    var overview = new StackPanel { Spacing = 12 };
                    if (!string.IsNullOrWhiteSpace(detail.Description))
                    {
                        var description = new TextBlock
                        {
                            Text = detail.Description,
                            FontFamily = ParkTheme.SansFont,
                            FontSize = 14,
                            LineHeight = 22,
                            MaxWidth = 720,
                            HorizontalAlignment = HorizontalAlignment.Left,
                            Foreground = c.OnSurface,
                            TextWrapping = TextWrapping.Wrap,
                            IsTextSelectionEnabled = true,
                        };
                        titles.BindText(description);
                        overview.Children.Add(description);
                    }

                    string TranslateGroup(string label) => L.TranslatePlugin(srcRec?.Manifest.I18n, label);
                    if (DetailTagSearch.Create(detail, (source, keyword, filters) =>
                        hostWindow.OpenSource(source, keyword, filters, returnView: stageHost), tagLabels, TranslateGroup) is { } multiTag)
                        overview.Children.Add(multiTag);
                    var tagList = DetailTagSearch.Groups();
                    if (detail.Item.Authors.Count > 0 && !detail.TagGroups.SelectMany(group => group.Tags)
                        .Any(tag => detail.Item.Authors.Contains(tag.Name)))
                    {
                        var authors = DetailTagSearch.AddGroup(tagList, L.Tr("作者"));
                        var authorSearch = detail.Item.RawJson["authorSearch"] as System.Text.Json.Nodes.JsonObject;
                        foreach (var author in detail.Item.Authors)
                        {
                            var authorButton = DetailTagSearch.Chip(author);
                            var status = new TextBlock { Visibility = Visibility.Collapsed, TextWrapping = TextWrapping.Wrap };
                            DetailTagMenu.Attach(authorButton,status,detail.Item.Source,new TagEntry(author,
                                authorSearch?["keyword"]?.ToString() ?? author, Filters:authorSearch?["filters"] as System.Text.Json.Nodes.JsonObject),
                                "",null,detail.CanSubscribe,ReviewSection);
                            if (authorSearch?["url"]?.ToString() is { Length: > 0 } address)
                                authors.Children.Add(ContentLink(address, author, authorButton, status));
                            else
                            {
                                authorButton.Click += (_, _) => callbacks.SearchTagInSource?.Invoke(detail.Item.Source,
                                    authorSearch?["keyword"]?.ToString() ?? author, authorSearch?["filters"] as System.Text.Json.Nodes.JsonObject);
                                authors.Children.Add(authorButton);
                                tagList.Children.Add(status);
                            }
                        }
                    }

                    var tagUpdates = new List<Action<Dictionary<(string,string),string>>>();
                    foreach (var group in detail.TagGroups)
                    {
                        if (group.Tags.Count == 0) continue;
                        var wrap = DetailTagSearch.AddGroup(tagList, TranslateGroup(group.Label));
                        var tagStatus = new TextBlock { Visibility=Visibility.Collapsed, TextWrapping=TextWrapping.Wrap };
                        foreach (var tag in group.Tags)
                        {
                            var label = tagLabels.GetValueOrDefault((group.Namespace,tag.Name));
                            var chip = DetailTagSearch.Chip(label ?? tag.Name, tag.Count, click: () => callbacks.SearchTagInSource?.Invoke(detail.Item.Source, tag.Keyword, tag.Filters));
                            DetailTagMenu.Attach(chip,tagStatus,detail.Item.Source,tag,group.Namespace,label,detail.CanSubscribe,ReviewSection);
                            var refreshLabel = titles.BindTag((TextBlock)chip.Content, tag.Name, group.Namespace, label);
                            tagUpdates.Add(labels =>
                            {
                                var translated = labels.GetValueOrDefault((group.Namespace,tag.Name));
                                refreshLabel(translated);
                                DetailTagMenu.Attach(chip,tagStatus,detail.Item.Source,tag,group.Namespace,translated,detail.CanSubscribe,ReviewSection);
                            });
                            wrap.Children.Add(chip);
                        }
                        tagList.Children.Add(tagStatus);
                    }
                    if (tagList.Children.Count > 0) overview.Children.Add(tagList);

                    if (tagUpdates.Count > 0 && DictionarySettings.Offered(detail.Item.Source,L.CurrentLocale))
                    {
                        var locale = L.CurrentLocale;
                        void OpenDictionary() => hostWindow.NavigatePrimary(() =>
                        {
                            var panel = new StackPanel { Spacing = 12, Padding = new Thickness(24) };
                            panel.Children.Add(new TextBlock { Text = L.Tr("翻译包管理"), FontSize = 22, FontWeight = FontWeights.SemiBold });
                            panel.Children.Add(new DictionarySettings(detail.Item.Source,locale));
                            return new ScrollViewer { Content = panel };
                        }, true, stageHost);
                        var guide = new DictionaryReminder(detail.Item.Source,locale,OpenDictionary,async () =>
                        {
                            var labels = await DetailTagMenu.ReadLabelsAsync(detail);
                            foreach (var refresh in tagUpdates) refresh(labels);
                        });
                        rightCol.Children.Add(guide);
                    }
                    Grid.SetColumn(rightCol, 1);
                    heroGrid.Children.Add(rightCol);
                    var textSettings = new Windows.UI.ViewManagement.UISettings();
                    void ArrangeHeader()
                    {
                        double width = heroGrid.ActualWidth;
                        if (width <= 0) return;
                        double actionWidth = (actionRow.Children.Count - 1) * actionRow.Spacing;
                        foreach (var button in actionRow.Children)
                        {
                            button.Measure(new Windows.Foundation.Size(double.PositiveInfinity, double.PositiveInfinity));
                            actionWidth += button.DesiredSize.Width;
                        }
                        double sideWidth = width - coverWidth - columnSpacing;
                        bool sideBySide = width >= 720 && sideWidth >= Math.Max(actionWidth, 440 * textSettings.TextScaleFactor);
                        heroGrid.ColumnSpacing = sideBySide ? columnSpacing : 0;
                        heroGrid.RowSpacing = sideBySide ? 0 : 18;
                        heroGrid.ColumnDefinitions[0].Width = sideBySide ? new GridLength(coverWidth) : new GridLength(1, GridUnitType.Star);
                        heroGrid.ColumnDefinitions[1].Width = sideBySide ? new GridLength(1, GridUnitType.Star) : new GridLength(0);
                        var ratio = Math.Clamp(aspect, 0.5, 1.9);
                        // Leave room for the title and primary action above the fold.
                        var stackedHeight = Math.Clamp(width * .4, 132, 204);
                        var targetWidth = sideBySide ? coverWidth : stackedHeight * ratio;
                        coverBox.Width = Math.Min(targetWidth, width);
                        coverBox.Height = Math.Min(420, coverBox.Width / ratio);
                        var scale = textSettings.TextScaleFactor;
                        var reserved = 48 + rightCol.Spacing + (hasSubtitle ? 20 * scale + rightCol.Spacing : 0);
                        title.MaxLines = sideBySide ? Math.Clamp((int)((coverBox.Height - reserved) / (38 * scale)), 1, 6) : 3;
                        Grid.SetColumn(rightCol, sideBySide ? 1 : 0);
                        Grid.SetRow(rightCol, sideBySide ? 0 : 1);
                        actionRow.Orientation = actionWidth <= (sideBySide ? sideWidth : width)
                            ? Orientation.Horizontal : Orientation.Vertical;
                    }
                    heroGrid.SizeChanged += (_, _) => ArrangeHeader();
                    outer.Children.Add(heroGrid);
                    if (overview.Children.Count > 0)
                        outer.Children.Add(new Border
                        {
                            Child = overview, Padding = new Thickness(18, 16, 18, 16),
                            Background = c.Card, CornerRadius = new CornerRadius(14),
                        });

                    // Article Sequential Blocks (for type: 'article' feed posts)
                    if (detail.Blocks.Count > 0)
                    {
                        foreach (var blk in detail.Blocks)
                        {
                            if (blk.Type == "text" && !string.IsNullOrWhiteSpace(blk.Text))
                            {
                                articleStack.Children.Add(new TextBlock
                                {
                                    Text = blk.Text,
                                    FontFamily = ParkTheme.SansFont,
                                    FontSize = 15,
                                    LineHeight = 26,
                                    Foreground = c.OnSurface,
                                    TextWrapping = TextWrapping.Wrap,
                                    IsTextSelectionEnabled = true,
                                });
                            }
                            else if (blk.Type == "image" && !string.IsNullOrEmpty(blk.Url))
                            {
                                var blkImg = new Image { MaxHeight = 680, Stretch = Stretch.Uniform };
                                _ = WorkCardBuilder.LoadCoverIntoImageAsync(srcRec?.Manifest, blk.Url, blkImg);
                                articleStack.Children.Add(blkImg);
                            }
                            else if (blk.Type == "video" && !string.IsNullOrWhiteSpace(blk.VideoId))
                            {
                                var target = new ChapterInfo(blk.VideoId, L.Tr("播放视频"));
                                var video = detail with { Chapters = [target], SingleChapterId = target.Id };
                                var frame = new Grid { Height = 180, Background = c.ContainerHigh, CornerRadius = new CornerRadius(12) };
                                if (!string.IsNullOrWhiteSpace(blk.Preview))
                                {
                                    var image = new Image { Stretch = Stretch.Uniform };
                                    var placeholder = new FontIcon { Glyph = "\uE714", Foreground = c.OnSurfaceVariant };
                                    frame.Children.Add(placeholder);
                                    frame.Children.Add(image);
                                    WorkCardBuilder.BindCover(srcRec?.Manifest, blk.Preview, image, placeholder, blk.Blurred);
                                }
                                var play = ParkKit.PrimaryButton(target.Title, "\uE768", () =>
                                    positions.Open(() => WorkDestination.PlayArticle(video, target, positions.Chapter(target.Id)?.Position ?? 0, hostWindow)));
                                play.HorizontalAlignment = HorizontalAlignment.Center;
                                play.VerticalAlignment = VerticalAlignment.Center;
                                frame.Children.Add(play);
                                articleStack.Children.Add(frame);
                            }
                        }
                        outer.Children.Add(articleStack);
                    }

                    // Chapters / Episodes List
                    if (voiceDirectory != null) outer.Children.Add(voiceDirectory);
                    else if (detail.EffectiveChapters.Count > 0 && detail.Blocks.Count == 0)
                    {
                        var directory = new StackPanel { Spacing = 8 };
                        var controls = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
                        var entries = new ContentControl { HorizontalContentAlignment = HorizontalAlignment.Stretch };
                        var sort = new Button();
                        void RenderDirectory()
                        {
                            sort.Content = L.Tr(descending ? "倒序" : "正序");
                            var ordered = descending ? detail.EffectiveChapters.Reverse() : detail.EffectiveChapters;
                            var chRows = ordered.Select(ch =>
                            {
                                var snap = positions.Chapter(ch.Id);
                                var rowGrid = new Grid();
                                rowGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                                rowGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

                                var titleLbl = new TextBlock
                                {
                                    Text = snap?.Read == true ? $"✓ {ch.Title}" : ch.Title,
                                    FontFamily = ParkTheme.SansFont,
                                    Foreground = snap?.Read == true ? c.OnSurfaceVariant : c.OnSurface,
                                    VerticalAlignment = VerticalAlignment.Center,
                                };
                                rowGrid.Children.Add(titleLbl);

                                var openChBtn = ParkKit.TonalButton(primaryLabel, "\uE768", onClick: () =>
                                    positions.Open(() =>
                                    {
                                        var position = positions.Chapter(ch.Id);
                                        WorkDestination.OpenConsumptionView(detail, ch.Id, ch.Title,
                                            position?.LastPage ?? 0, position?.Position ?? 0, hostWindow);
                                    }));
                                Grid.SetColumn(openChBtn, 1);
                                rowGrid.Children.Add(openChBtn);
                                return (UIElement)rowGrid;
                            });
                            entries.Content = ParkKit.RowGroupCard(null, chRows);
                        }
                        sort.Click += (_, _) => { descending = !descending; RenderDirectory(); };
                        controls.Children.Add(sort);
                        if (detail.Item.MediaKind != "video")
                        {
                            controls.Children.Add(ParkKit.TonalButton(L.Tr("管理章节"), onClick: async () =>
                                await ChapterDirectory.ChooseAsync(hostWindow, detail, false, descending, positions.RefreshAsync)));
                        }
                        positions.ReadMarksChanged += RenderDirectory;
                        RenderDirectory();
                        var chapterHeader = new Grid { ColumnSpacing = 12 };
                        chapterHeader.ColumnDefinitions.Add(new() { Width = new GridLength(1, GridUnitType.Star) });
                        chapterHeader.ColumnDefinitions.Add(new() { Width = GridLength.Auto });
                        chapterHeader.Children.Add(new TextBlock
                        {
                            Text = $"{L.Tr("章节")} · {detail.EffectiveChapters.Count}",
                            FontSize = 18, FontWeight = FontWeights.SemiBold, Foreground = c.OnSurface,
                            TextWrapping = TextWrapping.Wrap, VerticalAlignment = VerticalAlignment.Center,
                        });
                        Grid.SetColumn(controls, 1);
                        chapterHeader.Children.Add(controls);
                        directory.Children.Add(chapterHeader);
                        directory.Children.Add(entries);
                        outer.Children.Add(directory);
                    }

                    if (detail.Variants.Count > 0 || !string.IsNullOrWhiteSpace(detail.Item.WorkCode))
                    {
                        var editions = new List<UIElement>();
                        foreach (var variant in detail.Variants)
                        {
                            var labels = (variant.RawJson["editions"] as System.Text.Json.Nodes.JsonArray)?
                                .Select(entry => L.TranslatePlugin(srcRec?.Manifest.I18n, entry?.ToString() ?? string.Empty))
                                .Where(label => !string.IsNullOrWhiteSpace(label));
                            var label = string.Join(" · ", labels ?? []);
                            editions.Add(ParkKit.TonalButton(label.Length == 0 ? variant.Title : label,
                                onClick: () => callbacks.OpenWork(variant, false)));
                        }
                        if (detail.Item.WorkCode?.Trim() is { Length: > 0 } code && srcRec is not null)
                        {
                            if (srcRec.Manifest.Capabilities.Search)
                                editions.Add(ParkKit.TonalButton(L.Tr("站内查找版本"),
                                    onClick: () => callbacks.SearchTagInSource?.Invoke(detail.Item.Source, code, null)));
                            editions.Add(ParkKit.TonalButton(L.Tr("跨站查找版本"),
                                onClick: () => hostWindow.SearchAcrossSources(code, srcRec.Manifest.Category)));
                        }
                        if (editions.Count > 0) outer.Children.Add(ParkKit.RowGroupCard(L.Tr("其他版本"), editions));
                    }

                    if (detail.Item.MediaKind == "comic" && detail.EffectiveChapters.Count > 0 &&
                        (detail.Thumbnails.Count > 0 || detail.HasThumbnailPages && detail.ThumbnailTotal != 0))
                    {
                        outer.Children.Add(DetailThumbnails.Create(detail, srcRec?.Manifest, page =>
                            positions.Open(() =>
                            {
                                var target = positions.Target;
                                WorkDestination.OpenConsumptionView(detail, target.ChapterId, target.ChapterTitle, page, 0, hostWindow);
                            }), ReviewSection));
                    }

                    FrameworkElement ContentLink(string address, string label, Button? control = null, TextBlock? feedback = null)
                    {
                        var button = control ?? ParkKit.TonalButton(label);
                        var status = feedback ?? new TextBlock { Visibility = Visibility.Collapsed, TextWrapping = TextWrapping.Wrap };
                        var panel = new StackPanel { Spacing = 4 };
                        panel.Children.Add(button);
                        panel.Children.Add(status);
                        CancellationTokenSource? pending = null;
                        button.Unloaded += (_, _) => pending?.Cancel();
                        button.Click += async (_, _) =>
                        {
                            using var request = new CancellationTokenSource();
                            pending = request;
                            button.IsEnabled = false;
                            status.Visibility = Visibility.Collapsed;
                            try
                            {
                                var target = await AppHost.Instance.Sources.ResolveContentLinkAsync(detail.Item.Source, address, request.Token, ReviewSection);
                                request.Token.ThrowIfCancellationRequested();
                                if (target.Kind == "search") hostWindow.OpenSource(target.Source, link: target.Target, returnView: stageHost);
                                else if (target.Kind == "author-playlist" && control is not null)
                                    hostWindow.NavigatePrimary(() => AuthorPlaylistViews.Author(hostWindow,target.Source,target.Target,label),true,stageHost);
                                else if (target.Kind == "author-playlist") hostWindow.OpenSource(target.Source,link:target.Target,returnView:stageHost);
                                else if (target.Kind == "work")
                                    hostWindow.OpenWork(WorkItem.FromJson(target.Source, new System.Text.Json.Nodes.JsonObject { ["id"] = target.Target, ["title"] = label }), returnView: stageHost);
                                else if (!await Launcher.LaunchUriAsync(new Uri(target.Target))) throw new InvalidOperationException();
                            }
                            catch (OperationCanceledException) when (request.IsCancellationRequested) { }
                            catch (Exception) { status.Text = L.Tr("无法打开原站"); status.Visibility = Visibility.Visible; }
                            finally { pending = null; button.IsEnabled = true; }
                        };
                        return panel;
                    }

                    Task<bool> ReviewSection(SiteVerification page, CancellationToken token) =>
                        SiteReview.ShowAsync(stageHost, hostWindow, page, token);
                    if (detail.HasComments) outer.Children.Add(WorkDetailSection.Create(detail, srcRec?.Manifest, true, callbacks, ReviewSection, (address, label) => ContentLink(address, label), titles));
                    void AddRecommendations(string heading, IReadOnlyList<WorkItem> items)
                    {
                        var works = items.Where(w => !AppHost.Instance.CurrentBlockEngine.IsBlocked(w)).ToList();
                        if (works.Count == 0) return;
                        outer.Children.Add(WorkDetailSection.Heading(heading));
                        outer.Children.Add(WorkDetailSection.Cards(works, srcRec?.Manifest, callbacks, titles));
                    }
                    AddRecommendations(L.Tr("同系列"), detail.Series);
                    foreach (var section in detail.RelatedSections)
                        AddRecommendations(string.IsNullOrWhiteSpace(section.Title) ? L.Tr("相关作品") : section.Title, section.Items);
                    if (detail.HasRelated)
                        outer.Children.Add(WorkDetailSection.Create(detail, srcRec?.Manifest, false, callbacks, ReviewSection, (address, label) => ContentLink(address, label), titles));
                    else AddRecommendations(L.Tr("相关作品"), detail.Related);
                    scroll.Content = outer;
                    stageHost.Children.Add(scroll);
                });
            }
            catch (Exception) when (request.IsCancellationRequested) { }
            catch (Exception error)
            {
                stageHost.DispatcherQueue.TryEnqueue(() =>
                {
                    if (!CanRender()) return;
                    rendered = true;
                    stageHost.Children.Clear();
                    var verify = VerificationView.Action(error, LoadDetailAsync);
                    var retry = verify ?? ParkKit.PrimaryButton(L.Tr("重试"), "\uE72C", () => _ = LoadDetailAsync());
                    var message = verify == null ? L.Tr("加载失败") : L.Tr("站点验证暂未完成");
                    stageHost.Children.Add(ParkKit.EmptyState("\uE783", message, $"{initialWork.Title} · {initialWork.Source}", retry));
                });
            }
            finally { if (pending == request) pending = null; }
        }

        stageHost.Unloaded += (_, _) =>
        {
            generation++;
            pending?.Cancel();
        };
        stageHost.Loaded += (_, _) =>
        {
            if (!rendered) _ = LoadDetailAsync();
        };
        return stageHost;
    }
}
