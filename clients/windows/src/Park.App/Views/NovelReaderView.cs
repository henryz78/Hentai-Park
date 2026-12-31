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
using CoreBindings = Park.Native.Bindings;
using Windows.Media.Core;
using Windows.Media.SpeechSynthesis;
using Windows.Storage.Streams;
using Windows.System;

namespace Park.App.Views;

internal static class NovelReaderView
{
    internal static void Open(MainWindow window, WorkDetail detail, ChapterInfo chapter,
        int? anchor = null, bool offline = false, bool replace = false) =>
        window.NavigatePrimary(() => CreateNovelReaderView(detail, chapter.Id, chapter.Title, window,
            requestedOffset: anchor, offlineNovel: offline), recordHistory: !replace);

    internal static async Task ShowNovelTypographyAsync(FrameworkElement anchor, Action redraw)
    {
        var prefs = AppSettings.Instance;
        var fields = new StackPanel { Spacing = 10 };
        string[] themes = ["paper", "white", "green", "dark", "system"];
        var theme = new ComboBox
        {
            Header = L.Tr("阅读主题"),
            ItemsSource = new[] { L.Tr("纸张"), L.Tr("白色"), L.Tr("护眼绿"), L.Tr("夜间"), L.Tr("跟随系统") },
            SelectedIndex = Math.Max(0, Array.IndexOf(themes, prefs.NovelTheme)),
        };
        fields.Children.Add(theme);
        var families = new[] { "system", "serif", "monospace" };
        var font = new ComboBox { Header = L.Tr("字体"),
            ItemsSource = new[] { L.Tr("系统字体"), L.Tr("衬线字体"), L.Tr("等宽字体") },
            SelectedIndex = Math.Max(0, Array.IndexOf(families, prefs.NovelFont)) };
        fields.Children.Add(font);
        NumberBox Number(string label, double value, double min, double max, double step)
        {
            var box = new NumberBox { Header = L.Tr(label), Value = value, Minimum = min, Maximum = max,
                SmallChange = step, SpinButtonPlacementMode = NumberBoxSpinButtonPlacementMode.Inline };
            fields.Children.Add(box);
            return box;
        }
        CheckBox Check(string label, bool value)
        {
            var toggle = new CheckBox { Content = L.Tr(label), IsChecked = value };
            fields.Children.Add(toggle);
            return toggle;
        }
        var size = Number("字号", prefs.NovelFontSize, 12, 42, 1);
        var line = Number("行距", prefs.NovelLineHeight, 1.2, 2.8, .1);
        var letter = Number("字距", prefs.NovelLetterSpacing, 0, 4, .25);
        var margin = Number("页边距", prefs.NovelMargin, 8, 48, 1);
        var gap = Number("段间距", prefs.NovelParagraphGap, 0, 36, 1);
        var bold = Check("粗体", prefs.NovelBold);
        var justify = Check("两端对齐", prefs.NovelJustify);
        var indent = Check("首行缩进", prefs.NovelIndent);
        var awake = Check("阅读时保持屏幕常亮", prefs.NovelKeepScreenOn);
        var feedback = new TextBlock { TextWrapping = TextWrapping.Wrap };
        fields.Children.Add(feedback);
        var dialog = new ContentDialog { XamlRoot = anchor.XamlRoot, Title = L.Tr("阅读设置"),
            Content = new ScrollViewer { Content = fields, VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
                MaxHeight = Math.Max(180, anchor.ActualHeight * .65) },
            PrimaryButtonText = L.Tr("保存"), CloseButtonText = L.Tr("取消") };
        dialog.PrimaryButtonClick += async (_, args) =>
        {
            var deferral = args.GetDeferral();
            try
            {
                if (theme.SelectedIndex < 0 || font.SelectedIndex < 0 || !new[] { size, line, letter, margin, gap }.All(box => double.IsFinite(box.Value)))
                {
                    args.Cancel = true;
                    return;
                }
                prefs.NovelTheme = themes[theme.SelectedIndex];
                prefs.NovelFont = families[font.SelectedIndex];
                prefs.NovelFontSize = (int)Math.Round(size.Value);
                prefs.NovelLineHeight = line.Value;
                prefs.NovelLetterSpacing = letter.Value;
                prefs.NovelMargin = margin.Value;
                prefs.NovelParagraphGap = gap.Value;
                prefs.NovelBold = bold.IsChecked == true;
                prefs.NovelJustify = justify.IsChecked == true;
                prefs.NovelIndent = indent.IsChecked == true;
                prefs.NovelKeepScreenOn = awake.IsChecked == true;
                await prefs.FlushAsync();
                redraw();
            }
            catch (Exception) { args.Cancel = true; feedback.Text = L.Tr("保存失败，请重试"); }
            finally { deferral.Complete(); }
        };
        await dialog.ShowAsync();
    }

