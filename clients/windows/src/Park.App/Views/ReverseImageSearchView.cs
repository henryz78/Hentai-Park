using System.Runtime.InteropServices.WindowsRuntime;
using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Imaging;
using Microsoft.UI.Xaml.Shapes;
using Park.App.Controls;
using Park.App.Interop;
using Park.App.Services;
using Park.App.Shell;
using Park.App.Theme;
using Park.Core;
using Park.Core.Configuration;
using Park.Core.Localization;
using Park.Core.Models;
using Park.Engine.Images;
using Park.Engine.Sources;
using Park.Native.Bindings;
using Windows.ApplicationModel.DataTransfer;
using Windows.Foundation;
using Windows.Graphics.Imaging;
using Windows.Storage;
using Windows.Storage.Pickers;
using Windows.Storage.Streams;
using Windows.System;
using WinRT.Interop;

namespace Park.App.Views;

internal sealed class ReverseImageSearchView : WorkspacePage
{
    private readonly MainWindow _host;
    private readonly Image _preview = new() { Height = 220, Stretch = Stretch.Uniform };
    private readonly DiscoveryTitles _titles = new();
    private readonly TextBlock _status = Label("");
    private readonly StackPanel _results = new() { Spacing = 12 };
    private readonly List<(InstalledSourceRecord Source, ToggleButton Choice)> _services = [];
    private readonly List<ReverseCandidates> _queries = [];
    private readonly StackPanel _placeholder = new() { Spacing = 6, HorizontalAlignment = HorizontalAlignment.Center };
    private readonly List<Action> _updateGroups = [];
    private readonly Button _search;
    private readonly Button _remove;
    private readonly Button _crop;
    private readonly Button _cancel;
    private CancellationTokenSource? _query;
    private byte[]? _png;
    private int _imageRevision;
    private bool _busy;

