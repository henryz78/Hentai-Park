using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Windows.Foundation;

namespace Park.App.Controls;

/// <summary>
/// Genuine flowing wrap layout where every child sizes to its own content width
/// and wraps naturally to subsequent lines (unlike GridView/ItemsWrapGrid which
/// locks all cells to the first item's width).
/// </summary>
public sealed class FlowWrapPanel : Panel
{
    public double HorizontalSpacing { get; set; } = 6;
    public double VerticalSpacing { get; set; } = 6;

    // WinUI rounds the arranged width to device pixels. Reusing the measured
    // breaks prevents a fractional difference from adding an unmeasured row.
    private readonly List<int> _breaks = [];

    protected override Size MeasureOverride(Size availableSize)
    {
        var maxWidth = double.IsInfinity(availableSize.Width) || availableSize.Width <= 0
            ? double.PositiveInfinity
            : availableSize.Width;

        _breaks.Clear();
        int visible = 0;
        double lineWidth = 0;
        double lineHeight = 0;
        double totalWidth = 0;
        double totalHeight = 0;

        foreach (var child in Children)
        {
            // A collapsed child must finish measurement so showing it invalidates this panel.
            child.Measure(new Size(maxWidth, double.PositiveInfinity));
            if (child.Visibility == Visibility.Collapsed) continue;
            var desired = child.DesiredSize;

            if (lineWidth > 0 && lineWidth + HorizontalSpacing + desired.Width > maxWidth)
            {
                _breaks.Add(visible);
                totalWidth = Math.Max(totalWidth, lineWidth);
                totalHeight += lineHeight + VerticalSpacing;
                lineWidth = desired.Width;
                lineHeight = desired.Height;
            }
            else
            {
                if (lineWidth > 0) lineWidth += HorizontalSpacing;
                lineWidth += desired.Width;
                lineHeight = Math.Max(lineHeight, desired.Height);
            }
            visible++;
        }

        totalWidth = Math.Max(totalWidth, lineWidth);
        totalHeight += lineHeight;
        return new Size(
            double.IsInfinity(maxWidth) ? totalWidth : Math.Min(maxWidth, totalWidth),
            totalHeight);
    }

    protected override Size ArrangeOverride(Size finalSize)
    {
        var maxWidth = finalSize.Width > 0 ? finalSize.Width : double.PositiveInfinity;
        int visible = 0, line = 0;
        double x = 0;
        double y = 0;
        double lineHeight = 0;

        foreach (var child in Children)
        {
            if (child.Visibility == Visibility.Collapsed) continue;
            var desired = child.DesiredSize;
            var childWidth = Math.Min(desired.Width, maxWidth);

            if (line < _breaks.Count && visible == _breaks[line])
            {
                line++;
                x = 0;
                y += lineHeight + VerticalSpacing;
                lineHeight = 0;
            }

            if (x > 0) x += HorizontalSpacing;
            child.Arrange(new Rect(x, y, childWidth, desired.Height));
            visible++;
            x += childWidth;
            lineHeight = Math.Max(lineHeight, desired.Height);
        }

        return new Size(finalSize.Width, y + lineHeight);
    }
}
