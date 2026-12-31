using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Park.App.Controls;
using Park.App.Interop;
using Park.App.Shell;
using Park.App.Theme;
using Park.Core.Configuration;
using Park.Core.Localization;
using System.Text.Json;
using Windows.Storage.Pickers;
using WinRT.Interop;

namespace Park.App.Views;

internal static class FolderShelf
{
    sealed record Reference(string Path, Dictionary<string, string> Positions);
    static readonly string Data = Path.Combine(AppPaths.DataRoot, "readonly-folders.json");
    static readonly SemaphoreSlim Gate = new(1);
    static readonly HashSet<string> Images = new(StringComparer.OrdinalIgnoreCase) { ".jpg", ".jpeg", ".png", ".webp", ".gif", ".bmp", ".avif" };

    internal static Button Entry(MainWindow window)
    {
        var entry = ParkKit.TonalButton(L.Tr("只读文件夹"));
        entry.Click += async (_, _) =>
        {
            if (!Gate.Wait(0)) return;
            try { await Show(window, entry); }
            catch { if (entry.IsLoaded) await new ContentDialog { XamlRoot = entry.XamlRoot, Title = L.Tr("加载失败"), CloseButtonText = L.Tr("确定") }.ShowAsync(); }
            finally { Gate.Release(); }
        };
        return entry;
    }

