using Microsoft.UI.Text;
using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Park.App.Controls;
using Park.App.Interop;
using Park.App.Services;
using Park.App.Shell;
using Park.App.Theme;
using Park.Core;
using Park.Core.Configuration;
using Park.Core.Diagnostics;
using Park.Core.Localization;
using Park.Core.Models;
using Park.Engine.Sources;
using Park.Engine.Network;
using Park.Library;
using Windows.ApplicationModel.DataTransfer;
using Windows.Storage.Pickers;
using Windows.System;
using WinRT.Interop;

namespace Park.App.Views;

public static partial class LibraryAndSettingsViews
{
    public static FrameworkElement CreateDownloadsView(MainWindow hostWindow, WorkNavigationCallbacks callbacks)
    {
        var c = ParkTheme.Current;
        var stack = new StackPanel { Spacing = 10, Padding = new Thickness(24, 14, 24, 10) };

        var headerRow = new Grid();
        headerRow.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        headerRow.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        headerRow.Children.Add(ParkKit.SerifHeader(L.Tr("下载"), 26));

        var folder = new MenuFlyoutItem { Text = L.Tr("打开下载文件夹"), Icon = new SymbolIcon(Symbol.Folder) };
        folder.Click += (_, _) =>
        {
            Directory.CreateDirectory(AppSettings.Instance.DownloadDirectory);
            _ = Launcher.LaunchFolderPathAsync(AppSettings.Instance.DownloadDirectory);
        };
        stack.Children.Add(headerRow);

        var manager = AppHost.Instance.Downloads;
        var selected = new HashSet<string>(StringComparer.Ordinal);
        var tools = new FlowWrapPanel { HorizontalSpacing = 8, VerticalSpacing = 8 };
        var mediaFilter = new ComboBox { Header = L.Tr("媒体类型") };
        mediaFilter.Items.Add(new ComboBoxItem { Content = L.Tr("全部") });
        foreach (var (kind, label) in new[] { ("comic", "漫画"), ("video", "视频"), ("voice", "音声"), ("novel", "小说"),
                     ("tavern", "酒馆"), ("game", "游戏"), ("article", "吃瓜"), ("mixed", "混合"), ("unknown", "未知") })
            mediaFilter.Items.Add(new ComboBoxItem { Content = L.Tr(label), Tag = kind });
        mediaFilter.SelectedItem = mediaFilter.Items.OfType<ComboBoxItem>().First(item => Equals(item.Tag, hostWindow.DownloadMediaFilter));
        tools.Children.Add(mediaFilter);
        var statusFilter = new ComboBox { Header = L.Tr("下载状态") };
        statusFilter.Items.Add(new ComboBoxItem { Content = L.Tr("全部") });
        foreach (var state in Enum.GetValues<DownloadStatus>())
            statusFilter.Items.Add(new ComboBoxItem { Content = StateLabel(state), Tag = state });
        statusFilter.SelectedItem = statusFilter.Items.OfType<ComboBoxItem>().First(item => Equals(item.Tag, hostWindow.DownloadFilter));
        tools.Children.Add(statusFilter);
        var removeSelected = ParkKit.TonalButton(L.Tr("删除下载"));
        removeSelected.IsEnabled = false;
        stack.Children.Add(tools);
        var queueControls = new FlowWrapPanel { HorizontalSpacing = 8, VerticalSpacing = 8 };
        var feedback = new TextBlock { TextWrapping = TextWrapping.Wrap, Visibility = Visibility.Collapsed };
        feedback.RegisterPropertyChangedCallback(TextBlock.TextProperty, (_, _) =>
            feedback.Visibility = string.IsNullOrEmpty(feedback.Text) ? Visibility.Collapsed : Visibility.Visible);
        var transfer = ParkKit.TonalButton(L.Tr("更多"), "\uE712");
        Grid.SetColumn(transfer, 1);
        headerRow.Children.Add(transfer);
        var transferMenu = new MenuFlyout();
        foreach (var (label, resume, all) in new[] {
            ("暂停", false, false), ("继续", true, false), ("全部暂停", false, true), ("全部继续", true, true)
        })
        {
            List<DownloadTaskItem> Targets() => manager.Snapshot().Where(task =>
                (all || selected.Contains(task.Uid)) && (resume
                    ? task.Status is DownloadStatus.Paused or DownloadStatus.Failed
                    : task.Status is DownloadStatus.Queued or DownloadStatus.Running)).ToList();
            var item = new MenuFlyoutItem { Text = L.Tr(label) };
            IEnumerable<WorkItem> OtherTargets() => manager.StoredMovies.Where(m=>all && m.Next!=null && (resume
                ? m.Status is DownloadStatus.Failed or DownloadStatus.Paused
                : m.Status is DownloadStatus.Running or DownloadStatus.Queued)).Select(m=>m.Work);
            transferMenu.Opening += (_, _) => item.Visibility = Targets().Count > 0 || OtherTargets().Any() ? Visibility.Visible : Visibility.Collapsed;
            item.Click += async (_, _) =>
            {
                foreach (var task in Targets())
                {
                    if (resume) manager.ResumeTask(task.Uid);
                    else manager.Pause(task.Uid);
                }
                foreach(var work in OtherTargets().ToArray()){
                    try{await manager.SetNativeQueuedAsync(work,resume);}
                    catch{feedback.Text=L.Tr("操作失败，请重试");}
                }
            };
            transferMenu.Items.Add(item);
        }
        transfer.Flyout = transferMenu;
        transferMenu.Items.Add(folder);
        var settings = AppSettings.Instance;
        var limits = new MenuFlyoutSubItem { Text = L.Tr("下载并发设置") };
        foreach (var (label, read, save) in DownloadLimits(settings))
        {
            var group = new MenuFlyoutSubItem { Text = L.Tr(label) };
            foreach (var value in Enumerable.Range(1, 8))
            {
                var option = new RadioMenuFlyoutItem { Text = value.ToString(), GroupName = label };
                transferMenu.Opening += (_, _) => option.IsChecked = read() == value;
                option.Click += (_, _) => save(value);
                group.Items.Add(option);
            }
            limits.Items.Add(group);
        }
        transferMenu.Items.Add(new MenuFlyoutSeparator());
        transferMenu.Items.Add(limits);
        queueControls.Children.Add(removeSelected);
        var export = ComicExportControls.Shelf(manager, hostWindow);
        queueControls.Children.Add(export);
        queueControls.Children.Add(RecordingShelf.Entry(hostWindow));
        queueControls.Children.Add(FolderShelf.Entry(hostWindow));
        stack.Children.Add(queueControls);
        stack.Children.Add(feedback);
        var importComic = new MenuFlyoutItem { Text = L.Tr("导入本地漫画") };
        transferMenu.Items.Add(importComic);
        var importButton = ParkKit.PrimaryButton(L.Tr("导入本地漫画"), "\uE710");
        importButton.Click += async (_, _) => await ImportAsync();
        var emptyDownloads = ParkKit.EmptyState("\uE896", L.Tr("没有下载任务"), action: importButton);
        var resetFilters = ParkKit.TonalButton(L.Tr("清除筛选"), onClick: () =>
        {
            mediaFilter.SelectedIndex = 0;
            statusFilter.SelectedIndex = 0;
        });
        var filteredDownloads = ParkKit.EmptyState("\uE896", L.Tr("没有结果"), action: resetFilters);
        importComic.Click += async (_, _) => await ImportAsync();
        async Task ImportAsync()
        {
            if (!importComic.IsEnabled) return;
            importButton.IsEnabled = importComic.IsEnabled = false;
            try
            {
                var picker = new FileOpenPicker();
                InitializeWithWindow.Initialize(picker, NativeWindowHelper.GetHwnd(hostWindow));
                picker.FileTypeFilter.Add(".cbz");
                picker.FileTypeFilter.Add(".zip");
                var file = await picker.PickSingleFileAsync();
                if (file is null) return;
                await manager.ImportComicAsync(file.Path, L.Tr("全本"));
                feedback.Text = L.Tr("已导入");
            }
            catch { feedback.Text = L.Tr("导入失败，请检查文件格式"); }
            finally { importButton.IsEnabled = importComic.IsEnabled = true; }
        }
        var listHost = new StackPanel { Spacing = 12 };
        stack.Children.Add(listHost);
        var games = new GameDownloadRows(hostWindow);
        stack.Children.Add(games);
        FrameworkElement? empty = null;
        games.VisibilityChanged += () =>
        {
            if (empty is null) return;
            empty.Visibility = games.HasRows ? Visibility.Collapsed : Visibility.Visible;
            if (empty == emptyDownloads)
                importComic.Visibility = games.HasRows ? Visibility.Visible : Visibility.Collapsed;
        };
        bool showingDialog = false;
        var categories = new MenuFlyoutItem { Text = L.Tr("分类") };
        transferMenu.Items.Insert(0, categories);
        transferMenu.Opening += (_, _) => categories.IsEnabled = selected.Count == 1 && !showingDialog;
        categories.Click += async (_, _) =>
        {
            if (showingDialog || selected.Count != 1 || stack.XamlRoot is not { } root) return;
            var task = manager.Snapshot().FirstOrDefault(item => selected.Contains(item.Uid));
            if (task is null) return;
            showingDialog = true;
            try { await CategoryManagerDialog.EditDownloadAsync(root, AppHost.Instance.Library, task); }
            catch { feedback.Text = L.Tr("操作失败，请重试"); }
            finally { showingDialog = false; }
        };
        removeSelected.Click += async (_, _) =>
            await ConfirmRemoval(manager.Snapshot().Where(task => selected.Contains(task.Uid)).ToList());

        string StateLabel(DownloadStatus state) => L.Tr(state switch
        {
            DownloadStatus.Queued => "等待下载", DownloadStatus.Running => "下载中", DownloadStatus.Paused => "已暂停",
            DownloadStatus.Completed => "下载完成", DownloadStatus.Failed => "下载失败", _ => "删除下载",
        });

        async Task ConfirmRemoval(IReadOnlyList<DownloadTaskItem> targets)
        {
            if (targets.Count == 0 || showingDialog || stack.XamlRoot is null) return;
            showingDialog = true;
            removeSelected.IsEnabled = false;
            try
            {
                var names = string.Join("\n", targets.Select(t => t.Work.Title + " · " + t.ChapterTitle));
                var message = L.Tr("从下载列表移除「{title}」并删除已下载内容？").Replace("{title}", names);
                if (targets.Count == 1)
                {
                    var warning = targets[0].Work.Source == "local"
                        ? L.Tr("将删除书库中的导入副本，原始归档会保留。")
                        : L.Tr("已下载的文件也会一并删除。");
                    message = $"{names}\n{warning}";
                }
                var prompt = new ContentDialog { XamlRoot = stack.XamlRoot, Title = L.Tr("删除下载？"),
                    Content = new ScrollViewer { MaxHeight = 300, Content = new TextBlock { TextWrapping = TextWrapping.Wrap,
                        Text = message } },
                    PrimaryButtonText = L.Tr("删除"), CloseButtonText = L.Tr("取消") };
                if (await prompt.ShowAsync() != ContentDialogResult.Primary) return;
                foreach (var task in targets)
                {
                    await manager.DeleteTaskAsync(task.Uid);
                    selected.Remove(task.Uid);
                }
                feedback.Text = "";
            }
            catch { feedback.Text = L.Tr("未完成：{items}").Replace("{items}", L.Tr("删除下载")); }
            finally
            {
                showingDialog = false;
                removeSelected.IsEnabled = selected.Count > 0;
            }
        }

        var list = new DownloadList(manager, BuildRow, RenderTasks) { Header = stack };
        list.SelectionChanged += SelectionChanged;
        void RenderTasks(DownloadList list)
        {
            listHost.Children.Clear();
            var state = (statusFilter.SelectedItem as ComboBoxItem)?.Tag as DownloadStatus?;
            var kind = (mediaFilter.SelectedItem as ComboBoxItem)?.Tag as string;
            var queue = manager.Snapshot();
            var tasks = queue.Where(t => (state is null || state == t.Status) && (kind is null || kind == t.Work.MediaKind)).ToList();
            selected.IntersectWith(tasks.Select(task => task.Uid));
            removeSelected.IsEnabled = !showingDialog && selected.Count > 0;
            removeSelected.Visibility = selected.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
            var invalid = manager.InvalidRecords();
            var damaged = invalid.Where(_ => state is null or DownloadStatus.Failed).ToList();
            foreach (var record in damaged)
            {
                var panel = new StackPanel { Spacing = 6 };
                panel.Children.Add(new TextBlock { Text = L.Tr("下载记录恢复失败"), TextWrapping = TextWrapping.Wrap });
                panel.Children.Add(new TextBlock { Text = record.Value });
                panel.Children.Add(new TextBlock { Text = L.Tr("原始记录和本地文件已保留，可以重试或仅移除记录。"), TextWrapping = TextWrapping.Wrap });
                var actions = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
                var retryRecord = ParkKit.TonalButton(L.Tr("重试"));
                var removeRecord = ParkKit.TonalButton(L.Tr("移除记录"));
                async Task Recover(bool remove)
                {
                    if (showingDialog || !retryRecord.IsEnabled) return;
                    retryRecord.IsEnabled = removeRecord.IsEnabled = false;
                    try
                    {
                        if (remove)
                        {
                            showingDialog = true;
                            var confirm = new ContentDialog { XamlRoot = stack.XamlRoot,
                                Title = L.Tr("移除损坏的下载记录？"), Content = L.Tr("只移除无法恢复的下载记录，保留本地文件。"),
                                PrimaryButtonText = L.Tr("移除记录"), CloseButtonText = L.Tr("取消"),
                                DefaultButton = ContentDialogButton.Close };
                            if (await confirm.ShowAsync() != ContentDialogResult.Primary) return;
                        }
                        await manager.RecoverRecordAsync(record.Key, remove);
                        feedback.Text = "";
                    }
                    catch { feedback.Text = L.Tr(remove ? "删除失败，请重试" : "下载记录恢复失败，请前往下载页处理"); }
                    finally { showingDialog = false; retryRecord.IsEnabled = removeRecord.IsEnabled = true; }
                }
                retryRecord.Click += async (_, _) => await Recover(false);
                removeRecord.Click += async (_, _) => await Recover(true);
                actions.Children.Add(retryRecord);
                actions.Children.Add(removeRecord);
                panel.Children.Add(actions);
                listHost.Children.Add(panel);
            }
            var storedMovies = manager.StoredMovies;
            var movies = storedMovies.Where(m => (state is null || state == m.Status) && (kind is null || kind == m.Work.MediaKind || m.Work.MediaKind == "bundle" && m.Work.RawJson["mediaKind"]?.ToString() == kind)).ToList();
            var emptyQueue = !queue.Any() && !storedMovies.Any() && !invalid.Any();
            var unfiltered = state is null && kind is null;
            tools.Visibility = emptyQueue && unfiltered ? Visibility.Collapsed : Visibility.Visible;
            export.Visibility = emptyQueue ? Visibility.Collapsed : Visibility.Visible;
            empty = null;
            importComic.Visibility = emptyQueue && unfiltered && !games.HasRows ? Visibility.Collapsed : Visibility.Visible;
            categories.Visibility = emptyQueue ? Visibility.Collapsed : Visibility.Visible;
            foreach (var movie in movies)
            {
                var chapters = new StackPanel { Spacing = 6 };
                var detail = new WorkDetail(movie.Work, "", "", [], movie.Available, "", [], [], [], []);
                foreach (var chapter in movie.Available)
                {
                    var play = ParkKit.TonalButton(chapter.Title);
                    play.Click += async (_, _) =>
                    {
                        try
                        {
                            if (movie.Work.MediaKind == "novel")
                            {
                                NovelReaderView.Open(hostWindow, detail, chapter, offline: true);
                                return;
                            }
                            if (movie.Work.MediaKind == "bundle")
                            {
                                hostWindow.NavigatePrimary(() => BundleView.Create(movie.Work,chapter,hostWindow));
                                return;
                            }
                            var progress = await AppHost.Instance.Library.GetChapterProgressAsync(movie.Work.Source, movie.Work.Id);
                            if (hostWindow.OwnsActivePage(stack))
                                MediaPlayerView.Open(hostWindow, detail, chapter,
                                    progress.GetValueOrDefault(chapter.Id)?.Position ?? 0, offline: true);
                        }
                        catch { feedback.Text = L.Tr("操作失败，请重试"); }
                    };
                    var row = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
                    var share = ParkKit.TonalButton(L.Tr("分享"));
                    share.Click += async (_, _) =>
                    {
                        share.IsEnabled = false;
                        using var pending = new CancellationTokenSource();
                        void Leave(object sender, RoutedEventArgs args) => pending.Cancel();
                        stack.Unloaded += Leave;
                        try
                        {
                            var file = await EpisodeShare.CreateAsync(manager, movie.Work, chapter, pending.Token);
                            pending.Token.ThrowIfCancellationRequested();
                            hostWindow.ShareFile(file);
                        }
                        catch (OperationCanceledException) when (pending.IsCancellationRequested) { }
                        catch { feedback.Text = L.Tr("操作失败，请重试"); }
                        finally { stack.Unloaded -= Leave; share.IsEnabled = true; }
                    };
                    row.Children.Add(play);
                    if (movie.Work.MediaKind == "video") row.Children.Add(share);
                    chapters.Children.Add(row);
                }
                if (movie.PendingDeletion.HasValue)
                    chapters.Children.Add(new TextBlock { Text = L.Tr("删除失败，请重试") });
                else if (movie.Available.Count == 0) chapters.Children.Add(new TextBlock { Text = StateLabel(movie.Status) });
                if (movie.Next != null)
                {
                    var resume = movie.Status is DownloadStatus.Failed or DownloadStatus.Paused;
                    var change = ParkKit.TonalButton(L.Tr(resume ? "继续" : "暂停"));
                    change.Click += async (_,_) =>
                    {
                        change.IsEnabled = false;
                        try { await manager.SetNativeQueuedAsync(movie.Work,resume); }
                        catch { feedback.Text = L.Tr("操作失败，请重试"); change.IsEnabled = true; }
                    };
                    chapters.Children.Add(change);
                }
                var removeNative=ParkKit.TonalButton(movie.PendingDeletion.HasValue ? L.Tr("重试") : L.Tr("删除下载"));
                removeNative.Click+=async (_,_)=>{
                    if(showingDialog)return;
                    showingDialog=true;
                    try{
                        if (movie.PendingDeletion.HasValue)
                        {
                            await manager.RetryDeletionAsync(movie);
                            return;
                        }
                        var prompt=new ContentDialog{XamlRoot=stack.XamlRoot,Title=L.Tr("删除下载？"),Content=movie.Work.Title,
                            PrimaryButtonText=L.Tr("删除下载"),CloseButtonText=L.Tr("取消")};
                        if(await prompt.ShowAsync()==ContentDialogResult.Primary)await manager.RemoveNativeAsync(movie.Work);
                    }catch{feedback.Text=L.Tr("操作失败，请重试");}
                    finally{showingDialog=false;}
                };
                chapters.Children.Add(removeNative);
                if (movie.Work.MediaKind == "video" && movie.Next is { } pendingChapter)
                {
                    var choose = ParkKit.TonalButton(L.Tr("选择下载线路"));
                    chapters.Children.Add(new TextBlock { Text = pendingChapter.Title, TextWrapping = TextWrapping.Wrap });
                    chapters.Children.Add(choose);
                    choose.Click += async (_, _) =>
                    {
                        if (showingDialog) return;
                        showingDialog = true;
                        choose.IsEnabled = false;
                        using var pending = new CancellationTokenSource();
                        void Leave(object sender, RoutedEventArgs e) => pending.Cancel();
                        stack.Unloaded += Leave;
                        try
                        {
                            using var lines = await AppHost.Instance.Sources.DownloadLinesAsync(movie.Work, pendingChapter, pending.Token);
                            pending.Token.ThrowIfCancellationRequested();
                            var options = new ComboBox { ItemsSource = lines.Options().Select(line => line.Label).ToArray(),
                                HorizontalAlignment = HorizontalAlignment.Stretch, Header = pendingChapter.Title, SelectedIndex = 0 };
                            var dialog = new ContentDialog { XamlRoot = stack.XamlRoot, Title = L.Tr("选择下载线路"),
                                Content = options, PrimaryButtonText = L.Tr("应用"), CloseButtonText = L.Tr("取消"),
                                DefaultButton = ContentDialogButton.Close };
                            if (await dialog.ShowAsync() == ContentDialogResult.Primary && !pending.IsCancellationRequested && options.SelectedIndex >= 0)
                                await manager.ChooseEpisodeLineAsync(movie, pendingChapter, lines, (uint)options.SelectedIndex);
                        }
                        catch (OperationCanceledException) when (pending.IsCancellationRequested) { }
                        catch { feedback.Text = L.Tr("操作失败，请重试"); }
                        finally { stack.Unloaded -= Leave; showingDialog = false; choose.IsEnabled = true; }
                    };
                }
                string kindLabel = movie.Work.MediaKind switch
                {
                    "novel" => L.Tr("小说"), "voice" => L.Tr("音声"), "video" => L.Tr("视频"), _ => "",
                };
                listHost.Children.Add(new Expander
                {
                    Header = new TextBlock
                    {
                        Text = kindLabel.Length > 0 ? $"{kindLabel} · {movie.Work.Title}" : movie.Work.Title,
                        TextWrapping = TextWrapping.Wrap, MaxLines = 2, TextTrimming = TextTrimming.CharacterEllipsis,
                    },
                    Content = chapters, HorizontalAlignment = HorizontalAlignment.Stretch,
                });
            }
            list.SelectionChanged -= SelectionChanged;
            try
            {
                list.ItemsSource = tasks;
                foreach (var task in tasks)
                    if (selected.Contains(task.Uid)) list.SelectedItems.Add(task);
            }
            finally { list.SelectionChanged += SelectionChanged; }
            if (tasks.Count == 0 && damaged.Count == 0 && movies.Count == 0)
            {
                empty = unfiltered ? emptyDownloads : filteredDownloads;
                empty.Visibility = games.HasRows ? Visibility.Collapsed : Visibility.Visible;
                listHost.Children.Add(empty);
            }
            listHost.Visibility = listHost.Children.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
        }

        DownloadList.Row BuildRow(DownloadTaskItem t)
        {
            var g = new Grid { ColumnSpacing = 14, RowSpacing = 8, Tag = t.Uid };
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            g.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            g.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            var info = new StackPanel { Spacing = 4 };
                var titleLink = new HyperlinkButton
                {
                    Content = new TextBlock { Text = $"{t.Work.Title} · {t.ChapterTitle}",
                        FontWeight = FontWeights.SemiBold, TextWrapping = TextWrapping.Wrap },
                    Padding = new Thickness(0), HorizontalAlignment = HorizontalAlignment.Left,
                };
                titleLink.Click += (_, _) => callbacks.OpenWork(t.Work, false);
                info.Children.Add(titleLink);
            var progress = new TextBlock
            {
                TextWrapping = TextWrapping.Wrap,
                    FontFamily = ParkTheme.MonoFont,
                    FontSize = 12,
                    Foreground = c.OnSurfaceVariant,
            };
            info.Children.Add(progress);
                g.Children.Add(info);

                var pb = new ProgressBar
                {
                    Minimum = 0,
                    Maximum = 1,
                    Value = t.ProgressRatio,
                    VerticalAlignment = VerticalAlignment.Center,
                };
            info.Children.Add(pb);

            var btns = new FlowWrapPanel { HorizontalSpacing = 6, VerticalSpacing = 6,
                VerticalAlignment = VerticalAlignment.Center };
                var captured = t;
                if(t.Status==DownloadStatus.Completed && t.Work.MediaKind=="comic")
                {
                    btns.Children.Add(ComicExportControls.Menu(captured, manager, feedback));
                    var read = ParkKit.TonalButton(L.Tr("开始阅读"));
                    read.Click += async (_, _) =>
                    {
                        read.IsEnabled = false;
                        try
                        {
                            var chapters = await AppHost.Instance.Library.GetChapterProgressAsync(captured.Work.Source, captured.Work.Id);
                            if (!hostWindow.OwnsActivePage(read)) return;
                            int page = chapters.GetValueOrDefault(captured.ChapterId)?.LastPage ?? 0;
                            ComicReaderView.Open(hostWindow, captured.Work, new ChapterInfo(captured.ChapterId, captured.ChapterTitle),
                                page, downloaded: captured);
                        }
                        catch { feedback.Text = L.Tr("操作失败，请重试"); }
                        finally { read.IsEnabled = true; }
                    };
                    btns.Children.Add(read);
                }
                if (t.Status is DownloadStatus.Queued or DownloadStatus.Running)
                    btns.Children.Add(ParkKit.TonalButton(L.Tr("暂停"), onClick: () => AppHost.Instance.Downloads.Pause(captured.Uid)));
                else if (t.Status is DownloadStatus.Paused or DownloadStatus.Failed)
                    btns.Children.Add(ParkKit.TonalButton(L.Tr("继续"), onClick: () => AppHost.Instance.Downloads.ResumeTask(captured.Uid)));

                btns.Children.Add(ParkKit.TonalButton(L.Tr("删除"), onClick: () => _ = ConfirmRemoval([captured])));
            g.Children.Add(btns);
            void Arrange(double width)
            {
                bool narrow = width < 620;
                Grid.SetColumnSpan(info, narrow ? 2 : 1);
                Grid.SetColumn(btns, narrow ? 0 : 1);
                Grid.SetColumnSpan(btns, narrow ? 2 : 1);
                Grid.SetRow(btns, narrow ? 1 : 0);
                btns.MaxWidth = narrow ? double.PositiveInfinity : 360;
            }
            Arrange(0);
            g.SizeChanged += (_, e) => Arrange(e.NewSize.Width);
            return new DownloadList.Row(g, () =>
            {
                progress.Text = $"{StateLabel(t.Status)} · {t.CompletedUnits}/{t.TotalUnits}";
                pb.Value = t.ProgressRatio;
            });
        }

        void SelectionChanged(object sender, SelectionChangedEventArgs args)
        {
            foreach (var row in args.RemovedItems.OfType<DownloadTaskItem>()) selected.Remove(row.Uid);
            foreach (var row in args.AddedItems.OfType<DownloadTaskItem>()) selected.Add(row.Uid);
            removeSelected.IsEnabled = !showingDialog && selected.Count > 0;
            removeSelected.Visibility = selected.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
        }

        mediaFilter.SelectionChanged += (_, _) =>
        {
            hostWindow.DownloadMediaFilter = (mediaFilter.SelectedItem as ComboBoxItem)?.Tag as string;
            RenderTasks(list);
            games.Refresh();
        };
        statusFilter.SelectionChanged += (_, _) =>
        {
            hostWindow.DownloadFilter = (statusFilter.SelectedItem as ComboBoxItem)?.Tag as DownloadStatus?;
            RenderTasks(list);
            games.Refresh();
        };
        return list;
    }