    private sealed record NovelChoice(string Label, int Index);

    private static async Task<int?> ChooseNovelLocationAsync(FrameworkElement owner, string title, string prompt,
        bool allowReverse, Func<string, bool, IEnumerable<NovelChoice>> options)
    {
        var query = new TextBox { Header = L.Tr(prompt) };
        var reverse = new CheckBox { Content = L.Tr("倒序"), Visibility = allowReverse ? Visibility.Visible : Visibility.Collapsed };
        var list = new ListView { DisplayMemberPath = nameof(NovelChoice.Label), IsItemClickEnabled = true,
            MaxHeight = Math.Clamp(owner.ActualHeight * .45, 120, 440) };
        var empty = new TextBlock { Text = L.Tr("没有结果") };
        var body = new StackPanel { Spacing = 8 };
        foreach (var control in new UIElement[] { query, reverse, list, empty }) body.Children.Add(control);
        var dialog = new ContentDialog { XamlRoot = owner.XamlRoot, Title = L.Tr(title), Content = body,
            PrimaryButtonText = L.Tr("打开"), CloseButtonText = L.Tr("取消"), IsPrimaryButtonEnabled = false };
        int? selected = null;
        void Filter()
        {
            var items = options(query.Text.Trim(), reverse.IsChecked == true).ToArray();
            list.ItemsSource = items;
            dialog.IsPrimaryButtonEnabled = false;
            empty.Visibility = items.Length == 0 && query.Text.Length > 0 ? Visibility.Visible : Visibility.Collapsed;
        }
        query.TextChanged += (_, _) => Filter();
        reverse.Click += (_, _) => Filter();
        list.SelectionChanged += (_, _) => dialog.IsPrimaryButtonEnabled = list.SelectedItem is NovelChoice;
        list.ItemClick += (_, e) => { selected = ((NovelChoice)e.ClickedItem).Index; dialog.Hide(); };
        dialog.PrimaryButtonClick += (_, _) => selected = (list.SelectedItem as NovelChoice)?.Index;
        Filter();
        await dialog.ShowAsync();
        return selected;
    }