    public ReverseImageSearchView(MainWindow host)
    {
        _host = host;
        var body = new StackPanel { Spacing = 14, Padding = new Thickness(0, 0, 0, 36) };
        var colors = ParkTheme.Current;
        body.Children.Add(Label(L.Tr("从截图或插画查找出处，再用作品名或番号搜索资源")));
        bool managing = false;
        void Manage()
        {
            managing = true;
            host.OpenSourceManagement();
        }
        var missing = ParkKit.EmptyState("\uEB9F", L.Tr("没有启用的反搜服务"),
            action: ParkKit.PrimaryButton(L.Tr("站点管理"), onClick: Manage));
        body.Children.Add(missing);
        _placeholder.Children.Add(new FontIcon { Glyph = "\uEB9F", FontSize = 38, Foreground = colors.OnSurfaceVariant });
        _placeholder.Children.Add(new TextBlock { Text = L.Tr("选择图片"), FontSize = 17, HorizontalAlignment = HorizontalAlignment.Center });
        _placeholder.Children.Add(Label(L.Tr("拖入图片或使用粘贴快捷键，也可点击选择")));
        var area = new Grid();
        area.Children.Add(_placeholder);
        area.Children.Add(_preview);
        var input = new Button { AllowDrop = true, Content = area, MinHeight = 156, Padding = new Thickness(0),
            HorizontalAlignment = HorizontalAlignment.Stretch, HorizontalContentAlignment = HorizontalAlignment.Stretch,
            Background = colors.Card, CornerRadius = new CornerRadius(16), BorderBrush = colors.OutlineVariant };
        AutomationProperties.SetName(input, L.Tr("选择图片"));
        input.Click += async (_, _) => await ChooseFileAsync();
        input.DragOver += (_, e) => e.AcceptedOperation = DataPackageOperation.Copy;
        input.Drop += async (_, e) =>
        {
            var deferral = e.GetDeferral();
            try { await AcceptDataAsync(e.DataView); }
            finally { deferral.Complete(); }
        };
        var paste = new KeyboardAccelerator { Key = VirtualKey.V, Modifiers = VirtualKeyModifiers.Control };
        paste.Invoked += async (_, e) =>
        {
            e.Handled = true;
            try { await AcceptDataAsync(Clipboard.GetContent()); }
            catch { _status.Text = L.Tr("图片无法处理"); }
        };
        KeyboardAccelerators.Add(paste);
        body.Children.Add(input);
        var tools = new FlowWrapPanel();
        var pasteImage = ParkKit.CompactIconButton("\uE77F", L.Tr("粘贴图片"), onClick: async () =>
        {
            try { await AcceptDataAsync(Clipboard.GetContent()); }
            catch { _status.Text = L.Tr("剪贴板没有可粘贴的图片"); }
        });
        _crop = ParkKit.CompactIconButton("\uE7A8", L.Tr("裁剪图片"), onClick: async () => await CropAsync());
        _remove = ParkKit.CompactIconButton("\uE74D", L.Tr("移除图片"), onClick: ClearImage);
        var manage = ParkKit.CompactIconButton("\uE713", L.Tr("站点管理"), onClick: Manage);
        tools.Children.Add(ParkKit.ToolGroup(6, pasteImage, _crop, _remove, manage));
        tools.Children.Add(_titles.Controls);
        body.Children.Add(tools);
        var groups = new StackPanel { Spacing = 12 };
        body.Children.Add(groups);
        var notice = Label(L.Tr("点击搜索后，图片会上传至所选服务；请勿上传私人或敏感图片"));
        body.Children.Add(notice);
        var history = ParkKit.TonalButton(L.Tr("反搜历史"), onClick: async () => await HistoryAsync());
        void RefreshServices()
        {
            InvalidateQuery();
            var selected = _services.Where(s => s.Choice.IsChecked == true).Select(s => s.Source.Key).ToHashSet();
            _services.Clear();
            _updateGroups.Clear();
            groups.Children.Clear();
            var sources = AppHost.Instance.Sources.AllSources.Where(s => s.Enabled && s.Manifest.Capabilities.ReverseSearch).ToArray();
            void Heading(string label, InstalledSourceRecord[] members, bool primary = false)
            {
                var row = new Grid();
                row.ColumnDefinitions.Add(new ColumnDefinition());
                row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
                var title = Label(label);
                title.FontSize = primary ? 18 : 14;
                title.VerticalAlignment = VerticalAlignment.Center;
                row.Children.Add(title);
                var all = new Button { BorderThickness = new Thickness(0), Background = colors.Surface };
                var keys = members.Select(site => site.Key).ToHashSet();
                var choices = _services.Where(pair => keys.Contains(pair.Source.Key)).Select(pair => pair.Choice);
                bool Complete() => choices.All(choice => choice.IsChecked == true);
                _updateGroups.Add(() => all.Content = L.Tr(Complete() ? "取消全选" : "全选"));
                all.Click += (_, _) =>
                {
                    var next = !Complete();
                    foreach (var choice in choices) choice.IsChecked = next;
                };
                Grid.SetColumn(all, 1);
                row.Children.Add(all);
                groups.Children.Add(row);
            }
            if (sources.Length != 0) Heading(L.Tr("选择服务（可多选）"), sources, true);
            foreach (var group in PublicContract.ReverseSearchCategories)
            {
                var members = sources.Where(s => s.ReverseSearchCategory == group).ToArray();
                if (members.Length == 0) continue;
                Heading(L.Tr(group switch { "anime" => "里番", "gallery" => "本子", "jav" => "JAV", _ => "通用" }), members);
                var options = new FlowWrapPanel { HorizontalSpacing = 8, VerticalSpacing = 8 };
                foreach (var source in members)
                {
                    var manifest = source.Manifest;
                    var choice = new ToggleButton { IsChecked = selected.Contains(source.Key), Content = new TextBlock
                        {
                            Text = manifest.Name, TextWrapping = TextWrapping.Wrap, TextAlignment = TextAlignment.Center,
                            TextLineBounds = TextLineBounds.Tight,
                        },
                        HorizontalContentAlignment = HorizontalAlignment.Center, VerticalContentAlignment = VerticalAlignment.Center,
                        MinHeight = 34, CornerRadius = new CornerRadius(17),
                        Padding = new Thickness(12, 6, 12, 6), BorderThickness = new Thickness(0) };
                    AutomationProperties.SetName(choice, manifest.Name);
                    var note = L.TranslatePlugin(manifest.I18n, manifest.Description);
                    if (manifest.VpnHint) note = (note + "\n" + L.Tr("在中国大陆访问可能需要 VPN 或代理")).Trim();
                    if (note.Length > 0)
                    {
                        ToolTipService.SetToolTip(choice, note);
                        choice.ContextFlyout = new Flyout { Content = Label(note) };
                    }
                    _services.Add((source, choice));
                    choice.Checked += (_, _) => InvalidateQuery();
                    choice.Unchecked += (_, _) => InvalidateQuery();
                    options.Children.Add(choice);
                }
                groups.Children.Add(options);
            }
            var available = _services.Count > 0;
            missing.Visibility = available ? Visibility.Collapsed : Visibility.Visible;
            history.HorizontalAlignment = available ? HorizontalAlignment.Left : HorizontalAlignment.Center;
            groups.Visibility = input.Visibility = tools.Visibility = notice.Visibility =
                available ? Visibility.Visible : Visibility.Collapsed;
            paste.IsEnabled = available;
            UpdateActions();
        }
        _search = ParkKit.PrimaryButton(L.Tr("开始反搜"), onClick: async () => await SearchAsync());
        _cancel = ParkKit.TonalButton(L.Tr("取消"), onClick: InvalidateQuery);
        history.Visibility = AppSettings.Instance.Incognito ? Visibility.Collapsed : Visibility.Visible;
        body.Children.Add(history);
        _search.HorizontalAlignment = _cancel.HorizontalAlignment = HorizontalAlignment.Stretch;
        body.Children.Add(_search);
        body.Children.Add(_cancel);
        body.Children.Add(_status);
        body.Children.Add(_results);
        SetScrollingBody(ParkKit.SerifHeader(L.Tr("寻找图片出处"), 26), null, new ScrollViewer { Content = body }, maxWidth: 792);
        void SourcesChanged() => DispatcherQueue.TryEnqueue(() => { if (IsLoaded) RefreshServices(); });
        Loaded += (_, _) =>
        {
            AppHost.Instance.Sources.SourcesChanged += SourcesChanged;
            RefreshServices();
        };
        Unloaded += (_, _) =>
        {
            AppHost.Instance.Sources.SourcesChanged -= SourcesChanged;
            if (managing && !AppSettings.Instance.Incognito)
            {
                _imageRevision++;
                InvalidateQuery();
            }
            else ClearImage();
            managing = false;
        };
    }