    internal enum SubscriptionSection { Overview, Targets, Updates }

    private static async Task EditSubscriptionTarget(XamlRoot owner, Grid reviewHost, MainWindow window,
        JsonObject? original, CancellationToken ct)
    {
        var app = AppHost.Instance;
        using var scope = CancellationTokenSource.CreateLinkedTokenSource(ct);
        var manifests = new Dictionary<string, JsonObject>(StringComparer.Ordinal);
        var candidates = app.Sources.AllSources.Where(site => site.Enabled).ToArray();
        var source = new ComboBox { Header = L.Tr("站点"), IsTextSearchEnabled = true, HorizontalAlignment = HorizontalAlignment.Stretch, IsEnabled = original == null };
        var dimension = new ComboBox { Header = L.Tr("订阅维度"), HorizontalAlignment = HorizontalAlignment.Stretch, IsEnabled = original == null };
        var target = new TextBox { Header = L.Tr("订阅目标"), Text = original?["target"]?.ToString() ?? "", MaxLength = 2048 };
        var label = new TextBox { Header = L.Tr("备注名称（可选）"), Text = original?["label"]?.ToString() ?? "", MaxLength = 512 };
        var error = new TextBlock { TextWrapping = TextWrapping.Wrap };
        var content = new StackPanel { Spacing = 8 };
        foreach (var control in new UIElement[] { source, dimension, target, label, error }) content.Children.Add(control);
        var dialog = new ContentDialog {
            XamlRoot = owner, Title = L.Tr(original == null ? "添加订阅" : "编辑订阅"),
            Content = new ScrollViewer { Content = content }, PrimaryButtonText = L.Tr("保存"), CloseButtonText = L.Tr("取消"),
        };
        source.SelectionChanged += (_, _) => {
            dimension.Items.Clear();
            var key = (source.SelectedItem as ComboBoxItem)?.Tag as string;
            var manifest = key == null ? null : manifests.GetValueOrDefault(key);
            if (manifest?["updateSubscriptions"]?["dimensions"] is JsonArray dims)
                foreach (var row in dims.OfType<JsonObject>()) {
                    if (row["key"]?.ToString() is not { Length: > 0 } id) continue;
                    var text = row["label"]?.ToString() ?? id;
                    var translation = manifest["i18n"]?[L.CurrentLocale]?[text]?.ToString();
                    dimension.Items.Add(new ComboBoxItem { Tag = id, Content = translation ?? L.Tr(text) });
                }
            if (original == null) dimension.SelectedIndex = dimension.Items.Count > 0 ? 0 : -1;
            else {
                var id = original["dimension"]!.ToString();
                var match = dimension.Items.OfType<ComboBoxItem>().FirstOrDefault(item => (string)item.Tag == id);
                if (match == null) { match = new ComboBoxItem { Tag = id, Content = id }; dimension.Items.Add(match); }
                dimension.SelectedItem = match;
            }
        };
        async Task PopulateSites()
        {
            if (original != null) {
                var key = original["source"]!.ToString();
                source.Items.Add(new ComboBoxItem { Tag = key, Content = candidates.FirstOrDefault(site => site.Key == key)?.Manifest.Name ?? key });
                source.SelectedIndex = 0;
                return;
            }
            var incomplete = false;
            foreach (var site in candidates) {
                scope.Token.ThrowIfCancellationRequested();
                try {
                    var manifest = await app.Sources.ReadPluginManifestAsync(site, scope.Token);
                    scope.Token.ThrowIfCancellationRequested();
                    if (!manifest.Capabilities.SubscriptionUpdates || manifest.RawManifest["updateSubscriptions"]?["dimensions"] is not JsonArray { Count: > 0 }) continue;
                    manifests[site.Key] = manifest.RawManifest;
                    source.Items.Add(new ComboBoxItem { Tag = site.Key, Content = manifest.Name });
                    if (source.SelectedIndex < 0) source.SelectedIndex = 0;
                } catch (OperationCanceledException) { throw; }
                catch (Exception) { incomplete = true; }
            }
            if (source.Items.Count == 0) error.Text = L.Tr(incomplete ? "加载失败" : "没有结果");
        }
        dialog.IsPrimaryButtonEnabled = original != null;
        dimension.SelectionChanged += (_, _) => dialog.IsPrimaryButtonEnabled = dimension.SelectedItem != null;
        var populate = PopulateSites();
        try {
            // 等模态框关闭后再发起读取，允许原站确认页接收输入。失败时保留表单。
            while (await dialog.ShowAsync() == ContentDialogResult.Primary) {
                if (ct.IsCancellationRequested || !reviewHost.IsLoaded || window.IsGated) break;
                var key = (source.SelectedItem as ComboBoxItem)?.Tag as string;
                var dim = (dimension.SelectedItem as ComboBoxItem)?.Tag as string;
                var id = target.Text.Trim();
                var title = label.Text.Trim();
                if (key == null || dim == null || id.Length == 0) { error.Text = L.Tr("订阅目标无效"); continue; }
                try {
                    if (id != original?["target"]?.ToString()) {
                        var resolved = await app.Sources.ResolveSubscriptionTargetAsync(key, dim, id, ct,
                            (page, token) => SiteReview.ShowAsync(reviewHost, window, page, token));
                        id = resolved.Id;
                        if (title.Length == 0) title = resolved.Label;
                    }
                    if (title.Length == 0) title = id;
                    if (ct.IsCancellationRequested || !reviewHost.IsLoaded || window.IsGated) break;
                    if (original == null) await app.Database.SaveSubscriptionAsync(key, dim, id, title, ct);
                    else if (!await app.Database.EditSubscriptionAsync(original["id"]!.ToString(), key, dim, id, title, ct)) {
                        error.Text = L.Tr("该订阅目标已存在");
                        continue;
                    }
                    break;
                } catch (OperationCanceledException) { break; }
                catch (SourceError e) when (e.Code == "CANCELLED") { error.Text = ""; }
                catch (Exception) { error.Text = L.Tr("订阅保存失败，请重试"); }
                if (ct.IsCancellationRequested || !reviewHost.IsLoaded || window.IsGated) break;
            }
        } finally {
            scope.Cancel();
            try { await populate; } catch (OperationCanceledException) { }
        }
    }

