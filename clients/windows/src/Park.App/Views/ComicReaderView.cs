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
using Windows.Storage.Streams;
using Windows.System;

namespace Park.App.Views;

internal static class ComicReaderView
{
    internal static void Open(MainWindow window, WorkItem work, ChapterInfo chapter, int page,
        IReadOnlyList<ChapterInfo>? directory = null, DownloadTaskItem? downloaded = null, bool replace = false)
    {
        window.NavigatePrimary(() =>
        {
            var local = downloaded ?? AppHost.Instance.Downloads.Snapshot().FirstOrDefault(task =>
                task.Status == DownloadStatus.Completed && task.Work.Source == work.Source &&
                task.Work.Id == work.Id && task.ChapterId == chapter.Id);
            return CreateComicReaderView(work, chapter.Id, chapter.Title, page, window, local, directory);
        }, recordHistory: !replace);
    }

    public static FrameworkElement CreateComicReaderView(
        WorkItem item,
        string chapterId,
        string chapterTitle,
        int initialPage,
        MainWindow hostWindow, DownloadTaskItem? offline=null, IReadOnlyList<ChapterInfo>? directory=null)
    {
        var c = ParkTheme.Current;
        var srcManifest = AppHost.Instance.Sources.GetSource(item.Source)?.Manifest;
        var root = new ReaderSurface
        {
            Background = new SolidColorBrush(Windows.UI.Color.FromArgb(255, 11, 10, 9)),
            IsTabStop = true,
        };

        var canvasHost = new Grid { Background = new SolidColorBrush(Microsoft.UI.Colors.Transparent), IsDoubleTapEnabled = true };
        root.Children.Add(canvasHost);

        var dimLayer = new Border { IsHitTestVisible = false };
        var warmLayer = new Border { IsHitTestVisible = false };
        root.Children.Add(dimLayer);
        root.Children.Add(warmLayer);

        // Floating Acrylic ReaderChrome (never reflows underlying comic image!)
        var pageBadge = new TextBlock
        {
            Text = "…",
            FontFamily = ParkTheme.MonoFont,
            FontSize = 13,
            TextWrapping = TextWrapping.Wrap,
            TextAlignment = TextAlignment.Center,
            VerticalAlignment = VerticalAlignment.Center,
        };

        var prefs = AppSettings.Instance;
        bool UseDualPages() => prefs.ReaderDual switch
        {
            "always" => true,
            "landscape" => root.ActualWidth > root.ActualHeight,
            _ => false,
        };
        var lifetime = new CancellationTokenSource();
        var library = AppHost.Instance.Library;
        ReaderPageMode? workMode = null;
        var effectiveMode = AppSettings.Instance.ReaderMode;
        var verticalMode = effectiveMode == ReaderPageMode.Vertical;
        var modeRevision = 0;
        var modeReady = false;
        ComicStrip? strip = null;
        ScrollViewer? pagedViewport = null;
        Storyboard? pageTransition = null;
        long lastTurn = 0;
        int? recorded = null;
        bool recordedEnd = false;
        bool scrolling = false;
        bool regrouping = false;
        ComicPageView[] spread = [];
        int spreadEnd = -1;
        var pages = new List<ChapterPage>();
        string[]? offlineExtensions = null;
        var widePages = new HashSet<int>();
        bool secondHalf = false;
        var currentIndex = Math.Max(0, initialPage);

        var chromeBar = new Border
        {
            HorizontalAlignment = HorizontalAlignment.Center,
            VerticalAlignment = VerticalAlignment.Bottom,
            Margin = new Thickness(24, 0, 24, 22),
            Padding = new Thickness(18, 10, 18, 10),
            CornerRadius = new CornerRadius(18),
            Background = c.ContainerHigh,
            BorderBrush = c.OutlineVariant,
            BorderThickness = new Thickness(1),
        };

        var chromeStack = new FlowWrapPanel { HorizontalSpacing = 6, VerticalSpacing = 6 };
        root.SizeChanged += (_, args) =>
        {
            bool narrow = args.NewSize.Width < 560;
            chromeBar.Margin = narrow ? new Thickness(8, 0, 8, 14) : new Thickness(24, 0, 24, 22);
            chromeBar.Padding = narrow ? new Thickness(8) : new Thickness(18, 10, 18, 10);
        };
        var prevBtn = ParkKit.TonalButton("←");
        var nextBtn = ParkKit.TonalButton("→");
        var pagePrompt = new Grid { ColumnSpacing = 4 };
        pagePrompt.ColumnDefinitions.Add(new ColumnDefinition());
        pagePrompt.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        var pageArrow = new FontIcon { Glyph = "\uE70D", FontSize = 10 };
        Grid.SetColumn(pageArrow, 1);
        pagePrompt.Children.Add(pageBadge);
        pagePrompt.Children.Add(pageArrow);
        var progressButton = new Button { Content = pagePrompt, IsEnabled = false, Padding = new Thickness(6, 5, 6, 5) };
        var zoom = new ComicZoom();
        var dualBtn = ParkKit.TonalButton(L.Tr("双页并排"), selected: UseDualPages());
        var displayBtn = ParkKit.TonalButton(L.Tr("阅读设置"), "\uE713");
        var fullBtn = ParkKit.TonalButton(L.Tr("全屏"), "\uE740",
            onClick: () => NativeWindowHelper.ToggleFullScreen(hostWindow));
        var labelFullScreen = ReaderSurface.BindFullScreenButton(hostWindow, fullBtn);
        void LabelControls()
        {
            Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(prevBtn, L.Tr("上一页"));
            Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(nextBtn, L.Tr("下一页"));
            labelFullScreen();
        }
        LabelControls();
        root.RefreshLabels = () =>
        {
            LabelControls();
            zoom.RefreshLabels();
            ToolTipService.SetToolTip(progressButton, L.Tr("阅读进度"));
            ParkKit.SetTonalButtonLabel(dualBtn, L.Tr("双页并排"));
            ParkKit.SetTonalButtonLabel(displayBtn, L.Tr("阅读设置"));
        };

        directory ??= ChapterInfo.ReadDirectory(item.RawJson);
        int at = directory?.ToList().FindIndex(ch => ch.Id == chapterId) ?? -1;
        ChapterInfo? previous = at > 0 ? directory![at - 1] : null;
        ChapterInfo? next = at >= 0 && at + 1 < directory!.Count ? directory[at + 1] : null;
        var switchingChapter = false;
        var chapterError = new TextBlock { Visibility = Visibility.Collapsed, TextWrapping = TextWrapping.Wrap };
        async Task OpenChapter(ChapterInfo? target)
        {
            if (target is null || switchingChapter || !root.IsLoaded) return;
            SavePage();
            switchingChapter = true;
            try
            {
                var positions = await library.GetChapterProgressAsync(item.Source, item.Id, lifetime.Token);
                if (!hostWindow.OwnsActivePage(root) || lifetime.IsCancellationRequested) return;
                var saved = positions.GetValueOrDefault(target.Id)?.LastPage ?? 0;
                Open(hostWindow, item, target, saved, directory, replace: true);
            }
            catch (OperationCanceledException) when (lifetime.IsCancellationRequested) { }
            catch (Exception)
            {
                chapterError.Text = L.Tr("加载失败");
                chapterError.Visibility = Visibility.Visible;
            }
            finally { switchingChapter = false; }
        }
        if (previous is not null || next is not null)
        {
            var chapters = new MenuFlyout();
            foreach (var (label, target) in new[] { ("上一章", previous), ("下一章", next) })
            {
                var entry = new MenuFlyoutItem { Text = L.Tr(label), IsEnabled = target is not null };
                entry.Click += async (_, _) => await OpenChapter(target);
                chapters.Items.Add(entry);
            }
            chromeStack.Children.Add(new DropDownButton { Content = L.Tr("章节"), Flyout = chapters });
        }
        ToolTipService.SetToolTip(progressButton, L.Tr("阅读进度"));
        var navigation = new Grid { ColumnSpacing = 6 };
        navigation.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        navigation.ColumnDefinitions.Add(new ColumnDefinition());
        navigation.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        Grid.SetColumn(progressButton, 1);
        Grid.SetColumn(nextBtn, 2);
        navigation.Children.Add(prevBtn);
        navigation.Children.Add(progressButton);
        navigation.Children.Add(nextBtn);
        chromeStack.Children.Add(navigation);
        chromeStack.Children.Add(zoom);
        chromeStack.Children.Add(dualBtn);
        chromeStack.Children.Add(ParkKit.ToolGroup(6, displayBtn, fullBtn));
        chromeBar.Child = new StackPanel { Children = { chromeStack, chapterError } };
        root.Children.Add(chromeBar);

        var counter = new TextBlock { Foreground = new SolidColorBrush(Microsoft.UI.Colors.White) };
        var counterFrame = new Border
        {
            Child = counter, IsHitTestVisible = false, Margin = new Thickness(12),
            HorizontalAlignment = HorizontalAlignment.Right, VerticalAlignment = VerticalAlignment.Bottom,
            Padding = new Thickness(8, 3, 8, 3), CornerRadius = new CornerRadius(8),
            Background = new SolidColorBrush(Windows.UI.Color.FromArgb(185, 0, 0, 0)),
        };
        root.Children.Add(counterFrame);
        var rotation = new ReaderRotation();
        void SyncDisplayRequest()
        {
            if (!rotation.Update(root.IsLoaded && hostWindow.IsActiveWindow, prefs.ReaderOrientation))
            {
                chapterError.Text = L.Tr("当前窗口的方向由系统管理");
                chapterError.Visibility = chromeBar.Visibility = Visibility.Visible;
            }
            if (root.IsLoaded && hostWindow.IsActiveWindow && prefs.KeepScreenOn)
            {
                root.DisplayRequest ??= ReadingDisplayRequest.Acquire(L.Tr("阅读时保持屏幕常亮"));
                return;
            }
            root.DisplayRequest?.Dispose();
            root.DisplayRequest = null;
        }
        void WindowActivity(object sender, WindowActivatedEventArgs args) => SyncDisplayRequest();
        void ApplyAppearance()
        {
            var background = prefs.ReaderBackground switch { "white" => (byte)255, "gray" => (byte)48, _ => (byte)0 };
            root.Background = new SolidColorBrush(Windows.UI.Color.FromArgb(255, background, background, background));
            dimLayer.Background = new SolidColorBrush(Windows.UI.Color.FromArgb((byte)Math.Round(prefs.ReaderDim * 255), 0, 0, 0));
            warmLayer.Background = new SolidColorBrush(Windows.UI.Color.FromArgb((byte)Math.Round(prefs.ReaderWarm * 255), 255, 152, 0));
            counterFrame.Visibility = prefs.ReaderShowPageNumber && chromeBar.Visibility == Visibility.Collapsed
                ? Visibility.Visible : Visibility.Collapsed;
        }
        void ApplyMode()
        {
            var mode = workMode ?? prefs.ReaderMode;
            if (mode == effectiveMode) return;
            effectiveMode = mode;
            secondHalf = false;
            verticalMode = mode == ReaderPageMode.Vertical;
            strip = null;
            RenderCurrentSpread();
        }
        async Task RefreshMode()
        {
            var revision = ++modeRevision;
            var mode = await library.ReadWorkReaderModeAsync(item);
            if (revision != modeRevision) return;
            workMode = mode;
            modeReady = true;
            ApplyMode();
        }
        void WorkModeChanged(string uid)
        {
            if (uid == item.Uid) root.DispatcherQueue.TryEnqueue(async () =>
            {
                try { await RefreshMode(); }
                catch (Exception) { modeReady = false; }
            });
        }
        void DisplaySettingChanged(SettingsDomain domain, string key)
        {
            if (domain == SettingsDomain.Reader && key is "keepScreenOn" or "readerOrientation") root.DispatcherQueue.TryEnqueue(SyncDisplayRequest);
            if (domain == SettingsDomain.Reader && key is "readerDual" or "readerCoverSingle" or "readerSplitWide")
                root.DispatcherQueue.TryEnqueue(() => { secondHalf = false; if (!verticalMode) RenderCurrentSpread(); });
            if (domain == SettingsDomain.Reader && key is "readerGrayscale" or "readerInvert" or "readerGap" or "readerCrop")
                root.DispatcherQueue.TryEnqueue(() =>
                {
                    if (lifetime.IsCancellationRequested) return;
                    if (strip != null) strip.RefreshPages(key == "readerGap");
                    else if (key == "readerGap")
                    {
                        if (pagedViewport?.Content is Grid grid) grid.ColumnSpacing = prefs.ReaderGap;
                    }
                    else
                    {
                        foreach (var page in spread) page.Reload();
                    }
                });
            if (domain == SettingsDomain.Reader && key == "readerMode")
                root.DispatcherQueue.TryEnqueue(ApplyMode);
            if (domain == SettingsDomain.Reader && key is "readerBackground" or "readerDim" or "readerWarm" or "readerShowPageNumber")
                root.DispatcherQueue.TryEnqueue(ApplyAppearance);
        }
        root.Loaded += (_, _) =>
        {
            prefs.Changed += DisplaySettingChanged;
            library.ReaderModeChanged += WorkModeChanged;
            hostWindow.Activated += WindowActivity;
            SyncDisplayRequest();
            ApplyAppearance();
        };
        root.Unloaded += (_, _) =>
        {
            prefs.Changed -= DisplaySettingChanged;
            library.ReaderModeChanged -= WorkModeChanged;
            modeRevision++;
        };
        var displayFlyout = new Flyout();
        displayFlyout.Opening += (_, _) =>
        {
            var fields = new StackPanel { Spacing = 10, MinWidth = 220 };
            var modes = new ComboBox { Header = L.Tr("阅读模式（仅本作）"), IsEnabled = modeReady };
            foreach (var label in new[] { "上下滚动（条漫）", "左右翻页（从左到右）", "左右翻页（日漫，从右到左）" })
                modes.Items.Add(L.Tr(label));
            modes.SelectedIndex = (int)(workMode ?? prefs.ReaderMode);
            var promote = new Button { Content = L.Tr("设为默认"), IsEnabled = workMode.HasValue && workMode != prefs.ReaderMode };
            var follow = new Button { Content = L.Tr("跟随默认"), IsEnabled = workMode.HasValue };
            var feedback = new TextBlock { TextWrapping = TextWrapping.Wrap, Visibility = Visibility.Collapsed };
            var savingMode = false;
            async Task ChangeMode(Func<Task> save)
            {
                if (savingMode) return;
                savingMode = true;
                modes.IsHitTestVisible = promote.IsHitTestVisible = follow.IsHitTestVisible = false;
                try
                {
                    await save();
                    displayFlyout.Hide();
                }
                catch (Exception)
                {
                    feedback.Text = L.Tr("保存失败，请重试");
                    feedback.Visibility = Visibility.Visible;
                    modes.SelectedIndex = (int)(workMode ?? prefs.ReaderMode);
                    promote.IsEnabled = workMode.HasValue && workMode != prefs.ReaderMode;
                    follow.IsEnabled = workMode.HasValue;
                }
                finally
                {
                    modes.IsHitTestVisible = promote.IsHitTestVisible = follow.IsHitTestVisible = true;
                    savingMode = false;
                }
            }
            Task SaveMode(ReaderPageMode? selected) => ChangeMode(async () =>
            {
                await library.SetWorkReaderModeAsync(item, selected);
                await RefreshMode();
            });
            modes.SelectionChanged += async (_, _) =>
            {
                if (modes.SelectedIndex >= 0) await SaveMode((ReaderPageMode)modes.SelectedIndex);
            };
            promote.Click += async (_, _) =>
            {
                if (workMode is not { } mode) return;
                await ChangeMode(async () =>
                {
                    prefs.ReaderMode = mode;
                    await prefs.FlushAsync();
                });
            };
            follow.Click += async (_, _) => await SaveMode(null);
            fields.Children.Add(modes);
            fields.Children.Add(promote);
            fields.Children.Add(follow);
            fields.Children.Add(feedback);
            AddComicPreferences(fields, verticalMode, displayFlyout.Hide);
            displayFlyout.Content = new ScrollViewer { Content = fields, VerticalScrollBarVisibility = ScrollBarVisibility.Auto, MaxHeight = Math.Max(180, root.ActualHeight - 100) };
        };
        displayBtn.Flyout = displayFlyout;

        root.Unloaded+=(_,_)=>{
            SavePage();
            lifetime.Cancel();
            hostWindow.Activated -= WindowActivity;
            rotation.Release();
            root.DisplayRequest?.Dispose();
            root.DisplayRequest = null;
        };
        async Task<ImageSource> DecodePageAsync(ChapterPage page, CancellationToken token)
        {
            bool? rightHalf = !verticalMode && !UseDualPages() && prefs.ReaderSplitWide
                ? (effectiveMode == ReaderPageMode.RightToLeft) != secondHalf : null;
            using var stream = await OpenPageStreamAsync(page, token);
            return await ComicPageColors.DecodeAsync(stream, prefs.ReaderGrayscale, prefs.ReaderInvert, prefs.ReaderCrop,
                token, rightHalf, wide =>
                {
                    if (token.IsCancellationRequested) return;
                    var changed = wide ? widePages.Add(page.Index) : widePages.Remove(page.Index);
                    if (!changed || verticalMode || !UseDualPages() || regrouping) return;
                    regrouping = true;
                    root.DispatcherQueue.TryEnqueue(() =>
                    {
                        regrouping = false;
                        if (!lifetime.IsCancellationRequested && !verticalMode && UseDualPages()) RenderCurrentSpread();
                    });
                });
        }

        async Task<IRandomAccessStream> OpenPageStreamAsync(ChapterPage page, CancellationToken ct)
        {
            if (offline is not null)
            {
                var path = Park.Engine.Images.DownloadImage.PagePath(offline.DirectoryPath, page.Index,
                    offlineExtensions?[page.Index] ?? ".img");
                return await Task.Run(() =>
                {
                    if (File.GetAttributes(path).HasFlag(FileAttributes.ReparsePoint)) throw new IOException();
                    return File.OpenRead(path).AsRandomAccessStream();
                }, ct);
            }
            var bytes = await AppHost.Instance.Images.FetchComicPageAsync(srcManifest, page, ct,
                (retry, token) => AppHost.Instance.Sources.ResolveComicPageAsync(item.Source, item.Id, chapterId, page, retry, token,
                    (verification, ct) => SiteReview.ShowAsync(root, hostWindow, verification, ct)));
            return new MemoryStream(bytes, writable: false).AsRandomAccessStream();
        }

        MenuFlyout PageMenu(ChapterPage page) => ComicPageMenu.Create(page, pages, root, hostWindow,
            p => OpenPageStreamAsync(p, lifetime.Token), lifetime.Token, message =>
        {
            chapterError.Text = message;
            chapterError.Visibility = chromeBar.Visibility = Visibility.Visible;
            ApplyAppearance();
        });

        ComicPageView PageView(ChapterPage page) => new(
            ct => DecodePageAsync(page, ct), OnPageReady, lifetime.Token, offline is not null)
        {
            ContextFlyout = PageMenu(page)
        };

        void OnPageReady()
        {
            if (!scrolling && !regrouping) SavePage();
        }

        bool Finished()
        {
            // 续读锚点仍是原页。只在当前画面加载成功后确认章节末尾。
            if (verticalMode)
                return currentIndex == pages.Count - 1 && strip?.IsReady(currentIndex) == true;
            if (regrouping || spreadEnd != pages.Count - 1 || !spread.All(view => view.Ready)) return false;
            return UseDualPages() || !prefs.ReaderSplitWide || !widePages.Contains(pages[currentIndex].Index) || secondHalf;
        }

        void SavePage()
        {
            if (lifetime.IsCancellationRequested || pages.Count == 0 || prefs.Incognito) return;
            var completed = Finished();
            if (recorded == currentIndex && (!completed || recordedEnd)) return;
            recorded = currentIndex;
            recordedEnd |= completed;
            Park.Core.Lifecycle.PendingDisposals.Instance.Add(library.RecordReadingProgressAsync(
                item, chapterId, chapterTitle, currentIndex, pages.Count, completed));
        }

        void UpdatePage(int index, bool isIntermediate = false)
        {
            if (lifetime.IsCancellationRequested) return;
            scrolling = isIntermediate;
            if (isIntermediate && index == currentIndex) return;
            currentIndex = Math.Clamp(index, 0, pages.Count - 1);
            counter.Text = pageBadge.Text = $"{currentIndex+1} / {pages.Count}";
            Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(progressButton, $"{L.Tr("阅读进度")} {pageBadge.Text}");
            if (!isIntermediate) SavePage();
        }
        int Stride(int index) => ComicSpreads.Width(index, pages.Count, prefs.ReaderCoverSingle,
            n => widePages.Contains(pages[n].Index));
        int SpreadStart(int index) => UseDualPages() ? ComicSpreads.Start(index, Stride) : index;
        void RenderCurrentSpread(bool animate = false)
        {
            if (lifetime.IsCancellationRequested) return;
            dualBtn.IsEnabled = !verticalMode;
            ParkKit.SetTonalButtonSelection(dualBtn, !verticalMode && UseDualPages());
            if (pages.Count == 0) return;
            spread = [];
            spreadEnd = -1;
            UpdatePage(currentIndex);
            if(verticalMode)
            {
                pagedViewport = null;
                if(strip==null){
                    strip = new ComicStrip(pages, currentIndex, PageView, UpdatePage, zoom);
                    if (next is not null) strip.Footer = ParkKit.TonalButton(L.Tr("下一章"), onClick: async () => await OpenChapter(next));
                    canvasHost.Children.Clear();
                    canvasHost.Children.Add(strip);
                } else strip.MoveTo(currentIndex);
                return;
            }
            var start = SpreadStart(currentIndex);
            var dualMode = UseDualPages();
            var single = !dualMode || Stride(start) == 1;
            Grid pageContent;
            if (single)
            {
                var view = PageView(pages[start]);
                spread = [view];
                spreadEnd = start;
                pageContent = view;
            }
            else
            {
                var spreadGrid = new Grid { ColumnSpacing = prefs.ReaderGap, HorizontalAlignment = HorizontalAlignment.Center };
                spreadGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                spreadGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });

                var rtl = effectiveMode == ReaderPageMode.RightToLeft;
                var leftPage = rtl ? pages[start + 1] : pages[start];
                var rightPage = rtl ? pages[start] : pages[start + 1];

                var leftImg = PageView(leftPage);
                var rightImg = PageView(rightPage);
                spread = [leftImg, rightImg];
                spreadEnd = start + 1;
                Grid.SetColumn(leftImg, 0);
                Grid.SetColumn(rightImg, 1);
                spreadGrid.Children.Add(leftImg);
                spreadGrid.Children.Add(rightImg);
                pageContent = spreadGrid;
            }
            // Keep the zoom/scroll presenter mounted across page turns.
            if (pagedViewport is null)
            {
                pagedViewport = new ScrollViewer { VerticalScrollMode = ScrollMode.Auto,
                    VerticalScrollBarVisibility = ScrollBarVisibility.Auto };
                pagedViewport.SizeChanged += (sender, size) =>
                {
                    if (sender is not ScrollViewer { Content: Grid content }) return;
                    content.Width = size.NewSize.Width;
                    content.Height = size.NewSize.Height;
                };
                canvasHost.Children.Clear();
                canvasHost.Children.Add(pagedViewport);
            }
            else
            {
                pageContent.Width = pagedViewport.ActualWidth;
                pageContent.Height = pagedViewport.ActualHeight;
                if (pagedViewport.ZoomFactor > 1)
                    pagedViewport.ChangeView(pagedViewport.ScrollableWidth / 2, 0, null, true);
            }
            pageTransition?.Stop();
            pageTransition = null;
            pagedViewport.Content = pageContent;
            zoom.Attach(pagedViewport);
            var now = Environment.TickCount64;
            var rapidTurn = now - lastTurn < 170;
            lastTurn = now;
            if (animate && !rapidTurn && prefs.ReaderAnimate && new Windows.UI.ViewManagement.UISettings().AnimationsEnabled)
            {
                var fade = new DoubleAnimation { From = 0.65, To = 1, Duration = TimeSpan.FromMilliseconds(110) };
                Storyboard.SetTarget(fade, pageContent);
                Storyboard.SetTargetProperty(fade, "Opacity");
                pageTransition = new Storyboard();
                pageTransition.Children.Add(fade);
                pageTransition.Begin();
            }
        }

        var progressFlyout = new Flyout();
        progressFlyout.Opening += (_, _) =>
        {
            if (pages.Count == 0) return;
            var panel = new StackPanel { Spacing = 8, Width = Math.Clamp(root.ActualWidth - 80, 160, 420) };
            var slider = new SeekSlider
            {
                Minimum = 1, Maximum = pages.Count, StepFrequency = 1, SmallChange = 1, LargeChange = 1,
                Value = currentIndex + 1, HorizontalAlignment = HorizontalAlignment.Stretch,
            };
            Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(slider, L.Tr("阅读进度"));
            var number = new NumberBox
            {
                Header = L.Tr("页码"), Minimum = 1, Maximum = pages.Count, SmallChange = 1,
                Value = currentIndex + 1, SpinButtonPlacementMode = NumberBoxSpinButtonPlacementMode.Inline,
            };
            bool updating = false;
            void Navigate(double value)
            {
                if (updating || pages.Count == 0) return;
                var index = double.IsFinite(value) ? Math.Clamp((int)Math.Round(value) - 1, 0, pages.Count - 1) : currentIndex;
                updating = true;
                try
                {
                    number.Value = index + 1;
                    slider.Sync(index + 1, pages.Count);
                }
                finally { updating = false; }
                if (index == currentIndex) return;
                secondHalf = false;
                currentIndex = index;
                RenderCurrentSpread();
            }
            number.ValueChanged += (_, change) => Navigate(change.NewValue);
            slider.Commit = Navigate;
            slider.ValueChanged += (_, change) =>
            {
                if (!slider.Previewing) return;
                updating = true;
                try { number.Value = Math.Round(change.NewValue); }
                finally { updating = false; }
            };
            slider.PreviewCanceled = () => Navigate(currentIndex + 1);
            panel.Children.Add(number);
            panel.Children.Add(slider);
            progressFlyout.Content = panel;
        };
        progressButton.Flyout = progressFlyout;

        void StepPages(int delta)
        {
            if (pages.Count == 0) return;
            if (!verticalMode && !UseDualPages() && prefs.ReaderSplitWide && widePages.Contains(pages[currentIndex].Index) &&
                secondHalf == (delta < 0))
            {
                secondHalf = !secondHalf;
                RenderCurrentSpread(animate: true);
                return;
            }
            int target = currentIndex + delta;
            if (!verticalMode && UseDualPages())
            {
                int start = SpreadStart(currentIndex);
                int stride = Stride(start);
                target = delta > 0 ? start + stride : start == 0 ? -1 : SpreadStart(start - 1);
            }
            if (target >= pages.Count) { _ = OpenChapter(next); return; }
            if (target < 0) { _ = OpenChapter(previous); return; }
            secondHalf = delta < 0;
            currentIndex = target;
            RenderCurrentSpread(animate: true);
        }

        prevBtn.Click += (_, _) => StepPages(-1);
        nextBtn.Click += (_, _) => StepPages(1);
        dualBtn.Click += (_, _) => prefs.ReaderDual = UseDualPages() ? "off" : "always";
        root.SizeChanged += (_, e) =>
        {
            if (verticalMode || prefs.ReaderDual != "landscape") return;
            if ((e.PreviousSize.Width > e.PreviousSize.Height) != (e.NewSize.Width > e.NewSize.Height))
                RenderCurrentSpread();
        };

        root.PreviewKeyDown += (_, e) =>
        {
            if (!ReaderSurface.AcceptsShortcut(hostWindow, e, allowShiftSpace: true)) return;
            if (e.Key is VirtualKey.PageDown or VirtualKey.PageUp)
            {
                var direction = e.Key == VirtualKey.PageDown ? 1 : -1;
                if (verticalMode) strip?.ScrollViewport(direction);
                else StepPages(direction);
            }
            else if (e.Key is VirtualKey.Left or VirtualKey.Right or VirtualKey.A or VirtualKey.D)
            {
                var right = e.Key is VirtualKey.Right or VirtualKey.D;
                var rtl = effectiveMode == ReaderPageMode.RightToLeft;
                StepPages(right == rtl ? -1 : 1);
            }
            else if (e.Key == VirtualKey.Space)
            {
                var reverse = Microsoft.UI.Input.InputKeyboardSource.GetKeyStateForCurrentThread(VirtualKey.Shift)
                    .HasFlag(Windows.UI.Core.CoreVirtualKeyStates.Down);
                if (verticalMode) strip?.ScrollViewport(reverse ? -1 : 1);
                else StepPages(reverse ? -1 : 1);
            }
            else if (!ReaderSurface.HandleFullScreen(hostWindow, e.Key, e.KeyStatus.WasKeyDown)) return;
            e.Handled = true;
        };

        var singleTap = root.DispatcherQueue.CreateTimer();
        singleTap.IsRepeating = false;
        singleTap.Interval = TimeSpan.FromMilliseconds(NativeWindowHelper.GetDoubleClickTime());
        Windows.Foundation.Point tapPoint = default;
        void HandleTap()
        {
            if (!root.IsLoaded) return;
            int delta = 0;
            if (chromeBar.Visibility == Visibility.Collapsed && prefs.TapToPage && canvasHost.ActualWidth > 0 && canvasHost.ActualHeight > 0)
                delta = ReaderTapDelta(tapPoint.X / canvasHost.ActualWidth, tapPoint.Y / canvasHost.ActualHeight,
                    prefs.ReaderTapLayout, verticalMode, (effectiveMode == ReaderPageMode.RightToLeft) != prefs.ReaderTapInvertH, prefs.ReaderTapInvertV);
            if (delta == 0)
            {
                chromeBar.Visibility = chromeBar.Visibility == Visibility.Visible ? Visibility.Collapsed : Visibility.Visible;
                ApplyAppearance();
            }
            else StepPages(delta);
        }
        singleTap.Tick += (_, _) => HandleTap();
        root.Unloaded += (_, _) => singleTap.Stop();
        bool IsCanvasGesture(object source)
        {
            for (var element = source as DependencyObject; element != null && element != canvasHost; element = VisualTreeHelper.GetParent(element))
                if (element is Microsoft.UI.Xaml.Controls.Primitives.ButtonBase or Microsoft.UI.Xaml.Controls.Primitives.ScrollBar) return false;
            return true;
        }
        int wheelDelta = 0;
        canvasHost.PointerWheelChanged += zoom.OnWheel;
        canvasHost.AddHandler(UIElement.PointerWheelChangedEvent, new PointerEventHandler((_, e) =>
        {
            var wheel = e.GetCurrentPoint(canvasHost).Properties;
            if (pagedViewport is null || pagedViewport.ZoomFactor > 1.01f ||
                e.KeyModifiers != VirtualKeyModifiers.None || wheel.IsHorizontalMouseWheel ||
                !IsCanvasGesture(e.OriginalSource))
            {
                wheelDelta = 0;
                return;
            }
            e.Handled = true;
            singleTap.Stop();
            if (Math.Sign(wheelDelta) != Math.Sign(wheel.MouseWheelDelta)) wheelDelta = 0;
            wheelDelta += wheel.MouseWheelDelta;
            if (Math.Abs(wheelDelta) < 120) return;
            var direction = -Math.Sign(wheelDelta);
            wheelDelta %= 120;
            StepPages(direction);
        }), true);
        canvasHost.AddHandler(UIElement.TappedEvent, new TappedEventHandler((_, e) =>
        {
            if (!IsCanvasGesture(e.OriginalSource)) return;
            tapPoint = e.GetPosition(canvasHost);
            if (pagedViewport is null) HandleTap();
            else { singleTap.Stop(); singleTap.Start(); }
            e.Handled = true;
        }), true);
        canvasHost.AddHandler(UIElement.DoubleTappedEvent, new DoubleTappedEventHandler((_, e) =>
        {
            if (pagedViewport is not { } viewport || !IsCanvasGesture(e.OriginalSource)) return;
            singleTap.Stop();
            zoom.SetZoom(viewport.ZoomFactor > 1.01f ? 1f : 2f, e.GetPosition(viewport));
            e.Handled = true;
        }), true);

        var chapterLoading = ParkKit.PageLoading();
        canvasHost.Children.Add(chapterLoading);
        _ = LoadComicAsync(null);
        Task LoadComicAsync(SiteVerification? resume) => Task.Run(async () =>
        {
            try
            {
                var initialMode = await library.ReadWorkReaderModeAsync(item, lifetime.Token);
                IReadOnlyList<ChapterPage> loaded;
                if(offline!=null)
                {
                    var manifest=Path.Combine(offline.DirectoryPath,"pages.json");
                    if(File.GetAttributes(manifest).HasFlag(FileAttributes.ReparsePoint))throw new IOException();
                    using var pagesFile=File.OpenRead(manifest);
                    using var doc=await System.Text.Json.JsonDocument.ParseAsync(pagesFile,cancellationToken:lifetime.Token);
                    var count=doc.RootElement.GetProperty("count").GetInt32();
                    if(!doc.RootElement.GetProperty("completed").GetBoolean() || count<=0 || count>100000)throw new InvalidDataException();
                    if (doc.RootElement.TryGetProperty("extensions", out var extensions))
                    {
                        if (extensions.GetArrayLength() != count) throw new InvalidDataException();
                        offlineExtensions = extensions.EnumerateArray()
                            .Select(x => x.GetString() ?? throw new InvalidDataException()).ToArray();
                    }
                    loaded=Enumerable.Range(0,count).Select(i=>new ChapterPage(i,null,null,null,[],null,null,null)).ToList();
                }
                else loaded=await AppHost.Instance.Sources.FetchChapterPagesAsync(item.Source, item.Id, chapterId, lifetime.Token,
                    resume, manualVerification: true);
                root.DispatcherQueue.TryEnqueue(() =>
                {
                    if(lifetime.IsCancellationRequested)return;
                    if (!modeReady) workMode = initialMode;
                    modeReady = true;
                    effectiveMode = workMode ?? prefs.ReaderMode;
                    verticalMode = effectiveMode == ReaderPageMode.Vertical;
                    pages.AddRange(loaded);
                    progressButton.IsEnabled = pages.Count > 1;
                    RenderCurrentSpread();
                    root.Focus(FocusState.Programmatic);
                });
            }
            catch (Exception error)
            {
                root.DispatcherQueue.TryEnqueue(() =>
                {
                    if (lifetime.IsCancellationRequested) return;
                    canvasHost.Children.Remove(chapterLoading);
                    var failure = new StackPanel
                    {
                        Spacing = 8, VerticalAlignment = VerticalAlignment.Center, MaxWidth = 480,
                        Padding = new Thickness(16), CornerRadius = new CornerRadius(12),
                        Background = c.Surface,
                    };
                    failure.Children.Add(ParkKit.EmptyState("\uE783", L.Tr(offline == null ? "加载失败" : "离线文件不可用，请检查存储位置后重试"), item.Title));
                    Task RetryChapter(SiteVerification? verified)
                    {
                        if (lifetime.IsCancellationRequested || hostWindow.IsGated) return Task.CompletedTask;
                        canvasHost.Children.Remove(failure);
                        canvasHost.Children.Add(chapterLoading);
                        return LoadComicAsync(verified);
                    }
                    var action = VerificationView.Action(error, RetryChapter)
                        ?? ParkKit.PrimaryButton(L.Tr("重试"), "\uE72C", () => _ = RetryChapter(null));
                    action.HorizontalAlignment = HorizontalAlignment.Center;
                    failure.Children.Add(action);
                    canvasHost.Children.Add(failure);
                });
            }
        });

        return root;
    }

    private static int ReaderTapDelta(double x, double y, int layout, bool vertical, bool mirrorX, bool mirrorY)
    {
        if (mirrorX) x = 1 - x;
        if (mirrorY) y = 1 - y;
        if (layout == 0) layout = vertical ? 2 : 1;
        const double third = 1.0 / 3;
        bool middleX = x >= third && x <= 2 * third;
        bool middleY = y >= third && y <= 2 * third;
        return layout switch
        {
            1 => middleX ? 0 : x < third ? -1 : 1,
            2 when middleX && middleY => 0,
            2 => y < third || (x < third && y <= 2 * third) ? -1 : 1,
            3 => y < third ? 0 : x < third ? -1 : 1,
            4 => !middleX ? 1 : y > 2 * third ? -1 : 0,
            _ => 0,
        };
    }

    internal static void AddComicPreferences(StackPanel fields, bool verticalMode, Action close)
    {
        var prefs = AppSettings.Instance;
        if (!verticalMode)
        {
            var policies = new[] { "off", "landscape", "always" };
            var spreads = new ComboBox { Header = L.Tr("双页显示") };
            foreach (var label in new[] { "关", "横屏时", "总是" }) spreads.Items.Add(L.Tr(label));
            spreads.SelectedIndex = Array.IndexOf(policies, prefs.ReaderDual);
            var cover = new CheckBox { Content = L.Tr("首页单独显示"), IsChecked = prefs.ReaderCoverSingle, IsEnabled = prefs.ReaderDual != "off" };
            spreads.SelectionChanged += (_, _) =>
            {
                if (spreads.SelectedIndex < 0) return;
                prefs.ReaderDual = policies[spreads.SelectedIndex];
                cover.IsEnabled = prefs.ReaderDual != "off";
            };
            cover.Click += (_, _) => prefs.ReaderCoverSingle = cover.IsChecked == true;
            fields.Children.Add(spreads);
            fields.Children.Add(cover);
        }
        var background = new ComboBox { Header = L.Tr("背景颜色") };
        foreach (var label in new[] { "黑", "灰", "白" }) background.Items.Add(L.Tr(label));
        background.SelectedIndex = prefs.ReaderBackground switch { "gray" => 1, "white" => 2, _ => 0 };
        background.SelectionChanged += (_, _) => prefs.ReaderBackground = background.SelectedIndex switch { 1 => "gray", 2 => "white", _ => "black" };
        fields.Children.Add(background);
        void AddSlider(string label, double value, double maximum, Action<double> save, double step = 0.05)
        {
            var slider = new Slider { Header = L.Tr(label), Minimum = 0, Maximum = maximum, StepFrequency = step, Value = value };
            slider.ValueChanged += (_, e) => save(e.NewValue);
            fields.Children.Add(slider);
        }
        CheckBox AddToggle(string label, bool initial, Action<bool> save)
        {
            var toggle = new CheckBox { Content = L.Tr(label), IsChecked = initial };
            toggle.Click += (_, _) => save(toggle.IsChecked == true);
            fields.Children.Add(toggle);
            return toggle;
        }
        AddToggle("翻页动画", prefs.ReaderAnimate, value => prefs.ReaderAnimate = value);
        AddToggle("阅读时保持屏幕常亮", prefs.KeepScreenOn, value => prefs.KeepScreenOn = value);
        if (ReaderRotation.Available)
        {
            var orientation = new ComboBox { Header = L.Tr("屏幕方向"), HorizontalAlignment = HorizontalAlignment.Stretch };
            foreach (var label in new[] { "跟随系统", "竖屏", "横屏" }) orientation.Items.Add(L.Tr(label));
            orientation.SelectedIndex = prefs.ReaderOrientation switch { "portrait" => 1, "landscape" => 2, _ => 0 };
            orientation.SelectionChanged += (_, _) => prefs.ReaderOrientation = orientation.SelectedIndex switch
                { 1 => "portrait", 2 => "landscape", _ => "auto" };
            fields.Children.Add(orientation);
        }
        AddSlider("页间距", prefs.ReaderGap, 32, value => prefs.ReaderGap = value, 1);
        AddToggle("裁剪白边", prefs.ReaderCrop, value => prefs.ReaderCrop = value);
        AddToggle("拆分宽页", prefs.ReaderSplitWide, value => prefs.ReaderSplitWide = value);
        var tap = AddToggle("点击翻页", prefs.TapToPage, value => prefs.TapToPage = value);
        var zones = new ComboBox { Header = L.Tr("点击区域"), IsEnabled = prefs.TapToPage };
        foreach (var label in new[] { "自动（随阅读模式）", "左右分区", "L 形", "Kindle 式", "边缘", "已关闭" })
            zones.Items.Add(L.Tr(label));
        zones.SelectedIndex = prefs.ReaderTapLayout;
        zones.SelectionChanged += (_, _) => { if (zones.SelectedIndex >= 0) prefs.ReaderTapLayout = zones.SelectedIndex; };
        fields.Children.Add(zones);
        var invertH = AddToggle("左右反转点击区域", prefs.ReaderTapInvertH, value => prefs.ReaderTapInvertH = value);
        var invertV = AddToggle("上下反转点击区域", prefs.ReaderTapInvertV, value => prefs.ReaderTapInvertV = value);
        invertH.IsEnabled = invertV.IsEnabled = prefs.TapToPage;
        tap.Click += (_, _) => zones.IsEnabled = invertH.IsEnabled = invertV.IsEnabled = prefs.TapToPage;
        AddSlider("调暗", prefs.ReaderDim, 0.75, value => prefs.ReaderDim = value);
        AddSlider("护眼（暖色）", prefs.ReaderWarm, 0.6, value => prefs.ReaderWarm = value);
        var numbers = new CheckBox { Content = L.Tr("显示页码"), IsChecked = prefs.ReaderShowPageNumber };
        numbers.Click += (_, _) => prefs.ReaderShowPageNumber = numbers.IsChecked == true;
        fields.Children.Add(numbers);
        var grayscale = new CheckBox { Content = L.Tr("灰度"), IsChecked = prefs.ReaderGrayscale };
        grayscale.Click += (_, _) => prefs.ReaderGrayscale = grayscale.IsChecked == true;
        fields.Children.Add(grayscale);
        var invert = new CheckBox { Content = L.Tr("反色"), IsChecked = prefs.ReaderInvert };
        invert.Click += (_, _) => prefs.ReaderInvert = invert.IsChecked == true;
        fields.Children.Add(invert);
        var reset = new Button { Content = L.Tr("重置滤镜") };
        reset.Click += (_, _) =>
        {
            prefs.ReaderDim = prefs.ReaderWarm = 0;
            prefs.ReaderGrayscale = prefs.ReaderInvert = false;
            close();
        };
        fields.Children.Add(reset);
    }
}