    private static TextBlock Label(string text) => new() { Text = text, TextWrapping = TextWrapping.Wrap };

    private void UpdateActions()
    {
        foreach (var update in _updateGroups) update();
        _placeholder.Visibility = _png is null ? Visibility.Visible : Visibility.Collapsed;
        _preview.Visibility = _png is null ? Visibility.Collapsed : Visibility.Visible;
        _search.Visibility = _busy || _services.Count == 0 ? Visibility.Collapsed : Visibility.Visible;
        _search.IsEnabled = !_busy && _png is not null && _services.Any(s => s.Choice.IsChecked == true);
        _remove.Visibility = _png is null ? Visibility.Collapsed : Visibility.Visible;
        _crop.Visibility = _remove.Visibility;
        _cancel.Visibility = _busy ? Visibility.Visible : Visibility.Collapsed;
    }

    private void InvalidateQuery()
    {
        _query?.Cancel();
        _query?.Dispose();
        _query = null;
        foreach (var item in _queries) item.Dispose();
        _queries.Clear();
        _results.Children.Clear();
        _busy = false;
        _status.Text = "";
        UpdateActions();
    }

    private void ClearImage()
    {
        ++_imageRevision;
        _preview.Source = null;
        _png = null;
        InvalidateQuery();
    }

    private async Task ChooseFileAsync()
    {
        var revision = _imageRevision;
        try
        {
            var picker = new FileOpenPicker();
            InitializeWithWindow.Initialize(picker, NativeWindowHelper.GetHwnd(_host));
            foreach (var ext in new[] { ".png", ".jpg", ".jpeg", ".webp", ".gif", ".bmp" }) picker.FileTypeFilter.Add(ext);
            var file = await picker.PickSingleFileAsync();
            if (file is not null && revision == _imageRevision)
                await SetImageAsync(async () => await file.OpenReadAsync());
        }
        catch { if (revision == _imageRevision) _status.Text = L.Tr("图片无法处理"); }
    }

    internal Task AcceptDataAsync(DataPackageView data) => SetImageAsync(async () =>
    {
        if (data.Contains(StandardDataFormats.Bitmap))
            return await (await data.GetBitmapAsync()).OpenReadAsync();
        if (data.Contains(StandardDataFormats.StorageItems) && (await data.GetStorageItemsAsync()).FirstOrDefault() is StorageFile file)
            return await file.OpenReadAsync();
        throw new InvalidDataException();
    });

    private async Task SetImageAsync(Func<Task<IRandomAccessStream>> open)
    {
        var revision = ++_imageRevision;
        try
        {
            using var stream = await open();
            var prepared = await PrepareImageAsync(stream, () => revision == _imageRevision);
            if (prepared is { } result && revision == _imageRevision) ReplaceImage(result);
        }
        catch { if (revision == _imageRevision) _status.Text = L.Tr("图片无法处理"); }
    }

    private void ReplaceImage((byte[] Bytes, BitmapImage Preview) result)
    {
        _png = result.Bytes;
        _preview.Source = result.Preview;
        InvalidateQuery();
    }

    private static async Task<(byte[] Bytes, BitmapImage Preview)?> PrepareImageAsync(
        IRandomAccessStream stream, Func<bool> current)
    {
        var decoder = await BitmapDecoder.CreateAsync(stream);
        var width = decoder.OrientedPixelWidth;
        var height = decoder.OrientedPixelHeight;
        var ratio = Math.Min(1d, 1600d / Math.Max(width, height));
        while (current())
        {
            var transform = new BitmapTransform
            {
                ScaledWidth = Math.Max(1, (uint)(decoder.PixelWidth * ratio)),
                ScaledHeight = Math.Max(1, (uint)(decoder.PixelHeight * ratio))
            };
            var pixels = await decoder.GetPixelDataAsync(BitmapPixelFormat.Bgra8, BitmapAlphaMode.Straight,
                transform, ExifOrientationMode.RespectExifOrientation, ColorManagementMode.ColorManageToSRgb);
            using var output = new InMemoryRandomAccessStream();
            var encoder = await BitmapEncoder.CreateAsync(BitmapEncoder.PngEncoderId, output);
            var swapped = width != decoder.PixelWidth;
            encoder.SetPixelData(BitmapPixelFormat.Bgra8, BitmapAlphaMode.Straight,
                swapped ? transform.ScaledHeight : transform.ScaledWidth, swapped ? transform.ScaledWidth : transform.ScaledHeight,
                96, 96, pixels.DetachPixelData());
            await encoder.FlushAsync();
            if (output.Size > 1_800_000) { ratio *= 0.7; continue; }
            output.Seek(0);
            var bytes = new byte[(int)output.Size];
            using var reader = new DataReader(output.GetInputStreamAt(0));
            await reader.LoadAsync((uint)bytes.Length);
            reader.ReadBytes(bytes);
            output.Seek(0);
            var preview = new BitmapImage();
            await preview.SetSourceAsync(output);
            return (bytes, preview);
        }
        return null;
    }