    static async Task Show(MainWindow owner, Button entry)
    {
        bool privateMode = AppSettings.Instance.Incognito;
        var roots = privateMode || !File.Exists(Data) ? new List<Reference>() :
            JsonSerializer.Deserialize<List<Reference>>(await File.ReadAllTextAsync(Data)) ?? throw new InvalidDataException();
        async Task Save()
        {
            if (privateMode || AppSettings.Instance.Incognito) return;
            await File.WriteAllTextAsync(Data + ".tmp", JsonSerializer.Serialize(roots));
            File.Move(Data + ".tmp", Data, true);
        }
        Reference? selected = null;
        string? book = null;
        var message = "";
        while (entry.IsLoaded && !owner.IsGated)
        {
            var panel = new StackPanel { Spacing = 8 };
            if (message.Length > 0) { panel.Children.Add(new TextBlock { Text = message, TextWrapping = TextWrapping.Wrap }); message = ""; }
            var dialog = new ContentDialog
            {
                XamlRoot = entry.XamlRoot,
                Title = book ?? selected?.Path ?? L.Tr("只读文件夹"),
                Content = new ScrollViewer { Content = panel, MaxHeight = entry.XamlRoot.Size.Height * .62 },
                CloseButtonText = L.Tr("返回")
            };
            bool reading = false;
            dialog.Closing += (_, args) => { if (reading && !owner.IsGated) args.Cancel = true; };
            Func<Task>? action = null;
            void Add(string text, Func<Task> task)
            {
                panel.Children.Add(ParkKit.TonalButton(text, onClick: () => { if (reading) return; action = task; dialog.Hide(); }));
            }
            if (selected == null)
            {
                panel.Children.Add(new TextBlock { Text = L.Tr("选择漫画所在的父文件夹，每个子文件夹为一本漫画。"), TextWrapping = TextWrapping.Wrap });
                Add(L.Tr("添加文件夹"), async () =>
                {
                    var picker = new FolderPicker();
                    InitializeWithWindow.Initialize(picker, NativeWindowHelper.GetHwnd(owner));
                    picker.FileTypeFilter.Add("*");
                    var folder = await picker.PickSingleFolderAsync();
                    if (folder == null || string.IsNullOrEmpty(folder.Path)) return;
                    selected = roots.FirstOrDefault(r => StringComparer.OrdinalIgnoreCase.Equals(r.Path, folder.Path));
                    if (selected != null) return;
                    selected = new Reference(folder.Path, new());
                    roots.Add(selected);
                    await Save();
                });
                foreach (var root in roots)
                {
                    Add(root.Path, () => { selected = root; return Task.CompletedTask; });
                    Add(L.Tr("移除"), async () =>
                    {
                        var confirm = new ContentDialog
                        {
                            XamlRoot = entry.XamlRoot,
                            Title = L.Tr("移除文件夹引用和阅读进度？原文件会保留。"),
                            Content = root.Path,
                            PrimaryButtonText = L.Tr("移除"),
                            CloseButtonText = L.Tr("取消")
                        };
                        if (await confirm.ShowAsync() != ContentDialogResult.Primary) return;
                        roots.Remove(root);
                        await Save();
                    });
                }
            }
            else
            {
                var root = selected;
                Add(L.Tr("刷新"), () => Task.CompletedTask);
                try
                {
                    var files = await Task.Run(() =>
                    {
                        var path = book == null ? root.Path : Path.Combine(root.Path, book);
                        if ((File.GetAttributes(path) & FileAttributes.ReparsePoint) != 0) throw new IOException();
                        var opts = new EnumerationOptions { AttributesToSkip = FileAttributes.ReparsePoint | FileAttributes.Hidden | FileAttributes.System };
                        return (book == null ? Directory.EnumerateDirectories(path, "*", opts) :
                            Directory.EnumerateFiles(path, "*", opts).Where(f => Images.Contains(Path.GetExtension(f))))
                            .OrderBy(f => f, StringComparer.Create(System.Globalization.CultureInfo.CurrentCulture, System.Globalization.CompareOptions.NumericOrdering | System.Globalization.CompareOptions.IgnoreCase)).ToArray();
                    });
                    if (files.Length == 0) panel.Children.Add(new TextBlock { Text = L.Tr("没有找到") });
                    else if (book == null)
                    {
                        foreach (var dir in files) Add(Path.GetFileName(dir), () => { book = Path.GetFileName(dir); return Task.CompletedTask; });
                    }
                    else
                    {
                        var name = book;
                        var index = Math.Max(0, Array.FindIndex(files, f => Path.GetFileName(f) == root.Positions.GetValueOrDefault(name)));
                        var image = new Image { Height = Math.Max(120, entry.XamlRoot.Size.Height * .42), Stretch = Microsoft.UI.Xaml.Media.Stretch.Uniform };
                        var prefs = AppSettings.Instance;
                        var rtl = prefs.ReaderMode == ReaderPageMode.RightToLeft;
                        var dual = new CheckBox { Content = L.Tr("双页显示"), IsChecked = prefs.ReaderDual == "always" ||
                            prefs.ReaderDual == "landscape" && entry.XamlRoot.Size.Width > entry.XamlRoot.Size.Height };
                        var split = new CheckBox { Content = L.Tr("拆分宽页"), IsChecked = prefs.ReaderSplitWide };
                        var gray = new CheckBox { Content = L.Tr("灰度"), IsChecked = prefs.ReaderGrayscale };
                        var invert = new CheckBox { Content = L.Tr("反色"), IsChecked = prefs.ReaderInvert };
                        var wide = new HashSet<int>();
                        var half = false;
                        var second = new Image { Height = image.Height, Stretch = image.Stretch };
                        var spread = new Grid();
                        spread.ColumnDefinitions.Add(new ColumnDefinition());
                        spread.ColumnDefinitions.Add(new ColumnDefinition());
                        spread.Children.Add(image);
                        spread.Children.Add(second);
                        int Stride(int i) => dual.IsChecked == true ? ComicSpreads.Width(i, files.Length, prefs.ReaderCoverSingle, wide.Contains) : 1;
                        bool Split() => dual.IsChecked != true && split.IsChecked == true && wide.Contains(index);
                        var page = new TextBlock { VerticalAlignment = VerticalAlignment.Center };
                        var prev = ParkKit.TonalButton(L.Tr("上一页"));
                        var next = ParkKit.TonalButton(L.Tr("下一页"));
                        async Task Decode(int n, Image target)
                        {
                            if ((File.GetAttributes(files[n]) & FileAttributes.ReparsePoint) != 0) throw new IOException();
                            using var stream = File.OpenRead(files[n]);
                            using var random = stream.AsRandomAccessStream();
                            target.Source = await ComicPageColors.DecodeAsync(random, gray.IsChecked == true, invert.IsChecked == true,
                                prefs.ReaderCrop, CancellationToken.None, dual.IsChecked != true && split.IsChecked == true ? rtl != half : null,
                                isWide => { if (isWide) wide.Add(n); });
                        }
                        async Task Read(int n, bool lastHalf = false)
                        {
                            if (reading || n < 0 || n >= files.Length) return;
                            reading = true;
                            half = lastHalf;
                            prev.IsEnabled = next.IsEnabled = false;
                            dual.IsEnabled = split.IsEnabled = gray.IsEnabled = invert.IsEnabled = false;
                            image.Source = second.Source = null;
                            index = n;
                            try
                            {
                                await Decode(n, image);
                                if (Stride(n) == 2) await Decode(n + 1, second);
                                var pair = Stride(n) == 2;
                                second.Visibility = pair ? Visibility.Visible : Visibility.Collapsed;
                                Grid.SetColumnSpan(image, pair ? 1 : 2);
                                Grid.SetColumn(image, rtl && pair ? 1 : 0);
                                Grid.SetColumn(second, rtl ? 0 : 1);
                                if (!Split()) half = false;
                                page.Text = $"{index + 1} / {files.Length}";
                                root.Positions[name] = Path.GetFileName(files[index]);
                                await Save();
                            }
                            catch { page.Text = L.Tr("加载失败"); }
                            finally
                            {
                                reading = false;
                                dual.IsEnabled = gray.IsEnabled = invert.IsEnabled = true;
                                split.IsEnabled = dual.IsChecked != true;
                                prev.IsEnabled = index > 0 || half;
                                next.IsEnabled = index + Stride(index) < files.Length || Split() && !half;
                            }
                        }
                        prev.Click += async (_, _) =>
                        {
                            if (Split() && half) await Read(index);
                            else await Read(ComicSpreads.Start(index - 1, Stride), true);
                        };
                        next.Click += async (_, _) =>
                        {
                            if (Split() && !half) await Read(index, true);
                            else await Read(index + Stride(index));
                        };
                        foreach (var option in new[] {dual, split, gray, invert})
                            option.Click += async (_, _) => await Read(ComicSpreads.Start(index, Stride));
                        panel.Children.Add(new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8, Children = { prev, page, next } });
                        panel.Children.Add(new StackPanel { Orientation = Orientation.Horizontal, Spacing = 6, Children = {dual,split,gray,invert} });
                        panel.Children.Add(spread);
                        await Read(index);
                    }
                }
                catch { panel.Children.Add(new TextBlock { Text = L.Tr("请重新选择文件夹以授予读取权限") }); }
            }
            if (!entry.IsLoaded || owner.IsGated) return;
            await dialog.ShowAsync();
            if (action != null) { try { await action(); } catch { message = L.Tr("操作失败，请重试"); } }
            else if (book != null) book = null;
            else if (selected != null) selected = null;
            else break;
        }
    }
}