    public static FrameworkElement CreateNovelReaderView(
        WorkDetail detail,
        string chapterId,
        string chapterTitle,
        MainWindow hostWindow, int? requestedOffset = null, bool offlineNovel = false)
    {
        var c = ParkTheme.Current;
        var twoCol = AppSettings.Instance.NovelTwoColumn;
        SpeechSynthesizer? synth = null;
        Windows.Media.SpeechSynthesis.SpeechSynthesisStream? speechStream = null;
        int sourceOffset = 0;
        var ttsAudioHost = new MediaPlayerElement { Width = 0, Height = 0 };
        var speechAudio = new DesktopAudio(ttsAudioHost, hostWindow);

        var outer = new ReaderSurface { IsTabStop = true, Padding = new Thickness(28, 16, 28, 20), RowSpacing = 14 };
        outer.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        outer.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });

        var toolbar = new FlowWrapPanel { HorizontalSpacing = 8, VerticalSpacing = 8 };
        var colToggle = ParkKit.TonalButton(twoCol ? L.Tr("翻页阅读") : L.Tr("滚动阅读"), "\uE8FD");
        var typeButton = ParkKit.CompactIconButton("\uE8D2", L.Tr("阅读设置"));
        var aids = ParkKit.CompactIconButton("\uE712", L.Tr("阅读辅助"));
        var ttsBtn = ParkKit.TonalButton(L.Tr("朗读本章"), "\uE767");
        var fullButton = ParkKit.TonalButton(L.Tr("全屏"), "\uE740", onClick: () => NativeWindowHelper.ToggleFullScreen(hostWindow));
        var labelFullScreen = ReaderSurface.BindFullScreenButton(hostWindow, fullButton);
        outer.RefreshLabels = () =>
        {
            labelFullScreen();
            ParkKit.SetTonalButtonLabel(colToggle, L.Tr(twoCol ? "翻页阅读" : "滚动阅读"));
            ToolTipService.SetToolTip(typeButton, L.Tr("阅读设置"));
            Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(typeButton, L.Tr("阅读设置"));
            ParkKit.SetTonalButtonLabel(ttsBtn, L.Tr("朗读本章"));
        };
        toolbar.Children.Add(colToggle);
        toolbar.Children.Add(ParkKit.ToolGroup(8, typeButton, aids));
        toolbar.Children.Add(ParkKit.ToolGroup(8, ttsBtn, fullButton));
        outer.Children.Add(ttsAudioHost);
        var chapterHeading = ParkKit.SerifHeader(chapterTitle, 20);
        chapterHeading.MaxLines = 1;
        chapterHeading.TextTrimming = TextTrimming.CharacterEllipsis;
        ToolTipService.SetToolTip(chapterHeading, chapterTitle);
        outer.Children.Add(new StackPanel
        {
            Spacing = 8,
            Children = { chapterHeading, toolbar },
        });

        var bodyHost = new Border
        {
            Background = c.Card,
            BorderBrush = c.OutlineVariant,
            BorderThickness = new Thickness(1),
            CornerRadius = new CornerRadius(14),
            Padding = new Thickness(32, 26, 32, 26),
        };
        Grid.SetRow(bodyHost, 1);
        outer.Children.Add(bodyHost);

        TextChapterData? loadedText = null;
        var lifetime = new CancellationTokenSource();
        var token = lifetime.Token;
        var originalItem = new ToggleMenuFlyoutItem { Text = L.Tr("显示原文"), Visibility = Visibility.Collapsed };
        string[]? bilingual = null;
        string? translatedTitle = null;
        CoreBindings.NovelPresentation? presentation = null;
        TextChapterData? visibleText = null;
        var passages = new SortedDictionary<int, CoreBindings.TranslatedPassage>();
        CoreBindings.NovelTranslationRange[]? ranges = null;
        CancellationTokenSource? translating = null;
        bool restoredTranslations = false;
        int lastAnchor = -1;
        bool ShowTranslation() => AppSettings.Instance.AutoTranslateContent && !originalItem.IsChecked && bilingual == null;
        int Source(int at) => presentation?.Source(at) ?? at;
        int Displayed(int at) => presentation?.Displayed(at) ?? at;
        var scrolling = false;
        long lastFrame = 0;
        double remainder = 0;
        var autoItem = new ToggleMenuFlyoutItem { Text = L.Tr("自动滚动") };
        int? pendingScroll=null;
        long lastScrollWrite=0;
        void FlushScroll()
        {
            if (pendingScroll is not int updated || loadedText==null) return;
            pendingScroll=null;
            lastScrollWrite=Environment.TickCount64;
            var length=loadedText.FullText.Length;
            Park.Core.Lifecycle.PendingDisposals.Instance.Add(AppHost.Instance.Library.RecordReadingProgressAsync(
                detail.Item,chapterId,chapterTitle,updated,length+1,updated==length));
        }
        void StopScroll()
        {
            if (scrolling) CompositionTarget.Rendering -= AdvanceScroll;
            scrolling = false;
            autoItem.IsChecked = false;
            FlushScroll();
        }
        void AdvanceScroll(object? sender, object args)
        {
            var now = System.Diagnostics.Stopwatch.GetTimestamp();
            var elapsed = Math.Min(.1, System.Diagnostics.Stopwatch.GetElapsedTime(lastFrame, now).TotalSeconds);
            lastFrame = now;
            remainder += elapsed * AppSettings.Instance.NovelAutoScroll;
            var pixels = Math.Floor(remainder);
            remainder -= pixels;
            if (!outer.IsLoaded || hostWindow.IsGated || !hostWindow.IsActiveWindow ||
                bodyHost.Child is not NovelTextView view || (pixels > 0 && !view.Advance(pixels))) StopScroll();
        }

        void SyncNovelDisplayRequest()
        {
            if (outer.IsLoaded && loadedText is not null && hostWindow.IsActiveWindow && !hostWindow.IsGated && AppSettings.Instance.NovelKeepScreenOn)
                outer.DisplayRequest ??= ReadingDisplayRequest.Acquire(L.Tr("阅读时保持屏幕常亮"));
            else
            {
                outer.DisplayRequest?.Dispose();
                outer.DisplayRequest = null;
            }
        }
        void NovelActivation(object sender, WindowActivatedEventArgs args)
        {
            if (!hostWindow.IsActiveWindow) StopScroll();
            SyncNovelDisplayRequest();
        }
        void NovelPreference(SettingsDomain domain, string key)
        {
            if (key == "novelKeepScreenOn") outer.DispatcherQueue.TryEnqueue(SyncNovelDisplayRequest);
            if (key is "autoTranslateContent" or "language") outer.DispatcherQueue.TryEnqueue(() =>
            {
                if (!outer.IsLoaded) return;
                StopSpeech();
                originalItem.IsChecked = false;
                translating?.Cancel();
                lastAnchor = -1;
                passages.Clear();
                restoredTranslations = false;
                translatedTitle = null;
                RenderNovel();
            });
        }
        outer.Loaded += (_, _) =>
        {
            hostWindow.Activated += NovelActivation;
            AppSettings.Instance.Changed += NovelPreference;
            SyncNovelDisplayRequest();
        };

        void ScheduleTranslation()
        {
            if (loadedText is null || token.IsCancellationRequested) return;
            int anchor = ShowTranslation() ? sourceOffset / 400 : -1;
            if (anchor == lastAnchor) return;
            lastAnchor = anchor;
            translating?.Cancel();
            if (anchor < 0) return;
            translating = CancellationTokenSource.CreateLinkedTokenSource(token);
            _ = TranslateNearby(loadedText, sourceOffset, translating);
        }

        async Task TranslateNearby(TextChapterData data, int anchor, CancellationTokenSource job)
        {
            var ct = job.Token;
            bool changed = false;
            Task heading = Task.CompletedTask;
            try
            {
                await Task.Delay(150, ct);
                var text = data.FullText;
                ranges ??= await Task.Run(() => CoreBindings.ParkFfiMethods.NovelTranslationRanges(text), ct);
                ct.ThrowIfCancellationRequested();
                if (translatedTitle == null && !string.IsNullOrWhiteSpace(chapterTitle))
                    heading = TranslateTitle(ct);
                if (!restoredTranslations && AppHost.Instance.TextService is { } service)
                {
                    var language = Park.Core.PublicContract.Languages.First(l => l.Id == L.CurrentLocale).TranslationId;
                    var saved = await Task.Run(() => service.CachedNovelPassages(text, language), ct);
                    ct.ThrowIfCancellationRequested();
                    restoredTranslations = true;
                    foreach (var passage in saved) passages[(int)passage.Start] = passage;
                    if (saved.Length > 0) RenderNovel();
                }
                var nearby = ranges.Where(r => r.End > anchor - 800 && r.Start < (long)anchor + 2400)
                    .OrderBy(r => r.Start <= anchor && anchor < r.End ? 0 : Math.Abs(r.Start - anchor))
                    .ToArray();
                foreach (var range in nearby)
                {
                    ct.ThrowIfCancellationRequested();
                    if (passages.ContainsKey(range.Start)) continue;
                    var result = await ContentTranslation.TranslateAsync(text[range.Start..range.End], ct);
                    ct.ThrowIfCancellationRequested();
                    passages[range.Start] = new(range.Start, range.End, result);
                    changed = true;
                    if (passages.Count == 1) { RenderNovel(); changed = false; }
                }
            }
            catch (Exception) { /* Retain the original and any completed passages. */ }
            finally
            {
                if (changed && !ct.IsCancellationRequested) RenderNovel();
                await heading;
                if (translating == job) translating = null;
                job.Dispose();
            }
        }

        async Task TranslateTitle(CancellationToken ct)
        {
            try
            {
                var title = await ContentTranslation.TranslateAsync(chapterTitle, ct);
                if (!ct.IsCancellationRequested && ShowTranslation()) chapterHeading.Text = translatedTitle = title;
            }
            catch (Exception) { /* The original heading remains visible. */ }
        }

        void RenderNovel()
        {
            if (loadedText is null) return;
            ScheduleTranslation();
            presentation?.Dispose();
            presentation = null;
            visibleText = loadedText;
            if (ShowTranslation() && passages.Count > 0)
            {
                presentation = new CoreBindings.NovelPresentation(loadedText.FullText, passages.Values.ToArray(), CoreBindings.NovelTextMode.Translated);
                visibleText = loadedText with { Paragraphs = presentation.Text().Split("\n\n") };
            }
            chapterHeading.Text = ShowTranslation() ? translatedTitle ?? chapterTitle : chapterTitle;
            originalItem.Visibility = bilingual == null && AppSettings.Instance.AutoTranslateContent
                ? Visibility.Visible : Visibility.Collapsed;
            var margin = AppSettings.Instance.NovelMargin;
            var paper = ParkTheme.NovelPaper();
            bodyHost.Background = paper.Background;
            bodyHost.Padding = new Thickness(margin, 26, margin, 26);
            var length = loadedText.FullText.Length;
            var active = presentation;
            NovelTextView? view = null;
            view = new NovelTextView(visibleText, twoCol, Displayed(sourceOffset), at =>
            {
                if (token.IsCancellationRequested || bodyHost.Child != view || active != presentation) return;
                var updated = Source(at);
                sourceOffset = updated;
                ScheduleTranslation();
                pendingScroll=updated;
                if (!scrolling || updated==length || Environment.TickCount64-lastScrollWrite>=1500) FlushScroll();
            }, paper.Ink, bilingual);
            bodyHost.Child = view;
        }

        var chapterMenu = new MenuFlyout();
        aids.Flyout = chapterMenu;
        var chapters = detail.Chapters ?? ChapterInfo.ReadDirectory(detail.Item.RawJson) ?? [];
        var chapterIndex = chapters.ToList().FindIndex(c => c.Id == chapterId);
        void AddNovelAction(string label, Func<Task> action, bool enabled = true)
        {
            var item = new MenuFlyoutItem { Text = L.Tr(label), IsEnabled = enabled };
            item.Click += async (_, _) =>
            {
                try { await action(); }
                catch (Exception)
                {
                    if (!outer.IsLoaded || outer.XamlRoot is null) return;
                    await new ContentDialog { XamlRoot = outer.XamlRoot, Title = L.Tr("保存失败，请重试"),
                        CloseButtonText = L.Tr("关闭") }.ShowAsync();
                }
            };
            chapterMenu.Items.Add(item);
        }
        async Task SeekNovel(int offset)
        {
            StopScroll();
            if (loadedText is null) return;
            int length = loadedText.FullText.Length;
            await AppHost.Instance.Library.RecordReadingProgressAsync(detail.Item, chapterId, chapterTitle,
                offset, length + 1, offset == length);
            if (!outer.IsLoaded) return;
            sourceOffset = offset;
            RenderNovel();
        }
        void OpenNovel(int at, int? anchor = null)
        {
            if (at < 0 || at >= chapters.Count || at == chapterIndex || !hostWindow.OwnsActivePage(outer)) return;
            var chapter = chapters[at];
            Open(hostWindow, detail, chapter, anchor, offlineNovel, replace: true);
        }
        outer.PreviewKeyDown += (_, e) =>
        {
            if (!ReaderSurface.AcceptsShortcut(hostWindow, e, allowShiftSpace: true)) return;
            if (ReaderSurface.HandleFullScreen(hostWindow, e.Key, e.KeyStatus.WasKeyDown))
            {
                e.Handled = true;
                return;
            }
            if (bodyHost.Child is not NovelTextView view) return;
            var reverse = e.Key == VirtualKey.Space && Microsoft.UI.Input.InputKeyboardSource.GetKeyStateForCurrentThread(VirtualKey.Shift)
                .HasFlag(Windows.UI.Core.CoreVirtualKeyStates.Down);
            var direction = e.Key switch
            {
                VirtualKey.Left or VirtualKey.PageUp => -1,
                VirtualKey.Right or VirtualKey.PageDown => 1,
                VirtualKey.Space => reverse ? -1 : 1,
                _ => 0
            };
            if (direction == 0) return;
            e.Handled = true;
            StopScroll();
            if (!view.TurnPage(direction) && chapterIndex >= 0 && !e.KeyStatus.WasKeyDown)
                OpenNovel(chapterIndex + direction, direction < 0 ? int.MaxValue : 0);
        };
        AddNovelAction("章节目录", async () =>
        {
            var choices = chapters.Select((ch, at) => new NovelChoice(ch.Title, at));
            var at = await ChooseNovelLocationAsync(outer, "章节目录", "搜索章节", true, (query, reverse) =>
                (reverse ? choices.Reverse() : choices).Where(x => x.Label.Contains(query, StringComparison.OrdinalIgnoreCase)));
            if (at is int index) OpenNovel(index);
        }, chapters.Count > 0);
        AddNovelAction("上一章", () => { OpenNovel(chapterIndex - 1); return Task.CompletedTask; }, chapterIndex > 0);
        AddNovelAction("下一章", () => { OpenNovel(chapterIndex + 1); return Task.CompletedTask; }, chapterIndex >= 0 && chapterIndex + 1 < chapters.Count);
        AddNovelAction("本章搜索", async () =>
        {
            if (visibleText is not { } visible) return;
            var text = visible.FullText;
            IEnumerable<NovelChoice> Matches(string term, bool reverse) =>
                NovelSearch.Find(text, term).Select(hit => new NovelChoice(hit.Preview, Source(hit.Offset)));
            var match = await ChooseNovelLocationAsync(outer, "本章搜索", "搜索正文", false, Matches);
            if (match is int at && outer.IsLoaded) await SeekNovel(at);
        });
        AddNovelAction("标记本章已读", async () => { if (loadedText != null) await SeekNovel(loadedText.FullText.Length); });

        async Task WriteNote(NoteEntry entry, long? previous, bool remove = false)
        {
            if (token.IsCancellationRequested || !outer.IsLoaded) return;
            var key = new Park.Native.Bindings.ChapterKey(detail.Item.Source, detail.Item.Id, entry.ChapterId);
            await AppHost.Instance.Database.ChangeNovelNoteAsync(key, entry, previous, remove, token);
        }
        async Task EditNote(NoteEntry entry, long? previous)
        {
            var field = new TextBox { Header = L.Tr("备注"), Text = entry.Note, AcceptsReturn = true,
                TextWrapping = TextWrapping.Wrap, MaxLength = 20000 };
            var dialog = new ContentDialog { XamlRoot = outer.XamlRoot, Title = L.Tr(previous.HasValue ? "编辑" : "备注"),
                Content = field, PrimaryButtonText = L.Tr("保存"), CloseButtonText = L.Tr("取消") };
            if (await dialog.ShowAsync() == ContentDialogResult.Primary)
                await WriteNote(entry with { Note = field.Text,
                        Time = Math.Max(DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(), (previous ?? 0) + 1) }, previous);
        }
        async Task CreateNote(bool bookmark)
        {
            if (loadedText is null || bodyHost.Child is not NovelTextView view) return;
            var range = bookmark ? (sourceOffset, "") : view.SelectedRange();
            if (range is not { } selected)
            {
                await new ContentDialog { XamlRoot = outer.XamlRoot, Title = L.Tr("添加标注"),
                    Content = L.Tr("请先选择正文中的文字。"), CloseButtonText = L.Tr("关闭") }.ShowAsync();
                return;
            }
            int start = bookmark ? sourceOffset : Source(selected.Item1);
            var quote = bookmark ? "" : loadedText.FullText[start..Source(selected.Item1 + selected.Item2.Length)];
            await EditNote(new NoteEntry(Guid.NewGuid().ToString(), detail.Item.Source + ":" + detail.Item.Id,
                chapterId, start, quote, "", DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()), null);
        }
        AddNovelAction("添加书签", () => CreateNote(true));
        AddNovelAction("添加标注", () => CreateNote(false));
        AddNovelAction("书签与标注", async () =>
        {
            var entries = await AppHost.Instance.Database.NovelWorkNotesAsync(detail.Item.Source, detail.Item.Id, token);
            if (!outer.IsLoaded) return;
            var list = new ListView { MaxHeight = 360, SelectionMode = ListViewSelectionMode.Single };
            foreach (var entry in entries)
            {
                var title = chapters.FirstOrDefault(ch => ch.Id == entry.ChapterId)?.Title ?? entry.ChapterId;
                list.Items.Add(new ListViewItem { Tag = entry, Content = new TextBlock {
                    Text = $"{title} · {entry.Offset} {entry.Quote} {entry.Note}".TrimEnd(),
                    MaxLines = 3, TextWrapping = TextWrapping.Wrap, TextTrimming = TextTrimming.CharacterEllipsis } });
            }
            var actions = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
            var edit = new Button { Content = L.Tr("编辑"), IsEnabled = false };
            var delete = new Button { Content = L.Tr("删除"), IsEnabled = false };
            actions.Children.Add(edit); actions.Children.Add(delete);
            var panel = new StackPanel { Spacing = 8 };
            if (entries.Length == 0) panel.Children.Add(new TextBlock { Text = L.Tr("暂无书签与标注") });
            else { panel.Children.Add(list); panel.Children.Add(actions); }
            var dialog = new ContentDialog { XamlRoot = outer.XamlRoot, Title = L.Tr("书签与标注"), Content = panel,
                PrimaryButtonText = L.Tr("打开"), IsPrimaryButtonEnabled = false, CloseButtonText = L.Tr("关闭") };
            list.SelectionChanged += (_, _) => edit.IsEnabled = delete.IsEnabled = dialog.IsPrimaryButtonEnabled = list.SelectedItem != null;
            bool editing = false, removing = false;
            edit.Click += (_, _) => { editing = true; dialog.Hide(); };
            delete.Click += (_, _) => { removing = true; dialog.Hide(); };
            var result = await dialog.ShowAsync();
            if (!outer.IsLoaded || (list.SelectedItem as ListViewItem)?.Tag is not NoteEntry selected) return;
            if (editing) await EditNote(selected, selected.Time);
            else if (removing)
            {
                var confirm = new ContentDialog { XamlRoot = outer.XamlRoot, Title = L.Tr("删除"),
                    Content = selected.Quote.Length > 0 ? selected.Quote : selected.Note,
                    PrimaryButtonText = L.Tr("删除"), CloseButtonText = L.Tr("取消") };
                if (await confirm.ShowAsync() == ContentDialogResult.Primary) await WriteNote(selected, selected.Time, true);
            }
            else if (result == ContentDialogResult.Primary)
            {
                var ch = chapters.FirstOrDefault(c => c.Id == selected.ChapterId);
                if (ch == null)
                    await new ContentDialog { XamlRoot = outer.XamlRoot, Title = L.Tr("章节已不在当前目录中"),
                        CloseButtonText = L.Tr("关闭") }.ShowAsync();
                else if (ch.Id == chapterId && loadedText != null)
                    await SeekNovel((int)Math.Clamp(selected.Offset, 0, loadedText.FullText.Length));
                else if (hostWindow.OwnsActivePage(outer))
                    Open(hostWindow, detail, ch, (int)Math.Clamp(selected.Offset, 0, int.MaxValue), offlineNovel, replace: true);
            }
        });

        typeButton.Click += async (_, _) => await ShowNovelTypographyAsync(outer, RenderNovel);
        colToggle.Click += (_, _) =>
        {
            twoCol = !twoCol;
            AppSettings.Instance.NovelTwoColumn = twoCol;
            ParkKit.SetTonalButtonLabel(colToggle, L.Tr(twoCol ? "翻页阅读" : "滚动阅读"));
            RenderNovel();
        };

        void AddSpeed(string label, double[] speeds, Func<double> current, Action<double> save)
        {
            var menu = new MenuFlyoutSubItem { Text = L.Tr(label) };
            foreach (var speed in speeds)
            {
                var option = new ToggleMenuFlyoutItem { Text = speed.ToString("0.##") };
                option.IsChecked = Math.Abs(speed - current()) < .001;
                option.Click += (_, _) =>
                {
                    save(speed);
                    foreach (ToggleMenuFlyoutItem other in menu.Items) other.IsChecked = other == option;
                };
                menu.Items.Add(option);
            }
            chapterMenu.Items.Add(menu);
        }
        autoItem.Click += (_, _) =>
        {
            if (!autoItem.IsChecked) { StopScroll(); return; }
            if (scrolling) return;
            scrolling = true;
            remainder = 0;
            lastFrame = System.Diagnostics.Stopwatch.GetTimestamp();
            CompositionTarget.Rendering += AdvanceScroll;
        };
        chapterMenu.Items.Add(autoItem);
        AddSpeed("自动滚动速度", [10, 20, 30, 50, 75, 100], () => AppSettings.Instance.NovelAutoScroll, v => AppSettings.Instance.NovelAutoScroll = (int)v);
        AddSpeed("朗读速度", [.4, .6, .8, 1, 1.2, 1.4, 1.6], () => AppSettings.Instance.NovelSpeechRate * 2, v =>
        {
            AppSettings.Instance.NovelSpeechRate = v / 2;
            if (synth != null) speechAudio.Player.PlaybackSession.PlaybackRate = v;
        });
        originalItem.Click += (_, _) => { StopSpeech(); RenderNovel(); };
        chapterMenu.Items.Add(originalItem);
        var bilingualItem = new ToggleMenuFlyoutItem { Text = L.Tr("双语对照") };
        chapterMenu.Items.Add(bilingualItem);
        bilingualItem.Click += async (_, _) =>
        {
            if (loadedText == null) { bilingualItem.IsChecked = false; return; }
            if (!bilingualItem.IsChecked) { bilingual = null; RenderNovel(); return; }
            StopScroll();
            StopSpeech();
            bilingualItem.IsEnabled = false;
            try
            {
                if (!AppSettings.Instance.AutoTranslateContent &&
                    await new ContentDialog { XamlRoot = outer.XamlRoot, Title = L.Tr("双语对照"),
                        Content = L.Tr("内置翻译会将所选标题、简介、标签、评论、正文、字幕、弹幕及搜索词发送至 Google 翻译。若遇限流或连接故障，相关文字会发送至微软翻译。命中当前语言词包的内容、账号凭据、Cookie 和阅读记录不会发送。"),
                        PrimaryButtonText = L.Tr("确定"), CloseButtonText = L.Tr("取消") }.ShowAsync() != ContentDialogResult.Primary)
                { bilingualItem.IsChecked = false; return; }
                var translated = new List<string>();
                foreach (var paragraph in loadedText.Paragraphs)
                {
                    token.ThrowIfCancellationRequested();
                    translated.Add(string.IsNullOrWhiteSpace(paragraph) ? "" : await ContentTranslation.TranslateAsync(paragraph, token));
                }
                token.ThrowIfCancellationRequested();
                bilingual = translated.ToArray();
                RenderNovel();
            }
            catch (Exception)
            {
                bilingualItem.IsChecked = false;
                if (outer.IsLoaded && !token.IsCancellationRequested)
                    await new ContentDialog { XamlRoot = outer.XamlRoot, Title = L.Tr("全文翻译失败，已保留原文"), CloseButtonText = L.Tr("关闭") }.ShowAsync();
            }
            finally { bilingualItem.IsEnabled = true; }
        };

        int speechCursor = 0;
        void StopSpeech()
        {
            speechAudio.Player.Pause();
            speechAudio.Player.Source = null;
            speechStream?.Dispose();
            speechStream = null;
            synth?.Dispose();
            synth = null;
            ParkKit.SetTonalButtonLabel(ttsBtn, L.Tr("朗读本章"));
        }
        async Task SpeakNext()
        {
            if (synth is not { } current || loadedText == null || token.IsCancellationRequested) return;
            try
            {
                var text = visibleText!.FullText;
                while (speechCursor < text.Length && char.IsWhiteSpace(text[speechCursor])) speechCursor++;
                if (speechCursor >= text.Length || hostWindow.IsGated) { StopSpeech(); return; }
                var end = Math.Min(text.Length, speechCursor + 3600);
                if (end < text.Length)
                {
                    int boundary = text.LastIndexOfAny(['。', '！', '？', '\n', '.', ' '], end - 1, 1200);
                    if (boundary >= 0) end = boundary + 1;
                    if (char.IsLowSurrogate(text[end])) end--;
                }
                var stream = await current.SynthesizeTextToStreamAsync(text[speechCursor..end]);
                if (current != synth || token.IsCancellationRequested) { stream.Dispose(); return; }
                speechCursor = end;
                speechAudio.Player.Source = MediaSource.CreateFromStream(stream, stream.ContentType);
                speechStream?.Dispose();
                speechStream = stream;
                speechAudio.Player.PlaybackSession.PlaybackRate = AppSettings.Instance.NovelSpeechRate * 2;
                speechAudio.Play();
            }
            catch (Exception)
            {
                if (current == synth && !token.IsCancellationRequested) StopSpeech();
            }
        }
        speechAudio.Player.MediaEnded += (_, _) =>
        {
            var owner = synth;
            outer.DispatcherQueue.TryEnqueue(() => { if (owner == synth && owner != null) _ = SpeakNext(); });
        };
        ttsBtn.Click += async (_, _) =>
        {
            if (loadedText == null) return;
            if (synth != null) { StopSpeech(); return; }
            StopScroll();
            speechCursor = sourceOffset >= loadedText.FullText.Length ? 0 : Displayed(sourceOffset);
            if (speechCursor > 0 && char.IsLowSurrogate(visibleText!.FullText[speechCursor])) speechCursor--;
            synth = new SpeechSynthesizer();
            ParkKit.SetTonalButtonLabel(ttsBtn, L.Tr("停止朗读"));
            await SpeakNext();
        };
        outer.Unloaded += (_, _) =>
        {
            hostWindow.Activated -= NovelActivation;
            AppSettings.Instance.Changed -= NovelPreference;
            outer.DisplayRequest?.Dispose();
            outer.DisplayRequest = null;
            lifetime.Cancel();
            presentation?.Dispose();
            StopScroll();
            StopSpeech();
            speechAudio.Dispose();
        };

        _ = LoadNovel();
        async Task LoadNovel(SiteVerification? resume = null)
        {
            try
            {
                var host = AppHost.Instance;
                var local = offlineNovel || host.Downloads.HasNovelChapter(detail.Item.Source, detail.Item.Id, chapterId);
                var data = local ? await Task.Run(() =>
                {
                    using var store = Park.Native.Bindings.ProgressStore.OpenWindowsDatabase(AppPaths.DatabaseFile);
                    var chapter = store.OfflineNovel(new(detail.Item.Source,detail.Item.Id,chapterId),L.CurrentLocale,"");
                    return new TextChapterData(chapter.Title,chapter.Text.Split("\n\n"));
                },token) : await host.Sources.FetchNovelChapterAsync(detail.Item.Source, detail.Item.Id, chapterId, token,
                    resume, manualVerification: true);
                var positions = await host.Library.GetChapterProgressAsync(detail.Item.Source, detail.Item.Id, token);
                token.ThrowIfCancellationRequested();
                if (positions.TryGetValue(chapterId, out var existing) && (existing.ProgressUpdatedAt != null || existing.PageCount > 0))
                    sourceOffset = Math.Clamp(existing.LastPage, 0, data.FullText.Length);
                if (requestedOffset is int anchor) sourceOffset = Math.Clamp(anchor, 0, data.FullText.Length);
                await host.Library.RecordReadingProgressAsync(detail.Item, chapterId, chapterTitle, sourceOffset,
                    data.FullText.Length + 1, existing?.Read == true || (sourceOffset > 0 && sourceOffset == data.FullText.Length), token);
                token.ThrowIfCancellationRequested();
                loadedText = data;
                RenderNovel();
                if (outer.IsLoaded && hostWindow.IsActiveWindow && !hostWindow.IsGated) outer.Focus(FocusState.Programmatic);
                SyncNovelDisplayRequest();
            }
            catch (OperationCanceledException) when (token.IsCancellationRequested) { }
            catch (Exception error)
            {
                if (token.IsCancellationRequested) return;
                var failure = new StackPanel { Spacing = 8 };
                bodyHost.Background = c.Card;
                failure.Children.Add(ParkKit.EmptyState("\uE783", L.Tr("加载失败"), chapterTitle));
                var retry = VerificationView.Action(error, LoadNovel);
                if (retry == null)
                {
                    retry = ParkKit.TonalButton(L.Tr("重试"));
                    retry.Click += async (_, _) => { retry.IsEnabled = false; await LoadNovel(); };
                }
                failure.Children.Add(retry);
                bodyHost.Child = failure;
            }
        }

        return outer;
    }
}
