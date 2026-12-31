using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Documents;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Park.App.Theme;
using Park.Core.Configuration;
using Park.Core.Models;
using Windows.Foundation;

namespace Park.App.Controls;

internal sealed class NovelTextView : UserControl
{
    private sealed record Paragraph(TextBlock Block, Run Run, int Start, int Length, int Column);
    private sealed record SpreadSlice(int LeftStart, int LeftEnd, int RightStart, int RightEnd);

    private readonly TextChapterData _chapter;
    private readonly bool _paged;
    private bool _facingPages;
    private readonly Brush _ink;
    private readonly string[]? _translations;
    private readonly List<Paragraph> paragraphs = [];
    private readonly ScrollViewer viewer = new() { VerticalScrollBarVisibility = ScrollBarVisibility.Auto };
    private readonly Grid spreadHost = new();
    private readonly Action<int> save;
    private int offset;
    private int column;
    private double restoredPixels;
    private bool restoring = true;
    private List<SpreadSlice> _spreads = [];
    private int _currentSpread;
    private ScrollViewer[] _columns = [];
    private double _autoDistance;
    private double _lastSpreadWidth;
    private double _lastSpreadHeight;

    internal NovelTextView(TextChapterData chapter, bool twoColumns, int savedOffset, Action<int> save, Brush ink, string[]? translations = null)
    {
        _chapter = chapter;
        _paged = twoColumns && chapter.Paragraphs.Count >= 2;
        _ink = ink;
        _translations = translations;
        this.save = save;
        offset = Math.Clamp(savedOffset, 0, chapter.FullText.Length);

        if (_paged)
        {
            Content = spreadHost;
            Loaded += (_, _) => RebuildSpreads();
            SizeChanged += (_, _) => { if (IsLoaded) RebuildSpreads(); };
            return;
        }

        BuildSingleColumn();
        viewer.Content = _singleLayout;
        Content = viewer;
        Loaded += (_, _) => Restore();
        Unloaded += (_, _) => viewer.LayoutUpdated -= RestoreAfterLayout;
        SizeChanged += (_, _) => { if (IsLoaded) Restore(); };
        viewer.ViewChanged += (_, args) => { if (!args.IsIntermediate) SavePosition(); };
    }

    private StackPanel _singleLayout = null!;

    private TextBlock CreateParagraphBlock(string text, out Run run)
    {
        var settings = AppSettings.Instance;
        run = new Run { Text = text };
        var block = new TextBlock
        {
            FontFamily = settings.NovelFont switch
            {
                "monospace" => new FontFamily("Consolas"),
                "serif" => ParkTheme.SerifFont,
                _ => ParkTheme.SansFont
            },
            FontSize = settings.NovelFontSize,
            LineHeight = settings.NovelFontSize * settings.NovelLineHeight,
            CharacterSpacing = (int)Math.Round(settings.NovelLetterSpacing * 1000 / settings.NovelFontSize),
            FontWeight = settings.NovelBold ? Microsoft.UI.Text.FontWeights.Bold : Microsoft.UI.Text.FontWeights.Normal,
            TextAlignment = settings.NovelJustify ? TextAlignment.Justify : TextAlignment.DetectFromContent,
            Foreground = _ink,
            TextWrapping = TextWrapping.Wrap,
            IsTextSelectionEnabled = true,
        };
        if (settings.NovelIndent) block.Inlines.Add(new Run { Text = "　　" });
        block.Inlines.Add(run);
        return block;
    }

    private void BuildSingleColumn()
    {
        var settings = AppSettings.Instance;
        _singleLayout = new StackPanel
        {
            Spacing = settings.NovelParagraphGap,
            MaxWidth = 720,
            HorizontalAlignment = HorizontalAlignment.Center,
        };
        int start = 0;
        for (var i = 0; i < _chapter.Paragraphs.Count; i++)
        {
            var text = _chapter.Paragraphs[i];
            var block = CreateParagraphBlock(text, out var run);
            _singleLayout.Children.Add(block);
            if (_translations != null && i < _translations.Length)
            {
                _singleLayout.Children.Add(new TextBlock
                {
                    Text = _translations[i],
                    FontSize = settings.NovelFontSize,
                    Foreground = _ink,
                    TextWrapping = TextWrapping.Wrap,
                    IsTextSelectionEnabled = true,
                });
            }
            paragraphs.Add(new Paragraph(block, run, start, text.Length, 0));
            start += text.Length + 2;
        }
    }