    internal static FrameworkElement CreateSubscriptionsView(MainWindow window, WorkNavigationCallbacks callbacks,
        SubscriptionSection section = SubscriptionSection.Overview)
    {
        var stack = new StackPanel { Spacing = 18, Padding = new Thickness(24, 18, 24, 36) };
        var list = new ScrollViewer { Content = stack };
        var reviewPanel = new Grid();
        var root = new Grid();
        root.Children.Add(list);
        root.Children.Add(reviewPanel);
        stack.Children.Add(ParkKit.SerifHeader(L.Tr(section == SubscriptionSection.Updates ? "订阅更新" : "订阅"), 26));
        if (section == SubscriptionSection.Targets)
            stack.Children.Add(ParkKit.TonalButton(L.Tr("订阅更新"), onClick: () =>
                window.NavigatePrimary(() => CreateSubscriptionsView(window, callbacks, SubscriptionSection.Updates), true, root)));
        var saved = new StackPanel {Spacing=8};
        stack.Children.Add(saved);
        var message = new TextBlock {TextWrapping=TextWrapping.Wrap};
        stack.Children.Add(message);
        CancellationTokenSource? session = null;
        var updating = false;
        var refreshVersion = 0;
        var app = AppHost.Instance;
        var canSubscribe = section != SubscriptionSection.Updates &&
            app.Sources.AllSources.Any(s => s.Enabled && s.Manifest.Capabilities.SubscriptionUpdates);
        async Task Refresh(CancellationToken ct)
        {
            var revision = ++refreshVersion;
            var paged = window.SubscriptionPages.TryPeek(out var cursor);
            var targets = section == SubscriptionSection.Updates ? new JsonArray() :
                JsonNode.Parse(await app.Database.SubscriptionTargetsAsync(ct))!.AsArray();
            var events = section == SubscriptionSection.Targets ? new JsonArray() :
                JsonNode.Parse(await app.Database.SubscriptionEventsAsync(paged ? cursor.Time : null, cursor.Key ?? "",ct))!.AsArray();
            ct.ThrowIfCancellationRequested();
            if (revision != refreshVersion) return;
            saved.Children.Clear();
            async Task Run(Func<Task> action)
            {
                if (updating) return;
                updating=true; saved.IsHitTestVisible=false;
                try {message.Text="";await action();await Refresh(ct);}
                catch (Exception) when (!ct.IsCancellationRequested) {message.Text=L.Tr("操作失败，请重试");}
                catch (OperationCanceledException) { }
                finally {updating=false; saved.IsHitTestVisible=true;}
            }
            if (section != SubscriptionSection.Updates)
            {
                var add = !canSubscribe ? null : ParkKit.PrimaryButton(L.Tr("添加订阅"), "\uE710",
                    onClick: () => _ = Run(() => EditSubscriptionTarget(root.XamlRoot, root, window, null, ct)));
                if (targets.Count == 0 && events.Count == 0 && !paged)
                    saved.Children.Add(ParkKit.EmptyState("\uE787", L.Tr("还没有订阅"), action: add));
                else if (add is not null)
                    saved.Children.Add(add);
            }
            foreach (var item in targets.OfType<JsonObject>())
            {
                var id=item["id"]!.GetValue<string>();
                var label=item["label"]!.GetValue<string>();
                var source=item["source"]!.GetValue<string>();
                var row = new FlowWrapPanel { HorizontalSpacing = 8, VerticalSpacing = 8 };
                row.Children.Add(new TextBlock {Text=label, TextWrapping=TextWrapping.Wrap, VerticalAlignment=VerticalAlignment.Center});
                if (item["error"]?.ToString() is {Length:>0} code)
                    row.Children.Add(new TextBlock {TextWrapping=TextWrapping.Wrap, Text=L.Tr("检查失败：{code}",new Dictionary<string,object?> {["code"]=code})});
                row.Children.Add(ParkKit.TonalButton(L.Tr("检查更新"),onClick:()=>_ = Run(async ()=>{
                    await app.Subscriptions.CheckAsync(id,source,true,ct,notify:true);
                })));
                var options=ParkKit.TonalButton(L.Tr("设置"),"\uE713");
                var commands=new MenuFlyout();
                var enabled=item["enabled"]!.GetValue<bool>();var notify=item["notify"]!.GetValue<bool>();
                    var edit = new MenuFlyoutItem { Text = L.Tr("编辑订阅") };
                    edit.Click += (_, _) => _ = Run(() => EditSubscriptionTarget(root.XamlRoot, root, window, item, ct));
                    commands.Items.Add(edit);
                var checks=new MenuFlyoutItem {Text=enabled?L.Tr("暂停检查"):L.Tr("恢复检查")};
                checks.Click+=(_,_)=>_ = Run(()=>app.Database.SetSubscriptionOptionAsync(id,!enabled,null,ct));
                var alerts=new MenuFlyoutItem {Text=notify?L.Tr("关闭此订阅通知"):L.Tr("开启此订阅通知")};
                alerts.Click+=(_,_)=>_ = Run(()=>app.Database.SetSubscriptionOptionAsync(id,null,!notify,ct));
                commands.Items.Add(checks);commands.Items.Add(alerts);options.Flyout=commands;row.Children.Add(options);
                row.Children.Add(ParkKit.TonalButton(L.Tr("移除订阅"),onClick:()=>_ = Run(async ()=>{
                    var dialog=new ContentDialog {XamlRoot=stack.XamlRoot,Title=L.Tr("移除订阅"),Content=label,
                        PrimaryButtonText=L.Tr("移除"),CloseButtonText=L.Tr("取消")};
                    if (await dialog.ShowAsync()==ContentDialogResult.Primary) await app.Database.RemoveSubscriptionAsync(id,ct);
                })));
                saved.Children.Add(row);
            }
            if (section == SubscriptionSection.Targets) return;
            if (section == SubscriptionSection.Updates && events.Count == 0 && !paged)
                saved.Children.Add(ParkKit.EmptyState("\uE787", L.Tr("暂无订阅更新")));
            async Task Remove(string? key,string title)
            {
                var dialog=new ContentDialog {XamlRoot=stack.XamlRoot,Title=L.Tr(key==null?"清空订阅更新":"删除订阅更新"),
                    Content=title,PrimaryButtonText=L.Tr(key==null?"清空":"删除"),CloseButtonText=L.Tr("取消")};
                if(await dialog.ShowAsync()!=ContentDialogResult.Primary) return;
                await app.Database.RemoveSubscriptionEventsAsync(key,ct);
                if(key==null) window.SubscriptionPages.Clear();
                else if(events.Count==1 && paged) window.SubscriptionPages.Pop();
            }
            if (events.Count>0)
            {
                var manage = new FlowWrapPanel { HorizontalSpacing = 8, VerticalSpacing = 8 };
                manage.Children.Add(ParkKit.TonalButton(L.Tr("全部标为已读"),onClick:()=>_ = Run(()=>app.Database.ReadAllSubscriptionEventsAsync(ct))));
                manage.Children.Add(ParkKit.TonalButton(L.Tr("清空订阅更新"),onClick:()=>_ = Run(()=>Remove(null,L.Tr("仅删除更新记录，保留订阅和已检查状态，不会重复推送已发现的内容。")))));
                saved.Children.Add(manage);
            }
            foreach (var entry in events.Take(100).OfType<JsonObject>())
            {
                var route=entry["route"];
                var kind=route?["kind"]?.ToString();
                var workId=(kind=="chapter" ? route?["workId"] : route?["id"])?.ToString();
                if (string.IsNullOrEmpty(workId)) continue;
                var source=entry["source"]!.GetValue<string>();
                var key=entry["key"]!.GetValue<string>();
                var title=entry["title"]!.GetValue<string>();
                var row=new Grid { ColumnSpacing=8 };
                row.ColumnDefinitions.Add(new ColumnDefinition { Width=new GridLength(1,GridUnitType.Star) });
                row.ColumnDefinitions.Add(new ColumnDefinition { Width=GridLength.Auto });
                row.ColumnDefinitions.Add(new ColumnDefinition { Width=GridLength.Auto });
                row.Children.Add(ParkKit.TonalButton(title,onClick:()=>_ = Run(async ()=>{
                    async Task<bool> Review(SiteVerification page, CancellationToken token)
                    {
                        list.IsHitTestVisible=false;
                        try { return await SiteReview.ShowAsync(reviewPanel,window,page,token); }
                        finally { list.IsHitTestVisible=true; }
                    }
                    var detail=kind=="post"
                        ? await app.Sources.FetchSubscriptionPostAsync(source,
                            await app.Database.SubscriptionPostTargetAsync(key,source,ct) ?? throw new InvalidDataException(),
                            workId,ct,Review)
                        : await app.Sources.FetchDetailAsync(source,workId,ct:ct,review:Review);
                    if(detail.Item.Id!=workId || detail.Item.Source!=source) throw new InvalidDataException();
                    var chapter=kind=="chapter" ? detail.EffectiveChapters.FirstOrDefault(c=>c.Id==route?["chapterId"]?.ToString()) : null;
                    var progress=chapter==null ? null : (await app.Library.GetChapterProgressAsync(source,workId)).GetValueOrDefault(chapter.Id);
                    ct.ThrowIfCancellationRequested();
                    if (kind!="chapter" || chapter!=null) await app.Database.ReadSubscriptionEventAsync(key,ct);
                    ct.ThrowIfCancellationRequested();
                    if (chapter!=null && detail.Item.MediaKind is "comic" or "novel" or "video" or "voice")
                        WorkDestination.OpenConsumptionView(detail,chapter.Id,chapter.Title,progress?.LastPage??0,progress?.Position??0,window);
                    else
                        window.NavigatePrimary(()=>WorkDetailAndReadersViews.CreateWorkDetailView(detail.Item,window,callbacks,detail));
                })));
                var readState=new TextBlock {Text=L.Tr(entry["unread"]!.GetValue<bool>()?"未读":"已读"),VerticalAlignment=VerticalAlignment.Center};
                Grid.SetColumn(readState,1);row.Children.Add(readState);
                var delete=ParkKit.TonalButton(L.Tr("删除"),onClick:()=>_ = Run(()=>Remove(key,title)));
                Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(delete,L.Tr("删除订阅更新")+" "+title);
                Grid.SetColumn(delete,2);row.Children.Add(delete);saved.Children.Add(row);
            }
            var navigation=new StackPanel {Orientation=Orientation.Horizontal,Spacing=8};
            if(paged) navigation.Children.Add(ParkKit.TonalButton(L.Tr("上一页"),onClick:()=>_ = Run(()=>{
                window.SubscriptionPages.Pop();return Task.CompletedTask;
            })));
            if(events.Count>100) navigation.Children.Add(ParkKit.TonalButton(L.Tr("下一页"),onClick:()=>_ = Run(()=>{
                var last=events[99]!;
                window.SubscriptionPages.Push((last["createdAt"]!.GetValue<long>(),last["key"]!.GetValue<string>()));
                return Task.CompletedTask;
            })));
            if(navigation.Children.Count>0) saved.Children.Add(navigation);
        }
        void CheckCompleted() => stack.DispatcherQueue.TryEnqueue(async () =>
        {
            if (session == null || updating) return;
            try { await Refresh(session.Token); }
            catch (OperationCanceledException) { }
            catch (Exception) { message.Text=L.Tr("操作失败，请重试"); }
        });
        stack.Loaded+=async (_,_)=>{
            session=new CancellationTokenSource();
            app.Subscriptions.Changed+=CheckCompleted;
            try {await Refresh(session.Token);}
            catch(OperationCanceledException) { }
            catch(Exception) {message.Text=L.Tr("操作失败，请重试");}
        };
        stack.Unloaded+=(_,_)=>{app.Subscriptions.Changed-=CheckCompleted;session?.Cancel();session?.Dispose();session=null;};

        return root;
    }