    // The NumberBox can still report the previous value while the text
    // editor shows an uncommitted or invalid crop edge.
    private static TextBox? EdgeEditor(DependencyObject root)
    {
        if (root is TextBox editor) return editor;
        for (var i = 0; i < VisualTreeHelper.GetChildrenCount(root); i++)
            if (EdgeEditor(VisualTreeHelper.GetChild(root, i)) is { } found) return found;
        return null;
    }

    private static double EdgeValue(string input)
    {
        var text = input.Trim();
        if (text.Length is 0 or > 8) return double.NaN;
        var value = 0;
        foreach (var c in text)
        {
            if (!char.IsDigit(c)) return double.NaN;
            value = value * 10 + (int)char.GetNumericValue(c);
        }
        return value;
    }

    private async Task CropAsync()
    {
        if (_preview.Source is not BitmapImage image || _png is not { } png) return;
        var revision = _imageRevision;
        var canvas = new Canvas
        {
            Width = image.PixelWidth, Height = image.PixelHeight,
            FlowDirection = FlowDirection.LeftToRight, Background = ParkTheme.Current.Workspace
        };
        canvas.Children.Add(new Image { Source = image, Width = canvas.Width, Height = canvas.Height, Stretch = Stretch.Fill });
        var scale = Math.Min(1d, Math.Min(440 / canvas.Width, 300 / canvas.Height));
        // Darken only pixels that will be discarded. A white edge against
        // the shaded area stays distinct even on a light photo.
        var cutout = new RectangleGeometry();
        var mask = new GeometryGroup { FillRule = FillRule.EvenOdd };
        mask.Children.Add(new RectangleGeometry { Rect = new Rect(0, 0, canvas.Width, canvas.Height) });
        mask.Children.Add(cutout);
        var shade = new Microsoft.UI.Xaml.Shapes.Path
        {
            Data = mask, Fill = new SolidColorBrush(Microsoft.UI.Colors.Black),
            Opacity = 0.6, IsHitTestVisible = false
        };
        canvas.Children.Add(shade);
        var selection = new Rectangle
        {
            Stroke = new SolidColorBrush(Microsoft.UI.Colors.White),
            StrokeThickness = 2 / scale, IsHitTestVisible = false
        };
        canvas.Children.Add(selection);
        var body = new StackPanel { Spacing = 8 };
        body.Children.Add(Label(L.Tr("拖动选区或调整四条边界，只保留要搜索的部分。")));
        var preview = new Viewbox
        {
            Child = canvas, MaxWidth = canvas.Width * scale, MaxHeight = canvas.Height * scale,
            FlowDirection = FlowDirection.LeftToRight, HorizontalAlignment = HorizontalAlignment.Center
        };
        preview.SizeChanged += (_, args) =>
        {
            if (args.NewSize.Width > 0) selection.StrokeThickness = 2 * canvas.Width / args.NewSize.Width;
        };
        body.Children.Add(preview);
        var viewport = new ScrollViewer { Content = body, HorizontalScrollMode = ScrollMode.Disabled };
        var dialog = new ContentDialog
        {
            FlowDirection = L.IsRtl ? FlowDirection.RightToLeft : FlowDirection.LeftToRight,
            Title = L.Tr("裁剪图片"), PrimaryButtonText = L.Tr("应用"), CloseButtonText = L.Tr("取消"),
            IsPrimaryButtonEnabled = false, XamlRoot = XamlRoot, Content = viewport
        };
        var edges = new Grid { ColumnSpacing = 8, RowSpacing = 6 };
        edges.ColumnDefinitions.Add(new());
        edges.ColumnDefinitions.Add(new());
        edges.RowDefinitions.Add(new() { Height = GridLength.Auto });
        edges.RowDefinitions.Add(new() { Height = GridLength.Auto });
        body.Children.Add(edges);
        NumberBox Edge(string name, double maximum, double initial)
        {
            var field = new NumberBox { Header = Label(L.Tr(name)), Minimum = 0, Maximum = maximum,
                Value = initial, SmallChange = 1, ValidationMode = NumberBoxValidationMode.Disabled,
                SpinButtonPlacementMode = NumberBoxSpinButtonPlacementMode.Compact };
            AutomationProperties.SetName(field, L.Tr(name));
            var column = edges.Children.Count % 2;
            Grid.SetColumn(field, L.IsRtl && edges.Children.Count < 2 ? 1 - column : column);
            Grid.SetRow(field, edges.Children.Count / 2);
            edges.Children.Add(field);
            return field;
        }
        var left = Edge("裁剪左边界", canvas.Width, 0);
        var right = Edge("裁剪右边界", canvas.Width, canvas.Width);
        var top = Edge("裁剪上边界", canvas.Height, 0);
        var bottom = Edge("裁剪下边界", canvas.Height, canvas.Height);
        var fields = new[] { left, right, top, bottom };
        var feedback = Label("");
        var normal = feedback.Foreground;
        AutomationProperties.SetLiveSetting(feedback, Microsoft.UI.Xaml.Automation.Peers.AutomationLiveSetting.Polite);
        var editors = new Dictionary<NumberBox, TextBox>();
        bool updating = false, saving = false, closed = false;
        BitmapBounds? region = null;
        var reset = ParkKit.TonalButton(L.Tr("重置"), onClick: () => SetBounds(0, 0, canvas.Width, canvas.Height));
        var summary = new Grid { ColumnSpacing = 8 };
        summary.ColumnDefinitions.Add(new ColumnDefinition());
        summary.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        feedback.VerticalAlignment = VerticalAlignment.Center;
        Grid.SetColumn(reset, 1);
        summary.Children.Add(feedback);
        summary.Children.Add(reset);
        body.Children.Add(summary);

        // The dialog can clip a tall StackPanel even when its own
        // ScrollViewer reports no overflow. Measure our content viewport.
        void FitPreview()
        {
            var overflow = body.ActualHeight - viewport.ActualHeight;
            if (closed || viewport.ActualHeight <= 0 || overflow <= 0) return;
            var height = Math.Max(96, preview.ActualHeight - Math.Ceiling(overflow));
            if (height < preview.ActualHeight) preview.MaxHeight = height;
        }
        viewport.SizeChanged += (_, _) => FitPreview();
        body.SizeChanged += (_, _) => FitPreview();

        void Message(string text, bool error = false)
        {
            feedback.Foreground = error ? ParkTheme.Current.Error : normal;
            feedback.Text = text;
            AutomationProperties.SetHelpText(feedback, "");
            ToolTipService.SetToolTip(feedback, null);
        }

        void Sync(NumberBox? changed = null)
        {
            if (updating || saving || closed) return;
            double Read(NumberBox field) => field != changed && editors.TryGetValue(field, out var input)
                ? EdgeValue(input.Text) : field.Value;
            var x = Read(left);
            var y = Read(top);
            var endX = Read(right);
            var endY = Read(bottom);
            var valid = double.IsInteger(x) && double.IsInteger(endX) && x >= 0 && x < endX && endX <= canvas.Width
                && double.IsInteger(y) && double.IsInteger(endY) && y >= 0 && y < endY && endY <= canvas.Height;
            dialog.PrimaryButtonText = L.Tr("应用");
            dialog.IsPrimaryButtonEnabled = valid;
            shade.Visibility = selection.Visibility = valid ? Visibility.Visible : Visibility.Collapsed;
            if (!valid)
            {
                region = null;
                var invalid = fields.FirstOrDefault(field =>
                {
                    var value = Read(field);
                    return !double.IsInteger(value) || value < field.Minimum || value > field.Maximum;
                });
                Message(invalid is null
                    ? L.Tr("请输入整数像素，左边界须小于右边界，上边界须小于下边界。")
                    : AutomationProperties.GetName(invalid) + " · " + AutomationProperties.GetHelpText(invalid), true);
                return;
            }
            cutout.Rect = new Rect(x, y, endX - x, endY - y);
            Canvas.SetLeft(selection, x);
            Canvas.SetTop(selection, y);
            selection.Width = endX - x;
            selection.Height = endY - y;
            region = new BitmapBounds { X = (uint)x, Y = (uint)y, Width = (uint)(endX - x), Height = (uint)(endY - y) };
            Message(L.Tr("选区 {width} × {height} 像素", new Dictionary<string, object?>
            {
                ["width"] = $"\u200e{region.Value.Width}\u200e", ["height"] = $"\u200e{region.Value.Height}\u200e"
            }));
        }

        foreach (var edge in fields)
        {
            AutomationProperties.SetHelpText(edge, L.Tr("请输入 {min} 到 {max} 之间的整数像素值。",
                new Dictionary<string, object?> { ["min"] = 0, ["max"] = edge.Maximum }));
            edge.ValueChanged += (_, _) => Sync(edge);
            edge.Loaded += (_, _) =>
            {
                if (EdgeEditor(edge) is not { } editor || editors.GetValueOrDefault(edge) == editor) return;
                editors[edge] = editor;
                editor.TextChanged += (_, _) => Sync();
                Sync();
            };
        }
        Sync();

        void SetBounds(double x1, double y1, double x2, double y2)
        {
            if (saving || closed) return;
            updating = true;
            void Set(NumberBox edge, double value)
            {
                edge.Value = value;
                // Reset invalid drafts even if the last valid number was unchanged.
                if (editors.TryGetValue(edge, out var input)) input.Text = value.ToString("0");
            }
            Set(left, x1);
            Set(right, x2);
            Set(top, y1);
            Set(bottom, y2);
            updating = false;
            Sync();
        }
        Point start = default;
        uint? pointer = null;
        canvas.PointerPressed += (_, e) =>
        {
            if (saving || pointer.HasValue || !e.GetCurrentPoint(canvas).Properties.IsLeftButtonPressed) return;
            start = e.GetCurrentPoint(canvas).Position;
            if (!canvas.CapturePointer(e.Pointer)) return;
            pointer = e.Pointer.PointerId;
            shade.Visibility = Visibility.Collapsed;
            selection.Width = selection.Height = 0;
            dialog.IsPrimaryButtonEnabled = false;
            e.Handled = true;
        };
        void SelectArea(PointerRoutedEventArgs e)
        {
            var point = e.GetCurrentPoint(canvas).Position;
            var x = Math.Clamp(point.X, 0, canvas.Width);
            var y = Math.Clamp(point.Y, 0, canvas.Height);
            SetBounds(Math.Floor(Math.Min(start.X, x)), Math.Floor(Math.Min(start.Y, y)),
                Math.Ceiling(Math.Max(start.X, x)), Math.Ceiling(Math.Max(start.Y, y)));
        }
        canvas.PointerMoved += (_, e) => { if (e.Pointer.PointerId == pointer) SelectArea(e); };
        canvas.PointerReleased += (_, e) =>
        {
            if (e.Pointer.PointerId != pointer) return;
            SelectArea(e);
            pointer = null;
            canvas.ReleasePointerCapture(e.Pointer);
        };
        canvas.PointerCaptureLost += (_, e) =>
        {
            if (e.Pointer.PointerId != pointer) return;
            pointer = null;
            Sync();
        };
        bool Current() => !closed && IsLoaded && revision == _imageRevision && _preview.Source == image;
        dialog.Closing += (_, _) => closed = true;
        dialog.PrimaryButtonClick += async (_, args) =>
        {
            // Keep Cancel available during encoding. Commit only after the
            // new preview is ready and the original is still selected.
            args.Cancel = true;
            if (saving || closed) return;
            Sync();
            if (region is not { } bounds) return;
            saving = true;
            dialog.IsPrimaryButtonEnabled = reset.IsEnabled = false;
            foreach (var field in fields) field.IsEnabled = false;
            Message(L.Tr("正在保存…"));
            try
            {
                var result = Current() ? await CropImageAsync(png, bounds, Current) : null;
                if (closed) return;
                if (Current() && result is { } prepared)
                {
                    _imageRevision++;
                    ReplaceImage(prepared);
                }
                else if (IsLoaded) _status.Text = L.Tr("选择已变化，请重新确认。");
                dialog.Hide();
            }
            catch
            {
                if (closed) return;
                if (!Current())
                {
                    dialog.Hide();
                    if (IsLoaded) _status.Text = L.Tr("选择已变化，请重新确认。");
                    return;
                }
                saving = false;
                foreach (var field in fields) field.IsEnabled = true;
                dialog.IsPrimaryButtonEnabled = reset.IsEnabled = true;
                dialog.PrimaryButtonText = L.Tr("重试");
                Message(L.Tr("图片无法处理"), true);
                var hint = L.Tr("无法生成裁剪图片。请缩小选区后重试。");
                AutomationProperties.SetHelpText(feedback, hint);
                ToolTipService.SetToolTip(feedback, hint);
                summary.DispatcherQueue.TryEnqueue(() =>
                {
                    if (!closed) summary.StartBringIntoView(new BringIntoViewOptions { VerticalAlignmentRatio = 1 });
                });
            }
        };
        await dialog.ShowAsync();
    }

