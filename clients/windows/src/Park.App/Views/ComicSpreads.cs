namespace Park.App.Views;

internal static class ComicSpreads
{
    internal static int Width(int index, int count, bool cover, Func<int, bool> wide) =>
        index + 1 >= count || cover && index == 0 || wide(index) || wide(index + 1) ? 1 : 2;

    internal static int Start(int page, Func<int, int> width)
    {
        var start = 0;
        while (start < page)
        {
            var next = start + width(start);
            if (next > page) break;
            start = next;
        }
        return start;
    }
}