    public static FrameworkElement CreateSourceManageView(Action<InstalledSourceRecord> onOpenSource)
    {
        var c = ParkTheme.Current;
        // 让列表和标题共同使用滚动区的可用宽度，避免高缩放下受限宽居中影响而裁掉右侧开关。
        var stack = new StackPanel { Spacing = 18, Padding = new Thickness(24, 18, 24, 36) };

        var header = new Grid { ColumnSpacing = 10 };
        header.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        header.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        header.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        header.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        var title = ParkKit.SerifHeader(L.Tr("站点管理"), 26);
        var probeTools = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 10 };
        header.Children.Add(title);
        header.Children.Add(probeTools);

        var statusBanner = new TextBlock
        {
            FontSize = 12.5,
            Foreground = c.Primary,
            TextWrapping = TextWrapping.Wrap,
            Visibility = Visibility.Collapsed,
        };

        var filters = new SiteFilters();
        var listContainer = new StackPanel { Spacing = 12 };

        void RebuildList()
        {
            listContainer.Children.Clear();
            var all = AppHost.Instance.Sources.AllSources;
            filters.Categories(all.Select(site => site.Manifest.Category));
            var sources = all.Where(filters.Matches).ToList();
            if (sources.Count == 0) {
                listContainer.Children.Add(new TextBlock { Text = L.Tr("没有找到") });
                return;
            }

            var rows = sources.Select(s =>
            {
                var g = new Grid { ColumnSpacing = 12 };
                g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
                g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

                var meta = new StackPanel { Spacing = 2, VerticalAlignment = VerticalAlignment.Center };
                var latencyTag = s.LastLatencyMs is { } ms and < 9000 ? $" · {ms} ms" : string.Empty;
                meta.Children.Add(new TextBlock
                {
                    Text = $"{s.Manifest.Name} ({L.DomainDisplayName(s.Manifest.Category)})",
                    TextWrapping = TextWrapping.Wrap,
                    FontWeight = FontWeights.SemiBold,
                    Foreground = c.OnSurface,
                });
                meta.Children.Add(new TextBlock
                {
                    Text = $"{s.Key} · v{s.Manifest.Version}{latencyTag}",
                    TextWrapping = TextWrapping.Wrap,
                    FontFamily = ParkTheme.MonoFont,
                    FontSize = 11.5,
                    Foreground = c.OnSurfaceVariant,
                });
                g.Children.Add(meta);

                var captured = s;
                // 停用站点仍可管理，但不运行其浏览/搜索入口。
                var openBtn = ParkKit.TonalButton(captured.Enabled ? "→" : L.Tr("站点设置"));
                Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(openBtn,
                    captured.Enabled ? captured.Manifest.Name : captured.Manifest.Name + " · " + L.Tr("站点设置"));
                openBtn.Click += async (_,_) =>
                {
                    if (captured.Enabled) onOpenSource(captured);
                    else await PluginSettings.ShowAsync(openBtn,captured);
                };
                var actions = new MenuFlyout();
                actions.Items.Add(PluginSettings.MenuItem(openBtn, captured));
                SiteAccountDialog.Attach(actions, openBtn, captured);
                g.ContextFlyout = actions;
                Grid.SetColumn(openBtn, 1);
                g.Children.Add(openBtn);

                var toggle = new ToggleSwitch
                {
                    IsOn = s.Enabled,
                    OnContent = string.Empty,
                    OffContent = string.Empty,
                    MinWidth = 48,
                };
                toggle.Toggled += async (_, _) =>
                {
                    if (!toggle.IsEnabled) return;
                    toggle.IsEnabled = false;
                    try { await AppHost.Instance.Sources.SetSourceEnabledAsync(captured.Key, toggle.IsOn); }
                    catch {
                        toggle.IsOn = captured.Enabled;
                        statusBanner.Text = L.Tr("加载失败");
                        statusBanner.Visibility = Visibility.Visible;
                    }
                    finally { toggle.IsEnabled = true; }
                };
                Grid.SetColumn(toggle, 2);
                g.Children.Add(toggle);
                return (UIElement)g;
            });

            listContainer.Children.Add(ParkKit.RowGroupCard($"{sources.Count} / {all.Count}", rows));
        }

        CancellationTokenSource? probe = null;
        var cancelProbe = ParkKit.TonalButton(L.Tr("取消探测"), onClick: () => probe?.Cancel());
        cancelProbe.Visibility = Visibility.Collapsed;
        var speedBtn = ParkKit.PrimaryButton(L.Tr("一键站点测速"), "\uEC4A", async () =>
        {
            if (probe is not null) { probe.Cancel(); return; }
            using var active = new CancellationTokenSource();
            probe = active;
            cancelProbe.Visibility = Visibility.Visible;
            statusBanner.Text = L.Tr("正在测速…");
            statusBanner.Visibility = Visibility.Visible;
            try
            {
                await AppHost.Instance.Sources.RunLatencyTestAsync(active.Token);
                statusBanner.Text = L.Tr("测速完成，已按响应耗时临时调整当前运行显示顺序");
                RebuildList();
            }
            catch (OperationCanceledException) { statusBanner.Text = L.Tr("已取消"); }
            catch { statusBanner.Text = L.Tr("加载失败"); }
            finally { probe = null; cancelProbe.Visibility = Visibility.Collapsed; }
        });
        probeTools.Children.Add(speedBtn);

        var resetOrderItem = new MenuFlyoutItem { Text = L.Tr("恢复原显示顺序"), Icon = new FontIcon { Glyph = "\uE777" } };
        resetOrderItem.Click += (_, _) =>
        {
            AppHost.Instance.Sources.ResetLatencyOrder();
            statusBanner.Visibility = Visibility.Collapsed;
            RebuildList();
        };

        filters.Changed += RebuildList;
        stack.Unloaded += (_, _) => probe?.Cancel();

