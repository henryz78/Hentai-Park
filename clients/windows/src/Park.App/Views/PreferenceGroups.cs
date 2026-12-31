using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Park.App.Theme;
using Park.Core.Configuration;
using Park.Core.Localization;

namespace Park.App.Views;

public static partial class LibraryAndSettingsViews
{
    private static (string, Func<int>, Action<int>)[] DownloadLimits(AppSettings settings) =>
        new (string, Func<int>, Action<int>)[]
        {
            ("同时下载站点数", () => settings.DownloadSiteConcurrency, value => settings.DownloadSiteConcurrency = value),
            ("每站同时下载作品数", () => settings.DownloadTaskConcurrency, value => settings.DownloadTaskConcurrency = value),
            ("每个下载任务的并发页数", () => settings.DownloadConcurrency, value => settings.DownloadConcurrency = value)
        };

    private static Grid Switch(string label, bool value, Action<bool> change)
    {
        var toggle = new ToggleSwitch { IsOn = value, OnContent = "", OffContent = "" };
        toggle.Toggled += (_, _) => change(toggle.IsOn);
        return MakeSettingRow(L.Tr(label), toggle);
    }

    private static Grid Choice<T>(string label, IEnumerable<T> options, T selected, Action<T> change, Func<T, string>? title = null)
    {
        var values = options.ToArray();
        var box = new ComboBox { MinWidth = 96, MaxWidth = 230 };
        foreach (var value in values) box.Items.Add(title == null ? $"{value}" : title(value));
        box.SelectedIndex = Array.IndexOf(values, selected);
        box.SelectionChanged += (_, _) => { if (box.SelectedIndex >= 0) change(values[box.SelectedIndex]); };
        return MakeSettingRow(L.Tr(label), box);
    }

    private static void AddDisplaySettings(StackPanel body)
    {
        var prefs = AppSettings.Instance;
        body.Children.Add(SettingsCard(L.Tr("外观"),
        [
            Choice("每行封面数", Enumerable.Range(0, 11), prefs.GridColumns, n => prefs.GridColumns = n,
                n => n == 0 ? L.Tr("自动") : n.ToString()),
            Choice("每行预览数", Enumerable.Range(2, 7), prefs.PreviewColumns, n => prefs.PreviewColumns = n),
            Switch("优先最新", prefs.HomePreferLatest, b => prefs.HomePreferLatest = b),
            Choice("相册列数", Enumerable.Range(1, 6), prefs.AlbumColumns, n => prefs.AlbumColumns = n),
            Switch("收起同一作品的媒体", prefs.AlbumCollapsed, b => prefs.AlbumCollapsed = b),
            Switch("关闭主窗口时最小化到系统托盘", prefs.CloseToTray, b => prefs.CloseToTray = b),
        ]));
    }

    private static void BuildReadingSettings(StackPanel body)
    {
        var prefs = AppSettings.Instance;
        var comic = ParkKit.TonalButton(L.Tr("漫画"));
        var flyout = new Flyout();
        flyout.Opening += (_, _) =>
        {
            var fields = new StackPanel { Spacing = 10, MinWidth = 220 };
            ComicReaderView.AddComicPreferences(fields, prefs.ReaderMode == ReaderPageMode.Vertical, flyout.Hide);
            flyout.Content = new ScrollViewer { Content = fields, MaxHeight = Math.Max(180, body.XamlRoot.Size.Height - 110) };
        };
        comic.Flyout = flyout;
        var novel = ParkKit.TonalButton(L.Tr("小说"));
        novel.Click += async (_, _) => await NovelReaderView.ShowNovelTypographyAsync(novel, () => { });
        body.Children.Add(SettingsCard(L.Tr("阅读"),
        [
            Choice("默认阅读模式", Enum.GetValues<ReaderPageMode>(), prefs.ReaderMode, m => prefs.ReaderMode = m,
                m => L.Tr(m switch { ReaderPageMode.Vertical => "上下滚动（条漫）", ReaderPageMode.RightToLeft => "左右翻页（日漫，从右到左）", _ => "左右翻页（从左到右）" })),
            comic, novel,
            Switch("双栏书页", prefs.NovelTwoColumn, b => prefs.NovelTwoColumn = b),
            Choice("自动滚动速度", new[] { 10, 20, 30, 50, 75, 100, prefs.NovelAutoScroll }.Distinct().Order(),
                prefs.NovelAutoScroll, n => prefs.NovelAutoScroll = n),
            Choice("朗读速度", new[] { .4, .6, .8, 1, 1.2, 1.4, 1.6, prefs.NovelSpeechRate * 2 }.Distinct().Order(),
                prefs.NovelSpeechRate * 2, speed => prefs.NovelSpeechRate = speed / 2, speed => $"{speed:g}×"),
        ]));
    }

    private static void BuildShelfSettings(StackPanel body)
    {
        var prefs = AppSettings.Instance;
        static string Layout(bool grid) => L.Tr(grid ? "网格" : "列表");
        body.Children.Add(SettingsCard(L.Tr("书架与下载"),
        [
            Choice("收藏", new[] { true, false }, prefs.LibraryGrid, b => prefs.LibraryGrid = b, Layout),
            Choice("浏览历史", new[] { true, false }, prefs.HistoryGrid, b => prefs.HistoryGrid = b, Layout),
            Switch("未读数徽标", prefs.BadgeUnread, b => prefs.BadgeUnread = b),
            Switch("已下载徽标", prefs.BadgeDownloaded, b => prefs.BadgeDownloaded = b),
            Switch("站点图标", prefs.BadgeSource, b => prefs.BadgeSource = b),
            Switch("收藏时选择分类", prefs.AskCategoryOnFavorite, b => prefs.AskCategoryOnFavorite = b),
            Switch("自动下载新章节", prefs.AutoDownloadNew, b => prefs.AutoDownloadNew = b),
            .. DownloadLimits(prefs).Select(field => Choice(field.Item1, Enumerable.Range(1, 8), field.Item2(), field.Item3)),
            Choice("每个文件最多页数", new[] { 100, 300, 1000, 0, prefs.PdfPagesPerFile }.Distinct(),
                prefs.PdfPagesPerFile, value => prefs.PdfPagesPerFile = value, value => value == 0 ? L.Tr("不限") : value.ToString()),
        ]));
    }
}