    private static async Task<(byte[] Bytes, BitmapImage Preview)?> CropImageAsync(
        byte[] png, BitmapBounds bounds, Func<bool> current)
    {
        using var original = new MemoryStream(png).AsRandomAccessStream();
        var decoder = await BitmapDecoder.CreateAsync(original);
        var transform = new BitmapTransform { Bounds = bounds };
        var pixels = await decoder.GetPixelDataAsync(BitmapPixelFormat.Bgra8, BitmapAlphaMode.Straight,
            transform, ExifOrientationMode.IgnoreExifOrientation, ColorManagementMode.DoNotColorManage);
        using var output = new InMemoryRandomAccessStream();
        var encoder = await BitmapEncoder.CreateAsync(BitmapEncoder.PngEncoderId, output);
        encoder.SetPixelData(BitmapPixelFormat.Bgra8, BitmapAlphaMode.Straight, bounds.Width, bounds.Height, 96, 96, pixels.DetachPixelData());
        await encoder.FlushAsync();
        output.Seek(0);
        return current() ? await PrepareImageAsync(output, current) : null;
    }

    private async Task HistoryAsync()
    {
        if (_busy || AppSettings.Instance.Incognito) return;
        try
        {
            using var store = ProgressStore.OpenWindowsDatabase(AppPaths.DatabaseFile);
            using var history = await Task.Run(store.ReverseHistory);
            var rows = JsonNode.Parse(history.Entries())!.AsArray().OfType<JsonObject>().ToList();
            if (!IsLoaded || AppSettings.Instance.Incognito) return;
            var list = new ListView { MaxHeight = 420 };
            foreach (var entry in rows)
            {
                var row = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
                var bytes = history.Picture(entry["id"]!.ToString());
                using var stream = new InMemoryRandomAccessStream();
                await stream.WriteAsync(bytes.AsBuffer());
                stream.Seek(0);
                var image = new BitmapImage { DecodePixelWidth = 88 };
                await image.SetSourceAsync(stream);
                row.Children.Add(new Image { Source = image, Width = 88, Height = 72 });
                row.Children.Add(Label(entry["time"]?.ToString() ?? ""));
                list.Items.Add(row);
            }
            if (!IsLoaded || AppSettings.Instance.Incognito) return;
            var dlg = new ContentDialog { XamlRoot = XamlRoot, Title = L.Tr("反搜历史"), Content = rows.Count > 0 ? list : Label(L.Tr("暂无反搜历史")),
                PrimaryButtonText = L.Tr("确定"), IsPrimaryButtonEnabled = false, SecondaryButtonText = L.Tr("清空反搜历史"),
                IsSecondaryButtonEnabled = rows.Count > 0, CloseButtonText = L.Tr("取消") };
            list.SelectionChanged += (_,_) => dlg.IsPrimaryButtonEnabled = list.SelectedIndex >= 0;
            var action = await dlg.ShowAsync();
            if (!IsLoaded || AppSettings.Instance.Incognito) return;
            if (action == ContentDialogResult.Secondary)
            {
                var confirm = new ContentDialog { XamlRoot = XamlRoot, Title = L.Tr("清空反搜历史"),
                    PrimaryButtonText = L.Tr("清空"), CloseButtonText = L.Tr("取消") };
                if (await confirm.ShowAsync() == ContentDialogResult.Primary)
                    await Task.Run(() => store.RemoveReverseImages(rows.Select(row => row["id"]!.ToString()).ToArray()));
            }
            else if (action == ContentDialogResult.Primary && list.SelectedIndex >= 0)
            {
                var row = rows[list.SelectedIndex];
                var bytes = history.Picture(row["id"]!.ToString());
                var before = _png;
                await SetImageAsync(async () =>
                {
                    var stream = new InMemoryRandomAccessStream();
                    await stream.WriteAsync(bytes.AsBuffer());
                    stream.Seek(0);
                    return stream;
                });
                if (!ReferenceEquals(before, _png))
                    foreach (var (source, choice) in _services)
                        choice.IsChecked = row["sources"]!.AsArray().Any(s => s?.ToString() == source.Key);
            }
        }
        catch { _status.Text = L.Tr("加载失败"); }
    }