        var sortMenu = new MenuFlyout();
        void AddOrderMenuItems(string title, string reset, string prompt,
            Func<List<(string Key, string Name)>> entries, Func<IReadOnlyList<string>, Task> save)
        {
            async Task Save(IReadOnlyList<string> keys)
            {
                try { await save(keys); statusBanner.Visibility = Visibility.Collapsed; }
                catch { statusBanner.Text = L.Tr("保存失败，请重试"); statusBanner.Visibility = Visibility.Visible; }
            }
            var editItem = new MenuFlyoutItem { Text = L.Tr(title), Icon = new FontIcon { Glyph = "\uE8CB" } };
            editItem.Click += async (_, _) =>
            {
                var rows = entries();
                var names = new System.Collections.ObjectModel.ObservableCollection<string>(rows.Select(row => row.Name));
                var list = new ListView { ItemsSource = names, MaxHeight = 360, SelectionMode = ListViewSelectionMode.Single, SelectedIndex = 0 };
                void Move(int offset)
                {
                    var i = list.SelectedIndex;
                    var to = i + offset;
                    if (i < 0 || to < 0 || to >= rows.Count) return;
                    (rows[i], rows[to]) = (rows[to], rows[i]);
                    names.Move(i, to);
                    list.SelectedIndex = to;
                    list.ScrollIntoView(names[to]);
                }
                var controls = new StackPanel { Spacing = 8, Children = { list } };
                var arrows = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
                arrows.Children.Add(ParkKit.TonalButton(L.Tr("上移"), onClick: () => Move(-1)));
                arrows.Children.Add(ParkKit.TonalButton(L.Tr("下移"), onClick: () => Move(1)));
                controls.Children.Add(arrows);
                var dialog = new ContentDialog { XamlRoot = stack.XamlRoot, Title = L.Tr(title), Content = controls,
                    PrimaryButtonText = L.Tr("保存"), CloseButtonText = L.Tr("取消"), DefaultButton = ContentDialogButton.Primary };
                if (await dialog.ShowAsync() == ContentDialogResult.Primary) await Save(rows.Select(row => row.Key).ToArray());
            };
            var resetItem = new MenuFlyoutItem { Text = L.Tr(reset), Icon = new FontIcon { Glyph = "\uE777" } };
            resetItem.Click += async (_, _) =>
            {
                var dialog = new ContentDialog { XamlRoot = stack.XamlRoot, Title = L.Tr(reset), Content = L.Tr(prompt),
                    PrimaryButtonText = L.Tr("恢复"), CloseButtonText = L.Tr("取消") };
                if (await dialog.ShowAsync() == ContentDialogResult.Primary) await Save([]);
            };
            sortMenu.Items.Add(editItem);
            sortMenu.Items.Add(resetItem);
        }
        AddOrderMenuItems("站点顺序", "恢复站点默认顺序", "将替换当前手动排列的站点顺序，是否继续？",
            () => AppHost.Instance.Sources.AllSources.Select(site => (site.Key, site.Manifest.Name)).ToList(),
            async keys =>
            {
                probe?.Cancel();
                await AppHost.Instance.Sources.SaveOrderAsync(keys);
                RebuildList();
            });
        sortMenu.Items.Add(new MenuFlyoutSeparator());
        AddOrderMenuItems("分类顺序", "恢复默认顺序", "将替换当前手动排列的分类顺序，是否继续？",
            () => AppSettings.Instance.DomainOrder.Select(key => (key, L.DomainDisplayName(key))).ToList(),
            async keys =>
            {
                AppSettings.Instance.DomainOrder = keys;
                await AppSettings.Instance.FlushAsync();
            });
        sortMenu.Items.Add(new MenuFlyoutSeparator());
        sortMenu.Items.Add(resetOrderItem);

        var sortMenuBtn = ParkKit.TonalButton(L.Tr("排序"), "\uE8CB");
        sortMenuBtn.Flyout = sortMenu;
        probeTools.Children.Add(cancelProbe);
        probeTools.Children.Add(sortMenuBtn);