    private int[] ComputeParagraphStarts()
    {
        var starts = new int[_chapter.Paragraphs.Count];
        int start = 0;
        for (int i = 0; i < _chapter.Paragraphs.Count; i++)
        {
            starts[i] = start;
            start += _chapter.Paragraphs[i].Length + 2;
        }
        return starts;
    }

    private void RebuildSpreads()
    {
        var width = spreadHost.ActualWidth;
        var height = spreadHost.ActualHeight;
        if (width < 120 || height < 120) return;
        if (Math.Abs(width - _lastSpreadWidth) < 2 && Math.Abs(height - _lastSpreadHeight) < 2 && _spreads.Count > 0)
            return;
        _lastSpreadWidth = width;
        _lastSpreadHeight = height;

        var settings = AppSettings.Instance;
        const double spineGap = 44;
        // Preserve paged navigation and the source offset when resizing a book.
        var minPageWidth = Math.Max(300, settings.NovelFontSize * 16);
        _facingPages = width >= 2 * minPageWidth + spineGap;
        var colWidth = _facingPages ? (width - spineGap) / 2.0 : width;
        var usableHeight = Math.Max(140, height - 34);
        var gap = settings.NovelParagraphGap;

        // Measure each paragraph sequentially at the real column width to paginate left -> right pages.
        var heights = new double[_chapter.Paragraphs.Count];
        for (int i = 0; i < _chapter.Paragraphs.Count; i++)
        {
            var probe = CreateParagraphBlock(_chapter.Paragraphs[i], out _);
            probe.Measure(new Size(colWidth, double.PositiveInfinity));
            double h = probe.DesiredSize.Height;
            if (_translations != null && i < _translations.Length)
            {
                var tr = new TextBlock
                {
                    Text = _translations[i],
                    FontSize = settings.NovelFontSize,
                    TextWrapping = TextWrapping.Wrap,
                };
                tr.Measure(new Size(colWidth, double.PositiveInfinity));
                h += gap + tr.DesiredSize.Height;
            }
            heights[i] = h;
        }

        int FillColumn(int from)
        {
            if (from >= heights.Length) return from;
            double used = 0;
            int idx = from;
            while (idx < heights.Length)
            {
                double add = (idx > from ? gap : 0) + heights[idx];
                if (idx > from && used + add > usableHeight) break;
                used += add;
                idx++;
            }
            return idx;
        }

        var nextSpreads = new List<SpreadSlice>();
        int cursor = 0;
        while (cursor < heights.Length)
        {
            int leftEnd = FillColumn(cursor);
            int rightEnd = _facingPages ? FillColumn(leftEnd) : leftEnd;
            nextSpreads.Add(new SpreadSlice(cursor, leftEnd, leftEnd, rightEnd));
            cursor = rightEnd;
        }
        if (nextSpreads.Count == 0)
            nextSpreads.Add(new SpreadSlice(0, 0, 0, 0));

        _spreads = nextSpreads;
        var starts = ComputeParagraphStarts();
        int targetSpread = 0;
        for (int s = 0; s < _spreads.Count; s++)
        {
            var sp = _spreads[s];
            if (sp.LeftStart < starts.Length && starts[sp.LeftStart] <= offset) targetSpread = s;
        }
        RenderSpread(targetSpread, emitSave: false);
    }