    private async Task SearchAsync()
    {
        if (!_search.IsEnabled || _png is not { } image) return;
        var services = _services.Where(s => s.Choice.IsChecked == true).Select(s => s.Source).ToArray();
        InvalidateQuery();
        _query = new CancellationTokenSource();
        var token = _query.Token;
        _busy = true;
        UpdateActions();
        _status.Text = L.Tr("正在识别，服务繁忙时可能需要排队");
        try
        {
            if (!AppSettings.Instance.Incognito)
            {
                try
                {
                    await Task.Run(() =>
                    {
                        using var store = ProgressStore.OpenWindowsDatabase(AppPaths.DatabaseFile);
                        if (!AppSettings.Instance.Incognito) store.RememberReverseImage(image,services.Select(s => s.Key).ToArray(),DateTimeOffset.Now.ToString("g"));
                    },token);
                }
                catch (Exception) when (!token.IsCancellationRequested) { _status.Text = L.Tr("保存失败，请重试"); }
            }
            foreach (var service in services)
            {
                token.ThrowIfCancellationRequested();
                var panel = new StackPanel { Spacing = 6 };
                _results.Children.Add(Label(service.Manifest.Name));
                _results.Children.Add(panel);
                try
                {
                    var candidates = await AppHost.Instance.Sources.ReverseImageAsync(service.Key, image, token);
                    if (token.IsCancellationRequested) { candidates.Dispose(); return; }
                    _queries.Add(candidates);
                    ShowMatches(panel, JsonNode.Parse(candidates.Preview())!.AsArray(), service.Manifest, token);
                    if (candidates.HasMore())
                    {
                        var more = ParkKit.TonalButton(L.Tr(candidates.ContinuationJson() == null ? "查看全部结果" : "加载更多"));
                        var issue = Label("");
                        more.Click += async (_, _) =>
                        {
                            if (token.IsCancellationRequested || !more.IsEnabled) return;
                            more.IsEnabled = false;
                            panel.Children.Remove(issue);
                            using var batch = CancellationTokenSource.CreateLinkedTokenSource(token);
                            var stop = ParkKit.TonalButton(L.Tr("取消"), onClick: batch.Cancel);
                            panel.Children.Add(stop);
                            ReverseCandidates? next = null;
                            try
                            {
                                if (candidates.ContinuationJson() != null)
                                    next = await AppHost.Instance.Sources.NextReverseBatchAsync(service.Key, candidates, batch.Token);
                                batch.Token.ThrowIfCancellationRequested();
                                var rows = JsonNode.Parse((next ?? candidates).BatchRows())!.AsArray();
                                ShowMatches(panel, rows, service.Manifest, token);
                                if (next != null)
                                {
                                    _queries.Remove(candidates);
                                    candidates.Dispose();
                                    candidates = next;
                                    next = null;
                                    if (candidates.ContinuationJson() != null) panel.Children.Add(more);
                                }
                            }
                            catch (Exception) when (batch.IsCancellationRequested) { }
                            catch (Exception e)
                            {
                                issue.Text = e is SourceError se
                                    ? L.TranslatePlugin(service.Manifest.I18n, se.RawMessage, se.Params)
                                    : L.Tr("反搜服务返回无效数据");
                                panel.Children.Add(issue);
                            }
                            finally
                            {
                                next?.Dispose();
                                panel.Children.Remove(stop);
                                more.IsEnabled = true;
                            }
                        };
                        panel.Children.Add(more);
                    }
                }
                catch (Exception error) when (!token.IsCancellationRequested)
                {
                    panel.Children.Add(Label(error is SourceError se
                        ? L.TranslatePlugin(service.Manifest.I18n, se.RawMessage, se.Params)
                        : L.Tr("反搜服务返回无效数据")));
                }
            }
        }
        catch (Exception) when (token.IsCancellationRequested) { }
        finally
        {
            if (!token.IsCancellationRequested)
            {
                _busy = false;
                _status.Text = "";
                UpdateActions();
            }
        }
    }