        void ArrangeTools()
        {
            double width = header.ActualWidth;
            if (width <= 0) return;
            var unconstrained = new Windows.Foundation.Size(double.PositiveInfinity, double.PositiveInfinity);
            title.Measure(unconstrained);
            double required = 0;
            foreach (var button in probeTools.Children.Where(child => child.Visibility == Visibility.Visible))
            {
                button.Measure(unconstrained);
                if (required > 0) required += probeTools.Spacing;
                required += button.DesiredSize.Width;
            }
            probeTools.Orientation = required <= width ? Orientation.Horizontal : Orientation.Vertical;
            bool sameRow = title.DesiredSize.Width + header.ColumnSpacing + required <= width;
            Grid.SetColumn(probeTools, sameRow ? 1 : 0);
            Grid.SetRow(probeTools, sameRow ? 0 : 1);
            Grid.SetColumnSpan(probeTools, sameRow ? 1 : 2);
            header.RowSpacing = sameRow ? 0 : 8;
        }
        stack.SizeChanged += (_, _) => ArrangeTools();
        stack.Children.Add(header);
        stack.Children.Add(RepositoryActions(statusBanner, RebuildList, filters));
        stack.Children.Add(statusBanner);
        stack.Children.Add(filters.Bar);
        stack.Children.Add(listContainer);
        RebuildList();
        return new ScrollViewer
        {
            Content = stack,
            HorizontalContentAlignment = HorizontalAlignment.Stretch,
            HorizontalScrollMode = ScrollMode.Disabled,
        };
    }

    private static Expander DiscoveryInterests()
    {
        var settings = AppSettings.Instance;
        var choices = new StackPanel();
        var group = new Expander { Header = L.Tr("首页兴趣"), Content = choices, HorizontalAlignment = HorizontalAlignment.Stretch };
        void Refresh()
        {
            var selected = settings.HomeCategories;
            var boxes = choices.Children.OfType<CheckBox>().ToArray();
            foreach (var box in boxes) box.IsChecked = selected.Count == 0 || selected.Contains((string)box.Tag);
            var count = boxes.Count(box => box.IsChecked == true);
            foreach (var box in boxes) box.IsEnabled = count != 1 || box.IsChecked != true;
        }
        foreach (var key in settings.DomainOrder)
        {
            var box = new CheckBox { Tag = key, Content = L.DomainDisplayName(key) };
            box.Click += (_, _) =>
            {
                var selected = (settings.HomeCategories.Count == 0 ? settings.DomainOrder : settings.HomeCategories).ToList();
                if (box.IsChecked == true && !selected.Contains(key)) selected.Add(key);
                if (box.IsChecked != true && selected.Any(other => other != key && settings.DomainOrder.Contains(other))) selected.Remove(key);
                settings.HomeCategories = selected;
                Refresh();
            };
            choices.Children.Add(box);
        }
        void Changed(SettingsDomain domain, string key)
        {
            if (key == "homeCategories") group.DispatcherQueue.TryEnqueue(Refresh);
        }
        group.Loaded += (_, _) => { settings.Changed += Changed; Refresh(); };
        group.Unloaded += (_, _) => settings.Changed -= Changed;
        return group;
    }

    public static FrameworkElement CreateSettingsView(MainWindow hostWindow)
    {
        var c = ParkTheme.Current;
        var motion = new Windows.UI.ViewManagement.UISettings();
        var body = new StackPanel
        {
            MaxWidth = 760,
            Spacing = 22,
            Padding = new Thickness(24, 20, 24, 48),
            HorizontalAlignment = HorizontalAlignment.Stretch,
        };

        var contents = new MenuFlyout();
        var sectionEntries = new List<(string Label, FrameworkElement Target)>();
        void AddSection(string title, FrameworkElement target)
        {
            body.Children.Add(target);
            var label = L.Tr(title);
            sectionEntries.Add((label, target));
            var entry = new MenuFlyoutItem { Text = label };
            entry.Click += (_, _) => target.StartBringIntoView(new BringIntoViewOptions
            {
                VerticalAlignmentRatio = 0,
                AnimationDesired = motion.AnimationsEnabled,
            });
            contents.Items.Add(entry);
        }

        // 1. Appearance & Accent Colors
        var themeCombo = new ComboBox { MinWidth = 180 };
        var themeOpts = new (string Key, string Label)[]
        {
            ("dark", L.Tr("暗色")),
            ("light", L.Tr("亮色")),
            ("system", L.Tr("跟随系统")),
        };
        foreach (var t in themeOpts) themeCombo.Items.Add(new ComboBoxItem { Content = t.Label, Tag = t.Key });
        themeCombo.SelectedIndex = Math.Max(0, Array.FindIndex(themeOpts, x => x.Key == AppSettings.Instance.ThemeMode));
        themeCombo.SelectionChanged += (_, _) =>
        {
            if (themeCombo.SelectedItem is ComboBoxItem ci && ci.Tag is string k)
                AppSettings.Instance.ThemeMode = k;
        };

        var langCombo = new ComboBox { MinWidth = 180 };
        foreach (var l in PublicContract.Languages)
            langCombo.Items.Add(new ComboBoxItem { Content = l.Name, Tag = l.Id });
        var curLoc = L.CurrentLocale;
        var locIdx = PublicContract.Languages.Select((l, i) => (l, i)).FirstOrDefault(x => x.l.Id == curLoc).i;
        langCombo.SelectedIndex = locIdx;
        langCombo.SelectionChanged += (_, _) =>
        {
            if (langCombo.SelectedItem is ComboBoxItem ci && ci.Tag is string lid && lid != L.CurrentLocale)
                AppSettings.Instance.Language = lid;
        };

        var accentDots = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 10 };
        foreach (var (argb, labelKey) in AppSettings.PresetAccents)
        {
            var capturedArgb = argb;
            var swatchColor = ParkTheme.Hex(argb & 0xFFFFFF);
            var dotBtn = new Button
            {
                Width = 36,
                Height = 36,
                Padding = new Thickness(0),
                CornerRadius = new CornerRadius(18),
                Background = ParkTheme.Brush(swatchColor),
                Tag = argb,
            };
            ToolTipService.SetToolTip(dotBtn, L.Tr(labelKey));
            dotBtn.Click += (_, _) =>
            {
                AppSettings.Instance.UseSystemAccent = false;
                AppSettings.Instance.SeedColor = capturedArgb;
            };
            accentDots.Children.Add(dotBtn);
        }

        var sysAccentSwitch = new ToggleSwitch
        {
            IsOn = AppSettings.Instance.UseSystemAccent,
            OnContent = string.Empty,
            OffContent = string.Empty,
        };
        sysAccentSwitch.Toggled += (_, _) => AppSettings.Instance.UseSystemAccent = sysAccentSwitch.IsOn;

        var scaleCombo = new ComboBox { MinWidth = 110 };
        for (int percent = 75; percent <= 200; percent += 5)
            scaleCombo.Items.Add($"{percent}%");
        scaleCombo.SelectionChanged += (_, _) =>
        {
            if (scaleCombo.SelectedIndex < 0) return;
            var percent = 75 + scaleCombo.SelectedIndex * 5;
            if (percent != AppSettings.Instance.DesktopScale) AppSettings.Instance.DesktopScale = percent;
        };

        void RefreshAppearanceControls()
        {
            var settings = AppSettings.Instance;
            themeCombo.SelectedIndex = Math.Max(0, Array.FindIndex(themeOpts, option => option.Key == settings.ThemeMode));
            scaleCombo.SelectedItem = $"{settings.DesktopScale}%";
            sysAccentSwitch.IsOn = settings.UseSystemAccent;
            foreach (var button in accentDots.Children.OfType<Button>())
            {
                var selected = !settings.UseSystemAccent && Equals(button.Tag, settings.SeedColor);
                button.BorderBrush = selected ? c.OnSurface : c.OutlineVariant;
                button.BorderThickness = new Thickness(selected ? 2.5 : 1);
            }
        }
        void OnAppearanceChanged(SettingsDomain domain, string key)
        {
            if (key is "themeMode" or "seedColor" or "useSystemAccent" or "desktopScale")
                body.DispatcherQueue.TryEnqueue(RefreshAppearanceControls);
        }
        body.Loaded += (_, _) =>
        {
            AppSettings.Instance.Changed += OnAppearanceChanged;
            RefreshAppearanceControls();
        };
        body.Unloaded += (_, _) => AppSettings.Instance.Changed -= OnAppearanceChanged;

        var displaySettings = ParkKit.TonalButton(L.Tr("Windows 显示设置"));
        var displayError = new TextBlock { Visibility = Visibility.Collapsed, Text = L.Tr("操作失败，请重试") };
        displaySettings.Click += async (_, _) =>
        {
            displaySettings.IsEnabled = false;
            try
            {
                var opened = await Launcher.LaunchUriAsync(new Uri("ms-settings:display-advanced"));
                displayError.Visibility = opened ? Visibility.Collapsed : Visibility.Visible;
            }
            catch (Exception)
            {
                displayError.Visibility = Visibility.Visible;
            }
            finally { displaySettings.IsEnabled = true; }
        };
        var displayControls = new StackPanel { Spacing = 4 };
        displayControls.Children.Add(displaySettings);
        displayControls.Children.Add(displayError);
        AddSection("外观", ParkKit.RowGroupCard(L.Tr("主题"),
        [
            MakeSettingRow(L.Tr("主题"), themeCombo),
            MakeSettingRow(L.Tr("界面语言"), langCombo),
            MakeSettingRow(L.Tr("界面缩放"), scaleCombo),
            MakeSettingRow(L.Tr("强调色"), accentDots),
            MakeSettingRow(L.Tr("跟随 Windows 系统强调色"), sysAccentSwitch),
            MakeSettingRow(L.Tr("屏幕刷新率"), displayControls),
        ]));

        body.Children.Add(DiscoveryInterests());
        AddDisplayAndReadingSettings(body, AddSection);
        var translateSearch = new ToggleSwitch { IsOn = AppSettings.Instance.AutoTranslateSearch, OnContent = "", OffContent = "" };
        translateSearch.Toggled += (_, _) => AppSettings.Instance.AutoTranslateSearch = translateSearch.IsOn;
        var autoTranslate = new ToggleSwitch { IsOn = AppSettings.Instance.AutoTranslateContent, OnContent = "", OffContent = "" };
        autoTranslate.Toggled += (_, _) => AppSettings.Instance.AutoTranslateContent = autoTranslate.IsOn;
        AddSection("搜索与翻译", ParkKit.RowGroupCard(L.Tr("内容翻译"),
        [
            MakeSettingRow(L.Tr("自动翻译搜索关键词"), translateSearch),
            new TextBlock { Text = L.Tr("按站点语言补充译词，无痕模式下暂停"), TextWrapping = TextWrapping.Wrap },
            MakeSettingRow(L.Tr("自动翻译可见内容"), autoTranslate),
            new TextBlock { Text = L.Tr("内置翻译会将所选标题、简介、标签、评论、正文、字幕、弹幕及搜索词发送至 Google 翻译。若遇限流或连接故障，相关文字会发送至微软翻译。命中当前语言词包的内容、账号凭据、Cookie 和阅读记录不会发送。"), TextWrapping = TextWrapping.Wrap }
        ]));

        var dictionaries = new Expander { Header = L.Tr("翻译包管理"), HorizontalAlignment = HorizontalAlignment.Stretch };
        dictionaries.Expanding += (_,_) => dictionaries.Content = new DictionarySettings();
        dictionaries.Collapsed += (_,_) => dictionaries.Content = null;
        body.Children.Add(dictionaries);
        var configure = ParkKit.TonalButton(L.Tr("AI 服务设置"));
        var modelError = new TextBlock { TextWrapping = TextWrapping.Wrap, Visibility = Visibility.Collapsed };
        configure.Click += async (_, _) =>
        {
            modelError.Visibility = Visibility.Collapsed;
            try { await TavernSessionView.ConfigureModelAsync(configure.XamlRoot, CancellationToken.None); }
            catch (Exception) { modelError.Text = L.Tr("保存失败，请重试"); modelError.Visibility = Visibility.Visible; }
        };
        AddSection("AI 服务设置", ParkKit.RowGroupCard(L.Tr("酒馆"), [configure, modelError]));

        // Network and subscriptions
        var proxyField = new TextBox { Header = L.Tr("HTTP 代理"), PlaceholderText = "192.168.1.1:8080",
            Text = HttpProxy.SavedAddress(), IsSpellCheckEnabled = false };
        var proxyNote = new TextBlock { TextWrapping = TextWrapping.Wrap,
            Text = L.Tr("填写主机:端口，留空跟随系统。重启应用后生效。") };
        var saveProxy = ParkKit.TonalButton(L.Tr("保存"));
        proxyField.TextChanged += (_, _) => proxyNote.Text = L.Tr("填写主机:端口，留空跟随系统。重启应用后生效。");
        saveProxy.Click += async (_, _) =>
        {
            var address = proxyField.Text.Trim();
            if (address.Length > 0 && HttpProxy.Parse(address) is null)
            {
                proxyNote.Text = L.Tr("代理地址格式无效，请填写主机:端口");
                return;
            }
            saveProxy.IsEnabled = proxyField.IsEnabled = false;
            try
            {
                await HttpProxy.SaveAddressAsync(address);
                proxyField.Text = address;
                proxyNote.Text = L.Tr("已保存。重启应用后生效。");
            }
            catch (Exception) { proxyNote.Text = L.Tr("保存失败，请重试"); }
            finally { saveProxy.IsEnabled = proxyField.IsEnabled = true; }
        };
        var doh = new TextBox { Header = L.Tr("自定义 DoH"), PlaceholderText = "https://dns.google/dns-query",
            Text = HttpProxy.SavedDoh(), IsSpellCheckEnabled = false };
        var dohNote = new TextBlock { TextWrapping = TextWrapping.Wrap,
            Text = L.Tr("优先通过此服务解析站点和媒体域名，失败时不回退。留空恢复默认。") };
        var saveDoh = ParkKit.TonalButton(L.Tr("保存"));
        saveDoh.Click += async (_, _) =>
        {
            var endpoint = doh.Text.Trim();
            if (!Park.Native.Bindings.ParkFfiMethods.ValidSiteDoh(endpoint))
            {
                dohNote.Text = L.Tr("请输入有效的公网 HTTPS DoH 地址");
                return;
            }
            saveDoh.IsEnabled = doh.IsEnabled = false;
            try
            {
                await HttpProxy.SaveDohAsync(endpoint);
                dohNote.Text = L.Tr("已保存。重启应用后生效。");
            }
            catch (Exception) { dohNote.Text = L.Tr("保存失败，请重试"); }
            finally { saveDoh.IsEnabled = doh.IsEnabled = true; }
        };
        var dnsFallback = new ToggleSwitch { IsOn = AppSettings.Instance.SiteDnsFallback,
            Header = L.Tr("备用 DNS"), OnContent = string.Empty, OffContent = string.Empty };
        dnsFallback.IsEnabled = !HttpProxy.CustomDoh;
        dnsFallback.Toggled += (_, _) => AppSettings.Instance.SiteDnsFallback = dnsFallback.IsOn;
        var saving = new ComboBox();
        var levels = new[] { "off", "standard", "super" };
        foreach (var label in new[] { "关", "普通省流", "超级省流" }) saving.Items.Add(L.Tr(label));
        saving.SelectedIndex = Math.Max(0, Array.IndexOf(levels, AppSettings.Instance.DataSavingLevel));
        saving.SelectionChanged += (_, _) => { if (saving.SelectedIndex >= 0) AppSettings.Instance.DataSavingLevel = levels[saving.SelectedIndex]; };
        var backgroundVoice = new ToggleSwitch { Header = L.Tr("后台播放"),
            IsOn = AppSettings.Instance.VoiceBackgroundPlayback };
        backgroundVoice.Toggled += (_, _) => AppSettings.Instance.VoiceBackgroundPlayback = backgroundVoice.IsOn;
        AddSection("音声", ParkKit.RowGroupCard(L.Tr("音声"), [backgroundVoice]));
        var prefsForUpdates = AppSettings.Instance;
        var periods = new[] { 0, 6, 12, 24, 48, 72, 168, prefsForUpdates.LibraryUpdateHours }.Distinct().Order().ToArray();
        var period = new ComboBox
        {
            Header = L.Tr("自动检查"),
            ItemsSource = periods.Select(hours => hours == 0 ? L.Tr("不自动检查更新") :
                L.Tr("每 {hours} 小时", new Dictionary<string, object?> { ["hours"] = hours })).ToArray(),
            SelectedIndex = Array.IndexOf(periods, prefsForUpdates.LibraryUpdateHours)
        };
        period.SelectionChanged += (_, _) =>
        {
            if (period.SelectedIndex >= 0) prefsForUpdates.LibraryUpdateHours = periods[period.SelectedIndex];
        };
        var autoDownload = new ToggleSwitch { Header = L.Tr("自动下载新章节"), IsOn = prefsForUpdates.AutoDownloadNew };
        autoDownload.Toggled += (_, _) => prefsForUpdates.AutoDownloadNew = autoDownload.IsOn;
        AddSection("书库更新", ParkKit.RowGroupCard(L.Tr("书库更新"), [period, autoDownload]));
        var subscriptionChecks = new ToggleSwitch { IsOn = AppSettings.Instance.SubscriptionUpdateHours > 0,
            Header = L.Tr("自动检查订阅更新"), OnContent = string.Empty, OffContent = string.Empty };
        subscriptionChecks.Toggled += (_, _) => AppSettings.Instance.SubscriptionUpdateHours = subscriptionChecks.IsOn ? 6 : 0;
        var subscriptionNotifications = new ToggleSwitch { IsOn = AppSettings.Instance.SubscriptionNotifications,
            Header = L.Tr("订阅系统通知"), OnContent = string.Empty, OffContent = string.Empty };
        subscriptionNotifications.Toggled += (_, _) => AppSettings.Instance.SubscriptionNotifications = subscriptionNotifications.IsOn;
        var subscriptionPreview = new ToggleSwitch { IsOn = AppSettings.Instance.SubscriptionNotificationPreview,
            Header = L.Tr("通知显示预览"), IsEnabled = subscriptionNotifications.IsOn,
            OnContent = string.Empty, OffContent = string.Empty };
        subscriptionNotifications.Toggled += (_, _) => subscriptionPreview.IsEnabled = subscriptionNotifications.IsOn;
        subscriptionPreview.Toggled += (_, _) => AppSettings.Instance.SubscriptionNotificationPreview = subscriptionPreview.IsOn;
        var subscriptions = ParkKit.TonalButton(L.Tr("订阅与通知设置"), onClick: hostWindow.OpenSubscriptionSettings);
        AddSection("网络", ParkKit.RowGroupCard(L.Tr("网络"),
        [
            proxyField, proxyNote, saveProxy,
            doh, dohNote, saveDoh,
            dnsFallback,
            new TextBlock { Text = L.Tr("原生请求解析失败时，通过 HTTPS 将站点或媒体域名发送给 Google。"),
                TextWrapping = TextWrapping.Wrap },
            MakeSettingRow(L.Tr("省流量模式"), saving),
        ]));
        AddSection("订阅与通知", ParkKit.RowGroupCard(L.Tr("订阅与通知"),
        [
            subscriptionChecks,
            subscriptionNotifications,
            subscriptionPreview,
            subscriptions,
        ]));

        // 3. Content Blocklist Editor
        var blockInput = new TextBox
        {
            Text = string.Join(", ", AppSettings.Instance.BlockedTags),
            PlaceholderText = "ntr, female:*, title:regex:...",
            AcceptsReturn = false,
            Width = 340,
        };
        blockInput.LostFocus += (_, _) =>
        {
            var items = blockInput.Text.Split([',', '，', '\n'], StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries);
            AppSettings.Instance.BlockedTags = items;
        };
        var identities = new StackPanel { Spacing = 6 };
        void LoadIdentities()
        {
            identities.Children.Clear();
            foreach (bool authors in new[] { false, true })
            foreach (var (id, value) in AppSettings.Instance.BlockedIdentities(authors))
            {
                var name = authors && value is System.Text.Json.Nodes.JsonObject rule ? rule["name"]?.ToString() : value?.ToString();
                var remove = new Button { Content = L.Tr("取消屏蔽") };
                remove.Click += async (_, _) =>
                {
                    remove.IsEnabled = false;
                    try { await AppSettings.Instance.UnblockIdentityAsync(authors, id); LoadIdentities(); }
                    catch { remove.IsEnabled = true; await new ContentDialog { XamlRoot = remove.XamlRoot, Content = L.Tr("保存失败，请重试"), CloseButtonText = L.Tr("确定") }.ShowAsync(); }
                };
                identities.Children.Add(MakeSettingRow((name ?? id) + " · " + id, remove));
            }
        }
        LoadIdentities();
        AddSection("内容过滤", ParkKit.RowGroupCard(L.Tr("内容过滤"),
        [
            MakeSettingRow(L.Tr("屏蔽标签与规则"), blockInput),
            PresetRules.Create(),
            identities,
        ]));

        // 4. Privacy, Hardware Anti-Capture & Windows Hello AppLock
        var incognitoSwitch = new ToggleSwitch { IsOn = AppSettings.Instance.Incognito, OnContent = string.Empty, OffContent = string.Empty };
        incognitoSwitch.Toggled += (_, _) =>
        {
            if (AppSettings.Instance.Incognito != incognitoSwitch.IsOn)
                AppSettings.Instance.Incognito = incognitoSwitch.IsOn;
        };
        void RefreshIncognito() => incognitoSwitch.DispatcherQueue.TryEnqueue(() =>
            incognitoSwitch.IsOn = AppSettings.Instance.Incognito);
        incognitoSwitch.Loaded += (_, _) =>
        {
            AppSettings.Instance.HistoryPrivacyChanged += RefreshIncognito;
            RefreshIncognito();
        };
        incognitoSwitch.Unloaded += (_, _) => AppSettings.Instance.HistoryPrivacyChanged -= RefreshIncognito;
        var onlineSuggestionsSwitch = new ToggleSwitch { IsOn = AppSettings.Instance.OnlineSearchSuggestions, OnContent = string.Empty, OffContent = string.Empty };
        onlineSuggestionsSwitch.Toggled += (_, _) => AppSettings.Instance.OnlineSearchSuggestions = onlineSuggestionsSwitch.IsOn;

        var secureSwitch = new ToggleSwitch { IsOn = AppSettings.Instance.SecureScreen, OnContent = string.Empty, OffContent = string.Empty };
        secureSwitch.Toggled += (_, _) => AppSettings.Instance.SecureScreen = secureSwitch.IsOn;

        var blurSwitch = new ToggleSwitch { IsOn = AppSettings.Instance.BlurCovers, OnContent = string.Empty, OffContent = string.Empty };
        blurSwitch.Toggled += (_, _) => AppSettings.Instance.BlurCovers = blurSwitch.IsOn;

        var lockSwitch = new ToggleSwitch { IsOn = AppSettings.Instance.AppLock, OnContent = string.Empty, OffContent = string.Empty };
        var delay = new ComboBox();
        var delayTitle = L.Tr("离开多久后重新锁定");
        Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(delay, delayTitle);
        foreach (var (seconds, label) in new[] { (0, "立即"), (60, "1 分钟"), (300, "5 分钟"), (900, "15 分钟") })
            delay.Items.Add(new ComboBoxItem { Tag = seconds, Content = L.Tr(label) });
        var delayRow = MakeSettingRow(delayTitle, delay);
        var lockFeedback = new TextBlock { TextWrapping = TextWrapping.Wrap, Visibility = Visibility.Collapsed };
        Microsoft.UI.Xaml.Automation.AutomationProperties.SetLiveSetting(lockFeedback, Microsoft.UI.Xaml.Automation.Peers.AutomationLiveSetting.Polite);
        var lockGroup = new StackPanel { Spacing = 12, Children = { MakeSettingRow(L.Tr("Windows Hello 应用锁"), lockSwitch), lockFeedback, delayRow } };
        void RefreshLockControls()
        {
            var settings = AppSettings.Instance;
            lockSwitch.IsOn = settings.AppLock;
            delayRow.Visibility = settings.AppLock ? Visibility.Visible : Visibility.Collapsed;
            var chosen = delay.Items.OfType<ComboBoxItem>().FirstOrDefault(item => Equals(item.Tag, settings.AppLockAfter));
            if (chosen == null)
            {
                chosen = new ComboBoxItem { Tag = settings.AppLockAfter, Content = L.Tr("{seconds}秒", new Dictionary<string, object?> { ["seconds"] = settings.AppLockAfter }) };
                delay.Items.Add(chosen);
            }
            delay.SelectedItem = chosen;
        }
        delay.SelectionChanged += (_, _) =>
        {
            if (AppSettings.Instance.AppLock && delay.SelectedItem is ComboBoxItem { Tag: int seconds } && seconds != AppSettings.Instance.AppLockAfter)
                AppSettings.Instance.AppLockAfter = seconds;
        };
        void OnLockSettingChanged(SettingsDomain domain, string key)
        {
            if (key is "appLock" or "appLockAfter") body.DispatcherQueue.TryEnqueue(RefreshLockControls);
        }
        lockGroup.Loaded += (_, _) => { AppSettings.Instance.Changed += OnLockSettingChanged; RefreshLockControls(); };
        lockGroup.Unloaded += (_, _) => AppSettings.Instance.Changed -= OnLockSettingChanged;
        RefreshLockControls();
        lockSwitch.Toggled += async (_, _) =>
        {
            if (lockSwitch.IsOn && !AppSettings.Instance.AppLock)
            {
                lockFeedback.Visibility = Visibility.Collapsed;
                lockSwitch.IsEnabled = false;
                try
                {
                    if (!await NativeWindowHelper.IsWindowsHelloAvailableAsync())
                    {
                        lockFeedback.Text = L.Tr("设备没有设置锁屏或生物识别，无法开启");
                        lockFeedback.Visibility = Visibility.Visible;
                    }
                    else if (await NativeWindowHelper.AuthenticateWindowsHelloAsync(hostWindow, L.Tr("验证身份以开启应用锁")))
                        AppSettings.Instance.AppLock = true;
                }
                finally
                {
                    lockSwitch.IsEnabled = true;
                    RefreshLockControls();
                }
            }
            else if (!lockSwitch.IsOn && AppSettings.Instance.AppLock)
            {
                AppSettings.Instance.AppLock = false;
            }
        };

        AddSection("隐私与安全", ParkKit.RowGroupCard(L.Tr("隐私与安全"),
        [
            MakeSettingRow(L.Tr("无痕模式"), incognitoSwitch),
            MakeSettingRow(L.Tr("在线搜索联想"), onlineSuggestionsSwitch),
            SearchSuggestions.ExclusionControl(),
            MakeSettingRow(L.Tr("防截屏"), secureSwitch),
            MakeSettingRow(L.Tr("模糊封面"), blurSwitch),
            lockGroup,
        ]));

        var permissions = new StackPanel { Spacing = 8 };
        var permissionCard = ParkKit.RowGroupCard(L.Tr("回复解锁并获取链接"), [permissions], L.Tr("这个站点不再询问"));
        foreach (var source in AppSettings.Instance.GameReplyPermissions)
        {
            var revoke = ParkKit.TonalButton(L.Tr("撤销"));
            var row = MakeSettingRow(source, revoke);
            revoke.Click += (_, _) =>
            {
                AppSettings.Instance.RevokeGameReply(source);
                permissions.Children.Remove(row);
                if (permissions.Children.Count == 0) body.Children.Remove(permissionCard);
            };
            permissions.Children.Add(row);
        }
        if (permissions.Children.Count > 0) body.Children.Add(permissionCard);

        // 5. Cross-Platform .parkbak Backup & Restore (Android <-> Windows bidirectional)
        AddSection("存储", StorageSettings.Create());
        var includeCredsCheck = new CheckBox { Content = L.Tr("包含站点登录与确认状态") };
        var backupCatalog=new LocalBackupCatalog(hostWindow);
        bool exporting=false,picking=false;
        var bookCheck=new CheckBox {Content=L.Tr("书库"),IsChecked=true};
        var appCheck=new CheckBox {Content=L.Tr("应用设置"),IsChecked=true};
        var sourceCheck=new CheckBox {Content=L.Tr("站点列表与站点设置"),IsChecked=true};
        var encrypted = new CheckBox { Content = L.Tr("密码加密"), IsChecked = true };
        var exportKey = new PasswordBox { Header = L.Tr("备份密码") };
        var confirmKey = new PasswordBox { Header = L.Tr("确认备份密码") };
        var warning = new TextBlock { Text = L.Tr("未加密的备份可被他人直接读取。"),
            TextWrapping = TextWrapping.Wrap, Visibility = Visibility.Collapsed };
        var keepPassword = new TextBlock { Text = L.Tr("请妥善保管密码，遗失后无法恢复备份。"), TextWrapping = TextWrapping.Wrap };
        var credentialNote = new TextBlock { Text = L.Tr("包括 Cookie、令牌、私有数据和敏感请求头。部分站点可能需要重新验证。"),
            TextWrapping = TextWrapping.Wrap, Visibility = Visibility.Collapsed };
        includeCredsCheck.Checked += (_, _) => { credentialNote.Visibility = Visibility.Visible; encrypted.IsChecked = true; encrypted.IsEnabled = false; };
        includeCredsCheck.Unchecked += (_, _) => { credentialNote.Visibility = Visibility.Collapsed; encrypted.IsEnabled = true; };
        encrypted.Checked += (_, _) => {
            keepPassword.Visibility = exportKey.Visibility = confirmKey.Visibility = Visibility.Visible;
            warning.Visibility = Visibility.Collapsed;
        };
        encrypted.Unchecked += (_, _) => {
            exportKey.Password = confirmKey.Password = "";
            keepPassword.Visibility = exportKey.Visibility = confirmKey.Visibility = Visibility.Collapsed;
            warning.Visibility = Visibility.Visible;
        };
        var backupFeedback = new TextBlock { FontSize = 12.5, Foreground = c.Primary, TextWrapping = TextWrapping.Wrap };

        var exportBtn = ParkKit.PrimaryButton(L.Tr("导出 .parkbak 备份"), "\uEDE1", async () =>
        {
            if(exporting)return;
            exporting=true;
            try
            {
                bool protect = encrypted.IsChecked == true || includeCredsCheck.IsChecked == true;
                if (protect && (exportKey.Password.Length == 0 || exportKey.Password != confirmKey.Password))
                {
                    backupFeedback.Text = exportKey.Password.Length == 0 ? L.Tr("请输入密码") : L.Tr("两次输入的密码不一致");
                    return;
                }
                var path = await AppHost.Instance.Backups.WriteToDirectoryAsync(
                    AppPaths.BackupsDir,
                    new BackupOptions(bookCheck.IsChecked==true,appCheck.IsChecked==true,sourceCheck.IsChecked==true,
                        sourceCheck.IsChecked==true&&includeCredsCheck.IsChecked==true),
                    protect ? exportKey.Password : null);
                includeCredsCheck.IsChecked=false;
                exportKey.Password = confirmKey.Password = "";
                encrypted.IsChecked = true;
                backupFeedback.Text = L.Tr("备份已导出至：{path}", new Dictionary<string, object?> { ["path"] = path });
                await backupCatalog.Refresh();
            }
            catch (Exception){backupFeedback.Text=L.Tr("导出失败，请重试");}
            finally {exporting=false;}
        });

        void RefreshScope(){
            includeCredsCheck.IsEnabled=sourceCheck.IsChecked==true;
            if(!includeCredsCheck.IsEnabled)includeCredsCheck.IsChecked=false;
            exportBtn.IsEnabled=bookCheck.IsChecked==true||appCheck.IsChecked==true||sourceCheck.IsChecked==true;
        }
        foreach(var option in new[]{bookCheck,appCheck,sourceCheck,includeCredsCheck}){
            option.Checked+=(_,_)=>RefreshScope();option.Unchecked+=(_,_)=>RefreshScope();
        }
        var importBtn = ParkKit.TonalButton(L.Tr("导入并合并 .parkbak 备份"), "\uE8E5", onClick: async () =>
        {
            if(picking)return;
            picking=true;
            try
            {
                var picker = new FileOpenPicker();
                InitializeWithWindow.Initialize(picker, NativeWindowHelper.GetHwnd(hostWindow));
                picker.FileTypeFilter.Add(".parkbak");
                var file = await picker.PickSingleFileAsync();
                if (file is null) return;
                var restore = await LocalBackupCatalog.ConfirmRestore(backupFeedback.XamlRoot,file.Name);
                if (!restore.Accepted) return;
                await AppHost.Instance.Backups.RestoreAsync(file.Path, restore.Password);
                backupFeedback.Text = L.Tr("恢复完成");
            }
            catch(Park.Native.Bindings.StorageException.InvalidBackup){backupFeedback.Text=L.Tr("密码或本机密钥不匹配，或备份文件无效。");}
            catch(Exception){backupFeedback.Text=L.Tr("操作失败，请重试");}
            finally{picking=false;}
        });

        var backupRow = new StackPanel { Spacing = 10 };
        backupRow.Children.Add(new TextBlock{Text=L.Tr("备份内容")});
        backupRow.Children.Add(bookCheck);backupRow.Children.Add(appCheck);backupRow.Children.Add(sourceCheck);
        backupRow.Children.Add(includeCredsCheck);
        backupRow.Children.Add(credentialNote);
        backupRow.Children.Add(encrypted);
        backupRow.Children.Add(keepPassword);
        backupRow.Children.Add(warning);
        backupRow.Children.Add(exportKey);
        backupRow.Children.Add(confirmKey);
        var backupBtns = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 10 };
        backupBtns.Children.Add(exportBtn);
        backupBtns.Children.Add(importBtn);
        backupRow.Children.Add(backupBtns);
        backupRow.Children.Add(backupFeedback);
        backupRow.Children.Add(backupCatalog);
        var intervals=new (int Value,string Label)[]{(0,L.Tr("关")),(12,L.Tr("每 12 小时")),(24,L.Tr("每天")),(72,L.Tr("每 3 天")),(168,L.Tr("每周"))};
        var frequency=new ComboBox {Header=L.Tr("自动备份")};
        foreach(var entry in intervals)frequency.Items.Add(new ComboBoxItem{Content=entry.Label,Tag=entry.Value});
        if(!intervals.Any(x=>x.Value==AppSettings.Instance.AutoBackupHours))
            frequency.Items.Add(new ComboBoxItem{Content=TimeSpan.FromHours(AppSettings.Instance.AutoBackupHours).ToString("g"),Tag=AppSettings.Instance.AutoBackupHours});
        frequency.SelectedItem=frequency.Items.OfType<ComboBoxItem>().First(x=>(int)x.Tag==AppSettings.Instance.AutoBackupHours);
        frequency.SelectionChanged+=(_,_)=>{if(frequency.SelectedItem is ComboBoxItem choice)AppSettings.Instance.AutoBackupHours=(int)choice.Tag;};
        var keep=new ComboBox {Header=L.Tr("保留份数"),ItemsSource=new[]{1,2,3,5,10,AppSettings.Instance.AutoBackupKeep}.Distinct().Order().ToArray(),SelectedItem=AppSettings.Instance.AutoBackupKeep};
        keep.SelectionChanged+=(_,_)=>{if(keep.SelectedItem is int count)AppSettings.Instance.AutoBackupKeep=count;};
        backupRow.Children.Add(frequency);backupRow.Children.Add(keep);
        backupRow.Children.Add(new TextBlock{Text=L.Tr("仅清理自动备份，手工备份保留"),TextWrapping=TextWrapping.Wrap});
        backupRow.Children.Add(new TextBlock{Text=L.Tr("打开应用或回到前台时检查备份间隔；应用关闭时不会执行后台定时备份"),TextWrapping=TextWrapping.Wrap});
        if(AppHost.Instance.Backups.LastAutomaticFailed)backupFeedback.Text=L.Tr("导出失败，请重试");

        AddSection("备份", ParkKit.RowGroupCard(".parkbak (Android ⇄ Windows)", [backupRow]));

        // 6. Sanitized Diagnostics Log Viewer
        var redactedCheck = new CheckBox { Content = L.Tr("脱敏模式"), IsChecked = AppSettings.Instance.RedactDiagnosticLog };
        var logBox = new TextBox
        {
            IsReadOnly = true,
            AcceptsReturn = true,
            TextWrapping = TextWrapping.NoWrap,
            FontFamily = ParkTheme.MonoFont,
            FontSize = 11.5,
            Height = 180,
        };

        void RefreshLogs()
        {
            var involved = AppLog.Instance.Snapshot().Select(r => r.Fields.GetValueOrDefault("site")).ToHashSet(StringComparer.Ordinal);
            var versions = AppHost.Instance.Sources.AllSources.Where(s => involved.Contains(s.Key)).ToDictionary(s => s.Key, s => s.Manifest.Version);
            logBox.Text = AppLog.Instance.ExportReport(
                redacted: redactedCheck.IsChecked == true,
                pluginVersions: versions);
        }
        var logStatus = new TextBlock { TextWrapping = TextWrapping.Wrap };
        var log = AppLog.Instance;
        if (log.StartupDebugNotice) { logStatus.Text = L.Tr("已开启 debug 模式"); log.StartupDebugNotice = false; }
        async void ChangeRedaction(object sender, RoutedEventArgs args)
        {
            AppSettings.Instance.RedactDiagnosticLog = redactedCheck.IsChecked == true;
            RefreshLogs();
            try { await AppSettings.Instance.FlushAsync(); }
            catch (Exception) { logStatus.Text = L.Tr("保存失败，请重试"); }
        }
        redactedCheck.Checked += ChangeRedaction;
        redactedCheck.Unchecked += ChangeRedaction;
        Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(logBox, L.Tr("运行日志"));
        var debugMode = new ComboBox { Header = L.Tr("debug 日志") };
        foreach (var label in new[] { "关", "仅本次开启", "仅下次开启" }) debugMode.Items.Add(L.Tr(label));
        debugMode.SelectedIndex = log.DebugScheduled ? 2 : log.DebugEnabled ? 1 : 0;
        var retained = new CheckBox { Content = L.Tr("长效日志"), IsChecked = log.PersistentMode };
        async Task ChangeJournalAsync(Func<Task> change)
        {
            debugMode.IsEnabled = retained.IsEnabled = false;
            try { await change(); logStatus.Text = ""; RefreshLogs(); }
            catch (Exception) { logStatus.Text = L.Tr("保存失败，请重试"); }
            finally {
                debugMode.SelectedIndex = log.DebugScheduled ? 2 : log.DebugEnabled ? 1 : 0;
                retained.IsChecked = log.PersistentMode;
                debugMode.IsEnabled = retained.IsEnabled = true;
            }
        }
        debugMode.SelectionChanged += async (_, _) =>
        {
            if (debugMode.IsEnabled) await ChangeJournalAsync(() => log.SetDebugModeAsync(debugMode.SelectedIndex == 1, debugMode.SelectedIndex == 2));
        };
        retained.Click += async (_, _) => await ChangeJournalAsync(() => log.SetPersistentAsync(retained.IsChecked == true));
        var refreshLog = new Button { Content = L.Tr("刷新") };
        refreshLog.Click += (_, _) => RefreshLogs();
        var exportLog = new Button { Content = L.Tr("导出诊断日志") };
        exportLog.Click += async (_, _) =>
        {
            var report = logBox.Text;
            exportLog.IsEnabled = false;
            try {
                var picker = new FileSavePicker { SuggestedFileName = "hentaipark_log" };
                InitializeWithWindow.Initialize(picker, NativeWindowHelper.GetHwnd(hostWindow));
                picker.FileTypeChoices.Add(L.Tr("运行日志"), [".txt"]);
                var file = await picker.PickSaveFileAsync();
                if (file is null) return;
                using var transaction = await file.OpenTransactedWriteAsync();
                using var output = transaction.Stream.AsStreamForWrite();
                output.SetLength(0);
                await output.WriteAsync(System.Text.Encoding.UTF8.GetBytes(report));
                await output.FlushAsync();
                await transaction.CommitAsync();
            } catch (Exception) { logStatus.Text = L.Tr("日志导出失败"); }
            finally { exportLog.IsEnabled = true; }
        };

        var copyLogBtn = ParkKit.TonalButton(L.Tr("复制"), "\uE8C8", onClick: () =>
        {
            var dp = new DataPackage();
            dp.SetText(logBox.SelectionLength > 0 ? logBox.SelectedText : logBox.Text);
            Clipboard.SetContent(dp);
        });

        var diagHeader = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 12 };
        diagHeader.Children.Add(refreshLog);
        diagHeader.Children.Add(exportLog);
        diagHeader.Children.Add(copyLogBtn);

        var licenses = new Button { Content = L.Tr("开源许可证") };
        licenses.Click += async (_, _) =>
        {
            var assembly = typeof(LibraryAndSettingsViews).Assembly;
            const string prefix = "Park.Licenses.";
            var names = assembly.GetManifestResourceNames()
                .Where(name => name.StartsWith(prefix, StringComparison.Ordinal))
                .OrderBy(name => name == prefix + "LICENSE" ? 0 : 1)
                .ThenBy(name => name, StringComparer.Ordinal)
                .ToArray();
            var choice = new ComboBox { HorizontalAlignment = HorizontalAlignment.Stretch };
            var text = new TextBox
            {
                IsReadOnly = true, AcceptsReturn = true, TextWrapping = TextWrapping.Wrap,
                Height = Math.Clamp(licenses.XamlRoot.Size.Height * 0.4, 100, 360),
            };
            foreach (var name in names)
            {
                var file = name[prefix.Length..];
                choice.Items.Add(file == "LICENSE" ? "HentaiPark · AGPL-3.0-only" : file);
            }
            Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(choice, L.Tr("开源许可证"));
            choice.SelectionChanged += (_, _) =>
            {
                if (choice.SelectedIndex < 0) return;
                using var stream = assembly.GetManifestResourceStream(names[choice.SelectedIndex]);
                if (stream == null) { text.Text = L.Tr("加载失败"); return; }
                using var reader = new System.IO.StreamReader(stream);
                text.Text = reader.ReadToEnd();
                text.Select(0, 0);
            };
            choice.SelectedIndex = 0;
            var content = new StackPanel { Spacing = 12 };
            content.Children.Add(choice);
            content.Children.Add(text);
            var dialog = new ContentDialog {
                XamlRoot = licenses.XamlRoot, Title = L.Tr("开源许可证"),
                Content = content, CloseButtonText = L.Tr("返回")
            };
            await dialog.ShowAsync();
        };
        AddSection("关于", ParkKit.RowGroupCard($"HentaiPark Windows v{PublicContract.AppVersion}+{PublicContract.BuildNumber} · AGPL-3.0-only",
        [
            licenses,
            debugMode,
            retained,
            redactedCheck,
            diagHeader,
            logBox,
            logStatus,
        ]));

        RefreshLogs();
        var index = ParkKit.TonalButton(L.Tr("目录"), "\uE8FD");
        index.Flyout = contents;
        var header = new Grid { MaxWidth = 760, Padding = new Thickness(24, 16, 24, 8), ColumnSpacing = 12, HorizontalAlignment = HorizontalAlignment.Left };
        header.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        header.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        header.Children.Add(ParkKit.SerifHeader(L.Tr("设置"), 28));
        Grid.SetColumn(index, 1);
        header.Children.Add(index);

        var navList = new ListView
        {
            SelectionMode = ListViewSelectionMode.Single,
            Padding = new Thickness(12, 8, 12, 24),
        };
        foreach (var (label, target) in sectionEntries)
        {
            navList.Items.Add(new ListViewItem
            {
                Content = new TextBlock { Text = label, FontFamily = ParkTheme.SansFont, FontSize = 13.5 },
                Tag = target,
                MinHeight = 36,
            });
        }
        if (navList.Items.Count > 0) navList.SelectedIndex = 0;
        var followingScroll = false;
        navList.SelectionChanged += (_, _) =>
        {
            if (followingScroll) return;
            if (navList.SelectedItem is ListViewItem { Tag: FrameworkElement target })
            {
                target.StartBringIntoView(new BringIntoViewOptions
                {
                    VerticalAlignmentRatio = 0,
                    AnimationDesired = motion.AnimationsEnabled,
                });
            }
        };
        var sideRail = new Border
        {
            Width = 216,
            BorderBrush = c.OutlineVariant,
            BorderThickness = new Thickness(0, 0, 1, 0),
            Child = navList,
        };

        var scroll = new ScrollViewer { Content = body };
        // Keep the rail in sync after wheel, touchpad, and keyboard scrolling.
        // Programmatic selection must not trigger another animated jump.
        void FollowSection()
        {
            if (!scroll.IsLoaded || scroll.ViewportHeight <= 0 || sectionEntries.Count == 0) return;
            var current = 0;
            for (int i = 0; i < sectionEntries.Count; i++)
            {
                var section = sectionEntries[i].Target;
                if (!section.IsLoaded || section.ActualHeight < 1) continue;
                var offset = section.TransformToVisual(scroll).TransformPoint(new Windows.Foundation.Point()).Y;
                if (offset > 24) break;
                current = i;
            }
            if (scroll.ScrollableHeight > 0 && scroll.VerticalOffset >= scroll.ScrollableHeight - 1)
            {
                // More than one short section may fit at the bottom.
                current = navList.SelectedIndex >= current ? navList.SelectedIndex : sectionEntries.Count - 1;
            }
            if (current == navList.SelectedIndex) return;
            followingScroll = true;
            try
            {
                navList.SelectedIndex = current;
                if (sideRail.Visibility == Visibility.Visible) navList.ScrollIntoView(navList.SelectedItem);
            }
            finally { followingScroll = false; }
        }
        scroll.ViewChanged += (_, args) => { if (!args.IsIntermediate) FollowSection(); };
        var split = new Grid();
        split.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        split.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        split.Children.Add(sideRail);
        Grid.SetColumn(scroll, 1);
        split.Children.Add(scroll);

        var page = new Grid();
        page.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        page.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });
        page.Children.Add(header);
        Grid.SetRow(split, 1);
        page.Children.Add(split);
        page.SizeChanged += (_, e) =>
        {
            var wide = e.NewSize.Width >= 900;
            sideRail.Visibility = wide ? Visibility.Visible : Visibility.Collapsed;
            index.Visibility = wide ? Visibility.Collapsed : Visibility.Visible;
            body.HorizontalAlignment = wide ? HorizontalAlignment.Left : HorizontalAlignment.Center;
            header.HorizontalAlignment = wide ? HorizontalAlignment.Left : HorizontalAlignment.Stretch;
        };
        return page;
    }

    private static Grid MakeSettingRow(string label, FrameworkElement control)
    {
        var g = new Grid { ColumnSpacing = 16 };
        g.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        g.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

        g.Children.Add(new TextBlock
        {
            Text = label,
            FontFamily = ParkTheme.SansFont,
            FontSize = 14,
            Foreground = ParkTheme.Current.OnSurface,
            VerticalAlignment = VerticalAlignment.Center,
            TextWrapping = TextWrapping.Wrap,
        });
        Grid.SetColumn(control, 1);
        g.Children.Add(control);
        var caption = (TextBlock)g.Children[0];
        if (control is Control && string.IsNullOrEmpty(Microsoft.UI.Xaml.Automation.AutomationProperties.GetName(control)))
            Microsoft.UI.Xaml.Automation.AutomationProperties.SetLabeledBy(control, caption);
        if (control is not ToggleSwitch)
        {
            g.SizeChanged += (_, args) =>
            {
                var width = args.NewSize.Width;
                var stacked = width < (control is TextBox ? 530 : 390);
                Grid.SetColumnSpan(caption, stacked ? 2 : 1);
                Grid.SetRow(control, stacked ? 1 : 0);
                Grid.SetColumn(control, stacked ? 0 : 1);
                Grid.SetColumnSpan(control, stacked ? 2 : 1);
                g.RowSpacing = stacked ? 8 : 0;
                if (control is TextBox) control.Width = stacked ? double.NaN : 340;
            };
        }
        return g;
    }
}