    private void RenderSpread(int spreadIndex, bool emitSave)
    {
        if (_spreads.Count == 0) return;
        _currentSpread = Math.Clamp(spreadIndex, 0, _spreads.Count - 1);
        var slice = _spreads[_currentSpread];
        var starts = ComputeParagraphStarts();
        var settings = AppSettings.Instance;

        paragraphs.Clear();
        spreadHost.Children.Clear();
        spreadHost.RowDefinitions.Clear();
        spreadHost.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });
        spreadHost.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });

        var cols = new Grid { HorizontalAlignment = HorizontalAlignment.Stretch };
        cols.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        if (_facingPages)
        {
            cols.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(44) });
            cols.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        }

        var leftStack = new StackPanel { Spacing = settings.NovelParagraphGap };
        var rightStack = new StackPanel { Spacing = settings.NovelParagraphGap };

        void Populate(StackPanel host, int from, int to, int colIdx)
        {
            for (int i = from; i < to && i < _chapter.Paragraphs.Count; i++)
            {
                var text = _chapter.Paragraphs[i];
                var block = CreateParagraphBlock(text, out var run);
                host.Children.Add(block);
                if (_translations != null && i < _translations.Length)
                {
                    host.Children.Add(new TextBlock
                    {
                        Text = _translations[i],
                        FontSize = settings.NovelFontSize,
                        Foreground = _ink,
                        TextWrapping = TextWrapping.Wrap,
                        IsTextSelectionEnabled = true,
                    });
                }
                paragraphs.Add(new Paragraph(block, run, starts[i], text.Length, colIdx));
            }
        }

        Populate(leftStack, slice.LeftStart, slice.LeftEnd, 0);
        Populate(rightStack, slice.RightStart, slice.RightEnd, 1);

        var leftScroll = new ScrollViewer
        {
            Content = leftStack,
            VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
            HorizontalScrollMode = ScrollMode.Disabled,
        };
        var rightScroll = new ScrollViewer
        {
            Content = rightStack,
            VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
            HorizontalScrollMode = ScrollMode.Disabled,
        };
        var spine = new Border
        {
            Width = 1,
            Background = ParkTheme.Current.OutlineVariant,
            Opacity = 0.55,
            HorizontalAlignment = HorizontalAlignment.Center,
            VerticalAlignment = VerticalAlignment.Stretch,
            Margin = new Thickness(0, 4, 0, 4),
        };

        _columns = slice.RightEnd > slice.RightStart ? [leftScroll, rightScroll] : [leftScroll];
        _autoDistance = 0;
        Grid.SetColumn(leftScroll, 0);
        Grid.SetColumn(spine, 1);
        Grid.SetColumn(rightScroll, 2);
        cols.Children.Add(leftScroll);
        if (_facingPages)
        {
            cols.Children.Add(spine);
            cols.Children.Add(rightScroll);
        }
        spreadHost.Children.Add(cols);

        int totalPages = _spreads.Sum(sp => (sp.LeftEnd > sp.LeftStart ? 1 : 0) + (sp.RightEnd > sp.RightStart ? 1 : 0));
        int leftPageNum = _currentSpread * (_facingPages ? 2 : 1) + 1;
        bool hasRight = slice.RightEnd > slice.RightStart;
        var pageText = hasRight
            ? $"{leftPageNum}–{leftPageNum + 1} / {Math.Max(1, totalPages)}"
            : $"{leftPageNum} / {Math.Max(1, totalPages)}";
        var footer = new TextBlock
        {
            Text = pageText,
            FontFamily = ParkTheme.SansFont,
            FontSize = 12,
            Foreground = _ink,
            Opacity = 0.65,
            HorizontalAlignment = HorizontalAlignment.Center,
            Margin = new Thickness(0, 10, 0, 0),
        };
        Grid.SetRow(footer, 1);
        spreadHost.Children.Add(footer);

        if (emitSave)
        {
            SaveSpreadOffset(slice.LeftStart < starts.Length ? starts[slice.LeftStart] : 0);
        }
    }

    private void SaveSpreadOffset(int next)
    {
        if (offset == next) return;
        offset = next;
        save(next);
    }

    internal bool TurnPage(int direction)
    {
        if (_paged)
        {
            if (_spreads.Count == 0) return true;
            _autoDistance = 0;
            foreach (var pane in direction > 0 ? _columns.AsEnumerable() : _columns.Reverse())
            {
                var y = Math.Clamp(pane.VerticalOffset + direction * pane.ViewportHeight * .9, 0, pane.ScrollableHeight);
                if (Math.Abs(y - pane.VerticalOffset) > .5)
                {
                    pane.ChangeView(null, y, null, true);
                    return true;
                }
            }
            var target = _currentSpread + (direction >= 0 ? 1 : -1);
            if (target < 0) return false;
            if (target >= _spreads.Count)
            {
                SaveSpreadOffset(_chapter.FullText.Length);
                return false;
            }
            RenderSpread(target, emitSave: true);
            return true;
        }
        if (restoring || viewer.ViewportHeight <= 0) return true;
        var next = Math.Clamp(viewer.VerticalOffset + direction * viewer.ViewportHeight * .9, 0, viewer.ScrollableHeight);
        if (Math.Abs(next - viewer.VerticalOffset) < .5) return false;
        viewer.ChangeView(null, next, null, true);
        return true;
    }

    internal bool Advance(double pixels)
    {
        if (_paged)
        {
            // Consume the visible height of each column at the configured pixels/sec
            // before paging. A long paragraph can scroll inside its own column.
            if (_columns.Length == 0 || _columns.Any(p => p.ViewportHeight <= 0)) return true;
            _autoDistance += pixels;
            double remaining = _autoDistance;
            foreach (var pane in _columns)
            {
                double height = Math.Max(pane.ViewportHeight, pane.ExtentHeight);
                double y = Math.Clamp(remaining, 0, pane.ScrollableHeight);
                if (y > pane.VerticalOffset + .5) pane.ChangeView(null, y, null, true);
                if (remaining < height) return true;
                remaining -= height;
            }
            return TurnPage(1);
        }
        if (restoring) return true;
        if (viewer.ScrollableHeight <= viewer.VerticalOffset + .5) return false;
        return viewer.ChangeView(null, viewer.VerticalOffset + pixels, null, true);
    }

    internal (int Start, string Quote)? SelectedRange()
    {
        foreach (var paragraph in paragraphs)
        {
            var selected = paragraph.Block.SelectedText;
            if (string.IsNullOrEmpty(selected)) continue;
            int delta = paragraph.Block.SelectionStart.Offset - paragraph.Run.ContentStart.Offset;
            int first = Math.Clamp(delta, 0, paragraph.Length);
            int last = Math.Clamp(delta + selected.Length, first, paragraph.Length);
            if (last > first) return (paragraph.Start + first, paragraph.Run.Text[first..last]);
        }
        return null;
    }

    // 使用真实排版得到的行位置，缩进与段间分隔符各自只计算一次。
    private static Rect LineBounds(Paragraph paragraph, int index)
    {
        var local = Math.Clamp(index, 0, paragraph.Length);
        if (local > 0 && local < paragraph.Length && char.IsLowSurrogate(paragraph.Run.Text[local])) local--;
        var point = paragraph.Run.ContentStart.GetPositionAtOffset(local, LogicalDirection.Forward);
        return point?.GetCharacterRect(LogicalDirection.Forward) ?? new Rect();
    }

    private static double LineMidpoint(Paragraph paragraph, int index)
    {
        var bounds = LineBounds(paragraph, index);
        return bounds.Y + bounds.Height / 2;
    }

    private double Top(Paragraph paragraph) =>
        paragraph.Block.TransformToVisual(viewer).TransformPoint(new Point()).Y + viewer.VerticalOffset;

    private void RestoreAfterLayout(object? sender, object args)
    {
        if (IsLoaded && viewer.ViewportHeight > 0 && viewer.ViewportWidth > 0) Restore();
    }

    private void Restore()
    {
        if (paragraphs.Count == 0) return;
        restoring = true;
        viewer.LayoutUpdated -= RestoreAfterLayout;
        if (viewer.ViewportHeight <= 0 || viewer.ViewportWidth <= 0)
        {
            viewer.LayoutUpdated += RestoreAfterLayout;
            return;
        }
        UpdateLayout();
        var paragraph = paragraphs.LastOrDefault(p => p.Start <= offset) ?? paragraphs[0];
        column = paragraph.Column;
        restoredPixels = Math.Clamp(Top(paragraph) + LineBounds(paragraph, offset - paragraph.Start).Y, 0, viewer.ScrollableHeight);
        viewer.ChangeView(null, restoredPixels, null, true);
        restoring = false;
    }

    private void SavePosition()
    {
        if (restoring || !IsLoaded || Math.Abs(viewer.VerticalOffset - restoredPixels) < 1) return;
        // 段尾仅剩一条像素时，恢复该行会让读者倒退一行。以首个仍可辨读的行中点作为锚点。
        var paragraph = paragraphs.FirstOrDefault(p =>
            p.Column == column && Top(p) + p.Block.ActualHeight > viewer.VerticalOffset &&
            LineMidpoint(p, p.Length - 1) + Top(p) >= viewer.VerticalOffset) ??
            paragraphs.LastOrDefault(p => p.Column == column);
        if (paragraph == null) return;
        var y = viewer.VerticalOffset - Top(paragraph);
        // 在可见行的上缘找第一个 UTF-16 位置。同一行内不随指针水平位置漂移。
        int low = 0, high = paragraph.Length;
        while (low < high)
        {
            var middle = low + (high - low) / 2;
            if (LineMidpoint(paragraph, middle) < y) low = middle + 1;
            else high = middle;
        }
        if (low > 0 && low < paragraph.Length && char.IsLowSurrogate(paragraph.Run.Text[low])) low--;
        int next = paragraph.Start + low;
        if (column == paragraphs[^1].Column && viewer.ScrollableHeight > 0 && viewer.VerticalOffset >= viewer.ScrollableHeight - 1)
            next = paragraphs[^1].Start + paragraphs[^1].Length;
        restoredPixels = viewer.VerticalOffset;
        if (next == offset) return;
        offset = next;
        save(next);
    }
}
