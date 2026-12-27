using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Park.App.Services;
using Park.App.Theme;
using Park.Core.Configuration;
using Park.Core.Localization;

namespace Park.App.Views;

internal sealed class DiscoveryTitles
{
    private readonly Dictionary<TextBlock, Action> _updates = new();
    private readonly Dictionary<(string Language, string Text), string> _cache = new();
    private readonly SemaphoreSlim _slots = new(3);
    private readonly TextBlock _status = new() { TextWrapping = TextWrapping.Wrap, Visibility = Visibility.Collapsed };
    private bool? _manual;
    private int _attempt;
    private bool Enabled => _manual ?? AppSettings.Instance.AutoTranslateContent;
    internal FrameworkElement Controls { get; }

    internal DiscoveryTitles()
    {
        var c = ParkTheme.Current;
        var button = new DropDownButton
        {
            Content = L.Tr("内容翻译"),
            Background = c.ContainerHighest,
            Foreground = c.OnSurface,
            BorderThickness = new Thickness(0),
            CornerRadius = new CornerRadius(6),
            Padding = new Thickness(12, 6, 10, 6),
            MinHeight = 34,
        };
        button.Resources["ButtonBackgroundPointerOver"] = c.ContainerHighestPointerOver;
        button.Resources["ButtonBackgroundPressed"] = c.ContainerHighestPressed;
        button.Resources["ButtonForegroundPointerOver"] = c.OnSurface;
        button.Resources["ButtonForegroundPressed"] = c.OnSurface;
        var menu = new MenuFlyout();
        var translate = new MenuFlyoutItem { Text = L.Tr("翻译当前页面") };
        var original = new MenuFlyoutItem { Text = L.Tr("显示原文（仅当前页面）") };
        translate.Click += (_, _) => { _manual = true; Refresh(); };
        original.Click += (_, _) => { _manual = false; Refresh(); };
        menu.Opening += (_, _) => original.IsEnabled = Enabled;
        menu.Items.Add(translate);
        menu.Items.Add(original);
        button.Flyout = menu;
        ToolTipService.SetToolTip(button, L.Tr("内置翻译会将所选标题、简介、标签、评论、正文、字幕、弹幕及搜索词发送至 Google 翻译。若遇限流或连接故障，相关文字会发送至微软翻译。命中当前语言词包的内容、账号凭据、Cookie 和阅读记录不会发送。"));
        Controls = new StackPanel { Spacing = 4, Children = { button, _status } };
        Controls.Loaded += (_, _) => AppSettings.Instance.Changed += Changed;
        Controls.Unloaded += (_, _) => AppSettings.Instance.Changed -= Changed;
    }

    private void Changed(SettingsDomain domain, string key)
    {
        if (key == "autoTranslateContent") Controls.DispatcherQueue.TryEnqueue(() => { _manual = null; Refresh(); });
    }

    private void Refresh()
    {
        _attempt++;
        _status.Visibility = Visibility.Collapsed;
        foreach (var update in _updates.Values.ToArray()) update();
    }

    internal Button Reference(string text, Action open)
    {
        var button = ParkKit.TonalButton(text, onClick: open);
        var title = new TextBlock { Text = text, TextWrapping = TextWrapping.Wrap, MaxLines = 3 };
        button.Content = title;
        Bind(button, title);
        return button;
    }

    internal void BindText(TextBlock title) => Bind(null, title);

    internal void Bind(Button? button, TextBlock title) => BindCore(button, title, title.Text, null, true);

    internal Action<string?> BindTag(TextBlock title, string name, string scope, string? local)
    {
        var machine = scope.ToLowerInvariant() is "" or "tag" or "tags" or "genre" or "category" or "categories"
            or "标签" or "female" or "male" or "mixed" or "other" or "language" or "reclass";
        return BindCore(null, title, name, local, machine);
    }

    private Action<string?> BindCore(Button? button, TextBlock title, string source, string? local, bool machine)
    {
        machine = machine && source.Any(char.IsLetter) && !Uri.TryCreate(source, UriKind.Absolute, out _);
        var run = title.Inlines.FirstOrDefault() as Microsoft.UI.Xaml.Documents.Run;
        var visible = false;
        var tried = -1;
        CancellationTokenSource? pending = null;
        void Display(string text)
        {
            // 卡片创建时已同步标题、读屏名称和提示，仅在原文与译文发生变化时更新。
            if (run != null)
            {
                if (run.Text != text) run.Text = text;
            }
            else
            {
                if (title.Text == text) return;
                title.Text = text;
            }
            if (button != null)
            {
                AutomationProperties.SetName(button, text);
                ToolTipService.SetToolTip(button, text);
            }
        }
        async Task Update()
        {
            if (!machine || local != null || !Enabled)
            {
                pending?.Cancel();
                tried = -1;
                Display(_manual == false ? source : local ?? source);
                return;
            }
            if (!visible || !title.IsLoaded)
            {
                pending?.Cancel();
                tried = -1;
                return;
            }
            var key = (L.CurrentLocale, source);
            if (_cache.TryGetValue(key, out var cached)) { Display(cached); return; }
            if (tried == _attempt || string.IsNullOrWhiteSpace(source)) return;
            tried = _attempt;
            pending?.Cancel();
            using var request = new CancellationTokenSource();
            pending = request;
            try
            {
                await _slots.WaitAsync(request.Token);
                try
                {
                    var translated = await ContentTranslation.TranslateAsync(source, request.Token);
                    request.Token.ThrowIfCancellationRequested();
                    _cache[key] = translated;
                    Display(translated);
                }
                finally { _slots.Release(); }
            }
            catch (OperationCanceledException) when (request.IsCancellationRequested) { }
            catch (Exception)
            {
                if (!request.IsCancellationRequested && _manual == true)
                {
                    _status.Text = L.Tr("翻译失败，请重试");
                    _status.Visibility = Visibility.Visible;
                }
            }
            finally { if (ReferenceEquals(request, pending)) pending = null; }
        }
        title.EffectiveViewportChanged += (sender, args) =>
        {
            var rect = args.EffectiveViewport;
            var isVisible = rect.Width > 0 && rect.Height > 0 && rect.Right > 0 && rect.Bottom > 0 &&
                      rect.Left < title.ActualWidth && rect.Top < title.ActualHeight;
            if (isVisible == visible) return;
            visible = isVisible;
            _ = Update();
        };
        title.Loaded += (_, _) => { _updates[title] = () => _ = Update(); _ = Update(); };
        title.Unloaded += (_, _) => { _updates.Remove(title); visible = false; tried = -1; pending?.Cancel(); };
        return value =>
        {
            local = value;
            Display(_manual == false ? source : local ?? source);
            _ = Update();
        };
    }
}