    private static Border Thumbnail(SourceManifest source, string url, string label, CancellationToken token)
    {
        var slot = new Border { Width = 128, Height = 112, Background = ParkTheme.Current.Card };
        // 只为当前可见的候选创建图片。移出视口后由 PrivatePreview 取消加载并释放订阅。
        slot.EffectiveViewportChanged += (_, args) =>
        {
            var rect = args.EffectiveViewport;
            if (token.IsCancellationRequested || rect.Width <= 0 || rect.Height <= 0 || rect.Right <= 0 ||
                rect.Bottom <= 0 || rect.Left >= slot.Width || rect.Top >= slot.Height)
            {
                slot.Child = null;
                return;
            }
            if (slot.Child != null) return;
            var image = new Image { Stretch = Stretch.Uniform };
            AutomationProperties.SetName(image, label);
            var retry = ParkKit.TonalButton(L.Tr("重试"));
            retry.Visibility = Visibility.Collapsed;
            retry.HorizontalAlignment = HorizontalAlignment.Center;
            var reload = PrivatePreview.Bind(image, async (refresh, ct) =>
            {
                token.ThrowIfCancellationRequested();
                // ReverseCandidates 已校验内联图片格式及大小，内联数据不写入磁盘。
                if (url.StartsWith("data:", StringComparison.OrdinalIgnoreCase))
                    return ImagePipeline.ProcessImagePayload(Convert.FromBase64String(url[(url.IndexOf(',') + 1)..]), null);
                using var request = CancellationTokenSource.CreateLinkedTokenSource(token, ct);
                return await AppHost.Instance.Images.FetchImageBytesAsync(source, url, ct: request.Token,
                    anonymous: true, refresh: refresh);
            }, failed: value => retry.Visibility = value ? Visibility.Visible : Visibility.Collapsed, decodePixelWidth: 128);
            retry.Click += (_, _) => reload(true);
            slot.Child = new Grid { Children = { image, retry } };
        };
        return slot;
    }

    private void ShowMatches(StackPanel panel, JsonArray rows, SourceManifest source, CancellationToken token)
    {
        panel.Children.Clear();
        if (rows.Count == 0) panel.Children.Add(Label(L.Tr("服务未返回候选结果")));
        foreach (var row in rows.OfType<JsonObject>())
        {
            var title = row["title"]!.GetValue<string>();
            var heading = Label(title);
            _titles.BindText(heading);
            panel.Children.Add(heading);
            if (row["images"] is JsonArray { Count: > 0 } images)
            {
                var strip = new FlowWrapPanel();
                foreach (var item in images.OfType<JsonObject>())
                    strip.Children.Add(Thumbnail(source, item["url"]!.GetValue<string>(),
                        item["label"]?.GetValue<string>() is { Length: > 0 } label ? label : title, token));
                panel.Children.Add(strip);
            }
            if (row["description"]?.GetValue<string>() is { Length: > 0 } description)
            {
                var body = Label(description);
                _titles.BindText(body);
                panel.Children.Add(body);
            }
            if (row["keyword"]?.GetValue<string>() is { Length: > 0 } keyword)
                panel.Children.Add(ParkKit.TonalButton(L.Tr("搜索资源"), onClick: () => _host.SearchAcrossSources(keyword)));
            if (Uri.TryCreate(row["url"]?.GetValue<string>(), UriKind.Absolute, out var address))
                panel.Children.Add(new HyperlinkButton { Content = L.Tr(row["indirect"]?.GetValue<bool>() == true ? "打开链接" : "打开原站"), NavigateUri = address });
        }
    }
}
